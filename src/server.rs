use crate::audio_vol;
use crate::commands;
use crate::config::{AppConfig, SavedCommand, TrustedDevice};
use crate::desktop2;
use crate::input::{self, InputController};
use crate::media::MediaReceiver;
use crate::pairing;
use crate::protocol::{
    ClientMessage, DiscoveryReply, PairRequest, PairResponse, PublicCommand, RemoteFileEntry,
    ServerMessage, BIN_CAMERA_JPEG, BIN_MIC_PCM16,
};
use crate::screen::ScreenStreamer;
use crate::stats::StatsMonitor;
use crate::vdisplay::VirtualDisplayManager;
use axum::body::Body;
use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{DefaultBodyLimit, Multipart, Path, Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use chrono::Local;
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use tokio::io::AsyncWriteExt;
use tokio::net::UdpSocket;
use tokio::sync::broadcast;
use tokio_util::io::ReaderStream;

#[derive(Debug, Clone)]
pub struct TransferRecord {
    pub id: String,
    pub filename: String,
    pub direction: String,
    pub size_bytes: u64,
    pub progress: f32,
    pub status: String,
    pub timestamp: String,
}

#[derive(Debug, Clone)]
pub struct ActivityRecord {
    pub timestamp: String,
    pub category: String,
    pub message: String,
}

pub struct HostState {
    pub pc_name: String,
    pub lan_ip: String,
    pub config: Mutex<AppConfig>,
    pub pairing_pin: Mutex<String>,
    pub connected_device: Mutex<Option<TrustedDevice>>,
    pub transfers: Mutex<Vec<TransferRecord>>,
    pub activity: Mutex<Vec<ActivityRecord>>,
    pub screen: ScreenStreamer,
    pub media: MediaReceiver,
    pub stats: StatsMonitor,
    pub vdisplay: VirtualDisplayManager,
    pub desktop2_isolated_input: std::sync::atomic::AtomicBool,
    pub clipboard_tx: broadcast::Sender<String>,
    pub server_running: std::sync::atomic::AtomicBool,
    pub ui_notify: Arc<dyn Fn() + Send + Sync>,
}

impl HostState {
    pub fn log_activity(&self, category: &str, message: impl Into<String>) {
        let mut list = self.activity.lock().unwrap();
        list.insert(
            0,
            ActivityRecord {
                timestamp: Local::now().format("%H:%M:%S").to_string(),
                category: category.to_string(),
                message: message.into(),
            },
        );
        list.truncate(25);
        drop(list);
        (self.ui_notify)();
    }

    pub fn validate_token(&self, token: &str) -> Option<TrustedDevice> {
        let cfg = self.config.lock().unwrap();
        cfg.trusted_devices
            .iter()
            .find(|d| d.token == token)
            .cloned()
    }

    pub fn format_bytes(bytes: u64) -> String {
        const KB: f64 = 1024.0;
        const MB: f64 = KB * 1024.0;
        const GB: f64 = MB * 1024.0;
        let b = bytes as f64;
        if b >= GB {
            format!("{:.2} GB", b / GB)
        } else if b >= MB {
            format!("{:.1} MB", b / MB)
        } else if b >= KB {
            format!("{:.1} KB", b / KB)
        } else {
            format!("{} B", bytes)
        }
    }
}

pub async fn run_lan_server(state: Arc<HostState>) {
    let (port, discovery_port) = {
        let cfg = state.config.lock().unwrap();
        (cfg.port, cfg.discovery_port)
    };

    // Spawn UDP LAN discovery responder
    let disc_state = state.clone();
    tokio::spawn(async move {
        run_discovery_responder(disc_state, discovery_port).await;
    });

    let app = Router::new()
        .route("/api/health", get(health_handler))
        .route("/api/pair", post(pair_handler))
        .route("/ws", get(ws_handler))
        .route("/api/files", get(list_files_handler).post(upload_file_handler))
        .route("/api/files/{filename}", get(download_file_handler))
        .route("/stream/camera.mjpeg", get(camera_mjpeg_handler))
        .route("/camera", get(camera_html_handler))
        // Allow streaming file transfers up to 2 GB
        .layer(DefaultBodyLimit::max(2 * 1024 * 1024 * 1024))
        .with_state(state.clone());

    let bind_addr = format!("0.0.0.0:{}", port);
    match tokio::net::TcpListener::bind(&bind_addr).await {
        Ok(listener) => {
            state.server_running.store(true, Ordering::Relaxed);
            state.log_activity("Server", format!("Listening on {}:{}", state.lan_ip, port));
            if let Err(e) = axum::serve(listener, app).await {
                state.server_running.store(false, Ordering::Relaxed);
                state.log_activity("Error", format!("Server stopped: {}", e));
            }
        }
        Err(e) => {
            state.server_running.store(false, Ordering::Relaxed);
            state.log_activity("Error", format!("Failed to bind {}: {}", bind_addr, e));
        }
    }
}

async fn run_discovery_responder(state: Arc<HostState>, discovery_port: u16) {
    let Ok(socket) = UdpSocket::bind(format!("0.0.0.0:{}", discovery_port)).await else {
        return;
    };
    let mut buf = [0u8; 256];
    loop {
        if let Ok((len, peer)) = socket.recv_from(&mut buf).await {
            if let Ok(text) = std::str::from_utf8(&buf[..len]) {
                if text.trim() == "ONECONTROLL_DISCOVER" {
                    let port = state.config.lock().unwrap().port;
                    let reply = DiscoveryReply {
                        service: "onecontroll".into(),
                        pc_name: state.pc_name.clone(),
                        ip: state.lan_ip.clone(),
                        port,
                    };
                    if let Ok(bytes) = serde_json::to_vec(&reply) {
                        let _ = socket.send_to(&bytes, peer).await;
                    }
                }
            }
        }
    }
}

async fn health_handler(State(state): State<Arc<HostState>>) -> impl IntoResponse {
    Json(serde_json::json!({
        "service": "onecontroll",
        "pc_name": state.pc_name,
        "status": "ok"
    }))
}

async fn pair_handler(
    State(state): State<Arc<HostState>>,
    Json(req): Json<PairRequest>,
) -> Result<Json<PairResponse>, (StatusCode, String)> {
    let expected_pin = state.pairing_pin.lock().unwrap().clone();
    let submitted_pin: String = req.pin.chars().filter(|c| c.is_ascii_digit()).collect();
    if submitted_pin != expected_pin {
        return Err((StatusCode::UNAUTHORIZED, "Invalid pairing PIN".into()));
    }

    let device_id = pairing::generate_token(12);
    let token = pairing::generate_token(32);
    let device_name = if req.device_name.trim().is_empty() {
        "Android Phone".to_string()
    } else {
        req.device_name.trim().to_string()
    };

    let device = TrustedDevice {
        id: device_id.clone(),
        name: device_name.clone(),
        token: token.clone(),
        paired_at: Local::now().format("%b %d, %H:%M").to_string(),
    };

    {
        let mut cfg = state.config.lock().unwrap();
        cfg.trusted_devices.push(device);
        let _ = cfg.save();
    }

    // Rotate PIN after successful pairing
    *state.pairing_pin.lock().unwrap() = pairing::generate_pin();
    state.log_activity("Pairing", format!("Paired new phone '{}'", device_name));

    Ok(Json(PairResponse {
        device_id,
        token,
        pc_name: state.pc_name.clone(),
    }))
}

#[derive(Deserialize)]
struct WsQuery {
    token: String,
}

async fn ws_handler(
    ws: WebSocketUpgrade,
    Query(query): Query<WsQuery>,
    State(state): State<Arc<HostState>>,
) -> Result<impl IntoResponse, StatusCode> {
    let Some(device) = state.validate_token(&query.token) else {
        return Err(StatusCode::UNAUTHORIZED);
    };

    Ok(ws.on_upgrade(move |socket| handle_ws_client(socket, state, device)))
}

async fn handle_ws_client(socket: WebSocket, state: Arc<HostState>, device: TrustedDevice) {
    *state.connected_device.lock().unwrap() = Some(device.clone());
    state.log_activity("Connect", format!("{} connected", device.name));

    let (mut sender, mut receiver) = socket.split();

    let welcome = {
        let cfg = state.config.lock().unwrap();
        ServerMessage::Welcome {
            pc_name: state.pc_name.clone(),
            allow_mouse: cfg.permissions.allow_mouse,
            allow_keyboard: cfg.permissions.allow_keyboard,
            allow_clipboard: cfg.permissions.allow_clipboard,
            screen_share_active: state.screen.active.load(Ordering::Relaxed),
            monitor_count: ScreenStreamer::monitor_count(),
        }
    };
    if let Ok(json) = serde_json::to_string(&welcome) {
        let _ = sender.send(Message::Text(json.into())).await;
    }

    let d2_status = ServerMessage::Desktop2Status {
        driver_installed: state.vdisplay.is_driver_installed(),
        virtual_active: state.vdisplay.is_active(),
        monitor_count: ScreenStreamer::monitor_count(),
        isolated_input: state.desktop2_isolated_input.load(Ordering::Relaxed),
    };
    if let Ok(json) = serde_json::to_string(&d2_status) {
        let _ = sender.send(Message::Text(json.into())).await;
    }

    let mut clipboard_rx = state.clipboard_tx.subscribe();
    let mut frame_rx = state.screen.frame_rx.clone();
    let mut stats_rx = state.stats.stats_rx.clone();
    let mut input_ctrl = InputController::new().ok();
    // Flow control: allow at most 2 screen frames in flight so TCP buffers never build multi-second lag
    let mut in_flight_frames: u32 = 0;

    loop {
        tokio::select! {
            biased;
            incoming = receiver.next() => {
                let Some(Ok(msg)) = incoming else {
                    break;
                };
                match msg {
                    Message::Text(text) => {
                        if let Ok(client_msg) = serde_json::from_str::<ClientMessage>(text.as_str()) {
                            if matches!(client_msg, ClientMessage::ScreenAck) {
                                in_flight_frames = in_flight_frames.saturating_sub(1);
                                continue;
                            }
                            if matches!(client_msg, ClientMessage::SetScreenShare { enabled: true, .. }) {
                                in_flight_frames = 0;
                            }
                            if let Some(reply) = handle_client_message(&state, &mut input_ctrl, client_msg) {
                                if let Ok(json) = serde_json::to_string(&reply) {
                                    if sender.send(Message::Text(json.into())).await.is_err() {
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    Message::Binary(data) => {
                        if let Some((&tag, payload)) = data.split_first() {
                            match tag {
                                BIN_CAMERA_JPEG => {
                                    // Non-blocking ingest onto background camera worker (never stalls WS!)
                                    state.media.push_camera_jpeg(payload.to_vec());
                                }
                                BIN_MIC_PCM16 => {
                                    state.media.push_mic_pcm16(payload);
                                }
                                _ => {}
                            }
                        }
                    }
                    Message::Close(_) => break,
                    _ => {}
                }
            }
            Ok(clip_text) = clipboard_rx.recv() => {
                let msg = ServerMessage::Clipboard { text: clip_text };
                if let Ok(json) = serde_json::to_string(&msg) {
                    if sender.send(Message::Text(json.into())).await.is_err() {
                        break;
                    }
                }
            }
            Ok(()) = stats_rx.changed() => {
                if state.stats.active.load(Ordering::Relaxed) {
                    let payload = stats_rx.borrow_and_update().clone();
                    let msg = ServerMessage::SystemStats(payload);
                    if let Ok(json) = serde_json::to_string(&msg) {
                        if sender.send(Message::Text(json.into())).await.is_err() {
                            break;
                        }
                    }
                }
            }
            Ok(()) = frame_rx.changed(), if in_flight_frames < 2 => {
                if state.screen.active.load(Ordering::Relaxed) {
                    let frame = frame_rx.borrow_and_update().clone();
                    if !frame.is_empty() {
                        in_flight_frames += 1;
                        if sender.send(Message::Binary((*frame).clone().into())).await.is_err() {
                            break;
                        }
                    }
                }
            }
        }
    }

    state.media.mic_active.store(false, Ordering::Relaxed);
    state.media.mic_level.store(0, Ordering::Relaxed);
    state.media.camera_active.store(false, Ordering::Relaxed);
    state.media.vcam.set_stream_active(false);
    state.stats.active.store(false, Ordering::Relaxed);
    *state.connected_device.lock().unwrap() = None;
    state.log_activity("Connect", format!("{} disconnected", device.name));
}

fn handle_client_message(
    state: &Arc<HostState>,
    input_ctrl: &mut Option<InputController>,
    msg: ClientMessage,
) -> Option<ServerMessage> {
    let perms = state.config.lock().unwrap().permissions.clone();

    match msg {
        ClientMessage::Ping => Some(ServerMessage::Pong),
        ClientMessage::ScreenAck => None,
        ClientMessage::MouseMove { dx, dy } => {
            if perms.allow_mouse {
                if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.move_mouse(dx, dy);
                }
            }
            None
        }
        ClientMessage::MouseMoveAbs { x, y } => {
            if perms.allow_mouse {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let isolated = state.desktop2_isolated_input.load(Ordering::Relaxed);
                if mon >= 1 && isolated {
                    desktop2::isolated_move(x, y);
                } else if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.move_mouse_abs(x, y, mon);
                }
            }
            None
        }
        ClientMessage::MouseClick { button, double } => {
            if perms.allow_mouse {
                if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.mouse_click(&button, double);
                }
            }
            None
        }
        ClientMessage::MouseTapAbs {
            x,
            y,
            button,
            double,
        } => {
            if perms.allow_mouse {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let isolated = state.desktop2_isolated_input.load(Ordering::Relaxed);
                if mon >= 1 && isolated {
                    desktop2::isolated_tap(x, y, &button, double);
                } else if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.move_mouse_abs(x, y, mon);
                    let _ = ctrl.mouse_click(&button, double);
                }
            }
            None
        }
        ClientMessage::MouseDown { button } => {
            if perms.allow_mouse {
                if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.mouse_down(&button);
                }
            }
            None
        }
        ClientMessage::MouseUp { button } => {
            if perms.allow_mouse {
                if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.mouse_up(&button);
                }
            }
            None
        }
        ClientMessage::MouseDownAbs { x, y, button } => {
            if perms.allow_mouse {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let isolated = state.desktop2_isolated_input.load(Ordering::Relaxed);
                if mon >= 1 && isolated {
                    desktop2::isolated_down(x, y, &button);
                } else if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.move_mouse_abs(x, y, mon);
                    let _ = ctrl.mouse_down(&button);
                }
            }
            None
        }
        ClientMessage::MouseUpAbs { x, y, button } => {
            if perms.allow_mouse {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let isolated = state.desktop2_isolated_input.load(Ordering::Relaxed);
                if mon >= 1 && isolated {
                    desktop2::isolated_up(x, y, &button);
                } else if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.move_mouse_abs(x, y, mon);
                    let _ = ctrl.mouse_up(&button);
                }
            }
            None
        }
        ClientMessage::MouseScroll { dx, dy } => {
            if perms.allow_mouse {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let isolated = state.desktop2_isolated_input.load(Ordering::Relaxed);
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 && isolated {
                    desktop2::isolated_scroll(dy);
                } else if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.mouse_scroll(dx, dy);
                }
            }
            None
        }
        ClientMessage::KeyText { text } => {
            if perms.allow_keyboard {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let isolated = state.desktop2_isolated_input.load(Ordering::Relaxed);
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 && isolated && desktop2::isolated_type_text(&text) {
                    return None;
                }
                if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.type_text(&text);
                }
            }
            None
        }
        ClientMessage::KeyPress { key } => {
            if perms.allow_keyboard {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let isolated = state.desktop2_isolated_input.load(Ordering::Relaxed);
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 && isolated && desktop2::isolated_key_press(&key) {
                    return None;
                }
                if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.press_key(&key);
                }
            }
            None
        }
        ClientMessage::SetClipboard { text } => {
            if perms.allow_clipboard {
                let _ = input::write_clipboard_text(&text);
                state.log_activity("Clipboard", "Updated PC clipboard from phone");
            }
            None
        }
        ClientMessage::RequestClipboard => {
            if !perms.allow_clipboard {
                return Some(ServerMessage::Error {
                    message: "Clipboard sync is disabled on PC".into(),
                });
            }
            match input::read_clipboard_text() {
                Ok(text) => Some(ServerMessage::Clipboard { text }),
                Err(e) => Some(ServerMessage::Error { message: e }),
            }
        }
        ClientMessage::RequestCommands => {
            let cmds: Vec<PublicCommand> = state
                .config
                .lock()
                .unwrap()
                .commands
                .iter()
                .filter(|c| c.enabled)
                .map(|c| PublicCommand {
                    id: c.id.clone(),
                    name: c.name.clone(),
                    description: c.description.clone(),
                    destructive: c.destructive,
                    builtin: c.builtin,
                })
                .collect();
            Some(ServerMessage::Commands { commands: cmds })
        }
        ClientMessage::AddCommand {
            name,
            command,
            description,
        } => {
            let clean_name = name.trim().to_string();
            let clean_cmd = command.trim().to_string();
            if clean_name.is_empty() || clean_cmd.is_empty() {
                return Some(ServerMessage::Error {
                    message: "Command name and shell text are required".into(),
                });
            }
            {
                let mut cfg = state.config.lock().unwrap();
                cfg.commands.push(SavedCommand {
                    id: format!("custom-{}", pairing::generate_token(8)),
                    name: clean_name.clone(),
                    command: clean_cmd,
                    description: description.trim().to_string(),
                    builtin: false,
                    destructive: false,
                    enabled: true,
                });
                let _ = cfg.save();
            }
            state.log_activity("Command", format!("Phone added custom command '{}'", clean_name));
            let cmds: Vec<PublicCommand> = state
                .config
                .lock()
                .unwrap()
                .commands
                .iter()
                .filter(|c| c.enabled)
                .map(|c| PublicCommand {
                    id: c.id.clone(),
                    name: c.name.clone(),
                    description: c.description.clone(),
                    destructive: c.destructive,
                    builtin: c.builtin,
                })
                .collect();
            Some(ServerMessage::Commands { commands: cmds })
        }
        ClientMessage::DeleteCommand { command_id } => {
            {
                let mut cfg = state.config.lock().unwrap();
                cfg.commands
                    .retain(|c| c.builtin || c.id != command_id);
                let _ = cfg.save();
            }
            state.log_activity("Command", "Phone removed custom command");
            let cmds: Vec<PublicCommand> = state
                .config
                .lock()
                .unwrap()
                .commands
                .iter()
                .filter(|c| c.enabled)
                .map(|c| PublicCommand {
                    id: c.id.clone(),
                    name: c.name.clone(),
                    description: c.description.clone(),
                    destructive: c.destructive,
                    builtin: c.builtin,
                })
                .collect();
            Some(ServerMessage::Commands { commands: cmds })
        }
        ClientMessage::SetVolume { level } => {
            let (vol, muted) = audio_vol::set_master_volume(level).unwrap_or((level, false));
            Some(ServerMessage::Volume { level: vol, muted })
        }
        ClientMessage::RequestVolume => {
            let (vol, muted) = audio_vol::get_master_volume();
            Some(ServerMessage::Volume { level: vol, muted })
        }
        ClientMessage::SetupVirtualDisplay => {
            match state.vdisplay.enable() {
                Ok(count) => {
                    if count >= 2 {
                        state.screen.monitor_index.store(1, Ordering::Relaxed);
                        state.screen.force_refresh.store(true, Ordering::Relaxed);
                    }
                    state.log_activity("Display", format!("Desktop 2 virtual display enabled ({} monitors)", count));
                    Some(ServerMessage::Desktop2Status {
                        driver_installed: true,
                        virtual_active: state.vdisplay.is_active(),
                        monitor_count: count,
                        isolated_input: state.desktop2_isolated_input.load(Ordering::Relaxed),
                    })
                }
                Err(e) => {
                    state.log_activity("Display", format!("Desktop 2 error: {}", e));
                    Some(ServerMessage::CommandResult {
                        command_id: "display".into(),
                        ok: false,
                        message: e,
                    })
                }
            }
        }
        ClientMessage::SetDesktop2 { enabled } => {
            if enabled {
                match state.vdisplay.enable() {
                    Ok(count) => {
                        if count >= 2 {
                            state.screen.monitor_index.store(1, Ordering::Relaxed);
                            state.screen.force_refresh.store(true, Ordering::Relaxed);
                        }
                        state.log_activity("Display", format!("Desktop 2 enabled ({} displays active)", count));
                        Some(ServerMessage::Desktop2Status {
                            driver_installed: true,
                            virtual_active: state.vdisplay.is_active(),
                            monitor_count: count,
                            isolated_input: state.desktop2_isolated_input.load(Ordering::Relaxed),
                        })
                    }
                    Err(e) => {
                        state.log_activity("Display", format!("Desktop 2 failed: {}", e));
                        Some(ServerMessage::Error { message: e })
                    }
                }
            } else {
                state.screen.monitor_index.store(0, Ordering::Relaxed);
                let count = state.vdisplay.disable();
                state.screen.force_refresh.store(true, Ordering::Relaxed);
                state.log_activity("Display", "Desktop 2 virtual display disabled");
                Some(ServerMessage::Desktop2Status {
                    driver_installed: state.vdisplay.is_driver_installed(),
                    virtual_active: false,
                    monitor_count: count,
                    isolated_input: state.desktop2_isolated_input.load(Ordering::Relaxed),
                })
            }
        }
        ClientMessage::SetDesktop2InputMode { isolated } => {
            state.desktop2_isolated_input.store(isolated, Ordering::Relaxed);
            state.log_activity(
                "Display",
                if isolated {
                    "Desktop 2 input: Isolated (no interference with main monitor)"
                } else {
                    "Desktop 2 input: Shared PC cursor"
                },
            );
            Some(ServerMessage::Desktop2Status {
                driver_installed: state.vdisplay.is_driver_installed(),
                virtual_active: state.vdisplay.is_active(),
                monitor_count: ScreenStreamer::monitor_count(),
                isolated_input: isolated,
            })
        }
        ClientMessage::RequestDesktop2Status => Some(ServerMessage::Desktop2Status {
            driver_installed: state.vdisplay.is_driver_installed(),
            virtual_active: state.vdisplay.is_active(),
            monitor_count: ScreenStreamer::monitor_count(),
            isolated_input: state.desktop2_isolated_input.load(Ordering::Relaxed),
        }),
        ClientMessage::RequestWindows => Some(ServerMessage::Windows {
            windows: desktop2::list_windows(),
        }),
        ClientMessage::MoveWindow {
            hwnd,
            monitor_index,
        } => {
            match desktop2::move_window_to_monitor(hwnd, monitor_index) {
                Ok(msg) => state.log_activity("Display", msg),
                Err(e) => return Some(ServerMessage::Error { message: e }),
            }
            Some(ServerMessage::Windows {
                windows: desktop2::list_windows(),
            })
        }
        ClientMessage::LaunchOnDesktop2 { command } => {
            match desktop2::launch_on_desktop2(&command) {
                Ok(msg) => {
                    state.log_activity("Display", msg.clone());
                    Some(ServerMessage::CommandResult {
                        command_id: "launch_d2".into(),
                        ok: true,
                        message: msg,
                    })
                }
                Err(e) => Some(ServerMessage::Error { message: e }),
            }
        }
        ClientMessage::InstallVirtualDisplay => {
            VirtualDisplayManager::install_driver_async();
            state.log_activity("Display", "Installing Parsec Virtual Display Driver via winget...");
            Some(ServerMessage::CommandResult {
                command_id: "install_vdd".into(),
                ok: true,
                message: "Installing Virtual Display Driver on PC (may prompt UAC)...".into(),
            })
        }
        ClientMessage::RunCommand { command_id } => {
            let cmd = state
                .config
                .lock()
                .unwrap()
                .commands
                .iter()
                .find(|c| c.id == command_id && c.enabled)
                .cloned();

            match cmd {
                Some(saved) => match commands::execute_command(&saved) {
                    Ok(ok_msg) => {
                        state.log_activity("Command", ok_msg.clone());
                        Some(ServerMessage::CommandResult {
                            command_id,
                            ok: true,
                            message: ok_msg,
                        })
                    }
                    Err(err_msg) => {
                        state.log_activity("Error", err_msg.clone());
                        Some(ServerMessage::CommandResult {
                            command_id,
                            ok: false,
                            message: err_msg,
                        })
                    }
                },
                None => Some(ServerMessage::CommandResult {
                    command_id,
                    ok: false,
                    message: "Command not found or disabled on PC".into(),
                }),
            }
        }
        ClientMessage::SetScreenShare {
            enabled,
            fps,
            quality,
            max_width,
            monitor_index,
        } => {
            if let Some(f) = fps {
                state.screen.fps.store(f.clamp(5, 60), Ordering::Relaxed);
            }
            if let Some(q) = quality {
                state
                    .screen
                    .quality
                    .store(q.clamp(25, 95), Ordering::Relaxed);
            }
            if let Some(mw) = max_width {
                state
                    .screen
                    .max_width
                    .store(mw.clamp(640, 1920), Ordering::Relaxed);
            }
            if let Some(mi) = monitor_index {
                state.screen.monitor_index.store(mi, Ordering::Relaxed);
            }
            state.screen.active.store(enabled, Ordering::Relaxed);
            let mon_label = if state.screen.monitor_index.load(Ordering::Relaxed) == 0 {
                "Primary Display"
            } else {
                "2nd Display"
            };
            state.log_activity(
                "Screen",
                if enabled {
                    format!("Phone started {} stream", mon_label)
                } else {
                    "Phone stopped screen share".into()
                },
            );
            None
        }
        ClientMessage::SetPhoneMic { enabled } => {
            state.media.mic_active.store(enabled, Ordering::Relaxed);
            if !enabled {
                state.media.mic_level.store(0, Ordering::Relaxed);
            }
            state.log_activity(
                "Mic",
                if enabled {
                    "Phone microphone streaming started"
                } else {
                    "Phone microphone stopped"
                },
            );
            None
        }
        ClientMessage::SetPhoneCamera { enabled } => {
            state.media.camera_active.store(enabled, Ordering::Relaxed);
            if !enabled {
                state.media.vcam.set_stream_active(false);
            }
            state.log_activity(
                "Camera",
                if enabled {
                    "Phone camera streaming started"
                } else {
                    "Phone camera stopped"
                },
            );
            None
        }
        ClientMessage::SetStatsStream {
            enabled,
            interval_ms,
        } => {
            if let Some(ms) = interval_ms {
                state
                    .stats
                    .interval_ms
                    .store(ms.clamp(400, 5000), Ordering::Relaxed);
            }
            state.stats.active.store(enabled, Ordering::Relaxed);
            None
        }
    }
}

