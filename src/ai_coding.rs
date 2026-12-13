//! Live AI Coding Session Detector & Remote Approval Bridge.
//!
//! - Auto-detects active/recent local AI coding tools on Windows:
//!   Ollama (`127.0.0.1:11434/api/ps`), Antigravity, Claude Code, Codex CLI, Cursor, Cline/Roo.
//! - Provides a Remote AI Approval queue (`POST /api/ai-approval`) so local AI agent hooks
//!   can ask the phone for Allow / Deny / Always Allow / Reply in real time.

use crate::protocol::{AiApprovalRequest, AiChatTurn, AiCodingSession, AiModelOption, AiPromptResult};
use chrono::Local;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime};
use tokio::sync::{oneshot, watch};

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

#[derive(Debug, Clone, Default)]
pub struct AiCodingSnapshot {
    pub sessions: Vec<AiCodingSession>,
    pub approvals: Vec<AiApprovalRequest>,
    pub prompts: Vec<AiPromptResult>,
    pub hooks_status: String,
    pub available_models: Vec<AiModelOption>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct IncomingApprovalPayload {
    pub tool: Option<String>,
    pub title: String,
    pub detail: Option<String>,
    pub wait_for_decision: Option<bool>,
}

#[derive(Debug, Clone, Serialize)]
pub struct ApprovalDecisionResponse {
    pub id: String,
    pub decision: String,
    pub reply_text: Option<String>,
}

pub struct AiCodingManager {
    sessions: Arc<Mutex<Vec<AiCodingSession>>>,
    approvals: Arc<Mutex<Vec<AiApprovalRequest>>>,
    prompts: Arc<Mutex<Vec<AiPromptResult>>>,
    hooks_status: Arc<Mutex<String>>,
    available_models: Arc<Mutex<Vec<AiModelOption>>>,
    waiters: Arc<Mutex<HashMap<String, oneshot::Sender<ApprovalDecisionResponse>>>>,
    running_tasks: Arc<Mutex<HashMap<String, tokio::task::AbortHandle>>>,
    pub tx: watch::Sender<AiCodingSnapshot>,
    pub rx: watch::Receiver<AiCodingSnapshot>,
}

impl AiCodingManager {
    pub fn new() -> Self {
        let initial_hooks = check_hooks_status();
        let initial_prompts = load_persisted_prompts();
        let (tx, rx) = watch::channel(AiCodingSnapshot {
            prompts: initial_prompts.clone(),
            hooks_status: initial_hooks.clone(),
            ..Default::default()
        });
        Self {
            sessions: Arc::new(Mutex::new(Vec::new())),
            approvals: Arc::new(Mutex::new(Vec::new())),
            prompts: Arc::new(Mutex::new(initial_prompts)),
            hooks_status: Arc::new(Mutex::new(initial_hooks)),
            available_models: Arc::new(Mutex::new(Vec::new())),
            waiters: Arc::new(Mutex::new(HashMap::new())),
            running_tasks: Arc::new(Mutex::new(HashMap::new())),
            tx,
            rx,
        }
    }

    pub fn snapshot(&self) -> AiCodingSnapshot {
        let mut sessions = self.sessions.lock().unwrap().clone();
        if sessions.is_empty() {
            // Instant synchronous fallback on first request before background loop ticks
            sessions = detect_local_ai_tools();
            *self.sessions.lock().unwrap() = sessions.clone();
        }
        AiCodingSnapshot {
            sessions,
            approvals: self.approvals.lock().unwrap().clone(),
            prompts: self.prompts.lock().unwrap().clone(),
            hooks_status: self.hooks_status.lock().unwrap().clone(),
            available_models: self.available_models.lock().unwrap().clone(),
        }
    }

    fn publish(&self) {
        let snap = self.snapshot();
        let _ = self.tx.send(snap);
    }

    pub fn spawn_detector_loop(self: &Arc<Self>) {
        let mgr = self.clone();
        tokio::spawn(async move {
            let client = reqwest::Client::builder()
                .timeout(Duration::from_millis(900))
                .build()
                .unwrap_or_else(|_| reqwest::Client::new());

            let mut agy_models_loaded = false;
            loop {
                let detected = detect_all_sessions(&client).await;
                *mgr.sessions.lock().unwrap() = detected;
                if !agy_models_loaded || mgr.available_models.lock().unwrap().is_empty() {
                    let models = discover_available_models(&client).await;
                    if !models.is_empty() {
                        *mgr.available_models.lock().unwrap() = models;
                        agy_models_loaded = true;
                    }
                }
                mgr.publish();
                tokio::time::sleep(Duration::from_secs(8)).await;
            }
        });
    }

    pub fn create_approval(
        &self,
        payload: IncomingApprovalPayload,
    ) -> (AiApprovalRequest, oneshot::Receiver<ApprovalDecisionResponse>) {
        let id = format!("apr-{}", chrono::Utc::now().timestamp_millis());
        let req = AiApprovalRequest {
            id: id.clone(),
            tool: payload.tool.unwrap_or_else(|| "AI Agent".into()),
            title: payload.title,
            detail: payload.detail.unwrap_or_default(),
            created_at: Local::now().format("%H:%M:%S").to_string(),
        };
        let (tx, rx) = oneshot::channel();
        self.waiters.lock().unwrap().insert(id, tx);
        self.approvals.lock().unwrap().insert(0, req.clone());
        self.publish();
        (req, rx)
    }

    pub fn resolve_approval(&self, id: &str, decision: &str, reply_text: Option<String>) -> bool {
        let mut list = self.approvals.lock().unwrap();
        let before = list.len();
        list.retain(|a| a.id != id);
        let removed = list.len() != before;
        drop(list);

        if let Some(tx) = self.waiters.lock().unwrap().remove(id) {
            let _ = tx.send(ApprovalDecisionResponse {
                id: id.to_string(),
                decision: decision.to_string(),
                reply_text,
            });
        }
        if removed {
            self.publish();
        }
        removed
    }

    pub fn install_hooks(&self, port: u16) -> String {
        let status = install_universal_ai_hooks(port);
        *self.hooks_status.lock().unwrap() = status.clone();
        self.publish();
        status
    }

    pub fn delete_prompt(&self, id: &str) {
        let mut list = self.prompts.lock().unwrap();
        let before = list.len();
        list.retain(|p| p.id != id);
        let removed = list.len() != before;
        let snapshot = if removed { Some(list.clone()) } else { None };
        drop(list);
        if let Some(s) = snapshot {
            save_persisted_prompts(&s);
            let _ = fs::remove_file(ai_chat_md_path(id));
            self.publish();
        }
    }

    pub fn clear_prompts(&self) {
        let mut list = self.prompts.lock().unwrap();
        let had_any = !list.is_empty();
        list.clear();
        drop(list);
        if had_any {
            save_persisted_prompts(&[]);
            self.publish();
        }
    }

    pub fn stop_prompt(&self, id: &str) {
        if let Some(handle) = self.running_tasks.lock().unwrap().remove(id) {
            handle.abort();
        }
        let mut updated = false;
        let updated_item = {
            let mut list = self.prompts.lock().unwrap();
            let mut cloned = None;
            if let Some(item) = list.iter_mut().find(|p| p.id == id && p.status == "running") {
                item.status = "error".into();
                item.summary = "Stopped by user".into();
                item.raw_output = "Stopped by user".into();
                item.turns.push(AiChatTurn {
                    role: "error".into(),
                    text: "Stopped by user".into(),
                    summary: "Stopped by user".into(),
                    attachments: Vec::new(),
                    duration_ms: 0,
                    timestamp: Local::now().format("%H:%M:%S").to_string(),
                });
                updated = true;
                cloned = Some(item.clone());
            }
            if updated {
                save_persisted_prompts(&list);
            }
            cloned
        };
        if let Some(item) = updated_item {
            write_chat_markdown(&item);
            self.publish();
        }
    }

