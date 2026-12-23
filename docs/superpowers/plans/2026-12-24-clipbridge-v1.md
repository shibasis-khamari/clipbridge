# ClipBridge v1 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build ClipBridge v1 — an ultra-lightweight, zero-lag two-way text & link clipboard sync between a Windows laptop and a Motorola Edge 50 Neo (Android 16) over Tailscale, with synced local SQLite history and a transient (non-persisted) live OTP lane.

**Architecture:** A single persistent WebSocket runs inside the user's private Tailscale WireGuard mesh: the Windows `.NET 10` WPF tray app listens exclusively on the Tailscale IP (`47651`), and the native Kotlin Android app connects as a client from a `specialUse` foreground service using Shizuku for 0-tap background capture. Both platforms mirror an identical pure core contract (`TextClassifier`, `EchoSuppressor`, `PairingAuth`, SQLite schema, and `v: 1` JSON sync protocol) verified against a shared `protocol/test-vectors.json` file.

**Tech Stack:** C# / `.NET 10` (WPF, `Microsoft.Data.Sqlite`, `System.Net.WebSockets`, `QRCoder`, xUnit) · Native Kotlin (Android Gradle Plugin 8.x, Jetpack Compose, Room/SQLite, OkHttp WebSocket, `kotlinx.serialization`, Shizuku API `13.1.5`, ZXing/CameraX or manual paste, JUnit).

**Spec:** `docs/superpowers/specs/2026-12-24-clipboard-sync-design.md`

## Global Constraints

- **Target phone:** Motorola Edge 50 Neo, Android 16 (API 36), Hello UI; `minSdk = 34`, `compileSdk = 36`, `targetSdk = 36`.
- **Target desktop:** Windows 11/10, `.NET 10` (`Microsoft.WindowsDesktop.App 10.0.16` runtime already installed).
- **Network binding:** Windows WebSocket server binds **only** to the Tailscale IPv4 (`100.64.0.0/10`, default port `47651`), never `0.0.0.0`.
- **Security:** 256-bit random `pairing_secret` exchanged via QR code; HMAC challenge-response on WebSocket handshake; DPAPI on Windows, Android Keystore/`EncryptedSharedPreferences` on Android. Zero cloud servers, zero analytics, \$0/month.
- **v1 scope:** Text & links only (screenshots/images/files deferred to v2, protocol carries `"v": 1` and `"content_type"`).
- **Sensitive items & OTPs:** Passwords and user IDs **are allowed** to sync and persist (do **not** drop `EXTRA_IS_SENSITIVE`, `ExcludeClipboardContentFromMonitorProcessing`, or `CanIncludeInClipboardHistory = 0`). Trimmed 4–8 ASCII digit OTPs (optional single space or hyphen) sync live with `persist_in_history = false` and are **never** written to SQLite on either device.
- **Retention & limits:** Max `512 * 1024` UTF-8 bytes per text copy; retain up to `1,000` non-pinned items or `90` days (pinned items exempt); echo suppression window `2000` ms after `\r\n` → `\n` normalization; WebSocket ping/pong `25` s; Android reconnect backoff `1, 2, 5, 10, 30` s.
- **Android 16 survival:** `foregroundServiceType="specialUse"` with `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, `POST_NOTIFICATIONS`, `BOOT_COMPLETED`, `Shizuku.addBinderDeadListener` / `addBinderReceivedListener`, `ACTION_USER_PRESENT` queued write retry, Share Menu + Quick Settings Tile fallback.
- **Windows performance:** Event-driven `AddClipboardFormatListener` / `WM_CLIPBOARDUPDATE` (zero polling), dedicated STA thread with 5 `OpenClipboard` retries (`10–80` ms backoff), target ~25–45 MB idle RAM.
- **UX defaults:** Pause Sync stops outgoing capture/send AND incoming clipboard overwrites (per device; catches up History-only on resume); clicking/tapping History copies locally AND pushes live to peer; offline reconnect backlog is History-only; *Clear unpinned* syncs across both devices via `clear_unpinned` watermark; Windows hotkey `Ctrl + Shift + Alt + V`.
- **Shell note:** All local Windows commands use PowerShell 5.1 syntax (`;` not `&&`).

## Review Focus

1. **Unicode, emoji, `\r\n` normalization & UTF-8 byte cap:** Multi-line emoji text copied on Windows with `\r\n` must normalize to `\n` before hashing/size checking so byte cap counts UTF-8 bytes (not UTF-16 `string.Length`) and echo suppression prevents bounce-back loops. → Tested in Tasks 2 & 6.
2. **`clear_unpinned` watermark boundaries & clock skew:** Items with `created_at_ms <= cleared_before_ms` are removed if unpinned and kept if pinned; items with `created_at_ms > cleared_before_ms` survive; reconnecting peers sending older backlog items must **never** resurrect cleared items. → Tested in Tasks 3, 4 & 6.
3. **Duplicate `clip_push` / out-of-order `history_batch` on reconnect:** If a socket drops after persisting before `ack` returns, replaying the same `(origin_device_id, seq)` / `id` must be idempotent (no duplicate DB row, still sends `ack`, does not re-overwrite the clipboard). → Tested in Tasks 3, 4 & 6.
4. **Unauthenticated, malformed, or oversized WebSocket frames:** Bad HMAC, wrong protocol version `v`, invalid JSON, or >512 KB text on `ws://<tailscale-ip>:47651/ws` must be cleanly rejected without crashing, leaking state, or blocking the server/UI. → Tested in Task 4.
5. **Rapid OTP followed by normal copy (plus phone number false-positive guard):** Copying `482910` then `hello` 200 ms later delivers both live in order, persists only `hello`, does not suppress `hello`, and never includes `482910` in reconnect catch-up. Copying `9876543210` (10 digits) or `ab1234` MUST persist in History as `"text"`. → Tested in Tasks 2, 4 & 6.

