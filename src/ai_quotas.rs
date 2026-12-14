//! Multi-provider AI Credit & Quota Discovery Engine (ported from PhoneBox).
//!
//! Combines:
//! 1. Purely local readers (zero outbound network):
//!    - Antigravity (loopback JSON-RPC `RetrieveUserQuotaSummary`/`GetUserStatus` + `agy -p /usage` fallback)
//!    - Codex (`~/.codex/sessions/**/rollout-*.jsonl` + `codex app-server` JSON-RPC)
//!    - Command Code (`%APPDATA%\Command Code\app-state.json`)
//!    - WorkBuddy (`~/.workbuddy/model-usage-transcripts.json`)
//! 2. Online API pollers (strictly read-only local CLI OAuth tokens / API keys, never refreshing tokens):
//!    - Claude (`~/.claude/.credentials.json` -> `https://api.anthropic.com/api/oauth/usage`)
//!    - Grok (`~/.grok/auth.json` -> `https://cli-chat-proxy.grok.com/v1/billing?format=credits`)
//!    - Cline (`~/.cline/data/settings/providers.json` -> `https://api.cline.bot/api/v1/users/{id}/balance`)
//!    - Mistral Vibe (`MISTRAL_API_KEY` / `~/.vibe/.env` / Windows Credential Manager -> `api.mistral.ai`)
//!    - Ollama Cloud (`OLLAMA_API_KEY` -> `https://ollama.com/api/balance`)
//!    - Z.ai GLM (`ZAI_API_KEY` -> `https://api.z.ai/api/monitor/usage/quota/limit`)
//!    - MiniMax (`MINIMAX_API_KEY` / `MINIMAX_CN_API_KEY` -> `/v1/token_plan/remains`)
//! 3. External CLI aggregator:
//!    - `codexbar usage --json` (30+ providers: Cursor, Copilot, Gemini, Windsurf, DeepSeek, Kimi, etc.)

use crate::protocol::AiTrackerSnapshot;
use chrono::{DateTime, Local, Utc};
use serde_json::Value;
use std::collections::HashSet;
use std::fs::File;
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::Mutex;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// Cached backoff & rate-limit state across poll cycles so we never hammer
/// rate-limited endpoints (especially Anthropic's `/api/oauth/usage`) or
/// re-invoke an unsigned `agy` CLI repeatedly.
#[derive(Default)]
pub struct AutoQuotaState {
    inner: Mutex<AutoQuotaInner>,
}

#[derive(Default)]
struct AutoQuotaInner {
    claude_next_at_ms: u64,
    claude_failures: u32,
    claude_cached: Vec<AiTrackerSnapshot>,
    codexbar_next_at_ms: u64,
    codexbar_cached: Vec<AiTrackerSnapshot>,
    antigravity_cli_failed_at_ms: u64,
    codex_live_next_at_ms: u64,
    codex_live_cached: Vec<AiTrackerSnapshot>,
    grok_next_at_ms: u64,
    grok_cached: Vec<AiTrackerSnapshot>,
    cline_next_at_ms: u64,
    cline_cached: Vec<AiTrackerSnapshot>,
    vibe_next_at_ms: u64,
    vibe_cached: Vec<AiTrackerSnapshot>,
    ollama_next_at_ms: u64,
    ollama_cached: Vec<AiTrackerSnapshot>,
    zai_next_at_ms: u64,
    zai_cached: Vec<AiTrackerSnapshot>,
    minimax_next_at_ms: u64,
    minimax_cached: Vec<AiTrackerSnapshot>,
}

impl AutoQuotaState {
    pub fn reset_manual_refresh(&self) {
        let mut g = self.inner.lock().unwrap();
        let now = unix_now_ms();
        g.codexbar_next_at_ms = 0;
        g.codex_live_next_at_ms = 0;
        g.grok_next_at_ms = 0;
        g.cline_next_at_ms = 0;
        g.vibe_next_at_ms = 0;
        g.ollama_next_at_ms = 0;
        g.zai_next_at_ms = 0;
        g.minimax_next_at_ms = 0;
        // Allow retrying failed agy CLI after 60s cooldown on manual refresh
        if g.antigravity_cli_failed_at_ms > 0
            && now.saturating_sub(g.antigravity_cli_failed_at_ms) >= 60_000
        {
            g.antigravity_cli_failed_at_ms = 0;
        }
    }
}

pub fn build_loopback_tls_client() -> reqwest::Client {
    reqwest::Client::builder()
        .timeout(Duration::from_secs(2))
        .connect_timeout(Duration::from_secs(1))
        .no_proxy()
        .danger_accept_invalid_certs(true)
        .build()
        .unwrap_or_else(|_| reqwest::Client::new())
}

/// Runs all zero-config local + online + CodexBar quota readers concurrently
/// and returns normalized `AiTrackerSnapshot` items ready for the phone Stats screen.
pub async fn discover_all_auto_quotas(
    client: &reqwest::Client,
    loopback_client: &reqwest::Client,
    state: &AutoQuotaState,
) -> Vec<AiTrackerSnapshot> {
    let now = unix_now_ms();

    let (
        agy_snaps,
        claude_snaps,
        codex_snaps,
        cc_snaps,
        wb_snaps,
        grok_snaps,
        cline_snaps,
        vibe_snaps,
        ollama_snaps,
        zai_snaps,
        mm_snaps,
        cb_snaps,
    ) = tokio::join!(
        poll_antigravity(loopback_client, state, now),
        poll_claude(client, state, now),
        poll_codex(state, now),
        async {
            tokio::task::spawn_blocking(move || read_command_code_local(now))
                .await
                .unwrap_or_default()
        },
        async {
            tokio::task::spawn_blocking(move || read_workbuddy_local(now))
                .await
                .unwrap_or_default()
        },
        poll_grok(client, state, now),
        poll_cline(client, state, now),
        poll_vibe(client, state, now),
        poll_ollama(client, state, now, None),
        poll_zai(client, state, now, None),
        poll_minimax(client, state, now, None),
        poll_codexbar(state, now),
    );

    let mut out: Vec<AiTrackerSnapshot> = Vec::new();
    let mut covered_providers: HashSet<String> = HashSet::new();

    for (prov, snaps) in [
        ("antigravity", agy_snaps),
        ("claude", claude_snaps),
        ("codex", codex_snaps),
        ("commandcode", cc_snaps),
        ("workbuddy", wb_snaps),
        ("grok", grok_snaps),
        ("cline", cline_snaps),
        ("vibe", vibe_snaps),
        ("ollama", ollama_snaps),
        ("zai", zai_snaps),
        ("minimax", mm_snaps),
    ] {
        if !snaps.is_empty() {
            covered_providers.insert(prov.into());
            out.extend(snaps);
        }
    }

    for snap in cb_snaps {
        if !covered_providers.contains(&snap.provider) {
            out.push(snap);
        }
    }

    out
}

/// Public helper for explicitly configured tracker entries in `config.json`
/// (e.g. when the user enters an API key for `ollama`, `zai`, `minimax`, `vibe`, etc.).
pub async fn poll_explicit_provider(
    client: &reqwest::Client,
    loopback_client: &reqwest::Client,
    state: &AutoQuotaState,
    provider: &str,
    api_key: &str,
) -> Result<(f32, f32, String, String), String> {
    let now = unix_now_ms();
    let key_opt = if api_key.trim().is_empty() {
        None
    } else {
        Some(api_key.trim())
    };
    let snaps = match provider {
        "antigravity" => poll_antigravity(loopback_client, state, now).await,
        "claude" => poll_claude(client, state, now).await,
        "codex" => poll_codex(state, now).await,
        "commandcode" => tokio::task::spawn_blocking(move || read_command_code_local(now))
            .await
            .unwrap_or_default(),
        "workbuddy" => tokio::task::spawn_blocking(move || read_workbuddy_local(now))
            .await
            .unwrap_or_default(),
        "grok" => poll_grok(client, state, now).await,
        "cline" => poll_cline(client, state, now).await,
        "vibe" => poll_vibe_with_key(client, now, key_opt).await,
        "ollama" => poll_ollama(client, state, now, key_opt).await,
        "zai" => poll_zai(client, state, now, key_opt).await,
        "minimax" => poll_minimax(client, state, now, key_opt).await,
        "codexbar" => poll_codexbar(state, now).await,
        _ => return Err(format!("Unsupported provider '{}'", provider)),
    };
    if let Some(first) = snaps.into_iter().next() {
        if let Some(err) = first.error {
            Err(err)
        } else {
            Ok((first.remaining, first.total, first.unit, first.status))
        }
    } else {
        Err(format!("No {} quota data found on this PC", provider))
    }
}

