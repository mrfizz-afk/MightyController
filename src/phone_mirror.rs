use std::io::Write;
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub struct PhoneMirrorController {
    pub active: Arc<AtomicBool>,
    pub serial: Arc<Mutex<String>>,
    pub adb_devices: Arc<Mutex<Vec<String>>>,
    pub status: Arc<Mutex<String>>,
    pub device_width: Arc<AtomicU32>,
    pub device_height: Arc<AtomicU32>,
    pub physical_width: Arc<AtomicU32>,
    pub physical_height: Arc<AtomicU32>,
    pub fps: Arc<AtomicU32>,
    pub target_resolution: Arc<AtomicU32>,
    pub target_fps: Arc<AtomicU32>,
    pub fast_touch: Arc<AtomicBool>,
    adb_shell_tx: Mutex<Option<(String, std::sync::mpsc::SyncSender<String>)>>,
    ws_last_frame_ms: Arc<std::sync::atomic::AtomicU64>,
    ws_suppressed_until_ms: Arc<std::sync::atomic::AtomicU64>,
    ws_frame_tx: tokio::sync::watch::Sender<Arc<Vec<u8>>>,
    frame_notify: Arc<dyn Fn(u32, u32, Vec<u8>) + Send + Sync>,
    ui_notify: Arc<dyn Fn() + Send + Sync>,
}

impl PhoneMirrorController {
    pub fn new(
        frame_notify: Arc<dyn Fn(u32, u32, Vec<u8>) + Send + Sync>,
        ui_notify: Arc<dyn Fn() + Send + Sync>,
    ) -> Self {
        let devices = detect_all_adb_devices();
        let initial_serial = devices.first().cloned().unwrap_or_default();
        let initial_status = if initial_serial.is_empty() {
            "No ADB phone detected — connect USB, Wireless ADB, or cast from phone app".into()
        } else {
            format!("Ready ({}) — click Start Mirror", initial_serial)
        };
        let (ws_frame_tx, ws_frame_rx) = tokio::sync::watch::channel(Arc::new(Vec::new()));
        let ws_last_frame_ms = Arc::new(std::sync::atomic::AtomicU64::new(0));
        let ws_suppressed_until_ms = Arc::new(std::sync::atomic::AtomicU64::new(0));
        let active = Arc::new(AtomicBool::new(false));
        let dev_w = Arc::new(AtomicU32::new(1080));
        let dev_h = Arc::new(AtomicU32::new(2400));
        let phys_w = Arc::new(AtomicU32::new(1080));
        let phys_h = Arc::new(AtomicU32::new(2400));
        let fps = Arc::new(AtomicU32::new(0));
        let target_resolution = Arc::new(AtomicU32::new(720));
        let target_fps = Arc::new(AtomicU32::new(30));
        let fast_touch = Arc::new(AtomicBool::new(false));
        let status = Arc::new(Mutex::new(initial_status));

        Self::spawn_ws_decoder(
            ws_frame_rx,
            active.clone(),
            dev_w.clone(),
            dev_h.clone(),
            fps.clone(),
            status.clone(),
            frame_notify.clone(),
            ui_notify.clone(),
        );

        let ctrl = Self {
            active,
            serial: Arc::new(Mutex::new(initial_serial)),
            adb_devices: Arc::new(Mutex::new(devices)),
            status,
            device_width: dev_w,
            device_height: dev_h,
            physical_width: phys_w,
            physical_height: phys_h,
            fps,
            target_resolution,
            target_fps,
            fast_touch,
            adb_shell_tx: Mutex::new(None),
            ws_last_frame_ms,
            ws_suppressed_until_ms,
            ws_frame_tx,
            frame_notify,
            ui_notify,
        };
        ctrl.refresh_physical_size_async();
        ctrl
    }

