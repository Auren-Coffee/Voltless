# Wi-Fi clipboard: what the laptop app must do

The phone side is done. Until the Linux app implements this, the clipboard stays on Bluetooth.

1. Send `"version": 2` in `ClipHello` on the Bluetooth clipboard link.
2. Receive `{"ClipKey":{"key":"<base64, 32 bytes>","port":51119}}` and store the key (mode 0600).
3. When the phone is reachable on the LAN or hotspot, open TCP to `phone:51119`. Retry with back-off.
4. Send `VCW1` + 16 random bytes (client nonce). Read 16 bytes (server nonce).
5. Session key = HMAC-SHA256(pair key, client nonce || server nonce).
6. Frames are as in `transfer.rs`: laptop to phone uses direction 1, phone to laptop direction 0,
   counters start at 0, at most 64 KiB of plaintext per frame.
7. Inside the frames send the same newline JSON as over Bluetooth, starting with `ClipHello`.
8. Send an empty line every 15 s. The phone drops a link that is silent for 45 s.
9. While the Wi-Fi link is up, send clips on it and do not dial Bluetooth. On failure use Bluetooth.
