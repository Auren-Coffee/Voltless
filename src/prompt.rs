//! Accept / Decline for a file arriving from the phone.
//!
//! Two things ask at once and the first answer wins:
//!   * a small window with both buttons that cannot be closed (this same
//!     program run as `--prompt`, so the GTK-free daemon only pays for GTK
//!     while a question is actually open), and
//!   * a critical desktop notification with the same two actions, put back if
//!     it is dismissed without an answer.
//!
//! If the window cannot be shown, the notification still asks, and vice versa.

use gtk::prelude::*;
use gtk::{gio, glib};
use std::cell::Cell;
use std::io::Read;
use std::process::Stdio;
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio::process::Command;

/// How long a question stays open before the file is given up. The phone waits
/// a minute longer than this (`ACCEPT_TIMEOUT_MS` in `TransferEngine.kt`).
pub const DECISION_TIMEOUT: Duration = Duration::from_secs(30 * 60);

/// True while a question is on screen; the window must not hand over to the
/// daemon then, as that would replace the process that is waiting.
pub static PENDING: AtomicBool = AtomicBool::new(false);

const EXIT_ACCEPT: i32 = 10;
const EXIT_DECLINE: i32 = 11;

struct PendingGuard;

impl Drop for PendingGuard {
    fn drop(&mut self) {
        PENDING.store(false, Ordering::SeqCst);
    }
}

/// `Some(true)` accept, `Some(false)` decline, `None` if there was no way to
/// ask. Dropping the future takes the window and the notification down.
pub async fn ask(name: &str, size: u64) -> Option<bool> {
    PENDING.store(true, Ordering::SeqCst);
    let _pending = PendingGuard;
    let size = readable(size);
    let window = window_prompt(name, &size);
    let notice = notification_prompt(name, &size);
    tokio::pin!(window, notice);
    tokio::select! {
        answer = &mut window => match answer {
            Some(a) => Some(a),
            None => notice.await,
        },
        answer = &mut notice => match answer {
            Some(a) => Some(a),
            None => window.await,
        },
    }
}

fn readable(bytes: u64) -> String {
    const UNITS: [&str; 5] = ["B", "KB", "MB", "GB", "TB"];
    let mut v = bytes as f64;
    let mut u = 0;
    while v >= 1024.0 && u < UNITS.len() - 1 {
        v /= 1024.0;
        u += 1;
    }
    if u == 0 {
        format!("{bytes} B")
    } else {
        format!("{v:.1} {}", UNITS[u])
    }
}

async fn window_prompt(name: &str, size: &str) -> Option<bool> {
    let exe = std::env::current_exe().ok()?;
    let mut child = Command::new(exe)
        .arg("--prompt")
        .arg(name)
        .arg(size)
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .ok()?;
    // Held open while we wait: end-of-file tells the window that we are gone.
    let _alive = child.stdin.take();
    match child.wait().await.ok()?.code() {
        Some(EXIT_ACCEPT) => Some(true),
        Some(EXIT_DECLINE) => Some(false),
        _ => None,
    }
}

/// Removes the notification once the question is over, however it ended.
struct Posted(Option<u32>);

impl Drop for Posted {
    fn drop(&mut self) {
        let Some(id) = self.0 else { return };
        std::thread::spawn(move || {
            let _ = std::process::Command::new("gdbus")
                .args([
                    "call",
                    "--session",
                    "--dest",
                    "org.freedesktop.Notifications",
                    "--object-path",
                    "/org/freedesktop/Notifications",
                    "--method",
                    "org.freedesktop.Notifications.CloseNotification",
                ])
                .arg(id.to_string())
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status();
        });
    }
}

