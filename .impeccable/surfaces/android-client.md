# Surface Brief: OneControll Android Client (`android-client/ui/app-window.slint`)

- **Scope:** Android Phone Client (Rust + Slint 1.19; runs natively on Android via `slint::android` and as a 390×844 desktop simulator for rapid testing)
- **Mode:** Operate (code-led, inheriting OneControll's established matte-graphite + signal-teal visual world from `DESIGN.md`)
- **Audience:** Single user controlling their Windows PC from the couch, bed, or desk with one hand on an Android phone over local Wi-Fi.
- **Job:** Auto-discover or pair via 6-digit PIN, control PC mouse/keyboard/media, view live screen share, exchange files, and trigger whitelisted PC commands safely.

## Direction contract

- **THESIS:** A thumb-first Material 3 local remote where the touchpad, media strip, and whitelisted PC actions sit within natural one-handed reach—never a shrunken desktop dashboard.
- **OWN-WORLD:** Inherits `DESIGN.md` matte graphite (`#0E1116` canvas, `#161B24` tonal cards, `#131720` bottom navigation bar, `#232A36` hairlines) and signal-teal (`#2DD4BF`) primary actions, structured with Android Material 3 pill indicators, 48px+ touch targets, top app bar, and floating snackbars.
- **STORY:** User opens the phone app, taps "Scan Wi-Fi" (or enters IP + 6-digit PIN), pairs once, and immediately lands on the live Touchpad with instant access to Screen Share, File Share, and PC Commands via the bottom navigation bar.
- **FIRST VIEWPORT:** 390×844 compact phone frame: 56px top app bar with live PC status chip, main workspace (Pairing/Discovery when disconnected; full-width Touchpad + Left/Right click bar + Keyboard/Media strip when connected), and 72px Material 3 bottom navigation bar with 4 destinations.
- **FORM:** Material 3 compact phone shell with bottom navigation bar, inheriting established world (`DESIGN.md`, `seed:7bc7cee65f7f599f`).
- **FINISH:** "unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance"
