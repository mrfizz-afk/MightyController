# Product

<!-- impeccable:product-schema 1 -->

## Platform

adaptive

## Stack

- **Windows PC Host:** Rust (2024 edition) + Slint 1.19 + Axum + Windows APIs / Media Foundation / Parsec VDD
- **Android Client:** Native Kotlin + Jetpack Compose + CameraX + OkHttp (`android-kotlin/`)

## Users

Personal single-user setup: someone controlling their Windows PC from their Android phone over local Wi-Fi—from the couch, bed, or desk—for quick media, cursor, keyboard, file, virtual peripheral, and power control without getting up.

## Product Purpose

OneControll turns an Android phone into a fast, unified local-network remote for a Windows PC. Success means pairing once in seconds via QR code or 6-digit PIN, reconnecting automatically on the same Wi-Fi, and reliably controlling mouse/keyboard, sharing screens (including Desktop 2), streaming phone mic/camera, monitoring system stats, transferring files, and triggering PC commands with low latency and zero cloud dependency.

## Positioning

A lightweight, native desktop host and Android remote that runs entirely over local Wi-Fi—no cloud accounts, no browser-tab wrappers, and instant reconnection for trusted phones.

## Operating Context

- **Physical scene:** Desk and living-room/bedroom use; often evening or mixed ambient lighting where the PC host sits quietly on a desktop or secondary monitor while the user checks pairing status, active connection, file transfers, or custom commands.
- **Network:** Local home Wi-Fi (LAN only).

## Capabilities and Constraints

### Implemented (Windows PC Host + Android Kotlin Client)
- **Discovery & Pairing:** Local Wi-Fi server with UDP discovery, QR code + 6-digit PIN pairing, and persistent trusted-device list.
- **Mouse, Keyboard & Volume Control:** Low-latency remote cursor movement (relative & absolute), clicks, scrolling, text/key injection, and master volume/media controls.
- **Screen Share & Virtual 2nd Display (Desktop 2):** Local Wi-Fi screen capture streaming with FPS/quality controls, Parsec Virtual Display Driver (`IddCx`) management, and non-intrusive Desktop 2 window & isolated input routing.
- **Phone as Virtual Mic & Camera:** 48 kHz PCM16 mic streaming (with VB-Cable routing support) and CameraX JPEG streaming to a Windows 11 Media Foundation virtual camera (`OneControll Camera`) + `/camera` MJPEG preview.
- **System Stats Monitor:** Live CPU, GPU, RAM, disk, and network throughput telemetry with Portrait Dock mode on Android.
- **Local File Share:** Bidirectional file transfer over local Wi-Fi with configurable destination folder and transfer progress/history.
- **Custom PC Commands:** Built-in actions (Lock, Sleep, Shutdown, Restart, Cancel Shutdown) plus user-defined custom shell commands.
- **Clipboard Sync:** Quick text clipboard sync between PC and phone.

## Brand Commitments

- **Name:** OneControll
- **Voice:** Direct, clear, utility-first—controls name their exact action and status without marketing fluff.

## Evidence on Hand

- PC host compiles cleanly with `cargo check` / `cargo test --no-run` (`rustc 1.100.1`).
- Android client lives in `android-kotlin/` (Gradle project, `compileSdk 35`, `minSdk 26`).

## Product Principles

1. **Local-first & private:** All traffic stays on local Wi-Fi; only explicitly paired phones can send input or run commands.
2. **Instant glanceability:** Connection state, pairing info, and active transfers are visible at a glance without digging through menus.
3. **Safe power & command execution:** Destructive commands (shutdown, restart, custom shell) are clearly labeled and controllable.
4. **Native speed, low overhead:** Minimal CPU/RAM footprint when idle in the background.