// ============================================================================
// 1. ANTIGRAVITY (Official `agy -p /usage --output-format json` CLI)
// ============================================================================

async fn poll_antigravity(
    _loopback_client: &reqwest::Client,
    state: &AutoQuotaState,
    now_ms: u64,
) -> Vec<AiTrackerSnapshot> {
    let cli_due = {
        let failed_at = state.inner.lock().unwrap().antigravity_cli_failed_at_ms;
        failed_at == 0 || now_ms.saturating_sub(failed_at) >= 5 * 60_000
    };
    if !cli_due {
        return Vec::new();
    }

    let cli_result = tokio::time::timeout(
        Duration::from_secs(15),
        run_antigravity_cli_usage(),
    )
    .await
    .ok()
    .flatten();

    if let Some(limits) = cli_result {
        if !limits.is_empty() {
            state.inner.lock().unwrap().antigravity_cli_failed_at_ms = 0;
            return limits_to_snapshots(
                "antigravity",
                "Antigravity",
                "Antigravity",
                limits,
                now_ms,
            );
        }
    } else if find_antigravity_cli().is_some() {
        state.inner.lock().unwrap().antigravity_cli_failed_at_ms = now_ms;
    }

    Vec::new()
}

fn find_antigravity_cli() -> Option<PathBuf> {
    if let Some(p) = find_on_path(if cfg!(windows) { "agy.exe" } else { "agy" }) {
        return Some(p);
    }
    if let Some(home) = home_dir() {
        let cand = home
            .join(".gemini")
            .join("bin")
            .join(if cfg!(windows) { "agy.exe" } else { "agy" });
        if cand.is_file() {
            return Some(cand);
        }
    }
    #[cfg(windows)]
    if let Ok(local_app) = std::env::var("LOCALAPPDATA") {
        let cand = PathBuf::from(local_app).join("agy").join("bin").join("agy.exe");
        if cand.is_file() {
            return Some(cand);
        }
    }
    None
}

async fn run_antigravity_cli_usage() -> Option<Vec<ParsedLimit>> {
    let cli = find_antigravity_cli()?;

    let mut cmd = tokio::process::Command::new(&cli);
    cmd.args(["-p", "/usage", "--output-format", "json", "--print-timeout", "12s"])
        .env("AGY_CLI_DISABLE_AUTO_UPDATE", "true")
        .env("BROWSER", "false")
        .env_remove("SSH_CONNECTION")
        .env_remove("SSH_CLIENT")
        .env_remove("SSH_TTY")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);

    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);

    let out = cmd.output().await.ok()?;
    let text = String::from_utf8_lossy(&out.stdout);
    let trimmed = text.trim();
    let json_slice = trimmed.find('{').map(|i| &trimmed[i..])?;
    let json: Value = serde_json::from_str(json_slice).ok()?;
    if json.get("status").and_then(|v| v.as_str()) != Some("SUCCESS") {
        return None;
    }
    let mut limits = parse_antigravity_limits(&json);
    // Order Gemini before Claude/GPT, and 5h before Weekly
    limits.sort_by_key(|l| {
        let is_3p = l.label.contains("Claude") || l.label.contains("GPT");
        let is_weekly = l.label.contains("Weekly");
        (is_3p, is_weekly)
    });
    if limits.is_empty() {
        None
    } else {
        Some(limits)
    }
}

#[derive(Debug, Clone)]
struct ParsedLimit {
    id_suffix: String,
    label: String,
    used_percent: f32,
    resets_at_ms: Option<i64>,
    extra: Option<String>,
}

fn parse_antigravity_limits(root: &Value) -> Vec<ParsedLimit> {
    let mut list = Vec::new();
    let resp = if let Some(cmd) = root.get("command") {
        if root.get("status").and_then(|v| v.as_str()) != Some("SUCCESS")
            || cmd.get("name").and_then(|v| v.as_str()) != Some("usage")
        {
            return list;
        }
        cmd.get("data").unwrap_or(root)
    } else {
        root.get("response").unwrap_or(root)
    };

    let Some(groups) = resp.get("groups").and_then(|v| v.as_array()) else {
        return list;
    };

    for g in groups {
        let gname = g
            .get("displayName")
            .or_else(|| g.get("name"))
            .and_then(|v| v.as_str())
            .unwrap_or("");
        let gl = gname.to_lowercase();
        let group_prefix = if gl.contains("gemini") {
            "Gemini"
        } else if gl.contains("claude") || gl.contains("gpt") {
            "Claude/GPT"
        } else {
            gname.trim()
        };

        let Some(buckets) = g.get("buckets").and_then(|v| v.as_array()) else {
            continue;
        };
        for b in buckets {
            if b.get("disabled").and_then(|v| v.as_bool()) == Some(true) {
                continue;
            }
            let bucket_id = b
                .get("bucketId")
                .or_else(|| b.get("id"))
                .and_then(|v| v.as_str())
                .unwrap_or("");
            let window = b.get("window").and_then(|v| v.as_str()).unwrap_or("");
            let is_5h = window == "5h" || bucket_id.to_lowercase().contains("5h");
            let is_weekly = window == "weekly" || bucket_id.to_lowercase().contains("weekly");

            let label = if is_5h {
                if !group_prefix.is_empty() {
                    format!("5h ({})", group_prefix)
                } else {
                    "5h session".into()
                }
            } else if is_weekly {
                if !group_prefix.is_empty() {
                    format!("Weekly ({})", group_prefix)
                } else {
                    "Weekly".into()
                }
            } else {
                b.get("displayName")
                    .or_else(|| b.get("name"))
                    .and_then(|v| v.as_str())
                    .unwrap_or(bucket_id)
                    .to_string()
            };

            let rem_frac = b
                .get("remaining")
                .and_then(|r| r.get("remainingFraction"))
                .and_then(|v| v.as_f64())
                .or_else(|| b.get("remainingFraction").and_then(|v| v.as_f64()))
                .or_else(|| b.get("remaining_fraction").and_then(|v| v.as_f64()));

            let Some(rem) = rem_frac else { continue };
            if !(0.0..=1.0).contains(&rem) {
                continue;
            }
            let used_pct = (((1.0 - rem) * 1000.0).round() / 10.0) as f32;
            let resets_at = b
                .get("resetTime")
                .or_else(|| b.get("reset_time"))
                .and_then(|v| v.as_str())
                .and_then(parse_iso_ms);

            list.push(ParsedLimit {
                id_suffix: slugify(&label),
                label,
                used_percent: used_pct.clamp(0.0, 100.0),
                resets_at_ms: resets_at,
                extra: None,
            });
        }
    }
    list
}

// ============================================================================
// 2. CLAUDE CODE (~/.claude/.credentials.json -> api.anthropic.com/api/oauth/usage)
// ============================================================================

async fn poll_claude(
    client: &reqwest::Client,
    state: &AutoQuotaState,
    now_ms: u64,
) -> Vec<AiTrackerSnapshot> {
    {
        let g = state.inner.lock().unwrap();
        if now_ms < g.claude_next_at_ms {
            return g.claude_cached.clone();
        }
    }

    let Some(home) = home_dir() else {
        return Vec::new();
    };
    let cred_path = home.join(".claude").join(".credentials.json");
    let Ok(raw) = std::fs::read_to_string(&cred_path) else {
        return Vec::new();
    };
    let Ok(doc) = serde_json::from_str::<Value>(&raw) else {
        return Vec::new();
    };
    let Some(oauth) = doc.get("claudeAiOauth").and_then(|v| v.as_object()) else {
        return Vec::new();
    };
    let token = oauth
        .get("accessToken")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    if token.is_empty() {
        return Vec::new();
    }
    let expires_at = oauth
        .get("expiresAt")
        .and_then(|v| v.as_u64())
        .unwrap_or(0);
    // Token within 60s of expiry — never refresh it here; wait for Claude Code
    if expires_at > 0 && expires_at.saturating_sub(now_ms) < 60_000 {
        let mut g = state.inner.lock().unwrap();
        g.claude_next_at_ms = now_ms + 60_000;
        return g.claude_cached.clone();
    }

    let plan = format_claude_plan(
        oauth.get("subscriptionType").and_then(|v| v.as_str()),
        oauth.get("rateLimitTier").and_then(|v| v.as_str()),
    );

    let resp = client
        .get("https://api.anthropic.com/api/oauth/usage")
        .bearer_auth(&token)
        .header("anthropic-beta", "oauth-2025-04-20")
        .send()
        .await;

    match resp {
        Ok(r) if r.status().is_success() => {
            if let Ok(json) = r.json::<Value>().await {
                let limits = parse_claude_limits(&json);
                if !limits.is_empty() {
                    let snaps = limits_to_snapshots("claude", "Claude", &plan, limits, now_ms);
                    let mut g = state.inner.lock().unwrap();
                    g.claude_failures = 0;
                    g.claude_next_at_ms = now_ms + 180_000; // 3 min healthy interval
                    g.claude_cached = snaps.clone();
                    return snaps;
                }
            }
            let mut g = state.inner.lock().unwrap();
            g.claude_next_at_ms = now_ms + 300_000;
            g.claude_cached.clone()
        }
        Ok(r) if r.status().as_u16() == 429 || r.status().as_u16() == 503 => {
            let retry_sec = r
                .headers()
                .get("retry-after")
                .and_then(|v| v.to_str().ok())
                .and_then(|s| s.parse::<u64>().ok())
                .unwrap_or(300)
                .clamp(60, 3600);
            let mut g = state.inner.lock().unwrap();
            g.claude_failures = g.claude_failures.saturating_add(1);
            g.claude_next_at_ms = now_ms + (retry_sec + 5) * 1000;
            g.claude_cached.clone()
        }
        Ok(r) if r.status().as_u16() == 401 => {
            let mut g = state.inner.lock().unwrap();
            g.claude_next_at_ms = now_ms + 1_800_000; // 30 min backoff on refused token
            g.claude_cached.clone()
        }
        _ => {
            let mut g = state.inner.lock().unwrap();
            g.claude_failures = g.claude_failures.saturating_add(1);
            let mins = (1u64 << g.claude_failures.min(4)).min(15);
            g.claude_next_at_ms = now_ms + mins * 60_000;
            g.claude_cached.clone()
        }
    }
}

