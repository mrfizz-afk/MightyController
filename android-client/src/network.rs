use crate::protocol::{
    ClientMessage, DiscoveryReply, PairRequest, PairResponse, RemoteFileEntry, ServerMessage,
};
use futures_util::{SinkExt, StreamExt};
use std::time::Duration;
use tokio::net::UdpSocket;
use tokio::sync::mpsc;
use tokio_tungstenite::tungstenite::Message;

pub async fn discover_pcs() -> Vec<DiscoveryReply> {
    let mut results = Vec::new();
    let Ok(socket) = UdpSocket::bind("0.0.0.0:0").await else {
        return results;
    };
    let _ = socket.set_broadcast(true);
    let payload = b"ONECONTROLL_DISCOVER";
    let _ = socket.send_to(payload, "255.255.255.255:7879").await;
    let _ = socket.send_to(payload, "127.0.0.1:7879").await;

    let mut buf = [0u8; 512];
    let deadline = tokio::time::Instant::now() + Duration::from_millis(850);

    loop {
        let now = tokio::time::Instant::now();
        if now >= deadline {
            break;
        }
        let remaining = deadline - now;
        match tokio::time::timeout(remaining, socket.recv_from(&mut buf)).await {
            Ok(Ok((len, _))) => {
                if let Ok(reply) = serde_json::from_slice::<DiscoveryReply>(&buf[..len]) {
                    if reply.service == "onecontroll"
                        && !results
                            .iter()
                            .any(|r: &DiscoveryReply| r.ip == reply.ip && r.port == reply.port)
                    {
                        results.push(reply);
                    }
                }
            }
            _ => break,
        }
    }
    results
}

pub async fn pair_with_pc(
    ip: &str,
    port: u16,
    pin: &str,
    device_name: &str,
) -> Result<PairResponse, String> {
    let url = format!("http://{}:{}/api/pair", ip.trim(), port);
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(5))
        .build()
        .map_err(|e| e.to_string())?;

    let resp = client
        .post(url)
        .json(&PairRequest {
            device_name: device_name.to_string(),
            pin: pin.to_string(),
        })
        .send()
        .await
        .map_err(|e| format!("Could not reach PC: {}", e))?;

    if !resp.status().is_success() {
        let msg = resp.text().await.unwrap_or_else(|_| "Pairing failed".into());
        return Err(msg);
    }

    resp.json::<PairResponse>()
        .await
        .map_err(|e| format!("Invalid pairing response: {}", e))
}

pub async fn list_remote_files(
    ip: &str,
    port: u16,
    token: &str,
) -> Result<Vec<RemoteFileEntry>, String> {
    let url = format!("http://{}:{}/api/files", ip, port);
    let client = reqwest::Client::new();
    let resp = client
        .get(url)
        .header("x-onecontroll-token", token)
        .send()
        .await
        .map_err(|e| e.to_string())?;

    if !resp.status().is_success() {
        return Err(format!("HTTP {}", resp.status()));
    }
    resp.json::<Vec<RemoteFileEntry>>()
        .await
        .map_err(|e| e.to_string())
}

pub async fn download_remote_file(
    ip: &str,
    port: u16,
    token: &str,
    filename: &str,
) -> Result<Vec<u8>, String> {
    let url = format!("http://{}:{}/api/files/{}", ip, port, filename);
    let client = reqwest::Client::new();
    let resp = client
        .get(url)
        .header("x-onecontroll-token", token)
        .send()
        .await
        .map_err(|e| e.to_string())?;

    if !resp.status().is_success() {
        return Err(format!("Download failed (HTTP {})", resp.status()));
    }
    resp.bytes()
        .await
        .map(|b| b.to_vec())
        .map_err(|e| e.to_string())
}

pub async fn upload_text_file(
    ip: &str,
    port: u16,
    token: &str,
    filename: &str,
    content: &str,
) -> Result<(), String> {
    let url = format!("http://{}:{}/api/files", ip, port);
    let part = reqwest::multipart::Part::bytes(content.as_bytes().to_vec())
        .file_name(filename.to_string());
    let form = reqwest::multipart::Form::new().part("file", part);

    let client = reqwest::Client::new();
    let resp = client
        .post(url)
        .header("x-onecontroll-token", token)
        .multipart(form)
        .send()
        .await
        .map_err(|e| e.to_string())?;

    if !resp.status().is_success() {
        return Err(format!("Upload failed (HTTP {})", resp.status()));
    }
    Ok(())
}

pub enum WsEvent {
    Connected,
    Disconnected(String),
    ServerMsg(ServerMessage),
    ScreenFrame { width: u32, height: u32, rgb: Vec<u8> },
}

pub async fn run_ws_session(
    ip: String,
    port: u16,
    token: String,
    mut outbound_rx: mpsc::UnboundedReceiver<ClientMessage>,
    event_cb: impl Fn(WsEvent) + Send + Sync + 'static,
) {
    let url = format!("ws://{}:{}/ws?token={}", ip, port, token);
    let Ok((ws_stream, _)) = tokio_tungstenite::connect_async(&url).await else {
        event_cb(WsEvent::Disconnected("Could not open WebSocket".into()));
        return;
    };

    event_cb(WsEvent::Connected);
    let (mut writer, mut reader) = ws_stream.split();

    // Immediately request whitelisted commands list
    if let Ok(req) = serde_json::to_string(&ClientMessage::RequestCommands) {
        let _ = writer.send(Message::Text(req.into())).await;
    }

    loop {
        tokio::select! {
            Some(msg) = outbound_rx.recv() => {
                if let Ok(json) = serde_json::to_string(&msg) {
                    if writer.send(Message::Text(json.into())).await.is_err() {
                        break;
                    }
                }
            }
            incoming = reader.next() => {
                let Some(Ok(msg)) = incoming else {
                    break;
                };
                match msg {
                    Message::Text(txt) => {
                        if let Ok(srv) = serde_json::from_str::<ServerMessage>(txt.as_str()) {
                            event_cb(WsEvent::ServerMsg(srv));
                        }
                    }
                    Message::Binary(bytes) => {
                        if let Ok(img) = image::load_from_memory(&bytes) {
                            let rgb = img.to_rgb8();
                            let (w, h) = rgb.dimensions();
                            event_cb(WsEvent::ScreenFrame {
                                width: w,
                                height: h,
                                rgb: rgb.into_raw(),
                            });
                        }
                    }
                    Message::Close(_) => break,
                    _ => {}
                }
            }
        }
    }

    event_cb(WsEvent::Disconnected("Disconnected from PC".into()));
}

pub fn format_bytes(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = KB * 1024.0;
    let b = bytes as f64;
    if b >= MB {
        format!("{:.1} MB", b / MB)
    } else if b >= KB {
        format!("{:.1} KB", b / KB)
    } else {
        format!("{} B", bytes)
    }
}
