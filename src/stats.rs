use crate::protocol::{DiskStat, ProcessInfo, SystemStatsPayload};
use std::net::{SocketAddr, TcpStream};
use std::os::windows::process::CommandExt;
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use sysinfo::{Components, Disks, Networks, Pid, ProcessesToUpdate, System};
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
            let mut networks = Networks::new_with_refreshed_list();
            let mut tick: u32 = 0;
            let mut last_net_sample = Instant::now();
            let mut cached_wmi_cpu_temp: Option<f32> = None;
            let mut cached_ping_ms: Option<f32> = None;

            loop {
                if !active.load(Ordering::Relaxed) || tx.receiver_count() <= 1 {
                    std::thread::sleep(Duration::from_millis(200));
                    last_net_sample = Instant::now();
                    continue;
                }

                sys.refresh_cpu_usage();
                sys.refresh_memory();
                networks.refresh(true);
                if tick % 5 == 0 {
                    disks.refresh(true);
                }
                components.refresh(true);

                // Compute live network Download / Upload throughput in KB/s
                let elapsed_secs = last_net_sample.elapsed().as_secs_f32().max(0.1);
                last_net_sample = Instant::now();
                let mut rx_bytes: u64 = 0;
                let mut tx_bytes: u64 = 0;
                for (iface, data) in networks.iter() {
                    let lower = iface.to_lowercase();
                    if lower.contains("loopback") {
                        continue;
                    }
                    rx_bytes = rx_bytes.saturating_add(data.received());
                    tx_bytes = tx_bytes.saturating_add(data.transmitted());
                }
                let net_down_kbps = (rx_bytes as f32 / 1024.0) / elapsed_secs;
                let net_up_kbps = (tx_bytes as f32 / 1024.0) / elapsed_secs;

                let cpu_name = sys
                    .cpus()
                    .first()
                    .map(|c| c.brand().trim().to_string())
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| "CPU".into());
                let cpu_percent = sys.global_cpu_usage();

                // CPU temperature: try sysinfo Components first, then Windows ThermalZone/LHM WMI every 3 ticks
                let mut cpu_temp_c = components
                    .iter()
                    .find(|c| {
                        let l = c.label().to_lowercase();
                        l.contains("cpu")
                            || l.contains("package")
                            || l.contains("tctl")
                            || l.contains("core")
                    })
                    .or_else(|| components.iter().next())
                    .and_then(|c| c.temperature())
                    .filter(|t| *t > 10.0 && *t < 125.0);

                if cpu_temp_c.is_none() {
                    if tick % 3 == 0 {
                        cached_wmi_cpu_temp = query_windows_cpu_temp();
                    }
                    cpu_temp_c = cached_wmi_cpu_temp;
                }

                if tick % 5 == 0 {
                    cached_ping_ms = measure_ping_ms();
                }

                tick = tick.wrapping_add(1);

                let ram_total_gb = (sys.total_memory() as f32) / (1024.0 * 1024.0 * 1024.0);
                let ram_used_gb = (sys.used_memory() as f32) / (1024.0 * 1024.0 * 1024.0);
                let ram_percent = if ram_total_gb > 0.0 {
                    (ram_used_gb / ram_total_gb * 100.0).clamp(0.0, 100.0)
                } else {
                    0.0
                };

                // Collect ALL disks for the phone's Disks dropdown
                let mut all_disks: Vec<DiskStat> = disks
                    .iter()
                    .filter(|d| d.total_space() > 0)
                    .map(|d| {
                        let mount = d.mount_point().to_string_lossy().to_string();
                        let label = d.name().to_string_lossy().trim().to_string();
                        let name = if label.is_empty() {
                            format!("Local Disk ({})", mount.trim_end_matches('\\'))
                        } else {
                            format!("{} ({})", label, mount.trim_end_matches('\\'))
                        };
                        let total = (d.total_space() as f32) / (1024.0 * 1024.0 * 1024.0);
                        let avail = (d.available_space() as f32) / (1024.0 * 1024.0 * 1024.0);
                        let used = (total - avail).max(0.0);
                        let pct = if total > 0.0 {
                            (used / total * 100.0).clamp(0.0, 100.0)
                        } else {
                            0.0
                        };
                        DiskStat {
                            mount,
                            name,
                            used_gb: used,
                            total_gb: total,
                            percent: pct,
                        }
                    })
                    .collect();
                all_disks.sort_by(|a, b| a.mount.cmp(&b.mount));

                let primary_disk = all_disks
                    .iter()
                    .find(|d| d.mount.to_uppercase().starts_with("C:"))
                    .or_else(|| all_disks.first());
                let (disk_used_gb, disk_total_gb, disk_percent) = primary_disk
                    .map(|d| (d.used_gb, d.total_gb, d.percent))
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
                    disks: all_disks,
                    net_down_kbps,
                    net_up_kbps,
                    ping_ms: cached_ping_ms,
                    uptime_secs: System::uptime(),
                };

                let _ = tx.send(payload);
                let sleep_ms = interval_ms.load(Ordering::Relaxed).clamp(400, 5000);
                std::thread::sleep(Duration::from_millis(sleep_ms));
            }
        });
    }
}

