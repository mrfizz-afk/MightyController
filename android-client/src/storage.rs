use directories::{ProjectDirs, UserDirs};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;
use std::sync::OnceLock;

static ANDROID_DATA_DIR: OnceLock<PathBuf> = OnceLock::new();

pub fn set_base_data_dir(dir: PathBuf) {
    let _ = ANDROID_DATA_DIR.set(dir);
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SavedPc {
    pub pc_name: String,
    pub ip: String,
    pub port: u16,
    pub token: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct PhoneStore {
    pub saved_pcs: Vec<SavedPc>,
}

impl PhoneStore {
    fn store_path() -> PathBuf {
        if let Some(dir) = ANDROID_DATA_DIR.get() {
            return dir.join("saved_pcs.json");
        }
        if let Some(proj) = ProjectDirs::from("dev", "OneControll", "OneControllPhone") {
            proj.config_dir().join("saved_pcs.json")
        } else {
            PathBuf::from("onecontroll-phone.json")
        }
    }

    pub fn download_dir() -> PathBuf {
        if let Some(dir) = ANDROID_DATA_DIR.get() {
            return dir.join("Downloads");
        }
        if let Some(user_dirs) = UserDirs::new() {
            if let Some(dl) = user_dirs.download_dir() {
                return dl.join("OneControll-Phone");
            }
        }
        PathBuf::from("OneControll-Phone-Downloads")
    }

    pub fn load() -> Self {
        let path = Self::store_path();
        if let Ok(raw) = fs::read_to_string(path) {
            if let Ok(store) = serde_json::from_str(&raw) {
                return store;
            }
        }
        Self::default()
    }

    pub fn save(&self) {
        let path = Self::store_path();
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        if let Ok(json) = serde_json::to_string_pretty(self) {
            let _ = fs::write(path, json);
        }
    }

    pub fn upsert_pc(&mut self, pc: SavedPc) {
        self.saved_pcs
            .retain(|p| !(p.ip == pc.ip && p.port == pc.port));
        self.saved_pcs.insert(0, pc);
        self.save();
    }

    pub fn remove_by_token(&mut self, token: &str) {
        self.saved_pcs.retain(|p| p.token != token);
        self.save();
    }
}