    pub fn spawn_ai_prompt(
        self: &Arc<Self>,
        tool: String,
        prompt: String,
        cwd: Option<String>,
        model: Option<String>,
        effort: Option<String>,
        attachments: Vec<String>,
        reply_to_id: Option<String>,
    ) {
        let trimmed = prompt.trim().to_string();
        if trimmed.is_empty() && attachments.is_empty() {
            return;
        }
        let effective_display_prompt = if trimmed.is_empty() {
            "Analyze the attached file(s) and summarize key details.".to_string()
        } else {
            trimmed
        };
        let eff_norm = normalize_effort(effort.as_deref());
        let model_opt = model
            .map(|m| m.trim().to_string())
            .filter(|m| !m.is_empty() && !m.eq_ignore_ascii_case("auto") && !m.eq_ignore_ascii_case("default"));
        let attachment_names: Vec<String> = attachments
            .iter()
            .map(|p| {
                Path::new(p)
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or(p)
                    .to_string()
            })
            .collect();
        let now_str = Local::now().format("%H:%M:%S").to_string();

        // Check if continuing an existing chat thread via `reply_to_id`
        let (id, resolved_tool, initial_model, resume_conv_id, prior_turns) = {
            let mut list = self.prompts.lock().unwrap();
            if let Some(ref target_id) = reply_to_id {
                if let Some(pos) = list.iter().position(|p| &p.id == target_id) {
                    let mut existing = list.remove(pos);
                    // Backfill turns for legacy single-turn items created before threading
                    if existing.turns.is_empty() && !existing.prompt.is_empty() {
                        existing.turns.push(AiChatTurn {
                            role: "user".into(),
                            text: existing.prompt.clone(),
                            summary: existing.prompt.clone(),
                            attachments: existing.attachments.clone(),
                            duration_ms: 0,
                            timestamp: existing.created_at.clone(),
                        });
                        if !existing.raw_output.is_empty() || !existing.summary.is_empty() {
                            existing.turns.push(AiChatTurn {
                                role: if existing.status == "error" { "error" } else { "assistant" }.into(),
                                text: if existing.raw_output.is_empty() { existing.summary.clone() } else { existing.raw_output.clone() },
                                summary: existing.summary.clone(),
                                attachments: Vec::new(),
                                duration_ms: existing.duration_ms,
                                timestamp: existing.created_at.clone(),
                            });
                        }
                    }
                    let prior = existing.turns.clone();
                    let r_tool = if tool.eq_ignore_ascii_case("auto") || tool.trim().is_empty() {
                        existing.tool.clone()
                    } else {
                        resolve_prompt_tool(&tool)
                    };
                    let r_model = model_opt
                        .as_deref()
                        .map(prettify_model_id)
                        .unwrap_or_else(|| {
                            if existing.model.is_empty() {
                                default_model_label(&r_tool)
                            } else {
                                existing.model.clone()
                            }
                        });
                    let conv_id = existing.conversation_id.clone();

                    existing.tool = r_tool.clone();
                    existing.model = r_model.clone();
                    existing.effort = effort_display(&eff_norm).to_string();
                    existing.prompt = effective_display_prompt.clone();
                    existing.status = "running".into();
                    existing.summary = format!("Replying on {} ({})...", r_model, effort_display(&eff_norm));
                    existing.created_at = now_str.clone();
                    if !attachment_names.is_empty() {
                        existing.attachments.extend(attachment_names.clone());
                    }
                    existing.turns.push(AiChatTurn {
                        role: "user".into(),
                        text: effective_display_prompt.clone(),
                        summary: effective_display_prompt.clone(),
                        attachments: attachment_names.clone(),
                        duration_ms: 0,
                        timestamp: now_str.clone(),
                    });
                    let tid = existing.id.clone();
                    list.insert(0, existing);
                    save_persisted_prompts(&list);
                    (tid, r_tool, r_model, conv_id, prior)
                } else {
                    let tid = format!("prm-{}", chrono::Utc::now().timestamp_millis());
                    let r_tool = resolve_prompt_tool(&tool);
                    let r_model = model_opt
                        .as_deref()
                        .map(prettify_model_id)
                        .unwrap_or_else(|| default_model_label(&r_tool));
                    let entry = AiPromptResult {
                        id: tid.clone(),
                        tool: r_tool.clone(),
                        model: r_model.clone(),
                        effort: effort_display(&eff_norm).to_string(),
                        prompt: effective_display_prompt.clone(),
                        status: "running".into(),
                        summary: format!("Running on {} ({})...", r_model, effort_display(&eff_norm)),
                        raw_output: String::new(),
                        duration_ms: 0,
                        created_at: now_str.clone(),
                        stored_at: ai_chat_md_path(&tid).to_string_lossy().to_string(),
                        attachments: attachment_names.clone(),
                        conversation_id: None,
                        turns: vec![AiChatTurn {
                            role: "user".into(),
                            text: effective_display_prompt.clone(),
                            summary: effective_display_prompt.clone(),
                            attachments: attachment_names,
                            duration_ms: 0,
                            timestamp: now_str,
                        }],
                    };
                    list.insert(0, entry);
                    list.truncate(30);
                    save_persisted_prompts(&list);
                    (tid, r_tool, r_model, None, Vec::new())
                }
            } else {
                let tid = format!("prm-{}", chrono::Utc::now().timestamp_millis());
                let r_tool = resolve_prompt_tool(&tool);
                let r_model = model_opt
                    .as_deref()
                    .map(prettify_model_id)
                    .unwrap_or_else(|| default_model_label(&r_tool));
                let entry = AiPromptResult {
                    id: tid.clone(),
                    tool: r_tool.clone(),
                    model: r_model.clone(),
                    effort: effort_display(&eff_norm).to_string(),
                    prompt: effective_display_prompt.clone(),
                    status: "running".into(),
                    summary: format!("Running on {} ({})...", r_model, effort_display(&eff_norm)),
                    raw_output: String::new(),
                    duration_ms: 0,
                    created_at: now_str.clone(),
                    stored_at: ai_chat_md_path(&tid).to_string_lossy().to_string(),
                    attachments: attachment_names.clone(),
                    conversation_id: None,
                    turns: vec![AiChatTurn {
                        role: "user".into(),
                        text: effective_display_prompt.clone(),
                        summary: effective_display_prompt.clone(),
                        attachments: attachment_names,
                        duration_ms: 0,
                        timestamp: now_str,
                    }],
                };
                list.insert(0, entry);
                list.truncate(30);
                save_persisted_prompts(&list);
                (tid, r_tool, r_model, None, Vec::new())
            }
        };
        self.publish();

        let mgr = self.clone();
        let task_id = id.clone();
        let join = tokio::spawn(async move {
            let started = Instant::now();
            let result = execute_ai_prompt(
                &mgr,
                &resolved_tool,
                &effective_display_prompt,
                cwd.as_deref(),
                model_opt.as_deref(),
                &eff_norm,
                &attachments,
                resume_conv_id.as_deref(),
                &prior_turns,
            )
            .await;
            let elapsed = started.elapsed().as_millis() as u64;
            mgr.running_tasks.lock().unwrap().remove(&task_id);

            let (status, summary, raw_output, used_model, used_effort, new_conv_id) = match result {
                Ok((raw, m, e, cid)) => {
                    let clean = strip_ansi(&raw);
                    let sum = summarize_ai_output(&clean);
                    let capped_raw = truncate_chars(&clean, 8000);
                    ("done".to_string(), sum, capped_raw, m, e, cid)
                }
                Err(err) => (
                    "error".to_string(),
                    err.clone(),
                    err,
                    initial_model,
                    effort_display(&eff_norm).to_string(),
                    resume_conv_id,
                ),
            };

            let updated_item = {
                let mut list = mgr.prompts.lock().unwrap();
                let mut cloned_item = None;
                if let Some(item) = list.iter_mut().find(|p| p.id == task_id) {
                    item.status = status.clone();
                    item.summary = summary.clone();
                    item.raw_output = raw_output.clone();
                    item.model = used_model;
                    item.effort = used_effort;
                    item.duration_ms = elapsed;
                    if new_conv_id.is_some() {
                        item.conversation_id = new_conv_id;
                    }
                    item.turns.push(AiChatTurn {
                        role: if status == "error" { "error" } else { "assistant" }.into(),
                        text: raw_output,
                        summary,
                        attachments: Vec::new(),
                        duration_ms: elapsed,
                        timestamp: Local::now().format("%H:%M:%S").to_string(),
                    });
                    cloned_item = Some(item.clone());
                }
                save_persisted_prompts(&list);
                cloned_item
            };
            if let Some(item) = updated_item {
                write_chat_markdown(&item);
            }
            mgr.publish();
        });
        self.running_tasks
            .lock()
            .unwrap()
            .insert(id, join.abort_handle());
    }
}

fn format_ago(modified: SystemTime) -> (u64, String) {
    let secs = SystemTime::now()
        .duration_since(modified)
        .map(|d| d.as_secs())
        .unwrap_or(999_999);
    let label = if secs < 60 {
        format!("{}s ago", secs)
    } else if secs < 3600 {
        format!("{}m ago", secs / 60)
    } else if secs < 86_400 {
        format!("{}h ago", secs / 3600)
    } else {
        format!("{}d ago", secs / 86_400)
    };
    (secs, label)
}

fn latest_mtime_in_dir(dir: &Path, max_depth: u8) -> Option<(SystemTime, PathBuf)> {
    if max_depth == 0 || !dir.is_dir() {
        return None;
    }
    let mut best: Option<(SystemTime, PathBuf)> = None;
    let Ok(entries) = fs::read_dir(dir) else {
        return None;
    };
    for entry in entries.flatten().take(40) {
        let path = entry.path();
        if let Ok(meta) = entry.metadata() {
            if let Ok(mtime) = meta.modified() {
                if best.as_ref().map(|(t, _)| mtime > *t).unwrap_or(true) {
                    best = Some((mtime, path.clone()));
                }
            }
            if meta.is_dir() && max_depth > 1 {
                if let Some((sub_t, sub_p)) = latest_mtime_in_dir(&path, max_depth - 1) {
                    if best.as_ref().map(|(t, _)| sub_t > *t).unwrap_or(true) {
                        best = Some((sub_t, sub_p));
                    }
                }
            }
        }
    }
    best
}

async fn detect_all_sessions(client: &reqwest::Client) -> Vec<AiCodingSession> {
    let mut out = Vec::new();

    // 1. Ollama local runtime (http://127.0.0.1:11434/api/ps)
    if let Ok(resp) = client.get("http://127.0.0.1:11434/api/ps").send().await {
        if resp.status().is_success() {
            if let Ok(json) = resp.json::<Value>().await {
                if let Some(models) = json.get("models").and_then(|v| v.as_array()) {
                    if models.is_empty() {
                        out.push(AiCodingSession {
                            id: "ollama-idle".into(),
                            tool: "Ollama".into(),
                            title: "Local LLM Server".into(),
                            model: "Idle (0 loaded)".into(),
                            status: "idle".into(),
                            detail: "127.0.0.1:11434".into(),
                            updated_ago: "now".into(),
                        });
                    } else {
                        for m in models {
                            let name = m.get("name").and_then(|v| v.as_str()).unwrap_or("model");
                            let vram_mb = m
                                .get("size_vram")
                                .and_then(|v| v.as_u64())
                                .map(|b| b / (1024 * 1024))
                                .unwrap_or(0);
                            out.push(AiCodingSession {
                                id: format!("ollama-{}", name),
                                tool: "Ollama".into(),
                                title: name.to_string(),
                                model: name.to_string(),
                                status: "active".into(),
                                detail: format!("{} MB VRAM", vram_mb),
                                updated_ago: "now".into(),
                            });
                        }
                    }
                }
            }
        }
    }

    // 1b. LM Studio / llama-swap OpenAI-compatible local servers (1234 / 8080)
    for (port, label) in [(1234u16, "LM Studio"), (8080u16, "llama-swap")] {
        let url = format!("http://127.0.0.1:{}/v1/models", port);
        if let Ok(resp) = client.get(&url).send().await {
            if resp.status().is_success() {
                if let Ok(json) = resp.json::<Value>().await {
                    let count = json
                        .get("data")
                        .and_then(|v| v.as_array())
                        .map(|a| a.len())
                        .unwrap_or(0);
                    let first_model = json
                        .pointer("/data/0/id")
                        .and_then(|v| v.as_str())
                        .unwrap_or("Local Model");
                    out.push(AiCodingSession {
                        id: format!("local-llm-{}", port),
                        tool: label.into(),
                        title: first_model.into(),
                        model: format!("{} model(s)", count),
                        status: "active".into(),
                        detail: format!("127.0.0.1:{}", port),
                        updated_ago: "now".into(),
                    });
                }
            }
        }
    }

    // 2. Local running AI processes + filesystem session detection
    let fs_sessions = tokio::task::spawn_blocking(detect_local_ai_tools)
        .await
        .unwrap_or_default();
    for s in fs_sessions {
        if !out.iter().any(|existing| existing.tool == s.tool) {
            out.push(s);
        }
    }
    out
}

pub fn detect_local_ai_tools() -> Vec<AiCodingSession> {
    let mut list = Vec::new();
    let mut seen_tools: std::collections::HashSet<String> = std::collections::HashSet::new();

    // A. Live running AI coding & agent processes via sysinfo
    let mut sys = sysinfo::System::new();
    sys.refresh_processes(sysinfo::ProcessesToUpdate::All, true);

    let process_rules: &[(&str, &str, &str)] = &[
        ("antigravity", "Antigravity", "Gemini / Agent"),
        ("claude", "Claude Code", "Claude"),
        ("codex", "Codex", "OpenAI Codex"),
        ("cursor", "Cursor", "Cursor IDE"),
        ("windsurf", "Windsurf", "Windsurf IDE"),
        ("qwen", "Qwen Code", "Qwen"),
        ("ollama", "Ollama", "Local LLM"),
        ("llama-server", "llama.cpp", "Local LLM"),
        ("lm studio", "LM Studio", "Local LLM"),
        ("code", "VS Code", "IDE / Extensions"),
    ];

    for (needle, tool, model) in process_rules {
        let mut count = 0usize;
        let mut total_mem_mb: u64 = 0;
        for proc_ in sys.processes().values() {
            let pname = proc_.name().to_string_lossy().to_lowercase();
            let stem = pname.strip_suffix(".exe").unwrap_or(&pname);
            let matched = if *needle == "code" {
                stem == "code"
            } else {
                stem.contains(needle)
            };
            if matched {
                count += 1;
                total_mem_mb += proc_.memory() / (1024 * 1024);
            }
        }
        if count > 0 {
            seen_tools.insert(tool.to_string());
            list.push(AiCodingSession {
                id: format!("proc-{}", needle),
                tool: tool.to_string(),
                title: format!("Running ({} proc)", count),
                model: model.to_string(),
                status: "active".into(),
                detail: format!("{} MB RAM", total_mem_mb),
                updated_ago: "live".into(),
            });
        }
    }

    // B. Recent local workspace / session directories for tools not currently running
    let home = std::env::var_os("USERPROFILE").map(PathBuf::from);
    let appdata = std::env::var_os("APPDATA").map(PathBuf::from);

    if let Some(ref h) = home {
        if !seen_tools.contains("Antigravity") {
            let agy_brain = h.join(".gemini").join("antigravity").join("brain");
            if let Some((mtime, path)) = latest_mtime_in_dir(&agy_brain, 2) {
                let (secs, ago) = format_ago(mtime);
                let name = path
                    .file_name()
                    .and_then(|s| s.to_str())
                    .unwrap_or("Session")
                    .chars()
                    .take(12)
                    .collect::<String>();
                list.push(AiCodingSession {
                    id: "agy-local".into(),
                    tool: "Antigravity".into(),
                    title: format!("Conversation {}", name),
                    model: "Gemini / Agent".into(),
                    status: if secs < 180 { "active" } else { "recent" }.into(),
                    detail: "Local workspace".into(),
                    updated_ago: ago,
                });
            }
        }

        if !seen_tools.contains("Claude Code") {
            let claude_dir = h.join(".claude").join("projects");
            if let Some((mtime, _)) = latest_mtime_in_dir(&claude_dir, 2) {
                let (secs, ago) = format_ago(mtime);
                list.push(AiCodingSession {
                    id: "claude-code".into(),
                    tool: "Claude Code".into(),
                    title: "CLI Session".into(),
                    model: "Claude".into(),
                    status: if secs < 180 { "active" } else { "recent" }.into(),
                    detail: "~/.claude/projects".into(),
                    updated_ago: ago,
                });
            }
        }

        if !seen_tools.contains("Codex") {
            let codex_dir = h.join(".codex").join("sessions");
            if let Some((mtime, _)) = latest_mtime_in_dir(&codex_dir, 2) {
                let (secs, ago) = format_ago(mtime);
                list.push(AiCodingSession {
                    id: "codex-cli".into(),
                    tool: "Codex".into(),
                    title: "Codex CLI".into(),
                    model: "OpenAI Codex".into(),
                    status: if secs < 180 { "active" } else { "recent" }.into(),
                    detail: "~/.codex/sessions".into(),
                    updated_ago: ago,
                });
            }
        }
    }

    if let Some(ref ad) = appdata {
        if !seen_tools.contains("Cursor") {
            let cursor_dir = ad.join("Cursor").join("User").join("workspaceStorage");
            if let Some((mtime, _)) = latest_mtime_in_dir(&cursor_dir, 1) {
                let (secs, ago) = format_ago(mtime);
                list.push(AiCodingSession {
                    id: "cursor-ide".into(),
                    tool: "Cursor".into(),
                    title: "Cursor IDE".into(),
                    model: "Editor".into(),
                    status: if secs < 300 { "active" } else { "recent" }.into(),
                    detail: "Workspace active".into(),
                    updated_ago: ago,
                });
            }
        }

        let cline_dir = ad
            .join("Code")
            .join("User")
            .join("globalStorage")
            .join("saoudrizwan.claude-dev");
        if let Some((mtime, _)) = latest_mtime_in_dir(&cline_dir, 2) {
            let (secs, ago) = format_ago(mtime);
            list.push(AiCodingSession {
                id: "cline-ext".into(),
                tool: "Cline".into(),
                title: "VS Code Agent".into(),
                model: "Cline".into(),
                status: if secs < 300 { "active" } else { "recent" }.into(),
                detail: "VS Code extension".into(),
                updated_ago: ago,
            });
        }
    }

    list
}

// ============================================================================
// Universal AI Hook Bridge & Auto-Installer
// ============================================================================

fn hooks_dir() -> PathBuf {
    #[cfg(windows)]
    if let Ok(la) = std::env::var("LOCALAPPDATA") {
        return PathBuf::from(la).join("OneControll").join("hooks");
    }
    directories::BaseDirs::new()
        .map(|b| b.data_local_dir().join("OneControll").join("hooks"))
        .unwrap_or_else(|| PathBuf::from(".onecontroll-hooks"))
}

pub fn check_hooks_status() -> String {
    let script = hooks_dir().join("onecontroll_ai_hook.ps1");
    if !script.is_file() {
        return "Not installed — tap Install Hooks".into();
    }
    let mut active = vec!["Universal CLI"];
    if let Some(h) = directories::BaseDirs::new().map(|b| b.home_dir().to_path_buf()) {
        if let Ok(raw) = fs::read_to_string(h.join(".claude").join("settings.json")) {
            if raw.contains("onecontroll_ai_hook.ps1") {
                active.push("Claude Code");
            }
        }
        if let Ok(raw) = fs::read_to_string(h.join(".cursor").join("hooks.json")) {
            if raw.contains("onecontroll_ai_hook.ps1") {
                active.push("Cursor");
            }
        }
    }
    format!("Installed: {}", active.join(", "))
}

pub fn install_universal_ai_hooks(port: u16) -> String {
    let dir = hooks_dir();
    if let Err(e) = fs::create_dir_all(&dir) {
        return format!("Install failed: {}", e);
    }

    // 1. PowerShell universal hook script (works for Claude Code PreToolUse/Notification,
    //    Cursor beforeShellExecution/beforeMCPExecution, or generic CLI invocation)
    let ps1_path = dir.join("onecontroll_ai_hook.ps1");
    let ps1_body = format!(
        r#"param(
    [string]$Tool = "AI Agent",
    [string]$Title = "",
    [string]$Detail = ""
)
$ErrorActionPreference = "SilentlyContinue"
$stdinText = ""
if ([Console]::IsInputRedirected) {{
    $stdinText = [Console]::In.ReadToEnd()
}}
$hookEvent = ""
if ($stdinText -and $stdinText.Trim().StartsWith("{{")) {{
    try {{
        $j = $stdinText | ConvertFrom-Json
        if ($j.hook_event_name) {{ $hookEvent = [string]$j.hook_event_name }}
        if ($j.tool_name) {{
            if (-not $Title) {{ $Title = "Run $($j.tool_name)?" }}
            if (-not $Detail -and $j.tool_input) {{
                $Detail = ($j.tool_input | ConvertTo-Json -Compress -Depth 3)
                if ($Detail.Length -gt 280) {{ $Detail = $Detail.Substring(0, 280) + "..." }}
            }}
        }}
        if ($j.message -and -not $Title) {{ $Title = [string]$j.message }}
        if ($j.command -and -not $Title) {{
            $Title = "Execute shell command?"
            $Detail = [string]$j.command
        }}
    }} catch {{}}
}}
if (-not $Title) {{ $Title = "AI needs your input" }}
$payload = @{{
    tool = $Tool
    title = $Title
    detail = $Detail
    wait_for_decision = $true
}} | ConvertTo-Json -Compress
try {{
    $resp = Invoke-RestMethod -Uri "http://127.0.0.1:{port}/api/ai-approval" -Method Post -ContentType "application/json" -Body $payload -TimeoutSec 300
    $dec = [string]$resp.decision
    $reply = [string]$resp.reply_text
    if ($hookEvent -eq "PreToolUse") {{
        $perm = if ($dec -eq "allow" -or $dec -eq "always_allow") {{ "allow" }} else {{ "deny" }}
        $reason = if ($reply) {{ $reply }} elseif ($perm -eq "deny") {{ "Rejected from OneControll phone" }} else {{ "Approved from OneControll phone" }}
        @{{
            hookSpecificOutput = @{{
                hookEventName = "PreToolUse"
                permissionDecision = $perm
                permissionDecisionReason = $reason
            }}
        }} | ConvertTo-Json -Compress -Depth 4
    }} else {{
        $resp | ConvertTo-Json -Compress
    }}
}} catch {{
    # If OneControll host is not running, do not block the AI tool
    exit 0
}}
"#,
        port = port
    );
    if let Err(e) = fs::write(&ps1_path, ps1_body) {
        return format!("Failed writing hook script: {}", e);
    }

