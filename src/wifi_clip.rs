//! Encrypted Wi-Fi clipboard transport (port 51119).
//! Mirrors Android `clipboard/WifiClip.kt` bit-for-bit:
//!   1. TCP connect to `phone:port`
//!   2. Send `b"VCW1"` + 16 random client nonce bytes; read 16 server nonce bytes
//!   3. Session key = HMAC-SHA256(pair_key, client_nonce || server_nonce)
//!   4. Frames: `u32 BE len || ChaCha20-Poly1305(ciphertext || 16-byte tag)`
//!      Nonce = `[u64 LE counter][0, 0, 0][direction]`
//!      Laptop -> Phone uses direction `1` (`DIR_UPLOADER`).
//!      Phone -> Laptop uses direction `0` (`DIR_DOWNLOADER`).

use anyhow::{anyhow, Result};
use chacha20poly1305::aead::{generic_array::GenericArray, Aead, KeyInit};
use chacha20poly1305::ChaCha20Poly1305;
use rand::RngCore;
use sha2::{Digest, Sha256};
use std::path::PathBuf;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::tcp::{OwnedReadHalf, OwnedWriteHalf};
use tokio::net::TcpStream;

pub const DEFAULT_PORT: u16 = 51119;
pub const KEEPALIVE_INTERVAL: Duration = Duration::from_secs(20);
const MAGIC: &[u8; 4] = b"VCW1";
const CHUNK: usize = 64 * 1024;
const AEAD_TAG_LEN: usize = 16;
const DIR_UPLOADER: u8 = 1;
const DIR_DOWNLOADER: u8 = 0;

/// RFC 2104 HMAC-SHA256 (avoids adding an extra crate dependency).
pub fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    const BLOCK: usize = 64;
    let mut k_pad = [0u8; BLOCK];
    if key.len() > BLOCK {
        let digest = Sha256::digest(key);
        k_pad[..32].copy_from_slice(&digest);
    } else {
        k_pad[..key.len()].copy_from_slice(key);
    }
    let mut ipad = [0x36u8; BLOCK];
    let mut opad = [0x5cu8; BLOCK];
    for i in 0..BLOCK {
        ipad[i] ^= k_pad[i];
        opad[i] ^= k_pad[i];
    }
    let mut inner = Sha256::new();
    inner.update(ipad);
    inner.update(data);
    let inner_hash = inner.finalize();

    let mut outer = Sha256::new();
    outer.update(opad);
    outer.update(inner_hash);
    let out = outer.finalize();
    let mut arr = [0u8; 32];
    arr.copy_from_slice(&out);
    arr
}

fn make_nonce(counter: u64, direction: u8) -> [u8; 12] {
    let mut n = [0u8; 12];
    n[..8].copy_from_slice(&counter.to_le_bytes());
    n[11] = direction;
    n
}

pub struct FrameReader {
    rd: OwnedReadHalf,
    cipher: ChaCha20Poly1305,
    counter: u64,
    buf: Vec<u8>,
    pos: usize,
}

impl FrameReader {
    fn new(rd: OwnedReadHalf, session_key: &[u8; 32]) -> Self {
        Self {
            rd,
            cipher: ChaCha20Poly1305::new(GenericArray::from_slice(session_key)),
            counter: 0,
            buf: Vec::new(),
            pos: 0,
        }
    }

