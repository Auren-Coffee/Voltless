# Wi-Fi first, encrypted control channel

**Update the laptop and the phone together.** Old and new builds cannot talk over Wi-Fi.

- Clipboard: Wi-Fi is tried first; Bluetooth is dialled only if it fails. The laptop finds the phone by last address, then mDNS, and works without a Bluetooth adapter once paired.
- Security: the Wi-Fi control channel (file keys, hotspot password) was plain TCP. It is now ChaCha20-Poly1305 encrypted with the pairing key. There is no plaintext fallback.
- Pairing: the key is still handed over once, over paired Bluetooth. Until then, Wi-Fi control is refused.
- Fixed: Wi-Fi clipboard reads could be cut off mid-frame; unconfirmed clips were lost; refused clips were never answered.

# Voltless connection / clipboard fixes

## Accept / Decline on the laptop

- Files from the phone are no longer accepted automatically. A window that cannot be closed and a critical notification ask Accept or Decline (`src/prompt.rs`).
- Both sides now wait up to 30 minutes for the answer. Update the laptop and the phone together.
- Optional tools: `notify-send` 0.7.10+ for notification buttons, `gdbus` to remove the notification once answered.

Nothing was built or compiled. Please build both projects and watch for compile errors first.

## Round 5: clipboard dial failing with "Operation already in progress (os error 114)"

**Your log:**
```
airdrop-lan: Clipboard: phone not reachable over Bluetooth yet (SDP connect failed: Operation already in progress (os error 114))
```

`os error 114` is Linux's `EALREADY`: some *other* connect() to the same
Bluetooth device was already in flight at the exact moment Voltless's own
SDP/RFCOMM socket tried to connect. Since you mentioned you also use the
laptop as the phone's Bluetooth audio output, this is almost certainly your
audio stack (PipeWire/BlueZ A2DP or HFP) renegotiating the link at that
instant -- our own `with_bt_dial` lock only serializes *Voltless's own*
Bluetooth connects against each other, it has no way to see or wait on an
unrelated process's connect. This also explains "Bluetooth connection
failing even though paired and connected, and audio never disconnects":
audio reconnects are usually near-instant and don't race anything, but
Voltless's own dials (clipboard, and occasionally the control channel) can
land in that same narrow window.

### What changed
- **`src/bluetooth.rs`:** new `is_transient_connect_race` + `retry_transient_race`.
  Recognizes this specific condition (raw `EALREADY`/errno 114 from socket
  connects, or "already in progress" in bluetoothd's own D-Bus wording from
  `connect_profile`) and retries up to 3 times with a short growing pause
  (350 ms, 700 ms) *only* for that condition -- any other failure (device
  truly out of range, refused, timed out) still fails immediately as before.
- Applied at every Bluetooth connect site that can hit this race:
  - the SDP lookup (`find_rfcomm_channels_for`) -- the exact call in your log
  - the control channel's `connect_profile` (`bluetooth.rs::connect_locked`)
  - the clipboard's `connect_profile` and its raw RFCOMM fallback
    (`clipboard.rs::dial_locked`)

### Still worth checking
- If this still happens *repeatedly* (not just once in a while), it may mean
  the audio link is reconnecting far more often than expected -- worth a
  quick look at `pactl list cards` / `wpctl status` or `journalctl -u
  bluetooth` around a failure to see if A2DP/HFP is cycling unusually often.
- The retry window (3 tries, up to ~1 s total extra delay) is deliberately
  short so a *real* "phone is out of range" failure isn't held up noticeably.
  If your logs show this error needing more than 2-3 attempts to clear, that
  points to something holding the audio link in a connecting state longer
  than normal rather than a one-off race, and is worth sending me the
  `dmesg`/`btmon` output from around one of those failures.

## Round 4: Bluetooth link stability (MediaTek MT7921-class combo chips)

**Symptom reported:** the Bluetooth control link disconnects repeatedly during
long (6-10 h) sessions on a laptop with a MediaTek MT7921 Wi-Fi/Bluetooth
combo chip. Throughput over that link was never the concern -- all bulk file
data already goes over Wi-Fi (Android hotspot, Linux client); Bluetooth only
carries the small control-channel JSON messages and the separate clipboard
RFCOMM link. The actual problem is a well-known class of issue on combo
chips: the BT ACL link can drop silently -- neither side's socket read or
write fails right away, so an idle control channel can sit "connected" for a
long time after it is actually dead, and the existing 30 s/60 s/2 min/5 min
reconnect backoff only ever starts once something *does* fail.

**Architecture decision (approved before writing any further code, per your
request): keep Bluetooth as the low-bandwidth control/clipboard channel and
Wi-Fi as the only data path -- do not try to move bulk data onto Bluetooth.**
A from-scratch Bluetooth stack would not fix a chip/driver-level coexistence
issue, and this design already gives you exactly the trade-off you asked
for (a channel that barely needs bandwidth, so it can be made resilient
without caring about throughput). What was missing was *fast, active*
detection of a dead link, not a different transport.