fn format_claude_plan(sub: Option<&str>, tier: Option<&str>) -> String {
    let base = match sub {
        Some("team") => "Team",
        Some("max") => "Max",
        Some("pro") => "Pro",
        Some("enterprise") => "Enterprise",
        Some(s) if !s.is_empty() => s,
        _ => "Claude",
    };
    if let Some(t) = tier {
        if let Some(idx) = t.find("max_") {
            let rest = &t[idx + 4..];
            if let Some(end) = rest.find('x') {
                let mult = &rest[..=end];
                return format!("{} · Max {}", base, mult);
            }
        }
    }
    base.to_string()
}

fn parse_claude_limits(root: &Value) -> Vec<ParsedLimit> {
    let mut list = Vec::new();
    if let Some(limits) = root.get("limits").and_then(|v| v.as_array()) {
        for l in limits {
            let kind = l.get("kind").and_then(|v| v.as_str()).unwrap_or("Limit");
            let model = l
                .get("scope")
                .and_then(|s| s.get("model"))
                .and_then(|m| m.get("display_name"))
                .and_then(|v| v.as_str());
            let label = match kind {
                "session" => "5h session".to_string(),
                "weekly_all" => "Weekly".to_string(),
                "weekly_scoped" => format!("Weekly · {}", model.unwrap_or("model")),
                other => other.to_string(),
            };
            let pct = l.get("percent").and_then(|v| v.as_f64()).unwrap_or(0.0) as f32;
            let resets_at = l
                .get("resets_at")
                .and_then(|v| v.as_str())
                .and_then(parse_iso_ms);
            list.push(ParsedLimit {
                id_suffix: slugify(&label),
                label,
                used_percent: pct.clamp(0.0, 100.0),
                resets_at_ms: resets_at,
                extra: None,
            });
        }
    }
    if list.is_empty() {
        for (key, label) in [("five_hour", "5h session"), ("seven_day", "Weekly")] {
            if let Some(o) = root.get(key).and_then(|v| v.as_object()) {
                let pct = o.get("utilization").and_then(|v| v.as_f64()).unwrap_or(0.0) as f32;
                let resets_at = o
                    .get("resets_at")
                    .and_then(|v| v.as_str())
                    .and_then(parse_iso_ms);
                list.push(ParsedLimit {
                    id_suffix: slugify(label),
                    label: label.into(),
                    used_percent: pct.clamp(0.0, 100.0),
                    resets_at_ms: resets_at,
                    extra: None,
                });
            }
        }
    }
    list
}

// ============================================================================
// 3. CODEX (Live `codex app-server` JSON-RPC + local rollout-*.jsonl fallback)
// ============================================================================

async fn poll_codex(state: &AutoQuotaState, now_ms: u64) -> Vec<AiTrackerSnapshot> {
    let live_due = {
        let g = state.inner.lock().unwrap();
        now_ms >= g.codex_live_next_at_ms
    };

    if live_due {
        let live_res = tokio::time::timeout(
            Duration::from_secs(10),
            tokio::task::spawn_blocking(move || read_codex_app_server(now_ms)),
        )
        .await
        .ok()
        .and_then(|r| r.ok())
        .flatten();
        let mut g = state.inner.lock().unwrap();
        if let Some(snaps) = live_res {
            if !snaps.is_empty() {
                g.codex_live_next_at_ms = now_ms + 180_000;
                g.codex_live_cached = snaps.clone();
                return snaps;
            }
        }
        g.codex_live_next_at_ms = now_ms + 300_000;
    } else {
        let cached = state.inner.lock().unwrap().codex_live_cached.clone();
        if !cached.is_empty() {
            return cached;
        }
    }

    // Local fallback: ~/.codex/sessions/**/rollout-*.jsonl
    tokio::task::spawn_blocking(move || read_codex_sessions_local(now_ms))
        .await
        .unwrap_or_default()
}

fn read_codex_app_server(now_ms: u64) -> Option<Vec<AiTrackerSnapshot>> {
    let exe = find_on_path(if cfg!(windows) { "codex.exe" } else { "codex" })?;
    let mut cmd = Command::new(exe);
    cmd.arg("app-server")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);

    let mut child = cmd.spawn().ok()?;
    let mut stdin = child.stdin.take()?;
    let stdout = child.stdout.take()?;
    let mut reader = BufReader::new(stdout);

    let init = r#"{"id":1,"method":"initialize","params":{"clientInfo":{"name":"onecontroll","title":"MightyControl","version":"0.4.0"}}}"#;
    let initialized = r#"{"method":"initialized"}"#;
    let req = r#"{"id":2,"method":"account/rateLimits/read","params":{"excludeResetCreditDetails":true,"supportsLunaReserve":false}}"#;

    let _ = writeln!(stdin, "{}", init);
    let _ = stdin.flush();
    let _ = read_jsonrpc_response(&mut reader, 1);

    let _ = writeln!(stdin, "{}", initialized);
    let _ = writeln!(stdin, "{}", req);
    let _ = stdin.flush();

    let result = read_jsonrpc_response(&mut reader, 2).or_else(|| {
        let fallback = r#"{"id":3,"method":"account/rateLimits/read"}"#;
        let _ = writeln!(stdin, "{}", fallback);
        let _ = stdin.flush();
        read_jsonrpc_response(&mut reader, 3)
    });

    let _ = child.kill();
    let _ = child.wait();

    let res = result?;
    let rate = res
        .get("rateLimitsByLimitId")
        .and_then(|m| m.get("codex"))
        .or_else(|| res.get("rateLimits"))?;

    let mut limits = Vec::new();
    for key in ["primary", "secondary"] {
        let Some(win) = rate.get(key) else { continue };
        let Some(pct) = win.get("usedPercent").and_then(|v| v.as_f64()) else {
            continue;
        };
        let mins = win.get("windowDurationMins").and_then(|v| v.as_f64());
        let label = format_codex_window(mins, key);
        let resets_at = win
            .get("resetsAt")
            .and_then(|v| v.as_f64())
            .map(|s| (s * 1000.0) as i64);
        limits.push(ParsedLimit {
            id_suffix: slugify(&label),
            label,
            used_percent: (pct as f32).clamp(0.0, 100.0),
            resets_at_ms: resets_at,
            extra: None,
        });
    }
    if limits.is_empty() {
        return None;
    }
    let plan = rate
        .get("planType")
        .and_then(|v| v.as_str())
        .map(|s| s.replace('_', " "))
        .unwrap_or_else(|| "Codex".into());
    Some(limits_to_snapshots("codex", "Codex", &plan, limits, now_ms))
}

fn read_jsonrpc_response(reader: &mut BufReader<impl Read>, expected_id: i64) -> Option<Value> {
    let mut line = String::new();
    for _ in 0..64 {
        line.clear();
        let n = reader.read_line(&mut line).ok()?;
        if n == 0 {
            return None;
        }
        let Ok(doc) = serde_json::from_str::<Value>(&line) else {
            continue;
        };
        if doc.get("method").is_some() {
            continue;
        }
        if doc.get("id").and_then(|v| v.as_i64()) != Some(expected_id) {
            continue;
        }
        if doc.get("error").is_some() {
            return None;
        }
        return doc.get("result").cloned();
    }
    None
}