---

## File Structure

- `docs/superpowers/specs/2026-12-24-clipboard-sync-design.md` — approved design spec.
- `protocol/schema-v1.md` — authoritative wire contract, status enum, and pairing QR JSON format.
- `protocol/test-vectors.json` — canonical test vectors for newline normalization, SHA-256 hash, OTP/URL/size classification, and HMAC proof.
- `windows/ClipBridge.Core/` — pure `.NET 10` library: `Models.cs`, `TextClassifier.cs`, `EchoSuppressor.cs`, `PairingAuth.cs`, `HistoryStore.cs`, `TailscaleDetector.cs`, `SyncEngine.cs`, `ClipBridgeWsServer.cs`, `DiagnosticLog.cs`.
- `windows/ClipBridge.App/` — `.NET 10` WPF tray app: `App.xaml(.cs)`, `Win32ClipboardWatcher.cs`, `SecretStore.cs`, `AutoStartManager.cs`, `GlobalHotkeyManager.cs`, `TrayController.cs`, `HistoryWindow.xaml(.cs)`, `PairingWindow.xaml(.cs)`.
- `windows/ClipBridge.Core.Tests/` — xUnit test suite covering all core components + real WebSocket integration tests.
- `android/app/src/main/aidl/android/content/` — `IClipboard.aidl`, `IOnPrimaryClipChangedListener.aidl` for Android 16 Shizuku access.
- `android/app/src/main/java/com/clipbridge/app/core/` — pure Kotlin `Models.kt`, `TextClassifier.kt`, `EchoSuppressor.kt`, `PairingAuth.kt`, `SyncProtocol.kt`, `DiagnosticLog.kt`.
- `android/app/src/main/java/com/clipbridge/app/data/` — Room `HistoryDatabase.kt`, `HistoryDao.kt`, `HistoryRepository.kt`, `SecurePrefs.kt`.
- `android/app/src/main/java/com/clipbridge/app/clipboard/` — `ClipboardCaptureEngine.kt`, `ShizukuClipboardEngine.kt`, `ClipboardWriter.kt`, `ShareAndTileFallback.kt`.
- `android/app/src/main/java/com/clipbridge/app/service/` — `ClipBridgeService.kt`, `BootReceiver.kt`, `NotificationHelper.kt`.
- `android/app/src/main/java/com/clipbridge/app/ui/` — `MainActivity.kt`, `OnboardingScreen.kt`, `QrScannerScreen.kt`, `HistoryScreen.kt`, `MainViewModel.kt`.
- `android/app/src/test/java/com/clipbridge/app/` — JUnit tests matching Windows core logic + shared `test-vectors.json`.

---

### Task 1: Workspace Init, Toolchain Setup & Shared Protocol Contract

**Files:**
- Create: `C:\Users\shiba\.gemini\antigravity\scratch\clipbridge\.gitignore`
- Create: `C:\Users\shiba\.gemini\antigravity\scratch\clipbridge\protocol\schema-v1.md`
- Create: `C:\Users\shiba\.gemini\antigravity\scratch\clipbridge\protocol\test-vectors.json`

**Interfaces:**
- Produces: Authoritative JSON message shapes (`hello`, `hello_ack`, `clip_push`, `ack`, `history_batch`, `item_pin`, `item_delete`, `clear_unpinned`, `ping`/`pong`), pairing QR payload JSON, exact `ConnectionStatus` values (`Connected`, `Reconnecting`, `TailscaleOff`, `Paused`, `ShizukuStopped`), and deterministic `test-vectors.json` consumed by both Windows and Android tests.

- [ ] **Step 1: Initialize git repo at `C:\Users\shiba\.gemini\antigravity\scratch\clipbridge` and commit the approved spec & plan**

Run: `cd C:\Users\shiba\.gemini\antigravity\scratch\clipbridge; git init; git add docs/; git commit -m "docs: add approved ClipBridge v1 spec and plan"`
Expected: Initial commit created cleanly.

- [ ] **Step 2: Install missing local toolchains (user may approve UAC prompts)**

Run via `winget`:
- `winget install --id Microsoft.DotNet.SDK.10 -e`
- `winget install --id EclipseAdoptium.Temurin.21.JDK -e`
- `winget install --id Tailscale.Tailscale -e`
- `winget install --id Google.PlatformTools -e`
- Android SDK API 36: install `Google.AndroidStudio` OR Android command-line tools + `sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"`.
- Verify: `dotnet --list-sdks` lists `10.x`, `adb version` works, `tailscale version` works, Android SDK `platforms\android-36` exists.

- [ ] **Step 3: Author `.gitignore`, `protocol/schema-v1.md`, and `protocol/test-vectors.json`**

Include in `protocol/schema-v1.md`:
- Every envelope field (`v: 1`, `type`), exact field names from spec Section 5.4, HMAC auth flow (`server` sends `nonce` in HTTP/initial challenge frame OR client signs `HMAC-SHA256(pairing_secret, device_id + ":" + timestamp_ms + ":" + nonce)` inside `hello` with ±5 min replay window — single extra `challenge` message on connect avoids clock-guess hacks!).
- Pairing QR JSON: `{ "v": 1, "host": "<tailscale-ipv4>", "port": 47651, "laptop_device_id": "<uuid>", "pairing_secret": "<base64-32-bytes>" }`.
- Future v2 hook note (`content_type: "image"` + HTTP binary endpoint).

