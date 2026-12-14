// Prevent console window in addition to Slint window in Windows release builds when, e.g., starting the app via file manager. Ignored on other platforms.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod ai_coding;
mod ai_quotas;
mod ai_trackers;
mod audio_vol;
mod commands;
mod config;
mod desktop2;
mod files_api;
mod gamepad;
mod input;
mod media;
mod pairing;
mod phone_mirror;
mod protocol;
mod screen;
mod server;
mod stats;
mod usb_watchdog;
mod vcam;
mod vdisplay;
mod wireless_battery;

use config::{AppConfig, SavedCommand};
use media::MediaReceiver;
use screen::ScreenStreamer;
use server::{HostState, PhoneFsState};
use stats::StatsMonitor;
use slint::{Image, ModelRc, Rgb8Pixel, SharedPixelBuffer, SharedString, VecModel};
use std::error::Error;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::broadcast;

slint::include_modules!();

fn sync_ui(ui: &AppWindow, state: &Arc<HostState>) {
    let cfg = state.config.lock().unwrap().clone();
    let pin = state.pairing_pin.lock().unwrap().clone();
    let connected = state.connected_device.lock().unwrap().clone();
    let transfers = state.transfers.lock().unwrap().clone();
    let activity = state.activity.lock().unwrap().clone();

    let lan_address = format!("{}:{}", state.lan_ip, cfg.port);
    let qr_payload = pairing::build_qr_payload(&state.lan_ip, cfg.port, &pin, &state.pc_name);

    ui.set_pc_name(SharedString::from(state.pc_name.as_str()));
    ui.set_lan_address(SharedString::from(lan_address.as_str()));
    ui.set_pairing_pin(SharedString::from(pairing::format_pin_display(&pin)));
    ui.set_qr_image(pairing::render_qr_image(&qr_payload));
    ui.set_server_running(state.server_running.load(Ordering::Relaxed));
    ui.set_gamepad_driver_installed(state.gamepad.driver_installed.load(Ordering::Relaxed));
    ui.set_gamepad_status(SharedString::from(
        state.gamepad.status.lock().unwrap().as_str(),
    ));
    ui.set_connected_device_name(SharedString::from(
        connected.as_ref().map(|d| d.name.as_str()).unwrap_or(""),
    ));

    let connected_id = connected.as_ref().map(|d| d.id.as_str());
    let device_items: Vec<TrustedDeviceItem> = cfg
        .trusted_devices
        .iter()
        .map(|d| TrustedDeviceItem {
            id: SharedString::from(d.id.as_str()),
            name: SharedString::from(d.name.as_str()),
            paired_at: SharedString::from(d.paired_at.as_str()),
            connected: connected_id == Some(d.id.as_str()),
        })
        .collect();
    ui.set_trusted_devices(ModelRc::new(VecModel::from(device_items)));

    ui.set_allow_mouse(cfg.permissions.allow_mouse);
    ui.set_allow_keyboard(cfg.permissions.allow_keyboard);
    ui.set_allow_clipboard(cfg.permissions.allow_clipboard);

    ui.set_theme_id(SharedString::from(cfg.theme_id.as_str()));
    ui.set_accent_id(SharedString::from(cfg.accent_id.as_str()));
    ui.set_is_light(cfg.is_light);
    ui.set_sync_theme(cfg.sync_theme);
    let theme_global = ui.global::<Theme>();
    theme_global.set_theme_id(SharedString::from(cfg.theme_id.as_str()));
    theme_global.set_accent_id(SharedString::from(cfg.accent_id.as_str()));
    theme_global.set_is_light(cfg.is_light);

    ui.set_screen_share_active(state.screen.active.load(Ordering::Relaxed));
    ui.set_screen_fps(state.screen.fps.load(Ordering::Relaxed) as i32);
    ui.set_screen_quality(state.screen.quality.load(Ordering::Relaxed) as i32);

    ui.set_phone_mic_active(state.media.mic_active.load(Ordering::Relaxed));
    ui.set_phone_mic_muted(state.media.mic_muted.load(Ordering::Relaxed));
    ui.set_phone_mic_level(state.media.mic_level.load(Ordering::Relaxed) as i32);
    ui.set_audio_output_device(SharedString::from(
        state.media.output_device_name.lock().unwrap().as_str(),
    ));
    ui.set_phone_camera_active(state.media.camera_active.load(Ordering::Relaxed));
    ui.set_virtual_cam_active(state.media.vcam.active.load(Ordering::Relaxed));
    ui.set_camera_stream_url(SharedString::from(format!(
        "http://127.0.0.1:{}/camera",
        cfg.port
    )));

    ui.set_download_dir(SharedString::from(
        cfg.download_dir.to_string_lossy().as_ref(),
    ));

    let transfer_items: Vec<FileTransferItem> = transfers
        .iter()
        .map(|t| FileTransferItem {
            id: SharedString::from(t.id.as_str()),
            filename: SharedString::from(t.filename.as_str()),
            direction: SharedString::from(t.direction.as_str()),
            size_label: SharedString::from(HostState::format_bytes(t.size_bytes)),
            progress: t.progress,
            status: SharedString::from(t.status.as_str()),
            timestamp: SharedString::from(t.timestamp.as_str()),
        })
        .collect();
    ui.set_transfers(ModelRc::new(VecModel::from(transfer_items)));

    let pfs = state.phone_fs.lock().unwrap().clone();
    ui.set_phone_current_path(SharedString::from(if pfs.current_path.is_empty() {
        "/storage/emulated/0"
    } else {
        pfs.current_path.as_str()
    }));
    ui.set_phone_can_go_up(pfs.parent_path.is_some());
    ui.set_phone_permission_needed(pfs.permission_needed);
    ui.set_phone_fs_status(SharedString::from(pfs.status.as_str()));
    let clip_label = if pfs.clipboard_paths.is_empty() {
        String::new()
    } else {
        let mode = if pfs.clipboard_mode == "move" {
            "Move"
        } else {
            "Copy"
        };
        let first_name = pfs.clipboard_paths[0]
            .rsplit('/')
            .next()
            .unwrap_or("item");
        format!("Ready to {}: {}", mode, first_name)
    };
    ui.set_phone_clipboard_label(SharedString::from(clip_label.as_str()));
    let phone_file_items: Vec<PhoneFileItem> = pfs
        .entries
        .iter()
        .map(|e| PhoneFileItem {
            name: SharedString::from(e.name.as_str()),
            path: SharedString::from(e.path.as_str()),
            is_dir: e.is_dir,
            size_label: SharedString::from(if e.is_dir {
                String::new()
            } else {
                HostState::format_bytes(e.size_bytes)
            }),
            kind: SharedString::from(e.kind.as_str()),
        })
        .collect();
    ui.set_phone_files(ModelRc::new(VecModel::from(phone_file_items)));

    let command_items: Vec<CustomCommandItem> = cfg
        .commands
        .iter()
        .map(|c| CustomCommandItem {
            id: SharedString::from(c.id.as_str()),
            name: SharedString::from(c.name.as_str()),
            command: SharedString::from(c.command.as_str()),
            description: SharedString::from(c.description.as_str()),
            builtin: c.builtin,
            destructive: c.destructive,
            enabled: c.enabled,
        })
        .collect();
    ui.set_commands(ModelRc::new(VecModel::from(command_items)));

    let activity_items: Vec<ActivityItem> = activity
        .iter()
        .map(|a| ActivityItem {
            timestamp: SharedString::from(a.timestamp.as_str()),
            category: SharedString::from(a.category.as_str()),
            message: SharedString::from(a.message.as_str()),
        })
        .collect();
    ui.set_recent_activity(ModelRc::new(VecModel::from(activity_items)));
}

