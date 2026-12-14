use crate::audio_vol::AppAudioSession;
use crate::config::AiTrackerConfig;
use crate::desktop2::WindowInfo;
use serde::{Deserialize, Serialize};

/// Binary WebSocket frame type prefixes (1-byte header):
/// - 0x01: PC -> Phone: Screen share JPEG frame
/// - 0x02: Phone -> PC: Phone camera JPEG frame
/// - 0x03: Phone -> PC: Phone mic PCM 16-bit LE mono @ 48000 Hz
/// - 0x04: Phone -> PC: Phone screen mirror JPEG frame
pub const BIN_SCREEN_JPEG: u8 = 0x01;
pub const BIN_CAMERA_JPEG: u8 = 0x02;
pub const BIN_MIC_PCM16: u8 = 0x03;
pub const BIN_PHONE_SCREEN_JPEG: u8 = 0x04;
pub const BIN_GAMEPAD_STATE: u8 = 0x05;
pub const BIN_GAMEPAD_RUMBLE: u8 = 0x06;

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
    RequestAiTrackers,
    RefreshAiTrackers,
    UpsertAiTracker { config: AiTrackerConfig },
    DeleteAiTracker { id: String },
    RequestAudioSessions,
    SetAppVolume { pid: u32, level: u8 },
    SetAppMute { pid: u32, muted: bool },
    RequestProcesses,
    KillProcess { pid: u32 },
    RequestAiCoding,
    RespondAiApproval { id: String, decision: String, reply_text: Option<String> },
    RunAiPrompt {
        tool: String,
        prompt: String,
        cwd: Option<String>,
        #[serde(default)]
        model: Option<String>,
        #[serde(default)]
        effort: Option<String>,
        #[serde(default)]
        attachments: Vec<String>,
        #[serde(default)]
        reply_to_id: Option<String>,
    },
    StopAiPrompt { id: String },
    DeleteAiPrompt { id: String },
    ClearAiPrompts,
    InstallAiHooks,
    TestAiApproval,
    RequestClipboardHistory,
    CopyClipboardToPc { mode: String, id: Option<String> },
    PushNotification { app: String, title: String, body: String },
    RequestNotifications,
    PhoneFsListResult {
        req_id: String,
        path: String,
        parent: Option<String>,
        entries: Vec<PhoneFsEntry>,
        #[serde(default)]
        permission_needed: bool,
        #[serde(default)]
        error: Option<String>,
    },
    PhoneFsOpResult {
        req_id: String,
        ok: bool,
        message: String,
    },
    RefreshWirelessBatteries,
    SetWirelessDevicePref {
        key: String,
        #[serde(default)]
        alias: Option<String>,
        #[serde(default)]
        hidden: Option<bool>,
        /// -1 = use default, 0 = off, 5..=40 = custom threshold
        #[serde(default)]
        alert_threshold: Option<i16>,
    },
    SetWirelessAlertSettings {
        default_threshold: u8,
        warn_10_5: bool,
        notify_full: bool,
    },
    ClearWirelessHistory {
        /// None = clear all devices
        key: Option<String>,
    },
    MediaControl {
        /// "play_pause" | "next" | "prev"
        action: String,
    },
    SwitchAudioOutput,
    SyncTheme {
        theme_id: String,
        accent_id: String,
        is_light: bool,
    },
    PhoneMirrorCaps {
        fast_touch: bool,
    },
    SetGamepadActive {
        active: bool,
    },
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
    AiTrackers { trackers: Vec<AiTrackerSnapshot> },
    AudioSessions { sessions: Vec<AppAudioSession> },
    Processes { processes: Vec<ProcessInfo> },
    AiCoding {
        sessions: Vec<AiCodingSession>,
        approvals: Vec<AiApprovalRequest>,
        #[serde(default)]
        prompts: Vec<AiPromptResult>,
        #[serde(default)]
        hooks_status: String,
        #[serde(default)]
        available_models: Vec<AiModelOption>,
    },
    ClipboardHistory { items: Vec<ClipboardEntry> },
    Notifications { items: Vec<NotificationItem> },
    UsbStatus { connected: bool, serial: Option<String> },
    PhoneFsList {
        req_id: String,
        path: String,
        #[serde(default)]
        query: String,
    },
    PhoneFsOp {
        req_id: String,
        op: String,
        #[serde(default)]
        path: String,
        #[serde(default)]
        new_name: String,
        #[serde(default)]
        sources: Vec<String>,
        #[serde(default)]
        dest_dir: String,
    },
    ThemeSync {
        theme_id: String,
        accent_id: String,
        is_light: bool,
    },
    AudioOutputChanged { name: String },
    SetPhoneMirror {
        enabled: bool,
        #[serde(default = "default_mirror_res")]
        max_height: u32,
        #[serde(default = "default_mirror_fps")]
        fps: u32,
    },
    PhoneInput {
        /// "tap" | "swipe" | "key" | "text"
        kind: String,
        #[serde(default)]
        nx: f32,
        #[serde(default)]
        ny: f32,
        #[serde(default)]
        nx2: f32,
        #[serde(default)]
        ny2: f32,
        #[serde(default)]
        duration_ms: u32,
        #[serde(default)]
        keycode: i32,
        #[serde(default)]
        text: String,
    },
    Error { message: String },
}