async fn notification_prompt(name: &str, size: &str) -> Option<bool> {
    const TITLE: &str = "Incoming file from your phone";
    // Notification bodies may be parsed as markup.
    let body = format!("{name} ({size})")
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;");
    let mut posted = Posted(None);
    loop {
        let mut cmd = Command::new("notify-send");
        cmd.args(["-a", "Voltless", "-u", "critical", "--print-id", "--wait"])
            .args(["-A", "accept=Accept", "-A", "decline=Decline"]);
        if let Some(id) = posted.0 {
            cmd.arg(format!("--replace-id={id}"));
        }
        let mut child = cmd
            .args(["--", TITLE, body.as_str()])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .spawn()
            .ok()?;
        let mut lines = BufReader::new(child.stdout.take()?).lines();
        // First line: the notification's id. None at all: this `notify-send`
        // is too old for actions.
        let Some(id) = lines.next_line().await.ok().flatten() else {
            break;
        };
        posted.0 = id.trim().parse().ok().or(posted.0);
        // Second line: the button that was pressed, if one was.
        match lines
            .next_line()
            .await
            .ok()
            .flatten()
            .as_deref()
            .map(str::trim)
        {
            Some("accept") => return Some(true),
            Some("decline") => return Some(false),
            _ => tokio::time::sleep(Duration::from_secs(5)).await,
        }
    }
    // Plain reminder without buttons; the window does the asking.
    let _ = Command::new("notify-send")
        .args([
            "-a",
            "Voltless",
            "-u",
            "critical",
            "--",
            TITLE,
            body.as_str(),
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .await;
    None
}

/// `voltless --prompt <name> <size>`: the question window. The answer is
/// the exit code.
pub fn run_window() -> i32 {
    let mut args = std::env::args_os()
        .skip(2)
        .map(|a| a.to_string_lossy().into_owned());
    let name = args.next().unwrap_or_default();
    let size = args.next().unwrap_or_default();

    // Leave when whoever asked is gone.
    std::thread::spawn(|| {
        let mut buf = [0u8; 1];
        while matches!(std::io::stdin().read(&mut buf), Ok(n) if n > 0) {}
        std::process::exit(0);
    });

    let app = gtk::Application::builder()
        .application_id("io.github.auren-coffee.voltless.prompt")
        .flags(gio::ApplicationFlags::NON_UNIQUE)
        .build();
    let answer = Rc::new(Cell::new(1));
    {
        let answer = answer.clone();
        app.connect_activate(move |app| build_window(app, &name, &size, answer.clone()));
    }
    app.run_with_args(&["voltless"]);
    answer.get()
}

fn build_window(app: &gtk::Application, name: &str, size: &str, answer: Rc<Cell<i32>>) {
    let root = gtk::Box::new(gtk::Orientation::Vertical, 12);
    root.set_margin_top(20);
    root.set_margin_bottom(20);
    root.set_margin_start(20);
    root.set_margin_end(20);

    let heading = gtk::Label::new(Some("Your phone wants to send a file"));
    heading.add_css_class("title-3");
    heading.set_wrap(true);
    let detail = gtk::Label::new(Some(&format!("{name}\n{size}")));
    detail.set_wrap(true);
    detail.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    detail.set_max_width_chars(48);
    detail.set_lines(4);
    detail.set_ellipsize(gtk::pango::EllipsizeMode::End);
    detail.set_justify(gtk::Justification::Center);

    let buttons = gtk::Box::new(gtk::Orientation::Horizontal, 12);
    buttons.set_homogeneous(true);
    let decline = gtk::Button::with_label("Decline");
    decline.add_css_class("destructive-action");
    let accept = gtk::Button::with_label("Accept");
    accept.add_css_class("suggested-action");
    buttons.append(&decline);
    buttons.append(&accept);

    root.append(&heading);
    root.append(&detail);
    root.append(&buttons);

    let window = gtk::ApplicationWindow::builder()
        .application(app)
        .title("Voltless: incoming file")
        .default_width(420)
        .resizable(false)
        .deletable(false)
        .child(&root)
        .build();
    // The only two ways out are the two buttons.
    window.connect_close_request(|_| glib::Propagation::Stop);

    for (button, code) in [(&accept, EXIT_ACCEPT), (&decline, EXIT_DECLINE)] {
        // Briefly inactive so a key press or click meant for another window
        // cannot answer by accident.
        button.set_sensitive(false);
        let answer = answer.clone();
        let app = app.clone();
        button.connect_clicked(move |_| {
            answer.set(code);
            app.quit();
        });
    }
    glib::timeout_add_local_once(Duration::from_millis(800), move || {
        accept.set_sensitive(true);
        decline.set_sensitive(true);
    });
    window.present();
}