fn read_codex_sessions_local(now_ms: u64) -> Vec<AiTrackerSnapshot> {
    let Some(home) = home_dir() else {
        return Vec::new();
    };
    let root = home.join(".codex").join("sessions");
    if !root.is_dir() {
        return Vec::new();
    }
    let mut files: Vec<(SystemTime, PathBuf)> = Vec::new();
    collect_files_matching(&root, "rollout-", ".jsonl", &mut files);
    files.sort_by(|a, b| b.0.cmp(&a.0));

    for (_, path) in files.into_iter().take(5) {
        let Some(tail) = read_file_tail(&path, 1 << 20) else {
            continue;
        };
        for line in tail.lines().rev() {
            if !line.contains("\"rate_limits\"") || !line.contains("\"primary\"") {
                continue;
            }
            let Ok(doc) = serde_json::from_str::<Value>(line) else {
                continue;
            };
            let Some(rl) = doc
                .get("payload")
                .and_then(|p| p.get("rate_limits"))
                .and_then(|v| v.as_object())
            else {
                continue;
            };
            let mut limits = Vec::new();
            for key in ["primary", "secondary"] {
                let Some(w) = rl.get(key) else { continue };
                let Some(pct) = w.get("used_percent").and_then(|v| v.as_f64()) else {
                    continue;
                };
                let mins = w.get("window_minutes").and_then(|v| v.as_f64());
                let label = format_codex_window(mins, key);
                let resets_at = w.get("resets_at").and_then(|v| v.as_i64()).map(|s| s * 1000);
                limits.push(ParsedLimit {
                    id_suffix: slugify(&label),
                    label,
                    used_percent: (pct as f32).clamp(0.0, 100.0),
                    resets_at_ms: resets_at,
                    extra: None,
                });
            }
            if !limits.is_empty() {
                let plan = rl
                    .get("plan_type")
                    .and_then(|v| v.as_str())
                    .unwrap_or("Codex");
                return limits_to_snapshots("codex", "Codex", plan, limits, now_ms);
            }
        }
    }
    Vec::new()
}

fn format_codex_window(mins: Option<f64>, fallback: &str) -> String {
    match mins {
        Some(m) if (m - 300.0).abs() < 1.0 => "5h".into(),
        Some(m) if (m - 10080.0).abs() < 1.0 => "Weekly".into(),
        Some(m) if m >= 1440.0 => format!("{:.0}-day", m / 1440.0),
        Some(m) if m > 0.0 => format!("{:.0}h", m / 60.0),
        _ => fallback.to_string(),
    }
}

// ============================================================================
// 4. COMMAND CODE (%APPDATA%\Command Code\app-state.json — purely local)
// ============================================================================

fn read_command_code_local(now_ms: u64) -> Vec<AiTrackerSnapshot> {
    let path = if cfg!(windows) {
        std::env::var("APPDATA")
            .ok()
            .map(|p| PathBuf::from(p).join("Command Code").join("app-state.json"))
    } else if cfg!(target_os = "macos") {
        home_dir().map(|h| {
            h.join("Library")
                .join("Application Support")
                .join("Command Code")
                .join("app-state.json")
        })
    } else {
        std::env::var("XDG_CONFIG_HOME")
            .ok()
            .map(PathBuf::from)
            .or_else(|| home_dir().map(|h| h.join(".config")))
            .map(|d| d.join("Command Code").join("app-state.json"))
    };
    let Some(path) = path else { return Vec::new() };
    let Ok(raw) = std::fs::read_to_string(&path) else {
        return Vec::new();
    };
    let Ok(doc) = serde_json::from_str::<Value>(&raw) else {
        return Vec::new();
    };
    let Some(ov) = doc
        .get("accountCache")
        .and_then(|c| c.get("result"))
        .and_then(|r| r.get("overview"))
    else {
        return Vec::new();
    };

    let plan = ov
        .get("subscription")
        .and_then(|s| s.get("planId"))
        .and_then(|v| v.as_str())
        .unwrap_or("Command Code");

    let mut limits = Vec::new();
    if let Some(wl) = ov.get("windowLimits") {
        for (field, label) in [("fiveHour", "5h"), ("weekly", "Weekly")] {
            if let Some(win) = wl.get(field) {
                let used = win.get("used").and_then(|v| v.as_f64());
                let cap = win.get("cap").and_then(|v| v.as_f64());
                if let (Some(u), Some(c)) = (used, cap) {
                    if c > 0.0 {
                        let pct = ((u / c) * 100.0).clamp(0.0, 100.0) as f32;
                        let resets = win.get("resetAt").and_then(|v| v.as_i64());
                        limits.push(ParsedLimit {
                            id_suffix: slugify(label),
                            label: label.into(),
                            used_percent: pct,
                            resets_at_ms: resets,
                            extra: None,
                        });
                    }
                }
            }
        }
    }
    let mut out = limits_to_snapshots("commandcode", "Command Code", plan, limits, now_ms);
    if out.is_empty() {
        if let Some(credits) = ov
            .get("credits")
            .and_then(|c| c.get("monthlyCredits"))
            .and_then(|v| v.as_f64())
        {
            let rem = credits.max(0.0) as f32;
            out.push(AiTrackerSnapshot {
                id: "auto:commandcode:credits".into(),
                name: "Command Code".into(),
                provider: "commandcode".into(),
                remaining: rem,
                total: rem.max(100.0),
                unit: "credits".into(),
                live: true,
                updated_at_ms: now_ms,
                status: format!("{} · Local state", plan),
                error: None,
            });
        }
    }
    out
}

// ============================================================================
// 5. WORKBUDDY (~/.workbuddy/model-usage-transcripts.json — purely local)
// ============================================================================

fn read_workbuddy_local(now_ms: u64) -> Vec<AiTrackerSnapshot> {
    let Some(home) = home_dir() else {
        return Vec::new();
    };
    let path = home
        .join(".workbuddy")
        .join("model-usage-transcripts.json");
    let Ok(meta) = std::fs::metadata(&path) else {
        return Vec::new();
    };
    if meta.len() > 4 * 1024 * 1024 {
        return Vec::new();
    }
    let Ok(raw) = std::fs::read_to_string(&path) else {
        return Vec::new();
    };
    let Ok(doc) = serde_json::from_str::<Value>(&raw) else {
        return Vec::new();
    };
    let Some(days) = doc.get("byDay").and_then(|v| v.as_array()) else {
        return Vec::new();
    };

    let today = Local::now().format("%Y-%m-%d").to_string();
    let month = &today[..7];
    let mut today_calls = 0u64;
    let mut month_tokens = 0u64;
    let mut month_credit = 0.0f64;
    let mut found_any = false;

    for entry in days {
        let Some(date) = entry.get("date").and_then(|v| v.as_str()) else {
            continue;
        };
        found_any = true;
        if date == today {
            today_calls = entry.get("calls").and_then(|v| v.as_u64()).unwrap_or(0);
        }
        if date.starts_with(month) {
            month_tokens += entry.get("total").and_then(|v| v.as_u64()).unwrap_or(0);
            month_credit += entry.get("credit").and_then(|v| v.as_f64()).unwrap_or(0.0);
        }
    }
    if !found_any {
        return Vec::new();
    }

    vec![AiTrackerSnapshot {
        id: "auto:workbuddy:month".into(),
        name: "WorkBuddy (Month)".into(),
        provider: "workbuddy".into(),
        remaining: month_credit as f32,
        total: (month_credit as f32).max(1.0),
        unit: "credits".into(),
        live: true,
        updated_at_ms: now_ms,
        status: format!("{} calls today · {}k tok", today_calls, month_tokens / 1000),
        error: None,
    }]
}

// ============================================================================
// 6. GROK CLI (~/.grok/auth.json -> cli-chat-proxy.grok.com)
// ============================================================================