fn default_mirror_res() -> u32 {
    720
}

fn default_mirror_fps() -> u32 {
    30
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProcessInfo {
    pub pid: u32,
    pub name: String,
    pub cpu_percent: f32,
    pub memory_mb: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AiCodingSession {
    pub id: String,
    pub tool: String,
    pub title: String,
    pub model: String,
    pub status: String,
    pub detail: String,
    pub updated_ago: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AiApprovalRequest {
    pub id: String,
    pub tool: String,
    pub title: String,
    pub detail: String,
    pub created_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AiModelOption {
    pub id: String,
    pub label: String,
    pub tool: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AiChatTurn {
    pub role: String,
    pub text: String,
    #[serde(default)]
    pub summary: String,
    #[serde(default)]
    pub attachments: Vec<String>,
    #[serde(default)]
    pub duration_ms: u64,
    pub timestamp: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AiPromptResult {
    pub id: String,
    pub tool: String,
    #[serde(default)]
    pub model: String,
    #[serde(default)]
    pub effort: String,
    pub prompt: String,
    pub status: String,
    pub summary: String,
    pub raw_output: String,
    pub duration_ms: u64,
    pub created_at: String,
    #[serde(default)]
    pub stored_at: String,
    #[serde(default)]
    pub attachments: Vec<String>,
    #[serde(default)]
    pub conversation_id: Option<String>,
    #[serde(default)]
    pub turns: Vec<AiChatTurn>,
}

fn default_clip_kind() -> String {
    "text".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ClipboardEntry {
    #[serde(default)]
    pub id: String,
    #[serde(default = "default_clip_kind")]
    pub kind: String,
    pub text: String,
    #[serde(default)]
    pub image_id: Option<String>,
    pub source: String,
    pub timestamp: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NotificationItem {
    pub id: String,
    pub source: String,
    pub app: String,
    pub title: String,
    pub body: String,
    pub timestamp: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AiTrackerSnapshot {
    pub id: String,
    pub name: String,
    pub provider: String,
    pub remaining: f32,
    pub total: f32,
    pub unit: String,
    pub live: bool,
    pub updated_at_ms: u64,
    pub status: String,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct DiskStat {
    pub mount: String,
    pub name: String,
    pub used_gb: f32,
    pub total_gb: f32,
    pub percent: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BatterySamplePoint {
    pub ts: i64,
    pub pct: u8,
    pub charging: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChargeSessionRecord {
    pub start_ts: i64,
    pub end_ts: i64,
    pub start_pct: u8,
    pub end_pct: u8,
    pub duration_min: u32,
    pub completed: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct WirelessAlertSettings {
    pub default_threshold: u8,
    pub warn_10_5: bool,
    pub notify_full: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WirelessDeviceBattery {
    #[serde(default)]
    pub key: String,
    pub name: String,
    #[serde(default)]
    pub raw_name: String,
    pub kind: String,
    #[serde(default)]
    pub via: String,
    #[serde(default)]
    pub brand: String,
    #[serde(default)]
    pub brand_color: String,
    pub percent: u8,
    pub charging: bool,
    #[serde(default)]
    pub full: bool,
    #[serde(default)]
    pub asleep: bool,
    #[serde(default = "default_true")]
    pub connected: bool,
    #[serde(default)]
    pub detail: String,
    #[serde(default)]
    pub millivolts: u32,
    #[serde(default)]
    pub health_percent: Option<u8>,
    #[serde(default)]
    pub drain_per_hour: Option<f32>,
    #[serde(default)]
    pub est_hours_left: Option<f32>,
    #[serde(default)]
    pub est_full_hours: Option<f32>,
    #[serde(default)]
    pub badge: String,
    #[serde(default)]
    pub hidden: bool,
    /// -1 = use default, 0 = disabled, 5..=40 = custom %
    #[serde(default = "default_neg_one")]
    pub alert_threshold: i16,
    #[serde(default)]
    pub history_24h: Vec<BatterySamplePoint>,
    #[serde(default)]
    pub history_7d: Vec<BatterySamplePoint>,
    #[serde(default)]
    pub history_30d: Vec<BatterySamplePoint>,
    #[serde(default)]
    pub charge_sessions: Vec<ChargeSessionRecord>,
}

fn default_true() -> bool {
    true
}

fn default_neg_one() -> i16 {
    -1
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct NowPlayingInfo {
    pub title: String,
    pub artist: String,
    pub app_name: String,
    pub is_playing: bool,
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
    pub ping_ms: Option<f32>,
    pub uptime_secs: u64,
    #[serde(default)]
    pub wireless_batteries: Vec<WirelessDeviceBattery>,
    #[serde(default)]
    pub wireless_alert_settings: WirelessAlertSettings,
    #[serde(default)]
    pub wireless_backend: String,
    #[serde(default)]
    pub now_playing: Option<NowPlayingInfo>,
    #[serde(default)]
    pub audio_output_name: String,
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

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PhoneFsEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
    pub modified_ms: u64,
    pub kind: String,
}
