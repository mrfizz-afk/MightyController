//! Full PC Drive & File Explorer API for OneControll.
//!
//! Supports listing all Windows drives & user shortcuts, browsing any directory,
//! filtering/sorting, creating folders, renaming, copying, moving (including cross-drive),
//! deleting, opening on PC, downloading any file, and uploading directly into any folder.

use crate::pairing;
use crate::server::{HostState, TransferRecord};
use axum::{
    body::Body,
    extract::{Multipart, Query, State},
    http::{header, HeaderMap, StatusCode},
    response::Response,
    Json,
};
use chrono::Local;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::UNIX_EPOCH;
use sysinfo::Disks;
use tokio::io::AsyncWriteExt;
use tokio_util::io::ReaderStream;

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

#[derive(Debug, Clone, Serialize)]
pub struct DriveInfo {
    pub mount: String,
    pub label: String,
    pub fs_type: String,
    pub free_bytes: u64,
    pub total_bytes: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct ShortcutInfo {
    pub name: String,
    pub path: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct DrivesResponse {
    pub drives: Vec<DriveInfo>,
    pub shortcuts: Vec<ShortcutInfo>,
}

#[derive(Debug, Clone, Serialize)]
pub struct FsEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
    pub modified_ms: u64,
    pub ext: String,
    pub kind: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct ListDirResponse {
    pub path: String,
    pub parent: Option<String>,
    pub entries: Vec<FsEntry>,
}

#[derive(Deserialize)]
pub struct FsAuthQuery {
    pub token: Option<String>,
}

#[derive(Deserialize)]
pub struct ListDirQuery {
    pub token: Option<String>,
    pub path: String,
    pub query: Option<String>,
    pub kind: Option<String>,
    pub sort: Option<String>,
    pub desc: Option<bool>,
}

#[derive(Deserialize)]
pub struct PathQuery {
    pub token: Option<String>,
    pub path: String,
}

#[derive(Deserialize)]
pub struct UploadDirQuery {
    pub token: Option<String>,
    pub dir: String,
}

#[derive(Deserialize)]
pub struct MkdirBody {
    pub path: String,
    pub name: String,
}

#[derive(Deserialize)]
pub struct RenameBody {
    pub path: String,
    pub new_name: String,
}

#[derive(Deserialize)]
pub struct DeleteBody {
    pub paths: Vec<String>,
}

#[derive(Deserialize)]
pub struct CopyMoveBody {
    pub sources: Vec<String>,
    pub dest_dir: String,
}

#[derive(Deserialize)]
pub struct OpenBody {
    pub path: String,
}

fn check_auth(headers: &HeaderMap, token_q: Option<&str>, state: &HostState) -> Result<(), (StatusCode, String)> {
    if let Some(t) = headers
        .get("x-onecontroll-token")
        .and_then(|v| v.to_str().ok())
    {
        if state.validate_token(t).is_some() {
            return Ok(());
        }
    }
    if let Some(auth) = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.strip_prefix("Bearer "))
    {
        if state.validate_token(auth).is_some() {
            return Ok(());
        }
    }
    if let Some(t) = token_q {
        if state.validate_token(t).is_some() {
            return Ok(());
        }
    }
    Err((StatusCode::UNAUTHORIZED, "Unauthorized".into()))
}

fn classify_ext(ext: &str, is_dir: bool) -> &'static str {
    if is_dir {
        return "folder";
    }
    match ext {
        "png" | "jpg" | "jpeg" | "gif" | "webp" | "bmp" | "svg" | "ico" | "heic" => "image",
        "mp4" | "mkv" | "webm" | "mov" | "avi" | "flv" | "wmv" => "video",
        "mp3" | "wav" | "flac" | "ogg" | "m4a" | "aac" => "audio",
        "pdf" | "doc" | "docx" | "xls" | "xlsx" | "ppt" | "pptx" | "txt" | "md" | "rtf" | "csv" => "doc",
        "rs" | "kt" | "java" | "js" | "ts" | "tsx" | "jsx" | "py" | "go" | "c" | "cpp" | "h" | "cs" | "json" | "toml" | "yaml" | "yml" | "xml" | "html" | "css" | "sh" | "ps1" | "slint" => "code",
        "zip" | "7z" | "rar" | "tar" | "gz" | "xz" => "archive",
        _ => "file",
    }
}

