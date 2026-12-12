mod network;
mod protocol;
mod storage;

use network::WsEvent;
use protocol::{ClientMessage, ServerMessage};
use slint::{Image, ModelRc, Rgb8Pixel, SharedPixelBuffer, SharedString, VecModel};
use std::error::Error;
use std::sync::{Arc, Mutex};
use storage::{PhoneStore, SavedPc};
use tokio::sync::mpsc;

slint::include_modules!();

#[derive(Clone)]
struct ActiveSession {
    ip: String,
    port: u16,
    token: String,
    tx: mpsc::UnboundedSender<ClientMessage>,
}

struct ClientState {
    store: Mutex<PhoneStore>,
    session: Mutex<Option<ActiveSession>>,
    rt: tokio::runtime::Runtime,
}

fn sync_saved_pcs(ui: &AppWindow, state: &Arc<ClientState>) {
    let store = state.store.lock().unwrap();
    let items: Vec<SavedPcItem> = store
        .saved_pcs
        .iter()
        .map(|p| SavedPcItem {
            pc_name: SharedString::from(p.pc_name.as_str()),
            ip: SharedString::from(p.ip.as_str()),
            port: p.port as i32,
            token: SharedString::from(p.token.as_str()),
        })
        .collect();
    ui.set_saved_pcs(ModelRc::new(VecModel::from(items)));
}

fn start_connection(
    ui_weak: slint::Weak<AppWindow>,
    state: Arc<ClientState>,
    ip: String,
    port: u16,
    token: String,
    pc_name: String,
) {
    let (tx, rx) = mpsc::unbounded_channel();
    *state.session.lock().unwrap() = Some(ActiveSession {
        ip: ip.clone(),
        port,
        token: token.clone(),
        tx,
    });

    let ui_for_cb = ui_weak.clone();
    let state_for_cb = state.clone();
    let fallback_name = pc_name.clone();

    state.rt.spawn(async move {
        network::run_ws_session(ip, port, token, rx, move |ev| {
            let ui_w = ui_for_cb.clone();
            let st = state_for_cb.clone();
            let fname = fallback_name.clone();
            let _ = slint::invoke_from_event_loop(move || {
                let Some(ui) = ui_w.upgrade() else { return };
                match ev {
                    WsEvent::Connected => {
                        ui.set_connected(true);
                        ui.set_connected_pc_name(SharedString::from(fname));
                        ui.set_active_tab(0); // Jump straight to Touchpad
                        ui.set_snackbar_text(SharedString::from("Connected to PC."));
                    }
                    WsEvent::Disconnected(reason) => {
                        *st.session.lock().unwrap() = None;
                        ui.set_connected(false);
                        ui.set_streaming(false);
                        ui.set_connected_pc_name(SharedString::from(""));
                        ui.set_snackbar_text(SharedString::from(reason));
                    }
                    WsEvent::ServerMsg(msg) => match msg {
                        ServerMessage::Welcome {
                            pc_name,
                            screen_share_active,
                            ..
                        } => {
                            ui.set_connected_pc_name(SharedString::from(pc_name));
                            ui.set_streaming(screen_share_active);
                        }
                        ServerMessage::Commands { commands } => {
                            let items: Vec<RemoteCommandItem> = commands
                                .into_iter()
                                .map(|c| RemoteCommandItem {
                                    id: SharedString::from(c.id),
                                    name: SharedString::from(c.name),
                                    description: SharedString::from(c.description),
                                    destructive: c.destructive,
                                })
                                .collect();
                            ui.set_commands(ModelRc::new(VecModel::from(items)));
                        }
                        ServerMessage::CommandResult { message, .. } => {
                            ui.set_snackbar_text(SharedString::from(message));
                        }
                        ServerMessage::Clipboard { text } => {
                            let preview = if text.chars().count() > 48 {
                                format!("{}...", text.chars().take(48).collect::<String>())
                            } else {
                                text
                            };
                            ui.set_snackbar_text(SharedString::from(format!(
                                "PC Clipboard: {}",
                                preview
                            )));
                        }
                        ServerMessage::Error { message } => {
                            ui.set_snackbar_text(SharedString::from(message));
                        }
                        ServerMessage::Pong => {}
                    },
                    WsEvent::ScreenFrame { width, height, rgb } => {
                        let mut buf = SharedPixelBuffer::<Rgb8Pixel>::new(width, height);
                        let dst = buf.make_mut_bytes();
                        if dst.len() == rgb.len() {
                            dst.copy_from_slice(&rgb);
                            ui.set_screen_frame(Image::from_rgb8(buf));
                        }
                    }
                }
            });
        })
        .await;
    });
}

