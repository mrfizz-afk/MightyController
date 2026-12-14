//! Auto-Syncing AI Credits & Token Tracker Engine.
//!
//! Supports every major tracking mode:
//! - Direct Balance/Usage APIs: `openrouter`, `deepseek`, `elevenlabs`, `openai_admin`, `anthropic_admin`
//! - Generic JSON REST endpoint: `custom_json` (dot-path extraction)
//! - Local CLI / JSON file reader: `local_cmd` (for local agent logs / CLI tools)
//! - Local Webhook Push: `webhook` (updated via `POST /api/ai-trackers` from browser userscripts / scripts)

use crate::ai_quotas::{build_loopback_tls_client, discover_all_auto_quotas, poll_explicit_provider, AutoQuotaState};
use crate::config::AiTrackerConfig;
use crate::protocol::AiTrackerSnapshot;
use chrono::{Datelike, Local, TimeZone, Utc};
use serde::Deserialize;
use serde_json::Value;
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::sync::{watch, Notify};

#[derive(Debug, Clone, Deserialize)]
pub struct WebhookTrackerUpdate {
    pub id: String,
    pub name: Option<String>,
    pub remaining: f32,
    pub total: f32,
    pub unit: Option<String>,
    pub source_label: Option<String>,
}

pub struct AiTrackerManager {
    pub configs: Arc<Mutex<Vec<AiTrackerConfig>>>,
    snapshots: Arc<Mutex<HashMap<String, AiTrackerSnapshot>>>,
    auto_state: Arc<AutoQuotaState>,
    pub tx: watch::Sender<Vec<AiTrackerSnapshot>>,
    pub rx: watch::Receiver<Vec<AiTrackerSnapshot>>,
    refresh_notify: Arc<Notify>,
}

impl AiTrackerManager {
    pub fn new(initial_configs: Vec<AiTrackerConfig>) -> Self {
        let (tx, rx) = watch::channel(Vec::new());
        Self {
            configs: Arc::new(Mutex::new(initial_configs)),
            snapshots: Arc::new(Mutex::new(HashMap::new())),
            auto_state: Arc::new(AutoQuotaState::default()),
            tx,
            rx,
            refresh_notify: Arc::new(Notify::new()),
        }
    }

    pub fn current_snapshots(&self) -> Vec<AiTrackerSnapshot> {
        let cfgs = self.configs.lock().unwrap().clone();
        let map = self.snapshots.lock().unwrap();
        let mut out = Vec::new();
        for cfg in &cfgs {
            if let Some(snap) = map.get(&cfg.id) {
                out.push(snap.clone());
            } else {
                out.push(AiTrackerSnapshot {
                    id: cfg.id.clone(),
                    name: cfg.name.clone(),
                    provider: cfg.provider.clone(),
                    remaining: 0.0,
                    total: cfg.total_budget.max(1.0),
                    unit: cfg.unit.clone(),
                    live: cfg.provider != "webhook",
                    updated_at_ms: 0,
                    status: if cfg.provider == "webhook" {
                        "Waiting for POST /api/ai-trackers".into()
                    } else {
                        "Pending sync...".into()
                    },
                    error: None,
                });
            }
        }
        // Also include any ad-hoc webhook or auto-discovered trackers, sorted stably by id
        let mut extra: Vec<AiTrackerSnapshot> = map
            .iter()
            .filter(|(id, _)| !cfgs.iter().any(|c| &c.id == *id))
            .map(|(_, snap)| snap.clone())
            .collect();
        extra.sort_by(|a, b| a.id.cmp(&b.id));
        out.extend(extra);
        out
    }

    fn publish(&self) {
        let list = self.current_snapshots();
        let _ = self.tx.send(list);
    }

    pub fn trigger_refresh(&self) {
        self.auto_state.reset_manual_refresh();
        self.refresh_notify.notify_one();
    }

    pub fn set_configs(&self, new_configs: Vec<AiTrackerConfig>) {
        *self.configs.lock().unwrap() = new_configs;
        self.publish();
        self.trigger_refresh();
    }