/// Live MJPEG HTTP stream of the phone's camera (`http://127.0.0.1:7878/stream/camera.mjpeg`)
/// Ready to drop directly into OBS Studio Browser/Media Source or any browser!
async fn camera_mjpeg_handler(State(state): State<Arc<HostState>>) -> Response {
    let rx = state.media.camera_tx.subscribe();
    let stream = futures_util::stream::unfold(rx, |mut rx| async move {
        loop {
            match rx.recv().await {
                Ok(jpeg) => {
                    let mut chunk = Vec::with_capacity(jpeg.len() + 96);
                    chunk.extend_from_slice(
                        format!(
                            "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: {}\r\n\r\n",
                            jpeg.len()
                        )
                        .as_bytes(),
                    );
                    chunk.extend_from_slice(&jpeg);
                    chunk.extend_from_slice(b"\r\n");
                    return Some((Ok::<Vec<u8>, std::io::Error>(chunk), rx));
                }
                Err(broadcast::error::RecvError::Lagged(_)) => continue,
                Err(broadcast::error::RecvError::Closed) => return None,
            }
        }
    });

    Response::builder()
        .status(StatusCode::OK)
        .header(
            header::CONTENT_TYPE,
            "multipart/x-mixed-replace; boundary=frame",
        )
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::from_stream(stream))
        .unwrap()
}

