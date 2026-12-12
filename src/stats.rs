use crate::protocol::SystemStatsPayload;
use std::os::windows::process::CommandExt;
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;
use sysinfo::{Components, Disks, System};
use tokio::sync::watch;

const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub struct StatsMonitor {
    pub active: Arc<AtomicBool>,
    pub interval_ms: Arc<AtomicU64>,
    pub stats_tx: watch::Sender<SystemStatsPayload>,
    pub stats_rx: watch::Receiver<SystemStatsPayload>,
}

impl StatsMonitor {
    pub fn new() -> Self {
        let (stats_tx, stats_rx) = watch::channel(SystemStatsPayload::default());
        let mon = Self {
            active: Arc::new(AtomicBool::new(false)),
            interval_ms: Arc::new(AtomicU64::new(1000)),
            stats_tx,
            stats_rx,
        };
        mon.spawn_loop();
        mon
    }

    fn spawn_loop(&self) {
        let active = self.active.clone();
        let interval_ms = self.interval_ms.clone();
        let tx = self.stats_tx.clone();

        std::thread::spawn(move || {
            let mut sys = System::new_all();
            let mut disks = Disks::new_with_refreshed_list();
            let mut components = Components::new_with_refreshed_list();
            let mut tick: u32 = 0;

            loop {
                if !active.load(Ordering::Relaxed) || tx.receiver_count() <= 1 {
                    std::thread::sleep(Duration::from_millis(200));
                    continue;
                }

                sys.refresh_cpu_usage();
                sys.refresh_memory();
                if tick % 5 == 0 {
                    disks.refresh(true);
                }
                components.refresh(true);
                tick = tick.wrapping_add(1);

                let cpu_name = sys
                    .cpus()
                    .first()
                    .map(|c| c.brand().trim().to_string())
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| "CPU".into());
                let cpu_percent = sys.global_cpu_usage();

                let cpu_temp_c = components
                    .iter()
                    .find(|c| {
                        let l = c.label().to_lowercase();
                        l.contains("cpu") || l.contains("package") || l.contains("tctl") || l.contains("core")
                    })
                    .or_else(|| components.iter().next())
                    .and_then(|c| c.temperature())
                    .filter(|t| *t > 0.0 && *t < 130.0);

                let ram_total_gb = (sys.total_memory() as f32) / (1024.0 * 1024.0 * 1024.0);
                let ram_used_gb = (sys.used_memory() as f32) / (1024.0 * 1024.0 * 1024.0);
                let ram_percent = if ram_total_gb > 0.0 {
                    (ram_used_gb / ram_total_gb * 100.0).clamp(0.0, 100.0)
                } else {
                    0.0
                };

                // Primary C:\ disk (or first fixed disk)
                let (disk_used_gb, disk_total_gb, disk_percent) = disks
                    .iter()
                    .find(|d| d.mount_point().to_string_lossy().to_uppercase().starts_with("C:"))
                    .or_else(|| disks.iter().next())
                    .map(|d| {
                        let total = (d.total_space() as f32) / (1024.0 * 1024.0 * 1024.0);
                        let avail = (d.available_space() as f32) / (1024.0 * 1024.0 * 1024.0);
                        let used = (total - avail).max(0.0);
                        let pct = if total > 0.0 {
                            (used / total * 100.0).clamp(0.0, 100.0)
                        } else {
                            0.0
                        };
                        (used, total, pct)
                    })
                    .unwrap_or((0.0, 0.0, 0.0));

                let (gpu_name, gpu_percent, vram_used_mb, vram_total_mb, vram_percent, gpu_temp_c) =
                    query_nvidia_gpu();

                let payload = SystemStatsPayload {
                    cpu_name,
                    cpu_percent,
                    cpu_temp_c,
                    ram_used_gb,
                    ram_total_gb,
                    ram_percent,
                    gpu_name,
                    gpu_percent,
                    vram_used_mb,
                    vram_total_mb,
                    vram_percent,
                    gpu_temp_c,
                    disk_used_gb,
                    disk_total_gb,
                    disk_percent,
                };

                let _ = tx.send(payload);
                let sleep_ms = interval_ms.load(Ordering::Relaxed).clamp(400, 5000);
                std::thread::sleep(Duration::from_millis(sleep_ms));
            }
        });
    }
}

fn query_nvidia_gpu() -> (String, f32, u32, u32, f32, Option<f32>) {
    let output = Command::new("nvidia-smi")
        .args([
            "--query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu",
            "--format=csv,noheader,nounits",
        ])
        .creation_flags(CREATE_NO_WINDOW)
        .output();

    if let Ok(out) = output {
        if out.status.success() {
            if let Ok(text) = String::from_utf8(out.stdout) {
                if let Some(line) = text.lines().next() {
                    let parts: Vec<&str> = line.split(',').map(|s| s.trim()).collect();
                    if parts.len() >= 5 {
                        let name = parts[0].to_string();
                        let gpu_pct = parts[1].parse::<f32>().unwrap_or(0.0);
                        let vram_used = parts[2].parse::<u32>().unwrap_or(0);
                        let vram_total = parts[3].parse::<u32>().unwrap_or(0);
                        let vram_pct = if vram_total > 0 {
                            (vram_used as f32 / vram_total as f32 * 100.0).clamp(0.0, 100.0)
                        } else {
                            0.0
                        };
                        let temp = parts[4].parse::<f32>().ok();
                        return (name, gpu_pct, vram_used, vram_total, vram_pct, temp);
                    }
                }
            }
        }
    }
    ("GPU".into(), 0.0, 0, 0, 0.0, None)
}