async fn poll_grok(
    client: &reqwest::Client,
    state: &AutoQuotaState,
    now_ms: u64,
) -> Vec<AiTrackerSnapshot> {
    {
        let g = state.inner.lock().unwrap();
        if now_ms < g.grok_next_at_ms {
            return g.grok_cached.clone();
        }
    }

    let root = std::env::var("GROK_HOME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .or_else(|| home_dir().map(|h| h.join(".grok")));
    let Some(auth_path) = root.map(|r| r.join("auth.json")) else {
        return Vec::new();
    };
    let Ok(raw) = std::fs::read_to_string(&auth_path) else {
        return Vec::new();
    };
    let Ok(doc) = serde_json::from_str::<Value>(&raw) else {
        return Vec::new();
    };
    let Some(obj) = doc.as_object() else {
        return Vec::new();
    };

    let mut chosen_token: Option<(u8, i64, String)> = None;
    for (k, v) in obj {
        let prio = if k.starts_with("https://auth.x.ai::") {
            1
        } else if k == "https://accounts.x.ai/sign-in" {
            2
        } else {
            continue;
        };
        let Some(tok) = v.get("key").and_then(|x| x.as_str()) else {
            continue;
        };
        if tok.is_empty() || tok.starts_with("xai-") || tok.contains(';') {
            continue;
        }
        let Some(exp_ms) = v
            .get("expires_at")
            .or_else(|| v.get("expiresAt"))
            .and_then(|x| x.as_str())
            .and_then(parse_iso_ms)
        else {
            continue;
        };
        if exp_ms - (now_ms as i64) < 60_000 {
            continue;
        }
        let better = match &chosen_token {
            None => true,
            Some((cp, ce, _)) => prio < *cp || (prio == *cp && exp_ms > *ce),
        };
        if better {
            chosen_token = Some((prio, exp_ms, tok.to_string()));
        }
    }

    let Some((_, _, token)) = chosen_token else {
        return Vec::new();
    };

    let resp = client
        .get("https://cli-chat-proxy.grok.com/v1/billing?format=credits")
        .bearer_auth(&token)
        .send()
        .await;

    if let Ok(r) = resp {
        if r.status().is_success() {
            if let Ok(json) = r.json::<Value>().await {
                if let Some(cfg) = json.get("config") {
                    let pct = cfg
                        .get("creditUsagePercent")
                        .and_then(|v| v.as_f64())
                        .or_else(|| {
                            let cap = cfg
                                .get("onDemandCap")
                                .and_then(|c| c.get("val"))
                                .and_then(|v| v.as_f64())?;
                            let used = cfg
                                .get("onDemandUsed")
                                .and_then(|c| c.get("val"))
                                .and_then(|v| v.as_f64())?;
                            if cap > 0.0 {
                                Some(used / cap * 100.0)
                            } else {
                                None
                            }
                        });
                    if let Some(p) = pct {
                        let tier = cfg
                            .get("subscriptionTier")
                            .or_else(|| cfg.get("subscription_tier"))
                            .and_then(|v| v.as_str())
                            .unwrap_or("SuperGrok");
                        let resets = cfg
                            .get("currentPeriod")
                            .and_then(|c| c.get("end"))
                            .or_else(|| cfg.get("billingPeriodEnd"))
                            .and_then(|v| v.as_str())
                            .and_then(parse_iso_ms);
                        let snaps = limits_to_snapshots(
                            "grok",
                            "Grok",
                            tier,
                            vec![ParsedLimit {
                                id_suffix: "credits".into(),
                                label: "Credits".into(),
                                used_percent: (p as f32).clamp(0.0, 100.0),
                                resets_at_ms: resets,
                                extra: None,
                            }],
                            now_ms,
                        );
                        let mut g = state.inner.lock().unwrap();
                        g.grok_next_at_ms = now_ms + 180_000;
                        g.grok_cached = snaps.clone();
                        return snaps;
                    }
                }
            }
        }
    }
    let mut g = state.inner.lock().unwrap();
    g.grok_next_at_ms = now_ms + 300_000;
    g.grok_cached.clone()
}

// ============================================================================
// 7. CLINE CLI (~/.cline/data/settings/providers.json -> api.cline.bot)
// ============================================================================

async fn poll_cline(
    client: &reqwest::Client,
    state: &AutoQuotaState,
    now_ms: u64,
) -> Vec<AiTrackerSnapshot> {
    {
        let g = state.inner.lock().unwrap();
        if now_ms < g.cline_next_at_ms {
            return g.cline_cached.clone();
        }
    }

    let settings_path = std::env::var("CLINE_PROVIDER_SETTINGS_PATH")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            let data_dir = std::env::var("CLINE_DATA_DIR")
                .ok()
                .filter(|s| !s.trim().is_empty())
                .map(PathBuf::from)
                .or_else(|| {
                    let cline = std::env::var("CLINE_DIR")
                        .ok()
                        .filter(|s| !s.trim().is_empty())
                        .map(PathBuf::from)
                        .or_else(|| home_dir().map(|h| h.join(".cline")))?;
                    Some(cline.join("data"))
                })?;
            Some(data_dir.join("settings").join("providers.json"))
        });

    let Some(path) = settings_path else {
        return Vec::new();
    };
    let Ok(raw) = std::fs::read_to_string(&path) else {
        return Vec::new();
    };
    let Ok(doc) = serde_json::from_str::<Value>(&raw) else {
        return Vec::new();
    };
    let Some(auth) = doc
        .get("providers")
        .and_then(|p| p.get("cline"))
        .and_then(|c| c.get("settings"))
        .and_then(|s| s.get("auth"))
    else {
        return Vec::new();
    };
    let raw_tok = auth
        .get("accessToken")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim();
    let bare = raw_tok
        .strip_prefix("workos:")
        .or_else(|| raw_tok.strip_prefix("WORKOS:"))
        .unwrap_or(raw_tok)
        .trim();
    let Some(account_id) = auth
        .get("accountId")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
    else {
        return Vec::new();
    };
    if bare.is_empty() {
        return Vec::new();
    }
    if let Some(exp) = auth.get("expiresAt").and_then(|v| v.as_u64()) {
        if exp <= now_ms {
            return Vec::new();
        }
    }

    let url = format!("https://api.cline.bot/api/v1/users/{}/balance", account_id);
    if let Ok(r) = client.get(&url).bearer_auth(bare).send().await {
        if r.status().is_success() {
            if let Ok(json) = r.json::<Value>().await {
                let data = if json.get("success").and_then(|v| v.as_bool()) == Some(true) {
                    json.get("data").unwrap_or(&json)
                } else {
                    &json
                };
                if let Some(bal_micro) = data.get("balance").and_then(|v| v.as_f64()) {
                    let usd = (bal_micro / 1_000_000.0).max(0.0) as f32;
                    let snaps = vec![AiTrackerSnapshot {
                        id: "auto:cline:balance".into(),
                        name: "Cline".into(),
                        provider: "cline".into(),
                        remaining: usd,
                        total: usd.max(10.0),
                        unit: "$".into(),
                        live: true,
                        updated_at_ms: now_ms,
                        status: format!("${:.2} left · Cline API", usd),
                        error: None,
                    }];
                    let mut g = state.inner.lock().unwrap();
                    g.cline_next_at_ms = now_ms + 180_000;
                    g.cline_cached = snaps.clone();
                    return snaps;
                }
            }
        }
    }
    let mut g = state.inner.lock().unwrap();
    g.cline_next_at_ms = now_ms + 300_000;
    g.cline_cached.clone()
}

// ============================================================================
// 8. MISTRAL VIBE (MISTRAL_API_KEY / ~/.vibe/.env / Credential Manager)
// ============================================================================

async fn poll_vibe(
    client: &reqwest::Client,
    state: &AutoQuotaState,
    now_ms: u64,
) -> Vec<AiTrackerSnapshot> {
    {
        let g = state.inner.lock().unwrap();
        if now_ms < g.vibe_next_at_ms {
            return g.vibe_cached.clone();
        }
    }
    let snaps = poll_vibe_with_key(client, now_ms, None).await;
    let mut g = state.inner.lock().unwrap();
    if !snaps.is_empty() {
        g.vibe_next_at_ms = now_ms + 180_000;
        g.vibe_cached = snaps.clone();
    } else {
        g.vibe_next_at_ms = now_ms + 300_000;
    }
    snaps
}