fn is_dangerous_root(p: &Path) -> bool {
    let s = p.to_string_lossy().trim().to_string();
    s.is_empty()
        || s == "/"
        || s == "\\"
        || (s.len() <= 3 && s.chars().nth(1) == Some(':'))
}

fn sanitize_single_name(name: &str) -> Option<String> {
    let trimmed = name.trim();
    if trimmed.is_empty()
        || trimmed == "."
        || trimmed == ".."
        || trimmed.contains('/')
        || trimmed.contains('\\')
        || trimmed.contains(':')
    {
        return None;
    }
    Some(trimmed.to_string())
}

fn unique_dest_path(dest_dir: &Path, base_name: &str) -> PathBuf {
    let first = dest_dir.join(base_name);
    if !first.exists() {
        return first;
    }
    let p = Path::new(base_name);
    let stem = p.file_stem().and_then(|s| s.to_str()).unwrap_or(base_name);
    let ext = p.extension().and_then(|e| e.to_str());
    for i in 1..=999 {
        let candidate = match ext {
            Some(e) => format!("{} ({}).{}", stem, i, e),
            None => format!("{} ({})", stem, i),
        };
        let full = dest_dir.join(&candidate);
        if !full.exists() {
            return full;
        }
    }
    dest_dir.join(format!("{}-{}", base_name, chrono::Utc::now().timestamp_millis()))
}

fn copy_recursive(src: &Path, dst: &Path) -> Result<(), String> {
    if src.is_dir() {
        fs::create_dir_all(dst).map_err(|e| format!("mkdir {}: {}", dst.display(), e))?;
        for entry in fs::read_dir(src).map_err(|e| e.to_string())? {
            let entry = entry.map_err(|e| e.to_string())?;
            let child_dst = dst.join(entry.file_name());
            copy_recursive(&entry.path(), &child_dst)?;
        }
    } else {
        fs::copy(src, dst).map_err(|e| format!("copy {}: {}", src.display(), e))?;
    }
    Ok(())
}

/// `GET /api/fs/drives`
pub async fn list_drives_handler(
    headers: HeaderMap,
    Query(q): Query<FsAuthQuery>,
    State(state): State<Arc<HostState>>,
) -> Result<Json<DrivesResponse>, (StatusCode, String)> {
    check_auth(&headers, q.token.as_deref(), &state)?;

    let shared_dir = state.config.lock().unwrap().download_dir.clone();
    let res = tokio::task::spawn_blocking(move || {
        let disks = Disks::new_with_refreshed_list();
        let mut drives: Vec<DriveInfo> = disks
            .iter()
            .map(|d| DriveInfo {
                mount: d.mount_point().to_string_lossy().to_string(),
                label: d.name().to_string_lossy().trim().to_string(),
                fs_type: d.file_system().to_string_lossy().to_string(),
                free_bytes: d.available_space(),
                total_bytes: d.total_space(),
            })
            .collect();
        drives.sort_by(|a, b| a.mount.cmp(&b.mount));

        let mut shortcuts = Vec::new();
        if shared_dir.is_dir() {
            shortcuts.push(ShortcutInfo {
                name: "Shared".into(),
                path: shared_dir.to_string_lossy().to_string(),
            });
        }
        if let Some(ud) = directories::UserDirs::new() {
            let candidates = [
                ("Desktop", ud.desktop_dir()),
                ("Downloads", ud.download_dir()),
                ("Documents", ud.document_dir()),
                ("Pictures", ud.picture_dir()),
                ("Videos", ud.video_dir()),
                ("Home", Some(ud.home_dir())),
            ];
            for (name, p_opt) in candidates {
                if let Some(p) = p_opt {
                    if p.is_dir() {
                        shortcuts.push(ShortcutInfo {
                            name: name.into(),
                            path: p.to_string_lossy().to_string(),
                        });
                    }
                }
            }
        }
        DrivesResponse { drives, shortcuts }
    })
    .await
    .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;

    Ok(Json(res))
}

