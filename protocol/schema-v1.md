# ClipBridge Sync Protocol — Schema v1

Authoritative wire contract, pairing payload, status model, and close codes for ClipBridge v1 (Windows `.NET 10` host ↔ Android 16 client over Tailscale).

---

## 1. Transport, Addressing & Framing

- **Transport:** WebSocket (RFC 6455) over the user's private Tailscale WireGuard mesh (`100.64.0.0/10`).
- **Default endpoint:** `ws://<laptop-tailscale-ipv4>:47651/ws` (default port `47651`).
- **Server binding rule:** Windows listens **exclusively** on its Tailscale IPv4 address. It MUST never bind `0.0.0.0` or LAN/public interfaces.
- **Keepalive:** Protocol-level WebSocket `ping` / `pong` frames every `25` seconds (`25000` ms).
- **Reconnect backoff (Android):** `1s → 2s → 5s → 10s → 30s` max, with immediate trigger on `ConnectivityManager.NetworkCallback` changes.
- **Envelope requirement:** Every JSON text message carries:
  - `"v": 1` (integer)
  - `"type": "<message_type>"` (string)
- **Single active peer session:** One authenticated peer socket is active at a time; a newly authenticated connection cleanly closes any stale previous socket with close code `4005`.

---

## 2. Normalization, Hashing, Limits & Classification

Both platforms MUST implement identical pure text processing (verified against `protocol/test-vectors.json`):

1. **Newline normalization:** Replace `\r\n` and standalone `\r` with `\n` before hashing, UTF-8 byte counting, transmitting, and storing.
2. **Empty / whitespace ignore:** If `normalized.Trim()` is empty, classify as `Ignore` (do not transmit or store).
3. **Max text size:** `524288` UTF-8 bytes (`512 * 1024`). Measure `UTF8.GetByteCount(normalized)` (not UTF-16 character length). If `> 524288`, classify as `TooLarge` (do not transmit; log/notify locally).
4. **Content hash:** Lowercase hexadecimal `SHA-256` of `UTF-8(normalized)`.
5. **Content classification** (evaluated on `trimmed = normalized.Trim()`):
   - **`otp`** (`persist_in_history = false`): Matches `^\d{4,8}$` or `^\d{1,4}[ -]\d{1,4}$` with total ASCII digit count in `4..8`. Sent live via `clip_push` with `seq: null` and **never** persisted to SQLite on either device.
   - **`url`** (`persist_in_history = true`): `trimmed` is a single whitespace-free token that parses as an absolute `http://` or `https://` URI.
   - **`text`** (`persist_in_history = true`): Everything else (including 10-digit phone numbers, alphanumeric codes like `ab1234`, multi-word text containing URLs, passwords, and user IDs).

---

## 3. Pairing QR Payload

Generated on Windows and scanned (or pasted as JSON) on Android:

```json
{
  "v": 1,
  "host": "100.64.0.10",
  "port": 47651,
  "laptop_device_id": "550e8400-e29b-41d4-a716-446655440000",
  "pairing_secret": "<base64-encoded-32-random-bytes>"
}
```

| Field | Type | Description |
| :--- | :--- | :--- |
| `v` | `int` | Must be `1`. |
| `host` | `string` | Windows laptop Tailscale IPv4 address (`100.64.0.0/10`). |
| `port` | `int` | WebSocket port (default `47651`). |
| `laptop_device_id` | `string` | Persistent UUID identifying the Windows device. |
| `pairing_secret` | `string` | Standard Base64 of 32 cryptographically random bytes (256-bit key), stored with DPAPI on Windows and Android Keystore on Android. |

---

## 4. Handshake & HMAC Authentication Flow

### 4.1 `challenge` (Server → Client, immediately on WebSocket connect)

```json
{
  "v": 1,
  "type": "challenge",
  "nonce": "<base64-encoded-32-random-bytes>",
  "server_time_ms": 1735000000000
}
```

### 4.2 `hello` (Client → Server)

```json
{
  "v": 1,
  "type": "hello",
  "device_id": "<phone-uuid>",
  "device_name": "Motorola Edge 50 Neo",
  "timestamp_ms": 1735000000100,
  "nonce": "<echoed-challenge-nonce-base64>",
  "auth_proof": "<lowercase-hex-hmac-sha256>",
  "last_seen_seq_by_peer": {
    "<laptop-device-id>": 42
  },
  "last_cleared_before_ms": 1734990000000
}
```

**HMAC computation:**
- `key` = `base64_decode(pairing_secret)` (32 bytes)
- `message` = `UTF8(device_id + ":" + timestamp_ms + ":" + nonce)`
- `auth_proof` = lowercase hex `HMAC-SHA256(key, message)`