/// Non-admin Windows CPU/ThermalZone temperature fallback (LibreHardwareMonitor / OpenHardwareMonitor / PerfCounters)
fn query_windows_cpu_temp() -> Option<f32> {
    let ps = r#"
$t = $null
try {
    $s = Get-CimInstance -Namespace root/LibreHardwareMonitor -ClassName Sensor -ErrorAction Stop | Where-Object { $_.SensorType -eq 'Temperature' -and $_.Name -match 'CPU|Package|Core|Tctl' } | Select-Object -First 1
    if ($s) { $t = [float]$s.Value }
} catch {}
if ($null -eq $t) {
    try {
        $z = Get-CimInstance -ClassName Win32_PerfFormattedData_Counters_ThermalZoneInformation -ErrorAction Stop | Where-Object { $_.Temperature -gt 273 } | Select-Object -First 1
        if ($z) { $t = ([float]$z.Temperature) - 273.15 }
    } catch {}
}
if ($null -ne $t) { [math]::Round($t, 1) }
"#;
    let out = Command::new("powershell")
        .args(["-NoProfile", "-Command", ps])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    text.trim()
        .parse::<f32>()
        .ok()
        .filter(|v| *v > 10.0 && *v < 125.0)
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

fn measure_ping_ms() -> Option<f32> {
    let addr: SocketAddr = "1.1.1.1:443".parse().ok()?;
    let start = Instant::now();
    if TcpStream::connect_timeout(&addr, Duration::from_millis(600)).is_ok() {
        Some(start.elapsed().as_secs_f32() * 1000.0)
    } else {
        None
    }
}

pub fn list_top_processes() -> Vec<ProcessInfo> {
    let mut sys = System::new();
    sys.refresh_processes(ProcessesToUpdate::All, true);
    std::thread::sleep(Duration::from_millis(120));
    sys.refresh_processes(ProcessesToUpdate::All, true);

    let mut list: Vec<ProcessInfo> = sys
        .processes()
        .iter()
        .filter_map(|(pid, proc_)| {
            let mem_mb = (proc_.memory() / (1024 * 1024)) as u32;
            let cpu = proc_.cpu_usage();
            if mem_mb < 15 && cpu < 0.5 {
                return None;
            }
            Some(ProcessInfo {
                pid: pid.as_u32(),
                name: proc_.name().to_string_lossy().to_string(),
                cpu_percent: (cpu * 10.0).round() / 10.0,
                memory_mb: mem_mb,
            })
        })
        .collect();

    list.sort_by(|a, b| {
        b.memory_mb
            .cmp(&a.memory_mb)
            .then_with(|| b.cpu_percent.total_cmp(&a.cpu_percent))
    });
    list.truncate(25);
    list
}

pub fn kill_process(pid_val: u32) -> Result<String, String> {
    if pid_val <= 4 {
        return Err("Cannot terminate system process".into());
    }
    let mut sys = System::new();
    sys.refresh_processes(ProcessesToUpdate::All, true);
    let pid = Pid::from_u32(pid_val);
    if let Some(proc_) = sys.process(pid) {
        let name = proc_.name().to_string_lossy().to_string();
        if proc_.kill() {
            Ok(format!("Terminated {} (PID {})", name, pid_val))
        } else {
            Err(format!("Failed to terminate {} (access denied)", name))
        }
    } else {
        Err(format!("Process {} not found", pid_val))
    }
}