    /// Reads one newline-terminated UTF-8 line (without the trailing `\n`).
    pub async fn read_line(&mut self, max_len: usize) -> Result<Option<String>> {
        let mut line = Vec::new();
        loop {
            while self.pos >= self.buf.len() {
                let mut len_buf = [0u8; 4];
                match self.rd.read_exact(&mut len_buf).await {
                    Ok(_) => {}
                    Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => {
                        return if line.is_empty() {
                            Ok(None)
                        } else {
                            Ok(Some(String::from_utf8_lossy(&line).to_string()))
                        };
                    }
                    Err(e) => return Err(e.into()),
                }
                let len = u32::from_be_bytes(len_buf) as usize;
                if !(AEAD_TAG_LEN..=CHUNK + AEAD_TAG_LEN).contains(&len) {
                    return Err(anyhow!("invalid wifi-clip frame length {len}"));
                }
                let mut ct = vec![0u8; len];
                self.rd.read_exact(&mut ct).await?;
                let nonce = make_nonce(self.counter, DIR_DOWNLOADER);
                self.counter += 1;
                let pt = self
                    .cipher
                    .decrypt(GenericArray::from_slice(&nonce), ct.as_ref())
                    .map_err(|_| anyhow!("wifi-clip auth failed"))?;
                self.buf = pt;
                self.pos = 0;
            }
            while self.pos < self.buf.len() {
                let b = self.buf[self.pos];
                self.pos += 1;
                if b == b'\n' {
                    return Ok(Some(String::from_utf8_lossy(&line).to_string()));
                }
                line.push(b);
                if line.len() > max_len {
                    return Err(anyhow!("wifi-clip line too long"));
                }
            }
        }
    }
}

pub struct FrameWriter {
    wr: OwnedWriteHalf,
    cipher: ChaCha20Poly1305,
    counter: u64,
}

impl FrameWriter {
    fn new(wr: OwnedWriteHalf, session_key: &[u8; 32]) -> Self {
        Self {
            wr,
            cipher: ChaCha20Poly1305::new(GenericArray::from_slice(session_key)),
            counter: 0,
        }
    }

    pub async fn write_all(&mut self, data: &[u8]) -> Result<()> {
        for chunk in data.chunks(CHUNK) {
            let nonce = make_nonce(self.counter, DIR_UPLOADER);
            self.counter += 1;
            let ct = self
                .cipher
                .encrypt(GenericArray::from_slice(&nonce), chunk)
                .map_err(|_| anyhow!("wifi-clip encrypt failed"))?;
            self.wr.write_all(&(ct.len() as u32).to_be_bytes()).await?;
            self.wr.write_all(&ct).await?;
        }
        self.wr.flush().await?;
        Ok(())
    }

    pub async fn write_line(&mut self, line: &str) -> Result<()> {
        let mut bytes = line.as_bytes().to_vec();
        bytes.push(b'\n');
        self.write_all(&bytes).await
    }
}

/// Opens an encrypted Wi-Fi clipboard connection to `host:port`.
pub async fn connect(
    host: &str,
    port: u16,
    pair_key: &[u8; 32],
) -> Result<(FrameReader, FrameWriter)> {
    let addr = format!("{host}:{port}");
    let mut sock = tokio::time::timeout(Duration::from_secs(4), TcpStream::connect(&addr))
        .await
        .map_err(|_| anyhow!("wifi-clip connect timed out"))??;
    let _ = sock.set_nodelay(true);
    crate::wifi_control::enable_keepalive(&sock);

    let mut client_nonce = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut client_nonce);
    sock.write_all(MAGIC).await?;
    sock.write_all(&client_nonce).await?;
    sock.flush().await?;

    let mut server_nonce = [0u8; 16];
    tokio::time::timeout(Duration::from_secs(6), sock.read_exact(&mut server_nonce))
        .await
        .map_err(|_| anyhow!("wifi-clip handshake timed out"))??;

    let mut combined = [0u8; 32];
    combined[..16].copy_from_slice(&client_nonce);
    combined[16..].copy_from_slice(&server_nonce);
    let session_key = hmac_sha256(pair_key, &combined);

    let (rd, wr) = sock.into_split();
    Ok((
        FrameReader::new(rd, &session_key),
        FrameWriter::new(wr, &session_key),
    ))
}

fn key_path() -> Option<PathBuf> {
    let base = std::env::var_os("XDG_CONFIG_HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".config")))?;
    Some(base.join("voltless").join("clip_key"))
}

pub fn save_key(key: &[u8; 32]) {
    let Some(path) = key_path() else { return };
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    let _ = std::fs::write(&path, key);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
    }
}

pub fn load_key() -> Option<[u8; 32]> {
    let path = key_path()?;
    let bytes = std::fs::read(path).ok()?;
    if bytes.len() != 32 {
        return None;
    }
    let mut arr = [0u8; 32];
    arr.copy_from_slice(&bytes);
    Some(arr)
}
