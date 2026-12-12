# Product

<!-- impeccable:product-schema 1 -->

## Platform

adaptive

## Stack

Rust + Slint 1.19 (Windows PC Host first in this repository, followed by Android client in Rust + Slint)

## Users

Personal single-user setup: someone controlling their Windows PC from their Android phone over local Wi-Fi—from the couch, bed, or desk—for quick media, cursor, keyboard, file, and power control without getting up.

## Product Purpose

OneControll turns an Android phone into a fast, unified local-network remote for a Windows PC. Success means pairing once in seconds via QR code or 6-digit PIN, reconnecting automatically on the same Wi-Fi, and reliably controlling mouse/keyboard, sharing screens, transferring files, and triggering PC commands with low latency and zero cloud dependency.

## Positioning

A single lightweight, native Rust + Slint desktop host and Android remote that runs entirely over local Wi-Fi—no cloud accounts, no browser-tab wrappers, and instant reconnection for trusted phones.

## Operating Context

- **Physical scene:** Desk and living-room/bedroom use; often evening or mixed ambient lighting where the PC host sits quietly on a desktop or secondary monitor while the user checks pairing status, active connection, file transfers, or custom commands.
- **Network:** Local home Wi-Fi (LAN only).

## Capabilities and Constraints

### Phase 1 (Current Build — Windows PC Host)
- **Discovery & Pairing:** Local Wi-Fi server with QR code + 6-digit PIN pairing and persistent trusted-device list.
- **Mouse & Keyboard Control:** Low-latency remote cursor movement, clicks, scrolling, and text/key injection via Windows APIs.
- **Screen Share:** Local Wi-Fi screen capture streaming from PC to phone.
- **Local File Share:** Bidirectional file transfer over local Wi-Fi with configurable destination folder and transfer progress/history.
- **Custom PC Commands:** Built-in actions (Lock, Sleep, Shutdown, Restart, Mute/Volume) plus user-defined custom shell commands.
- **Clipboard Sync:** Quick text clipboard sync between PC and phone.

### Deferred to Later Phases
- Windows virtual drivers for **Phone as 2nd Display** (`IddCx`), **Phone as Virtual Mic**, and **Phone as Virtual Camera**.
- Android client app (will be built in Rust + Slint after PC Host core is established).

## Brand Commitments

- **Name:** OneControll
- **Voice:** Direct, clear, utility-first—controls name their exact action and status without marketing fluff.

## Evidence on Hand

- Starting from clean Rust + Slint 1.19 project (`Cargo.toml`, `ui/app-window.slint`, `src/main.rs`).
- Rust toolchain is not yet installed in this environment; code must be clean, idiomatic Rust 2024 + Slint 1.19 ready to build with `cargo run`.

## Product Principles

1. **Local-first & private:** All traffic stays on local Wi-Fi; only explicitly paired phones can send input or run commands.
2. **Instant glanceability:** Connection state, pairing info, and active transfers are visible at a glance without digging through menus.
3. **Safe power & command execution:** Destructive commands (shutdown, restart, custom shell) are clearly labeled and controllable.
4. **Native speed, low overhead:** Minimal CPU/RAM footprint when idle in the background.
