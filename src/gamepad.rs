use std::os::windows::process::CommandExt;
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::broadcast;

const CREATE_NO_WINDOW: u32 = 0x0800_0000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GamepadMode {
    Xbox360 = 0,
    PlayStation = 1,
    Nintendo = 2,
    NativeDs4 = 3,
}

impl From<u8> for GamepadMode {
    fn from(v: u8) -> Self {
        match v {
            1 => Self::PlayStation,
            2 => Self::Nintendo,
            3 => Self::NativeDs4,
            _ => Self::Xbox360,
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct GamepadState {
    pub mode: GamepadMode,
    pub buttons: u16,
    pub lt: u8,
    pub rt: u8,
    pub lx: i16,
    pub ly: i16,
    pub rx: i16,
    pub ry: i16,
}

impl GamepadState {
    pub fn from_binary(payload: &[u8]) -> Option<Self> {
        if payload.len() < 13 {
            return None;
        }
        Some(Self {
            mode: GamepadMode::from(payload[0]),
            buttons: u16::from_le_bytes([payload[1], payload[2]]),
            lt: payload[3],
            rt: payload[4],
            lx: i16::from_le_bytes([payload[5], payload[6]]),
            ly: i16::from_le_bytes([payload[7], payload[8]]),
            rx: i16::from_le_bytes([payload[9], payload[10]]),
            ry: i16::from_le_bytes([payload[11], payload[12]]),
        })
    }
}

enum ActiveTarget {
    Xbox(vigem_client::Xbox360Wired<Arc<vigem_client::Client>>),
    Ds4(vigem_client::DualShock4Wired<Arc<vigem_client::Client>>),
}

pub struct GamepadController {
    pub active: Arc<AtomicBool>,
    pub driver_installed: Arc<AtomicBool>,
    pub mode: Arc<AtomicU8>,
    pub status: Arc<Mutex<String>>,
    pub rumble_tx: broadcast::Sender<(u8, u8)>,
    target: Mutex<Option<ActiveTarget>>,
    ui_notify: Arc<dyn Fn() + Send + Sync>,
}

impl GamepadController {
    pub fn new(ui_notify: Arc<dyn Fn() + Send + Sync>) -> Self {
        let installed = vigem_client::Client::connect().is_ok();
        let (rumble_tx, _) = broadcast::channel(32);
        let status = if installed {
            "ViGEmBus ready — open Gamepad on phone to play".to_string()
        } else {
            "ViGEmBus driver not installed (click Install Driver for Xbox/PS5 emulation)".to_string()
        };
        Self {
            active: Arc::new(AtomicBool::new(false)),
            driver_installed: Arc::new(AtomicBool::new(installed)),
            mode: Arc::new(AtomicU8::new(0)),
            status: Arc::new(Mutex::new(status)),
            rumble_tx,
            target: Mutex::new(None),
            ui_notify,
        }
    }

    pub fn check_driver(&self) -> bool {
        let ok = vigem_client::Client::connect().is_ok();
        self.driver_installed.store(ok, Ordering::Relaxed);
        *self.status.lock().unwrap() = if ok {
            "ViGEmBus ready — open Gamepad on phone to play".into()
        } else {
            "ViGEmBus driver not installed".into()
        };
        (self.ui_notify)();
        ok
    }

    fn ensure_target(&self, mode: GamepadMode) -> bool {
        let mut guard = self.target.lock().unwrap();
        let want_ds4 = mode == GamepadMode::NativeDs4;
        let matches = match guard.as_ref() {
            Some(ActiveTarget::Ds4(_)) => want_ds4,
            Some(ActiveTarget::Xbox(_)) => !want_ds4,
            None => false,
        };
        if matches {
            return true;
        }
        // Unplug previous target before switching controller type
        *guard = None;

        let Ok(client) = vigem_client::Client::connect() else {
            self.driver_installed.store(false, Ordering::Relaxed);
            *self.status.lock().unwrap() =
                "ViGEmBus driver not found — install ViGEmBus to emulate Xbox/PS5 controller".into();
            (self.ui_notify)();
            return false;
        };
        self.driver_installed.store(true, Ordering::Relaxed);
        let client_arc = Arc::new(client);

        if want_ds4 {
            let mut ds4 = vigem_client::DualShock4Wired::new(
                client_arc,
                vigem_client::TargetId::DUALSHOCK4_WIRED,
            );
            if ds4.plugin().is_err() || ds4.wait_ready().is_err() {
                *self.status.lock().unwrap() = "Failed to plug in virtual DualShock 4".into();
                (self.ui_notify)();
                return false;
            }
            let _ = ds4;
            *guard = Some(ActiveTarget::Ds4(ds4));
            *self.status.lock().unwrap() = "Virtual PlayStation (DS4/PS5) Controller active".into();
        } else {
            let mut xbox = vigem_client::Xbox360Wired::new(
                client_arc,
                vigem_client::TargetId::XBOX360_WIRED,
            );
            if xbox.plugin().is_err() || xbox.wait_ready().is_err() {
                *self.status.lock().unwrap() = "Failed to plug in virtual Xbox 360 controller".into();
                (self.ui_notify)();
                return false;
            }
            let r_tx = self.rumble_tx.clone();
            if let Ok(req) = xbox.request_notification() {
                let _ = req.spawn_thread(move |_, notif| {
                    let _ = r_tx.send((notif.large_motor, notif.small_motor));
                });
            }
            *guard = Some(ActiveTarget::Xbox(xbox));
            *self.status.lock().unwrap() = match mode {
                GamepadMode::Nintendo => "Virtual Nintendo Switch Pro (XInput + Rumble) active".into(),
                GamepadMode::PlayStation => "Virtual PS5 (XInput + Rumble) active".into(),
                _ => "Virtual Xbox 360 Controller (Rumble) active".into(),
            };
        }

        self.active.store(true, Ordering::Relaxed);
        self.mode.store(mode as u8, Ordering::Relaxed);
        (self.ui_notify)();
        true
    }

    pub fn push_binary_state(&self, payload: &[u8]) {
        let Some(st) = GamepadState::from_binary(payload) else {
            return;
        };
        if !self.ensure_target(st.mode) {
            return;
        }
        let mut guard = self.target.lock().unwrap();
        match guard.as_mut() {
            Some(ActiveTarget::Xbox(xbox)) => {
                // In Nintendo mode, swap A/B and X/Y so physical Nintendo button positions match PC XInput expectations
                let buttons = if st.mode == GamepadMode::Nintendo {
                    let south = (st.buttons & 0x0001) != 0; // Nintendo B -> XInput A
                    let east = (st.buttons & 0x0002) != 0;  // Nintendo A -> XInput B
                    let west = (st.buttons & 0x0004) != 0;  // Nintendo Y -> XInput X
                    let north = (st.buttons & 0x0008) != 0; // Nintendo X -> XInput Y
                    let mut raw = st.buttons & !0x000F;
                    if south { raw |= 0x0001; }
                    if east { raw |= 0x0002; }
                    if west { raw |= 0x0004; }
                    if north { raw |= 0x0008; }
                    raw
                } else {
                    st.buttons
                };

                let mut xbtn: u16 = 0;
                if (buttons & (1 << 0)) != 0 { xbtn |= vigem_client::XButtons::A; }
                if (buttons & (1 << 1)) != 0 { xbtn |= vigem_client::XButtons::B; }
                if (buttons & (1 << 2)) != 0 { xbtn |= vigem_client::XButtons::X; }
                if (buttons & (1 << 3)) != 0 { xbtn |= vigem_client::XButtons::Y; }
                if (buttons & (1 << 4)) != 0 { xbtn |= vigem_client::XButtons::LB; }
                if (buttons & (1 << 5)) != 0 { xbtn |= vigem_client::XButtons::RB; }
                if (buttons & (1 << 6)) != 0 { xbtn |= vigem_client::XButtons::BACK; }
                if (buttons & (1 << 7)) != 0 { xbtn |= vigem_client::XButtons::START; }
                if (buttons & (1 << 8)) != 0 { xbtn |= vigem_client::XButtons::GUIDE; }
                if (buttons & (1 << 9)) != 0 { xbtn |= vigem_client::XButtons::LTHUMB; }
                if (buttons & (1 << 10)) != 0 { xbtn |= vigem_client::XButtons::RTHUMB; }
                if (buttons & (1 << 11)) != 0 { xbtn |= vigem_client::XButtons::UP; }
                if (buttons & (1 << 12)) != 0 { xbtn |= vigem_client::XButtons::DOWN; }
                if (buttons & (1 << 13)) != 0 { xbtn |= vigem_client::XButtons::LEFT; }
                if (buttons & (1 << 14)) != 0 { xbtn |= vigem_client::XButtons::RIGHT; }

                let report = vigem_client::XGamepad {
                    buttons: vigem_client::XButtons { raw: xbtn },
                    left_trigger: st.lt,
                    right_trigger: st.rt,
                    thumb_lx: st.lx,
                    thumb_ly: st.ly,
                    thumb_rx: st.rx,
                    thumb_ry: st.ry,
                };
                let _ = xbox.update(&report);
            }
            Some(ActiveTarget::Ds4(ds4)) => {
                // ViGEmBus DS4_REPORT bitmask: low 4 bits = DPad HAT, bits 4..15 = buttons
                let mut btns: u16 = 0;
                if (st.buttons & (1 << 2)) != 0 { btns |= 1 << 4; }  // Square
                if (st.buttons & (1 << 0)) != 0 { btns |= 1 << 5; }  // Cross
                if (st.buttons & (1 << 1)) != 0 { btns |= 1 << 6; }  // Circle
                if (st.buttons & (1 << 3)) != 0 { btns |= 1 << 7; }  // Triangle
                if (st.buttons & (1 << 4)) != 0 { btns |= 1 << 8; }  // L1
                if (st.buttons & (1 << 5)) != 0 { btns |= 1 << 9; }  // R1
                if st.lt > 30 { btns |= 1 << 10; }                   // L2 digital
                if st.rt > 30 { btns |= 1 << 11; }                   // R2 digital
                if (st.buttons & (1 << 6)) != 0 { btns |= 1 << 12; } // Share / Create
                if (st.buttons & (1 << 7)) != 0 { btns |= 1 << 13; } // Options
                if (st.buttons & (1 << 9)) != 0 { btns |= 1 << 14; } // L3
                if (st.buttons & (1 << 10)) != 0 { btns |= 1 << 15; } // R3

                let up = (st.buttons & (1 << 11)) != 0;
                let down = (st.buttons & (1 << 12)) != 0;
                let left = (st.buttons & (1 << 13)) != 0;
                let right = (st.buttons & (1 << 14)) != 0;
                let dpad_hat: u16 = match (up, right, down, left) {
                    (true, false, false, false) => 0,
                    (true, true, false, false) => 1,
                    (false, true, false, false) => 2,
                    (false, true, true, false) => 3,
                    (false, false, true, false) => 4,
                    (false, false, true, true) => 5,
                    (false, false, false, true) => 6,
                    (true, false, false, true) => 7,
                    _ => 8,
                };

                let special: u8 = if (st.buttons & (1 << 8)) != 0 { 1 } else { 0 };

                // DS4 axes are 0..=255 (128 = center, Y inverted: 0 = up, 255 = down)
                let to_u8_x = |v: i16| -> u8 { ((v as i32 + 32768) >> 8).clamp(0, 255) as u8 };
                let to_u8_y = |v: i16| -> u8 { (255 - ((v as i32 + 32768) >> 8)).clamp(0, 255) as u8 };

                let report = vigem_client::DS4Report {
                    thumb_lx: to_u8_x(st.lx),
                    thumb_ly: to_u8_y(st.ly),
                    thumb_rx: to_u8_x(st.rx),
                    thumb_ry: to_u8_y(st.ry),
                    buttons: btns | dpad_hat,
                    special,
                    trigger_l: st.lt,
                    trigger_r: st.rt,
                };
                let _ = ds4.update(&report);
            }
            None => {}
        }
    }

    pub fn disconnect_virtual(&self) {
        *self.target.lock().unwrap() = None;
        self.active.store(false, Ordering::Relaxed);
        *self.status.lock().unwrap() = if self.driver_installed.load(Ordering::Relaxed) {
            "ViGEmBus ready — open Gamepad on phone to play".into()
        } else {
            "ViGEmBus driver not installed".into()
        };
        (self.ui_notify)();
    }

    pub fn install_driver_async(&self) {
        let status = self.status.clone();
        let installed = self.driver_installed.clone();
        let ui_notify = self.ui_notify.clone();
        std::thread::spawn(move || {
            *status.lock().unwrap() = "Downloading & installing ViGEmBus driver...".into();
            (ui_notify)();
            let ps = r#"
$url = 'https://github.com/nefarius/ViGEmBus/releases/download/v1.22.0/ViGEmBus_1.22.0_x64_x86_arm64.exe'
$out = Join-Path $env:TEMP 'ViGEmBus_Setup.exe'
Invoke-WebRequest -Uri $url -OutFile $out -UseBasicParsing
Start-Process -FilePath $out -ArgumentList '/quiet','/norestart' -Verb RunAs -Wait
"#;
            let res = Command::new("powershell")
                .args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", ps])
                .creation_flags(CREATE_NO_WINDOW)
                .status();
            let ok = res.map(|s| s.success()).unwrap_or(false)
                && vigem_client::Client::connect().is_ok();
            installed.store(ok, Ordering::Relaxed);
            *status.lock().unwrap() = if ok {
                "ViGEmBus driver installed & ready!".into()
            } else {
                "ViGEmBus install cancelled or failed (install Nefarius ViGEmBus)".into()
            };
            (ui_notify)();
        });
    }
}