    pub fn refresh_physical_size_async(&self) {
        let ser = self.serial.lock().unwrap().clone();
        if ser.is_empty() {
            return;
        }
        let Some(adb) = find_adb_exe() else { return };
        let pw = self.physical_width.clone();
        let ph = self.physical_height.clone();
        std::thread::spawn(move || {
            if let Ok(out) = Command::new(adb)
                .args(["-s", &ser, "shell", "wm", "size"])
                .creation_flags(CREATE_NO_WINDOW)
                .output()
            {
                let txt = String::from_utf8_lossy(&out.stdout);
                // Prefer "Override size:" if present, else "Physical size:"
                let mut best: Option<(u32, u32)> = None;
                for line in txt.lines() {
                    if let Some((_, dims)) = line.split_once(':') {
                        if let Some((ws, hs)) = dims.trim().split_once('x') {
                            if let (Ok(w), Ok(h)) = (ws.trim().parse::<u32>(), hs.trim().parse::<u32>()) {
                                if w > 0 && h > 0 {
                                    best = Some((w, h));
                                }
                            }
                        }
                    }
                }
                if let Some((w, h)) = best {
                    pw.store(w, Ordering::Relaxed);
                    ph.store(h, Ordering::Relaxed);
                }
            }
        });
    }

    /// Non-blocking ingest of 30fps phone screen JPEG frames over WebSocket (`BIN_PHONE_SCREEN_JPEG = 0x04`).
    pub fn push_ws_frame(&self, jpeg_bytes: Vec<u8>) {
        let now_ms = chrono::Utc::now().timestamp_millis().max(0) as u64;
        if now_ms < self.ws_suppressed_until_ms.load(Ordering::Relaxed) {
            return;
        }
        self.ws_last_frame_ms.store(now_ms, Ordering::Relaxed);
        let was_active = self.active.swap(true, Ordering::Relaxed);
        let _ = self.ws_frame_tx.send(Arc::new(jpeg_bytes));
        if !was_active {
            *self.status.lock().unwrap() = "Live Wi-Fi/USB · WebSocket Cast".into();
            (self.ui_notify)();
        }
    }

    fn spawn_ws_decoder(
        mut rx: tokio::sync::watch::Receiver<Arc<Vec<u8>>>,
        active: Arc<AtomicBool>,
        dev_w: Arc<AtomicU32>,
        dev_h: Arc<AtomicU32>,
        fps_atom: Arc<AtomicU32>,
        status: Arc<Mutex<String>>,
        frame_notify: Arc<dyn Fn(u32, u32, Vec<u8>) + Send + Sync>,
        ui_notify: Arc<dyn Fn() + Send + Sync>,
    ) {
        std::thread::spawn(move || {
            let rt = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .expect("mirror ws rt");
            rt.block_on(async move {
                let mut frames_in_sec = 0u32;
                let mut fps_start = Instant::now();
                let mut last_w = 0u32;
                let mut last_h = 0u32;
                while rx.changed().await.is_ok() {
                    let bytes = rx.borrow_and_update().clone();
                    if bytes.is_empty() {
                        continue;
                    }
                    if !active.load(Ordering::Relaxed) {
                        continue;
                    }
                    if let Ok(img) = image::load_from_memory_with_format(&bytes, image::ImageFormat::Jpeg) {
                        let w = img.width();
                        let h = img.height();
                        let dims_changed = w != last_w || h != last_h;
                        last_w = w;
                        last_h = h;
                        dev_w.store(w, Ordering::Relaxed);
                        dev_h.store(h, Ordering::Relaxed);
                        let rgb = img.to_rgb8();
                        (frame_notify)(w, h, rgb.into_raw());
                        if dims_changed {
                            (ui_notify)();
                        }

                        frames_in_sec += 1;
                        let elapsed = fps_start.elapsed();
                        if elapsed >= Duration::from_millis(500) {
                            let cur_fps = ((frames_in_sec as f64 / elapsed.as_secs_f64()).round() as u32).max(1);
                            fps_atom.store(cur_fps, Ordering::Relaxed);
                            frames_in_sec = 0;
                            fps_start = Instant::now();
                            *status.lock().unwrap() = format!(
                                "Live Cast · {}×{} · {} FPS",
                                w,
                                h,
                                cur_fps
                            );
                            (ui_notify)();
                        }
                    }
                }
            });
        });
    }