async fn poll_vibe_with_key(
    client: &reqwest::Client,
    now_ms: u64,
    explicit_key: Option<&str>,
) -> Vec<AiTrackerSnapshot> {
    let key = explicit_key
        .map(str::to_string)
        .or_else(resolve_vibe_api_key);
    let Some(api_key) = key else {
        return Vec::new();
    };

    let plan = match client
        .get("https://api.mistral.ai/v1/billing/subscription")
        .bearer_auth(&api_key)
        .send()
        .await
    {
        Ok(r) if r.status().is_success() => r
            .json::<Value>()
            .await
            .ok()
            .and_then(|j| j.get("plan_name").and_then(|v| v.as_str()).map(str::to_string))
            .unwrap_or_else(|| "Mistral Vibe".into()),
        _ => "Mistral Vibe".into(),
    };

    if let Ok(r) = client
        .get("https://api.mistral.ai/v1/billing/budget")
        .bearer_auth(&api_key)
        .send()
        .await
    {
        if r.status().is_success() {
            if let Ok(json) = r.json::<Value>().await {
                if let Some(budget) = json.get("vibe_budget") {
                    if let Some(pct) = budget.get("usage_percentage").and_then(|v| v.as_f64()) {
                        let resets = budget
                            .get("reset_at")
                            .and_then(|v| v.as_str())
                            .and_then(parse_iso_ms);
                        return limits_to_snapshots(
                            "vibe",
                            "Mistral Vibe",
                            &plan,
                            vec![ParsedLimit {
                                id_suffix: "monthly".into(),
                                label: "Monthly budget".into(),
                                used_percent: (pct as f32).clamp(0.0, 100.0),
                                resets_at_ms: resets,
                                extra: None,
                            }],
                            now_ms,
                        );
                    }
                }
            }
        }
    }
    Vec::new()
}

