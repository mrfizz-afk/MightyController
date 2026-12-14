use crate::ai_coding::{AiCodingManager, ApprovalDecisionResponse, IncomingApprovalPayload};
use crate::ai_trackers::{AiTrackerManager, WebhookTrackerUpdate};
use crate::audio_vol;
use crate::commands;
use crate::config::{AppConfig, SavedCommand, TrustedDevice};
use crate::desktop2;
use crate::input::{self, InputController};
use crate::media::MediaReceiver;
use crate::pairing;
use crate::protocol::{
    ClientMessage, ClipboardEntry, DiscoveryReply, NotificationItem, PairRequest, PairResponse,
    PhoneFsEntry, PublicCommand, RemoteFileEntry, ServerMessage, BIN_CAMERA_JPEG,
    BIN_GAMEPAD_RUMBLE, BIN_GAMEPAD_STATE, BIN_MIC_PCM16, BIN_PHONE_SCREEN_JPEG,
};
use crate::screen::ScreenStreamer;
use crate::stats::{self, StatsMonitor};
use crate::usb_watchdog::UsbWatchdog;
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

#[derive(Debug, Clone, Default)]
pub struct PhoneFsState {
    pub current_path: String,
    pub parent_path: Option<String>,
    pub query: String,
    pub entries: Vec<PhoneFsEntry>,
    pub permission_needed: bool,
    pub status: String,
    pub loading: bool,
    pub clipboard_mode: String,
    pub clipboard_paths: Vec<String>,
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
    pub ai_trackers: Arc<AiTrackerManager>,
    pub ai_coding: Arc<AiCodingManager>,
    pub usb_watchdog: Arc<UsbWatchdog>,
    pub clipboard_history: Mutex<Vec<ClipboardEntry>>,
    pub clipboard_history_tx: tokio::sync::watch::Sender<Vec<ClipboardEntry>>,
    pub notifications: Mutex<Vec<NotificationItem>>,
    pub notifications_tx: tokio::sync::watch::Sender<Vec<NotificationItem>>,
    pub vdisplay: VirtualDisplayManager,
    pub desktop2_isolated_input: std::sync::atomic::AtomicBool,
    pub clipboard_tx: broadcast::Sender<String>,
    pub phone_fs: Mutex<PhoneFsState>,
    pub phone_fs_tx: broadcast::Sender<ServerMessage>,
    pub phone_mirror: Arc<crate::phone_mirror::PhoneMirrorController>,
    pub gamepad: Arc<crate::gamepad::GamepadController>,
    pub server_running: std::sync::atomic::AtomicBool,
    pub ui_notify: Arc<dyn Fn() + Send + Sync>,
}

impl HostState {
    pub fn request_phone_fs_list(&self, path: String, query: String) {
        let req_id = format!("pfs-{}", chrono::Utc::now().timestamp_millis());
        {
            let mut fs = self.phone_fs.lock().unwrap();
            fs.loading = true;
            fs.query = query.clone();
            if !path.is_empty() {
                fs.current_path = path.clone();
            }
            fs.status = "Loading phone folder...".into();
        }
        let target_path = if path.is_empty() {
            "/storage/emulated/0".to_string()
        } else {
            path
        };
        let sent = self
            .phone_fs_tx
            .send(ServerMessage::PhoneFsList {
                req_id,
                path: target_path,
                query,
            })
            .is_ok();
        if !sent {
            let mut fs = self.phone_fs.lock().unwrap();
            fs.loading = false;
            fs.status = "Connect a phone first to browse phone storage".into();
        }
        (self.ui_notify)();
    }

    pub fn request_phone_fs_op(
        &self,
        op: &str,
        path: String,
        new_name: String,
        sources: Vec<String>,
        dest_dir: String,
    ) {
        let req_id = format!("pfsop-{}", chrono::Utc::now().timestamp_millis());
        {
            let mut fs = self.phone_fs.lock().unwrap();
            fs.loading = true;
            fs.status = format!("Running {} on phone...", op);
        }
        let sent = self
            .phone_fs_tx
            .send(ServerMessage::PhoneFsOp {
                req_id,
                op: op.to_string(),
                path,
                new_name,
                sources,
                dest_dir,
            })
            .is_ok();
        if !sent {
            let mut fs = self.phone_fs.lock().unwrap();
            fs.loading = false;
            fs.status = "No phone connected".into();
        }
        (self.ui_notify)();
    }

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

    pub fn record_clipboard(&self, text: String, source: &str) {
        if text.trim().is_empty() {
            return;
        }
        let id = format!("clip-{}", chrono::Utc::now().timestamp_millis());
        let mut hist = self.clipboard_history.lock().unwrap();
        hist.retain(|e| !(e.kind == "text" && e.text == text));
        hist.insert(
            0,
            ClipboardEntry {
                id,
                kind: "text".into(),
                text,
                image_id: None,
                source: source.to_string(),
                timestamp: Local::now().format("%H:%M:%S").to_string(),
            },
        );
        hist.truncate(25);
        let snap = hist.clone();
        drop(hist);
        let _ = self.clipboard_history_tx.send(snap);
    }