    pub fn refresh_devices(&self) -> String {
        let devices = detect_all_adb_devices();
        *self.adb_devices.lock().unwrap() = devices.clone();
        let cur = self.serial.lock().unwrap().clone();
        let chosen = if !cur.is_empty() && devices.contains(&cur) {
            cur
        } else {
            devices.first().cloned().unwrap_or_default()
        };
        *self.serial.lock().unwrap() = chosen.clone();
        if !chosen.is_empty() {
            let msg = if devices.len() > 1 {
                format!("{} ADB devices found · active: {}", devices.len(), chosen)
            } else {
                format!("Detected ADB device: {}", chosen)
            };
            *self.status.lock().unwrap() = msg.clone();
            (self.ui_notify)();
            msg
        } else {
            let msg = "No ADB device found (enable USB Debugging or Wireless ADB)".to_string();
            *self.status.lock().unwrap() = msg.clone();
            (self.ui_notify)();
            msg
        }
    }

    pub fn select_device(&self, target_serial: &str) {
        let clean = target_serial.trim().to_string();
        if clean.is_empty() {
            return;
        }
        let was_active = self.active.load(Ordering::Relaxed);
        *self.serial.lock().unwrap() = clean.clone();
        *self.adb_shell_tx.lock().unwrap() = None;
        self.refresh_physical_size_async();
        *self.status.lock().unwrap() = format!("Selected ADB device: {}", clean);
        (self.ui_notify)();
        if was_active {
            self.stop();
            std::thread::sleep(Duration::from_millis(80));
            self.start();
        }
    }

    pub fn set_resolution(&self, res: u32) {
        let clamped = match res {
            480 | 720 | 1080 => res,
            _ => 720,
        };
        self.target_resolution.store(clamped, Ordering::Relaxed);
        (self.ui_notify)();
    }

    pub fn set_target_fps(&self, fps: u32) {
        let clamped = match fps {
            15 | 30 | 60 => fps,
            _ => 30,
        };
        self.target_fps.store(clamped, Ordering::Relaxed);
        (self.ui_notify)();
    }

    pub fn connect_wireless_adb(&self, target: &str) {
        let clean = target.trim().to_string();
        if clean.is_empty() {
            return;
        }
        let addr = if clean.contains(':') {
            clean
        } else {
            format!("{}:5555", clean)
        };
        let serial = self.serial.clone();
        let status = self.status.clone();
        let ui_notify = self.ui_notify.clone();
        std::thread::spawn(move || {
            let Some(adb) = find_adb_exe() else {
                *status.lock().unwrap() = "adb.exe not found on PC".into();
                (ui_notify)();
                return;
            };
            *status.lock().unwrap() = format!("Connecting to {}...", addr);
            (ui_notify)();
            let out = Command::new(adb)
                .args(["connect", &addr])
                .creation_flags(CREATE_NO_WINDOW)
                .output();
            match out {
                Ok(o) => {
                    let msg = String::from_utf8_lossy(&o.stdout).trim().to_string();
                    if msg.to_lowercase().contains("connected") {
                        *serial.lock().unwrap() = addr.clone();
                        *status.lock().unwrap() = format!("Connected to {}", addr);
                    } else {
                        *status.lock().unwrap() = if msg.is_empty() {
                            format!("Could not connect to {}", addr)
                        } else {
                            msg
                        };
                    }
                }
                Err(e) => {
                    *status.lock().unwrap() = format!("ADB error: {}", e);
                }
            }
            (ui_notify)();
        });
    }