    pub fn apply_webhook_update(&self, update: WebhookTrackerUpdate) -> AiTrackerSnapshot {
        let now_ms = unix_now_ms();
        let total = update.total.max(1.0);
        let remaining = update.remaining.clamp(0.0, total);
        let snap = AiTrackerSnapshot {
            id: update.id.clone(),
            name: update.name.unwrap_or_else(|| update.id.clone()),
            provider: "webhook".into(),
            remaining,
            total,
            unit: update.unit.unwrap_or_else(|| "credits".into()),
            live: true,
            updated_at_ms: now_ms,
            status: update.source_label.unwrap_or_else(|| "Webhook".into()),
            error: None,
        };
        self.snapshots
            .lock()
            .unwrap()
            .insert(update.id, snap.clone());
        self.publish();
        snap
    }

    pub fn remove_snapshot(&self, id: &str) {
        self.snapshots.lock().unwrap().remove(id);
        self.publish();
    }

    pub fn spawn_poll_loop(self: &Arc<Self>) {
        let mgr = self.clone();
        tokio::spawn(async move {
            let client = reqwest::Client::builder()
                .timeout(Duration::from_secs(12))
                .user_agent("MightyControl/0.4.0")
                .build()
                .unwrap_or_else(|_| reqwest::Client::new());
            let loopback_client = build_loopback_tls_client();

            loop {
                mgr.poll_all_once(&client, &loopback_client).await;
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(60)) => {}
                    _ = mgr.refresh_notify.notified() => {}
                }
            }
        });
    }

    async fn poll_all_once(&self, client: &reqwest::Client, loopback_client: &reqwest::Client) {
        let cfgs = self.configs.lock().unwrap().clone();
        let mut changed = false;

        // 1. Poll user-configured trackers
        for cfg in cfgs {
            if !cfg.enabled || cfg.provider == "webhook" {
                continue;
            }
            let snap = poll_single(client, loopback_client, &self.auto_state, &cfg).await;
            self.snapshots.lock().unwrap().insert(cfg.id.clone(), snap);
            changed = true;
        }

        // 2. Zero-config auto-discovery (Antigravity, Claude, Codex, Command Code, WorkBuddy,
        //    Grok, Cline, Mistral Vibe, Ollama Cloud, Z.ai, MiniMax, CodexBar)
        let discovered = discover_all_auto_quotas(client, loopback_client, &self.auto_state).await;
        {
            let mut map = self.snapshots.lock().unwrap();
            let new_ids: std::collections::HashSet<String> =
                discovered.iter().map(|s| s.id.clone()).collect();
            let before = map.len();
            map.retain(|k, _| !k.starts_with("auto:") || new_ids.contains(k));
            if map.len() != before || !discovered.is_empty() {
                changed = true;
            }
            for snap in discovered {
                map.insert(snap.id.clone(), snap);
            }
        }

        if changed {
            self.publish();
        }
    }
}

fn unix_now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn json_dot_f32(val: &Value, path: &str) -> Option<f32> {
    let mut cur = val;
    for part in path.split('.') {
        if part.is_empty() {
            continue;
        }
        cur = if let Ok(idx) = part.parse::<usize>() {
            cur.get(idx)?
        } else {
            cur.get(part)?
        };
    }
    cur.as_f64()
        .map(|v| v as f32)
        .or_else(|| cur.as_str().and_then(|s| s.parse::<f32>().ok()))
}