    // 2. Universal CLI wrapper (onecontroll-ask.cmd) for any script or agent
    let cmd_path = dir.join("onecontroll-ask.cmd");
    let cmd_body = format!(
        "@echo off\r\npowershell -NoProfile -ExecutionPolicy Bypass -File \"{}\" -Tool \"%~1\" -Title \"%~2\" -Detail \"%~3\"\r\n",
        ps1_path.display()
    );
    let _ = fs::write(&cmd_path, cmd_body);

    let ps_cmd_claude = format!(
        "powershell -NoProfile -ExecutionPolicy Bypass -File \"{}\" -Tool \"Claude Code\"",
        ps1_path.display()
    );
    let ps_cmd_cursor = format!(
        "powershell -NoProfile -ExecutionPolicy Bypass -File \"{}\" -Tool \"Cursor\"",
        ps1_path.display()
    );

    let mut installed = vec!["Universal CLI"];

    // 3. Merge into Claude Code (~/.claude/settings.json) if ~/.claude exists
    if let Some(home) = directories::BaseDirs::new().map(|b| b.home_dir().to_path_buf()) {
        let claude_dir = home.join(".claude");
        if claude_dir.is_dir() {
            let settings_path = claude_dir.join("settings.json");
            let mut root: Value = fs::read_to_string(&settings_path)
                .ok()
                .and_then(|s| serde_json::from_str(&s).ok())
                .unwrap_or_else(|| json!({}));
            if let Some(obj) = root.as_object_mut() {
                let hooks = obj
                    .entry("hooks")
                    .or_insert_with(|| json!({}));
                if let Some(hobj) = hooks.as_object_mut() {
                    let notif = hobj
                        .entry("Notification")
                        .or_insert_with(|| json!([]));
                    if let Some(arr) = notif.as_array_mut() {
                        let already = arr.iter().any(|e| e.to_string().contains("onecontroll_ai_hook.ps1"));
                        if !already {
                            arr.push(json!({
                                "matcher": "",
                                "hooks": [{
                                    "type": "command",
                                    "command": ps_cmd_claude
                                }]
                            }));
                        }
                    }
                }
            }
            if let Ok(pretty) = serde_json::to_string_pretty(&root) {
                if fs::write(&settings_path, pretty).is_ok() {
                    installed.push("Claude Code");
                }
            }
        }

        // 4. Merge into Cursor (~/.cursor/hooks.json) if ~/.cursor exists
        let cursor_dir = home.join(".cursor");
        if cursor_dir.is_dir() {
            let hooks_path = cursor_dir.join("hooks.json");
            let mut root: Value = fs::read_to_string(&hooks_path)
                .ok()
                .and_then(|s| serde_json::from_str(&s).ok())
                .unwrap_or_else(|| json!({ "version": 1, "hooks": {} }));
            if let Some(hobj) = root.get_mut("hooks").and_then(|v| v.as_object_mut()) {
                let shell = hobj
                    .entry("beforeShellExecution")
                    .or_insert_with(|| json!([]));
                if let Some(arr) = shell.as_array_mut() {
                    let already = arr.iter().any(|e| e.to_string().contains("onecontroll_ai_hook.ps1"));
                    if !already {
                        arr.push(json!({ "command": ps_cmd_cursor }));
                    }
                }
            }
            if let Ok(pretty) = serde_json::to_string_pretty(&root) {
                if fs::write(&hooks_path, pretty).is_ok() {
                    installed.push("Cursor");
                }
            }
        }
    }