    pub fn start(&self) {
        if self.active.load(Ordering::Relaxed) {
            return;
        }
        let mut ser = self.serial.lock().unwrap().clone();
        if ser.is_empty() {
            if let Some(found) = detect_first_adb_device() {
                *self.serial.lock().unwrap() = found.clone();
                ser = found;
            }
        }
        if ser.is_empty() {
            *self.status.lock().unwrap() =
                "No ADB phone detected — connect USB or Wireless ADB first".into();
            (self.ui_notify)();
            return;
        }
        let Some(adb) = find_adb_exe() else {
            *self.status.lock().unwrap() = "adb.exe not found on PC".into();
            (self.ui_notify)();
            return;
        };

        self.ws_suppressed_until_ms.store(0, Ordering::Relaxed);
        self.active.store(true, Ordering::Relaxed);
        *self.status.lock().unwrap() = format!("Mirroring {}...", ser);
        (self.ui_notify)();

        let active = self.active.clone();
        let dev_w = self.device_width.clone();
        let dev_h = self.device_height.clone();
        let fps_atom = self.fps.clone();
        let ws_last = self.ws_last_frame_ms.clone();
        let status = self.status.clone();
        let frame_notify = self.frame_notify.clone();
        let ui_notify = self.ui_notify.clone();
        let target_res = self.target_resolution.clone();
        let target_fps = self.target_fps.clone();

        // Pipeline decode on a separate worker so ADB capture never waits for image decoding.
        let (raw_tx, raw_rx) = std::sync::mpsc::sync_channel::<Vec<u8>>(1);
        let ser_dec = ser.clone();
        let active_dec = active.clone();
        let dev_w_dec = dev_w.clone();
        let dev_h_dec = dev_h.clone();
        let fps_dec = fps_atom.clone();
        let status_dec = status.clone();
        let frame_notify_dec = frame_notify.clone();
        let ui_notify_dec = ui_notify.clone();
        let res_dec = target_res.clone();

        std::thread::spawn(move || {
            let mut frames_in_sec = 0u32;
            let mut fps_start = Instant::now();
            let mut last_w = 0u32;
            let mut last_h = 0u32;
            while let Ok(buf) = raw_rx.recv() {
                if !active_dec.load(Ordering::Relaxed) {
                    break;
                }
                let max_edge = res_dec.load(Ordering::Relaxed).clamp(360, 1080);
                if let Some((orig_w, orig_h, sw, sh, rgb)) = decode_raw_screencap_fast(&buf, max_edge) {
                    let dims_changed = orig_w != last_w || orig_h != last_h;
                    last_w = orig_w;
                    last_h = orig_h;
                    dev_w_dec.store(orig_w, Ordering::Relaxed);
                    dev_h_dec.store(orig_h, Ordering::Relaxed);
                    (frame_notify_dec)(sw, sh, rgb);
                    if dims_changed {
                        (ui_notify_dec)();
                    }

                    frames_in_sec += 1;
                    let elapsed = fps_start.elapsed();
                    if elapsed >= Duration::from_millis(600) {
                        let cur_fps = ((frames_in_sec as f64 / elapsed.as_secs_f64()).round() as u32).max(1);
                        fps_dec.store(cur_fps, Ordering::Relaxed);
                        frames_in_sec = 0;
                        fps_start = Instant::now();
                        *status_dec.lock().unwrap() = format!(
                            "Live ADB · {} · {}×{} · {} FPS",
                            ser_dec,
                            sw,
                            sh,
                            cur_fps
                        );
                        (ui_notify_dec)();
                    }
                } else if let Ok(img) = image::load_from_memory(&buf) {
                    let orig_w = img.width();
                    let orig_h = img.height();
                    dev_w_dec.store(orig_w, Ordering::Relaxed);
                    dev_h_dec.store(orig_h, Ordering::Relaxed);
                    let scaled = if orig_h > max_edge || orig_w > max_edge {
                        img.thumbnail(max_edge, max_edge)
                    } else {
                        img
                    };
                    let rgb = scaled.to_rgb8();
                    let sw = rgb.width();
                    let sh = rgb.height();
                    (frame_notify_dec)(sw, sh, rgb.into_raw());

                    frames_in_sec += 1;
                    let elapsed = fps_start.elapsed();
                    if elapsed >= Duration::from_millis(600) {
                        let cur_fps = ((frames_in_sec as f64 / elapsed.as_secs_f64()).round() as u32).max(1);
                        fps_dec.store(cur_fps, Ordering::Relaxed);
                        frames_in_sec = 0;
                        fps_start = Instant::now();
                        *status_dec.lock().unwrap() = format!(
                            "Live ADB · {} · {}×{} · {} FPS (Tip: connect phone app for 30/60fps)",
                            ser_dec,
                            sw,
                            sh,
                            cur_fps
                        );
                        (ui_notify_dec)();
                    }
                }
            }
        });

        // Use PNG (-p, ~350KB) over Wi-Fi ADB and raw RGBA over local/USB ADB.
        let is_wifi_adb = ser.contains("_adb-tls")
            || (ser.contains(':') && !ser.starts_with("127.0.0.1") && !ser.starts_with("localhost"));

        std::thread::spawn(move || {
            while active.load(Ordering::Relaxed) {
                // If 30fps WebSocket frames are actively streaming from the phone app, yield to them!
                let now_ms = chrono::Utc::now().timestamp_millis().max(0) as u64;
                if now_ms.saturating_sub(ws_last.load(Ordering::Relaxed)) < 1500 {
                    std::thread::sleep(Duration::from_millis(200));
                    continue;
                }

                let frame_start = Instant::now();
                let mut cmd = Command::new(&adb);
                if is_wifi_adb {
                    cmd.args(["-s", &ser, "exec-out", "screencap", "-p"]);
                } else {
                    cmd.args(["-s", &ser, "exec-out", "screencap"]);
                }
                let out = cmd.creation_flags(CREATE_NO_WINDOW).output();

                match out {
                    Ok(o) if o.status.success() && o.stdout.len() > 16 => {
                        let _ = raw_tx.try_send(o.stdout);
                        let min_frame = Duration::from_millis(
                            (1000u64 / target_fps.load(Ordering::Relaxed).clamp(15, 60) as u64).max(10),
                        );
                        let took = frame_start.elapsed();
                        if took < min_frame {
                            std::thread::sleep(min_frame - took);
                        }
                    }
                    Ok(_) => {
                        *status.lock().unwrap() = format!("Screen capture paused ({})", ser);
                        (ui_notify)();
                        std::thread::sleep(Duration::from_millis(400));
                    }
                    Err(e) => {
                        *status.lock().unwrap() = format!("ADB capture error: {}", e);
                        active.store(false, Ordering::Relaxed);
                        (ui_notify)();
                        break;
                    }
                }
            }
            drop(raw_tx);
            fps_atom.store(0, Ordering::Relaxed);
            *status.lock().unwrap() = format!("Mirror stopped ({})", ser);
            (ui_notify)();
        });
    }