fn send_ws(state: &Arc<ClientState>, msg: ClientMessage) {
    if let Some(sess) = state.session.lock().unwrap().as_ref() {
        let _ = sess.tx.send(msg);
    }
}

pub fn run_app() -> Result<(), Box<dyn Error>> {
    let ui = AppWindow::new()?;
    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()?;

    let state = Arc::new(ClientState {
        store: Mutex::new(PhoneStore::load()),
        session: Mutex::new(None),
        rt,
    });

    sync_saved_pcs(&ui, &state);

    // Scan Wi-Fi for PC Hosts
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_scan_wifi(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_scanning(true);
                ui.set_snackbar_text(SharedString::from("Scanning local Wi-Fi..."));
            }
            let ui_w = ui_weak.clone();
            st.rt.spawn(async move {
                let found = network::discover_pcs().await;
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        ui.set_scanning(false);
                        let count = found.len();
                        let items: Vec<DiscoveredPcItem> = found
                            .into_iter()
                            .map(|d| DiscoveredPcItem {
                                pc_name: SharedString::from(d.pc_name),
                                ip: SharedString::from(d.ip),
                                port: d.port as i32,
                            })
                            .collect();
                        ui.set_discovered_pcs(ModelRc::new(VecModel::from(items)));
                        ui.set_snackbar_text(SharedString::from(if count == 0 {
                            "No OneControll PCs found on LAN.".to_string()
                        } else {
                            format!("Found {} PC(s) on local Wi-Fi.", count)
                        }));
                    }
                });
            });
        });
    }

    // Pair with 6-digit PIN & connect
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_pair_and_connect(move |ip, port_str, pin, dev_name| {
            let ip_s = ip.trim().to_string();
            let port: u16 = port_str.trim().parse().unwrap_or(7878);
            let pin_s = pin.trim().to_string();
            let name_s = if dev_name.trim().is_empty() {
                "Android Phone".to_string()
            } else {
                dev_name.trim().to_string()
            };

            let st_async = st.clone();
            let ui_w = ui_weak.clone();
            st.rt.spawn(async move {
                match network::pair_with_pc(&ip_s, port, &pin_s, &name_s).await {
                    Ok(resp) => {
                        let saved = SavedPc {
                            pc_name: resp.pc_name.clone(),
                            ip: ip_s.clone(),
                            port,
                            token: resp.token.clone(),
                        };
                        st_async.store.lock().unwrap().upsert_pc(saved);
                        let ui_w2 = ui_w.clone();
                        let st_ui = st_async.clone();
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ui) = ui_w2.upgrade() {
                                ui.set_pairing_pin(SharedString::from(""));
                                sync_saved_pcs(&ui, &st_ui);
                            }
                        });
                        start_connection(ui_w, st_async, ip_s, port, resp.token, resp.pc_name);
                    }
                    Err(err) => {
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ui) = ui_w.upgrade() {
                                ui.set_snackbar_text(SharedString::from(err));
                            }
                        });
                    }
                }
            });
        });
    }

    // Connect to a saved PC
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_connect_saved(move |ip, port, token, pc_name| {
            start_connection(
                ui_weak.clone(),
                st.clone(),
                ip.to_string(),
                port as u16,
                token.to_string(),
                pc_name.to_string(),
            );
        });
    }

    // Forget saved PC
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_remove_saved(move |token| {
            st.store.lock().unwrap().remove_by_token(token.as_str());
            if let Some(ui) = ui_weak.upgrade() {
                sync_saved_pcs(&ui, &st);
                ui.set_snackbar_text(SharedString::from("Removed saved PC."));
            }
        });
    }

    // Disconnect
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_disconnect(move || {
            *st.session.lock().unwrap() = None;
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_connected(false);
                ui.set_streaming(false);
                ui.set_connected_pc_name(SharedString::from(""));
            }
        });
    }

    // Touchpad & Keyboard callbacks
    {
        let st = state.clone();
        ui.on_mouse_move(move |dx, dy| send_ws(&st, ClientMessage::MouseMove { dx, dy }));
    }
    {
        let st = state.clone();
        ui.on_mouse_click(move |btn, dbl| {
            send_ws(
                &st,
                ClientMessage::MouseClick {
                    button: btn.to_string(),
                    double: dbl,
                },
            )
        });
    }
    {
        let st = state.clone();
        ui.on_mouse_scroll(move |dx, dy| send_ws(&st, ClientMessage::MouseScroll { dx, dy }));
    }
    {
        let st = state.clone();
        ui.on_send_text(move |t| {
            send_ws(
                &st,
                ClientMessage::KeyText {
                    text: t.to_string(),
                },
            )
        });
    }
    {
        let st = state.clone();
        ui.on_press_key(move |k| {
            send_ws(
                &st,
                ClientMessage::KeyPress {
                    key: k.to_string(),
                },
            )
        });
    }
    {
        let st = state.clone();
        ui.on_pull_clipboard(move || send_ws(&st, ClientMessage::RequestClipboard));
    }
    {
        let st = state.clone();
        ui.on_push_clipboard(move |t| {
            send_ws(
                &st,
                ClientMessage::SetClipboard {
                    text: t.to_string(),
                },
            )
        });
    }

    // Screen Share toggle
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_toggle_stream(move |enabled, fps, quality| {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_streaming(enabled);
            }
            send_ws(
                &st,
                ClientMessage::SetScreenShare {
                    enabled,
                    fps: Some(fps.clamp(5, 60) as u32),
                    quality: Some(quality.clamp(25, 95) as u8),
                },
            );
        });
    }

    // Refresh PC shared files
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_refresh_files(move || {
            let Some(sess) = st.session.lock().unwrap().clone() else {
                return;
            };
            let ui_w = ui_weak.clone();
            st.rt.spawn(async move {
                match network::list_remote_files(&sess.ip, sess.port, &sess.token).await {
                    Ok(files) => {
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ui) = ui_w.upgrade() {
                                let items: Vec<RemoteFileItem> = files
                                    .into_iter()
                                    .map(|f| RemoteFileItem {
                                        name: SharedString::from(f.name),
                                        size_label: SharedString::from(network::format_bytes(
                                            f.size_bytes,
                                        )),
                                    })
                                    .collect();
                                ui.set_remote_files(ModelRc::new(VecModel::from(items)));
                            }
                        });
                    }
                    Err(e) => {
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ui) = ui_w.upgrade() {
                                ui.set_snackbar_text(SharedString::from(e));
                            }
                        });
                    }
                }
            });
        });
    }

    // Download file from PC
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_download_file(move |filename| {
            let Some(sess) = st.session.lock().unwrap().clone() else {
                return;
            };
            let fname = filename.to_string();
            let ui_w = ui_weak.clone();
            st.rt.spawn(async move {
                let msg = match network::download_remote_file(
                    &sess.ip,
                    sess.port,
                    &sess.token,
                    &fname,
                )
                .await
                {
                    Ok(bytes) => {
                        let dir = PhoneStore::download_dir();
                        let _ = std::fs::create_dir_all(&dir);
                        let dest = dir.join(&fname);
                        match std::fs::write(&dest, bytes) {
                            Ok(_) => format!("Saved '{}' to Downloads.", fname),
                            Err(e) => format!("Save failed: {}", e),
                        }
                    }
                    Err(e) => e,
                };
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        ui.set_snackbar_text(SharedString::from(msg));
                    }
                });
            });
        });
    }

    // Upload quick note/file to PC
    {
        let st = state.clone();
        let ui_weak = ui.as_weak();
        ui.on_upload_note(move |name, content| {
            let Some(sess) = st.session.lock().unwrap().clone() else {
                return;
            };
            let fname = name.trim().to_string();
            let body = content.to_string();
            let ui_w = ui_weak.clone();
            st.rt.spawn(async move {
                let msg = match network::upload_text_file(
                    &sess.ip,
                    sess.port,
                    &sess.token,
                    &fname,
                    &body,
                )
                .await
                {
                    Ok(_) => format!("Uploaded '{}' to PC.", fname),
                    Err(e) => e,
                };
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        ui.set_snackbar_text(SharedString::from(msg));
                    }
                });
            });
        });
    }

    // Commands
    {
        let st = state.clone();
        ui.on_run_command(move |id| {
            send_ws(
                &st,
                ClientMessage::RunCommand {
                    command_id: id.to_string(),
                },
            )
        });
    }
    {
        let st = state.clone();
        ui.on_refresh_commands(move || send_ws(&st, ClientMessage::RequestCommands));
    }

    ui.run()?;
    Ok(())
}

#[cfg(target_os = "android")]
#[unsafe(export_name = "_ZNSt6__ndk113__hash_memoryEPKvm")]
pub unsafe extern "C" fn ndk_cxx_hash_memory(ptr: *const u8, len: usize) -> usize {
    let mut hash: u64 = 0xcbf29ce484222325;
    if !ptr.is_null() {
        let bytes = unsafe { std::slice::from_raw_parts(ptr, len) };
        for &b in bytes {
            hash ^= b as u64;
            hash = hash.wrapping_mul(0x100000001b3);
        }
    }
    hash as usize
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
fn android_main(app: slint::android::AndroidApp) {
    if let Some(path) = app.internal_data_path() {
        storage::set_base_data_dir(path);
    }
    if slint::android::init(app).is_ok() {
        let _ = run_app();
    }
}
