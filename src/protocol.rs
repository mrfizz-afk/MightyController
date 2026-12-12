use crate::desktop2::WindowInfo;
use serde::{Deserialize, Serialize};

/// Binary WebSocket frame type prefixes (1-byte header):
/// - 0x01: PC -> Phone: Screen share JPEG frame
/// - 0x02: Phone -> PC: Phone camera JPEG frame
/// - 0x03: Phone -> PC: Phone mic PCM 16-bit LE mono @ 48000 Hz
pub const BIN_SCREEN_JPEG: u8 = 0x01;
pub const BIN_CAMERA_JPEG: u8 = 0x02;
pub const BIN_MIC_PCM16: u8 = 0x03;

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
    /// Flow-control acknowledgment from phone so TCP buffers never accumulate stale screen frames
    ScreenAck,
    MouseMove { dx: i32, dy: i32 },
    MouseMoveAbs { x: f32, y: f32 },
    MouseClick { button: String, double: bool },
    MouseTapAbs { x: f32, y: f32, button: String, double: bool },
    MouseDown { button: String },
    MouseUp { button: String },
    MouseDownAbs { x: f32, y: f32, button: String },
    MouseUpAbs { x: f32, y: f32, button: String },
    MouseScroll { dx: i32, dy: i32 },
    KeyText { text: String },
    KeyPress { key: String },
    RunCommand { command_id: String },
    AddCommand { name: String, command: String, description: String },
    DeleteCommand { command_id: String },
    SetVolume { level: u8 },
    RequestVolume,
    SetupVirtualDisplay,
    SetDesktop2 { enabled: bool },
    SetDesktop2InputMode { isolated: bool },
    RequestDesktop2Status,
    RequestWindows,
    MoveWindow { hwnd: u64, monitor_index: u32 },
    LaunchOnDesktop2 { command: String },
    InstallVirtualDisplay,
    SetClipboard { text: String },
    RequestClipboard,
    RequestCommands,
    SetScreenShare { enabled: bool, fps: Option<u32>, quality: Option<u8>, max_width: Option<u32>, monitor_index: Option<u32> },
    SetPhoneMic { enabled: bool },
    SetPhoneCamera { enabled: bool },
    SetStatsStream { enabled: bool, interval_ms: Option<u64> },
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
        monitor_count: u32,
    },
    Clipboard { text: String },
    Commands { commands: Vec<PublicCommand> },
    CommandResult { command_id: String, ok: bool, message: String },
    Volume { level: u8, muted: bool },
    Desktop2Status {
        driver_installed: bool,
        virtual_active: bool,
        monitor_count: u32,
        isolated_input: bool,
    },
    Windows { windows: Vec<WindowInfo> },
    SystemStats(SystemStatsPayload),
    Error { message: String },
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct DiskStat {
    pub mount: String,
    pub name: String,
    pub used_gb: f32,
    pub total_gb: f32,
    pub percent: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct SystemStatsPayload {
    pub cpu_name: String,
    pub cpu_percent: f32,
    pub cpu_temp_c: Option<f32>,
    pub ram_used_gb: f32,
    pub ram_total_gb: f32,
    pub ram_percent: f32,
    pub gpu_name: String,
    pub gpu_percent: f32,
    pub vram_used_mb: u32,
    pub vram_total_mb: u32,
    pub vram_percent: f32,
    pub gpu_temp_c: Option<f32>,
    pub disk_used_gb: f32,
    pub disk_total_gb: f32,
    pub disk_percent: f32,
    pub disks: Vec<DiskStat>,
    pub net_down_kbps: f32,
    pub net_up_kbps: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PublicCommand {
    pub id: String,
    pub name: String,
    pub description: String,
    pub destructive: bool,
    pub builtin: bool,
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
