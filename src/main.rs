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
mod input;
mod media;
mod pairing;
mod protocol;
mod screen;
mod server;
mod stats;
mod usb_watchdog;
mod vcam;
mod vdisplay;

use config::{AppConfig, SavedCommand};
use media::MediaReceiver;
use screen::ScreenStreamer;
use server::HostState;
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

    let ai_mgr = Arc::new(ai_trackers::AiTrackerManager::new(cfg.ai_trackers.clone()));
    let ai_coding_mgr = Arc::new(ai_coding::AiCodingManager::new());
    let usb_wd = Arc::new(usb_watchdog::UsbWatchdog::new());
    let (clip_hist_tx, _) = tokio::sync::watch::channel(Vec::new());
    let (notif_tx, _) = tokio::sync::watch::channel(Vec::new());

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
        stats: StatsMonitor::new(),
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