Include in `protocol/test-vectors.json`:
- Cases for `NormalizeNewlines` (`"a\r\nb\rc\n"` → `"a\nb\nc\n"`, emoji multi-line), `ComputeHash` (exact lowercase hex SHA-256 of UTF-8 normalized bytes), `ClassifyContent` (`"482910"` → `otp`, `"123 456"` → `otp`, `"123-456"` → `otp`, `"1234"` → `otp`, `"12345678"` → `otp`, `"123"` → `text`, `"9876543210"` → `text`, `"ab1234"` → `text`, `"https://example.com/a?b=1"` → `url`, `"http://localhost:8080"` → `url`, `"check https://example.com"` → `text`, `"   "` → `ignore`), `IsWithinSizeLimit` (524,288 UTF-8 bytes allowed, 524,289 rejected, emoji boundary), and one canonical HMAC-SHA256 proof vector.

- [ ] **Step 4: Validate `protocol/test-vectors.json` parses cleanly and commit**

Run: `python -c "import json; d=json.load(open(r'protocol/test-vectors.json', encoding='utf-8')); print(list(d.keys()))"`
Expected: Lists vector sections with exit code 0.
Run: `git add .gitignore protocol/; git commit -m "docs: define v1 sync protocol schema and shared test vectors"`

---

### Task 2: Windows Core — Classifier, Echo Suppressor & Pairing Auth

**Files:**
- Create: `windows/ClipBridge.sln`
- Create: `windows/ClipBridge.Core/ClipBridge.Core.csproj` (`net10.0`)
- Create: `windows/ClipBridge.Core/Models.cs`
- Create: `windows/ClipBridge.Core/TextClassifier.cs`
- Create: `windows/ClipBridge.Core/EchoSuppressor.cs`
- Create: `windows/ClipBridge.Core/PairingAuth.cs`
- Create: `windows/ClipBridge.Core.Tests/ClipBridge.Core.Tests.csproj` (xUnit, links `..\..\protocol\test-vectors.json` as content)
- Test: `windows/ClipBridge.Core.Tests/TextClassifierTests.cs`
- Test: `windows/ClipBridge.Core.Tests/EchoSuppressorTests.cs`
- Test: `windows/ClipBridge.Core.Tests/PairingAuthTests.cs`

**Interfaces:**
- Produces:
  - `enum ContentType { Text, Url, Otp }`
  - `enum ClassifyResultKind { Ignore, TooLarge, Accept }`
  - `record ClassifiedText(ClassifyResultKind Kind, ContentType? ContentType, bool PersistInHistory, string NormalizedText, string ContentHash)`
  - `static class TextClassifier`: `MaxBytes = 524288`, `NormalizeNewlines(string raw) -> string`, `ComputeHash(string normalized) -> string`, `Classify(string raw) -> ClassifiedText`
  - `class EchoSuppressor(Func<long> clockMs, long suppressWindowMs = 2000)`: `RecordRemoteWrite(string hash)`, `RecordLocalCopy(string hash)`, `ShouldIgnoreLocalChange(string hash) -> bool`
  - `record PairingPayload(int V, string Host, int Port, string LaptopDeviceId, string PairingSecret)`
  - `static class PairingAuth`: `GenerateSecretBase64() -> string`, `GenerateNonceBase64() -> string`, `ComputeHmacHex(string secretBase64, string deviceId, long timestampMs, string nonceBase64) -> string`, `VerifyHmacConstantTime(string secretBase64, string deviceId, long timestampMs, string nonceBase64, string proofHex, long nowMs, long maxSkewMs = 300_000) -> bool`, `SerializePairingPayload(PairingPayload) -> string`, `TryParsePairingPayload(string json, out PairingPayload? payload) -> bool`

- [ ] **Step 1: Scaffold solution, `ClipBridge.Core`, and `ClipBridge.Core.Tests`**

Run: `cd windows; dotnet new sln -n ClipBridge; dotnet new classlib -n ClipBridge.Core -f net10.0; dotnet new xunit -n ClipBridge.Core.Tests -f net10.0; dotnet sln add ClipBridge.Core ClipBridge.Core.Tests; dotnet add ClipBridge.Core.Tests reference ClipBridge.Core`
Expected: Builds cleanly.

- [ ] **Step 2: Write failing tests in `TextClassifierTests.cs`, `EchoSuppressorTests.cs`, and `PairingAuthTests.cs`**

Assert every vector from `protocol/test-vectors.json`, plus:
- `TextClassifier.Classify` checks UTF-8 byte length (`Encoding.UTF8.GetByteCount(normalized) > 524288` → `TooLarge`, including 4-byte emoji strings where `.Length < 524288` but byte count exceeds `524288`).
- `EchoSuppressor`: remote write suppresses matching hash at `+1999 ms`, allows at `+2001 ms`; **does not** suppress a *different* hash (`"hello"`) arriving `200 ms` after an OTP (`"482910"`).
- `PairingAuth`: valid proof passes; altered nonce, wrong secret, altered timestamp outside `300_000 ms`, and bad JSON fail cleanly.

- [ ] **Step 3: Run tests to verify failure**

Run: `dotnet test windows/ClipBridge.sln`
Expected: FAIL (types not defined).

- [ ] **Step 4: Implement `Models.cs`, `TextClassifier.cs`, `EchoSuppressor.cs`, `PairingAuth.cs`**

- Use `^\d{4,8}$` or `^\d{1,4}[ -]\d{1,4}$` with total digit count in `4..8` for OTP (`PersistInHistory = false`).
- Use `CryptographicOperations.FixedTimeEquals` in `VerifyHmacConstantTime`.
- Use `Uri.TryCreate` requiring single whitespace-free token and scheme `http` or `https` for `ContentType.Url`.

- [ ] **Step 5: Run tests to verify pass and commit**

Run: `dotnet test windows/ClipBridge.sln`
Expected: PASS (0 failures).
Run: `git add windows/ClipBridge.sln windows/ClipBridge.Core windows/ClipBridge.Core.Tests; git commit -m "feat(windows): add core text classifier, echo suppressor, and pairing auth"`

---

### Task 3: Windows Local History Store (SQLite)