/// `GET /api/fs/list`
pub async fn list_dir_handler(
    headers: HeaderMap,
    Query(q): Query<ListDirQuery>,
    State(state): State<Arc<HostState>>,
) -> Result<Json<ListDirResponse>, (StatusCode, String)> {
    check_auth(&headers, q.token.as_deref(), &state)?;

    let target = PathBuf::from(q.path.trim());
    let query_lower = q
        .query
        .as_deref()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty());
    let kind_filter = q
        .kind
        .as_deref()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty() && s != "all");
    let sort_by = q.sort.unwrap_or_else(|| "name".into()).to_lowercase();
    let desc = q.desc.unwrap_or(false);

    let res = tokio::task::spawn_blocking(move || -> Result<ListDirResponse, String> {
        if !target.is_dir() {
            return Err(format!("Folder not found: {}", target.display()));
        }
        let read_dir = fs::read_dir(&target).map_err(|e| format!("Cannot read folder: {}", e))?;
        let mut entries = Vec::new();
        for item in read_dir.flatten() {
            let path = item.path();
            let name = item.file_name().to_string_lossy().to_string();
            let meta = match item.metadata() {
                Ok(m) => m,
                Err(_) => continue,
            };
            let is_dir = meta.is_dir();
            let ext = if is_dir {
                String::new()
            } else {
                path.extension()
                    .and_then(|e| e.to_str())
                    .unwrap_or("")
                    .to_lowercase()
            };
            let kind = classify_ext(&ext, is_dir).to_string();

            if let Some(ref ql) = query_lower {
                if !name.to_lowercase().contains(ql) {
                    continue;
                }
            }
            if let Some(ref kf) = kind_filter {
                if &kind != kf {
                    continue;
                }
            }

            let modified_ms = meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0);
            entries.push(FsEntry {
                name,
                path: path.to_string_lossy().to_string(),
                is_dir,
                size_bytes: if is_dir { 0 } else { meta.len() },
                modified_ms,
                ext,
                kind,
            });
        }

        // Folders always first, then sort within group
        entries.sort_by(|a, b| {
            let dir_ord = b.is_dir.cmp(&a.is_dir);
            if dir_ord != std::cmp::Ordering::Equal {
                return dir_ord;
            }
            let ord = match sort_by.as_str() {
                "size" => a.size_bytes.cmp(&b.size_bytes),
                "date" => a.modified_ms.cmp(&b.modified_ms),
                _ => a.name.to_lowercase().cmp(&b.name.to_lowercase()),
            };
            if desc { ord.reverse() } else { ord }
        });
        entries.truncate(500);

        let parent = target
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .map(|p| p.to_string_lossy().to_string());

        Ok(ListDirResponse {
            path: target.to_string_lossy().to_string(),
            parent,
            entries,
        })
    })
    .await
    .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?
    .map_err(|e| (StatusCode::BAD_REQUEST, e))?;

    Ok(Json(res))
}

/// `POST /api/fs/mkdir`
pub async fn mkdir_handler(
    headers: HeaderMap,
    Query(q): Query<FsAuthQuery>,
    State(state): State<Arc<HostState>>,
    Json(body): Json<MkdirBody>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    check_auth(&headers, q.token.as_deref(), &state)?;
    let safe = sanitize_single_name(&body.name)
        .ok_or((StatusCode::BAD_REQUEST, "Invalid folder name".into()))?;
    let dest = PathBuf::from(body.path.trim()).join(&safe);
    tokio::fs::create_dir_all(&dest)
        .await
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?;
    state.log_activity("File", format!("Created folder '{}'", safe));
    Ok(Json(serde_json::json!({ "ok": true, "path": dest.to_string_lossy() })))
}

/// `POST /api/fs/rename`
pub async fn rename_handler(
    headers: HeaderMap,
    Query(q): Query<FsAuthQuery>,
    State(state): State<Arc<HostState>>,
    Json(body): Json<RenameBody>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    check_auth(&headers, q.token.as_deref(), &state)?;
    let src = PathBuf::from(body.path.trim());
    if is_dangerous_root(&src) {
        return Err((StatusCode::BAD_REQUEST, "Cannot rename drive root".into()));
    }
    let safe = sanitize_single_name(&body.new_name)
        .ok_or((StatusCode::BAD_REQUEST, "Invalid new name".into()))?;
    let parent = src
        .parent()
        .ok_or((StatusCode::BAD_REQUEST, "No parent directory".into()))?;
    let dst = parent.join(&safe);
    if dst.exists() {
        return Err((StatusCode::CONFLICT, "A file or folder with that name already exists".into()));
    }
    tokio::fs::rename(&src, &dst)
        .await
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?;
    state.log_activity("File", format!("Renamed to '{}'", safe));
    Ok(Json(serde_json::json!({ "ok": true, "path": dst.to_string_lossy() })))
}

