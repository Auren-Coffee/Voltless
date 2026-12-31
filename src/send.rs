//! `voltless --send FILE...`: the way other programs (file managers, the
//! Windowstyle share menu) hand files to Voltless.
//!
//! The files are passed to whichever instance is running (window or daemon)
//! over the instance socket; with none running, the daemon is started first.
//! One line goes in (`send <hex path> <hex path>...`), `queued` comes back.
//! Paths are hex-encoded so spaces, newlines and non-UTF-8 names survive.

use crate::controller::AppCommand;
use crate::instance;
use std::ffi::OsString;
use std::io::{BufRead, BufReader, Write};
use std::os::unix::ffi::{OsStrExt, OsStringExt};
use std::os::unix::net::UnixStream;
use std::os::unix::process::CommandExt;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Mutex;
use std::time::Duration;
use tokio::sync::mpsc::UnboundedSender;

/// Files accepted from `--send` whose transfer has not ended yet.
static OUTSTANDING: AtomicUsize = AtomicUsize::new(0);

/// The backend's command channel, and files that arrived before it existed.
static INBOX: Mutex<(Option<UnboundedSender<AppCommand>>, Vec<PathBuf>)> =
    Mutex::new((None, Vec::new()));

pub fn busy() -> bool {
    OUTSTANDING.load(Ordering::SeqCst) > 0
}

/// One `SendFile` has ended or been dropped. Sends started from the window are
/// not counted, so this must not go below zero.
pub fn finished() {
    let _ = OUTSTANDING.fetch_update(Ordering::SeqCst, Ordering::SeqCst, |n| n.checked_sub(1));
}

/// Calls [`finished`] when dropped, whichever way the transfer ends.
pub struct Done;

impl Drop for Done {
    fn drop(&mut self) {
        finished();
    }
}

/// Connects the running backend: from now on received files are sent to it.
pub fn register(tx: UnboundedSender<AppCommand>) {
    let mut inbox = INBOX.lock().unwrap_or_else(|e| e.into_inner());
    for path in inbox.1.drain(..) {
        let _ = tx.send(AppCommand::SendFile(path));
    }
    inbox.0 = Some(tx);
}

/// Server side of a `send` line. Returns the reply.
pub fn accept(args: &str) -> &'static str {
    let paths: Option<Vec<PathBuf>> = args
        .split_whitespace()
        .map(|h| {
            let path = PathBuf::from(OsString::from_vec(hex::decode(h).ok()?));
            (path.is_absolute() && path.is_file()).then_some(path)
        })
        .collect();
    let Some(paths) = paths.filter(|p| !p.is_empty()) else {
        return "bad request";
    };
    let mut guard = INBOX.lock().unwrap_or_else(|e| e.into_inner());
    let (backend, waiting) = &mut *guard;
    for path in paths {
        OUTSTANDING.fetch_add(1, Ordering::SeqCst);
        match backend {
            Some(tx) => {
                let _ = tx.send(AppCommand::SendFile(path));
            }
            None => waiting.push(path),
        }
    }
    "queued"
}

fn notify(body: &str) {
    eprintln!("voltless: {body}");
    let _ = Command::new("notify-send")
        .args(["-a", "Voltless", "Voltless", body])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
}

fn connect() -> Result<UnixStream, String> {
    if let Ok(stream) = UnixStream::connect(instance::socket_path()) {
        return Ok(stream);
    }
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    Command::new(exe)
        .arg("--background")
        .env("MALLOC_ARENA_MAX", "2")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .process_group(0)
        .spawn()
        .map_err(|e| format!("could not start Voltless: {e}"))?;
    for _ in 0..50 {
        std::thread::sleep(Duration::from_millis(100));
        if let Ok(stream) = UnixStream::connect(instance::socket_path()) {
            return Ok(stream);
        }
    }
    Err("Voltless did not start".into())
}

fn deliver(files: &[OsString]) -> Result<usize, String> {
    let mut line = String::from("send");
    for file in files {
        let path = std::fs::canonicalize(file)
            .ok()
            .filter(|p| p.is_file())
            .ok_or_else(|| format!("not a readable file: {}", file.to_string_lossy()))?;
        line.push(' ');
        line.push_str(&hex::encode(path.as_os_str().as_bytes()));
    }
    let mut stream = connect()?;
    let timeout = Some(Duration::from_secs(5));
    let _ = stream.set_read_timeout(timeout);
    let _ = stream.set_write_timeout(timeout);
    writeln!(stream, "{line}").map_err(|e| e.to_string())?;
    let mut reply = String::new();
    BufReader::new(&stream)
        .read_line(&mut reply)
        .map_err(|e| e.to_string())?;
    if reply.trim() == "queued" {
        Ok(files.len())
    } else {
        Err("the running Voltless refused the files; restart it and try again".into())
    }
}

/// Client side of `--send`. Returns the process exit code.
pub fn run(files: &[OsString]) -> i32 {
    match deliver(files) {
        Ok(n) => {
            notify(&format!("{n} file(s) queued for your phone"));
            0
        }
        Err(e) => {
            notify(&format!("Could not send: {e}"));
            1
        }
    }
}