**Server validation rules:**
- `nonce` MUST equal the single-use `nonce` sent in `challenge` for this connection.
- `|server_now_ms - timestamp_ms| <= 300000` (±5 minutes replay/skew window).
- `auth_proof` MUST match using constant-time byte comparison (`FixedTimeEquals` / `MessageDigest.isEqual`).
- On failure, close immediately with `4001`.

### 4.3 `hello_ack` (Server → Client, on successful auth)

```json
{
  "v": 1,
  "type": "hello_ack",
  "device_id": "<laptop-device-id>",
  "server_time_ms": 1735000000120,
  "last_seen_seq_by_peer": {
    "<phone-device-id>": 17
  },
  "last_cleared_before_ms": 1734990000000
}
```

Immediately after `hello_ack`, both peers stream missed persisted history (`history_batch`) and any `clear_unpinned` watermark newer than the peer's cursor.

---

## 5. Sync Messages (Authenticated Session)

### 5.1 `clip_push` (Bidirectional — Live Copy)

Highest-priority message emitted on live clipboard capture or when a user clicks/taps a History item to re-push it.

```json
{
  "v": 1,
  "type": "clip_push",
  "id": "8c1b8b8e-7c5a-4d7f-9b2a-111111111111",
  "seq": 43,
  "origin_device_id": "<sender-device-id>",
  "content_type": "text",
  "persist_in_history": true,
  "text": "normalized text\nwith unix newlines",
  "content_hash": "<lowercase-sha256-hex>",
  "created_at_ms": 1735000001000
}
```

- When `content_type == "otp"`: `persist_in_history` MUST be `false` and `seq` MUST be `null`. Receiver writes to OS clipboard (unless paused) and MUST NOT insert into SQLite.
- When `persist_in_history == true` (`"text"` or `"url"`): `seq` is a monotonic positive integer per `origin_device_id`. Receiver upserts idempotently into SQLite (unless skipped by `clear_unpinned` watermark), writes to OS clipboard (unless paused or duplicate replay), and replies with `ack`.
- **Echo suppression:** Before writing received text to the OS clipboard, receiver records `content_hash` in its `EchoSuppressor` (`2000` ms window).

### 5.2 `ack` (Bidirectional — Persistence & Cursor Confirmation)

```json
{
  "v": 1,
  "type": "ack",
  "id": "8c1b8b8e-7c5a-4d7f-9b2a-111111111111",
  "origin_device_id": "<item-origin-device-id>",
  "seq": 43
}
```

Receiver updates `sync_state.last_acked_seq` for `origin_device_id` to `max(last_acked_seq, seq)`. Replaying a previously persisted `clip_push` returns `ack` again without duplicating the row or re-overwriting the OS clipboard.

### 5.3 `history_batch` (Bidirectional — Offline Catch-Up)

Sent after `hello_ack` to deliver persisted items with `seq > peer.last_seen_seq_by_peer[my_device_id]`.

```json
{
  "v": 1,
  "type": "history_batch",
  "items": [
    {
      "id": "9f2a1c44-4d0e-4f0c-9a00-222222222222",
      "origin_device_id": "<sender-device-id>",
      "seq": 41,
      "content_type": "url",
      "text": "https://example.com/a?b=1",
      "content_hash": "<lowercase-sha256-hex>",
      "created_at_ms": 1734995000000,
      "is_pinned": false
    }
  ]
}
```

- **History-only rule:** Receiver merges `items` into local SQLite idempotently (respecting `last_cleared_before_ms` watermark for unpinned items) and MUST NOT overwrite the current OS clipboard.
- OTPs never appear in `history_batch`.

### 5.4 `item_pin` (Bidirectional)

```json
{
  "v": 1,
  "type": "item_pin",
  "id": "9f2a1c44-4d0e-4f0c-9a00-222222222222",
  "is_pinned": true,
  "updated_at_ms": 1735000002000,
  "origin_device_id": "<sender-device-id>"
}
```

### 5.5 `item_delete` (Bidirectional)

```json
{
  "v": 1,
  "type": "item_delete",
  "id": "9f2a1c44-4d0e-4f0c-9a00-222222222222",
  "deleted_at_ms": 1735000003000,
  "origin_device_id": "<sender-device-id>"
}
```

Sets tombstone `is_deleted = true, deleted_at_ms = ...` locally.

### 5.6 `clear_unpinned` (Bidirectional)

```json
{
  "v": 1,
  "type": "clear_unpinned",
  "cleared_before_ms": 1735000004000,
  "origin_device_id": "<sender-device-id>"
}
```