/// `POST /api/fs/delete`
pub async fn delete_handler(
    headers: HeaderMap,
    Query(q): Query<FsAuthQuery>,
    State(state): State<Arc<HostState>>,
    Json(body): Json<DeleteBody>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    check_auth(&headers, q.token.as_deref(), &state)?;
    let paths = body.paths;
    let count = tokio::task::spawn_blocking(move || -> Result<usize, String> {
        let mut deleted = 0usize;
        for raw in paths {
            let p = PathBuf::from(raw.trim());
            if is_dangerous_root(&p) {
                return Err("Refused to delete drive root".into());
            }
            if !p.exists() {
                continue;
            }
            if p.is_dir() {
                fs::remove_dir_all(&p).map_err(|e| format!("Delete failed: {}", e))?;
            } else {
                fs::remove_file(&p).map_err(|e| format!("Delete failed: {}", e))?;
            }
            deleted += 1;
        }
        Ok(deleted)
    })
    .await
    .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?
    .map_err(|e| (StatusCode::BAD_REQUEST, e))?;

    state.log_activity("File", format!("Deleted {} item(s)", count));
    Ok(Json(serde_json::json!({ "ok": true, "deleted": count })))
}

/// `POST /api/fs/copy`
pub async fn copy_handler(
    headers: HeaderMap,
    Query(q): Query<FsAuthQuery>,
    State(state): State<Arc<HostState>>,
    Json(body): Json<CopyMoveBody>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    check_auth(&headers, q.token.as_deref(), &state)?;
    let dest_dir = PathBuf::from(body.dest_dir.trim());
    let sources = body.sources;
    let count = tokio::task::spawn_blocking(move || -> Result<usize, String> {
        if !dest_dir.is_dir() {
            return Err("Destination folder does not exist".into());
        }
        let mut copied = 0usize;
        for raw in sources {
            let src = PathBuf::from(raw.trim());
            if !src.exists() {
                continue;
            }
            let name = src
                .file_name()
                .and_then(|n| n.to_str())
                .ok_or_else(|| "Invalid source name".to_string())?;
            let dst = unique_dest_path(&dest_dir, name);
            if src.is_dir() && dst.starts_with(&src) {
                return Err("Cannot copy a folder into itself".into());
            }
            copy_recursive(&src, &dst)?;
            copied += 1;
        }
        Ok(copied)
    })
    .await
    .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?
    .map_err(|e| (StatusCode::BAD_REQUEST, e))?;

    state.log_activity("File", format!("Copied {} item(s)", count));
    Ok(Json(serde_json::json!({ "ok": true, "copied": count })))
}

/// `POST /api/fs/move`
pub async fn move_handler(
    headers: HeaderMap,
    Query(q): Query<FsAuthQuery>,
    State(state): State<Arc<HostState>>,
    Json(body): Json<CopyMoveBody>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    check_auth(&headers, q.token.as_deref(), &state)?;
    let dest_dir = PathBuf::from(body.dest_dir.trim());
    let sources = body.sources;
    let count = tokio::task::spawn_blocking(move || -> Result<usize, String> {
        if !dest_dir.is_dir() {
            return Err("Destination folder does not exist".into());
        }
        let mut moved = 0usize;
        for raw in sources {
            let src = PathBuf::from(raw.trim());
            if is_dangerous_root(&src) || !src.exists() {
                continue;
            }
            let name = src
                .file_name()
                .and_then(|n| n.to_str())
                .ok_or_else(|| "Invalid source name".to_string())?;
            let dst = unique_dest_path(&dest_dir, name);
            if src == dst {
                continue;
            }
            if src.is_dir() && dst.starts_with(&src) {
                return Err("Cannot move a folder into itself".into());
            }
            if fs::rename(&src, &dst).is_err() {
                // Cross-drive move fallback: copy then delete
                copy_recursive(&src, &dst)?;
                if src.is_dir() {
                    fs::remove_dir_all(&src).map_err(|e| e.to_string())?;
                } else {
                    fs::remove_file(&src).map_err(|e| e.to_string())?;
                }
            }
            moved += 1;
        }
        Ok(moved)
    })
    .await
    .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?
    .map_err(|e| (StatusCode::BAD_REQUEST, e))?;

    state.log_activity("File", format!("Moved {} item(s)", count));
    Ok(Json(serde_json::json!({ "ok": true, "moved": count })))
}