/// Clean fullscreen HTML wrapper for OBS Browser Source / Chrome preview (`http://127.0.0.1:7878/camera`)
async fn camera_html_handler() -> Response {
    let html = r#"<!doctype html><html><head><meta charset="utf-8"><title>OneControll Camera</title>
<style>html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden;display:flex;align-items:center;justify-content:center}
img{width:100%;height:100%;object-fit:contain}</style></head>
<body><img src="/stream/camera.mjpeg" alt="OneControll Camera"></body></html>"#;
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "text/html; charset=utf-8")
        .body(Body::from(html))
        .unwrap()
}

fn extract_bearer_token(headers: &HeaderMap) -> Option<&str> {
    headers
        .get("x-onecontroll-token")
        .and_then(|v| v.to_str().ok())
}

fn sanitize_filename(raw: &str) -> Option<String> {
    let name = PathBuf::from(raw)
        .file_name()?
        .to_string_lossy()
        .to_string();
    if name.is_empty() || name == "." || name == ".." {
        None
    } else {
        Some(name)
    }
}

async fn list_files_handler(
    headers: HeaderMap,
    State(state): State<Arc<HostState>>,
) -> Result<Json<Vec<RemoteFileEntry>>, StatusCode> {
    let token = extract_bearer_token(&headers).ok_or(StatusCode::UNAUTHORIZED)?;
    state.validate_token(token).ok_or(StatusCode::UNAUTHORIZED)?;

    let dir = state.config.lock().unwrap().download_dir.clone();
    let mut entries = Vec::new();
    if let Ok(read_dir) = std::fs::read_dir(&dir) {
        for entry in read_dir.flatten() {
            if let Ok(meta) = entry.metadata() {
                if meta.is_file() {
                    entries.push(RemoteFileEntry {
                        name: entry.file_name().to_string_lossy().to_string(),
                        size_bytes: meta.len(),
                    });
                }
            }
        }
    }
    entries.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
    Ok(Json(entries))
}

