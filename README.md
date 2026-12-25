# ClipBridge

Seamless, private, two-way clipboard and image sync between a **Windows** PC and an **Android (14–16)** phone over **Tailscale** — with local synced history, transient OTP handling, and zero cloud servers.

## Features

- **Real-time two-way text & link sync:** Copy text or URLs on either device and paste immediately on the other over your private Tailscale WireGuard network (`100.64.0.0/10`, default port `47651`).
- **Screenshot & image sync (v2):**
  - Windows clipboard images (PNG, JPEG, BMP, DIB/CF_DIB) automatically sync to Android.
  - Android screenshots (`ScreenshotWatcher` via `MediaStore`) and copied image URIs sync to Windows (`image/*`, WebP auto-transcoded to PNG/JPEG, `<= 15 MB` cap).
  - Includes Android **Share → ClipBridge**, a **Send Clipboard** Quick Settings tile, and a one-tap notification fallback when OEM `FileProvider` restrictions block background shell reads.
- **Transient OTP lane:** 4–8 digit numeric OTP codes sync live to the peer clipboard for instant pasting without being written to persistent SQLite history.
- **Synced local history:**
  - Windows (`SQLite` + WPF history window + system tray status icon & `Ctrl+Shift+Alt+V` shortcut).
  - Android (`Room` + Jetpack Compose UI with distinct Phone/Laptop color coding, clickable links, Pin/Copy/Delete buttons, and 40% swipe-to-delete).
- **Offline catch-up:** Offline non-OTP copies stay queued locally and catch up automatically once both devices reconnect over Tailscale.
- **Security by design:**
  - Windows binds strictly to its Tailscale IPv4 address (never `0.0.0.0`).
  - Mutual HMAC-SHA256 challenge-response handshake (`pairing_secret` exchanged via QR code / setup JSON, persisted with Windows DPAPI and Android `EncryptedSharedPreferences`/Keystore).
  - Echo-loop suppression prevents phone ↔ laptop ping-pong copies.

## Repository Structure

```text
clipbridge/
├── windows/                 # .NET 10 solution (ClipBridge.Core, ClipBridge.App WPF/Tray, Tests)
├── android/                 # Android Kotlin/Compose app (API 34–36, Shizuku UserService, Room)
├── protocol/                # Wire contract (schema-v1.md) & cross-platform test-vectors.json
├── scripts/                 # Windows Release publish helper (publish-windows.ps1)
└── docs/                    # Design specification and implementation plans
```

## Build & Test

### Windows (.NET 10 SDK)

```powershell
# Run unit & integration tests
dotnet test windows/ClipBridge.sln -c Release

# Publish standalone executable to dist/windows/
powershell -ExecutionPolicy Bypass -File scripts/publish-windows.ps1
```

### Android (JDK 21 + Android SDK API 36)

```powershell
cd android
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
```

## Setup

1. Install and sign in to **Tailscale** on both your Windows PC and Android phone (`100.64.0.0/10` active on both).
2. Run `ClipBridge.App.exe` on Windows (appears in the system tray).
3. Install the Android debug/release APK and complete the onboarding checklist:
   - Grant **Shizuku** permission (for background clipboard monitoring on Android 14–16).
   - Allow **Notifications**, **Screenshots (`READ_MEDIA_IMAGES`)**, and **Unrestricted Battery** for reliable background sync.
   - Scan the QR code from Windows tray → **Pair Phone**.
4. *(Recommended on Android)* Enable **Always-on VPN** for Tailscale in Android VPN settings (leaving *Block connections without VPN* off) so Wi-Fi ↔ 5G transitions remain seamless.