    pub fn stop(&self) {
        let now_ms = chrono::Utc::now().timestamp_millis().max(0) as u64;
        self.ws_suppressed_until_ms
            .store(now_ms + 1500, Ordering::Relaxed);
        self.active.store(false, Ordering::Relaxed);
        self.fps.store(0, Ordering::Relaxed);
        (self.ui_notify)();
    }

    fn run_adb_shell_async(&self, args: Vec<String>) {
        let ser = self.serial.lock().unwrap().clone();
        if ser.is_empty() {
            return;
        }
        let line = args.join(" ");
        let mut guard = self.adb_shell_tx.lock().unwrap();
        let needs_spawn = match guard.as_ref() {
            Some((s, _)) => s != &ser,
            None => true,
        };
        if needs_spawn {
            if let Some(adb) = find_adb_exe() {
                let (tx, rx) = std::sync::mpsc::sync_channel::<String>(32);
                let ser_worker = ser.clone();
                std::thread::spawn(move || {
                    let mut child = match Command::new(&adb)
                        .args(["-s", &ser_worker, "shell"])
                        .stdin(Stdio::piped())
                        .stdout(Stdio::null())
                        .stderr(Stdio::null())
                        .creation_flags(CREATE_NO_WINDOW)
                        .spawn()
                    {
                        Ok(c) => c,
                        Err(_) => return,
                    };
                    if let Some(mut stdin) = child.stdin.take() {
                        while let Ok(cmd_line) = rx.recv() {
                            if writeln!(stdin, "{}", cmd_line).is_err() || stdin.flush().is_err() {
                                break;
                            }
                        }
                    }
                    let _ = child.kill();
                });
                *guard = Some((ser, tx));
            }
        }
        if let Some((_, tx)) = guard.as_ref() {
            if tx.try_send(line.clone()).is_err() {
                // Channel closed or broken pipe; drop so next call respawns cleanly
                *guard = None;
            }
        }
    }

