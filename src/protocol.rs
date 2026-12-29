//! Shared control-channel wire format, exchanged as newline-terminated JSON
//! over the Bluetooth RFCOMM or Wi-Fi TCP link. The Android app implements the
//! identical format in `protocol/Protocol.kt`; keep the two in lock-step.
//!
//! # Transport tiering (1 MiB threshold)
//!
//! - Already on the same Wi-Fi/hotspot/LAN? Always use Wi-Fi TCP (port 51117)
//!   regardless of size, and carry clipboard over encrypted Wi-Fi (port 51119).
//! - On Bluetooth only and payload `<= BT_DIRECT_MAX_BYTES` (1 MiB)?
//!   Carry files inline over the Bluetooth RFCOMM control channel using
//!   `BtFileChunk` messages -- never turn on Wi-Fi or the hotspot.
//! - Payload `> BT_DIRECT_MAX_BYTES` (1 MiB) and not on a shared LAN?
//!   Bring up the phone's Wi-Fi hotspot and stream encrypted over TCP 51117.
//!
//! # Endpoint ownership (for Wi-Fi transfers)
//!
//! Android is always the Wi-Fi hotspot provider; Linux is always the client.
//! The TCP endpoint that gets dialled belongs to whichever side *receives*
//! the file, never the sender:
//!
//! - Linux -> Android: Linux sends [`ControlMsg::SendOffer`]. Android accepts
//!   and replies with [`ControlMsg::HotspotInfo`] (or receives `BtFileChunk`s
//!   directly if `bt_inline == Some(true)`).
//! - Android -> Linux: Android sends [`ControlMsg::ReceiveRequest`]. Linux
//!   replies `Accept` and either receives `BtFileChunk`s directly (if
//!   `bt_inline == Some(true)`) or replies `ReceiveReady` for TCP 51117.

use serde::{Deserialize, Serialize};

/// Maximum file size (1 MiB) transferred directly over Bluetooth RFCOMM when
/// no shared Wi-Fi/hotspot link is already active. Larger payloads use Wi-Fi.
/// Must match `Wire.BT_DIRECT_MAX_BYTES` on Android.
pub const BT_DIRECT_MAX_BYTES: u64 = 1024 * 1024;

/// Raw bytes per `BtFileChunk` (about 16 KiB once base64-encoded).
/// Must match `Wire.BT_CHUNK_BYTES` on Android.
pub const BT_CHUNK_BYTES: usize = 12 * 1024;

/// `Reject` reason meaning "I am not on a network that can reach you and you
/// gave me no hotspot credentials; send them". Must match `Wire.REJECT_HOTSPOT_REQUIRED`
/// on Android.
pub const REJECT_HOTSPOT_REQUIRED: &str = "hotspot-required";

/// An address the other side should connect to.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Endpoint {
    pub ip: String,
    pub port: u16,
}

/// `session_id` is required by every variant (for routing) but `Hello` /
/// `HelloAck` are not scoped to a transfer; both sides send this constant
/// instead of a real session id for them.
pub const HANDSHAKE_SESSION: &str = "handshake";

/// `session_id` both sides send on `Ping`/`Pong` (not scoped to any transfer).
pub const HEARTBEAT_SESSION: &str = "heartbeat";

// Serde's default externally-tagged representation, e.g. `{"SendOffer": {...}}`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum ControlMsg {
    /// Sent immediately when a control connection is established.
    Hello {
        session_id: String,
        device_id: String,
        device_name: String,
        transports: Vec<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        bt_address: Option<String>,
    },

    /// Reply to `Hello`.
    HelloAck {
        session_id: String,
        device_id: String,
        device_name: String,
        accepted: bool,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        bt_address: Option<String>,
    },

    /// Linux -> Android: "I have a file for you."
    /// When `bt_inline == Some(true)` the file is <= 1 MiB and will be sent as
    /// `BtFileChunk` messages directly over Bluetooth after `Accept`.
    SendOffer {
        session_id: String,
        filename: String,
        size: u64,
        sha256: String,
        key: [u8; 32],
        #[serde(default, skip_serializing_if = "Option::is_none")]
        endpoint: Option<Endpoint>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        bt_inline: Option<bool>,
    },

    /// Direction-agnostic accept for `SendOffer` or `ReceiveRequest`.
    Accept { session_id: String },

    /// Direction-agnostic reject.
    Reject { session_id: String, reason: String },

    /// Android -> Linux: receiving endpoint and optional hotspot credentials.
    HotspotInfo {
        session_id: String,
        hotspot_active: bool,
        ssid: Option<String>,
        password: Option<String>,
        endpoint: Endpoint,
    },

    /// Android -> Linux: sent the instant the phone starts switching its
    /// hotspot on, so the laptop begins scanning immediately.
    HotspotStarting { session_id: String },

    /// Android -> Linux: "I want to push a file to you."
    /// When `bt_inline == Some(true)` the file is <= 1 MiB and will be sent as
    /// `BtFileChunk` messages directly over Bluetooth after `Accept`.
    ReceiveRequest {
        session_id: String,
        filename: String,
        size: u64,
        sha256: String,
        key: [u8; 32],
        hotspot_active: bool,
        ssid: Option<String>,
        password: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        endpoint: Option<Endpoint>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        bt_inline: Option<bool>,
    },

    /// Linux -> Android: listening endpoint for a Wi-Fi upload.
    ReceiveReady {
        session_id: String,
        endpoint: Endpoint,
    },

    /// Either side: one base64-encoded chunk of a small (<= 1 MiB) file sent
    /// inline over the Bluetooth RFCOMM control channel. Receiver verifies
    /// total size and SHA-256 once all chunks arrive and replies with `Done`.
    BtFileChunk {
        session_id: String,
        seq: u32,
        data: String,
    },

    /// Either side: cancel an in-flight session.
    Cancel { session_id: String },

    /// Either side: final word on a session.
    Done {
        session_id: String,
        ok: bool,
        message: String,
    },

    /// Either side, only over Bluetooth: keepalive probe.
    Ping { session_id: String },

    /// Reply to [`ControlMsg::Ping`].
    Pong { session_id: String },
}

impl ControlMsg {
    pub fn session_id(&self) -> &str {
        match self {
            ControlMsg::Hello { session_id, .. }
            | ControlMsg::HelloAck { session_id, .. }
            | ControlMsg::SendOffer { session_id, .. }
            | ControlMsg::Accept { session_id }
            | ControlMsg::Reject { session_id, .. }
            | ControlMsg::HotspotStarting { session_id }
            | ControlMsg::HotspotInfo { session_id, .. }
            | ControlMsg::ReceiveRequest { session_id, .. }
            | ControlMsg::ReceiveReady { session_id, .. }
            | ControlMsg::BtFileChunk { session_id, .. }
            | ControlMsg::Cancel { session_id }
            | ControlMsg::Done { session_id, .. }
            | ControlMsg::Ping { session_id }
            | ControlMsg::Pong { session_id } => session_id,
        }
    }
}
