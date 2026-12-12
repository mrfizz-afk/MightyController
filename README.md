# OneControll

A local-network remote control host for Windows built with **Rust** and **[Slint](https://slint.dev/)**, designed to pair with the OneControll Android client over local Wi-Fi.

## Implemented Features (Phase 1 — Windows PC Host)

- **QR Code & 6-Digit PIN Pairing:** Auto-detects your local LAN IP, renders a scannable QR code (`onecontroll://pair?...`), rotates the 6-digit PIN after pairing, and persists trusted phones in `%APPDATA%\OneControll\config.json`.
- **LAN Discovery:** Responds to `ONECONTROLL_DISCOVER` UDP broadcasts on port `7879`.
- **Mouse & Keyboard Control:** Authenticated WebSocket (`/ws?token=...`) driving Windows cursor movement, clicks, scroll, typing, and media/system keys via `enigo` with live permission toggles.
- **Local Wi-Fi Screen Share:** Primary monitor capture (`xcap`) encoded to JPEG frames streamed over the authenticated WebSocket with configurable FPS (15/30/60) and quality (Fast/Balanced/Sharp).
- **Local File Share:** Authenticated HTTP endpoints (`GET/POST /api/files`, `GET /api/files/{filename}`) saving incoming files into `Downloads\OneControll` with path-traversal protection and live transfer tracking.
- **Custom PC Commands:** Whitelisted built-in Windows actions (Lock, Sleep, Restart, Shut Down, Cancel Shutdown) plus an inline custom command builder—only enabled commands can be triggered from the phone.
- **Clipboard Sync:** Bidirectional text clipboard sync between Windows and the connected phone.

## Prerequisites

- [Rust](https://www.rust-lang.org/tools/install) (1.85+ for Rust 2024 edition)
- On Windows: Visual Studio Build Tools with the **Desktop development with C++** workload (MSVC linker)

## Building and Running

```powershell
cargo build
cargo run
```

### Live UI Preview

```powershell
$env:SLINT_LIVE_PREVIEW=1; cargo run --features slint/live-preview
```

## Project Structure

- `ui/app-window.slint` — Main shell with left navigation rail and view routing
- `ui/theme.slint`, `ui/components.slint`, `ui/icons.slint`, `ui/models.slint` — Design system tokens, reusable components, vector icons, and shared structs
- `ui/views/` — `overview.slint`, `remote.slint`, `files.slint`, `commands.slint`
- `src/main.rs` — App entrypoint, Slint UI state sync, and callback wiring
- `src/server.rs` — Axum HTTP/WebSocket LAN server + UDP discovery responder
- `src/protocol.rs` — Shared JSON protocol contract for PC ↔ Android communication
- `src/pairing.rs` — 6-digit PIN, token, and QR-to-`slint::Image` renderer
- `src/input.rs` — Windows mouse/keyboard (`enigo`) and clipboard (`arboard`) integration
- `src/screen.rs` — Monitor capture & JPEG streaming loop (`xcap` + `image`)
- `src/commands.rs` — Safe whitelisted command runner
- `src/config.rs` — Persistent JSON configuration and trusted-device storage