### What changed
- **New heartbeat message**, `ControlMsg::Ping` / `Pong` (`src/protocol.rs`,
  mirrored in `protocol/Protocol.kt` on Android). Sent only over Bluetooth
  (the Wi-Fi control socket already has TCP keepalive from Round 2). Every
  8 s, each side pings the other and expects a reply within 6 s; a miss is
  treated exactly like any other broken link and the channel is dropped
  immediately, instead of waiting for the next real message (which, on an
  idle control channel, could be minutes or hours away).
- **Faster reconnect:** the background reconnect backoff on Linux is now
  5 s / 10 s / 20 s / 30 s (was 30 s / 60 s / 2 min / 5 min). The existing
  `with_bt_dial` settle time (400 ms) and the "never dial during a transfer"
  rule still apply, so this doesn't make the radio chattier than before --
  it just stops waiting half a minute before the *first* retry.
- **Linux (`src/controller.rs`):** the main loop's `tokio::select!` gained
  two branches (send the next `Ping`, and notice a missed `Pong`) plus
  handling for incoming `Ping`/`Pong`. Heartbeat state is reset whenever the
  control channel is handed to an actual transfer, so a transfer that runs
  longer than the heartbeat timeout can never be mistaken for a dead link
  the moment it finishes.
- **Android (`bluetooth/ControlChannel.kt`):** the heartbeat is self-contained
  in `ControlChannel` -- it starts automatically whenever a channel's
  transport is Bluetooth, with no changes needed anywhere else that already
  uses `ControlChannel` (`TransferEngine`, the idle loop, etc.). Any
  received message (not just a `Pong`) counts as proof of life.

### Still to verify once you build
- Confirm `Ping`/`Pong` round-trips cleanly through `recv_session`'s
  session-id filtering on Linux (it should: `Ping`/`Pong` always carry
  `HEARTBEAT_SESSION`, which no real transfer session ever matches, and
  `recv_session`'s loop simply keeps discarding non-matching messages as it
  already does for stray `Done`/`Cancel`).
- Watch whether 8 s/6 s is aggressive enough to catch the actual drops you're
  seeing without false-triggering during a brief radio hiccup. These are
  constants (`BT_HEARTBEAT_INTERVAL`/`BT_HEARTBEAT_TIMEOUT` in controller.rs,
  `HEARTBEAT_INTERVAL_MS`/`HEARTBEAT_TIMEOUT_MS` in ControlChannel.kt) -- loosen
  both together (keep them equal on both sides) if real drops take longer
  than 6 s to manifest, or tighten them if you want quicker detection and
  your logs show it's safe to.
- The MT7921 Linux driver has known Bluetooth/Wi-Fi coexistence bugs at the
  firmware/kernel level that no application-level fix can fully paper over.
  If disconnects continue even with fast detection+reconnect, it's worth
  checking `dmesg`/`btmon` during a drop and, separately, your kernel and
  `linux-firmware` versions -- send me those logs and we'll know whether
  there's anything left to do in this codebase versus a driver/firmware
  update on your system.

## Root causes found
1. **Clipboard and file transfer dialled Bluetooth at the same time.** BlueZ and Android's stack handle one connect/SDP at a time, so overlapping dials failed or stalled. On a combo Wi-Fi/BT card a BT page also steals air time from Wi-Fi.
2. **Phone started a hotspot just because the control link fell back to Bluetooth.** That does not mean the laptop is off your Wi-Fi, and an unneeded hotspot can knock the phone off that Wi-Fi. This is why a transfer went "Bluetooth first" and not straight over the shared Wi-Fi.
3. **Laptop probed RFCOMM channels 1..30** on the phone (including the new clipboard service) on every failed attempt.
4. **Clipboard clips were dropped** after one failed dial (30 s silence, clip lost forever). The laptop also aborted its clipboard dial if `Device.Connect` failed, and depended on the keyring (can stall) to find the phone.
5. **Too-fast polling:** `nmcli` rescans every 1.2 s, status checks every 300 ms (several processes each), a fixed 800 ms join retry loop.
6. **Single short shots:** laptop tried the phone's shared-network endpoint once (4 s) while the phone gave up after 8 s.

## Android (Voltless-master)
- `BtManager`: global `exclusiveDial` lock plus 400 ms settle; used by control link and clipboard. A bonded registered laptop is the only device dialled.
- `TransferEngine`: `obtainChannel()` is single-flight (second request reuses the first); no eager hotspot after a BT fallback when a shared Wi-Fi address exists; direct-wait 8 s -> 12 s.
- `WifiControlManager`: fast path 3 s, discovery 6 s (returns early when found), two dial tries per address, NSD "already active" resolve retry.
- `ClipManager`: newest clip is queued and retried (6/12/24/48 s back-off), waits while a transfer is running, sends the moment a link appears, uses the shared dial lock, logs/reports rejected links.
- `VoltlessApp`: wires `clip.transferBusy`.

