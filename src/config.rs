use directories::{ProjectDirs, UserDirs};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TrustedDevice {
    pub id: String,
    pub name: String,
    pub token: String,
    pub paired_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SavedCommand {
    pub id: String,
    pub name: String,
    pub command: String,
    pub description: String,
    pub builtin: bool,
    pub destructive: bool,
    pub enabled: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Permissions {
    pub allow_mouse: bool,
    pub allow_keyboard: bool,
    pub allow_clipboard: bool,
}

impl Default for Permissions {
    fn default() -> Self {
        Self {
            allow_mouse: true,
            allow_keyboard: true,
            allow_clipboard: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AiTrackerConfig {
    pub id: String,
    pub name: String,
    /// One of: "openrouter", "deepseek", "elevenlabs", "openai_admin", "anthropic_admin", "custom_json", "local_cmd", "webhook"
    pub provider: String,
    #[serde(default)]
    pub api_key: String,
    #[serde(default)]
    pub endpoint_url: String,
    #[serde(default)]
    pub remaining_path: String,
    #[serde(default)]
    pub total_path: String,
    #[serde(default = "default_ai_budget")]
    pub total_budget: f32,
    #[serde(default = "default_ai_unit")]
    pub unit: String,
    #[serde(default = "default_true")]
    pub enabled: bool,
}

fn default_ai_budget() -> f32 {
    100.0
}

fn default_ai_unit() -> String {
    "$".into()
}

fn default_true() -> bool {
    true
}

fn default_theme_id() -> String {
    "graphite".into()
}

fn default_accent_id() -> String {
    "teal".into()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppConfig {
    pub port: u16,
    pub discovery_port: u16,
    pub download_dir: PathBuf,
    pub permissions: Permissions,
    pub screen_fps: u32,
    pub screen_quality: u8,
    pub trusted_devices: Vec<TrustedDevice>,
    pub commands: Vec<SavedCommand>,
    #[serde(default)]
    pub ai_trackers: Vec<AiTrackerConfig>,
    #[serde(default = "default_theme_id")]
    pub theme_id: String,
    #[serde(default = "default_accent_id")]
    pub accent_id: String,
    #[serde(default)]
    pub is_light: bool,
    #[serde(default)]
    pub sync_theme: bool,
}

impl AppConfig {
    pub fn config_path() -> PathBuf {
        if let Some(proj) = ProjectDirs::from("dev", "OneControll", "OneControll") {
            proj.config_dir().join("config.json")
        } else {
            PathBuf::from("onecontroll-config.json")
        }
    }

    pub fn default_download_dir() -> PathBuf {
        if let Some(user_dirs) = UserDirs::new() {
            if let Some(dl) = user_dirs.download_dir() {
                return dl.join("OneControll");
            }
        }
        PathBuf::from("OneControll-Downloads")
    }

    pub fn default_commands() -> Vec<SavedCommand> {
        vec![
            SavedCommand {
                id: "builtin-lock".into(),
                name: "Lock PC".into(),
                command: "rundll32.exe user32.dll,LockWorkStation".into(),
                description: "Immediately locks the Windows session".into(),
                builtin: true,
                destructive: false,
                enabled: true,
            },
            SavedCommand {
                id: "builtin-sleep".into(),
                name: "Sleep".into(),
                command: "rundll32.exe powrprof.dll,SetSuspendState 0,1,0".into(),
                description: "Puts Windows into standby sleep mode".into(),
                builtin: true,
                destructive: true,
                enabled: true,
            },
            SavedCommand {
                id: "builtin-restart".into(),
                name: "Restart PC".into(),
                command: "shutdown /r /t 3".into(),
                description: "Reboots Windows after a 3-second delay".into(),
                builtin: true,
                destructive: true,
                enabled: true,
            },
            SavedCommand {
                id: "builtin-shutdown".into(),
                name: "Shut Down PC".into(),
                command: "shutdown /s /t 3".into(),
                description: "Powers off Windows after a 3-second delay".into(),
                builtin: true,
                destructive: true,
                enabled: true,
            },
            SavedCommand {
                id: "builtin-abort-shutdown".into(),
                name: "Cancel Shutdown".into(),
                command: "shutdown /a".into(),
                description: "Aborts a pending shutdown or restart".into(),
                builtin: true,
                destructive: false,
                enabled: true,
            },
        ]
    }

    pub fn load_or_default() -> Self {
        let path = Self::config_path();
        if let Ok(raw) = fs::read_to_string(&path) {
            if let Ok(cfg) = serde_json::from_str::<AppConfig>(&raw) {
                let _ = fs::create_dir_all(&cfg.download_dir);
                return cfg;
            }
        }

        let cfg = Self {
            port: 7878,
            discovery_port: 7879,
            download_dir: Self::default_download_dir(),
            permissions: Permissions::default(),
            screen_fps: 30,
            screen_quality: 65,
            trusted_devices: Vec::new(),
            commands: Self::default_commands(),
            ai_trackers: Vec::new(),
            theme_id: default_theme_id(),
            accent_id: default_accent_id(),
            is_light: false,
            sync_theme: false,
        };
        let _ = fs::create_dir_all(&cfg.download_dir);
        let _ = cfg.save();
        cfg
    }

    pub fn save(&self) -> std::io::Result<()> {
        let path = Self::config_path();
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let json = serde_json::to_string_pretty(self)
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e))?;
        fs::write(path, json)
    }
}
