# MightyControl (`MightyController`)

A cross-device **Windows PC + Android** remote control, virtual display, virtual gamepad, phone mirror, virtual camera/mic, system & wireless battery monitor, AI coding bridge, and bidirectional file explorer suite — built with a **Rust + Slint** Windows PC host (`v0.4.0`) and a native **Kotlin + Jetpack Compose** Android client over **Wi-Fi**, **USB (`adb reverse`)**, or **Tailscale**.

---

## Features

### 1. Virtual Gamepad (`PS5`, `Xbox`, `Nintendo Switch`)
Turn your phone into a **120Hz low-latency wireless PC controller** with real vibration feedback (`gamepad.rs`, `GamepadScreen.kt`):
- **3 Console Skins & Layouts:** **PS5** (`✕ ○ □ △`, `L1/R1`, `L2/R2`, `Create/Opt/PS`), **Xbox** (`A B X Y`, `LB/RB`, `LT/RT`, `View/Menu/Xbox`), and **Nintendo Switch** (`B A Y X`, `L/R`, `ZL/ZR`, `−/+/Home` with automatic Nintendo-to-XInput face-button remapping).
- **120Hz Binary Protocol & ViGEmBus:** Streams compact 14-byte binary state frames (`0x05`) to **Xbox 360 (`XInput+Rumble`)** or **DualShock 4 (`DS4 Native`)** virtual controllers on Windows, with a 1-click **Install ViGEmBus** helper in PC Settings.
- **Real Game Rumble & Tactile Haptics:** Forwards PC game force-feedback (`0x06`) to Android continuous `VibrationEffect.createWaveform` (`USAGE_MEDIA` / `USAGE_GAME`) + button press haptics.
- **Gyro Aiming:** Optional `Sensor.TYPE_GYROSCOPE` tilt-to-Right-Stick micro-aiming for FPS and racing games.
- **Immersive Fullscreen & Independent Per-Control HUD Editor:** Hides the Android status/navigation bars (`displayCutoutPadding`), and lets you tap **Edit HUD** to independently drag-reposition, resize (**Size 65%–150%**), and fade (**Alpha 30%–100%**) every individual control cluster (`D-Pad`, `Left Stick`, `Right Stick`, `Face Buttons`, `LT/LB`, `RT/RB`, `Menu Strip`), plus **Stick Deadzone** and **Test Rumble**.

### 2. Phone Mirror & Remote Control (PC ↔ Phone)
View and control your Android phone directly from the Windows PC client (`phone_mirror.rs`, `PhoneScreenStreamer.kt`, `OneControllAccessibilityService.kt`):
- **15 / 30 / 60 FPS Live Streaming (`480p`, `720p`, `1080p`):** Decoupled async `MediaProjection` JPEG cast over WebSocket (`0x04`) with pipelined raw/PNG ADB fallback and a live **FPS counter**.
- **Multi-ADB Device Dropdown:** Automatically detects all connected USB, Wireless ADB, and emulator (`MuMu`) targets and lets you switch between them from a dropdown.
- **Resizable Preview & Display-Only Fullscreen:** Quick `S / M / L` presets, bottom-right corner drag-resize handle, automatic **Landscape orientation** adaptation, and a **Fullscreen (`Esc`)** display-only overlay with floating nav controls (`Back`, `Home`, `Recents`, `Rotate`).
- **Sub-5ms Touch & Exact Mapping:** Aspect-correct coordinate mapping with a visual touch-ripple dot, mouse-wheel scrolling, persistent `adb shell` stdin pipe, optional **MightyControl Fast Touch** (`AccessibilityService` `<5ms` gestures over WebSocket), clipboard paste/typing, screenshot-to-PC, 1-click APK installer, and `scrcpy` launcher.

### 3. Precision Touchpad, Keyboard & Per-App Audio
- **Jitter-Free Trackpad:** `400–2400 DPI` sensitivity dropdown, velocity-adaptive exponential smoothing + noise deadzone, 120Hz send coalescing, resizable height, 2-finger scroll, 2-finger tap right-click, and 3-finger tap middle-click.
- **Clean Dropdowns:** Everyday keys (`Enter`, `Backspace`, `Tab`, `Win`, etc.) plus separate **Keyboard** and **Volume & Media** dropdowns.
- **Per-App Audio Mixer (`audio_vol.rs`):** Directly inside Touchpad's **Volume** dropdown and Stats' **Landscape Dock** — enumerates Windows Core Audio sessions (`eConsole`, `eMultimedia`, `eCommunications`), switches audio output devices, and controls Master + per-app volume/mute with flicker-free sliders.

### 4. Screen Share & Desktop 2 Extended Display
- **Up to 1080p @ 60fps (`screen.rs`):** Persistent GDI capture + multi-threaded JPEG encoding with `TCP_NODELAY` and flow-controlled `ScreenAck` frames, plus landscape fullscreen mode on the phone.
- **True Extended Display (`vdisplay.rs`, `desktop2.rs`):** Creates and extends **Desktop 2** via Parsec Virtual Display Driver (`IddCx`), carries the live Windows cursor across monitor edges, and isolates phone touch/keyboard input and app launches to Desktop 2.