    fn current_oriented_physical_size(&self) -> (f32, f32) {
        let pw = self.physical_width.load(Ordering::Relaxed).max(1);
        let ph = self.physical_height.load(Ordering::Relaxed).max(1);
        let dw = self.device_width.load(Ordering::Relaxed).max(1);
        let dh = self.device_height.load(Ordering::Relaxed).max(1);
        if (dw > dh) != (pw > ph) {
            (ph as f32, pw as f32)
        } else {
            (pw as f32, ph as f32)
        }
    }

    pub fn tap_normalized(&self, nx: f32, ny: f32) {
        let (w, h) = self.current_oriented_physical_size();
        let x = (nx.clamp(0.0, 1.0) * w).round() as u32;
        let y = (ny.clamp(0.0, 1.0) * h).round() as u32;
        self.run_adb_shell_async(vec![
            "input".into(),
            "tap".into(),
            x.to_string(),
            y.to_string(),
        ]);
    }

    pub fn swipe_normalized(&self, x1: f32, y1: f32, x2: f32, y2: f32, duration_ms: u32) {
        let (w, h) = self.current_oriented_physical_size();
        let px1 = (x1.clamp(0.0, 1.0) * w).round() as u32;
        let py1 = (y1.clamp(0.0, 1.0) * h).round() as u32;
        let px2 = (x2.clamp(0.0, 1.0) * w).round() as u32;
        let py2 = (y2.clamp(0.0, 1.0) * h).round() as u32;
        let dur = duration_ms.clamp(60, 1200);
        self.run_adb_shell_async(vec![
            "input".into(),
            "swipe".into(),
            px1.to_string(),
            py1.to_string(),
            px2.to_string(),
            py2.to_string(),
            dur.to_string(),
        ]);
    }

    pub fn send_keyevent(&self, keycode: i32) {
        self.run_adb_shell_async(vec![
            "input".into(),
            "keyevent".into(),
            keycode.to_string(),
        ]);
    }