async fn poll_single(
    client: &reqwest::Client,
    loopback_client: &reqwest::Client,
    auto_state: &AutoQuotaState,
    cfg: &AiTrackerConfig,
) -> AiTrackerSnapshot {
    let now_ms = unix_now_ms();
    let res: Result<(f32, f32, String, String), String> = match cfg.provider.as_str() {
        "openrouter" => poll_openrouter(client, cfg).await,
        "deepseek" => poll_deepseek(client, cfg).await,
        "elevenlabs" => poll_elevenlabs(client, cfg).await,
        "openai_admin" => poll_openai_admin(client, cfg).await,
        "anthropic_admin" => poll_anthropic_admin(client, cfg).await,
        "custom_json" => poll_custom_json(client, cfg).await,
        "local_cmd" => poll_local_cmd(cfg).await,
        "antigravity" | "claude" | "codex" | "commandcode" | "workbuddy" | "grok" | "cline"
        | "vibe" | "ollama" | "zai" | "minimax" | "codexbar" => {
            poll_explicit_provider(client, loopback_client, auto_state, &cfg.provider, &cfg.api_key)
                .await
        }
        other => Err(format!("Unknown provider '{}'", other)),
    };

    match res {
        Ok((remaining, total, unit, status)) => {
            let safe_total = total.max(1.0);
            AiTrackerSnapshot {
                id: cfg.id.clone(),
                name: cfg.name.clone(),
                provider: cfg.provider.clone(),
                remaining: remaining.clamp(0.0, safe_total),
                total: safe_total,
                unit,
                live: true,
                updated_at_ms: now_ms,
                status,
                error: None,
            }
        }
        Err(err) => AiTrackerSnapshot {
            id: cfg.id.clone(),
            name: cfg.name.clone(),
            provider: cfg.provider.clone(),
            remaining: 0.0,
            total: cfg.total_budget.max(1.0),
            unit: cfg.unit.clone(),
            live: false,
            updated_at_ms: now_ms,
            status: "Sync error".into(),
            error: Some(err),
        },
    }
}

async fn poll_openrouter(
    client: &reqwest::Client,
    cfg: &AiTrackerConfig,
) -> Result<(f32, f32, String, String), String> {
    let key = cfg.api_key.trim();
    if key.is_empty() {
        return Err("OpenRouter API key required".into());
    }
    // 1. Try /api/v1/credits (account credits)
    let resp = client
        .get("https://openrouter.ai/api/v1/credits")
        .bearer_auth(key)
        .send()
        .await
        .map_err(|e| format!("Network: {}", e))?;
    let credits_status = resp.status().as_u16();
    if resp.status().is_success() {
        if let Ok(json) = resp.json::<Value>().await {
            if let Some(total) = json_dot_f32(&json, "data.total_credits") {
                let used = json_dot_f32(&json, "data.total_usage").unwrap_or(0.0);
                let rem = (total - used).max(0.0);
                return Ok((
                    rem,
                    total.max(cfg.total_budget).max(1.0),
                    "$".into(),
                    "OpenRouter API".into(),
                ));
            }
        }
    }

    // 2. Fallback to /api/v1/auth/key (works with standard API keys, not just provisioning keys)
    let key_resp = client
        .get("https://openrouter.ai/api/v1/auth/key")
        .bearer_auth(key)
        .send()
        .await
        .map_err(|e| format!("Network: {}", e))?;
    if !key_resp.status().is_success() {
        return Err(format!(
            "HTTP {} (check OpenRouter API key)",
            key_resp.status().as_u16().max(credits_status)
        ));
    }
    let json: Value = key_resp.json().await.map_err(|e| e.to_string())?;
    let usage = json_dot_f32(&json, "data.usage").unwrap_or(0.0);
    if let Some(limit) = json_dot_f32(&json, "data.limit") {
        let rem = json_dot_f32(&json, "data.limit_remaining")
            .unwrap_or_else(|| (limit - usage).max(0.0));
        return Ok((rem, limit.max(1.0), "$".into(), "OpenRouter Key".into()));
    }
    let budget = cfg.total_budget.max(usage).max(1.0);
    let rem = (budget - usage).max(0.0);
    Ok((rem, budget, "$".into(), "OpenRouter Key".into()))
}

async fn poll_deepseek(
    client: &reqwest::Client,
    cfg: &AiTrackerConfig,
) -> Result<(f32, f32, String, String), String> {
    if cfg.api_key.trim().is_empty() {
        return Err("DeepSeek API key required".into());
    }
    let resp = client
        .get("https://api.deepseek.com/user/balance")
        .bearer_auth(cfg.api_key.trim())
        .send()
        .await
        .map_err(|e| format!("Network: {}", e))?;
    if !resp.status().is_success() {
        return Err(format!("HTTP {}", resp.status().as_u16()));
    }
    let json: Value = resp.json().await.map_err(|e| e.to_string())?;
    let bal = json_dot_f32(&json, "balance_infos.0.total_balance")
        .ok_or("Missing balance_infos[0].total_balance")?;
    let currency = json
        .pointer("/balance_infos/0/currency")
        .and_then(|v| v.as_str())
        .unwrap_or("USD")
        .to_string();
    let unit = if currency == "USD" { "$".into() } else { currency };
    let total = cfg.total_budget.max(bal).max(1.0);
    Ok((bal, total, unit, "DeepSeek API".into()))
}