### 5. Phone as PC Virtual Camera & Microphone
- **1080p @ 30/60fps Virtual Webcam (`media.rs`, `vcam.rs`, `vcam/`):** Streams Camera2 frames with live FPS counter, zoom, torch, front/rear switch, and rotation into Windows 11 Media Foundation (`onecontroll_vcam.dll`) and Windows 10 DirectShow (`onecontroll_vcam_dshow.dll`) virtual camera COM DLLs + `/camera` MJPEG endpoint.
- **48 kHz Virtual Mic:** Streams PCM16 phone mic audio with a live **dB voice meter** (`cpal` + bundled VB-Cable assets).

### 6. System Stats, Wireless Battery Monitor & Landscape Dock
- **Customizable Stats Studio & Landscape Dock (`stats.rs`, `StatsScreen.kt`):** CPU, GPU, RAM, VRAM, multi-drive disk usage, network speeds, temperatures, Desk Clock, Now Playing media mini-player, Audio Output Switcher, **Per-App Audio Mixer dropdown**, Custom Progress goals, and **Macro Pad Dock** on scroll.
- **Wireless Device Battery Monitor (`wireless_battery.rs`):** Tracks Bluetooth/HID wireless headphones, mice, keyboards, and controllers with compact names, drain history, and custom low-battery alerts.

### 7. AI Coding Bridge, Approvals & Auto-Discovering Quotas
- **Remote AI Approvals & Prompts (`ai_coding.rs`):** Detects local AI tools (`Antigravity`, `Claude Code`, `Codex`, `Cursor`, `Windsurf`, `Ollama`, `LM Studio`, `VS Code`), installs hooks (`POST /api/ai-approval`) for inline phone **Accept / Reject / Custom** notifications, and lets you send prompts (with **Model**, **Effort**, **Pic/PDF** attachments, and **Reply-in-thread** chat history).
- **Auto-Discovering AI Credits & Quotas (`ai_quotas.rs`, `ai_trackers.rs`):** Automatically tracks **Antigravity**, **Claude Code**, **Codex**, **Cline**, **Grok**, **Mistral Vibe**, **Ollama Cloud**, **Z.ai**, **MiniMax**, **`codexbar`**, and custom REST/webhook trackers.

### 8. Unified Macro Pad, Bidirectional File Explorer & Clipboard Bridge
- **Macro Pad & Dock:** Combines built-in PC power/media/system actions and custom commands with customizable visible buttons, icon size, column count, destructive-action confirmation, and landscape Dock mode.
- **Two-Way File Share (`files_api.rs`, `phone_fs`):** Browse all PC drives from your phone **and** browse all phone storage from your PC — search/filter, sort, mkdir, rename, copy, move, delete, download, and upload.
- **Image + Text Clipboard & Notification Sync:** Bidirectional text + image clipboard history (`Copy Recent` / `Copy All`) and Android notification forwarding (`PhoneNotificationListener.kt`).
- **Themes & Pairing:** QR code + rotating 6-digit PIN + Wake-on-LAN + Auto USB `adb reverse` watchdog (`usb_watchdog.rs`), plus 6 themes (Graphite, Midnight AMOLED, Slate, Nord, Daylight Light, Warm Paper), custom accent colors, light/dark mode, and optional PC ↔ Phone theme sync.

---

## Prerequisites

- [Rust](https://www.rust-lang.org/tools/install) (1.85+ for Rust 2024 edition)
- **Windows:** Visual Studio Build Tools with **Desktop development with C++** (MSVC linker)
- **Virtual Gamepad (optional):** [Nefarius ViGEmBus](https://github.com/nefarius/ViGEmBus/releases) (1-click install available inside **PC Settings → Virtual Gamepad**)
- **Android Client (`android-kotlin/`):** Android SDK (compileSdk 35, minSdk 26), JDK 21, and Gradle 8.11+

## Building and Running

### PC Host
```powershell
cargo build --release
cargo run --release
```

### Live UI Preview (Development)
```powershell
$env:SLINT_LIVE_PREVIEW=1; cargo run --features slint/live-preview
```

### Android Client
```powershell
cd android-kotlin
gradle assembleRelease --no-daemon
```
The release APK is output to `android-kotlin/app/build/outputs/apk/release/app-release.apk`.

## Project Structure

- `ui/` — Slint desktop UI (`app-window.slint`, `theme.slint`, `components.slint`, `views/`)
- `src/` — PC host Rust modules (`main.rs`, `server.rs`, `protocol.rs`, `gamepad.rs`, `phone_mirror.rs`, `screen.rs`, `vdisplay.rs`, `desktop2.rs`, `media.rs`, `vcam.rs`, `stats.rs`, `wireless_battery.rs`, `audio_vol.rs`, `ai_coding.rs`, `ai_quotas.rs`, `ai_trackers.rs`, `files_api.rs`, `input.rs`, `commands.rs`, `pairing.rs`, `config.rs`, `usb_watchdog.rs`)
- `vcam/` — Windows Virtual Camera COM DLLs (`onecontroll_vcam.cpp` for Win 11 MF, DirectShow for Win 10)
- `assets/` — App icons and bundled VB-Cable installer assets
- `android-kotlin/` — Native Kotlin + Jetpack Compose Android client (`dev.onecontroll.phone`)

## License

See [LICENSE](LICENSE).