**Files:**
- Modify: `windows/ClipBridge.Core/ClipBridge.Core.csproj` (add `Microsoft.Data.Sqlite`)
- Create: `windows/ClipBridge.Core/HistoryStore.cs`
- Test: `windows/ClipBridge.Core.Tests/HistoryStoreTests.cs`

**Interfaces:**
- Consumes: `ContentType`, `ClipItem` from `Models.cs`.
- Produces:
  - `class HistoryStore(string dbPath) : IDisposable`
  - `Initialize()` (creates `items` & `sync_state` tables + indexes matching spec Section 5.7)
  - `AllocateNextSeq(string originDeviceId) -> long`
  - `UpsertItem(ClipItem item) -> UpsertResult` (idempotent on `id` or `(origin_device_id, seq)`; top-item dedup updates `created_at_ms` when `content_hash` matches latest non-deleted item; refuses items with `content_type == Otp` or `created_at_ms <= GetLastClearedBeforeMs()` when unpinned; returns `{ Inserted, Deduplicated, SkippedByWatermark, Item }`)
  - `SetPinned(string id, bool pinned, long updatedAtMs) -> bool`
  - `DeleteItem(string id, long deletedAtMs) -> bool` (sets tombstone `is_deleted = 1, deleted_at_ms`)
  - `ApplyClearUnpinned(long clearedBeforeMs, string originDeviceId) -> int` (deletes/tombstones non-pinned rows with `created_at_ms <= clearedBeforeMs`, updates `max(last_cleared_before_ms)`)
  - `GetLastAckedSeq(string peerDeviceId) -> long` / `AdvanceAckedSeq(string peerDeviceId, long seq)`
  - `GetLastClearedBeforeMs() -> long`
  - `GetMissedItemsSince(string originDeviceId, long afterSeq) -> IReadOnlyList<ClipItem>`
  - `GetLatestItem() -> ClipItem?`
  - `Search(string query, HistoryFilter filter, int limit = 200) -> IReadOnlyList<ClipItem>` (`All`, `Links`, `Pinned`)
  - `PruneRetention(long nowMs, int maxNonPinned = 1000, long maxAgeDays = 90) -> int` (pinned items never pruned)

- [ ] **Step 1: Write failing tests in `HistoryStoreTests.cs`**

Cover using temp SQLite files:
- Persistence across reopen; top-item dedup updates `created_at_ms` without duplicating; older identical copy still inserts.
- Duplicate `id` / `(origin_device_id, seq)` replay is idempotent (no duplicate row).
- Watermark `clear_unpinned`: `created_at_ms <= cleared_before_ms` unpinned deleted; `created_at_ms <= cleared_before_ms` pinned **kept**; `created_at_ms > cleared_before_ms` **kept**; subsequent `UpsertItem` from offline peer with `created_at_ms <= cleared_before_ms` returns `SkippedByWatermark` (never resurrects!).
- OTP refusal: passing `Otp` throws/rejects persistence (double safety net!).
- Retention prunes oldest non-pinned beyond `1000` or `90` days while preserving all pinned items.
- Search filters (`All`, `Links`, `Pinned`) and case-insensitive substring matching.

- [ ] **Step 2: Run tests to verify failure**

Run: `dotnet test windows/ClipBridge.sln --filter HistoryStoreTests`
Expected: FAIL.

- [ ] **Step 3: Implement `HistoryStore.cs`**

Enable WAL mode for low-latency reads/writes alongside UI filtering; run mutations in transactions with parameterized SQL.

- [ ] **Step 4: Run tests to verify pass and commit**

Run: `dotnet test windows/ClipBridge.sln --filter HistoryStoreTests`
Expected: PASS.
Run: `git add windows/ClipBridge.Core windows/ClipBridge.Core.Tests; git commit -m "feat(windows): add SQLite history store with dedup, watermark, and retention"`

---

### Task 4: Windows Sync Engine, Tailscale Detector & WebSocket Server

**Files:**
- Create: `windows/ClipBridge.Core/DiagnosticLog.cs`
- Create: `windows/ClipBridge.Core/TailscaleDetector.cs`
- Create: `windows/ClipBridge.Core/SyncEngine.cs`
- Create: `windows/ClipBridge.Core/ClipBridgeWsServer.cs`
- Test: `windows/ClipBridge.Core.Tests/SyncEngineTests.cs`
- Test: `windows/ClipBridge.Core.Tests/WsServerIntegrationTests.cs`

**Interfaces:**
- Consumes: `TextClassifier`, `EchoSuppressor`, `PairingAuth`, `HistoryStore`.
- Produces:
  - `enum ConnectionStatus { Connected, Reconnecting, TailscaleOff, Paused }`
  - `static class TailscaleDetector`: `DetectTailscaleIpv4() -> string?` (checks `100.64.0.0/10` active NICs first, falls back to `tailscale ip -4` with 2 s timeout), `IsTailscaleAddress(IPAddress ip) -> bool`
  - `class DiagnosticLog(string? filePath = null, int maxLines = 500)`: `Info(string)`, `Warn(string)`, `Error(string)`, `GetRecentLines(int count = 100) -> IReadOnlyList<string>`
  - `class SyncEngine`:
    - Events: `event Action<string, bool>? RemoteClipboardApplyRequested` (`text`, `isLive`), `event Action? HistoryChanged`, `event Action<ConnectionStatus, string>? StatusChanged`
    - Methods: `bool IsPaused { get; set; }`, `HandleLocalClipboardText(string rawText, bool forcePushFromHistory = false)`, `HandleIncomingMessage(string json, Func<string, Task> sendAsync) -> Task`, `BuildCatchUpMessages(string peerDeviceId, long peerLastAckedSeq, long peerClearedBeforeMs) -> IReadOnlyList<string>`, `PinItemAsync(string id, bool pinned)`, `DeleteItemAsync(string id)`, `ClearUnpinnedAsync()`
  - `class ClipBridgeWsServer : IAsyncDisposable`:
    - `StartAsync(IPAddress bindAddress, int port, CancellationToken ct)`
    - `SendJsonAsync(string json, CancellationToken ct)`
    - `RebindOnNetworkChangeAsync(CancellationToken ct)` (subscribes to `NetworkChange.NetworkAddressChanged`, rebinds cleanly if Tailscale IP appears late or changes; **never** falls back to `0.0.0.0`)
    - Single active authenticated peer socket at a time (new authenticated connect replaces stale half-open socket cleanly).