    format!("Installed: {}", installed.join(", "))
}

// ============================================================================
// Remote AI Command / Prompt Runner & Summarizer
// ============================================================================

fn find_cli_binary(names: &[&str]) -> Option<PathBuf> {
    if let Some(path_env) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&path_env) {
            for name in names {
                let cand = dir.join(name);
                if cand.is_file() {
                    return Some(cand);
                }
            }
        }
    }
    if names.iter().any(|n| n.starts_with("agy")) {
        if let Some(home) = directories::BaseDirs::new().map(|b| b.home_dir().to_path_buf()) {
            let cand = home.join(".gemini").join("bin").join(if cfg!(windows) { "agy.exe" } else { "agy" });
            if cand.is_file() {
                return Some(cand);
            }
        }
    }
    None
}

fn resolve_prompt_tool(requested: &str) -> String {
    match requested.to_lowercase().as_str() {
        "antigravity" | "agy" => "Antigravity".into(),
        "claude" | "claude code" => "Claude Code".into(),
        "codex" => "Codex".into(),
        "ollama" => "Ollama".into(),
        _ => {
            // Auto: pick best installed CLI
            if find_cli_binary(&["agy.exe", "agy"]).is_some() {
                "Antigravity".into()
            } else if find_cli_binary(&["claude.exe", "claude.cmd", "claude"]).is_some() {
                "Claude Code".into()
            } else if find_cli_binary(&["codex.exe", "codex.cmd", "codex"]).is_some() {
                "Codex".into()
            } else {
                "Ollama".into()
            }
        }
    }
}