/// `POST /api/fs/open` — opens file or folder on PC with default Windows app.
pub async fn open_on_pc_handler(
    headers: HeaderMap,
    Query(q): Query<FsAuthQuery>,
    State(state): State<Arc<HostState>>,
    Json(body): Json<OpenBody>,
) -> Result<Json<serde_json::Value>, (StatusCode, String)> {
    check_auth(&headers, q.token.as_deref(), &state)?;
    let p = PathBuf::from(body.path.trim());
    if !p.exists() {
        return Err((StatusCode::NOT_FOUND, "Path not found".into()));
    }
    #[cfg(windows)]
    {
        let path_str = p.to_string_lossy().to_string();
        std::process::Command::new("cmd")
            .args(["/C", "start", "", &path_str])
            .creation_flags(CREATE_NO_WINDOW)
            .spawn()
            .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
    }
    state.log_activity("File", format!("Opened '{}'", p.display()));
    Ok(Json(serde_json::json!({ "ok": true })))
}

/// `GET /api/fs/download?path=<full_path>`
pub async fn fs_download_handler(
    headers: HeaderMap,
    Query(q): Query<PathQuery>,
    State(state): State<Arc<HostState>>,
) -> Result<Response, StatusCode> {
    if check_auth(&headers, q.token.as_deref(), &state).is_err() {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let path = PathBuf::from(q.path.trim());
    if !path.is_file() {
        return Err(StatusCode::NOT_FOUND);
    }
    let file = tokio::fs::File::open(&path)
        .await
        .map_err(|_| StatusCode::NOT_FOUND)?;
    let size_bytes = file.metadata().await.map(|m| m.len()).unwrap_or(0);
    let fname = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("file")
        .to_string();

    let record = TransferRecord {
        id: pairing::generate_token(8),
        filename: fname.clone(),
        direction: "outgoing".into(),
        size_bytes,
        progress: 1.0,
        status: "Completed".into(),
        timestamp: Local::now().format("%H:%M:%S").to_string(),
    };
    state.transfers.lock().unwrap().insert(0, record);
    state.log_activity("File", format!("Sent '{}' to phone", fname));

    let stream = ReaderStream::new(file);
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_LENGTH, size_bytes)
        .header(header::CONTENT_TYPE, "application/octet-stream")
        .body(Body::from_stream(stream))
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)
}

/// `POST /api/fs/upload?dir=<target_dir>`
pub async fn fs_upload_handler(
    headers: HeaderMap,
    Query(q): Query<UploadDirQuery>,
    State(state): State<Arc<HostState>>,
    mut multipart: Multipart,
) -> Result<StatusCode, (StatusCode, String)> {
    check_auth(&headers, q.token.as_deref(), &state)?;
    let dest_dir = PathBuf::from(q.dir.trim());
    if !dest_dir.is_dir() {
        return Err((StatusCode::BAD_REQUEST, "Target folder does not exist".into()));
    }

    while let Some(mut field) = multipart
        .next_field()
        .await
        .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?
    {
        let raw_name = field
            .file_name()
            .map(|s| s.to_string())
            .unwrap_or_else(|| "uploaded.bin".into());
        let safe_name = sanitize_single_name(&raw_name)
            .ok_or((StatusCode::BAD_REQUEST, "Invalid filename".into()))?;
        let dest = unique_dest_path(&dest_dir, &safe_name);
        let mut file = tokio::fs::File::create(&dest)
            .await
            .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
        let mut total_bytes: u64 = 0;
        while let Some(chunk) = field
            .chunk()
            .await
            .map_err(|e| (StatusCode::BAD_REQUEST, e.to_string()))?
        {
            file.write_all(&chunk)
                .await
                .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
            total_bytes += chunk.len() as u64;
        }
        let _ = file.flush().await;

        let record = TransferRecord {
            id: pairing::generate_token(8),
            filename: safe_name.clone(),
            direction: "incoming".into(),
            size_bytes: total_bytes,
            progress: 1.0,
            status: "Completed".into(),
            timestamp: Local::now().format("%H:%M:%S").to_string(),
        };
        state.transfers.lock().unwrap().insert(0, record);
        state.log_activity(
            "File",
            format!(
                "Uploaded '{}' ({}) to {}",
                safe_name,
                HostState::format_bytes(total_bytes),
                dest_dir.display()
            ),
        );
    }

    Ok(StatusCode::CREATED)
}
