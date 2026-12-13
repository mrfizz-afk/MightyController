# OneControll (MightyController)

An open-source Windows + Android remote control, virtual display, virtual camera/mic, AI coding bridge, and PC file explorer suite — built with a **Rust + Slint** Windows PC host and a native **Kotlin + Jetpack Compose** Android client over Wi-Fi, USB (`adb reverse`), or Tailscale.

## Features

### Windows PC Host (`src/`, `ui/`)
- **QR Code, 6-Digit PIN & Smart Connect:** Auto-detects LAN / Tailscale IPs, renders a scannable QR code (`onecontroll://pair?...`), rotates the 6-digit PIN after pairing, persists trusted phones in `%APPDATA%\OneControll\config.json`, and supports Wake-on-LAN.
- **Auto USB `adb reverse` Watchdog (`usb_watchdog.rs`):** Automatically detects USB-connected Android devices and sets up `adb reverse` port forwarding (`7878`).
- **Screen Share & Desktop 2 Extended Display (`screen.rs`, `vdisplay.rs`, `desktop2.rs`):**
  - Streams up to **1080p @ 60fps** using persistent GDI capture + multi-threaded JPEG encoding with `TCP_NODELAY` and flow-controlled frame acks.
  - Creates and extends **Desktop 2** via Parsec Virtual Display Driver (`IddCx`), composites the live Windows cursor, and supports isolated Desktop 2 touch/keyboard input and app launching.
- **Phone as Virtual Mic & Camera (`media.rs`, `vcam.rs`, `vcam/`):**
  - Streams 48 kHz PCM16 phone mic audio (`cpal` + bundled VB-Cable assets) and up to 1080p @ 30/60fps Camera2 frames into a Windows 11 Media Foundation virtual camera COM DLL (`onecontroll_vcam.cpp`) + local `/camera` MJPEG feed.
- **AI Coding & Remote Approvals (`ai_coding.rs`):**
  - Detects running local AI tools (`Antigravity`, `Claude Code`, `Codex`, `Cursor`, `Windsurf`, `Ollama`, `LM Studio`, `llama-swap`, `VS Code`).
  - **Universal AI Hook Bridge (`POST /api/ai-approval`):** One-click hook installer for Claude Code, Cursor, and CLI scripts (`onecontroll-ask.cmd`) with heads-up Android notifications supporting inline **Accept**, **Reject**, and **Custom** text replies.
  - **Direct Phone → PC AI Commands:** Run prompts on `Antigravity` (`agy`), `Claude`, `Codex`, or `Ollama` with **Model** & **Effort** (`Low` / `Mid` / `High`) selection, **Pic / PDF** attachments (`POST /api/ai-attachment`), summarized + expandable results, and persistent markdown/JSON logs (`%LOCALAPPDATA%\OneControll\ai_prompts.json` & `ai_chats/`, `GET /api/ai-coding`).
- **Auto-Discovering AI Credits & Quotas (`ai_quotas.rs`, `ai_trackers.rs`):**
  - Automatically reads local & online AI quotas without refreshing CLI OAuth tokens: **Antigravity** (`agy /usage`), **Claude Code**, **Codex** (`app-server` & session logs), **Command Code**, **WorkBuddy**, **Grok**, **Cline**, **Mistral Vibe**, **Ollama Cloud**, **Z.ai**, **MiniMax**, and **`codexbar`** CLI, plus custom REST/webhook trackers (`POST /api/ai-trackers`).
- **Per-App Audio Mixer (`audio_vol.rs`):** Enumerates all Windows Core Audio render roles (`eConsole`, `eMultimedia`, `eCommunications`), deduplicates multi-process apps, and controls per-app volume and mute alongside Master output.
- **Full PC File Explorer (`files_api.rs`):** Browse all PC drives and Quick Access folders, filter by name/type, sort by name/date/size, create folders, rename, copy, move (including cross-drive), delete, open on PC, download to phone, and upload directly into any folder.
- **Bidirectional Image + Text Clipboard & Notification Bridge (`input.rs`, `server.rs`):** Automatically syncs PC text & screenshots/images with the phone (`GET/POST /api/clipboard/image`), supports **Copy Recent** and **Copy All** in both directions, and bridges Android notifications (`PhoneNotificationListener.kt`) or `POST /api/notify`.

### Android Client (`android-kotlin/`)
- Native **Kotlin + Jetpack Compose** (`dev.onecontroll.phone`) with CameraX/Camera2, OkHttp WebSocket/HTTP, `FileProvider`, and a foreground `LifecycleService` (`OneControllService.kt`).
- **Screens:** Touchpad (resizable trackpad + everyday shortcut keys + dropdowns), Screen (landscape fullscreen + Desktop 2 controls), Mic & Cam (live dB meter & FPS counter), Customizable Stats Studio (accent colors, bars/rings, reorderable widgets, AI Credits, Custom Progress, Desk Clock, Focus Timer), AI Coding & Approvals, Per-App Audio Mixer, PC File Explorer, Clipboard & Alerts, PC Commands, and Connect & Devices.

## Prerequisites

- [Rust](https://www.rust-lang.org/tools/install) (1.85+ for Rust 2024 edition)
- On Windows: Visual Studio Build Tools with the **Desktop development with C++** workload (MSVC linker)
- For the Android app (`android-kotlin/`): Android SDK (compileSdk 35, minSdk 26), JDK 21, and Gradle 8.11+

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
- `src/` — PC host Rust modules:
  - `main.rs` — App entrypoint, Slint UI state sync, and callback wiring
  - `server.rs`, `protocol.rs`, `pairing.rs`, `config.rs` — Axum HTTP/WS server, UDP discovery, JSON/binary protocol, pairing, config
  - `ai_coding.rs`, `ai_quotas.rs`, `ai_trackers.rs` — AI session/hook/prompt bridge, multi-provider quota discovery, tracker engine
  - `files_api.rs` — Full PC drive & file explorer REST API
  - `input.rs`, `audio_vol.rs`, `commands.rs` — Mouse/keyboard/image+text clipboard, per-app Core Audio mixer, command runner
  - `screen.rs`, `vdisplay.rs`, `desktop2.rs` — Screen capture, Parsec VDD virtual display, Desktop 2 window & isolated input engine
  - `media.rs`, `vcam.rs`, `stats.rs`, `usb_watchdog.rs` — Phone mic/camera ingestion, virtual camera SHM controller, system stats, USB `adb reverse` watchdog
- `vcam/` — Windows 11 Media Foundation Virtual Camera COM DLL (`onecontroll_vcam.cpp`)
- `assets/vbcable/` — Bundled VB-Cable installer assets for virtual microphone routing
- `android-kotlin/` — Native Kotlin + Jetpack Compose Android client

## License

See [LICENSE](LICENSE).