## Linux (Voltless)
- `bluetooth.rs`: global `with_bt_dial` lock (+400 ms settle), `TRANSFER_ACTIVE` flag, `device.connect()` now best-effort, `LAST_CONTROL_CHANNEL`.
- `controller.rs`: RFCOMM probing limited to SDP channels, last good channel, then 1..=12 only on the second round and only if SDP gave nothing, never the clipboard channel; Wi-Fi dial skips link-local addresses, 2 rounds, 14 s cap; shared-network connect retries for 7 s; transfers set `TransferGuard`; phone BT address saved to identity registry.
- `clipboard.rs`: no up-front `Device.Connect`; dial under the shared lock; address lookup is identity-first, keyring last with 3 s timeout; clips stay queued with back-off and give-up after 4 tries/150 s; waits during transfers.
- `wifi.rs`: `nmcli ... --rescan no`, scan burst paced (2.5 s then 4.5 s), join retry back-off, connect check every 1 s.
- `discovery.rs`: mDNS browse returns as soon as the registered phone resolves.
- `identity.rs`: `set_bt_address`.

## Known limits
- Android 10+ blocks background clipboard reads, so phone->laptop auto-sync only works while the app is focused, via the share/notification action, or with the privileged (Shizuku-style) reader set up.
- Both devices must be re-paired/registered as before; the phone app must be updated too, since the clipboard service lives in the new APK.

## Round 2: background running and "Connection timed out (os error 110)"
- **Keeps running without a window (Linux):** closing the window now only hides it; the Bluetooth/Wi-Fi/clipboard backend keeps going. Launching the program again brings the window back instead of starting a second backend. Quit with Ctrl+Q.
- **`airdrop-lan --background`** starts with no window (for autostart). `tools/voltless-autostart.desktop` is a ready autostart entry (copy to `~/.config/autostart/`). In this mode the software (cairo) renderer is used to save memory.
- **Lower RAM:** the main backend runtime uses 2 worker threads (was one per CPU core, 12 on a 5600H), the clipboard runtime 1; idle helper threads exit after 2 s.
- **Error 110 fix:** TCP keepalive (first probe 25 s, then every 10 s, 3 misses) and a 45 s user timeout on the Wi-Fi control sockets, so a vanished phone is noticed in about a minute. `socket2` was added to `Cargo.toml` (it is already a dependency of tokio).
- **Automatic reconnect:** after a drop the laptop reconnects by itself in the background (30 s, 60 s, 2 min, then every 5 min), never during a transfer.
- Not done: no system-tray icon (needs an extra dependency and varies by desktop). Use the autostart entry; the window reopens by launching the app again.

---

## Round 3: real low-RAM background mode

**Measured by you:** hiding the window still used ~150 MB, the same as the
open window. GTK, the renderer, fonts, the icon theme and the widget tree stay
resident while a window is only hidden, so hiding could never fix it.

### What changed

- **`airdrop-lan --background` is now a separate GTK-free daemon**
  (`src/daemon.rs`). It runs the same controller (Bluetooth, Wi-Fi, transfers)
  and the same clipboard backend, on one small runtime, and never initialises
  GTK or GDK.
- **Closing the window hands over to the daemon.** `main.rs` re-executes the
  program as `--background` (same PID, fresh memory). If a transfer is running
  it hides the window and hands over once the transfer ends.
- **Opening the app again stops the daemon first** and then starts the window.
  `src/instance.rs` does this over a small Unix socket
  (`$XDG_RUNTIME_DIR/airdrop-lan.sock`), so only one process ever owns the
  Bluetooth profiles and port 51118. Launching a second window just raises the
  first, as before.
- **Ctrl+Q** quits completely (no daemon afterwards).
- **Clipboard in the daemon** uses command-line tools instead of GDK:
  `wl-paste`/`wl-copy` (package `wl-clipboard`) on Wayland, `xclip` on X11.
  Changes are pushed by `wl-paste --watch` where the compositor supports it
  (KDE, wlroots) and polled every 2.5 s otherwise (GNOME, X11).
- Received files raise a desktop notification through `notify-send` if present.

### Behaviour differences in background mode

- Images over 3 MB are not synced (the window recompresses them; the daemon has
  no image library). Text, small images and a single small text file all work.
- No clipboard tool installed: file transfer still works, clipboard sync is off,
  and a line on stderr says what to install.
- The window and the daemon restart the phone link when they swap (a second or
  two), so do not expect an open Bluetooth connection to survive the swap.

### Not verified

Nothing was built or measured here. Check with:

    airdrop-lan --background &
    ps -o rss,cmd -p $(pgrep -f 'airdrop-lan --background')
