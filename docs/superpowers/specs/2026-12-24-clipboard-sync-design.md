# ClipBridge — Design Document (v1)

**Date:** 2026-12-24  
**Status:** Ready for Approval  
**Target Workspace (upon approval):** `C:\Users\shiba\.gemini\antigravity\scratch\clipbridge\`

---

## 1. Intent & The Why

Connect a personal **Motorola Edge 50 Neo (Android 16)** and **Windows laptop** so copy-and-paste feels like one shared device, anywhere over the internet, with zero noticeable lag:

- Copy text or a link on the **phone** → automatically lands on the **Windows clipboard**, ready for `Ctrl + V` with zero extra taps or app switching.
- Copy text or a link on the **laptop** → automatically lands on the **Android clipboard**, immediately suggested above the keyboard (e.g., Gboard clipboard chip) with zero app switching.
- Copied items (including passwords and user IDs, over the private Tailscale connection) are saved in a **History** view on both devices — even if never pasted — so past copies are always easy to grab later.
- **OTPs** still sync live to the other device's clipboard for immediate pasting, but are **not saved in History** so they don't clutter it.
- Works automatically in the background across Wi-Fi and mobile data without manual reconnecting or performance drag.

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals (v1)
1. **Auto-connect everywhere:** Background connection between Android and Windows over **Tailscale**, reconnecting automatically when waking from sleep or switching Wi-Fi ↔ mobile data.
2. **Zero-tap two-way text & link sync:** Copy on either device → available to paste on the other in under ~100–200 ms on normal networks, with no foreground app switching required.
3. **Saved synced History:** Local SQLite history on both devices storing copied text, links, passwords, and user IDs (searchable, pin/favorite, delete, clear unpinned, tap/click to copy back & push).
4. **Transient OTP lane:** OTP-like codes sync live to the peer's clipboard without persisting into SQLite History on either device.
5. **Offline catch-up:** Copies made while the other device is offline/asleep (or while Proton VPN temporarily pauses Tailscale) stay in local history and automatically sync into the peer's history once both are online again.
6. **Future-ready protocol:** Frame messages cleanly with a typed schema so **screenshots & images (v2)** can plug into a separate transfer lane without breaking v1 text sync.

### Non-Goals (explicitly out of v1)
- **Screenshots, images, and general file transfers** — deferred to v2 (Tailscale's built-in Taildrop covers ad-hoc file sending immediately in the meantime).
- **Support for older Android versions (Android 13 and below), iOS, macOS, or Linux.**
- **Multi-user accounts, cloud databases, web dashboards, or Play Store distribution.**
- **Full cloud-hosted relay server** (not needed under Option 1 / Tailscale).
- **Hiding Android 16's system privacy toast** ("App pasted from your clipboard") — OS-enforced without root.

### Anti-Goals (failures even if it technically works)
- **Noticeable lag, UI freezes, or clipboard lockups** on Windows (e.g., apps failing to paste because the watcher holds `OpenClipboard` open).
- **Heavy RAM/CPU or battery drain:** no polling loops for clipboard detection, no Electron/heavy JS runtime on Windows, no Flutter/RN VM idling on Android.
- **Echo loops:** writing a received item triggering an infinite phone ↔ laptop ping-pong copy loop.
- **Silent data loss:** losing non-OTP copies made offline.
- **Unannounced manual steps:** requiring the user to open the app and press "Sync" or "Send" during normal use.

---

## 3. Constraints & Target Environment

- **Target Phone:** **Motorola Edge 50 Neo**, **Android 16 (API 36)**, Hello UI (near-stock Android).
  - **Background clipboard rule:** Android 16 blocks background apps from reading the clipboard unless focused, default IME, or using shell privileges via **Shizuku**.
  - **Shizuku restart:** Android 16 includes built-in **Wireless Debugging**, so Shizuku restarts right on the phone (no USB cable) in ~10 seconds after a reboot. While Shizuku isn't running, ClipBridge degrades cleanly to a 1-tap Share Menu / Quick Settings Tile and shows a prompt to restart Shizuku.
  - **Foreground service type (Android 14–16):** Use `foregroundServiceType="specialUse"` (with the required `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` manifest property) instead of `dataSync` so the OS does not terminate the background socket under Android 15/16's 6-hour `dataSync` foreground-service limit.
  - **Notifications:** Request `POST_NOTIFICATIONS` (Android 13+) during onboarding so the persistent status notification and Shizuku-paused prompt are visible.
  - **Sensitivity masking:** Android 13–16 tags sensitive copies with `ClipDescription.EXTRA_IS_SENSITIVE`; per user preference, ClipBridge **still syncs and saves** flagged passwords/user IDs (and does not filter them out unless the user enables an optional future toggle).
  - **Battery survival:** Hello UI is lighter than MIUI/HyperOS, but onboarding still requests battery-optimization exclusion for ClipBridge, Shizuku, and Tailscale.
- **Single Android VPN slot (Proton VPN):** User uses Proton VPN occasionally. While Proton VPN is ON on Android, Android disconnects Tailscale and live sync pauses automatically; non-OTP copies stay in local history and catch up as soon as Proton VPN is turned off. *(On Windows, Proton VPN split tunneling/strict mode may similarly pause Tailscale temporarily.)*
- **Current Machine Tooling (discovered before design):**
  - Installed: `.NET 10` runtime (`Microsoft.NETCore.App 10.0.16`, `Microsoft.WindowsDesktop.App 10.0.16`), Java 23, Node 22, Python 3.14, Git.
  - Missing (must be installed during setup): `.NET 10 SDK` (for compiling the Windows app), Android Studio or Android SDK (API 36) + JDK 17/21 (for Gradle/AGP), `adb`, `Tailscale` (Windows + Android), `Shizuku` (Android).
- **No paid services:** \$0/month using Tailscale's free personal plan.

---

## 4. Approaches Considered

| Approach | Summary | Trade-offs | Outcome |
| :--- | :--- | :--- | :--- |
| **Option 1: Direct Private Link via Tailscale** | Native Windows tray app + native Kotlin Android app (Shizuku) talking over a persistent WebSocket inside the user's Tailscale private mesh network. Local SQLite history on both devices. | Fastest direct link, \$0/month, zero server to host/maintain, WireGuard encryption built in, unlimited free bandwidth for v2 images. Trade-off: requires Tailscale installed & enabled on both devices (pauses when Proton VPN is turned on); both devices must be online together to exchange offline backlog. | **Selected by user** |
| **Option 2: Direct Wi-Fi + E2EE Relay Server** | Same native apps; LAN direct when together, tiny deployed WebSocket relay (e.g., Cloudflare Workers + Durable Objects) over the internet. | No VPN slot conflict with Proton VPN, passes strict UDP-blocking Wi-Fi, buffers offline copies while peer sleeps. Trade-off: requires hosting/maintaining a relay, custom E2EE/auth code, and watching free-tier quotas (especially for v2 images). | Not selected |
| **Option 3: Built-in P2P Hole-Punching (WebRTC/STUN)** | Direct NAT traversal without Tailscale or payload relay. | Avoids installing Tailscale, but 4G/5G CGNAT frequently breaks hole-punching, drains battery on Wi-Fi↔mobile handoffs, and usually needs a TURN relay fallback anyway. | Rejected |

*(Also rejected earlier: polling a cloud database — lag, battery waste, privacy exposure; browser/PWA app — cannot monitor OS clipboards in the background.)*

---

## 5. System Architecture & Decisions

### 5.1 Decisions Confirmed by User
- **Devices:** Motorola Edge 50 Neo (Android 16) + Windows laptop, personal sideloaded use.
- **Transport:** **Option 1 (Tailscale)**.
- **v1 scope:** **Text & links only**; screenshots/images deferred to v2.
- **UX:** Automatic background connection, 0-tap copy-paste both ways, and saved History even if not pasted.
- **Passwords, user IDs & OTPs:** Passwords and user IDs **are allowed** to sync and save in History; **OTPs** sync live for pasting but are **not saved in History**.

### 5.2 Our Calls *(flag for user check during approval)*
- **Tech stack:**
  - **Windows:** C# / `.NET 10` + **WPF** (matches the `.NET 10` Windows Desktop runtime already installed; needs only `.NET 10 SDK`). Event-driven `AddClipboardFormatListener` / `WM_CLIPBOARDUPDATE` (0% idle CPU), `Microsoft.Data.Sqlite`, single tray icon, target ~25–45 MB RAM idle.
  - **Android:** Native **Kotlin**, Jetpack Compose, Room/SQLite, OkHttp WebSocket, `specialUse` Foreground Service, Shizuku API (`dev.rikka.shizuku:api` + `provider`). `minSdk = 34`, `compileSdk = 36`, `targetSdk = 36` (focused cleanly on modern Android 14–16 APIs and the Motorola Edge 50 Neo).
- **Project name:** `ClipBridge`.
- **OTP detection rule:** Trim copied text; classify as OTP (`persist_in_history = false`) if it consists of **4–8 ASCII digits**, optionally separated by a single space or hyphen (e.g., `123456`, `123 456`, `123-456`). 10-digit phone numbers, URLs, and strings containing letters are treated as normal text/links and saved in History. *(Only skipped from SQLite History — still pushed live to the peer's clipboard!)*
- **Pause Sync behavior:** Per-device toggle that immediately pauses **both outgoing clipboard capture/send and incoming clipboard overwrites** (so nothing copied while paused is recorded or sent, and your clipboard is not overwritten). Non-OTP items copied on the *other* device while paused catch up into **History only** once resumed.
- **Clicking/tapping a History item:** Copies locally **and pushes live** to the other device's clipboard (updating `created_at_ms` so it moves to the top without creating a duplicate row), making it seamless to reuse an older copy on either device.
- **Offline/reconnect backlog behavior:** Strictly **History-only** — reconnecting never unexpectedly overwrites the user's current clipboard with stale offline copies. Only live `clip_push` messages received while connected overwrite the clipboard.
- **Clear unpinned:** Available on **both** Windows and Android, and **synced across both devices** using a single `clear_unpinned` watermark event (`cleared_before_ms`) rather than flooding up to 1,000 individual tombstones.
- **History retention:** Keep up to **1,000 non-pinned items** or **90 days** (whichever comes first) locally on each device; **pinned items** are never auto-pruned.
- **Max v1 text size:** **512 KB** per copy (larger pastes stay local with a subtle notification so accidental giant log dumps never lag sync).
- **Windows global hotkey:** `Ctrl + Shift + Alt + V` to open History (avoids colliding with built-in `Win + V`).
- **Windows password-manager formats:** Because the user explicitly opted to save passwords/user IDs over this private connection, do **not** drop `ExcludeClipboardContentFromMonitorProcessing` / `CanIncludeInClipboardHistory = 0` or `EXTRA_IS_SENSITIVE` by default. *(Security note: these values will sit in plaintext inside each device's local SQLite database; both devices are the user's personal devices. An optional "Ignore sensitive flags" toggle can be added in settings later if ever wanted.)*

### 5.3 Network & Pairing Topology
- **Windows listens:** Lightweight WebSocket server bound exclusively to the **Tailscale interface IP** (detected via `tailscale ip -4` or `100.64.0.0/10` NIC enumeration; default port `47651`). Never binds `0.0.0.0`, so nothing on public/café Wi-Fi can reach it. The Windows app monitors `NetworkChange.NetworkAddressChanged` and automatically rebinds if the Tailscale interface comes up late at boot or changes IP.
- **Windows auto-start:** Enabled by default during onboarding so the tray app launches silently on every Windows sign-in without manual intervention.
- **Android connects:** One persistent WebSocket client connection (`ws://<laptop-tailscale-ip>:47651/ws`) over the WireGuard-encrypted Tailscale mesh.
- **Pairing & Auth:**
  - First run on Windows generates a random 256-bit `pairing_secret` and `device_id`, displayed as a **QR code** (`{ host, port, laptop_device_id, pairing_secret }`).
  - Android scans the QR code (with manual string paste fallback), generates `phone_device_id`, and stores `pairing_secret` in Android Keystore / `EncryptedSharedPreferences`; Windows stores it with DPAPI.
  - WebSocket handshake validates an HMAC challenge-response using `pairing_secret`, preventing unauthorized local/tailnet processes from injecting clipboard items.