async fn poll_elevenlabs(
    client: &reqwest::Client,
    cfg: &AiTrackerConfig,
) -> Result<(f32, f32, String, String), String> {
    if cfg.api_key.trim().is_empty() {
        return Err("ElevenLabs API key required".into());
    }
    let resp = client
        .get("https://api.elevenlabs.io/v1/user/subscription")
        .header("xi-api-key", cfg.api_key.trim())
        .send()
        .await
        .map_err(|e| format!("Network: {}", e))?;
    if !resp.status().is_success() {
        return Err(format!("HTTP {}", resp.status().as_u16()));
    }
    let json: Value = resp.json().await.map_err(|e| e.to_string())?;
    let used = json_dot_f32(&json, "character_count").unwrap_or(0.0);
    let limit = json_dot_f32(&json, "character_limit").ok_or("Missing character_limit")?;
    let rem = (limit - used).max(0.0);
    Ok((rem, limit.max(1.0), "chars".into(), "ElevenLabs API".into()))
}

async fn poll_openai_admin(
    client: &reqwest::Client,
    cfg: &AiTrackerConfig,
) -> Result<(f32, f32, String, String), String> {
    if cfg.api_key.trim().is_empty() {
        return Err("OpenAI Admin API key required".into());
    }
    let now = Utc::now();
    let month_start = Utc
        .with_ymd_and_hms(now.year(), now.month(), 1, 0, 0, 0)
        .single()
        .map(|d| d.timestamp())
        .unwrap_or(0);
    let url = format!(
        "https://api.openai.com/v1/organization/costs?start_time={}&limit=31",
        month_start
    );
    let resp = client
        .get(&url)
        .bearer_auth(cfg.api_key.trim())
        .send()
        .await
        .map_err(|e| format!("Network: {}", e))?;
    if !resp.status().is_success() {
        return Err(format!("HTTP {} (needs Admin key)", resp.status().as_u16()));
    }
    let json: Value = resp.json().await.map_err(|e| e.to_string())?;
    let mut spend = 0.0_f32;
    if let Some(buckets) = json.get("data").and_then(|v| v.as_array()) {
        for b in buckets {
            if let Some(results) = b.get("results").and_then(|v| v.as_array()) {
                for r in results {
                    if let Some(val) = json_dot_f32(r, "amount.value") {
                        spend += val;
                    }
                }
            }
        }
    }
    let budget = cfg.total_budget.max(1.0);
    let rem = (budget - spend).max(0.0);
    Ok((rem, budget, "$".into(), "OpenAI Monthly".into()))
}

async fn poll_anthropic_admin(
    client: &reqwest::Client,
    cfg: &AiTrackerConfig,
) -> Result<(f32, f32, String, String), String> {
    if cfg.api_key.trim().is_empty() {
        return Err("Anthropic Admin API key required".into());
    }
    let now = Utc::now();
    let start_iso = format!("{:04}-{:02}-01T00:00:00Z", now.year(), now.month());
    let url = format!(
        "https://api.anthropic.com/v1/organizations/cost_report?starting_at={}&limit=31",
        start_iso
    );
    let resp = client
        .get(&url)
        .header("x-api-key", cfg.api_key.trim())
        .header("anthropic-version", "2023-06-01")
        .send()
        .await
        .map_err(|e| format!("Network: {}", e))?;
    if !resp.status().is_success() {
        return Err(format!("HTTP {} (needs Admin key)", resp.status().as_u16()));
    }
    let json: Value = resp.json().await.map_err(|e| e.to_string())?;
    let mut spend = 0.0_f32;
    if let Some(buckets) = json.get("data").and_then(|v| v.as_array()) {
        for b in buckets {
            if let Some(results) = b.get("results").and_then(|v| v.as_array()) {
                for r in results {
                    if let Some(val) = json_dot_f32(r, "amount") {
                        // Anthropic cost_report amounts are in cents or decimal USD string
                        spend += val;
                    }
                }
            }
        }
    }
    let budget = cfg.total_budget.max(1.0);
    let rem = (budget - spend).max(0.0);
    Ok((rem, budget, "$".into(), "Anthropic Monthly".into()))
}

