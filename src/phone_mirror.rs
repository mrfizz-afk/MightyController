use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub struct PhoneMirrorController {
    pub active: Arc<AtomicBool>,
    pub serial: Arc<Mutex<String>>,
    pub status: Arc<Mutex<String>>,
    pub device_width: Arc<AtomicU32>,
    pub device_height: Arc<AtomicU32>,
    pub fps: Arc<AtomicU32>,
    frame_notify: Arc<dyn Fn(u32, u32, Vec<u8>) + Send + Sync>,
    ui_notify: Arc<dyn Fn() + Send + Sync>,
}

impl PhoneMirrorController {
    pub fn new(
        frame_notify: Arc<dyn Fn(u32, u32, Vec<u8>) + Send + Sync>,
        ui_notify: Arc<dyn Fn() + Send + Sync>,
    ) -> Self {
        let initial_serial = detect_first_adb_device().unwrap_or_default();
        let initial_status = if initial_serial.is_empty() {
            "No ADB phone detected — connect USB or enter Wireless ADB IP:5555".into()
        } else {
            format!("Ready ({}) — click Start Mirror", initial_serial)
        };
        Self {
            active: Arc::new(AtomicBool::new(false)),
            serial: Arc::new(Mutex::new(initial_serial)),
            status: Arc::new(Mutex::new(initial_status)),
            device_width: Arc::new(AtomicU32::new(1080)),
            device_height: Arc::new(AtomicU32::new(2400)),
            fps: Arc::new(AtomicU32::new(0)),
            frame_notify,
            ui_notify,
        }
    }

    pub fn refresh_devices(&self) -> String {
        if let Some(dev) = detect_first_adb_device() {
            *self.serial.lock().unwrap() = dev.clone();
            let msg = format!("Detected ADB device: {}", dev);
            *self.status.lock().unwrap() = msg.clone();
            (self.ui_notify)();
            msg
        } else {
            *self.serial.lock().unwrap() = String::new();
            let msg = "No ADB device found (enable USB Debugging or Wireless ADB)".to_string();
            *self.status.lock().unwrap() = msg.clone();
            (self.ui_notify)();
            msg
        }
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

        self.active.store(true, Ordering::Relaxed);
        *self.status.lock().unwrap() = format!("Mirroring {}...", ser);
        (self.ui_notify)();

        let active = self.active.clone();
        let dev_w = self.device_width.clone();
        let dev_h = self.device_height.clone();
        let fps_atom = self.fps.clone();
        let status = self.status.clone();
        let frame_notify = self.frame_notify.clone();
        let ui_notify = self.ui_notify.clone();

        std::thread::spawn(move || {
            let mut frames_in_sec = 0u32;
            let mut fps_start = Instant::now();
            while active.load(Ordering::Relaxed) {
                let out = Command::new(&adb)
                    .args(["-s", &ser, "exec-out", "screencap", "-p"])
                    .creation_flags(CREATE_NO_WINDOW)
                    .output();

                match out {
                    Ok(o) if o.status.success() && !o.stdout.is_empty() => {
                        if let Ok(img) = image::load_from_memory(&o.stdout) {
                            let orig_w = img.width();
                            let orig_h = img.height();
                            dev_w.store(orig_w, Ordering::Relaxed);
                            dev_h.store(orig_h, Ordering::Relaxed);

                            // Scale down cleanly for crisp, fast UI rendering (max 680px on long edge)
                            let scaled = if orig_h > 680 || orig_w > 680 {
                                img.thumbnail(680, 680)
                            } else {
                                img
                            };
                            let rgb = scaled.to_rgb8();
                            (frame_notify)(rgb.width(), rgb.height(), rgb.into_raw());

                            frames_in_sec += 1;
                            if fps_start.elapsed() >= Duration::from_secs(1) {
                                fps_atom.store(frames_in_sec, Ordering::Relaxed);
                                frames_in_sec = 0;
                                fps_start = Instant::now();
                                *status.lock().unwrap() = format!(
                                    "Live · {} · {}×{} · {} fps",
                                    ser,
                                    orig_w,
                                    orig_h,
                                    fps_atom.load(Ordering::Relaxed)
                                );
                                (ui_notify)();
                            }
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
            fps_atom.store(0, Ordering::Relaxed);
            *status.lock().unwrap() = format!("Mirror stopped ({})", ser);
            (ui_notify)();
        });
    }

    pub fn stop(&self) {
        self.active.store(false, Ordering::Relaxed);
        self.fps.store(0, Ordering::Relaxed);
        (self.ui_notify)();
    }

    fn run_adb_shell_async(&self, args: Vec<String>) {
        let ser = self.serial.lock().unwrap().clone();
        if ser.is_empty() {
            return;
        }
        let Some(adb) = find_adb_exe() else { return };
        std::thread::spawn(move || {
            let mut cmd = Command::new(adb);
            cmd.args(["-s", &ser, "shell"]);
            cmd.args(&args);
            let _ = cmd.creation_flags(CREATE_NO_WINDOW).status();
        });
    }

    pub fn tap_normalized(&self, nx: f32, ny: f32) {
        let w = self.device_width.load(Ordering::Relaxed).max(1) as f32;
        let h = self.device_height.load(Ordering::Relaxed).max(1) as f32;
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
        let w = self.device_width.load(Ordering::Relaxed).max(1) as f32;
        let h = self.device_height.load(Ordering::Relaxed).max(1) as f32;
        let px1 = (x1.clamp(0.0, 1.0) * w).round() as u32;
        let py1 = (y1.clamp(0.0, 1.0) * h).round() as u32;
        let px2 = (x2.clamp(0.0, 1.0) * w).round() as u32;
        let py2 = (y2.clamp(0.0, 1.0) * h).round() as u32;
        let dur = duration_ms.clamp(80, 1200);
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

pub fn detect_first_adb_device() -> Option<String> {
    let adb = find_adb_exe()?;
    let out = Command::new(adb)
        .arg("devices")
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .ok()?;
    let text = String::from_utf8_lossy(&out.stdout);
    for line in text.lines().skip(1) {
        let mut parts = line.split_whitespace();
        if let (Some(serial), Some(state)) = (parts.next(), parts.next()) {
            if state == "device" {
                return Some(serial.to_string());
            }
        }
    }
    None
}