- **Keepalive & fast reconnect:**
  - WebSocket ping/pong every 25 s.
  - Android uses `ConnectivityManager.NetworkCallback` to trigger immediate reconnect on Wi-Fi ↔ 5G switches or VPN up/down events.
  - Backoff: 1 s → 2 s → 5 s → 10 s → 30 s max while Tailscale is unreachable.

### 5.4 Sync Protocol (v1 Text & Links, v2-Extensible)
JSON messages over WebSocket, each with `"v": 1` and `"type"`:

1. **`hello` / `hello_ack`** (auth + cursor exchange on every connect)
   - Sends `device_id`, HMAC proof, `last_seen_seq_by_peer`, and `last_cleared_before_ms`.
   - Peer responds with missed `history_item`, `item_pin`, `item_delete`, and `clear_unpinned` events newer than those cursors.
2. **`clip_push`** (live copy — highest priority)
   - `{ v: 1, type: "clip_push", id: "<uuid>", seq: <monotonic long | null for transient>, origin_device_id, content_type: "text" | "url" | "otp", persist_in_history: bool, text, content_hash: "<sha256>", created_at_ms }`
   - If `persist_in_history` is `true` (`text`/`url`): receiver saves to SQLite, writes live to OS clipboard, and returns **`ack`** (`{ type: "ack", id, seq }`).
   - If `persist_in_history` is `false` (`otp`): receiver writes live to OS clipboard immediately, **never writes to SQLite**, and sender never adds it to local SQLite either (so OTPs also never appear in reconnect catch-up).