fn main() -> Result<(), Box<dyn Error>> {
    let ui = AppWindow::new()?;
    let cfg = AppConfig::load_or_default();
    let initial_fps = cfg.screen_fps;
    let initial_quality = cfg.screen_quality;

    let screen_streamer = ScreenStreamer::new(initial_fps, initial_quality);
    screen_streamer.spawn_capture_loop();
    let (clipboard_tx, _) = broadcast::channel(8);

    // Late-bound UI notifier so background server tasks safely trigger UI refreshes
    let ui_weak_for_notify = ui.as_weak();
    let state_slot: Arc<Mutex<Option<Arc<HostState>>>> = Arc::new(Mutex::new(None));
    let state_slot_for_notify = state_slot.clone();

    let ui_notify: Arc<dyn Fn() + Send + Sync> = Arc::new(move || {
        let ui_weak = ui_weak_for_notify.clone();
        let slot = state_slot_for_notify.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let (Some(ui), Some(st)) = (ui_weak.upgrade(), slot.lock().unwrap().clone()) {
                sync_ui(&ui, &st);
            }
        });
    });

    let ui_weak_for_cam = ui.as_weak();
    let camera_preview_notify: Arc<dyn Fn(u32, u32, Vec<u8>) + Send + Sync> =
        Arc::new(move |w, h, rgb| {
            let ui_weak = ui_weak_for_cam.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    let mut buf = SharedPixelBuffer::<Rgb8Pixel>::new(w, h);
                    let dst = buf.make_mut_bytes();
                    if dst.len() == rgb.len() {
                        dst.copy_from_slice(&rgb);
                        ui.set_phone_camera_frame(Image::from_rgb8(buf));
                        ui.set_phone_camera_active(true);
                    }
                }
            });
        });

    let ui_weak_for_mirror = ui.as_weak();
    let mirror_frame_pending = Arc::new(AtomicBool::new(false));
    let mirror_frame_notify: Arc<dyn Fn(u32, u32, Vec<u8>) + Send + Sync> =
        Arc::new(move |w, h, rgb| {
            // Drop intermediate frame if Slint UI thread is still painting the previous one
            if mirror_frame_pending.swap(true, Ordering::AcqRel) {
                return;
            }
            let ui_weak = ui_weak_for_mirror.clone();
            let pending = mirror_frame_pending.clone();
            if slint::invoke_from_event_loop(move || {
                pending.store(false, Ordering::Release);
                if let Some(ui) = ui_weak.upgrade() {
                    let mut buf = SharedPixelBuffer::<Rgb8Pixel>::new(w, h);
                    let dst = buf.make_mut_bytes();
                    if dst.len() == rgb.len() {
                        dst.copy_from_slice(&rgb);
                        ui.set_mirror_frame(Image::from_rgb8(buf));
                    }
                }
            })
            .is_err()
            {
                mirror_frame_pending.store(false, Ordering::Release);
            }
        });

    let ui_weak_for_mirror_status = ui.as_weak();
    let mirror_slot: Arc<Mutex<Option<Arc<phone_mirror::PhoneMirrorController>>>> =
        Arc::new(Mutex::new(None));
    let mirror_slot_for_notify = mirror_slot.clone();
    let mirror_ui_notify: Arc<dyn Fn() + Send + Sync> = Arc::new(move || {
        let ui_weak = ui_weak_for_mirror_status.clone();
        let slot = mirror_slot_for_notify.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let (Some(ui), Some(m)) = (ui_weak.upgrade(), slot.lock().unwrap().clone()) {
                ui.set_mirror_active(m.active.load(Ordering::Relaxed));
                ui.set_mirror_serial(SharedString::from(m.serial.lock().unwrap().as_str()));
                ui.set_mirror_status(SharedString::from(m.status.lock().unwrap().as_str()));
                ui.set_mirror_fps(m.fps.load(Ordering::Relaxed) as i32);
                ui.set_mirror_frame_w(m.device_width.load(Ordering::Relaxed) as i32);
                ui.set_mirror_frame_h(m.device_height.load(Ordering::Relaxed) as i32);
                ui.set_mirror_resolution(m.target_resolution.load(Ordering::Relaxed) as i32);
                ui.set_mirror_target_fps(m.target_fps.load(Ordering::Relaxed) as i32);
                ui.set_mirror_fast_touch(m.fast_touch.load(Ordering::Relaxed));
                let devs: Vec<SharedString> = m
                    .adb_devices
                    .lock()
                    .unwrap()
                    .iter()
                    .map(|s| SharedString::from(s.as_str()))
                    .collect();
                ui.set_mirror_adb_devices(ModelRc::new(VecModel::from(devs)));
            }
        });
    });
    let mirror = Arc::new(phone_mirror::PhoneMirrorController::new(
        mirror_frame_notify,
        mirror_ui_notify.clone(),
    ));
    *mirror_slot.lock().unwrap() = Some(mirror.clone());
    (mirror_ui_notify)();

    let ai_mgr = Arc::new(ai_trackers::AiTrackerManager::new(cfg.ai_trackers.clone()));
    let ai_coding_mgr = Arc::new(ai_coding::AiCodingManager::new());
    let usb_wd = Arc::new(usb_watchdog::UsbWatchdog::new());
    let gamepad_ctrl = Arc::new(gamepad::GamepadController::new(ui_notify.clone()));
    let (clip_hist_tx, _) = tokio::sync::watch::channel(Vec::new());
    let (notif_tx, _) = tokio::sync::watch::channel(Vec::new());
    let (phone_fs_tx, _) = broadcast::channel(32);

    let state_slot_for_batt = state_slot.clone();
    let on_battery_alert: Arc<dyn Fn(String, String) + Send + Sync> =
        Arc::new(move |title, body| {
            if let Some(st) = state_slot_for_batt.lock().unwrap().clone() {
                st.log_activity("Battery", format!("{}: {}", title, body));
                st.push_notification("PC", "Wireless Battery".into(), title, body);
            }
        });

    let state = Arc::new(HostState {
        pc_name: pairing::detect_pc_name(),
        lan_ip: pairing::detect_lan_ip(),
        config: Mutex::new(cfg),
        pairing_pin: Mutex::new(pairing::generate_pin()),
        connected_device: Mutex::new(None),
        transfers: Mutex::new(Vec::new()),
        activity: Mutex::new(Vec::new()),
        screen: screen_streamer,
        media: MediaReceiver::new(camera_preview_notify),
        stats: StatsMonitor::new(on_battery_alert),
        ai_trackers: ai_mgr,
        ai_coding: ai_coding_mgr,
        usb_watchdog: usb_wd,
        clipboard_history: Mutex::new(Vec::new()),
        clipboard_history_tx: clip_hist_tx,
        notifications: Mutex::new(Vec::new()),
        notifications_tx: notif_tx,
        vdisplay: vdisplay::VirtualDisplayManager::new(),
        desktop2_isolated_input: AtomicBool::new(true),
        clipboard_tx,
        phone_fs: Mutex::new(PhoneFsState {
            current_path: "/storage/emulated/0".into(),
            status: "Connect a phone to browse phone storage".into(),
            ..Default::default()
        }),
        phone_fs_tx,
        phone_mirror: mirror.clone(),
        gamepad: gamepad_ctrl.clone(),
        server_running: AtomicBool::new(false),
        ui_notify,
    });
    *state_slot.lock().unwrap() = Some(state.clone());

    ui.set_screen_resolution(SharedString::from(ScreenStreamer::primary_monitor_label()));
    sync_ui(&ui, &state);

    // Start local Wi-Fi Axum + UDP discovery server on a dedicated Tokio thread
    let server_state = state.clone();
    std::thread::spawn(move || {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .expect("Failed to initialize Tokio runtime");
        rt.block_on(server::run_lan_server(server_state));
    });

    // Wire UI callbacks
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_regenerate_pin(move || {
            *st.pairing_pin.lock().unwrap() = pairing::generate_pin();
            st.log_activity("Pairing", "Generated a new 6-digit pairing PIN");
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_status_banner(SharedString::from("Pairing PIN updated."));
                sync_ui(&ui, &st);
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_copy_address(move || {
            let port = st.config.lock().unwrap().port;
            let addr = format!("{}:{}", st.lan_ip, port);
            let _ = input::write_clipboard_text(&addr);
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_status_banner(SharedString::from(format!("Copied {} to clipboard.", addr)));
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_revoke_device(move |device_id| {
            {
                let mut cfg = st.config.lock().unwrap();
                cfg.trusted_devices.retain(|d| d.id != device_id.as_str());
                let _ = cfg.save();
            }
            st.log_activity("Pairing", "Revoked trusted phone access");
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_status_banner(SharedString::from("Trusted phone revoked."));
                sync_ui(&ui, &st);
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_push_clipboard(move || match input::read_clipboard_text() {
            Ok(text) if !text.is_empty() => {
                let _ = st.clipboard_tx.send(text.clone());
                let preview = if text.chars().count() > 80 {
                    format!("{}...", text.chars().take(80).collect::<String>())
                } else {
                    text
                };
                st.log_activity("Clipboard", "Sent PC clipboard to connected phone");
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_clipboard_preview(SharedString::from(preview));
                    ui.set_status_banner(SharedString::from("Clipboard pushed to connected phone."));
                }
            }
            _ => {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_status_banner(SharedString::from("PC clipboard is empty or non-text."));
                }
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_permissions_changed(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let mut cfg = st.config.lock().unwrap();
                cfg.permissions.allow_mouse = ui.get_allow_mouse();
                cfg.permissions.allow_keyboard = ui.get_allow_keyboard();
                cfg.permissions.allow_clipboard = ui.get_allow_clipboard();
                let _ = cfg.save();
            }
            st.log_activity("Security", "Updated remote input permissions");
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_toggle_screen_share(move || {
            let next = !st.screen.active.load(Ordering::Relaxed);
            st.screen.active.store(next, Ordering::Relaxed);
            st.log_activity(
                "Screen",
                if next {
                    "Screen share enabled on PC"
                } else {
                    "Screen share stopped on PC"
                },
            );
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_set_screen_fps(move |fps| {
            let clamped = fps.clamp(5, 60) as u32;
            st.screen.fps.store(clamped, Ordering::Relaxed);
            {
                let mut cfg = st.config.lock().unwrap();
                cfg.screen_fps = clamped;
                let _ = cfg.save();
            }
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_set_screen_quality(move |quality| {
            let clamped = quality.clamp(25, 95) as u8;
            st.screen.quality.store(clamped, Ordering::Relaxed);
            {
                let mut cfg = st.config.lock().unwrap();
                cfg.screen_quality = clamped;
                let _ = cfg.save();
            }
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }

    {
        let st = state.clone();
        ui.on_toggle_mic_mute(move |muted| {
            st.media.mic_muted.store(muted, Ordering::Relaxed);
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_cycle_audio_output(move || {
            let devs = st.media.refresh_devices();
            if devs.is_empty() {
                return;
            }
            let current = st.media.output_device_name.lock().unwrap().clone();
            let idx = devs.iter().position(|d| d == &current).unwrap_or(0);
            let next = &devs[(idx + 1) % devs.len()];
            st.media.select_output_device(next);
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_status_banner(SharedString::from(format!("Audio output: {}", next)));
                sync_ui(&ui, &st);
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_toggle_virtual_cam(move || {
            let currently_active = st.media.vcam.active.load(Ordering::Relaxed);
            if currently_active {
                st.media.vcam.stop_virtual_camera();
                st.log_activity("Camera", "Stopped OneControll Virtual Webcam");
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_virtual_cam_active(false);
                    ui.set_status_banner(SharedString::from("OneControll Virtual Webcam stopped."));
                }
            } else {
                let st_bg = st.clone();
                let ui_w = ui_weak.clone();
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_status_banner(SharedString::from("Starting OneControll Virtual Webcam..."));
                }
                std::thread::spawn(move || {
                    let result = st_bg.media.vcam.start_virtual_camera();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w.upgrade() {
                            match result {
                                Ok(msg) => {
                                    ui.set_virtual_cam_active(true);
                                    ui.set_status_banner(SharedString::from(msg));
                                }
                                Err(err) => {
                                    ui.set_virtual_cam_active(false);
                                    ui.set_status_banner(SharedString::from(err));
                                }
                            }
                        }
                    });
                });
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_install_virtual_mic(move || {
            let st_bg = st.clone();
            let ui_w = ui_weak.clone();
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_status_banner(SharedString::from("Installing bundled Virtual Mic driver (approve UAC prompt)..."));
            }
            std::thread::spawn(move || {
                let res = vcam::install_virtual_mic_driver();
                let selected = st_bg.media.auto_select_vb_cable();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        let msg = match (res, selected) {
                            (Ok(_), Some(dev)) => format!("Virtual Mic ready! Routed to {}. Select 'CABLE Output' in Discord.", dev),
                            (Ok(ok), None) => ok,
                            (Err(err), _) => err,
                        };
                        ui.set_status_banner(SharedString::from(msg));
                        sync_ui(&ui, &st_bg);
                    }
                });
            });
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_rotate_camera(move || {
            let cur = st.media.camera_rotation.load(Ordering::Relaxed);
            let next = (cur + 90) % 360;
            st.media.camera_rotation.store(next, Ordering::Relaxed);
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_status_banner(SharedString::from(format!("Camera rotation: {}°", next)));
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_mirror_camera(move || {
            let cur = st.media.camera_mirror.load(Ordering::Relaxed);
            st.media.camera_mirror.store(!cur, Ordering::Relaxed);
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_status_banner(SharedString::from(if !cur {
                    "Camera mirrored."
                } else {
                    "Camera mirror off."
                }));
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_copy_camera_url(move || {
            let port = st.config.lock().unwrap().port;
            let url = format!("http://127.0.0.1:{}/camera", port);
            let _ = input::write_clipboard_text(&url);
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_status_banner(SharedString::from(format!("Copied {} to clipboard.", url)));
            }
        });
    }

    {
        let st = state.clone();
        ui.on_open_download_folder(move || {
            let dir = st.config.lock().unwrap().download_dir.clone();
            let _ = commands::open_folder_in_explorer(&dir);
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_clear_transfer_history(move || {
            st.transfers.lock().unwrap().clear();
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }

    // ── Phone Storage Explorer callbacks ──
    {
        let st = state.clone();
        ui.on_phone_fs_open(move |path| {
            st.request_phone_fs_list(path.to_string(), String::new());
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_up(move || {
            let parent = st.phone_fs.lock().unwrap().parent_path.clone();
            if let Some(p) = parent {
                st.request_phone_fs_list(p, String::new());
            }
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_refresh(move || {
            let (cur, q) = {
                let fs = st.phone_fs.lock().unwrap();
                (fs.current_path.clone(), fs.query.clone())
            };
            st.request_phone_fs_list(cur, q);
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_search(move |query| {
            let cur = st.phone_fs.lock().unwrap().current_path.clone();
            st.request_phone_fs_list(cur, query.to_string());
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_mkdir(move |folder_name| {
            let cur = st.phone_fs.lock().unwrap().current_path.clone();
            st.request_phone_fs_op("mkdir", String::new(), folder_name.to_string(), Vec::new(), cur);
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_rename(move |path, new_name| {
            st.request_phone_fs_op("rename", path.to_string(), new_name.to_string(), Vec::new(), String::new());
        });
    }
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_phone_fs_copy(move |path, _name| {
            {
                let mut fs = st.phone_fs.lock().unwrap();
                fs.clipboard_mode = "copy".into();
                fs.clipboard_paths = vec![path.to_string()];
            }
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_phone_fs_move(move |path, _name| {
            {
                let mut fs = st.phone_fs.lock().unwrap();
                fs.clipboard_mode = "move".into();
                fs.clipboard_paths = vec![path.to_string()];
            }
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_paste(move || {
            let (mode, sources, dest) = {
                let mut fs = st.phone_fs.lock().unwrap();
                let m = fs.clipboard_mode.clone();
                let s = fs.clipboard_paths.clone();
                let d = fs.current_path.clone();
                if m == "move" {
                    fs.clipboard_mode.clear();
                    fs.clipboard_paths.clear();
                }
                (m, s, d)
            };
            if !sources.is_empty() && (mode == "copy" || mode == "move") {
                st.request_phone_fs_op(&mode, String::new(), String::new(), sources, dest);
            }
        });
    }
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_phone_fs_clear_clipboard(move || {
            {
                let mut fs = st.phone_fs.lock().unwrap();
                fs.clipboard_mode.clear();
                fs.clipboard_paths.clear();
            }
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_delete(move |path| {
            st.request_phone_fs_op("delete", path.to_string(), String::new(), vec![path.to_string()], String::new());
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_download(move |path| {
            st.request_phone_fs_op("upload_to_pc", path.to_string(), String::new(), Vec::new(), String::new());
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_request_permission(move || {
            st.request_phone_fs_op("request_permission", String::new(), String::new(), Vec::new(), String::new());
        });
    }

    // ── Phone Mirror & Control callbacks ──
    {
        let st = state.clone();
        ui.on_install_gamepad_driver(move || {
            st.gamepad.install_driver_async();
        });
    }
    {
        let st = state.clone();
        ui.on_check_gamepad_driver(move || {
            st.gamepad.check_driver();
        });
    }
    {
        let m = mirror.clone();
        let st = state.clone();
        ui.on_toggle_mirror(move || {
            let max_height = m.target_resolution.load(Ordering::Relaxed);
            let fps = m.target_fps.load(Ordering::Relaxed);
            if m.active.load(Ordering::Relaxed) {
                let _ = st.phone_fs_tx.send(protocol::ServerMessage::SetPhoneMirror {
                    enabled: false,
                    max_height,
                    fps,
                });
                m.stop();
            } else {
                let _ = st.phone_fs_tx.send(protocol::ServerMessage::SetPhoneMirror {
                    enabled: true,
                    max_height,
                    fps,
                });
                m.start();
            }
        });
    }
    {
        let m = mirror.clone();
        ui.on_refresh_adb(move || {
            let _ = m.refresh_devices();
        });
    }
    {
        let m = mirror.clone();
        ui.on_select_adb_device(move |ser| {
            m.select_device(ser.as_str());
        });
    }
    {
        let m = mirror.clone();
        let st = state.clone();
        ui.on_set_mirror_resolution(move |res| {
            m.set_resolution(res as u32);
            if m.active.load(Ordering::Relaxed) {
                let _ = st.phone_fs_tx.send(protocol::ServerMessage::SetPhoneMirror {
                    enabled: true,
                    max_height: m.target_resolution.load(Ordering::Relaxed),
                    fps: m.target_fps.load(Ordering::Relaxed),
                });
            }
        });
    }
    {
        let m = mirror.clone();
        let st = state.clone();
        ui.on_set_mirror_fps(move |fps| {
            m.set_target_fps(fps as u32);
            if m.active.load(Ordering::Relaxed) {
                let _ = st.phone_fs_tx.send(protocol::ServerMessage::SetPhoneMirror {
                    enabled: true,
                    max_height: m.target_resolution.load(Ordering::Relaxed),
                    fps: m.target_fps.load(Ordering::Relaxed),
                });
            }
        });
    }
    {
        let m = mirror.clone();
        ui.on_connect_wireless_adb(move |addr| {
            m.connect_wireless_adb(addr.as_str());
        });
    }
    {
        let m = mirror.clone();
        let st = state.clone();
        ui.on_phone_tap(move |nx, ny| {
            if m.fast_touch.load(Ordering::Relaxed) {
                let _ = st.phone_fs_tx.send(protocol::ServerMessage::PhoneInput {
                    kind: "tap".into(),
                    nx,
                    ny,
                    nx2: 0.0,
                    ny2: 0.0,
                    duration_ms: 0,
                    keycode: 0,
                    text: String::new(),
                });
            } else {
                m.tap_normalized(nx, ny);
            }
        });
    }
    {
        let m = mirror.clone();
        let st = state.clone();
        ui.on_phone_swipe(move |x1, y1, x2, y2| {
            if m.fast_touch.load(Ordering::Relaxed) {
                let _ = st.phone_fs_tx.send(protocol::ServerMessage::PhoneInput {
                    kind: "swipe".into(),
                    nx: x1,
                    ny: y1,
                    nx2: x2,
                    ny2: y2,
                    duration_ms: 160,
                    keycode: 0,
                    text: String::new(),
                });
            } else {
                m.swipe_normalized(x1, y1, x2, y2, 180);
            }
        });
    }
    {
        let m = mirror.clone();
        let st = state.clone();
        ui.on_phone_key(move |code| {
            if m.fast_touch.load(Ordering::Relaxed) && matches!(code, 3 | 4 | 26 | 187) {
                let _ = st.phone_fs_tx.send(protocol::ServerMessage::PhoneInput {
                    kind: "key".into(),
                    nx: 0.0,
                    ny: 0.0,
                    nx2: 0.0,
                    ny2: 0.0,
                    duration_ms: 0,
                    keycode: code,
                    text: String::new(),
                });
            } else {
                m.send_keyevent(code);
            }
        });
    }
    {
        let m = mirror.clone();
        ui.on_phone_send_text(move |txt| {
            m.send_text(txt.as_str());
        });
    }
    {
        let m = mirror.clone();
        ui.on_phone_paste_clipboard(move || {
            if let Ok(clip) = input::read_clipboard_text() {
                m.send_text(&clip);
            }
        });
    }
    {
        let m = mirror.clone();
        let st = state.clone();
        ui.on_phone_screenshot(move || {
            let dir = st.config.lock().unwrap().download_dir.clone();
            m.screenshot_to_pc(&dir);
        });
    }
    {
        let m = mirror.clone();
        ui.on_phone_install_apk(move || {
            m.install_apk_dialog();
        });
    }
    {
        let m = mirror.clone();
        ui.on_phone_rotate(move || {
            m.toggle_rotation();
        });
    }
    {
        let m = mirror.clone();
        ui.on_phone_notifications(move || {
            m.expand_notifications();
        });
    }
    {
        let m = mirror.clone();
        ui.on_launch_scrcpy(move || {
            m.launch_scrcpy();
        });
    }

    // ── Theme & Settings callbacks ──
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_set_theme(move |theme_id, accent_id, is_light| {
            let should_sync = {
                let mut cfg = st.config.lock().unwrap();
                cfg.theme_id = theme_id.to_string();
                cfg.accent_id = accent_id.to_string();
                cfg.is_light = is_light;
                let _ = cfg.save();
                cfg.sync_theme
            };
            if should_sync {
                let _ = st.phone_fs_tx.send(protocol::ServerMessage::ThemeSync {
                    theme_id: theme_id.to_string(),
                    accent_id: accent_id.to_string(),
                    is_light,
                });
            }
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_set_sync_theme(move |sync| {
            let (t, a, l) = {
                let mut cfg = st.config.lock().unwrap();
                cfg.sync_theme = sync;
                let _ = cfg.save();
                (cfg.theme_id.clone(), cfg.accent_id.clone(), cfg.is_light)
            };
            if sync {
                let _ = st.phone_fs_tx.send(protocol::ServerMessage::ThemeSync {
                    theme_id: t,
                    accent_id: a,
                    is_light: l,
                });
            }
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }
    {
        let st = state.clone();
        ui.on_phone_fs_send_pc_file(move || {
            let st_bg = st.clone();
            std::thread::spawn(move || {
                use std::os::windows::process::CommandExt;
                let ps = r#"
Add-Type -AssemblyName System.Windows.Forms
$dlg = New-Object System.Windows.Forms.OpenFileDialog
$dlg.Title = 'Select a PC file to send to phone'
if ($dlg.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) {
    Write-Output $dlg.FileName
}
"#;
                if let Ok(out) = std::process::Command::new("powershell")
                    .args(["-NoProfile", "-STA", "-Command", ps])
                    .creation_flags(0x0800_0000)
                    .output()
                {
                    let picked = String::from_utf8_lossy(&out.stdout).trim().to_string();
                    if !picked.is_empty() {
                        let dest_dir = st_bg.phone_fs.lock().unwrap().current_path.clone();
                        let fname = std::path::Path::new(&picked)
                            .file_name()
                            .map(|n| n.to_string_lossy().to_string())
                            .unwrap_or_else(|| "file".into());
                        st_bg.request_phone_fs_op("download_from_pc", picked, fname, Vec::new(), dest_dir);
                    }
                }
            });
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_run_command(move |cmd_id| {
            let found = st
                .config
                .lock()
                .unwrap()
                .commands
                .iter()
                .find(|c| c.id == cmd_id.as_str())
                .cloned();
            if let Some(cmd) = found {
                let msg = match commands::execute_command(&cmd) {
                    Ok(ok) => ok,
                    Err(err) => err,
                };
                st.log_activity("Command", msg.clone());
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_status_banner(SharedString::from(msg));
                    sync_ui(&ui, &st);
                }
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_toggle_command(move |cmd_id, enabled| {
            {
                let mut cfg = st.config.lock().unwrap();
                if let Some(cmd) = cfg.commands.iter_mut().find(|c| c.id == cmd_id.as_str()) {
                    cmd.enabled = enabled;
                }
                let _ = cfg.save();
            }
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_delete_command(move |cmd_id| {
            {
                let mut cfg = st.config.lock().unwrap();
                cfg.commands
                    .retain(|c| c.builtin || c.id != cmd_id.as_str());
                let _ = cfg.save();
            }
            st.log_activity("Command", "Removed custom command");
            if let Some(ui) = ui_weak.upgrade() {
                sync_ui(&ui, &st);
            }
        });
    }

    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_add_command(move |name, shell, desc| {
            let clean_name = name.trim().to_string();
            let clean_shell = shell.trim().to_string();
            if clean_name.is_empty() || clean_shell.is_empty() {
                return;
            }
            {
                let mut cfg = st.config.lock().unwrap();
                cfg.commands.push(SavedCommand {
                    id: format!("custom-{}", pairing::generate_token(8)),
                    name: clean_name.clone(),
                    command: clean_shell,
                    description: desc.trim().to_string(),
                    builtin: false,
                    destructive: false,
                    enabled: true,
                });
                let _ = cfg.save();
            }
            st.log_activity("Command", format!("Added custom command '{}'", clean_name));
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_status_banner(SharedString::from(format!("Added '{}'.", clean_name)));
                sync_ui(&ui, &st);
            }
        });
    }

    ui.run()?;
    Ok(())
}