async fn upload_file_handler(
    headers: HeaderMap,
    State(state): State<Arc<HostState>>,
    mut multipart: Multipart,
) -> Result<StatusCode, (StatusCode, String)> {
    let token = extract_bearer_token(&headers)
        .ok_or((StatusCode::UNAUTHORIZED, "Missing auth token".into()))?;
    state
        .validate_token(token)
        .ok_or((StatusCode::UNAUTHORIZED, "Invalid auth token".into()))?;

    let download_dir = state.config.lock().unwrap().download_dir.clone();
    let _ = tokio::fs::create_dir_all(&download_dir).await;

    while let Some(mut field) = multipart
        .next_field()
        .await
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?
    {
        let raw_name = field.file_name().unwrap_or("upload.bin").to_string();
        let safe_name = sanitize_filename(&raw_name)
            .ok_or((StatusCode::BAD_REQUEST, "Invalid filename".into()))?;

        let dest = download_dir.join(&safe_name);
        let mut file = tokio::fs::File::create(&dest)
            .await
            .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;

        let mut total_bytes: u64 = 0;
        while let Some(chunk) = field
            .chunk()
            .await
            .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?
        {
            file.write_all(&chunk)
                .await
                .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
            total_bytes += chunk.len() as u64;
        }
        let _ = file.flush().await;

        let record = TransferRecord {
            id: pairing::generate_token(8),
            filename: safe_name.clone(),
            direction: "incoming".into(),
            size_bytes: total_bytes,
            progress: 1.0,
            status: "Completed".into(),
            timestamp: Local::now().format("%H:%M:%S").to_string(),
        };
        state.transfers.lock().unwrap().insert(0, record);
        state.log_activity(
            "File",
            format!(
                "Received '{}' ({})",
                safe_name,
                HostState::format_bytes(total_bytes)
            ),
        );
    }

    Ok(StatusCode::CREATED)
}