fn resolve_vibe_api_key() -> Option<String> {
    if let Ok(k) = std::env::var("MISTRAL_API_KEY") {
        if !k.trim().is_empty() {
            return Some(k.trim().to_string());
        }
    }
    // $VIBE_HOME/.env or ~/.vibe/.env
    let vibe_home = std::env::var("VIBE_HOME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .or_else(|| home_dir().map(|h| h.join(".vibe")));
    if let Some(env_path) = vibe_home.map(|d| d.join(".env")) {
        if let Ok(raw) = std::fs::read_to_string(env_path) {
            for line in raw.lines() {
                let t = line.trim();
                if let Some(val) = t.strip_prefix("MISTRAL_API_KEY=") {
                    let clean = val.trim().trim_matches('"').trim_matches('\'');
                    if !clean.is_empty() {
                        return Some(clean.to_string());
                    }
                }
            }
        }
    }
    read_windows_credential_secret("ai.mistral.vibe", "MISTRAL_API_KEY")
}

// ============================================================================
// 9. OLLAMA CLOUD (OLLAMA_API_KEY -> https://ollama.com/api/balance)
// ============================================================================

async fn poll_ollama(
    client: &reqwest::Client,
    state: &AutoQuotaState,
    now_ms: u64,
    explicit_key: Option<&str>,
) -> Vec<AiTrackerSnapshot> {
    if explicit_key.is_none() {
        let g = state.inner.lock().unwrap();
        if now_ms < g.ollama_next_at_ms {
            return g.ollama_cached.clone();
        }
    }
    let key = explicit_key
        .map(str::to_string)
        .or_else(|| env_var_non_empty("OLLAMA_API_KEY"));
    let Some(api_key) = key else {
        return Vec::new();
    };

    if let Ok(r) = client
        .get("https://ollama.com/api/balance")
        .bearer_auth(&api_key)
        .send()
        .await
    {
        if r.status().is_success() {
            if let Ok(json) = r.json::<Value>().await {
                let mut snaps = Vec::new();
                if let Some(inc) = json.get("included") {
                    let allowance = inc.get("allowance_usd").and_then(|v| v.as_f64());
                    let balance = inc.get("balance_usd").and_then(|v| v.as_f64());
                    if let (Some(a), Some(b)) = (allowance, balance) {
                        if a > 0.0 {
                            snaps.push(AiTrackerSnapshot {
                                id: "auto:ollama:included".into(),
                                name: "Ollama Cloud".into(),
                                provider: "ollama".into(),
                                remaining: (b as f32).clamp(0.0, a as f32),
                                total: a as f32,
                                unit: "$".into(),
                                live: true,
                                updated_at_ms: now_ms,
                                status: format!("${:.2} / ${:.2} included", b, a),
                                error: None,
                            });
                        }
                    } else {
                        let mut limits = Vec::new();
                        for (k, label) in [("session", "Session"), ("weekly", "Weekly")] {
                            if let Some(w) = inc.get(k) {
                                if let Some(rem) = w.get("remaining_percent").and_then(|v| v.as_f64())
                                {
                                    let resets = w
                                        .get("resets_at")
                                        .and_then(|v| v.as_str())
                                        .and_then(parse_iso_ms);
                                    limits.push(ParsedLimit {
                                        id_suffix: slugify(label),
                                        label: label.into(),
                                        used_percent: (100.0 - rem as f32).clamp(0.0, 100.0),
                                        resets_at_ms: resets,
                                        extra: None,
                                    });
                                }
                            }
                        }
                        snaps.extend(limits_to_snapshots(
                            "ollama",
                            "Ollama Cloud",
                            "Ollama",
                            limits,
                            now_ms,
                        ));
                    }
                }
                if snaps.is_empty() {
                    if let Some(purch) = json
                        .get("purchased")
                        .and_then(|p| p.get("balance_usd"))
                        .and_then(|v| v.as_f64())
                    {
                        snaps.push(AiTrackerSnapshot {
                            id: "auto:ollama:purchased".into(),
                            name: "Ollama Cloud".into(),
                            provider: "ollama".into(),
                            remaining: purch.max(0.0) as f32,
                            total: (purch as f32).max(10.0),
                            unit: "$".into(),
                            live: true,
                            updated_at_ms: now_ms,
                            status: format!("Purchased ${:.2}", purch),
                            error: None,
                        });
                    }
                }
                if !snaps.is_empty() {
                    if explicit_key.is_none() {
                        let mut g = state.inner.lock().unwrap();
                        g.ollama_next_at_ms = now_ms + 180_000;
                        g.ollama_cached = snaps.clone();
                    }
                    return snaps;
                }
            }
        }
    }
    if explicit_key.is_none() {
        let mut g = state.inner.lock().unwrap();
        g.ollama_next_at_ms = now_ms + 300_000;
        return g.ollama_cached.clone();
    }
    Vec::new()
}

// ============================================================================
// 10. Z.AI GLM CODING PLAN (ZAI_API_KEY -> https://api.z.ai/api/monitor/usage/quota/limit)
// ============================================================================

async fn poll_zai(
    client: &reqwest::Client,
    state: &AutoQuotaState,
    now_ms: u64,
    explicit_key: Option<&str>,
) -> Vec<AiTrackerSnapshot> {
    if explicit_key.is_none() {
        let g = state.inner.lock().unwrap();
        if now_ms < g.zai_next_at_ms {
            return g.zai_cached.clone();
        }
    }
    let key = explicit_key
        .map(str::to_string)
        .or_else(|| env_var_non_empty("ZAI_API_KEY"));
    let Some(api_key) = key else {
        return Vec::new();
    };

    if let Ok(r) = client
        .get("https://api.z.ai/api/monitor/usage/quota/limit")
        .bearer_auth(&api_key)
        .header("User-Agent", "ZCode/3.10.1")
        .send()
        .await
    {
        if r.status().is_success() {
            if let Ok(json) = r.json::<Value>().await {
                if let Some(data) = json.get("data") {
                    let plan = data
                        .get("level")
                        .and_then(|v| v.as_str())
                        .unwrap_or("Z.ai");
                    let mut limits = Vec::new();
                    if let Some(arr) = data.get("limits").and_then(|v| v.as_array()) {
                        for (unit, label) in [(3, "5h"), (6, "Weekly")] {
                            if let Some(entry) = arr
                                .iter()
                                .find(|e| e.get("unit").and_then(|v| v.as_i64()) == Some(unit))
                            {
                                if let Some(pct) = entry.get("percentage").and_then(|v| v.as_f64())
                                {
                                    let resets =
                                        entry.get("nextResetTime").and_then(|v| v.as_i64());
                                    limits.push(ParsedLimit {
                                        id_suffix: slugify(label),
                                        label: label.into(),
                                        used_percent: (pct as f32).clamp(0.0, 100.0),
                                        resets_at_ms: resets,
                                        extra: None,
                                    });
                                }
                            }
                        }
                    }
                    if !limits.is_empty() {
                        let snaps = limits_to_snapshots("zai", "Z.ai", plan, limits, now_ms);
                        if explicit_key.is_none() {
                            let mut g = state.inner.lock().unwrap();
                            g.zai_next_at_ms = now_ms + 180_000;
                            g.zai_cached = snaps.clone();
                        }
                        return snaps;
                    }
                }
            }
        }
    }
    if explicit_key.is_none() {
        let mut g = state.inner.lock().unwrap();
        g.zai_next_at_ms = now_ms + 300_000;
        return g.zai_cached.clone();
    }
    Vec::new()
}

// ============================================================================
// 11. MINIMAX TOKEN PLAN (MINIMAX_API_KEY / MINIMAX_CN_API_KEY)
// ============================================================================

async fn poll_minimax(
    client: &reqwest::Client,
    state: &AutoQuotaState,
    now_ms: u64,
    explicit_key: Option<&str>,
) -> Vec<AiTrackerSnapshot> {
    if explicit_key.is_none() {
        let g = state.inner.lock().unwrap();
        if now_ms < g.minimax_next_at_ms {
            return g.minimax_cached.clone();
        }
    }
    let key_info = if let Some(k) = explicit_key {
        Some((k.to_string(), false))
    } else if let Some(k) = env_var_non_empty("MINIMAX_API_KEY") {
        Some((k, false))
    } else {
        env_var_non_empty("MINIMAX_CN_API_KEY").map(|k| (k, true))
    };
    let Some((api_key, is_cn)) = key_info else {
        return Vec::new();
    };

    let hosts: &[&str] = if is_cn {
        &["https://api.minimaxi.com", "https://www.minimaxi.com"]
    } else {
        &["https://www.minimax.io", "https://api.minimax.io"]
    };

    for host in hosts {
        let url = format!("{}/v1/token_plan/remains", host);
        let Ok(r) = client.get(&url).bearer_auth(&api_key).send().await else {
            continue;
        };
        if !r.status().is_success() {
            continue;
        }
        let Ok(json) = r.json::<Value>().await else {
            continue;
        };
        if let Some(code) = json
            .get("base_resp")
            .and_then(|b| b.get("status_code"))
            .and_then(|v| v.as_i64())
        {
            if code != 0 {
                continue;
            }
        }
        let Some(models) = json.get("model_remains").and_then(|v| v.as_array()) else {
            continue;
        };

        let mut best_interval: Option<ParsedLimit> = None;
        let mut best_weekly: Option<ParsedLimit> = None;
        let mut tightest = -1.0f32;
        let mut plan = json
            .get("current_subscribe_title")
            .or_else(|| json.get("plan_name"))
            .and_then(|v| v.as_str())
            .unwrap_or("MiniMax")
            .to_string();

        for m in models {
            let i_win = parse_minimax_window(m, "current_interval", "5h", "end_time");
            let w_win = parse_minimax_window(m, "current_weekly", "Weekly", "weekly_end_time");
            if i_win.is_none() && w_win.is_none() {
                continue;
            }
            if let Some(p) = m.get("current_subscribe_title").and_then(|v| v.as_str()) {
                if !p.trim().is_empty() {
                    plan = p.trim().to_string();
                }
            }
            let used = i_win
                .as_ref()
                .map(|x| x.used_percent)
                .unwrap_or(0.0)
                .max(w_win.as_ref().map(|x| x.used_percent).unwrap_or(0.0));
            if used > tightest {
                tightest = used;
                best_interval = i_win;
                best_weekly = w_win;
            }
        }

        let mut limits = Vec::new();
        if let Some(i) = best_interval {
            limits.push(i);
        }
        if let Some(w) = best_weekly {
            limits.push(w);
        }
        if !limits.is_empty() {
            let snaps = limits_to_snapshots("minimax", "MiniMax", &plan, limits, now_ms);
            if explicit_key.is_none() {
                let mut g = state.inner.lock().unwrap();
                g.minimax_next_at_ms = now_ms + 180_000;
                g.minimax_cached = snaps.clone();
            }
            return snaps;
        }
    }

    if explicit_key.is_none() {
        let mut g = state.inner.lock().unwrap();
        g.minimax_next_at_ms = now_ms + 300_000;
        return g.minimax_cached.clone();
    }
    Vec::new()
}

fn parse_minimax_window(
    m: &Value,
    prefix: &str,
    label: &str,
    end_field: &str,
) -> Option<ParsedLimit> {
    if m.get(format!("{}_status", prefix))
        .and_then(|v| v.as_i64())
        == Some(3)
    {
        return None;
    }
    let rem = m
        .get(format!("{}_remaining_percent", prefix))
        .and_then(|v| v.as_f64())
        .or_else(|| {
            let count = m
                .get(format!("{}_remaining_count", prefix))
                .or_else(|| m.get(format!("{}_usage_count", prefix)))
                .and_then(|v| v.as_f64())?;
            let total = m
                .get(format!("{}_total_count", prefix))
                .and_then(|v| v.as_f64())?;
            if total > 0.0 {
                Some(count / total * 100.0)
            } else {
                None
            }
        })?;
    let used_pct = (100.0 - rem as f32).clamp(0.0, 100.0);
    let resets = m.get(end_field).and_then(|v| v.as_i64());
    Some(ParsedLimit {
        id_suffix: slugify(label),
        label: label.into(),
        used_percent: used_pct,
        resets_at_ms: resets,
        extra: None,
    })
}

// ============================================================================
// 12. CODEXBAR EXTERNAL CLI AGGREGATOR (`codexbar usage --json`)
// ============================================================================

async fn poll_codexbar(state: &AutoQuotaState, now_ms: u64) -> Vec<AiTrackerSnapshot> {
    {
        let g = state.inner.lock().unwrap();
        if now_ms < g.codexbar_next_at_ms {
            return g.codexbar_cached.clone();
        }
    }

    let snaps = tokio::time::timeout(
        Duration::from_secs(15),
        run_codexbar_usage(now_ms),
    )
    .await
    .ok()
    .flatten();

    let mut g = state.inner.lock().unwrap();
    if let Some(list) = snaps {
        g.codexbar_next_at_ms = now_ms + 180_000;
        g.codexbar_cached = list.clone();
        list
    } else {
        g.codexbar_next_at_ms = now_ms + 300_000;
        g.codexbar_cached.clone()
    }
}

async fn run_codexbar_usage(now_ms: u64) -> Option<Vec<AiTrackerSnapshot>> {
    let exe = find_on_path(if cfg!(windows) {
        "codexbar.exe"
    } else {
        "codexbar"
    })?;
    let mut cmd = tokio::process::Command::new(exe);
    cmd.args(["usage", "--json"])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);

    let out = cmd.output().await.ok()?;
    let json: Value = serde_json::from_slice(&out.stdout).ok()?;
    let arr = json.as_array()?;

    let mut snaps = Vec::new();
    for item in arr {
        let Some(raw_id) = item
            .get("provider")
            .and_then(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("cli"))
        else {
            continue;
        };
        let id = raw_id.to_lowercase();
        let display = codexbar_display_name(&id);
        let usage = item.get("usage");
        let plan = usage
            .and_then(|u| u.get("loginMethod"))
            .and_then(|v| v.as_str())
            .unwrap_or(display);

        let mut limits = Vec::new();
        if let Some(u) = usage {
            for key in ["primary", "secondary", "tertiary"] {
                if let Some(win) = u.get(key) {
                    if win
                        .get("isSyntheticPlaceholder")
                        .and_then(|v| v.as_bool())
                        == Some(true)
                    {
                        continue;
                    }
                    if let Some(pct) = win.get("usedPercent").and_then(|v| v.as_f64()) {
                        let mins = win.get("windowMinutes").and_then(|v| v.as_f64());
                        let label = format_codex_window(mins, key);
                        let resets = win
                            .get("resetsAt")
                            .and_then(|v| v.as_str())
                            .and_then(parse_iso_ms);
                        limits.push(ParsedLimit {
                            id_suffix: slugify(&label),
                            label,
                            used_percent: (pct as f32).clamp(0.0, 100.0),
                            resets_at_ms: resets,
                            extra: None,
                        });
                    }
                }
            }
        }

        if !limits.is_empty() {
            snaps.extend(limits_to_snapshots(&id, display, plan, limits, now_ms));
        } else if let Some(rem) = item
            .get("credits")
            .and_then(|c| c.get("remaining"))
            .and_then(|v| v.as_f64())
        {
            snaps.push(AiTrackerSnapshot {
                id: format!("auto:{}:credits", id),
                name: display.to_string(),
                provider: id,
                remaining: rem.max(0.0) as f32,
                total: (rem as f32).max(10.0),
                unit: "credits".into(),
                live: true,
                updated_at_ms: now_ms,
                status: format!("{} · CodexBar", plan),
                error: None,
            });
        }
    }
    Some(snaps)
}

fn codexbar_display_name(id: &str) -> &'static str {
    match id {
        "claude" => "Claude",
        "codex" => "Codex",
        "antigravity" => "Antigravity",
        "cursor" => "Cursor",
        "copilot" => "Copilot",
        "gemini" => "Gemini",
        "windsurf" => "Windsurf",
        "zai" => "Z.ai",
        "openrouter" => "OpenRouter",
        "deepseek" => "DeepSeek",
        "perplexity" => "Perplexity",
        "warp" => "Warp",
        "kimi" => "Kimi",
        "minimax" => "MiniMax",
        "moonshot" => "Moonshot",
        "amp" => "Amp",
        "augment" => "Augment",
        "factory" => "Factory",
        "jetbrains" => "JetBrains AI",
        "kilo" => "Kilo",
        "kiro" => "Kiro",
        "ollama" => "Ollama",
        "opencode" => "OpenCode",
        "vertexai" => "Vertex AI",
        _ => "AI Provider",
    }
}

