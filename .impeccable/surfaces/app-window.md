# Surface Brief: OneControll PC Host (`ui/app-window.slint`)

- **Scope:** Windows Desktop PC Host (`AppWindow`)
- **Mode:** Operate (code-led)
- **Audience:** Single user controlling their Windows PC from an Android phone over local Wi-Fi (couch & desk, often evening/mixed light)
- **Job:** Pair a phone in seconds via QR/PIN, monitor connection & permissions, stream screen, receive/send local files, and manage safe PC commands.

## Direction contract

- **THESIS:** OneControll is a quiet, precision desktop utility—built like a disciplined local-network bridge rather than a flashy "gamer remote" or generic card-grid dashboard.
- **OWN-WORLD:** Deep matte graphite canvas (`#0E1116`), layered slate navigation rail (`#141820`), crisp 1px hairlines (`#252C38`), warm off-white primary ink (`#F1F5F9`), and a single functional signal-teal accent (`#2DD4BF`) reserved strictly for live connection state and primary actions.
- **STORY:** On launch, the user immediately sees the host is live on their LAN IP, scans the rendered QR code or enters the 6-digit PIN on Android, and sees their paired phone appear with live controls for input, screen share, files, and commands.
- **FIRST VIEWPORT:** Fixed 220px left navigation rail (brand + 4 task views + live LAN server indicator) paired with the Overview workspace showing the live connection header, side-by-side QR/PIN pairing panel and Trusted Devices list, and inline Clipboard Sync bar.
- **FORM:** Operate-mode left-rail utility workspace, candidate 7 of grounded list, `seed:7bc7cee65f7f599f` (raised with transit-diagram state clarity from `wayfinding-cartography-signage-midnight-transit-diagram` and monochrome restraint from `digital-design-canon-monochrome-product-marketing`).
- **FINISH:** "unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance"