    pub fn send_text(&self, text: &str) {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return;
        }
        // Escape characters for Android `input text`
        let escaped = trimmed
            .replace('\\', "\\\\")
            .replace(' ', "%s")
            .replace('&', "\\&")
            .replace('(', "\\(")
            .replace(')', "\\)")
            .replace('<', "\\<")
            .replace('>', "\\>")
            .replace('|', "\\|")
            .replace(';', "\\;")
            .replace('"', "\\\"")
            .replace('\'', "\\'");
        self.run_adb_shell_async(vec!["input".into(), "text".into(), escaped]);
    }

    pub fn expand_notifications(&self) {
        self.run_adb_shell_async(vec![
            "cmd".into(),
            "statusbar".into(),
            "expand-notifications".into(),
        ]);
    }

    pub fn toggle_rotation(&self) {
        let ser = self.serial.lock().unwrap().clone();
        if ser.is_empty() {
            return;
        }
        let Some(adb) = find_adb_exe() else { return };
        std::thread::spawn(move || {
            let cur = Command::new(&adb)
                .args(["-s", &ser, "shell", "settings", "get", "system", "user_rotation"])
                .creation_flags(CREATE_NO_WINDOW)
                .output()
                .ok()
                .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
                .unwrap_or_else(|| "0".into());
            let next = if cur == "1" { "0" } else { "1" };
            let _ = Command::new(&adb)
                .args(["-s", &ser, "shell", "settings", "put", "system", "accelerometer_rotation", "0"])
                .creation_flags(CREATE_NO_WINDOW)
                .status();
            let _ = Command::new(&adb)
                .args(["-s", &ser, "shell", "settings", "put", "system", "user_rotation", next])
                .creation_flags(CREATE_NO_WINDOW)
                .status();
        });
    }

    pub fn screenshot_to_pc(&self, download_dir: &Path) {
        let ser = self.serial.lock().unwrap().clone();
        if ser.is_empty() {
            return;
        }
        let Some(adb) = find_adb_exe() else { return };
        let dir = download_dir.to_path_buf();
        let status = self.status.clone();
        let ui_notify = self.ui_notify.clone();
        std::thread::spawn(move || {
            if let Ok(o) = Command::new(&adb)
                .args(["-s", &ser, "exec-out", "screencap", "-p"])
                .creation_flags(CREATE_NO_WINDOW)
                .output()
            {
                if o.status.success() && !o.stdout.is_empty() {
                    let _ = std::fs::create_dir_all(&dir);
                    let fname = format!(
                        "phone_screenshot_{}.png",
                        chrono::Local::now().format("%Y%m%d_%H%M%S")
                    );
                    let dst = dir.join(&fname);
                    if std::fs::write(&dst, &o.stdout).is_ok() {
                        *status.lock().unwrap() = format!("Saved screenshot: {}", fname);
                        (ui_notify)();
                    }
                }
            }
        });
    }

    pub fn install_apk_dialog(&self) {
        let ser = self.serial.lock().unwrap().clone();
        if ser.is_empty() {
            *self.status.lock().unwrap() = "Connect an ADB phone first to install APK".into();
            (self.ui_notify)();
            return;
        }
        let Some(adb) = find_adb_exe() else { return };
        let status = self.status.clone();
        let ui_notify = self.ui_notify.clone();
        std::thread::spawn(move || {
            let ps = r#"
Add-Type -AssemblyName System.Windows.Forms
$dlg = New-Object System.Windows.Forms.OpenFileDialog
$dlg.Filter = 'Android APK (*.apk)|*.apk'
$dlg.Title = 'Select APK to install on phone'
if ($dlg.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) {
    Write-Output $dlg.FileName
}
"#;
            if let Ok(out) = Command::new("powershell")
                .args(["-NoProfile", "-STA", "-Command", ps])
                .creation_flags(CREATE_NO_WINDOW)
                .output()
            {
                let apk = String::from_utf8_lossy(&out.stdout).trim().to_string();
                if apk.is_empty() {
                    return;
                }
                *status.lock().unwrap() = "Installing APK on phone...".into();
                (ui_notify)();
                if let Ok(res) = Command::new(&adb)
                    .args(["-s", &ser, "install", "-r", &apk])
                    .creation_flags(CREATE_NO_WINDOW)
                    .output()
                {
                    let ok = res.status.success();
                    *status.lock().unwrap() = if ok {
                        "APK installed successfully!".into()
                    } else {
                        format!(
                            "APK install failed: {}",
                            String::from_utf8_lossy(&res.stderr).trim()
                        )
                    };
                    (ui_notify)();
                }
            }
        });
    }

    pub fn launch_scrcpy(&self) {
        let ser = self.serial.lock().unwrap().clone();
        let status = self.status.clone();
        let ui_notify = self.ui_notify.clone();
        std::thread::spawn(move || {
            let mut cmd = Command::new("scrcpy");
            if !ser.is_empty() {
                cmd.args(["-s", &ser]);
            }
            cmd.args(["--window-title", "OneControll Phone Mirror"]);
            match cmd.creation_flags(CREATE_NO_WINDOW).spawn() {
                Ok(_) => {
                    *status.lock().unwrap() = "Launched 60fps scrcpy window".into();
                }
                Err(_) => {
                    *status.lock().unwrap() =
                        "scrcpy not found on PATH (use built-in mirror or install scrcpy via winget)".into();
                }
            }
            (ui_notify)();
        });
    }
}