// ============================================================================
// Shared Helpers & Windows Credential Manager FFI
// ============================================================================

fn limits_to_snapshots(
    provider_id: &str,
    provider_name: &str,
    plan: &str,
    limits: Vec<ParsedLimit>,
    now_ms: u64,
) -> Vec<AiTrackerSnapshot> {
    limits
        .into_iter()
        .map(|lim| {
            let remaining_pct = (100.0 - lim.used_percent).clamp(0.0, 100.0);
            let reset_part = lim
                .resets_at_ms
                .and_then(|ms| format_reset_delta(ms, now_ms as i64));
            let mut status_parts = vec![plan.to_string()];
            if let Some(r) = reset_part {
                status_parts.push(r);
            }
            if let Some(x) = lim.extra {
                status_parts.push(x);
            }
            AiTrackerSnapshot {
                id: format!("auto:{}:{}", provider_id, lim.id_suffix),
                name: format!("{} · {}", provider_name, lim.label),
                provider: provider_id.to_string(),
                remaining: remaining_pct,
                total: 100.0,
                unit: "%".into(),
                live: true,
                updated_at_ms: now_ms,
                status: status_parts.join(" · "),
                error: None,
            }
        })
        .collect()
}

fn format_reset_delta(resets_at_ms: i64, now_ms: i64) -> Option<String> {
    let diff_sec = (resets_at_ms - now_ms) / 1000;
    if diff_sec <= 0 {
        return None;
    }
    let days = diff_sec / 86400;
    let hours = (diff_sec % 86400) / 3600;
    let mins = (diff_sec % 3600) / 60;
    if days > 0 {
        Some(format!("resets {}d {}h", days, hours))
    } else if hours > 0 {
        Some(format!("resets {}h {}m", hours, mins))
    } else {
        Some(format!("resets {}m", mins.max(1)))
    }
}

fn parse_iso_ms(s: &str) -> Option<i64> {
    DateTime::parse_from_rfc3339(s)
        .ok()
        .map(|dt| dt.with_timezone(&Utc).timestamp_millis())
}

fn slugify(s: &str) -> String {
    let mut out = String::new();
    for c in s.chars() {
        if c.is_ascii_alphanumeric() {
            out.push(c.to_ascii_lowercase());
        } else if !out.ends_with('-') && !out.is_empty() {
            out.push('-');
        }
    }
    out.trim_matches('-').to_string()
}

fn unix_now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn home_dir() -> Option<PathBuf> {
    directories::BaseDirs::new().map(|b| b.home_dir().to_path_buf())
}

fn env_var_non_empty(name: &str) -> Option<String> {
    std::env::var(name)
        .ok()
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
}

fn find_on_path(binary: &str) -> Option<PathBuf> {
    let path_env = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_env) {
        let cand = dir.join(binary);
        if cand.is_file() {
            return Some(cand);
        }
    }
    None
}

fn collect_files_matching(
    dir: &Path,
    prefix: &str,
    suffix: &str,
    out: &mut Vec<(SystemTime, PathBuf)>,
) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            collect_files_matching(&path, prefix, suffix, out);
        } else if let Some(name) = path.file_name().and_then(|n| n.to_str()) {
            if name.starts_with(prefix) && name.ends_with(suffix) {
                let mtime = entry
                    .metadata()
                    .and_then(|m| m.modified())
                    .unwrap_or(UNIX_EPOCH);
                out.push((mtime, path));
            }
        }
    }
}

fn read_file_tail(path: &Path, max_bytes: u64) -> Option<String> {
    let mut f = File::open(path).ok()?;
    let len = f.metadata().ok()?.len();
    let start = len.saturating_sub(max_bytes);
    f.seek(SeekFrom::Start(start)).ok()?;
    let mut buf = Vec::with_capacity((len - start) as usize);
    f.read_to_end(&mut buf).ok()?;
    Some(String::from_utf8_lossy(&buf).into_owned())
}

#[cfg(windows)]
mod win_cred {
    use std::ffi::c_void;

    #[repr(C)]
    pub struct CredentialW {
        pub flags: u32,
        pub kind: u32,
        pub target_name: *mut u16,
        pub comment: *mut u16,
        pub last_written: [u32; 2],
        pub credential_blob_size: u32,
        pub credential_blob: *mut u8,
        pub persist: u32,
        pub attribute_count: u32,
        pub attributes: *mut c_void,
        pub target_alias: *mut u16,
        pub user_name: *mut u16,
    }

    #[link(name = "advapi32")]
    unsafe extern "system" {
        pub fn CredReadW(
            target_name: *const u16,
            kind: u32,
            flags: u32,
            credential: *mut *mut CredentialW,
        ) -> i32;
        pub fn CredFree(buffer: *mut c_void);
    }

    pub fn read_secret(target: &str, expected_user: &str) -> Option<String> {
        let wide: Vec<u16> = target.encode_utf16().chain(std::iter::once(0)).collect();
        let mut ptr: *mut CredentialW = std::ptr::null_mut();
        unsafe {
            if CredReadW(wide.as_ptr(), 1, 0, &mut ptr) == 0 || ptr.is_null() {
                return None;
            }
            let cred = &*ptr;
            let user_ok = if cred.user_name.is_null() {
                false
            } else {
                let mut len = 0usize;
                while *cred.user_name.add(len) != 0 {
                    len += 1;
                }
                let slice = std::slice::from_raw_parts(cred.user_name, len);
                String::from_utf16_lossy(slice) == expected_user
            };
            let secret = if user_ok && !cred.credential_blob.is_null() && cred.credential_blob_size > 0
            {
                let u16_len = (cred.credential_blob_size / 2) as usize;
                let slice = std::slice::from_raw_parts(cred.credential_blob as *const u16, u16_len);
                let s = String::from_utf16_lossy(slice).trim().to_string();
                if s.is_empty() { None } else { Some(s) }
            } else {
                None
            };
            CredFree(ptr as *mut c_void);
            secret
        }
    }
}

fn read_windows_credential_secret(target: &str, expected_user: &str) -> Option<String> {
    #[cfg(windows)]
    {
        win_cred::read_secret(target, expected_user)
    }
    #[cfg(not(windows))]
    {
        let _ = (target, expected_user);
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_quota_parsers() {
        // Antigravity RetrieveUserQuotaSummary format
        let agy: Value = serde_json::json!({
            "response": {
                "groups": [{
                    "displayName": "Gemini 3",
                    "buckets": [
                        { "bucketId": "5h", "window": "5h", "remaining": { "remainingFraction": 0.72 } },
                        { "bucketId": "weekly", "window": "weekly", "remainingFraction": 0.40 }
                    ]
                }]
            }
        });
        let agy_limits = parse_antigravity_limits(&agy);
        assert_eq!(agy_limits.len(), 2);
        assert!((agy_limits[0].used_percent - 28.0).abs() < 0.2);
        assert!((agy_limits[1].used_percent - 60.0).abs() < 0.2);

        // Claude OAuth usage format
        let claude: Value = serde_json::json!({
            "limits": [
                { "kind": "session", "percent": 34.5, "resets_at": "2026-12-13T18:00:00Z" },
                { "kind": "weekly_all", "percent": 12.0 }
            ]
        });
        let claude_limits = parse_claude_limits(&claude);
        assert_eq!(claude_limits.len(), 2);
        assert!((claude_limits[0].used_percent - 34.5).abs() < 0.1);

        // MiniMax window parser
        let mm: Value = serde_json::json!({
            "current_interval_remaining_percent": 65.0,
            "end_time": 1800000000000i64
        });
        let mm_win = parse_minimax_window(&mm, "current_interval", "5h", "end_time").unwrap();
        assert!((mm_win.used_percent - 35.0).abs() < 0.1);
    }

    #[tokio::test]
    async fn test_discover_all_auto_quotas_live() {
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(10))
            .build()
            .unwrap();
        let loopback = build_loopback_tls_client();
        let state = AutoQuotaState::default();
        let start = std::time::Instant::now();
        let snaps = discover_all_auto_quotas(&client, &loopback, &state).await;
        println!(
            "Auto-discovered AI quotas ({}) in {:?}: {:#?}",
            snaps.len(),
            start.elapsed(),
            snaps
        );
    }
}
