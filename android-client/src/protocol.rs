use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairRequest {
    pub device_name: String,
    pub pin: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairResponse {
    pub device_id: String,
    pub token: String,
    pub pc_name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ClientMessage {
    Ping,
    MouseMove { dx: i32, dy: i32 },
    MouseClick { button: String, double: bool },
    MouseScroll { dx: i32, dy: i32 },
    KeyText { text: String },
    KeyPress { key: String },
    RunCommand { command_id: String },
    SetClipboard { text: String },
    RequestClipboard,
    RequestCommands,
    SetScreenShare { enabled: bool, fps: Option<u32>, quality: Option<u8> },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ServerMessage {
    Pong,
    Welcome {
        pc_name: String,
        allow_mouse: bool,
        allow_keyboard: bool,
        allow_clipboard: bool,
        screen_share_active: bool,
    },
    Clipboard { text: String },
    Commands { commands: Vec<PublicCommand> },
    CommandResult { command_id: String, ok: bool, message: String },
    Error { message: String },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PublicCommand {
    pub id: String,
    pub name: String,
    pub description: String,
    pub destructive: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveryReply {
    pub service: String,
    pub pc_name: String,
    pub ip: String,
    pub port: u16,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RemoteFileEntry {
    pub name: String,
    pub size_bytes: u64,
}