async fn poll_custom_json(
    client: &reqwest::Client,
    cfg: &AiTrackerConfig,
) -> Result<(f32, f32, String, String), String> {
    let url = cfg.endpoint_url.trim();
    if url.is_empty() {
        return Err("Endpoint URL required".into());
    }
    let mut req = client.get(url);
    if !cfg.api_key.trim().is_empty() {
        req = req.bearer_auth(cfg.api_key.trim());
    }
    let resp = req.send().await.map_err(|e| format!("Network: {}", e))?;
    if !resp.status().is_success() {
        return Err(format!("HTTP {}", resp.status().as_u16()));
    }
    let json: Value = resp.json().await.map_err(|e| e.to_string())?;
    let rem_path = if cfg.remaining_path.trim().is_empty() {
        "remaining"
    } else {
        cfg.remaining_path.trim()
    };
    let rem = json_dot_f32(&json, rem_path)
        .ok_or_else(|| format!("Path '{}' not found in JSON", rem_path))?;
    let total = if !cfg.total_path.trim().is_empty() {
        json_dot_f32(&json, cfg.total_path.trim()).unwrap_or(cfg.total_budget)
    } else {
        cfg.total_budget
    }
    .max(rem)
    .max(1.0);
    let unit = if cfg.unit.trim().is_empty() {
        "credits".into()
    } else {
        cfg.unit.clone()
    };
    Ok((rem, total, unit, "REST JSON".into()))
}

async fn poll_local_cmd(cfg: &AiTrackerConfig) -> Result<(f32, f32, String, String), String> {
    let target = cfg.endpoint_url.trim().to_string();
    if target.is_empty() {
        return Err("File path or command required".into());
    }
    let default_total = cfg.total_budget.max(1.0);
    let default_unit = if cfg.unit.trim().is_empty() {
        "credits".into()
    } else {
        cfg.unit.clone()
    };

    tokio::task::spawn_blocking(move || {
        // If `target` points to an existing local JSON file, read it directly; otherwise run it via cmd /C
        let raw_text = if std::path::Path::new(&target).is_file() {
            std::fs::read_to_string(&target).map_err(|e| format!("Read file: {}", e))?
        } else {
            #[cfg(windows)]
            let out = {
                use std::os::windows::process::CommandExt;
                std::process::Command::new("cmd")
                    .args(["/C", &target])
                    .creation_flags(0x0800_0000)
                    .output()
                    .map_err(|e| format!("Exec failed: {}", e))?
            };
            #[cfg(not(windows))]
            let out = std::process::Command::new("sh")
                .args(["-c", &target])
                .output()
                .map_err(|e| format!("Exec failed: {}", e))?;

            if !out.status.success() {
                return Err("Command exited with error".into());
            }
            String::from_utf8_lossy(&out.stdout).trim().to_string()
        };

        let json: Value = serde_json::from_str(&raw_text)
            .map_err(|_| "Output must be JSON: {\"remaining\": N, \"total\": M}".to_string())?;
        let rem = json_dot_f32(&json, "remaining").ok_or("Missing 'remaining' field")?;
        let total = json_dot_f32(&json, "total")
            .unwrap_or(default_total)
            .max(rem)
            .max(1.0);
        let unit = json
            .get("unit")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string())
            .unwrap_or(default_unit);
        let ts = Local::now().format("%H:%M").to_string();
        Ok((rem, total, unit, format!("Local · {}", ts)))
    })
    .await
    .map_err(|e| e.to_string())?
}