3. **`history_batch`** (offline catch-up on reconnect)
   - Streams persisted items (`persist_in_history = true`) created while offline. Receiver merges idempotently into SQLite **without** overwriting the current OS clipboard.
4. **`item_pin` / `item_delete` / `clear_unpinned`** (state updates synced across both devices)
   - `clear_unpinned` carries `{ v: 1, type: "clear_unpinned", cleared_before_ms, origin_device_id }`; receiver removes all non-pinned items with `created_at_ms <= cleared_before_ms` and stores the watermark so offline catch-up never resurrects cleared items.
5. **v2 hook:** Future screenshots/images introduce `content_type: "image"` with metadata pointing to a separate HTTP/binary transfer endpoint on the same Tailscale port — keeping v1 text sync completely unaffected.

### 5.5 Echo-Loop Prevention & Clipboard Edge Cases
- **Echo suppression:** Before writing received text to the local OS clipboard, store `last_remote_hash = sha256(normalized_text)` and `suppress_until = now + 2000 ms`. Ignore OS clipboard-changed events matching `last_remote_hash` within that window (or matching the immediately preceding local hash).
- **Line-ending normalization:** Normalize `\r\n` → `\n` before hashing, transmitting, and storing; convert cleanly on Windows write when appropriate.
- **Non-text & empty copies:** Ignore empty/whitespace-only copies and non-text clipboard formats in v1 (copying an image on Windows never wipes the phone's clipboard).
- **Windows `OpenClipboard` contention:** Dedicated STA thread with up to 5 short retries (10–80 ms backoff) so locks held by Excel/browsers/Snipping Tool never freeze or crash the app.
- **Link detection:** Classify trimmed single-token `http://` or `https://` strings as `content_type = "url"`.

### 5.6 Android 16 Shizuku Auto-Capture & Fallback
- **Primary (0-tap) mode — Shizuku:**
  - App requests Shizuku permission once during onboarding (`Shizuku.requestPermission`).
  - Accesses system `IClipboard` via Shizuku (`uid 2000` / `com.android.shell`), targeting Android 16's 4/5-argument signatures (`callingPackage`, `attributionTag`, `userId`, `deviceId = Context.DEVICE_ID_DEFAULT`) for `addPrimaryClipChangedListener` and `getPrimaryClip` — isolated behind a `ClipboardCaptureEngine` interface so API 34/35/36 differences stay encapsulated and verifiable on the actual Motorola Edge 50 Neo.
  - **Shizuku auto-rebind:** Register `Shizuku.addBinderDeadListener` and `Shizuku.addBinderReceivedListener` so if Shizuku restarts or drops, ClipBridge re-attaches its clipboard listener automatically without reopening the app.
- **Background survival & boot recovery:**
  - Register a `BOOT_COMPLETED` receiver to relaunch the `specialUse` Foreground Service automatically after every phone restart. (If Shizuku itself stopped on reboot, the persistent notification links straight to Shizuku so it restarts in ~10 s via Wireless Debugging; no USB cable needed. Optional post-v1 enhancement: auto-starting Shizuku on boot via Wireless Debugging + an automation app.)
  - Exclude **ClipBridge**, **Shizuku**, and **Tailscale** from Android battery optimization during onboarding.
- **Fallback (Shizuku stopped after reboot):**
  - Persistent notification switches to `"Auto-capture paused — start Shizuku (Tap to open)"`.
  - **Share Menu** ("Send to Laptop") and **Quick Settings Tile** ("Send Clipboard") stay functional immediately via a brief translucent activity for foreground clipboard read access.
- **Windows → Android write (with lock-screen retry):**
  - Foreground service calls `ClipboardManager.setPrimaryClip(...)` directly on receiving a live `clip_push` (placing it straight onto Gboard's paste suggestion chip). Verify direct background `setPrimaryClip` behavior on the Motorola Edge 50 Neo / Android 16 early during implementation.
  - If Android 16 / Hello UI refuses a clipboard write while the phone is locked or screen-off, queue the latest pending live write and automatically retry on `ACTION_USER_PRESENT` (unlock) — falling back to a lightweight one-tap "Copy" notification only if a write still fails while unlocked.

### 5.7 Local History Storage
- **Schema (identical logical model in Windows SQLite & Android Room):**
  - `items`: `id` (UUID PK), `origin_device_id`, `seq` (BIGINT, monotonic per origin), `content_type` (`text` | `url`), `text`, `content_hash`, `created_at_ms`, `is_pinned` (bool), `is_deleted` (tombstone bool), `deleted_at_ms`.
  - `sync_state`: `peer_device_id` (PK), `last_acked_seq` (BIGINT), `last_cleared_before_ms` (BIGINT).
- **Top-item dedup:** Copying text identical to the most recent persisted item updates its `created_at_ms` instead of creating a duplicate row.
- **Transient OTP guarantee:** OTP items bypass `items` completely on both devices.

### 5.8 UI Surfaces (Minimal, Fast, Uncluttered)
- **Windows:**
  - **System Tray icon** with status dot (Green = Connected, Amber = Reconnecting / Tailscale off, Gray = Paused).
  - Context menu: *Open History*, *Pause Sync*, *Pair Phone (QR)*, *Start with Windows*, *Quit*.
  - **History Window** (tray click or `Ctrl + Shift + Alt + V`): instant search box, *All / Links / Pinned* filter pills, rows with preview snippet + source badge (Phone / Laptop) + timestamp + hover actions (*Copy*, *Open URL*, *Pin*, *Delete*), plus *Clear unpinned*.
  - **First-run / Pairing screen:** Detects Tailscale install/status, shows Tailscale IP, renders pairing QR code.
- **Android:**
  - Single compact **Jetpack Compose** screen: status header (*Connected / Waiting for Laptop / Tailscale Off* + tappable *Shizuku Active / Paused* pill), Pause Sync toggle, search bar, *All / Links / Pinned* chips, History list (tap to copy & push, *Open URL*, *Pin*, *Delete*, swipe-to-delete), and *Clear unpinned* action.
  - **Onboarding checklist:** (1) Tailscale installed & signed in, (2) Scan Windows QR code, (3) Grant Shizuku permission, (4) Exclude ClipBridge/Shizuku/Tailscale from battery optimization, (5) Allow notifications (`POST_NOTIFICATIONS`).
  - **Persistent low-priority silent notification:** `"ClipBridge · Connected"` with *Pause / Resume* quick action.
  - **Status diagnostics (both apps):** Tray tooltip and Android status header always name the exact dropped link (`Tailscale off`, `Shizuku stopped`, `Laptop unreachable`, or `Paused`) backed by a compact local diagnostic log so the user never has to guess or tap Sync blindly.

---

## 6. Failure Modes & Behavior

| Scenario | Expected Behavior |
| :--- | :--- |
| Laptop goes to sleep / restarts | Android shows *Reconnecting — laptop unreachable*, keeps capturing non-OTP items into History. When laptop wakes and tray app auto-starts, Android reconnects via `NetworkCallback`/backoff and syncs backlog into History only. |
| User turns Proton VPN ON on Android | Tailscale disconnects; app shows *Paused — Tailscale off*, keeps capturing locally. When Proton VPN turns OFF, Tailscale restores and history catches up automatically. |
| Shizuku stopped after phone reboot | `BOOT_COMPLETED` restarts ClipBridge automatically; notification shows *Auto-capture paused — start Shizuku* (tap opens Shizuku for ~10 s Wireless Debugging start). `addBinderReceivedListener` re-attaches automatically with no app reopen. Share Menu & Quick Settings Tile still send on 1 tap; Windows → Android stays live. |
| Android blocks clipboard write while locked | Pending live write is queued and automatically applied on `ACTION_USER_PRESENT` (unlock); if a write fails even while unlocked, posts a lightweight one-tap "Copy" fallback notification. |
| App swiped away from Recents / Doze idle | `specialUse` Foreground Service + battery-optimization exclusion keeps the socket and listener alive without hitting Android 15/16's 6-hour `dataSync` cap. |
| Silent disconnect or misconfiguration | Tray icon & Android status header pinpoint the exact dropped link (`Tailscale off`, `Shizuku stopped`, `Laptop unreachable`, or `Paused`) backed by a compact local diagnostic log so the user never has to guess or mash Sync. |
| Windows clipboard locked by another app | Retry up to 5 times with brief backoff; never block UI thread or crash. |
| User copies an OTP (`482910`) | Sent live to peer clipboard (`Ctrl + V` / Gboard chip works immediately); **not** saved in History on either device. |
| User copies huge 5 MB text blob | Skipped with subtle notification/log; normal copies stay instant. |
| User hits *Clear unpinned* while peer is offline | Clears locally and records `cleared_before_ms` watermark; peer clears its matching unpinned items on reconnect and pinned items stay untouched. |

### Auto-Sync Verification Matrix (Required Before Calling v1 Done)
On the actual **Motorola Edge 50 Neo (Android 16)** + **Windows laptop**, verify zero manual "Sync/Send" taps across all of:
1. App swiped away from Recents (screen on & screen off).
2. Wi-Fi ↔ mobile data (4G/5G) switch.
3. Laptop sleep → wake.
4. Phone reboot → ClipBridge auto-start + Shizuku restart → automatic listener re-attach.
5. Proton VPN turned ON → copied locally → Proton VPN turned OFF → automatic reconnect & catch-up.

---

## 7. Left to the Builder
- Exact NuGet / Gradle dependency patch versions and project layout inside `clipbridge/`.
- Visual styling details (colors, spacing, icons, OS-matched light/dark theme).
- Exact `ClipboardCaptureEngine` Shizuku implementation (`UserService` vs `ShizukuBinderWrapper` + AIDL stubs) validated on the user's Motorola Edge 50 Neo / Android 16.
- Unit test setup (xUnit on .NET + JUnit on Kotlin covering protocol framing, OTP classification, echo suppression, watermark clearing, and SQLite/Room merge) plus real-device end-to-end verification checklist.
- Publish/install scripts (e.g., `.NET` Release publish + Android debug/release APK install via `adb` or direct sideload).