Receiver deletes/tombstones all local non-pinned items with `created_at_ms <= cleared_before_ms`, preserves all pinned items, and advances `last_cleared_before_ms = max(last_cleared_before_ms, cleared_before_ms)`. Any later `clip_push` or `history_batch` item with `!is_pinned && created_at_ms <= last_cleared_before_ms` is ignored so offline peers never resurrect cleared items.

---

## 6. Connection Status Model

Shared `ConnectionStatus` enum values across Windows and Android:

| Value | Meaning |
| :--- | :--- |
| `Connected` | Authenticated WebSocket session is active over Tailscale. |
| `Reconnecting` | Tailscale interface is up, waiting for peer / reconnecting with backoff. |
| `TailscaleOff` | Tailscale interface (`100.64.0.0/10`) or Tailscale VPN is unavailable/off. |
| `Paused` | User toggled *Pause Sync* on this device (stops outgoing capture/send and incoming OS clipboard overwrites). |

- **Android Shizuku flag:** Android tracks `shizukuActive: Boolean` alongside `ConnectionStatus` in its UI/service state. When `shizukuActive == false`, 0-tap background capture is paused (prompting the user to start Shizuku), while Share Menu / Quick Settings Tile and incoming Windows → Android clipboard writes remain active according to `ConnectionStatus`.

---

## 7. WebSocket Close & Error Codes

| Code | Name | Trigger |
| :--- | :--- | :--- |
| `4001` | `Unauthorized` | Missing/invalid `auth_proof`, nonce mismatch, or `timestamp_ms` outside ±`300000` ms window. |
| `4002` | `UnsupportedVersion` | Message `"v"` is missing or not equal to `1`. |
| `4003` | `Oversized` | WebSocket frame or `text` payload exceeds `524288` UTF-8 bytes (plus protocol envelope overhead). |
| `4004` | `Malformed` | Invalid UTF-8/JSON, unknown/missing `"type"`, missing required fields, or non-`hello` message received before authentication completes. |
| `4005` | `Superseded` | Replaced by a newer authenticated peer connection. |

---

## 8. v2 Extension — Images & Screenshots

v1 handles `"text"`, `"url"`, and `"otp"`. v2 adds `"image"` without breaking v1 text/link sync:
- Older/text-only handlers encountering `"v": 1` with an unknown `content_type` safely ignore the unknown item without dropping the WebSocket connection.

### 8.1 Image Metadata Messages & HTTP Binary Media Lane

- **WS `clip_push` / `history_batch` image fields:**
  - `"content_type": "image"`
  - `"text": ""`
  - `"media_id": "<uuid>"`
  - `"mime_type": "image/png" | "image/jpeg" | "image/webp"`
  - `"byte_size": <long>` (max `15 * 1024 * 1024` bytes)
  - `"width": <int>`
  - `"height": <int>`
  - `"content_hash": "<lowercase-sha256-of-image-bytes>"`
  - `"persist_in_history": true` (on `clip_push`; `history_batch` carries `"is_pinned"`)
- **HTTP Binary Media Lane** (served on the same Tailscale listener port `47651`, routed before WebSocket upgrade):
  - `PUT /media/{media_id}`: uploads raw image bytes (`Content-Type: image/png | image/jpeg | image/webp`), max `15 * 1024 * 1024` bytes (`413` if larger). Verifies optional `X-ClipBridge-Hash` (lowercase hex SHA-256). Writes atomically (`.tmp` → rename). Returns `200 OK` JSON: `{"media_id":"...","byte_size":123,"content_hash":"..."}`.
  - `GET /media/{media_id}`: returns raw image bytes with `Content-Type` header (`404` if missing).
  - **Path validation:** `media_id` MUST match `^[a-fA-F0-9-]{8,64}$` (`400` otherwise; no path traversal).
  - **HMAC authentication (required on every `/media/*` request; `401` on missing/bad/expired):**
    - `X-ClipBridge-Device`: `<device_id>`
    - `X-ClipBridge-Timestamp`: `<epoch_ms>` (skew `±300000` ms)
    - `X-ClipBridge-Auth`: lowercase hex `HMAC-SHA256(base64_decode(pairing_secret), "<device_id>:<METHOD>:/media/<media_id>:<timestamp_ms>")` with uppercase `METHOD` (`PUT`/`GET`), verified in constant time.
- **Upload-before-metadata rule:** Senders persist/upload image bytes to `/media/{media_id}` before emitting WS `clip_push`.
- **Cache pruning:** Non-pinned images older than `30` days or exceeding `200 * 1024 * 1024` bytes (oldest first) are pruned locally. Pinned images are exempt. Deleting an item or `clear_unpinned` removes unreferenced media files from disk.