fn normalize_effort(raw: Option<&str>) -> String {
    match raw.map(|s| s.trim().to_lowercase()).as_deref() {
        Some("low") => "low".into(),
        Some("high") | Some("xhigh") | Some("max") => "high".into(),
        _ => "medium".into(),
    }
}

fn effort_display(eff: &str) -> &'static str {
    match eff {
        "low" => "Low",
        "high" => "High",
        _ => "Mid",
    }
}

fn read_agy_configured_model() -> String {
    if let Some(home) = directories::BaseDirs::new().map(|b| b.home_dir().to_path_buf()) {
        let candidates = [
            home.join(".gemini").join("antigravity-cli").join("settings.json"),
            home.join(".gemini").join("settings.json"),
        ];
        for p in candidates {
            if let Ok(raw) = fs::read_to_string(&p) {
                if let Ok(v) = serde_json::from_str::<Value>(&raw) {
                    if let Some(m) = v.get("model").and_then(|x| x.as_str()) {
                        return prettify_model_id(m);
                    }
                }
            }
        }
    }
    "Gemini 4 Neon".into()
}

fn prettify_model_id(raw: &str) -> String {
    let lower = raw.trim().to_lowercase();
    let base = lower
        .trim_end_matches("-xhigh")
        .trim_end_matches("-high")
        .trim_end_matches("-medium")
        .trim_end_matches("-mid")
        .trim_end_matches("-low");
    match base {
        "gemini-4-neon" => "Gemini 4 Neon".into(),
        "gemini-4-carbon" => "Gemini 4 Carbon".into(),
        "gemini-4-hydrogen" => "Gemini 4 Hydrogen".into(),
        "gemini-pro-orchestrator-neon" => "Orchestrator Neon".into(),
        "gemini-pro-orchestrator" => "Orchestrator Carbon".into(),
        "gemini-pro-orchestrator-argon" => "Orchestrator Argon".into(),
        "claude-opus-5-5" => "Claude Opus 5.5".into(),
        "claude-sonnet-5-5" => "Claude Sonnet 5.5".into(),
        _ => raw.trim().to_string(),
    }
}

