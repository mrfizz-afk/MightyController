use crate::protocol::{
    BatterySamplePoint, ChargeSessionRecord, WirelessAlertSettings, WirelessDeviceBattery,
};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::os::windows::process::CommandExt;
use std::path::PathBuf;
use std::process::Command;
use std::sync::Mutex;

const CREATE_NO_WINDOW: u32 = 0x0800_0000;
const THIRTY_DAYS_SECS: i64 = 30 * 24 * 3600;
const DAY_SECS: i64 = 24 * 3600;
const SEVEN_DAYS_SECS: i64 = 7 * 24 * 3600;

#[derive(Debug, Clone, Serialize, Deserialize)]
struct DevicePref {
    #[serde(default)]
    alias: String,
    #[serde(default)]
    hidden: bool,
    /// -1 = use default, 0 = disabled, 5..=40 = custom %
    #[serde(default = "default_neg_one")]
    alert_threshold: i16,
}

fn default_neg_one() -> i16 {
    -1
}

impl Default for DevicePref {
    fn default() -> Self {
        Self {
            alias: String::new(),
            hidden: false,
            alert_threshold: -1,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct WirelessPrefsStore {
    default_threshold: u8,
    warn_10_5: bool,
    notify_full: bool,
    #[serde(default)]
    devices: HashMap<String, DevicePref>,
}

impl Default for WirelessPrefsStore {
    fn default() -> Self {
        Self {
            default_threshold: 20,
            warn_10_5: true,
            notify_full: true,
            devices: HashMap::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
struct ActiveCharge {
    start_ts: i64,
    start_pct: u8,
    last_pct: u8,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
struct HistoryStore {
    #[serde(default)]
    samples: HashMap<String, Vec<BatterySamplePoint>>,
    #[serde(default)]
    sessions: HashMap<String, Vec<ChargeSessionRecord>>,
    #[serde(default)]
    active_charges: HashMap<String, ActiveCharge>,
}

#[derive(Debug, Clone, Default)]
struct AlertTracker {
    warned_main: bool,
    warned_10: bool,
    warned_5: bool,
    warned_full: bool,
    initialized: bool,
}

#[derive(Debug, Clone)]
struct RawDevice {
    key: String,
    raw_name: String,
    kind: String,
    via: String,
    percent: u8,
    charging: bool,
    asleep: bool,
    connected: bool,
    detail: String,
    millivolts: u32,
    health_percent: Option<u8>,
}

#[derive(Debug, Deserialize)]
struct BatteryHubJsonItem {
    #[serde(default)]
    key: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    via: String,
    #[serde(default)]
    kind: String,
    #[serde(default)]
    percent: i32,
    #[serde(default)]
    detail: String,
    #[serde(default)]
    charging: bool,
    #[serde(default)]
    asleep: bool,
    #[serde(default = "default_true_val")]
    connected: bool,
    #[serde(default)]
    millivolts: u32,
}

fn default_true_val() -> bool {
    true
}

#[derive(Debug, Deserialize)]
struct BatteryHubStatusFile {
    #[serde(default)]
    devices: Vec<BatteryHubJsonItem>,
}

pub struct WirelessBatteryEngine {
    prefs: Mutex<WirelessPrefsStore>,
    history: Mutex<HistoryStore>,
    alerts: Mutex<HashMap<String, AlertTracker>>,
    laptop_health_cache: Mutex<Option<Option<u8>>>,
    last_snapshot: Mutex<(Vec<WirelessDeviceBattery>, String)>,
}

impl WirelessBatteryEngine {
    pub fn new() -> Self {
        Self {
            prefs: Mutex::new(load_prefs()),
            history: Mutex::new(load_history()),
            alerts: Mutex::new(HashMap::new()),
            laptop_health_cache: Mutex::new(None),
            last_snapshot: Mutex::new((Vec::new(), "Native".into())),
        }
    }

    pub fn alert_settings(&self) -> WirelessAlertSettings {
        let p = self.prefs.lock().unwrap();
        WirelessAlertSettings {
            default_threshold: p.default_threshold,
            warn_10_5: p.warn_10_5,
            notify_full: p.notify_full,
        }
    }

    pub fn set_alert_settings(&self, default_threshold: u8, warn_10_5: bool, notify_full: bool) {
        let mut p = self.prefs.lock().unwrap();
        p.default_threshold = if default_threshold == 0 {
            0
        } else {
            default_threshold.clamp(5, 40)
        };
        p.warn_10_5 = warn_10_5;
        p.notify_full = notify_full;
        save_prefs(&p);
    }

    pub fn set_device_pref(
        &self,
        key: &str,
        alias: Option<String>,
        hidden: Option<bool>,
        alert_threshold: Option<i16>,
    ) {
        let mut p = self.prefs.lock().unwrap();
        let entry = p.devices.entry(key.to_string()).or_default();
        if let Some(a) = alias {
            entry.alias = a.trim().chars().take(32).collect();
        }
        if let Some(h) = hidden {
            entry.hidden = h;
        }
        if let Some(t) = alert_threshold {
            entry.alert_threshold = if t < 0 {
                -1
            } else if t == 0 {
                0
            } else {
                t.clamp(5, 40)
            };
        }
        save_prefs(&p);
    }

    pub fn clear_history(&self, key: Option<&str>) {
        let mut h = self.history.lock().unwrap();
        if let Some(k) = key {
            h.samples.remove(k);
            h.sessions.remove(k);
            h.active_charges.remove(k);
        } else {
            h.samples.clear();
            h.sessions.clear();
            h.active_charges.clear();
        }
        save_history(&h);
    }

    #[allow(dead_code)]
    pub fn cached_snapshot(&self) -> (Vec<WirelessDeviceBattery>, String) {
        self.last_snapshot.lock().unwrap().clone()
    }

    /// Poll all wireless devices + laptop battery, update history/sessions, evaluate smart alerts.
    /// Returns `(devices, backend_label, fired_alerts)`.
    pub fn poll(&self) -> (Vec<WirelessDeviceBattery>, String, Vec<(String, String)>) {
        let now = chrono::Utc::now().timestamp();
        let mut raw_devices = Vec::new();
        let mut seen_keys = HashSet::new();
        let mut seen_names = HashSet::new();
        let mut backend = "Native".to_string();

        // 1. Laptop battery (instant Win32 API + cached WMI health)
        if let Some(mut laptop) = query_laptop_battery() {
            let health = {
                let mut cache = self.laptop_health_cache.lock().unwrap();
                if let Some(val) = *cache {
                    val
                } else {
                    let queried = query_laptop_battery_health();
                    *cache = Some(queried);
                    queried
                }
            };
            laptop.health_percent = health;
            seen_keys.insert(laptop.key.clone());
            seen_names.insert(laptop.raw_name.to_lowercase());
            raw_devices.push(laptop);
        }

        // 2. BatteryHub helper (100+ 2.4 GHz dongle, USB, and Bluetooth drivers)
        if let Some((bh_list, bh_src)) = query_batteryhub() {
            backend = bh_src;
            for d in bh_list {
                let name_key = compact_device_name(&d.raw_name).to_lowercase();
                if seen_keys.insert(d.key.clone()) {
                    seen_names.insert(name_key);
                    raw_devices.push(d);
                }
            }
        }

        // 3. Native Windows Bluetooth PnP fallback (catches any BT device not already found)
        for d in query_bt_pnp_batteries() {
            let name_key = compact_device_name(&d.raw_name).to_lowercase();
            if !seen_names.contains(&name_key) && seen_keys.insert(d.key.clone()) {
                seen_names.insert(name_key);
                raw_devices.push(d);
            }
        }

        // 4. Record history, charging sessions, compute drain/runtime, apply prefs & alerts
        let prefs_snap = self.prefs.lock().unwrap().clone();
        let mut hist = self.history.lock().unwrap();
        let mut alerts_map = self.alerts.lock().unwrap();
        let mut fired_alerts = Vec::new();
        let mut history_dirty = false;

        let mut built: Vec<WirelessDeviceBattery> = Vec::with_capacity(raw_devices.len());
        for raw in raw_devices {
            let compact = compact_device_name(&raw.raw_name);
            let pref = prefs_snap.devices.get(&raw.key).cloned().unwrap_or_default();
            let display_name = if pref.alias.is_empty() {
                compact.clone()
            } else {
                pref.alias.clone()
            };
            let full = raw.charging && raw.percent >= 99;
            let (brand, brand_color) = detect_brand(&raw.key, &raw.raw_name);

            // Record sample & charging sessions for connected, awake devices
            if raw.connected && !raw.asleep {
                if record_sample(&mut hist, &raw.key, now, raw.percent, raw.charging) {
                    history_dirty = true;
                }
                if update_charge_session(&mut hist, &raw.key, now, raw.percent, raw.charging) {
                    history_dirty = true;
                }
            }

            let samples = hist.samples.get(&raw.key).cloned().unwrap_or_default();
            let sessions = hist.sessions.get(&raw.key).cloned().unwrap_or_default();
            let (drain_per_hour, est_hours_left, est_full_hours) =
                compute_drain_and_runtime(&samples, raw.percent, raw.charging, now);

            let history_24h = downsample_window(&samples, now - DAY_SECS, 40);
            let history_7d = downsample_window(&samples, now - SEVEN_DAYS_SECS, 42);
            let history_30d = downsample_window(&samples, now - THIRTY_DAYS_SECS, 45);

            // Evaluate smart alerts (only for non-hidden, connected, awake devices)
            if !pref.hidden && raw.connected && !raw.asleep {
                let eff_thresh = if pref.alert_threshold < 0 {
                    prefs_snap.default_threshold
                } else {
                    pref.alert_threshold as u8
                };
                let tracker = alerts_map.entry(raw.key.clone()).or_default();
                if let Some(alert) = evaluate_alert(
                    tracker,
                    &display_name,
                    raw.percent,
                    raw.charging,
                    full,
                    eff_thresh,
                    prefs_snap.warn_10_5,
                    prefs_snap.notify_full,
                ) {
                    fired_alerts.push(alert);
                }
            }

            built.push(WirelessDeviceBattery {
                key: raw.key,
                name: display_name,
                raw_name: compact,
                kind: raw.kind,
                via: raw.via,
                brand: brand.to_string(),
                brand_color: brand_color.to_string(),
                percent: raw.percent,
                charging: raw.charging,
                full,
                asleep: raw.asleep,
                connected: raw.connected,
                detail: raw.detail,
                millivolts: raw.millivolts,
                health_percent: raw.health_percent,
                drain_per_hour,
                est_hours_left,
                est_full_hours,
                badge: String::new(),
                hidden: pref.hidden,
                alert_threshold: pref.alert_threshold,
                history_24h,
                history_7d,
                history_30d,
                charge_sessions: sessions.into_iter().rev().take(10).collect(),
            });
        }

        if history_dirty {
            save_history(&hist);
        }
        drop(hist);
        drop(alerts_map);

        assign_disambiguation_badges(&mut built);
        *self.last_snapshot.lock().unwrap() = (built.clone(), backend.clone());
        (built, backend, fired_alerts)
    }
}

fn data_dir() -> PathBuf {
    let base = std::env::var("LOCALAPPDATA")
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("."));
    base.join("OneControll")
}

fn load_prefs() -> WirelessPrefsStore {
    let path = data_dir().join("wireless_prefs.json");
    std::fs::read_to_string(path)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn save_prefs(store: &WirelessPrefsStore) {
    let dir = data_dir();
    let _ = std::fs::create_dir_all(&dir);
    if let Ok(json) = serde_json::to_string_pretty(store) {
        let _ = std::fs::write(dir.join("wireless_prefs.json"), json);
    }
}

fn load_history() -> HistoryStore {
    let path = data_dir().join("battery_history.json");
    std::fs::read_to_string(path)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn save_history(store: &HistoryStore) {
    let dir = data_dir();
    let _ = std::fs::create_dir_all(&dir);
    if let Ok(json) = serde_json::to_string(store) {
        let _ = std::fs::write(dir.join("battery_history.json"), json);
    }
}

fn record_sample(
    hist: &mut HistoryStore,
    key: &str,
    now: i64,
    pct: u8,
    charging: bool,
) -> bool {
    let list = hist.samples.entry(key.to_string()).or_default();
    let cutoff = now - THIRTY_DAYS_SECS;
    if list.first().is_some_and(|s| s.ts < cutoff) {
        list.retain(|s| s.ts >= cutoff);
    }
    let should_add = match list.last() {
        None => true,
        Some(last) => {
            let elapsed = now - last.ts;
            let charge_changed = last.charging != charging && elapsed >= 60;
            let pct_shifted = last.pct.abs_diff(pct) >= 2 && elapsed >= 300;
            let periodic = elapsed >= 1800; // 30 min
            charge_changed || pct_shifted || periodic
        }
    };
    if should_add {
        list.push(BatterySamplePoint { ts: now, pct, charging });
        if list.len() > 2000 {
            let drain = list.len() - 2000;
            list.drain(0..drain);
        }
        true
    } else {
        false
    }
}

fn update_charge_session(
    hist: &mut HistoryStore,
    key: &str,
    now: i64,
    pct: u8,
    charging: bool,
) -> bool {
    if charging {
        let entry = hist
            .active_charges
            .entry(key.to_string())
            .or_insert_with(|| ActiveCharge {
                start_ts: now,
                start_pct: pct,
                last_pct: pct,
            });
        if pct > entry.last_pct {
            entry.last_pct = pct;
        }
        false
    } else if let Some(active) = hist.active_charges.remove(key) {
        let dur_min = ((now - active.start_ts).max(0) / 60) as u32;
        if dur_min >= 2 || active.last_pct > active.start_pct {
            let sessions = hist.sessions.entry(key.to_string()).or_default();
            sessions.push(ChargeSessionRecord {
                start_ts: active.start_ts,
                end_ts: now,
                start_pct: active.start_pct,
                end_pct: active.last_pct.max(pct),
                duration_min: dur_min.max(1),
                completed: active.last_pct >= 98 || pct >= 98,
            });
            if sessions.len() > 30 {
                let drain = sessions.len() - 30;
                sessions.drain(0..drain);
            }
            return true;
        }
        false
    } else {
        false
    }
}

fn downsample_window(
    samples: &[BatterySamplePoint],
    since_ts: i64,
    max_points: usize,
) -> Vec<BatterySamplePoint> {
    let filtered: Vec<BatterySamplePoint> = samples
        .iter()
        .filter(|s| s.ts >= since_ts)
        .cloned()
        .collect();
    if filtered.len() <= max_points || max_points < 2 {
        return filtered;
    }
    let step = (filtered.len() - 1) as f64 / (max_points - 1) as f64;
    let mut out = Vec::with_capacity(max_points);
    for i in 0..max_points {
        let idx = ((i as f64) * step).round() as usize;
        out.push(filtered[idx.min(filtered.len() - 1)].clone());
    }
    out
}

pub fn compute_drain_and_runtime(
    samples: &[BatterySamplePoint],
    current_pct: u8,
    charging: bool,
    now: i64,
) -> (Option<f32>, Option<f32>, Option<f32>) {
    if charging || samples.len() < 2 {
        return (None, None, None);
    }
    // Walk backward to find the latest continuous non-charging discharge segment
    let mut seg: Vec<&BatterySamplePoint> = Vec::new();
    for s in samples.iter().rev() {
        if s.charging {
            break;
        }
        if now - s.ts > SEVEN_DAYS_SECS {
            break;
        }
        if let Some(prev_newer) = seg.last() {
            // If battery jumped up by >4%, that was a charge we didn't catch
            if prev_newer.pct > s.pct.saturating_add(4) {
                break;
            }
        }
        seg.push(s);
    }
    if seg.len() < 2 {
        return (None, None, None);
    }
    let oldest = seg.last().unwrap();
    let newest = seg.first().unwrap();
    let hours = (newest.ts - oldest.ts) as f32 / 3600.0;
    let drop = oldest.pct.saturating_sub(newest.pct);
    if hours < 0.25 || drop < 2 {
        return (None, None, None);
    }
    let drain_per_hr = (drop as f32) / hours;
    if drain_per_hr <= 0.01 || drain_per_hr > 80.0 {
        return (None, None, None);
    }
    let est_left = (current_pct as f32) / drain_per_hr;
    let est_full = 100.0 / drain_per_hr;
    (
        Some((drain_per_hr * 10.0).round() / 10.0),
        Some((est_left * 10.0).round() / 10.0),
        Some((est_full * 10.0).round() / 10.0),
    )
}

fn evaluate_alert(
    tracker: &mut AlertTracker,
    name: &str,
    pct: u8,
    charging: bool,
    full: bool,
    threshold: u8,
    warn_10_5: bool,
    notify_full: bool,
) -> Option<(String, String)> {
    // First observation: initialize full state so already-full devices don't spam on startup
    if !tracker.initialized {
        tracker.initialized = true;
        if full {
            tracker.warned_full = true;
        }
    }

    if charging {
        tracker.warned_main = false;
        tracker.warned_10 = false;
        tracker.warned_5 = false;
        if notify_full && full && !tracker.warned_full {
            tracker.warned_full = true;
            return Some((
                format!("{} fully charged", name),
                format!("{} reached 100% — you can unplug it.", name),
            ));
        }
        return None;
    }

    tracker.warned_full = false;
    if threshold == 0 {
        return None;
    }

    // Re-arm once battery climbs 10% above threshold
    if pct >= threshold.saturating_add(10) {
        tracker.warned_main = false;
        tracker.warned_10 = false;
        tracker.warned_5 = false;
        return None;
    }

    if warn_10_5 && pct <= 5 && !tracker.warned_5 {
        tracker.warned_5 = true;
        tracker.warned_10 = true;
        tracker.warned_main = true;
        return Some((
            format!("{} critical ({}%)", name, pct),
            format!("{} is almost empty — plug in now.", name),
        ));
    }
    if warn_10_5 && threshold > 10 && pct <= 10 && !tracker.warned_10 {
        tracker.warned_10 = true;
        tracker.warned_main = true;
        return Some((
            format!("{} very low ({}%)", name, pct),
            format!("{} dropped to {}%.", name, pct),
        ));
    }
    if pct <= threshold && !tracker.warned_main {
        tracker.warned_main = true;
        return Some((
            format!("{} low battery ({}%)", name, pct),
            format!("{} is below your {}% alert threshold.", name, threshold),
        ));
    }
    None
}

fn assign_disambiguation_badges(devices: &mut [WirelessDeviceBattery]) {
    let mut counts: HashMap<String, usize> = HashMap::new();
    for d in devices.iter().filter(|d| !d.hidden) {
        *counts.entry(d.kind.clone()).or_insert(0) += 1;
    }
    let mut used_per_kind: HashMap<String, HashSet<String>> = HashMap::new();
    let mut seq_per_kind: HashMap<String, usize> = HashMap::new();
    for d in devices.iter_mut() {
        if d.hidden || counts.get(&d.kind).copied().unwrap_or(0) < 2 {
            d.badge.clear();
            continue;
        }
        let used = used_per_kind.entry(d.kind.clone()).or_default();
        let candidate = extract_short_badge(&d.name);
        if !candidate.is_empty() && used.insert(candidate.clone()) {
            d.badge = candidate;
        } else {
            let n = seq_per_kind.entry(d.kind.clone()).or_insert(0);
            *n += 1;
            d.badge = format!("#{}", *n);
        }
    }
}

fn extract_short_badge(name: &str) -> String {
    let skip = ["logitech", "razer", "steelseries", "corsair", "hyperx", "apple", "samsung", "wireless", "gaming"];
    for token in name.split_whitespace() {
        let clean: String = token.chars().filter(|c| c.is_ascii_alphanumeric()).collect();
        if clean.is_empty() {
            continue;
        }
        if skip.contains(&clean.to_lowercase().as_str()) {
            continue;
        }
        return clean.chars().take(3).collect::<String>().to_uppercase();
    }
    name.chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .take(3)
        .collect::<String>()
        .to_uppercase()
}

pub fn detect_brand(key: &str, raw_name: &str) -> (&'static str, &'static str) {
    let k = key.to_lowercase();
    let n = raw_name.to_lowercase();
    if k.starts_with("razer:") || k.starts_with("blackshark:") || k.starts_with("barracuda:") || n.contains("razer") {
        ("Razer", "#44D62C")
    } else if k.starts_with("logi:") || k.starts_with("g435:") || n.contains("logitech") || n.starts_with("logi ") || n.starts_with("mx ") || n.starts_with("pebble") {
        ("Logitech", "#00B8FC")
    } else if k.starts_with("steelseries:") || n.contains("steelseries") || n.contains("arctis") || n.contains("aerox") || n.starts_with("rival ") {
        ("SteelSeries", "#FF5200")
    } else if k.starts_with("corsair:") || n.contains("corsair") {
        ("Corsair", "#F5E41A")
    } else if k.starts_with("hyperx:") || n.contains("hyperx") || n.contains("pulsefire") {
        ("HyperX", "#E8233F")
    } else if k.starts_with("rog:") || n.contains(" rog") || n.starts_with("rog ") {
        ("ROG", "#FF2E4D")
    } else if k.starts_with("zowie:") || n.contains("zowie") {
        ("ZOWIE", "#F03C32")
    } else if k.starts_with("ps:") || k.starts_with("inzone:") || n.contains("dualsense") || n.contains("dualshock") || n.contains("playstation") || n.contains("inzone") {
        ("PlayStation", "#1F8BFF")
    } else if k.starts_with("xbox:") || k.starts_with("xinput:") || n.contains("xbox") {
        ("Xbox", "#22A822")
    } else if k.starts_with("galaxybuds:") || n.contains("galaxy ") || n.contains("samsung") {
        ("Samsung", "#5B7BFF")
    } else if k.starts_with("airpods:") || n.contains("airpods") || n.contains("apple") || n.starts_with("magic ") {
        ("Apple", "#C7C7CC")
    } else if k.starts_with("jabra:") || n.contains("jabra") {
        ("Jabra", "#FFC800")
    } else if k.starts_with("jbl:") || n.contains("jbl") {
        ("JBL", "#FF3D00")
    } else if k.starts_with("coolermaster:") || n.contains("cooler master") {
        ("Cooler Master", "#9D6BFF")
    } else if k.starts_with("steam:") || n.contains("steam") {
        ("Steam", "#1A9FFF")
    } else if k.starts_with("8bitdo:") || n.contains("8bitdo") {
        ("8BitDo", "#D650DC")
    } else if k.starts_with("redragon:") || n.contains("redragon") {
        ("Redragon", "#E60012")
    } else {
        ("", "")
    }
}

fn find_batteryhub_exe() -> Option<PathBuf> {
    let mut candidates = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            candidates.push(dir.join("BatteryHub.exe"));
        }
    }
    candidates.push(PathBuf::from("target\\release\\BatteryHub.exe"));
    candidates.push(PathBuf::from("target\\debug\\BatteryHub.exe"));
    candidates.push(PathBuf::from(
        r"J:\Antigravity\New folder\Wireless-Device-Battery-Monitor-1.1.4\BatteryHub.exe",
    ));
    candidates.into_iter().find(|p| p.is_file())
}

fn map_bh_kind(k: &str, raw_name: &str) -> String {
    match k.to_lowercase().as_str() {
        "headset" => "audio".into(),
        "mouse" => "mouse".into(),
        "keyboard" => "keyboard".into(),
        "gamepad" => "controller".into(),
        "phone" => "phone".into(),
        _ => classify_device_kind(raw_name).into(),
    }
}

fn compact_via(via: &str) -> String {
    let l = via.to_lowercase();
    if l.contains("bluetooth") || l.contains("ble") || l == "bt" {
        "BT".into()
    } else if l.contains("2.4") || l.contains("dongle") || l.contains("receiver") || l.contains("lightspeed") || l.contains("slipstream") || l.contains("nearlink") {
        "2.4G".into()
    } else if l.contains("usb") || l.contains("cable") || l.contains("wired") {
        "USB".into()
    } else if via.trim().is_empty() {
        "Wireless".into()
    } else {
        via.trim().chars().take(10).collect()
    }
}

fn query_batteryhub() -> Option<(Vec<RawDevice>, String)> {
    // 1. Check fresh status.json if BatteryHub tray app is already running (< 120s old)
    if let Ok(local) = std::env::var("LOCALAPPDATA") {
        let status_path = PathBuf::from(local).join("WirelessBattery").join("status.json");
        if let Ok(meta) = std::fs::metadata(&status_path) {
            if let Ok(modified) = meta.modified() {
                if modified.elapsed().map(|d| d.as_secs() < 120).unwrap_or(false) {
                    if let Ok(text) = std::fs::read_to_string(&status_path) {
                        if let Ok(parsed) = serde_json::from_str::<BatteryHubStatusFile>(&text) {
                            let list = convert_bh_items(parsed.devices);
                            return Some((list, "BatteryHub Live".into()));
                        }
                    }
                }
            }
        }
    }

    // 2. Invoke bundled BatteryHub.exe --json silently
    let exe = find_batteryhub_exe()?;
    let out = Command::new(exe)
        .arg("--json")
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    let trimmed = text.trim();
    if !trimmed.starts_with('[') {
        return None;
    }
    let items: Vec<BatteryHubJsonItem> = serde_json::from_str(trimmed).ok()?;
    Some((convert_bh_items(items), "BatteryHub (100+ drivers)".into()))
}

fn convert_bh_items(items: Vec<BatteryHubJsonItem>) -> Vec<RawDevice> {
    items
        .into_iter()
        .filter(|i| i.percent >= 0 && i.percent <= 100 && !i.name.trim().is_empty())
        .map(|i| {
            let key = if i.key.trim().is_empty() {
                format!("bh:{}", i.name.trim().to_lowercase())
            } else {
                i.key
            };
            let kind = map_bh_kind(&i.kind, &i.name);
            let via = compact_via(&i.via);
            RawDevice {
                key,
                raw_name: i.name.trim().to_string(),
                kind,
                via,
                percent: i.percent as u8,
                charging: i.charging,
                asleep: i.asleep,
                connected: i.connected,
                detail: i.detail.trim().to_string(),
                millivolts: i.millivolts,
                health_percent: None,
            }
        })
        .collect()
}

#[repr(C)]
struct SystemPowerStatus {
    ac_line_status: u8,
    battery_flag: u8,
    battery_life_percent: u8,
    system_status_flag: u8,
    battery_life_time: u32,
    battery_full_life_time: u32,
}

#[link(name = "kernel32")]
unsafe extern "system" {
    fn GetSystemPowerStatus(lp_system_power_status: *mut SystemPowerStatus) -> i32;
}

fn query_laptop_battery() -> Option<RawDevice> {
    let mut status = SystemPowerStatus {
        ac_line_status: 255,
        battery_flag: 255,
        battery_life_percent: 255,
        system_status_flag: 0,
        battery_life_time: u32::MAX,
        battery_full_life_time: u32::MAX,
    };
    let ok = unsafe { GetSystemPowerStatus(&mut status) };
    if ok == 0 || (status.battery_flag & 128) != 0 || status.battery_life_percent > 100 {
        return None;
    }
    let charging = status.ac_line_status == 1 || (status.battery_flag & 8) != 0;
    Some(RawDevice {
        key: "sys:laptop".into(),
        raw_name: "Laptop".into(),
        kind: "laptop".into(),
        via: "Internal".into(),
        percent: status.battery_life_percent,
        charging,
        asleep: false,
        connected: true,
        detail: String::new(),
        millivolts: 0,
        health_percent: None,
    })
}

fn query_laptop_battery_health() -> Option<u8> {
    let ps = r#"
$ErrorActionPreference = 'SilentlyContinue'
$s = Get-CimInstance -Namespace root\wmi -ClassName BatteryStaticData | Select-Object -First 1
$f = Get-CimInstance -Namespace root\wmi -ClassName BatteryFullChargedCapacity | Select-Object -First 1
if ($s -and $f -and $s.DesignedCapacity -gt 0 -and $f.FullChargedCapacity -gt 0) {
    [math]::Min(100, [math]::Round(($f.FullChargedCapacity / $s.DesignedCapacity) * 100))
}
"#;
    let out = Command::new("powershell")
        .args(["-NoProfile", "-Command", ps])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    String::from_utf8_lossy(&out.stdout)
        .trim()
        .parse::<u8>()
        .ok()
        .filter(|v| *v > 0 && *v <= 100)
}

fn query_bt_pnp_batteries() -> Vec<RawDevice> {
    let mut devices = Vec::new();
    let ps = r#"
$ErrorActionPreference = 'SilentlyContinue'
$key = '{104EA319-6EE2-4701-BD47-8DDBF425BBE5} 2'
$seen = @{}
$devs = Get-PnpDevice -Class Bluetooth,HIDClass,Media -Status OK
foreach ($d in $devs) {
    $p = Get-PnpDeviceProperty -InstanceId $d.InstanceId -KeyName $key
    if ($p -and $null -ne $p.Data) {
        $pct = [int]$p.Data
        if ($pct -ge 0 -and $pct -le 100) {
            $name = if ($d.FriendlyName) { $d.FriendlyName } else { $d.Name }
            if ($name -and -not $seen.ContainsKey($name)) {
                $seen[$name] = $true
                Write-Output "$pct|$name"
            }
        }
    }
}
"#;
    if let Ok(out) = Command::new("powershell")
        .args(["-NoProfile", "-Command", ps])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
    {
        if out.status.success() {
            let text = String::from_utf8_lossy(&out.stdout);
            for line in text.lines() {
                let Some((pct_str, raw_name)) = line.split_once('|') else {
                    continue;
                };
                let Ok(pct) = pct_str.trim().parse::<u8>() else {
                    continue;
                };
                let raw = raw_name.trim();
                if raw.is_empty() || pct > 100 {
                    continue;
                }
                let compact = compact_device_name(raw);
                devices.push(RawDevice {
                    key: format!("bt:{}", compact.to_lowercase()),
                    raw_name: raw.to_string(),
                    kind: classify_device_kind(raw).to_string(),
                    via: "BT".into(),
                    percent: pct,
                    charging: false,
                    asleep: false,
                    connected: true,
                    detail: String::new(),
                    millivolts: 0,
                    health_percent: None,
                });
            }
        }
    }
    devices
}

pub fn classify_device_kind(raw: &str) -> &'static str {
    let l = raw.to_lowercase();
    if l.contains("mouse")
        || l.contains("mx master")
        || l.contains("mx anywhere")
        || l.contains("trackpad")
        || l.contains("deathadder")
        || l.contains("viper")
        || l.contains("g pro")
        || l.contains("superlight")
    {
        "mouse"
    } else if l.contains("keyboard")
        || l.contains("keychron")
        || l.contains("mx keys")
        || l.contains("nuphy")
        || l.contains("hhkb")
    {
        "keyboard"
    } else if l.contains("xbox")
        || l.contains("dualsense")
        || l.contains("dualshock")
        || l.contains("controller")
        || l.contains("gamepad")
        || l.contains("8bitdo")
        || l.contains("joy-con")
    {
        "controller"
    } else if l.contains("airpods")
        || l.contains("buds")
        || l.contains("headphone")
        || l.contains("headset")
        || l.contains("earphone")
        || l.contains("audio")
        || l.contains("stereo")
        || l.contains("hands-free")
        || l.contains("xm3")
        || l.contains("xm4")
        || l.contains("xm5")
        || l.contains("bose")
        || l.contains("jbl")
        || l.contains("beats")
        || l.contains("sony")
        || l.contains("speaker")
    {
        "audio"
    } else if l.contains("pen") || l.contains("stylus") || l.contains("pencil") {
        "pen"
    } else {
        "device"
    }
}

pub fn compact_device_name(raw: &str) -> String {
    let mut s = raw.trim().to_string();
    let strip_phrases = [
        "Hands-Free AG Audio",
        "Hands-Free Audio",
        "Hands-Free",
        "Avrcp Transport",
        "Bluetooth LE Device",
        "Bluetooth LE",
        "Bluetooth Device",
        "Bluetooth",
        "HID-compliant",
        "Wireless Controller",
        "Wireless Mouse",
        "Wireless Keyboard",
        "Wireless Headset",
        "Wireless",
        "Stereo",
        "GATT",
        "Headset",
        "Audio",
        "Device",
    ];
    for phrase in strip_phrases {
        loop {
            let lower = s.to_lowercase();
            let target = phrase.to_lowercase();
            if let Some(idx) = lower.find(&target) {
                s.replace_range(idx..idx + phrase.len(), " ");
            } else {
                break;
            }
        }
    }
    let cleaned: String = s
        .replace("()", " ")
        .replace("[]", " ")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .trim_matches(|c: char| c == '-' || c == '_' || c == ':' || c == '/' || c == '(' || c == ')')
        .trim()
        .to_string();

    let final_name = if cleaned.is_empty() {
        raw.trim().to_string()
    } else {
        cleaned
    };

    if final_name.chars().count() > 22 {
        let mut out: String = final_name.chars().take(21).collect();
        out = out.trim_end().to_string();
        out.push('…');
        out
    } else {
        final_name
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_brand_and_compact_name() {
        assert_eq!(compact_device_name("AirPods Pro Hands-Free AG Audio"), "AirPods Pro");
        assert_eq!(detect_brand("airpods:1", "AirPods Pro"), ("Apple", "#C7C7CC"));
        assert_eq!(detect_brand("logi:123", "MX Master 3S"), ("Logitech", "#00B8FC"));
        assert_eq!(detect_brand("razer:1", "Razer Viper V3 Pro"), ("Razer", "#44D62C"));
    }

    #[test]
    fn test_drain_and_alert_hysteresis() {
        let now = 1_700_000_000;
        let samples = vec![
            BatterySamplePoint { ts: now - 7200, pct: 80, charging: false },
            BatterySamplePoint { ts: now - 3600, pct: 75, charging: false },
            BatterySamplePoint { ts: now, pct: 70, charging: false },
        ];
        let (drain, left, full) = compute_drain_and_runtime(&samples, 70, false, now);
        assert_eq!(drain, Some(5.0));
        assert_eq!(left, Some(14.0));
        assert_eq!(full, Some(20.0));

        let mut tr = AlertTracker::default();
        // Low alert fires once at 20%
        assert!(evaluate_alert(&mut tr, "Mouse", 20, false, false, 20, true, true).is_some());
        // Doesn't re-fire at 18%
        assert!(evaluate_alert(&mut tr, "Mouse", 18, false, false, 20, true, true).is_none());
        // Follow-up at 10% fires once
        assert!(evaluate_alert(&mut tr, "Mouse", 10, false, false, 20, true, true).is_some());
        assert!(evaluate_alert(&mut tr, "Mouse", 9, false, false, 20, true, true).is_none());
        // Charging resets and full alert fires at 100%
        assert!(evaluate_alert(&mut tr, "Mouse", 50, true, false, 20, true, true).is_none());
        assert!(evaluate_alert(&mut tr, "Mouse", 100, true, true, 20, true, true).is_some());
        assert!(evaluate_alert(&mut tr, "Mouse", 100, true, true, 20, true, true).is_none());
    }
}