- [ ] **Step 1: Write failing tests in `SyncEngineTests.cs` and `WsServerIntegrationTests.cs`**

Cover:
- Challenge → `hello` (valid HMAC) → `hello_ack` + `history_batch` catch-up (does **not** trigger `RemoteClipboardApplyRequested`).
- Bad HMAC, wrong `v`, malformed JSON, and >512 KB frame rejected cleanly (`WsServerIntegrationTests` using `ClientWebSocket` on loopback test override constructor so tests don't require Tailscale!).
- Live `clip_push` with `persist_in_history = true`: saves in DB, triggers `RemoteClipboardApplyRequested`, emits `ack`, updates echo suppressor.
- Duplicate `clip_push` (same `id` & `seq` replayed): sends `ack`, no duplicate DB row, does **not** fire `RemoteClipboardApplyRequested` a second time.
- Rapid OTP (`482910`) followed by `"hello"` 200 ms later: both fire `RemoteClipboardApplyRequested` in order; only `"hello"` appears in `HistoryStore` and `BuildCatchUpMessages`.
- `IsPaused = true`: ignores `HandleLocalClipboardText` (neither saves nor sends) and suppresses `RemoteClipboardApplyRequested` for live incoming items while allowing backlog History catch-up on resume.
- `ClearUnpinnedAsync` emits `clear_unpinned` watermark and clears non-pinned locally.
- `TailscaleDetector.IsTailscaleAddress` verifies `100.64.0.1` true, `100.127.255.254` true, `192.168.1.5` false, `0.0.0.0` false.

- [ ] **Step 2: Run tests to verify failure**

Run: `dotnet test windows/ClipBridge.sln --filter "SyncEngineTests|WsServerIntegrationTests"`
Expected: FAIL.

- [ ] **Step 3: Implement `DiagnosticLog.cs`, `TailscaleDetector.cs`, `SyncEngine.cs`, `ClipBridgeWsServer.cs`**

Use `System.Net.HttpListener` WebSocket support (zero extra Kestrel bloat — keeps tray app ~25–45 MB idle!). Check `urlPrefix = $"http://{bindIp}:{port}/ws/"` (note: non-admin Windows `HttpListener` may require `netsh` URL ACL — **use `TcpListener` + RFC 6455 minimal upgrade OR Kestrel? Wait: `TcpListener` + small WebSocket framing or `Microsoft.AspNetCore.Server.Kestrel`?!** Better choice: `System.Net.Sockets.TcpListener` bound directly to `bindIp:port` — zero admin privileges, zero `netsh` URL ACL prompt, zero Kestrel bloat, and `WebSocket.CreateFromStream` in .NET handles all RFC 6455 framing/ping/pong natively! Document exact choice cleanly in code!).

- [ ] **Step 4: Run full Windows core tests to verify pass and commit**

Run: `dotnet test windows/ClipBridge.sln`
Expected: PASS.
Run: `git add windows/ClipBridge.Core windows/ClipBridge.Core.Tests; git commit -m "feat(windows): add sync engine, Tailscale detector, and WebSocket server"`

---

### Task 5: Windows WPF Tray App & Pairing UI

**Files:**
- Create: `windows/ClipBridge.App/ClipBridge.App.csproj` (`net10.0-windows`, `UseWPF=true`, `UseWindowsForms=true` for `NotifyIcon`, adds `QRCoder`, references `ClipBridge.Core`)
- Create: `windows/ClipBridge.App/App.xaml` & `App.xaml.cs`
- Create: `windows/ClipBridge.App/Win32ClipboardWatcher.cs`
- Create: `windows/ClipBridge.App/SecretStore.cs`
- Create: `windows/ClipBridge.App/AutoStartManager.cs`
- Create: `windows/ClipBridge.App/GlobalHotkeyManager.cs`
- Create: `windows/ClipBridge.App/TrayController.cs`
- Create: `windows/ClipBridge.App/HistoryWindow.xaml` & `.xaml.cs`
- Create: `windows/ClipBridge.App/PairingWindow.xaml` & `.xaml.cs`

**Interfaces:**
- Consumes: `SyncEngine`, `ClipBridgeWsServer`, `HistoryStore`, `TailscaleDetector`, `PairingAuth`, `DiagnosticLog`.
- Produces: runnable `ClipBridge.App.exe` system-tray utility storing DB/log/secrets under `%LOCALAPPDATA%\ClipBridge\`.

- [ ] **Step 1: Scaffold `ClipBridge.App` and add to `ClipBridge.sln`**

Run: `cd windows; dotnet new wpf -n ClipBridge.App -f net10.0; dotnet sln add ClipBridge.App; dotnet add ClipBridge.App reference ClipBridge.Core; dotnet add ClipBridge.App package QRCoder`

- [ ] **Step 2: Implement clipboard, secrets, auto-start & hotkey helpers**
- `Win32ClipboardWatcher`: hidden message-only window (`HwndSource`) calling `AddClipboardFormatListener` / handling `WM_CLIPBOARDUPDATE` (zero polling). Reads `DataFormats.UnicodeText` only (ignores images/files/empty without clearing peer clipboard). Does **not** filter `ExcludeClipboardContentFromMonitorProcessing` per approved spec. Writes on a dedicated STA thread with 5 retries (`10, 20, 40, 60, 80` ms backoff) on `COMException` / clipboard lock.
- `SecretStore`: `ProtectedData.Protect` / `Unprotect` (`DataProtectionScope.CurrentUser`) for `pairing_secret` and `device_id`.
- `AutoStartManager`: `HKCU\Software\Microsoft\Windows\CurrentVersion\Run\ClipBridge` toggle (default enabled on first run).
- `GlobalHotkeyManager`: `RegisterHotKey` for `Ctrl + Shift + Alt + V` (logs gracefully if already taken).

- [ ] **Step 3: Implement `TrayController`, `HistoryWindow`, `PairingWindow`, and `App.xaml.cs`**
- Single-instance `Mutex("ClipBridge.SingleInstance")`.
- Tray icon rendered dynamically with status dot (Green = Connected, Amber = Reconnecting / Tailscale off, Gray = Paused); tooltip names exact cause (`Connected`, `Reconnecting — laptop/phone unreachable`, `Tailscale off`, `Paused`).
- Context menu: *Open History*, *Pause Sync*, *Pair Phone (QR)*, *Start with Windows*, *Open Diagnostics Log*, *Quit*.
- `HistoryWindow`: instant local SQLite search box, *All / Links / Pinned* filter pills, rows with snippet + Phone/Laptop badge + relative time + *Copy* (copies locally **and** calls `HandleLocalClipboardText(text, forcePushFromHistory: true)`), *Open URL* (for `url`), *Pin*, *Delete*, and *Clear unpinned*.
- `PairingWindow`: displays Tailscale status/IP, renders `PairingPayload` QR code, button to regenerate secret.
- Subtle balloon tip when a >512 KB text copy is skipped.

- [ ] **Step 4: Build & smoke-verify `ClipBridge.App` compiles cleanly and run tests**

Run: `dotnet build windows/ClipBridge.sln -c Release; dotnet test windows/ClipBridge.sln`
Expected: 0 errors, all unit/integration tests pass.
Run: `git add windows/ClipBridge.sln windows/ClipBridge.App; git commit -m "feat(windows): implement WPF tray app, Win32 watcher, pairing QR, and history UI"`

---

### Task 6: Android Project Scaffold, Pure Kotlin Core & Room History

**Files:**
- Create: `android/settings.gradle.kts`, `android/build.gradle.kts`, `android/gradle.properties`, `android/app/build.gradle.kts` (`minSdk = 34`, `compileSdk = 36`, `targetSdk = 36`, Compose, Room, OkHttp, `kotlinx.serialization`, `dev.rikka.shizuku:api:13.1.5`, `dev.rikka.shizuku:provider:13.1.5`, `zxing-android-embedded` or `com.google.zxing:core` + CameraX, Robolectric + JUnit)
- Create: `android/app/src/main/java/com/clipbridge/app/core/Models.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/core/TextClassifier.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/core/EchoSuppressor.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/core/PairingAuth.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/core/SyncProtocol.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/core/DiagnosticLog.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/data/HistoryDatabase.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/data/HistoryDao.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/data/HistoryRepository.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/data/SecurePrefs.kt`
- Test: `android/app/src/test/java/com/clipbridge/app/TextClassifierTest.kt`
- Test: `android/app/src/test/java/com/clipbridge/app/EchoSuppressorTest.kt`
- Test: `android/app/src/test/java/com/clipbridge/app/PairingAuthTest.kt`
- Test: `android/app/src/test/java/com/clipbridge/app/SyncProtocolTest.kt`
- Test: `android/app/src/test/java/com/clipbridge/app/HistoryMergeTest.kt`

**Interfaces:**
- Consumes: `protocol/schema-v1.md` and `protocol/test-vectors.json` (copied or Gradle source-dir referenced directly!).
- Produces: exact Kotlin counterparts matching Tasks 2–3 (`TextClassifier.classify(raw)`, `EchoSuppressor`, `PairingAuth`, `SyncProtocol` encode/decode/handshake, `HistoryRepository` with identical `items` / `sync_state` schema, top-item dedup, watermark, OTP refusal, and retention).

- [ ] **Step 1: Scaffold Android Gradle project (`minSdk = 34`, `compileSdk = 36`, `targetSdk = 36`)**

Ensure `gradle-wrapper` is generated (using installed Gradle or Android Studio) and `build.gradle.kts` enables `buildFeatures { aidl = true; compose = true }` and KSP for Room.

- [ ] **Step 2: Write failing JUnit tests (`TextClassifierTest`, `EchoSuppressorTest`, `PairingAuthTest`, `SyncProtocolTest`, `HistoryMergeTest`)**

Load `../../protocol/test-vectors.json` directly so Windows and Android verify byte-for-byte identical outputs for normalization, SHA-256 hash, OTP/URL/size classification, and HMAC proof. Mirror watermark, duplicate replay, rapid OTP→text, and retention assertions from Task 3.

- [ ] **Step 3: Run tests to verify failure**

Run: `cd android; .\gradlew.bat testDebugUnitTest`
Expected: FAIL (classes missing).

- [ ] **Step 4: Implement core Kotlin & Room data layer**

`SecurePrefs` uses Android Keystore (`AES/GCM/NoPadding` key) wrapping `SharedPreferences` (avoid deprecated `EncryptedSharedPreferences` warnings on API 36!) to persist `pairing_payload`, `phone_device_id`, `is_paused`, and `onboarding_done`.

- [ ] **Step 5: Run tests to verify pass and commit**

Run: `cd android; .\gradlew.bat testDebugUnitTest`
Expected: PASS.
Run: `git add android/; git commit -m "feat(android): scaffold API 36 project, shared core logic, and Room history"`

---

### Task 7: Android 16 Clipboard Engine (Shizuku + Auto-Rebind + Write Retry + Fallbacks)

**Files:**
- Create: `android/app/src/main/aidl/android/content/IClipboard.aidl`
- Create: `android/app/src/main/aidl/android/content/IOnPrimaryClipChangedListener.aidl`
- Create: `android/app/src/main/java/com/clipbridge/app/clipboard/ClipboardCaptureEngine.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/clipboard/ShizukuClipboardEngine.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/clipboard/ClipboardWriter.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/clipboard/ShareAndTileFallback.kt`

**Interfaces:**
- Consumes: `TextClassifier`, `EchoSuppressor`, `DiagnosticLog`.
- Produces:
  - `interface ClipboardCaptureEngine`: `start(onTextCaptured: (String) -> Unit, onStatusChanged: (Boolean, String) -> Unit)`, `stop()`, `val isActive: Boolean`
  - `class ShizukuClipboardEngine(context: Context, log: DiagnosticLog) : ClipboardCaptureEngine`
  - `class ClipboardWriter(context: Context, echoSuppressor: EchoSuppressor, log: DiagnosticLog)`: `writeLiveText(text: String, hash: String)`, `flushPendingOnUnlock()`, `unregister()`
  - `ShareCaptureActivity` (handles `ACTION_SEND` `text/plain`), `SendClipboardTileService` (Quick Settings Tile launching translucent foreground capture activity).

- [ ] **Step 1: Add AIDL stubs matching Android 16 (`callingPackage`, `attributionTag`, `userId`, `deviceId`)**

Verify `IClipboard.aidl` method signatures against Android 16 (API 36) AOSP order (`setPrimaryClip`, `clearPrimaryClip`, `getPrimaryClip`, `getPrimaryClipDescription`, `hasPrimaryClip`, `addPrimaryClipChangedListener`, `removePrimaryClipChangedListener`).

- [ ] **Step 2: Implement `ShizukuClipboardEngine`**
- Register `Shizuku.addBinderReceivedListener` and `Shizuku.addBinderDeadListener` for automatic re-attachment whenever Shizuku starts/restarts (zero app reopen!).
- Wrap `ServiceManager.getService("clipboard")` via `ShizukuBinderWrapper`, call `addPrimaryClipChangedListener` and `getPrimaryClip` with `callingPackage = "com.android.shell"`, `attributionTag = null`, `userId = 0`, `deviceId = 0` (`Context.DEVICE_ID_DEFAULT`); guard `Build.VERSION.SDK_INT` / reflective fallback so minor signature mismatches log cleanly to `DiagnosticLog` instead of crashing.
- Do **not** skip `ClipDescription.EXTRA_IS_SENSITIVE` (passwords/user IDs allowed per user spec).
- On `SecurityException` or missing permission, transition cleanly to `isActive = false` (`"Shizuku stopped"` / `"Shizuku permission needed"`).

- [ ] **Step 3: Implement `ClipboardWriter` with `ACTION_USER_PRESENT` unlock retry**
- Records hash in `EchoSuppressor.recordRemoteWrite(hash)` **before** calling `ClipboardManager.setPrimaryClip`.
- If `KeyguardManager.isKeyguardLocked` or `setPrimaryClip` throws/fails while locked, store the latest pending `(text, hash)` and apply it automatically when `ACTION_USER_PRESENT` fires.
- If a write still fails while unlocked, emit a lightweight one-tap `"Copy from Laptop"` notification callback (never silently lose a live copy).

- [ ] **Step 4: Implement `ShareAndTileFallback` (`ShareCaptureActivity` + `SendClipboardTileService`)**

Translucent theme activity reads clipboard / `EXTRA_TEXT` on window focus gain (`onWindowFocusChanged(true)`), forwards to `ClipBridgeService` send intent, shows brief toast `"Sent to laptop"`, and calls `finish()` immediately.

- [ ] **Step 5: Compile debug build and commit**

Run: `cd android; .\gradlew.bat assembleDebug`
Expected: BUILD SUCCESSFUL.
Run: `git add android/app/src/main; git commit -m "feat(android): add Shizuku Android 16 capture, unlock write retry, and share/tile fallback"`

---

### Task 8: Android `specialUse` Foreground Service, Auto-Reconnect & Boot Recovery

**Files:**
- Modify: `android/app/src/main/AndroidManifest.xml`
- Create: `android/app/src/main/java/com/clipbridge/app/service/NotificationHelper.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/service/BootReceiver.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/service/ClipBridgeService.kt`

**Interfaces:**
- Consumes: `SyncProtocol`, `HistoryRepository`, `SecurePrefs`, `ShizukuClipboardEngine`, `ClipboardWriter`, `DiagnosticLog`.
- Produces: running `ClipBridgeService` exposing `StateFlow<ServiceUiState>` (connection status, pinpoint reason string, Shizuku active flag, paused flag) and actions `ACTION_START`, `ACTION_PAUSE_TOGGLE`, `ACTION_SEND_MANUAL`, `ACTION_PUSH_HISTORY_ITEM`, `ACTION_PIN`, `ACTION_DELETE`, `ACTION_CLEAR_UNPINNED`, `ACTION_RECONNECT_NOW`.

- [ ] **Step 1: Declare permissions & components in `AndroidManifest.xml`**
- `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `CAMERA` (for optional QR scan).
- `<service android:name=".service.ClipBridgeService" android:foregroundServiceType="specialUse" android:exported="false">` with `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Persistent personal clipboard sync over Tailscale"/>`.
- `<receiver android:name=".service.BootReceiver">` for `ACTION_BOOT_COMPLETED`.
- `<queries>` for `moe.shizuku.privileged.api` and `com.tailscale.ipn` so status checks work under Android 16 package visibility.

- [ ] **Step 2: Implement `NotificationHelper`, `BootReceiver`, and `ClipBridgeService`**
- Low-priority silent persistent channel showing `"ClipBridge · Connected"` (or exact dropped link: `"Tailscale off"`, `"Laptop unreachable"`, `"Auto-capture paused — start Shizuku"`, `"Paused"`) with *Pause/Resume* action and tap-to-open-Shizuku when Shizuku is stopped.
- OkHttp WebSocket client with `pingInterval = 25s`, challenge → `hello` HMAC auth, cursor catch-up (`history_batch` → History only), live `clip_push` → `ClipboardWriter`, `ack` tracking, and `1, 2, 5, 10, 30` s exponential backoff.
- `ConnectivityManager.NetworkCallback` (listening to Wi-Fi, Cellular, and VPN transport changes) triggers immediate reconnect on network switches or Proton VPN toggle-off.
- Checks Tailscale interface (`100.64.0.0/10`) to distinguish `TailscaleOff` vs `Reconnecting` (`Laptop unreachable`).

- [ ] **Step 3: Build & run unit tests, then commit**

Run: `cd android; .\gradlew.bat testDebugUnitTest assembleDebug`
Expected: PASS & BUILD SUCCESSFUL.
Run: `git add android/app/src/main; git commit -m "feat(android): add specialUse foreground service, auto-reconnect, and boot recovery"`

---

### Task 9: Android Jetpack Compose UI (Onboarding, QR Scanner & History Screen)

**Files:**
- Create: `android/app/src/main/java/com/clipbridge/app/ui/MainViewModel.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/ui/OnboardingScreen.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/ui/QrScannerScreen.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/ui/HistoryScreen.kt`
- Create: `android/app/src/main/java/com/clipbridge/app/ui/MainActivity.kt`

**Interfaces:**
- Consumes: `ClipBridgeService` actions + `HistoryRepository` Flow + `SecurePrefs` + `Shizuku` permission request + `DiagnosticLog`.
- Produces: complete sideloadable Android APK (`app-debug.apk`).

- [ ] **Step 1: Implement `MainViewModel` & `OnboardingScreen`**
5-step live checklist with direct launch buttons:
1. Tailscale installed & active (checks `100.64.0.0/10` + opens Tailscale).
2. Pair with Windows laptop (QR scanner or manual JSON/string paste).
3. Shizuku running & permission granted (`Shizuku.requestPermission` + open Shizuku button).
4. Battery optimization exclusion (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` + short reminder for Shizuku & Tailscale).
5. Notification permission (`POST_NOTIFICATIONS`).

- [ ] **Step 2: Implement `QrScannerScreen` & `HistoryScreen`**
- `QrScannerScreen`: CameraX + ZXing decode (with paste-text fallback if camera denied).
- `HistoryScreen`: compact status header (`Connected / Laptop unreachable / Tailscale off / Paused` + tappable `Shizuku Active / Paused` pill), Pause Sync toggle, search bar, *All / Links / Pinned* chips, History list (tap row = copy locally **and** push live to laptop, *Open URL* for links, *Pin*, *Delete*, swipe-to-delete), *Clear unpinned* (with confirm dialog), overflow actions (*Re-pair*, *Diagnostics log*).

- [ ] **Step 3: Wire `MainActivity`, compile APK, run all Android tests, and commit**

Run: `cd android; .\gradlew.bat testDebugUnitTest assembleDebug`
Expected: PASS & `app\build\outputs\apk\debug\app-debug.apk` produced.
Run: `git add android/app/src/main; git commit -m "feat(android): add Compose onboarding, QR pairing, and history UI"`

---

### Task 10: Real-Device End-to-End Verification Matrix & Release Packaging

**Files:**
- Create: `scripts/publish-windows.ps1` (`dotnet publish windows/ClipBridge.App -c Release -r win-x64 --self-contained false -o dist/windows`)
- Create: `docs/verification-checklist.md` (manual test log filled with actual Motorola Edge 50 Neo + Windows results)

- [ ] **Step 1: Build Windows Release & install Android APK onto Motorola Edge 50 Neo via `adb install -r` (or direct sideload)**
- [ ] **Step 2: Complete one-time setup (Tailscale signed in on both, Shizuku started via Wireless Debugging, QR paired, battery exclusions set, Windows auto-start on)**
- [ ] **Step 3: Verify core behavior & Android 16 clipboard hooks on the real phone**
  - Confirm `ShizukuClipboardEngine` attaches cleanly on Android 16 (record exact `IClipboard` signature used if adjusted!).
  - Confirm Windows → Android `setPrimaryClip` surfaces immediately on Gboard paste strip (locked & unlocked).
  - Copy text, link, password, and OTP (`482910`) in both directions; confirm OTP pastes live and is **absent** from History on both devices; confirm password/link/text persist on both.
  - Copy a multi-line emoji string (`line1\r\n🔥\r\nline2`): zero echo loop.
  - Copy >512 KB text: stays local, subtle warning shown, normal text still instant.
  - Measure latency (<200 ms typical), Windows idle RAM (~25–45 MB), idle CPU (~0%).
- [ ] **Step 4: Execute the full 5-scenario Auto-Sync Verification Matrix (zero manual Sync/Send taps)**
  1. App swiped away from Recents (screen on & screen off).
  2. Wi-Fi ↔ mobile data (4G/5G) switch.
  3. Laptop sleep → wake.
  4. Phone reboot → ClipBridge auto-start + Shizuku Wireless Debugging restart → automatic listener re-attach.
  5. Proton VPN turned ON → copy locally → Proton VPN turned OFF → automatic reconnect & History-only catch-up.
  - Also verify *Clear unpinned* while peer is offline syncs watermark cleanly without touching pinned items, and *Pause Sync* stops both capture and overwrites.
- [ ] **Step 5: Fix any device-specific quirk discovered, record results in `docs/verification-checklist.md`, run both test suites, and commit**

Run: `dotnet test windows/ClipBridge.sln; cd android; .\gradlew.bat testDebugUnitTest; cd ..; git add scripts/ docs/verification-checklist.md; git commit -m "chore: add release publish script and v1 verification results"`