fn default_model_label(tool: &str) -> String {
    match tool {
        "Antigravity" => read_agy_configured_model(),
        "Claude Code" => "Claude".into(),
        "Codex" => "Codex".into(),
        "Ollama" => "Ollama Local".into(),
        other => other.to_string(),
    }
}

async fn discover_available_models(client: &reqwest::Client) -> Vec<AiModelOption> {
    let mut out: Vec<AiModelOption> = Vec::new();
    let mut seen: std::collections::HashSet<(String, String)> = std::collections::HashSet::new();

    // 1. Antigravity CLI models (`agy models`)
    if let Some(exe) = find_cli_binary(&["agy.exe", "agy"]) {
        let mut cmd = tokio::process::Command::new(exe);
        cmd.arg("models")
            .env("AGY_CLI_DISABLE_AUTO_UPDATE", "true")
            .env("BROWSER", "false")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true);
        #[cfg(windows)]
        cmd.creation_flags(CREATE_NO_WINDOW);
        if let Ok(Ok(output)) = tokio::time::timeout(Duration::from_secs(10), cmd.output()).await {
            let text = String::from_utf8_lossy(&output.stdout);
            for line in text.lines() {
                let parts: Vec<&str> = line.split('\t').collect();
                if parts.len() >= 2 {
                    let raw_id = parts[0].trim();
                    let raw_label = parts[1].trim();
                    if raw_id.is_empty() || raw_label.is_empty() {
                        continue;
                    }
                    // Strip trailing effort suffix `(Low)` / `(Medium)` / `(High)` / `(XHigh)`
                    let base_id = strip_effort_suffix_id(raw_id);
                    let base_label = prettify_model_id(&base_id);
                    if seen.insert(("Antigravity".into(), base_id.clone())) {
                        out.push(AiModelOption {
                            id: base_id,
                            label: base_label,
                            tool: "Antigravity".into(),
                        });
                    }
                }
            }
        }
    }

    // 2. Ollama local models (`http://127.0.0.1:11434/api/tags`)
    if let Ok(resp) = client.get("http://127.0.0.1:11434/api/tags").send().await {
        if resp.status().is_success() {
            if let Ok(json) = resp.json::<Value>().await {
                if let Some(arr) = json.get("models").and_then(|v| v.as_array()) {
                    for m in arr {
                        if let Some(name) = m.get("name").and_then(|v| v.as_str()) {
                            if seen.insert(("Ollama".into(), name.to_string())) {
                                out.push(AiModelOption {
                                    id: name.to_string(),
                                    label: name.to_string(),
                                    tool: "Ollama".into(),
                                });
                            }
                        }
                    }
                }
            }
        }
    }

    out
}

fn strip_effort_suffix_id(raw: &str) -> String {
    let lower = raw.trim().to_lowercase();
    for suf in ["-xhigh", "-high", "-medium", "-mid", "-low"] {
        if let Some(stripped) = lower.strip_suffix(suf) {
            return stripped.to_string();
        }
    }
    lower
}

fn resolve_agy_model_flag(base_model: &str, effort: &str) -> String {
    let clean = strip_effort_suffix_id(base_model);
    if clean.starts_with("gemini-pro-orchestrator") {
        clean
    } else {
        let eff_suf = match effort {
            "low" => "low",
            "high" => "high",
            _ => "medium",
        };
        format!("{}-{}", clean, eff_suf)
    }
}

fn app_data_root() -> PathBuf {
    #[cfg(windows)]
    if let Ok(la) = std::env::var("LOCALAPPDATA") {
        return PathBuf::from(la).join("OneControll");
    }
    directories::BaseDirs::new()
        .map(|b| b.data_local_dir().join("OneControll"))
        .unwrap_or_else(|| PathBuf::from(".onecontroll"))
}

pub fn ai_prompts_json_path() -> PathBuf {
    app_data_root().join("ai_prompts.json")
}

pub fn ai_chats_dir() -> PathBuf {
    app_data_root().join("ai_chats")
}

pub fn ai_attachments_dir() -> PathBuf {
    app_data_root().join("ai_attachments")
}

fn ai_chat_md_path(id: &str) -> PathBuf {
    ai_chats_dir().join(format!("{}.md", id))
}

fn load_persisted_prompts() -> Vec<AiPromptResult> {
    let p = ai_prompts_json_path();
    fs::read_to_string(p)
        .ok()
        .and_then(|raw| serde_json::from_str::<Vec<AiPromptResult>>(&raw).ok())
        .unwrap_or_default()
}

fn save_persisted_prompts(prompts: &[AiPromptResult]) {
    let p = ai_prompts_json_path();
    if let Some(parent) = p.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(json) = serde_json::to_string_pretty(prompts) {
        let _ = fs::write(p, json);
    }
}

fn write_chat_markdown(item: &AiPromptResult) {
    let dir = ai_chats_dir();
    let _ = fs::create_dir_all(&dir);
    let conv_line = item
        .conversation_id
        .as_deref()
        .map(|c| format!("- **Conversation ID:** `{}`\n", c))
        .unwrap_or_default();
    let mut md = format!(
        "# OneControll AI Chat ({id})\n\n- **Tool:** {tool}\n- **Model:** {model} ({effort})\n- **Status:** {status}\n{conv}\n## Transcript\n\n",
        id = item.id,
        tool = item.tool,
        model = item.model,
        effort = item.effort,
        status = item.status,
        conv = conv_line,
    );
    if item.turns.is_empty() {
        md.push_str(&format!("### User ({})\n\n{}\n\n### Assistant\n\n{}\n", item.created_at, item.prompt, item.raw_output));
    } else {
        for turn in &item.turns {
            let heading = match turn.role.as_str() {
                "user" => format!("### User ({})", turn.timestamp),
                "error" => format!("### Error ({})", turn.timestamp),
                _ => format!("### Assistant ({}, {}ms)", turn.timestamp, turn.duration_ms),
            };
            md.push_str(&heading);
            md.push_str("\n\n");
            if !turn.attachments.is_empty() {
                md.push_str(&format!("_Attachments: {}_\n\n", turn.attachments.join(", ")));
            }
            md.push_str(&turn.text);
            md.push_str("\n\n");
        }
    }
    let _ = fs::write(ai_chat_md_path(&item.id), md);
}