    pub fn record_clipboard_image(
        &self,
        png_bytes: &[u8],
        width: u32,
        height: u32,
        source: &str,
    ) -> Option<String> {
        let dir = clipboard_images_dir();
        let _ = std::fs::create_dir_all(&dir);
        let img_id = format!("img-{}", chrono::Utc::now().timestamp_millis());
        let path = dir.join(format!("{}.png", img_id));
        if std::fs::write(&path, png_bytes).is_err() {
            return None;
        }
        let mut hist = self.clipboard_history.lock().unwrap();
        hist.insert(
            0,
            ClipboardEntry {
                id: img_id.clone(),
                kind: "image".into(),
                text: format!("Image {}×{} ({})", width, height, Self::format_bytes(png_bytes.len() as u64)),
                image_id: Some(img_id.clone()),
                source: source.to_string(),
                timestamp: Local::now().format("%H:%M:%S").to_string(),
            },
        );
        hist.truncate(25);
        let snap = hist.clone();
        drop(hist);
        let _ = self.clipboard_history_tx.send(snap);
        Some(img_id)
    }

    pub fn push_notification(&self, source: &str, app: String, title: String, body: String) -> NotificationItem {
        let item = NotificationItem {
            id: format!("notif-{}", chrono::Utc::now().timestamp_millis()),
            source: source.to_string(),
            app,
            title,
            body,
            timestamp: Local::now().format("%H:%M:%S").to_string(),
        };
        let mut list = self.notifications.lock().unwrap();
        list.insert(0, item.clone());
        list.truncate(30);
        let snap = list.clone();
        drop(list);
        let _ = self.notifications_tx.send(snap);
        item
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

/// Wraps `tokio::net::TcpListener` to enable `TCP_NODELAY` on every accepted socket,
/// eliminating Nagle + Delayed ACK stalls (40-200 ms) on WebSocket screen frames & ACKs.
struct NoDelayListener(tokio::net::TcpListener);

impl axum::serve::Listener for NoDelayListener {
    type Io = tokio::net::TcpStream;
    type Addr = std::net::SocketAddr;

    async fn accept(&mut self) -> (Self::Io, Self::Addr) {
        loop {
            match self.0.accept().await {
                Ok((stream, addr)) => {
                    let _ = stream.set_nodelay(true);
                    return (stream, addr);
                }
                Err(_) => {
                    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
                }
            }
        }
    }

    fn local_addr(&self) -> std::io::Result<Self::Addr> {
        self.0.local_addr()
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

    // Start AI tracker, AI coding session detector, Auto USB adb reverse watchdog, and PC clipboard watcher
    state.ai_trackers.spawn_poll_loop();
    state.ai_coding.spawn_detector_loop();
    state.usb_watchdog.spawn(port);
    spawn_pc_clipboard_watcher(state.clone());

    let app = Router::new()
        .route("/api/health", get(health_handler))
        .route("/api/pair", post(pair_handler))
        .route("/ws", get(ws_handler))
        .route("/api/files", get(list_files_handler).post(upload_file_handler))
        .route("/api/files/{filename}", get(download_file_handler))
        .route("/api/fs/drives", get(crate::files_api::list_drives_handler))
        .route("/api/fs/list", get(crate::files_api::list_dir_handler))
        .route("/api/fs/mkdir", post(crate::files_api::mkdir_handler))
        .route("/api/fs/rename", post(crate::files_api::rename_handler))
        .route("/api/fs/delete", post(crate::files_api::delete_handler))
        .route("/api/fs/copy", post(crate::files_api::copy_handler))
        .route("/api/fs/move", post(crate::files_api::move_handler))
        .route("/api/fs/open", post(crate::files_api::open_on_pc_handler))
        .route("/api/fs/download", get(crate::files_api::fs_download_handler))
        .route("/api/fs/upload", post(crate::files_api::fs_upload_handler))
        .route(
            "/api/ai-trackers",
            get(list_ai_trackers_handler).post(push_ai_tracker_handler),
        )
        .route("/api/ai-coding", get(get_ai_coding_handler))
        .route("/api/ai-attachment", post(upload_ai_attachment_handler))
        .route("/api/ai-approval", post(post_ai_approval_handler))
        .route("/api/clipboard/image", post(upload_clipboard_image_handler))
        .route("/api/clipboard/image/{id}", get(download_clipboard_image_handler))
        .route("/api/notify", post(post_notify_handler))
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
            if let Err(e) = axum::serve(NoDelayListener(listener), app).await {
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

    let ai_init = ServerMessage::AiTrackers {
        trackers: state.ai_trackers.current_snapshots(),
    };
    if let Ok(json) = serde_json::to_string(&ai_init) {
        let _ = sender.send(Message::Text(json.into())).await;
    }

    let (usb_conn, usb_serial) = state.usb_watchdog.rx.borrow().clone();
    if let Ok(json) = serde_json::to_string(&ServerMessage::UsbStatus {
        connected: usb_conn,
        serial: usb_serial,
    }) {
        let _ = sender.send(Message::Text(json.into())).await;
    }

    let mut clipboard_rx = state.clipboard_tx.subscribe();
    let mut frame_rx = state.screen.frame_rx.clone();
    let mut stats_rx = state.stats.stats_rx.clone();
    let mut ai_rx = state.ai_trackers.rx.clone();
    let mut ai_coding_rx = state.ai_coding.rx.clone();
    let mut usb_rx = state.usb_watchdog.rx.clone();
    let mut clip_hist_rx = state.clipboard_history_tx.subscribe();
    let mut notif_rx = state.notifications_tx.subscribe();
    let mut phone_fs_rx = state.phone_fs_tx.subscribe();
    let mut rumble_rx = state.gamepad.rumble_tx.subscribe();
    let mut input_ctrl = InputController::new().ok();

    // Auto-load phone storage root as soon as phone connects
    let init_fs = ServerMessage::PhoneFsList {
        req_id: format!("pfs-init-{}", chrono::Utc::now().timestamp_millis()),
        path: "/storage/emulated/0".into(),
        query: String::new(),
    };
    if let Ok(json) = serde_json::to_string(&init_fs) {
        let _ = sender.send(Message::Text(json.into())).await;
    }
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
                                BIN_PHONE_SCREEN_JPEG => {
                                    state.phone_mirror.push_ws_frame(payload.to_vec());
                                }
                                BIN_GAMEPAD_STATE => {
                                    state.gamepad.push_binary_state(payload);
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
            Ok((large, small)) = rumble_rx.recv() => {
                let frame = vec![BIN_GAMEPAD_RUMBLE, large, small];
                if sender.send(Message::Binary(frame.into())).await.is_err() {
                    break;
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
            Ok(()) = ai_rx.changed() => {
                let trackers = ai_rx.borrow_and_update().clone();
                let msg = ServerMessage::AiTrackers { trackers };
                if let Ok(json) = serde_json::to_string(&msg) {
                    if sender.send(Message::Text(json.into())).await.is_err() {
                        break;
                    }
                }
            }
            Ok(()) = ai_coding_rx.changed() => {
                let snap = ai_coding_rx.borrow_and_update().clone();
                let msg = ServerMessage::AiCoding {
                    sessions: snap.sessions,
                    approvals: snap.approvals,
                    prompts: snap.prompts,
                    hooks_status: snap.hooks_status,
                    available_models: snap.available_models,
                };
                if let Ok(json) = serde_json::to_string(&msg) {
                    if sender.send(Message::Text(json.into())).await.is_err() {
                        break;
                    }
                }
            }
            Ok(()) = usb_rx.changed() => {
                let (connected, serial) = usb_rx.borrow_and_update().clone();
                let msg = ServerMessage::UsbStatus { connected, serial };
                if let Ok(json) = serde_json::to_string(&msg) {
                    if sender.send(Message::Text(json.into())).await.is_err() {
                        break;
                    }
                }
            }
            Ok(()) = clip_hist_rx.changed() => {
                let items = clip_hist_rx.borrow_and_update().clone();
                let msg = ServerMessage::ClipboardHistory { items };
                if let Ok(json) = serde_json::to_string(&msg) {
                    if sender.send(Message::Text(json.into())).await.is_err() {
                        break;
                    }
                }
            }
            Ok(()) = notif_rx.changed() => {
                let items = notif_rx.borrow_and_update().clone();
                let msg = ServerMessage::Notifications { items };
                if let Ok(json) = serde_json::to_string(&msg) {
                    if sender.send(Message::Text(json.into())).await.is_err() {
                        break;
                    }
                }
            }
            Ok(fs_msg) = phone_fs_rx.recv() => {
                if let Ok(json) = serde_json::to_string(&fs_msg) {
                    if sender.send(Message::Text(json.into())).await.is_err() {
                        break;
                    }
                }
            }
            Ok(()) = frame_rx.changed(), if in_flight_frames < 4 => {
                if state.screen.active.load(Ordering::Relaxed) {
                    let frame = frame_rx.borrow_and_update().clone();
                    if !frame.is_empty() {
                        in_flight_frames += 1;
                        if sender.send(Message::Binary(frame)).await.is_err() {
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
    state.gamepad.disconnect_virtual();
    state.phone_mirror.fast_touch.store(false, Ordering::Relaxed);
    *state.connected_device.lock().unwrap() = None;
    {
        let mut fs = state.phone_fs.lock().unwrap();
        fs.entries.clear();
        fs.loading = false;
        fs.status = "Connect a phone to browse phone storage".into();
    }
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
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 {
                    // Never move Desktop 1's real cursor while interacting with Desktop 2
                    return None;
                }
                if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.move_mouse(dx, dy);
                }
            }
            None
        }
        ClientMessage::MouseMoveAbs { x, y } => {
            if perms.allow_mouse {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                if mon >= 1 {
                    desktop2::isolated_move(x, y);
                } else if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.move_mouse_abs(x, y, mon);
                }
            }
            None
        }
        ClientMessage::MouseClick { button, double } => {
            if perms.allow_mouse {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 {
                    return None;
                }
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
                if mon >= 1 {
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
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 {
                    return None;
                }
                if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.mouse_down(&button);
                }
            }
            None
        }
        ClientMessage::MouseUp { button } => {
            if perms.allow_mouse {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 {
                    return None;
                }
                if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.mouse_up(&button);
                }
            }
            None
        }
        ClientMessage::MouseDownAbs { x, y, button } => {
            if perms.allow_mouse {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                if mon >= 1 {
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
                if mon >= 1 {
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
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 {
                    desktop2::isolated_scroll(dx, dy);
                } else if let Some(ctrl) = input_ctrl.as_mut() {
                    let _ = ctrl.mouse_scroll(dx, dy);
                }
            }
            None
        }
        ClientMessage::KeyText { text } => {
            if perms.allow_keyboard {
                let mon = state.screen.monitor_index.load(Ordering::Relaxed);
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 {
                    // Strictly isolated to Desktop 2 — never fall through to Desktop 1
                    desktop2::isolated_type_text(&text);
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
                let streaming = state.screen.active.load(Ordering::Relaxed);
                if streaming && mon >= 1 {
                    // Strictly isolated to Desktop 2 — never fall through to Desktop 1
                    desktop2::isolated_key_press(&key);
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
                state.record_clipboard(text, "Phone");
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
            if let Ok(text) = input::read_clipboard_text() {
                if !text.trim().is_empty() {
                    state.record_clipboard(text.clone(), "PC");
                    return Some(ServerMessage::Clipboard { text });
                }
            }
            match input::read_clipboard_image_png() {
                Ok((png, w, h)) => {
                    state.record_clipboard_image(&png, w, h, "PC");
                    Some(ServerMessage::ClipboardHistory {
                        items: state.clipboard_history.lock().unwrap().clone(),
                    })
                }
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
            let st_bg = state.clone();
            VirtualDisplayManager::install_or_repair_driver_async(move |ready| {
                let msg = if ready {
                    "Virtual Display Driver is ready! You can enable Desktop 2 now."
                } else {
                    "Driver repair finished, but Windows still reports an adapter error — try rebooting PC or disabling MuMu Virtual Display in Device Manager."
                };
                st_bg.log_activity("Display", msg);
                let _ = st_bg.phone_fs_tx.send(ServerMessage::Desktop2Status {
                    driver_installed: ready,
                    virtual_active: st_bg.vdisplay.is_active(),
                    monitor_count: ScreenStreamer::monitor_count(),
                    isolated_input: st_bg.desktop2_isolated_input.load(Ordering::Relaxed),
                });
                let _ = st_bg.phone_fs_tx.send(ServerMessage::CommandResult {
                    command_id: "install_vdd".into(),
                    ok: ready,
                    message: msg.into(),
                });
            });
            state.log_activity("Display", "Installing / repairing Parsec Virtual Display Driver...");
            Some(ServerMessage::CommandResult {
                command_id: "install_vdd".into(),
                ok: true,
                message: "Installing / repairing Virtual Display Driver on PC (accept UAC prompt)...".into(),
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
                let prev = state.screen.monitor_index.swap(mi, Ordering::Relaxed);
                if prev != mi {
                    state.screen.force_refresh.store(true, Ordering::Relaxed);
                }
            }

            let target_monitor = state.screen.monitor_index.load(Ordering::Relaxed);
            let mut d2_status_reply: Option<ServerMessage> = None;

            if enabled && target_monitor >= 1 {
                let mut count = ScreenStreamer::monitor_count();
                if count < 2 {
                    match state.vdisplay.enable() {
                        Ok(c) => {
                            count = c;
                            state.screen.force_refresh.store(true, Ordering::Relaxed);
                        }
                        Err(e) => {
                            state.screen.active.store(false, Ordering::Relaxed);
                            state.log_activity("Display", format!("Desktop 2 start failed: {}", e));
                            return Some(ServerMessage::Error { message: e });
                        }
                    }
                }
                if count < 2 {
                    state.screen.active.store(false, Ordering::Relaxed);
                    return Some(ServerMessage::Error {
                        message: "No independent 2nd display detected. Install/enable Virtual Display Driver or connect a 2nd display in Extend mode.".into(),
                    });
                }
                d2_status_reply = Some(ServerMessage::Desktop2Status {
                    driver_installed: state.vdisplay.is_driver_installed(),
                    virtual_active: state.vdisplay.is_active(),
                    monitor_count: count,
                    isolated_input: state.desktop2_isolated_input.load(Ordering::Relaxed),
                });
            }

            state.screen.active.store(enabled, Ordering::Relaxed);
            if enabled {
                state.screen.force_refresh.store(true, Ordering::Relaxed);
            }
            let mon_label = if target_monitor == 0 {
                "Primary Display"
            } else {
                "Desktop 2 (Extended)"
            };
            state.log_activity(
                "Screen",
                if enabled {
                    format!("Phone started {} stream", mon_label)
                } else {
                    "Phone stopped screen share".into()
                },
            );
            d2_status_reply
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
        ClientMessage::RequestAiTrackers => Some(ServerMessage::AiTrackers {
            trackers: state.ai_trackers.current_snapshots(),
        }),
        ClientMessage::RefreshAiTrackers => {
            state.ai_trackers.trigger_refresh();
            Some(ServerMessage::AiTrackers {
                trackers: state.ai_trackers.current_snapshots(),
            })
        }
        ClientMessage::UpsertAiTracker { config } => {
            let new_list = {
                let mut cfg = state.config.lock().unwrap();
                if let Some(existing) = cfg.ai_trackers.iter_mut().find(|t| t.id == config.id) {
                    *existing = config.clone();
                } else {
                    cfg.ai_trackers.push(config.clone());
                }
                let _ = cfg.save();
                cfg.ai_trackers.clone()
            };
            state.ai_trackers.set_configs(new_list);
            state.log_activity("AI", format!("Saved AI tracker '{}'", config.name));
            Some(ServerMessage::AiTrackers {
                trackers: state.ai_trackers.current_snapshots(),
            })
        }
        ClientMessage::DeleteAiTracker { id } => {
            let new_list = {
                let mut cfg = state.config.lock().unwrap();
                cfg.ai_trackers.retain(|t| t.id != id);
                let _ = cfg.save();
                cfg.ai_trackers.clone()
            };
            state.ai_trackers.set_configs(new_list);
            state.ai_trackers.remove_snapshot(&id);
            state.log_activity("AI", "Removed AI tracker");
            Some(ServerMessage::AiTrackers {
                trackers: state.ai_trackers.current_snapshots(),
            })
        }
        ClientMessage::RequestAudioSessions => Some(ServerMessage::AudioSessions {
            sessions: audio_vol::list_app_audio_sessions(),
        }),
        ClientMessage::SetAppVolume { pid, level } => {
            audio_vol::set_app_volume(pid, level);
            Some(ServerMessage::AudioSessions {
                sessions: audio_vol::list_app_audio_sessions(),
            })
        }
        ClientMessage::SetAppMute { pid, muted } => {
            audio_vol::set_app_muted(pid, muted);
            Some(ServerMessage::AudioSessions {
                sessions: audio_vol::list_app_audio_sessions(),
            })
        }
        ClientMessage::RequestProcesses => Some(ServerMessage::Processes {
            processes: stats::list_top_processes(),
        }),
        ClientMessage::KillProcess { pid } => match stats::kill_process(pid) {
            Ok(msg) => {
                state.log_activity("Process", &msg);
                Some(ServerMessage::Processes {
                    processes: stats::list_top_processes(),
                })
            }
            Err(e) => Some(ServerMessage::Error { message: e }),
        },
        ClientMessage::RequestAiCoding => {
            let snap = state.ai_coding.snapshot();
            Some(ServerMessage::AiCoding {
                sessions: snap.sessions,
                approvals: snap.approvals,
                prompts: snap.prompts,
                hooks_status: snap.hooks_status,
                available_models: snap.available_models,
            })
        }
        ClientMessage::RespondAiApproval {
            id,
            decision,
            reply_text,
        } => {
            state
                .ai_coding
                .resolve_approval(&id, &decision, reply_text);
            state.log_activity("AI", format!("Approval {}: {}", id, decision));
            let snap = state.ai_coding.snapshot();
            Some(ServerMessage::AiCoding {
                sessions: snap.sessions,
                approvals: snap.approvals,
                prompts: snap.prompts,
                hooks_status: snap.hooks_status,
                available_models: snap.available_models,
            })
        }
        ClientMessage::RunAiPrompt {
            tool,
            prompt,
            cwd,
            model,
            effort,
            attachments,
            reply_to_id,
        } => {
            state.log_activity("AI", format!("Prompt ({}): {}", tool, prompt));
            state.ai_coding.spawn_ai_prompt(
                tool,
                prompt,
                cwd,
                model,
                effort,
                attachments,
                reply_to_id,
            );
            let snap = state.ai_coding.snapshot();
            Some(ServerMessage::AiCoding {
                sessions: snap.sessions,
                approvals: snap.approvals,
                prompts: snap.prompts,
                hooks_status: snap.hooks_status,
                available_models: snap.available_models,
            })
        }
        ClientMessage::StopAiPrompt { id } => {
            state.ai_coding.stop_prompt(&id);
            state.log_activity("AI", format!("Stopped prompt {}", id));
            let snap = state.ai_coding.snapshot();
            Some(ServerMessage::AiCoding {
                sessions: snap.sessions,
                approvals: snap.approvals,
                prompts: snap.prompts,
                hooks_status: snap.hooks_status,
                available_models: snap.available_models,
            })
        }
        ClientMessage::DeleteAiPrompt { id } => {
            state.ai_coding.delete_prompt(&id);
            let snap = state.ai_coding.snapshot();
            Some(ServerMessage::AiCoding {
                sessions: snap.sessions,
                approvals: snap.approvals,
                prompts: snap.prompts,
                hooks_status: snap.hooks_status,
                available_models: snap.available_models,
            })
        }
        ClientMessage::ClearAiPrompts => {
            state.ai_coding.clear_prompts();
            let snap = state.ai_coding.snapshot();
            Some(ServerMessage::AiCoding {
                sessions: snap.sessions,
                approvals: snap.approvals,
                prompts: snap.prompts,
                hooks_status: snap.hooks_status,
                available_models: snap.available_models,
            })
        }
        ClientMessage::InstallAiHooks => {
            let port = state.config.lock().unwrap().port;
            let status = state.ai_coding.install_hooks(port);
            state.log_activity("AI", format!("Hooks: {}", status));
            let snap = state.ai_coding.snapshot();
            Some(ServerMessage::AiCoding {
                sessions: snap.sessions,
                approvals: snap.approvals,
                prompts: snap.prompts,
                hooks_status: snap.hooks_status,
                available_models: snap.available_models,
            })
        }
        ClientMessage::TestAiApproval => {
            let _ = state.ai_coding.create_approval(IncomingApprovalPayload {
                tool: Some("Antigravity / AI".into()),
                title: "Confirm action or give custom input?".into(),
                detail: Some("Test notification from PC — try Accept, Reject, or Custom reply.".into()),
                wait_for_decision: Some(false),
            });
            let snap = state.ai_coding.snapshot();
            Some(ServerMessage::AiCoding {
                sessions: snap.sessions,
                approvals: snap.approvals,
                prompts: snap.prompts,
                hooks_status: snap.hooks_status,
                available_models: snap.available_models,
            })
        }
        ClientMessage::RequestClipboardHistory => Some(ServerMessage::ClipboardHistory {
            items: state.clipboard_history.lock().unwrap().clone(),
        }),
        ClientMessage::CopyClipboardToPc { mode, id } => {
            if !perms.allow_clipboard {
                return Some(ServerMessage::Error {
                    message: "Clipboard sync is disabled on PC".into(),
                });
            }
            let hist = state.clipboard_history.lock().unwrap().clone();
            match mode.as_str() {
                "all" => {
                    let combined: String = hist
                        .iter()
                        .filter(|e| e.kind == "text" && !e.text.trim().is_empty())
                        .map(|e| e.text.as_str())
                        .collect::<Vec<_>>()
                        .join("\n---\n");
                    if !combined.is_empty() {
                        let _ = input::write_clipboard_text(&combined);
                        state.log_activity("Clipboard", "Copied full clipboard history to PC");
                    }
                }
                "item" => {
                    if let Some(target_id) = id {
                        if let Some(entry) = hist.iter().find(|e| e.id == target_id) {
                            copy_entry_to_pc_clipboard(&state, entry);
                        }
                    }
                }
                _ => {
                    // "recent"
                    if let Some(first) = hist.first() {
                        copy_entry_to_pc_clipboard(&state, first);
                    }
                }
            }
            None
        }
        ClientMessage::PushNotification { app, title, body } => {
            state.log_activity("Phone", format!("[{}] {}: {}", app, title, body));
            state.push_notification("Phone", app, title, body);
            None
        }
        ClientMessage::RequestNotifications => Some(ServerMessage::Notifications {
            items: state.notifications.lock().unwrap().clone(),
        }),
        ClientMessage::PhoneFsListResult {
            path,
            parent,
            entries,
            permission_needed,
            error,
            ..
        } => {
            {
                let mut fs = state.phone_fs.lock().unwrap();
                fs.current_path = path;
                fs.parent_path = parent;
                fs.entries = entries;
                fs.permission_needed = permission_needed;
                fs.loading = false;
                fs.status = if let Some(err) = error {
                    err
                } else if permission_needed {
                    "Grant 'All Files Access' on phone to browse all folders".into()
                } else {
                    format!("{} item(s)", fs.entries.len())
                };
            }
            (state.ui_notify)();
            None
        }
        ClientMessage::PhoneFsOpResult { ok, message, .. } => {
            let (cur_path, cur_query) = {
                let mut fs = state.phone_fs.lock().unwrap();
                fs.loading = false;
                fs.status = message.clone();
                (fs.current_path.clone(), fs.query.clone())
            };
            state.log_activity("PhoneFS", message);
            if ok && !cur_path.is_empty() {
                state.request_phone_fs_list(cur_path, cur_query);
            } else {
                (state.ui_notify)();
            }
            None
        }
        ClientMessage::RefreshWirelessBatteries => {
            state.stats.trigger_wireless_refresh();
            None
        }
        ClientMessage::SetWirelessDevicePref {
            key,
            alias,
            hidden,
            alert_threshold,
        } => {
            state
                .stats
                .wireless
                .set_device_pref(&key, alias, hidden, alert_threshold);
            state.stats.trigger_wireless_refresh();
            None
        }
        ClientMessage::SetWirelessAlertSettings {
            default_threshold,
            warn_10_5,
            notify_full,
        } => {
            state
                .stats
                .wireless
                .set_alert_settings(default_threshold, warn_10_5, notify_full);
            state.stats.trigger_wireless_refresh();
            None
        }
        ClientMessage::ClearWirelessHistory { key } => {
            state.stats.wireless.clear_history(key.as_deref());
            state.stats.trigger_wireless_refresh();
            None
        }
        ClientMessage::MediaControl { action } => {
            let key = match action.as_str() {
                "next" => "media_next",
                "prev" => "media_prev",
                _ => "media_play_pause",
            };
            if let Some(ctrl) = input_ctrl.as_mut() {
                let _ = ctrl.press_key(key);
            }
            let stats_mon = state.stats.stats_tx.clone();
            let force_m = state.stats.force_media_refresh.clone();
            drop(stats_mon);
            std::thread::spawn(move || {
                std::thread::sleep(std::time::Duration::from_millis(160));
                force_m.store(true, Ordering::Relaxed);
            });
            None
        }
        ClientMessage::SwitchAudioOutput => {
            let name = audio_vol::cycle_windows_audio_output()
                .unwrap_or_else(|_| audio_vol::get_default_output_name());
            state.log_activity("Audio", format!("Switched playback output: {}", name));
            state.stats.trigger_media_refresh();
            Some(ServerMessage::AudioOutputChanged { name })
        }
        ClientMessage::SyncTheme {
            theme_id,
            accent_id,
            is_light,
        } => {
            {
                let mut cfg = state.config.lock().unwrap();
                if cfg.sync_theme {
                    cfg.theme_id = theme_id;
                    cfg.accent_id = accent_id;
                    cfg.is_light = is_light;
                    let _ = cfg.save();
                }
            }
            (state.ui_notify)();
            None
        }
        ClientMessage::PhoneMirrorCaps { fast_touch } => {
            state
                .phone_mirror
                .fast_touch
                .store(fast_touch, Ordering::Relaxed);
            (state.ui_notify)();
            None
        }
        ClientMessage::SetGamepadActive { active } => {
            if !active {
                state.gamepad.disconnect_virtual();
            }
            None
        }
    }
}

fn is_local_or_authed(state: &HostState, headers: &HeaderMap) -> bool {
    if let Some(tok) = headers
        .get("x-onecontroll-token")
        .and_then(|v| v.to_str().ok())
    {
        if state.validate_token(tok).is_some() {
            return true;
        }
    }
    if let Some(host) = headers.get(header::HOST).and_then(|v| v.to_str().ok()) {
        if host.starts_with("127.0.0.1") || host.starts_with("localhost") {
            return true;
        }
    }
    false
}

async fn list_ai_trackers_handler(
    State(state): State<Arc<HostState>>,
    headers: HeaderMap,
) -> Result<Json<Vec<crate::protocol::AiTrackerSnapshot>>, StatusCode> {
    if !is_local_or_authed(&state, &headers) {
        return Err(StatusCode::UNAUTHORIZED);
    }
    Ok(Json(state.ai_trackers.current_snapshots()))
}

/// Local Webhook Push endpoint (`POST http://127.0.0.1:7878/api/ai-trackers`)
/// Lets browser userscripts (ChatGPT Plus, Claude Pro, Cursor, Gemini) or local scripts
/// push live remaining credits/tokens straight to the phone!
async fn push_ai_tracker_handler(
    State(state): State<Arc<HostState>>,
    headers: HeaderMap,
    Json(payload): Json<WebhookTrackerUpdate>,
) -> Result<Json<crate::protocol::AiTrackerSnapshot>, StatusCode> {
    if !is_local_or_authed(&state, &headers) {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let snap = state.ai_trackers.apply_webhook_update(payload);
    Ok(Json(snap))
}

#[derive(Debug, Deserialize)]
struct IncomingNotifyPayload {
    app: Option<String>,
    title: String,
    body: Option<String>,
}

async fn post_notify_handler(
    State(state): State<Arc<HostState>>,
    headers: HeaderMap,
    Json(payload): Json<IncomingNotifyPayload>,
) -> Result<Json<NotificationItem>, StatusCode> {
    if !is_local_or_authed(&state, &headers) {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let item = state.push_notification(
        "PC",
        payload.app.unwrap_or_else(|| "Windows".into()),
        payload.title,
        payload.body.unwrap_or_default(),
    );
    Ok(Json(item))
}

async fn post_ai_approval_handler(
    State(state): State<Arc<HostState>>,
    headers: HeaderMap,
    Json(payload): Json<IncomingApprovalPayload>,
) -> Result<Json<serde_json::Value>, StatusCode> {
    if !is_local_or_authed(&state, &headers) {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let wait = payload.wait_for_decision.unwrap_or(false);
    let (req, rx) = state.ai_coding.create_approval(payload);
    state.log_activity("AI", format!("Approval requested: {}", req.title));
    if !wait {
        return Ok(Json(serde_json::json!({
            "id": req.id,
            "status": "pending"
        })));
    }
    match tokio::time::timeout(std::time::Duration::from_secs(60), rx).await {
        Ok(Ok(ApprovalDecisionResponse {
            id,
            decision,
            reply_text,
        })) => Ok(Json(serde_json::json!({
            "id": id,
            "decision": decision,
            "reply_text": reply_text
        }))),
        _ => {
            state.ai_coding.resolve_approval(&req.id, "timeout", None);
            Ok(Json(serde_json::json!({
                "id": req.id,
                "decision": "timeout"
            })))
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

fn clipboard_images_dir() -> std::path::PathBuf {
    #[cfg(windows)]
    if let Ok(la) = std::env::var("LOCALAPPDATA") {
        return std::path::PathBuf::from(la)
            .join("OneControll")
            .join("clipboard_images");
    }
    directories::BaseDirs::new()
        .map(|b| b.data_local_dir().join("OneControll").join("clipboard_images"))
        .unwrap_or_else(|| std::path::PathBuf::from(".onecontroll-clip-images"))
}

fn copy_entry_to_pc_clipboard(state: &HostState, entry: &ClipboardEntry) {
    if entry.kind == "image" {
        if let Some(ref img_id) = entry.image_id {
            let path = clipboard_images_dir().join(format!("{}.png", img_id));
            if let Ok(bytes) = std::fs::read(&path) {
                if input::write_clipboard_image_bytes(&bytes).is_ok() {
                    state.log_activity("Clipboard", format!("Copied {} to PC clipboard", entry.text));
                }
            }
        }
    } else if !entry.text.trim().is_empty() {
        let _ = input::write_clipboard_text(&entry.text);
        state.log_activity("Clipboard", "Copied clip to PC clipboard");
    }
}

fn fast_hash_bytes(bytes: &[u8]) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    bytes.len().hash(&mut h);
    let step = (bytes.len() / 256).max(1);
    for b in bytes.iter().step_by(step) {
        b.hash(&mut h);
    }
    h.finish()
}

fn spawn_pc_clipboard_watcher(state: Arc<HostState>) {
    tokio::spawn(async move {
        let mut last_text = String::new();
        let mut last_img_hash: u64 = 0;
        // Seed initial state so we don't immediately re-record stale boot clipboard
        if let Ok(t) = tokio::task::spawn_blocking(input::read_clipboard_text)
            .await
            .unwrap_or(Err(String::new()))
        {
            last_text = t;
        } else if let Ok((png, _, _)) = tokio::task::spawn_blocking(input::read_clipboard_image_png)
            .await
            .unwrap_or(Err(String::new()))
        {
            last_img_hash = fast_hash_bytes(&png);
        }

        loop {
            tokio::time::sleep(std::time::Duration::from_secs(2)).await;
            let allow = state.config.lock().unwrap().permissions.allow_clipboard;
            if !allow {
                continue;
            }
            let text_res = tokio::task::spawn_blocking(input::read_clipboard_text).await;
            if let Ok(Ok(t)) = text_res {
                if !t.trim().is_empty() && t != last_text {
                    last_text = t.clone();
                    let already_top = state
                        .clipboard_history
                        .lock()
                        .unwrap()
                        .first()
                        .map(|e| e.kind == "text" && e.text == t)
                        .unwrap_or(false);
                    if !already_top {
                        state.record_clipboard(t, "PC");
                    }
                }
                continue;
            }
            let img_res = tokio::task::spawn_blocking(input::read_clipboard_image_png).await;
            if let Ok(Ok((png, w, h))) = img_res {
                let hash = fast_hash_bytes(&png);
                if hash != last_img_hash && hash != 0 {
                    last_img_hash = hash;
                    state.record_clipboard_image(&png, w, h, "PC");
                }
            }
        }
    });
}

/// `GET /api/ai-coding` — lets any PC-side AI or script read all persisted phone AI command results & storage paths.
async fn get_ai_coding_handler(State(state): State<Arc<HostState>>) -> Json<serde_json::Value> {
    let snap = state.ai_coding.snapshot();
    Json(serde_json::json!({
        "storage_json": crate::ai_coding::ai_prompts_json_path().to_string_lossy(),
        "storage_chats_dir": crate::ai_coding::ai_chats_dir().to_string_lossy(),
        "hooks_status": snap.hooks_status,
        "sessions": snap.sessions,
        "approvals": snap.approvals,
        "prompts": snap.prompts,
        "available_models": snap.available_models,
    }))
}

#[derive(Deserialize)]
struct TokenQuery {
    token: Option<String>,
}

fn validate_req_token(headers: &HeaderMap, query: &TokenQuery, state: &HostState) -> bool {
    if let Some(t) = extract_bearer_token(headers) {
        if state.validate_token(t).is_some() {
            return true;
        }
    }
    if let Some(ref t) = query.token {
        if state.validate_token(t).is_some() {
            return true;
        }
    }
    false
}

/// `POST /api/ai-attachment` — uploads an image or PDF from the phone so PC AI tools can inspect it directly.
async fn upload_ai_attachment_handler(
    headers: HeaderMap,
    Query(query): Query<TokenQuery>,
    State(state): State<Arc<HostState>>,
    mut multipart: Multipart,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    if !validate_req_token(&headers, &query, &state) {
        return Err((StatusCode::UNAUTHORIZED, "Invalid token".into()));
    }
    let dir = crate::ai_coding::ai_attachments_dir();
    let _ = tokio::fs::create_dir_all(&dir).await;

    while let Some(mut field) = multipart
        .next_field()
        .await
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?
    {
        let raw_name = field
            .file_name()
            .map(|s| s.to_string())
            .unwrap_or_else(|| "attachment.bin".into());
        let safe_name = sanitize_filename(&raw_name).unwrap_or_else(|| "attachment.bin".into());
        let ts = chrono::Utc::now().timestamp_millis();
        let dest_name = format!("{}-{}", ts, safe_name);
        let dest = dir.join(&dest_name);
        let mut file = tokio::fs::File::create(&dest)
            .await
            .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
        while let Some(chunk) = field
            .chunk()
            .await
            .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?
        {
            file.write_all(&chunk)
                .await
                .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
        }
        let _ = file.flush().await;
        state.log_activity("AI", format!("Attached '{}' for AI", safe_name));
        return Ok(Json(serde_json::json!({
            "ok": true,
            "path": dest.to_string_lossy(),
            "name": safe_name,
        })));
    }
    Err((StatusCode::BAD_REQUEST, "No file uploaded".into()))
}

/// `POST /api/clipboard/image` — receives an image from the phone, writes it to the PC clipboard, and records it in history.
async fn upload_clipboard_image_handler(
    headers: HeaderMap,
    Query(query): Query<TokenQuery>,
    State(state): State<Arc<HostState>>,
    mut multipart: Multipart,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    if !validate_req_token(&headers, &query, &state) {
        return Err((StatusCode::UNAUTHORIZED, "Invalid token".into()));
    }
    if !state.config.lock().unwrap().permissions.allow_clipboard {
        return Err((StatusCode::FORBIDDEN, "Clipboard sync disabled on PC".into()));
    }
    while let Some(mut field) = multipart
        .next_field()
        .await
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?
    {
        let mut bytes = Vec::new();
        while let Some(chunk) = field
            .chunk()
            .await
            .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?
        {
            if bytes.len() + chunk.len() > 25 * 1024 * 1024 {
                return Err((StatusCode::PAYLOAD_TOO_LARGE, "Image exceeds 25 MB".into()));
            }
            bytes.extend_from_slice(&chunk);
        }
        if bytes.is_empty() {
            continue;
        }
        let bytes_for_cb = bytes.clone();
        let (w, h) = tokio::task::spawn_blocking(move || input::write_clipboard_image_bytes(&bytes_for_cb))
            .await
            .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?
            .map_err(|e| (StatusCode::BAD_REQUEST, e))?;

        // Re-encode to PNG if needed so /api/clipboard/image/{id} always serves clean PNG
        let png_bytes = tokio::task::spawn_blocking(move || -> Result<Vec<u8>, String> {
            let img = image::load_from_memory(&bytes).map_err(|e| e.to_string())?;
            let mut out = Vec::new();
            img.write_to(&mut std::io::Cursor::new(&mut out), image::ImageFormat::Png)
                .map_err(|e| e.to_string())?;
            Ok(out)
        })
        .await
        .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?
        .map_err(|e| (StatusCode::BAD_REQUEST, e))?;

        let img_id = state
            .record_clipboard_image(&png_bytes, w, h, "Phone")
            .unwrap_or_default();
        state.log_activity("Clipboard", format!("Copied phone image ({}×{}) to PC", w, h));
        return Ok(Json(serde_json::json!({
            "ok": true,
            "id": img_id,
            "width": w,
            "height": h,
        })));
    }
    Err((StatusCode::BAD_REQUEST, "No image uploaded".into()))
}

/// `GET /api/clipboard/image/{id}` — serves a synced clipboard image (PNG) to the phone.
async fn download_clipboard_image_handler(
    headers: HeaderMap,
    Query(query): Query<TokenQuery>,
    Path(id): Path<String>,
    State(state): State<Arc<HostState>>,
) -> Result<Response, StatusCode> {
    if !validate_req_token(&headers, &query, &state) {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let safe = sanitize_filename(&id).ok_or(StatusCode::BAD_REQUEST)?;
    let path = clipboard_images_dir().join(format!("{}.png", safe));
    let bytes = tokio::fs::read(&path).await.map_err(|_| StatusCode::NOT_FOUND)?;
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "image/png")
        .header(header::CONTENT_LENGTH, bytes.len())
        .body(Body::from(bytes))
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)
}
