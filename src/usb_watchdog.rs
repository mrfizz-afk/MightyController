//! Auto USB `adb reverse` Watchdog.
//!
//! Automatically detects USB-connected Android phones via `adb devices`, runs
//! `adb -s <serial> reverse tcp:<port> tcp:<port>` so the phone can connect at
//! `127.0.0.1:<port>` with sub-millisecond USB latency, and exposes live USB status.

use std::collections::HashSet;
use std::os::windows::process::CommandExt;
use std::path::PathBuf;
use std::process::Command;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::watch;

const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub struct UsbWatchdog {
    pub tx: watch::Sender<(bool, Option<String>)>,
    pub rx: watch::Receiver<(bool, Option<String>)>,
}

impl UsbWatchdog {
    pub fn new() -> Self {
        let (tx, rx) = watch::channel((false, None));
        Self { tx, rx }
    }

    pub fn spawn(self: &Arc<Self>, port: u16) {
        let wd = self.clone();
        std::thread::spawn(move || {
            let mut forwarded_serials: HashSet<String> = HashSet::new();
            let mut last_state: (bool, Option<String>) = (false, None);

            loop {
                let Some(adb) = find_adb_exe() else {
                    if last_state.0 {
                        last_state = (false, None);
                        let _ = wd.tx.send(last_state.clone());
                    }
                    std::thread::sleep(Duration::from_secs(6));
                    continue;
                };

                let serials = list_usb_devices(&adb);
                forwarded_serials.retain(|s| serials.contains(s));

                for serial in &serials {
                    if !forwarded_serials.contains(serial) {
                        let spec = format!("tcp:{}", port);
                        let ok = Command::new(&adb)
                            .args(["-s", serial, "reverse", &spec, &spec])
                            .creation_flags(CREATE_NO_WINDOW)
                            .output()
                            .map(|o| o.status.success())
                            .unwrap_or(false);
                        if ok {
                            forwarded_serials.insert(serial.clone());
                        }
                    }
                }

                let next_state = (
                    !serials.is_empty(),
                    serials.first().cloned(),
                );
                if next_state != last_state {
                    last_state = next_state.clone();
                    let _ = wd.tx.send(next_state);
                }

                std::thread::sleep(Duration::from_secs(3));
            }
        });
    }
}

fn find_adb_exe() -> Option<PathBuf> {
    if Command::new("adb")
        .arg("version")
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
    {
        return Some(PathBuf::from("adb"));
    }

    let mut candidates = vec![PathBuf::from(r"C:\platform-tools\adb.exe")];
    if let Some(local) = std::env::var_os("LOCALAPPDATA") {
        candidates.push(
            PathBuf::from(local)
                .join("Android")
                .join("Sdk")
                .join("platform-tools")
                .join("adb.exe"),
        );
    }
    candidates.into_iter().find(|p| p.is_file())
}

fn list_usb_devices(adb: &PathBuf) -> Vec<String> {
    let Ok(out) = Command::new(adb)
        .arg("devices")
        .creation_flags(CREATE_NO_WINDOW)
        .output()
    else {
        return Vec::new();
    };
    if !out.status.success() {
        return Vec::new();
    }
    let text = String::from_utf8_lossy(&out.stdout);
    let mut serials = Vec::new();
    for line in text.lines().skip(1) {
        let parts: Vec<&str> = line.split_whitespace().collect();
        if parts.len() >= 2 && parts[1] == "device" {
            // Skip TCP/IP adb devices (contain ':') so we only auto-reverse real USB cables
            if !parts[0].contains(':') {
                serials.push(parts[0].to_string());
            }
        }
    }
    serials
}