fn encode_base64(bytes: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity((bytes.len() + 2) / 3 * 4);
    for chunk in bytes.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
        let triple = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((triple >> 18) & 0x3F) as usize] as char);
        out.push(TABLE[((triple >> 12) & 0x3F) as usize] as char);
        if chunk.len() > 1 {
            out.push(TABLE[((triple >> 6) & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
        if chunk.len() > 2 {
            out.push(TABLE[(triple & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
    }
    out
}

fn augment_prompt_with_attachments(prompt: &str, attachments: &[String]) -> String {
    if attachments.is_empty() {
        return prompt.to_string();
    }
    let mut s = String::from("Attached file(s) on this PC (inspect/read them directly before answering):\n");
    for path in attachments {
        s.push_str("- ");
        s.push_str(path);
        s.push('\n');
    }
    s.push_str("\nUser request:\n");
    s.push_str(prompt);
    s
}

fn build_context_prompt(prompt: &str, prior_turns: &[AiChatTurn]) -> String {
    if prior_turns.is_empty() {
        return prompt.to_string();
    }
    let mut s = String::from("Conversation history so far:\n");
    for t in prior_turns.iter().rev().take(6).rev() {
        let who = if t.role == "user" { "User" } else { "Assistant" };
        s.push_str(&format!("{}: {}\n", who, truncate_chars(&t.text, 600)));
    }
    s.push_str("\nFollow-up from User:\n");
    s.push_str(prompt);
    s
}

async fn execute_ai_prompt(
    mgr: &AiCodingManager,
    tool: &str,
    prompt: &str,
    cwd: Option<&str>,
    model: Option<&str>,
    effort: &str,
    attachments: &[String],
    resume_conv_id: Option<&str>,
    prior_turns: &[AiChatTurn],
) -> Result<(String, String, String, Option<String>), String> {
    let eff_label = effort_display(effort).to_string();
    let prompt_with_files = augment_prompt_with_attachments(prompt, attachments);
    match tool {
        "Antigravity" => {
            let exe = find_cli_binary(&["agy.exe", "agy"])
                .ok_or_else(|| "Antigravity CLI (agy) not found on PC".to_string())?;
            let model_name = model
                .map(prettify_model_id)
                .unwrap_or_else(read_agy_configured_model);
            let agy_model_flag = model.map(|m| resolve_agy_model_flag(m, effort));
            let (resp, denied, conv_id) = run_agy_once(
                &exe,
                &prompt_with_files,
                cwd,
                agy_model_flag.as_deref(),
                effort,
                resume_conv_id,
                !attachments.is_empty(),
                false,
            )
            .await?;
            let effective_cid = conv_id.or_else(|| resume_conv_id.map(str::to_string));
            if let Some(text) = resp {
                return Ok((text, model_name, eff_label, effective_cid));
            }
            if !denied.is_empty() {
                let actions_str = denied.join(", ");
                let (_, rx) = mgr.create_approval(IncomingApprovalPayload {
                    tool: Some("Antigravity".into()),
                    title: format!("Allow {}?", actions_str),
                    detail: Some(format!("Command: {}", truncate_chars(prompt, 160))),
                    wait_for_decision: Some(true),
                });
                let decision = tokio::time::timeout(Duration::from_secs(180), rx).await;
                match decision {
                    Ok(Ok(d)) if d.decision == "allow" || d.decision == "always_allow" || d.decision == "custom" => {
                        let effective_prompt = match d.reply_text.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                            Some(extra) => format!("{}\n\nAdditional instruction: {}", prompt_with_files, extra),
                            None => prompt_with_files.clone(),
                        };
                        let (resp2, denied2, conv_id2) = run_agy_once(
                            &exe,
                            &effective_prompt,
                            cwd,
                            agy_model_flag.as_deref(),
                            effort,
                            effective_cid.as_deref(),
                            !attachments.is_empty(),
                            true,
                        )
                        .await?;
                        let final_cid = conv_id2.or(effective_cid);
                        if let Some(text) = resp2 {
                            return Ok((text, model_name, eff_label, final_cid));
                        }
                        if !denied2.is_empty() {
                            return Err(format!("Blocked actions: {}", denied2.join(", ")));
                        }
                        return Err("Antigravity completed with no text response".into());
                    }
                    Ok(Ok(_)) => {
                        return Err(format!("Rejected on phone (needed: {})", actions_str));
                    }
                    _ => {
                        return Err(format!("Timed out waiting for phone approval ({})", actions_str));
                    }
                }
            }
            Err("Antigravity returned no text response".into())
        }
        "Claude Code" => {
            let exe = find_cli_binary(&["claude.exe", "claude.cmd", "claude"])
                .ok_or_else(|| "Claude Code CLI (claude) not found on PC".to_string())?;
            let mut cmd = tokio::process::Command::new(exe);
            cmd.args(["-p", &prompt_with_files, "--output-format", "json"]);
            if let Some(cid) = resume_conv_id {
                cmd.args(["--resume", cid]);
            }
            cmd.stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::piped())
                .kill_on_drop(true);
            if let Some(dir) = cwd.filter(|d| !d.trim().is_empty()) {
                cmd.current_dir(dir);
            }
            #[cfg(windows)]
            cmd.creation_flags(CREATE_NO_WINDOW);

            let out = tokio::time::timeout(Duration::from_secs(120), cmd.output())
                .await
                .map_err(|_| "Claude Code timed out (120s)".to_string())?
                .map_err(|e| format!("Failed to launch claude: {}", e))?;
            let stdout = String::from_utf8_lossy(&out.stdout).trim().to_string();
            if let Some(idx) = stdout.find('{') {
                if let Ok(json) = serde_json::from_str::<Value>(&stdout[idx..]) {
                    let used_model = json
                        .get("model")
                        .and_then(|v| v.as_str())
                        .map(prettify_model_id)
                        .unwrap_or_else(|| "Claude".into());
                    let sid = json
                        .get("session_id")
                        .and_then(|v| v.as_str())
                        .filter(|s| !s.is_empty())
                        .map(str::to_string)
                        .or_else(|| resume_conv_id.map(str::to_string));
                    if let Some(res) = json.get("result").and_then(|v| v.as_str()) {
                        return Ok((res.trim().to_string(), used_model, eff_label, sid));
                    }
                }
            }
            if !stdout.is_empty() {
                Ok((stdout, "Claude".into(), eff_label, resume_conv_id.map(str::to_string)))
            } else {
                let stderr = String::from_utf8_lossy(&out.stderr).trim().to_string();
                Err(if stderr.is_empty() { "Claude returned no output".into() } else { truncate_chars(&stderr, 300) })
            }
        }
        "Codex" => {
            let exe = find_cli_binary(&["codex.exe", "codex.cmd", "codex"])
                .ok_or_else(|| "Codex CLI (codex) not found on PC".to_string())?;
            let contextual = build_context_prompt(&prompt_with_files, prior_turns);
            let mut cmd = tokio::process::Command::new(exe);
            cmd.args(["exec", &contextual])
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::piped())
                .kill_on_drop(true);
            if let Some(dir) = cwd.filter(|d| !d.trim().is_empty()) {
                cmd.current_dir(dir);
            }
            #[cfg(windows)]
            cmd.creation_flags(CREATE_NO_WINDOW);

            let out = tokio::time::timeout(Duration::from_secs(120), cmd.output())
                .await
                .map_err(|_| "Codex timed out (120s)".to_string())?
                .map_err(|e| format!("Failed to launch codex: {}", e))?;
            let stdout = String::from_utf8_lossy(&out.stdout).trim().to_string();
            if !stdout.is_empty() {
                Ok((stdout, "Codex".into(), eff_label, None))
            } else {
                let stderr = String::from_utf8_lossy(&out.stderr).trim().to_string();
                Err(if stderr.is_empty() { "Codex returned no output".into() } else { truncate_chars(&stderr, 300) })
            }
        }
        _ => {
            // Ollama local HTTP API (supports vision images + multi-turn context)
            let client = reqwest::Client::builder()
                .timeout(Duration::from_secs(90))
                .build()
                .unwrap_or_else(|_| reqwest::Client::new());
            let selected_model = if let Some(m) = model {
                m.to_string()
            } else {
                match client.get("http://127.0.0.1:11434/api/tags").send().await {
                    Ok(r) if r.status().is_success() => r
                        .json::<Value>()
                        .await
                        .ok()
                        .and_then(|j| {
                            j.pointer("/models/0/name")
                                .and_then(|v| v.as_str())
                                .map(str::to_string)
                        })
                        .ok_or_else(|| "No Ollama models installed on PC".to_string())?,
                    _ => return Err("Ollama is not running on 127.0.0.1:11434".into()),
                }
            };
            let mut b64_images: Vec<String> = Vec::new();
            for p in attachments {
                let lower = p.to_lowercase();
                if lower.ends_with(".png")
                    || lower.ends_with(".jpg")
                    || lower.ends_with(".jpeg")
                    || lower.ends_with(".webp")
                {
                    if let Ok(bytes) = fs::read(p) {
                        b64_images.push(encode_base64(&bytes));
                    }
                }
            }
            let contextual = build_context_prompt(prompt, prior_turns);
            let mut body = json!({
                "model": selected_model,
                "prompt": contextual,
                "stream": false
            });
            if !b64_images.is_empty() {
                body["images"] = json!(b64_images);
            }
            let resp = client
                .post("http://127.0.0.1:11434/api/generate")
                .json(&body)
                .send()
                .await
                .map_err(|e| format!("Ollama error: {}", e))?;
            let json: Value = resp.json().await.map_err(|e| e.to_string())?;
            json.get("response")
                .and_then(|v| v.as_str())
                .map(|s| (s.trim().to_string(), selected_model, "Local".into(), None))
                .ok_or_else(|| "Empty Ollama response".to_string())
        }
    }
}

fn strip_ansi(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '\x1b' {
            if chars.peek() == Some(&'[') {
                chars.next();
                for ch in chars.by_ref() {
                    if ch.is_ascii_alphabetic() {
                        break;
                    }
                }
            }
        } else {
            out.push(c);
        }
    }
    out
}

fn truncate_chars(s: &str, max: usize) -> String {
    if s.chars().count() <= max {
        s.to_string()
    } else {
        let mut t: String = s.chars().take(max).collect();
        t.push('…');
        t
    }
}

/// Condenses raw AI output into a crisp, phone-readable summary (preserving key bullets/sentences).
pub fn summarize_ai_output(raw: &str) -> String {
    let lines: Vec<&str> = raw
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with("```"))
        .collect();
    if lines.is_empty() {
        return "Completed (no text output)".into();
    }
    let mut summary = String::new();
    let mut kept = 0usize;
    for line in &lines {
        if kept >= 4 || summary.chars().count() >= 280 {
            break;
        }
        if !summary.is_empty() {
            summary.push('\n');
        }
        summary.push_str(line);
        kept += 1;
    }
    let mut out = truncate_chars(&summary, 320);
    if lines.len() > kept {
        out.push_str(&format!("\n(+{} more lines)", lines.len() - kept));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_detect_local_ai_tools_live() {
        let tools = detect_local_ai_tools();
        println!("Detected AI tools ({}): {:?}", tools.len(), tools);
        assert!(!tools.is_empty(), "Expected at least one AI coding tool on this PC");
    }

    #[test]
    fn test_summarize_ai_output() {
        let raw = "\x1b[32mDone!\x1b[0m\n- Fixed bug A\n- Fixed bug B\n- Ran 12 tests\n- Line 5\n- Line 6";
        let clean = strip_ansi(raw);
        let sum = summarize_ai_output(&clean);
        assert!(sum.contains("Done!"));
        assert!(sum.contains("(+2 more lines)"));
    }

    #[test]
    fn test_parse_agy_denied_actions_json() {
        let raw = r#"{"conversation_id":"abc","status":"SUCCESS","response":"","denied_actions":[{"action":"command","display_name":"Bash"}]}"#;
        let (resp, denied, cid) = parse_agy_json_output(raw, "").unwrap();
        assert!(resp.is_none());
        assert_eq!(denied, vec!["Bash".to_string()]);
        assert_eq!(cid.as_deref(), Some("abc"));
    }
}

async fn run_agy_once(
    exe: &Path,
    prompt: &str,
    cwd: Option<&str>,
    model: Option<&str>,
    effort: &str,
    resume_conv_id: Option<&str>,
    has_attachments: bool,
    skip_permissions: bool,
) -> Result<(Option<String>, Vec<String>, Option<String>), String> {
    let mut cmd = tokio::process::Command::new(exe);
    cmd.args([
        "-p",
        prompt,
        "--effort",
        effort,
        "--output-format",
        "json",
        "--print-timeout",
        "110s",
        "--mode",
        "auto",
    ]);
    if let Some(cid) = resume_conv_id {
        cmd.args(["-r", cid]);
    }
    if let Some(m) = model {
        cmd.args(["--model", m]);
    }
    if has_attachments {
        let dir = ai_attachments_dir();
        if let Some(s) = dir.to_str() {
            cmd.args(["--add-dir", s]);
        }
    }
    if skip_permissions {
        cmd.arg("--dangerously-skip-permissions");
    }
    cmd.env("AGY_CLI_DISABLE_AUTO_UPDATE", "true")
        .env("BROWSER", "false")
        .env_remove("SSH_CONNECTION")
        .env_remove("SSH_CLIENT")
        .env_remove("SSH_TTY")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    if let Some(dir) = cwd.filter(|d| !d.trim().is_empty()) {
        cmd.current_dir(dir);
    }
    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);

    let out = tokio::time::timeout(Duration::from_secs(120), cmd.output())
        .await
        .map_err(|_| "Antigravity command timed out (120s)".to_string())?
        .map_err(|e| format!("Failed to launch agy: {}", e))?;

    let stdout = String::from_utf8_lossy(&out.stdout).trim().to_string();
    let stderr = String::from_utf8_lossy(&out.stderr).trim().to_string();
    parse_agy_json_output(&stdout, &stderr)
}

fn parse_agy_json_output(
    stdout: &str,
    stderr: &str,
) -> Result<(Option<String>, Vec<String>, Option<String>), String> {
    if let Some(idx) = stdout.find('{') {
        if let Ok(json) = serde_json::from_str::<Value>(&stdout[idx..]) {
            if let Some(err) = json.get("error").and_then(|v| v.as_str()) {
                if !err.trim().is_empty() {
                    return Err(err.trim().to_string());
                }
            }
            let conv_id = json
                .get("conversation_id")
                .and_then(|v| v.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string);
            let denied: Vec<String> = json
                .get("denied_actions")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|a| {
                            a.get("display_name")
                                .or_else(|| a.get("action"))
                                .and_then(|v| v.as_str())
                                .map(str::to_string)
                        })
                        .collect()
                })
                .unwrap_or_default();

            let resp = json
                .get("response")
                .and_then(|v| v.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string);

            return Ok((resp, denied, conv_id));
        }
    }
    if !stdout.is_empty() {
        Ok((Some(stdout.to_string()), Vec::new(), None))
    } else if !stderr.is_empty() {
        Err(truncate_chars(stderr, 300))
    } else {
        Err("Antigravity returned no output".into())
    }
}