pub fn find_adb_exe() -> Option<PathBuf> {
    let mut candidates = vec![PathBuf::from("adb.exe"), PathBuf::from(r"C:\platform-tools\adb.exe")];
    if let Ok(local) = std::env::var("LOCALAPPDATA") {
        candidates.push(PathBuf::from(local).join(r"Android\Sdk\platform-tools\adb.exe"));
    }
    for c in candidates {
        if c.is_file() {
            return Some(c);
        }
        if c == PathBuf::from("adb.exe") {
            if Command::new("adb")
                .arg("version")
                .creation_flags(CREATE_NO_WINDOW)
                .output()
                .is_ok()
            {
                return Some(PathBuf::from("adb"));
            }
        }
    }
    None
}

pub fn detect_all_adb_devices() -> Vec<String> {
    let Some(adb) = find_adb_exe() else {
        return Vec::new();
    };
    let Ok(out) = Command::new(adb)
        .arg("devices")
        .creation_flags(CREATE_NO_WINDOW)
        .output()
    else {
        return Vec::new();
    };
    let text = String::from_utf8_lossy(&out.stdout);
    let mut list = Vec::new();
    for line in text.lines().skip(1) {
        let mut parts = line.split_whitespace();
        if let (Some(serial), Some(state)) = (parts.next(), parts.next()) {
            if state == "device" {
                list.push(serial.to_string());
            }
        }
    }
    list
}

pub fn detect_first_adb_device() -> Option<String> {
    detect_all_adb_devices().into_iter().next()
}

/// Decodes Android raw `screencap` output (12- or 16-byte header + RGBA8888 pixels) with fast
/// integer subsampling so frames render in ~2ms without PNG encode/decode overhead.
fn decode_raw_screencap_fast(raw: &[u8], max_edge: u32) -> Option<(u32, u32, u32, u32, Vec<u8>)> {
    if raw.len() < 16 {
        return None;
    }
    let w = u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]);
    let h = u32::from_le_bytes([raw[4], raw[5], raw[6], raw[7]]);
    if w == 0 || h == 0 || w > 8192 || h > 8192 {
        return None;
    }
    let pixel_bytes = (w as usize).checked_mul(h as usize)?.checked_mul(4)?;
    let header_len = if raw.len() == 16 + pixel_bytes {
        16usize
    } else if raw.len() == 12 + pixel_bytes {
        12usize
    } else if raw.len() > 16 + pixel_bytes {
        16usize
    } else {
        return None;
    };

    let long_edge = w.max(h);
    let step = if long_edge > max_edge {
        ((long_edge as f32) / (max_edge as f32)).ceil() as u32
    } else {
        1
    }
    .max(1);

    let out_w = (w / step).max(1);
    let out_h = (h / step).max(1);
    let mut rgb = Vec::with_capacity((out_w * out_h * 3) as usize);
    let pixels = &raw[header_len..];
    let stride = (w * 4) as usize;

    for oy in 0..out_h {
        let sy = (oy * step).min(h - 1) as usize;
        let row_off = sy * stride;
        for ox in 0..out_w {
            let sx = (ox * step).min(w - 1) as usize;
            let idx = row_off + sx * 4;
            if idx + 2 < pixels.len() {
                rgb.push(pixels[idx]);
                rgb.push(pixels[idx + 1]);
                rgb.push(pixels[idx + 2]);
            }
        }
    }

    Some((w, h, out_w, out_h, rgb))
}