async fn download_file_handler(
    headers: HeaderMap,
    Path(filename): Path<String>,
    State(state): State<Arc<HostState>>,
) -> Result<Response, StatusCode> {
    let token = extract_bearer_token(&headers).ok_or(StatusCode::UNAUTHORIZED)?;
    state.validate_token(token).ok_or(StatusCode::UNAUTHORIZED)?;

    let safe_name = sanitize_filename(&filename).ok_or(StatusCode::BAD_REQUEST)?;
    let path = state.config.lock().unwrap().download_dir.join(&safe_name);
    let file = tokio::fs::File::open(&path)
        .await
        .map_err(|_| StatusCode::NOT_FOUND)?;
    let size_bytes = file.metadata().await.map(|m| m.len()).unwrap_or(0);

    let record = TransferRecord {
        id: pairing::generate_token(8),
        filename: safe_name.clone(),
        direction: "outgoing".into(),
        size_bytes,
        progress: 1.0,
        status: "Completed".into(),
        timestamp: Local::now().format("%H:%M:%S").to_string(),
    };
    state.transfers.lock().unwrap().insert(0, record);
    state.log_activity("File", format!("Sent '{}' to phone", safe_name));

    let stream = ReaderStream::new(file);
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_LENGTH, size_bytes)
        .header(header::CONTENT_TYPE, "application/octet-stream")
        .body(Body::from_stream(stream))
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)
}
