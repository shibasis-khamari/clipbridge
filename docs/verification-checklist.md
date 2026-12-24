# ClipBridge v1 — Real-Device Verification Checklist

**Target Phone:** Motorola Edge 50 Neo — Android 16 (API 36), Hello UI  
**Target Laptop:** Windows 10/11 (`.NET 10` runtime installed)  
**APK:** `android/app/build/outputs/apk/debug/app-debug.apk`  
**Windows Release:** `dist/windows/ClipBridge.App.exe` (via `scripts/publish-windows.ps1`)

---

## One-Time Setup

- [ ] **Tailscale on Windows:** Launch Tailscale, sign in, confirm an IPv4 in `100.64.0.0/10` (`tailscale ip -4`).
- [ ] **Tailscale on Phone:** Install Tailscale from Play Store, sign into the **same** account, confirm connected.
- [ ] **Shizuku on Phone:** Install Shizuku, enable **Developer Options → Wireless Debugging**, pair & tap **Start** in Shizuku.
- [ ] **Install ClipBridge APK on Phone:**
  - Via USB/Wireless ADB: `adb install -r android\app\build\outputs\apk\debug\app-debug.apk`
  - Or copy `app-debug.apk` to the phone and install directly.
- [ ] **Launch ClipBridge on Windows:** Run `dist\windows\ClipBridge.App.exe` → right-click tray icon → **Pair Phone (QR)** (verify **Start with Windows** is checked).
- [ ] **Complete Android Onboarding (5 steps):**
  - [ ] Tailscale active
  - [ ] Scan QR code (or paste setup JSON)
  - [ ] Grant Shizuku permission
  - [ ] Exclude **ClipBridge**, **Shizuku**, and **Tailscale** from battery optimization
  - [ ] Allow notifications (`POST_NOTIFICATIONS`)

---

## Core Behavior Checks (Android 16 + Windows)

- [ ] **Shizuku `IClipboard` binding:** Phone status pill shows `Shizuku Active` (no `IllegalAccessException` or signature mismatch in Diagnostics Log).
- [ ] **Phone → Laptop (0 taps):** Copy text & a link on phone → `Ctrl + V` immediately on Windows (<200 ms typical).
- [ ] **Laptop → Phone (0 taps):** Copy text & a link on Windows → Gboard clipboard suggestion strip shows it immediately on phone (both unlocked and after lock → unlock).
- [ ] **Password & user ID persistence:** Copy password/user ID (including from a password manager if flagged `EXTRA_IS_SENSITIVE`) → syncs live AND appears in History on both devices.
- [ ] **Transient OTP lane:** Copy `482910` (and `123 456`) → pastes live on the other device, **absent** from History on both devices; copy `9876543210` (10-digit phone number) → saved in History.
- [ ] **Rapid OTP → normal copy:** Copy `482910`, then `hello` ~200 ms later → both paste live in order; only `hello` appears in History.
- [ ] **Multi-line emoji & echo suppression:** Copy `line1\r\n🔥\r\nline2` on Windows → zero bounce-back echo loop; hashes match cleanly.
- [ ] **512 KB cap:** Copy >512 KB text → stays local, subtle notice shown, normal copies stay instant; tapping a large (~400 KB) History item copies & pushes cleanly without `TransactionTooLargeException`.
- [ ] **History tap/click copy + push:** Tap older History item on phone → copies locally AND lands on Windows clipboard; click on Windows → lands on phone clipboard.
- [ ] **Clear unpinned watermark:** Pin one item, copy two unpinned, disconnect peer, tap *Clear unpinned*, reconnect → pinned item survives on both, unpinned items stay cleared (never resurrected).
- [ ] **Pause Sync:** Toggle Pause on phone → outgoing capture stops and incoming live overwrite stops; resume → offline non-OTP copies catch up into History only.
- [ ] **Share Menu & QS Tile fallback:** Stop Shizuku → notification switches to *Auto-capture paused — start Shizuku*; Share → ClipBridge and Quick Settings Tile still send on 1 tap.
- [ ] **Windows footprint:** Check Task Manager while idle (expect ~25–45 MB RAM, ~0% CPU) and verify `Ctrl + Shift + Alt + V` opens History.

---

## Auto-Sync Verification Matrix (Zero Manual Sync/Send Taps)

- [ ] **1. App swiped away from Recents:** Screen on AND screen off — copy both directions still works automatically.
- [ ] **2. Wi-Fi ↔ mobile data (4G/5G) switch:** Switch networks → reconnects automatically and syncs live.
- [ ] **3. Laptop sleep → wake:** Copy on phone while laptop sleeps → wake laptop → History catches up automatically without overwriting laptop's current clipboard.
- [ ] **4. Phone reboot:** Restart phone → ClipBridge auto-starts via `BOOT_COMPLETED` → tap notification to restart Shizuku via Wireless Debugging → ClipBridge re-attaches automatically with zero app reopen.
- [ ] **5. Proton VPN toggle:** Turn Proton VPN ON → copy locally on phone → turn Proton VPN OFF → Tailscale restores, reconnects automatically, and missed items appear in History.

---

## Sign-off Notes

- Tested Date: _Pending_
- Observed `IClipboard` signature / Hello UI quirks: _Pending_
- Measured typical latency & Windows idle RAM: _Pending_
