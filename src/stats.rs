use crate::audio_vol;
use crate::protocol::{DiskStat, NowPlayingInfo, ProcessInfo, SystemStatsPayload};
use crate::wireless_battery::WirelessBatteryEngine;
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
    pub wireless: Arc<WirelessBatteryEngine>,
    pub force_wireless_refresh: Arc<AtomicBool>,
    pub force_media_refresh: Arc<AtomicBool>,
}

impl StatsMonitor {
    pub fn new(on_battery_alert: Arc<dyn Fn(String, String) + Send + Sync>) -> Self {
        let (stats_tx, stats_rx) = watch::channel(SystemStatsPayload::default());
        let mon = Self {
            active: Arc::new(AtomicBool::new(false)),
            interval_ms: Arc::new(AtomicU64::new(1000)),
            stats_tx,
            stats_rx,
            wireless: Arc::new(WirelessBatteryEngine::new()),
            force_wireless_refresh: Arc::new(AtomicBool::new(true)),
            force_media_refresh: Arc::new(AtomicBool::new(true)),
        };
        mon.spawn_loop(on_battery_alert);
        mon
    }

    pub fn trigger_wireless_refresh(&self) {
        self.force_wireless_refresh.store(true, Ordering::Relaxed);
    }

    pub fn trigger_media_refresh(&self) {
        self.force_media_refresh.store(true, Ordering::Relaxed);
    }

    fn spawn_loop(&self, on_battery_alert: Arc<dyn Fn(String, String) + Send + Sync>) {
        let active = self.active.clone();
        let interval_ms = self.interval_ms.clone();
        let tx = self.stats_tx.clone();
        let wireless = self.wireless.clone();
        let force_wireless = self.force_wireless_refresh.clone();
        let force_media = self.force_media_refresh.clone();

        std::thread::spawn(move || {
            let mut sys = System::new_all();
            let mut disks = Disks::new_with_refreshed_list();
            let mut components = Components::new_with_refreshed_list();
            let mut networks = Networks::new_with_refreshed_list();
            let mut tick: u32 = 0;
            let mut last_net_sample = Instant::now();
            let mut cached_wmi_cpu_temp: Option<f32> = None;
            let mut cached_ping_ms: Option<f32> = None;
            let mut cached_batteries = Vec::new();
            let mut cached_wireless_backend = "Native".to_string();
            let mut cached_now_playing: Option<NowPlayingInfo> = None;
            let mut cached_audio_output = audio_vol::get_default_output_name();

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
                if tick % 2 == 0 || force_media.swap(false, Ordering::Relaxed) {
                    cached_audio_output = audio_vol::get_default_output_name();
                    cached_now_playing = query_now_playing();
                }
                if tick % 15 == 0 || force_wireless.swap(false, Ordering::Relaxed) {
                    let (devs, backend, alerts) = wireless.poll();
                    cached_batteries = devs;
                    cached_wireless_backend = backend;
                    for (title, body) in alerts {
                        on_battery_alert(title, body);
                    }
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
                    wireless_batteries: cached_batteries.clone(),
                    wireless_alert_settings: wireless.alert_settings(),
                    wireless_backend: cached_wireless_backend.clone(),
                    now_playing: cached_now_playing.clone(),
                    audio_output_name: cached_audio_output.clone(),
                };

                let _ = tx.send(payload);
                let sleep_ms = interval_ms.load(Ordering::Relaxed).clamp(400, 5000);
                let mut slept = 0u64;
                while slept < sleep_ms {
                    if force_media.load(Ordering::Relaxed) || force_wireless.load(Ordering::Relaxed) {
                        break;
                    }
                    let chunk = (sleep_ms - slept).min(80);
                    std::thread::sleep(Duration::from_millis(chunk));
                    slept += chunk;
                }
            }
        });
    }
}

/// Accurate Windows CPU die temperature reader:
/// 1. Core Temp shared memory (`CoreTempMappingObjectEx`, instant Win32 read)
/// 2. LibreHardwareMonitor / OpenHardwareMonitor WMI
/// 3. Named CPU ThermalZone (explicitly rejects generic static ACPI `_TZ.TZ00` dummy values like 27.8°C)
fn query_windows_cpu_temp() -> Option<f32> {
    if let Some(t) = read_coretemp_shm() {
        return Some(t);
    }

    let ps = r#"
$t = $null
foreach ($ns in @('root/LibreHardwareMonitor', 'root/OpenHardwareMonitor')) {
    if ($null -eq $t) {
        try {
            $sensors = Get-CimInstance -Namespace $ns -ClassName Sensor -ErrorAction Stop | Where-Object { $_.SensorType -eq 'Temperature' }
            $s = $sensors | Where-Object { $_.Name -match 'CPU Package|Core \(Tctl/Tdie\)|CPU \(Tctl/Tdie\)|Package' } | Select-Object -First 1
            if (-not $s) {
                $s = $sensors | Where-Object { $_.Name -match 'CPU|Core Max|Core Average|Tctl' } | Select-Object -First 1
            }
            if ($s -and [float]$s.Value -gt 15 -and [float]$s.Value -lt 125) { $t = [float]$s.Value }
        } catch {}
    }
}
if ($null -eq $t) {
    try {
        # Only trust ThermalZoneInformation if explicitly labeled as a CPU/Core/Package zone
        # (generic \_TZ.TZ00 / \_TZ.TZ10 on Intel/AMD desktops return static dummy 27.8C / 16.8C ACPI trip points)
        $z = Get-CimInstance -ClassName Win32_PerfFormattedData_Counters_ThermalZoneInformation -ErrorAction Stop |
            Where-Object { $_.Name -match 'CPU|PKG|CORE|DTS|TCTL' -and $_.Temperature -gt 288 -and $_.Temperature -lt 398 } |
            Select-Object -First 1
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
        .filter(|v| *v > 15.0 && *v < 125.0)
}

/// Read real CPU package/core temperature from Core Temp shared memory (`CoreTempMappingObjectEx`) if running.
fn read_coretemp_shm() -> Option<f32> {
    const FILE_MAP_READ: u32 = 0x0004;
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn OpenFileMappingW(dw_desired_access: u32, b_inherit_handle: i32, lp_name: *const u16) -> *mut std::ffi::c_void;
        fn MapViewOfFile(h_file_mapping_object: *mut std::ffi::c_void, dw_desired_access: u32, dw_file_offset_high: u32, dw_file_offset_low: u32, dw_number_of_bytes_to_map: usize) -> *const u8;
        fn UnmapViewOfFile(lp_base_address: *const u8) -> i32;
        fn CloseHandle(h_object: *mut std::ffi::c_void) -> i32;
    }

    let name_wide: Vec<u16> = "CoreTempMappingObjectEx\0".encode_utf16().collect();
    unsafe {
        let handle = OpenFileMappingW(FILE_MAP_READ, 0, name_wide.as_ptr());
        if handle.is_null() {
            return None;
        }
        // CoreTempSharedDataEx layout: uiLoad[256] (1024B), uiTjMax[128] (512B), uiCoreCnt (4B), uiCPUCnt (4B), fTemp[256] (1024B)
        let ptr = MapViewOfFile(handle, FILE_MAP_READ, 0, 0, 2600);
        if ptr.is_null() {
            CloseHandle(handle);
            return None;
        }
        let core_cnt = *(ptr.add(1536) as *const u32);
        let count = (core_cnt as usize).clamp(1, 64);
        let temps_ptr = ptr.add(1544) as *const f32;
        let mut max_temp: f32 = 0.0;
        for i in 0..count {
            let t = *temps_ptr.add(i);
            if t > 15.0 && t < 125.0 && t > max_temp {
                max_temp = t;
            }
        }
        UnmapViewOfFile(ptr);
        CloseHandle(handle);
        if max_temp > 15.0 {
            Some((max_temp * 10.0).round() / 10.0)
        } else {
            None
        }
    }
}

/// Query currently playing media via Windows System Media Transport Controls (Spotify, YouTube, Chrome, etc.)
fn query_now_playing() -> Option<NowPlayingInfo> {
    #[derive(serde::Deserialize)]
    struct RawNp {
        title: Option<String>,
        artist: Option<String>,
        app: Option<String>,
        playing: Option<bool>,
    }

    let ps = r#"
$ErrorActionPreference = 'SilentlyContinue'
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
$mgrType = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType=WindowsRuntime]
$op = $mgrType::RequestAsync()
$task = $asTask.MakeGenericMethod([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]).Invoke($null, @($op))
$mgr = $task.GetAwaiter().GetResult()
$s = $mgr.GetCurrentSession()
if ($s) {
    $infoOp = $s.TryGetMediaPropertiesAsync()
    $infoTask = $asTask.MakeGenericMethod([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties]).Invoke($null, @($infoOp))
    $props = $infoTask.GetAwaiter().GetResult()
    $pb = $s.GetPlaybackInfo()
    if ($props.Title) {
        [PSCustomObject]@{
            title = $props.Title
            artist = $props.Artist
            app = $s.SourceAppUserModelId
            playing = ($pb.PlaybackStatus -eq 'Playing')
        } | ConvertTo-Json -Compress
    }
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
    let text = String::from_utf8_lossy(&out.stdout);
    let trimmed = text.trim();
    if trimmed.is_empty() || !trimmed.starts_with('{') {
        return None;
    }
    let raw: RawNp = serde_json::from_str(trimmed).ok()?;
    let title = raw.title.unwrap_or_default().trim().to_string();
    if title.is_empty() {
        return None;
    }
    let app_raw = raw.app.unwrap_or_default();
    let app_name = app_raw
        .split('!')
        .next()
        .unwrap_or(&app_raw)
        .trim_end_matches(".exe")
        .split('.')
        .next_back()
        .unwrap_or("Media")
        .to_string();
    Some(NowPlayingInfo {
        title,
        artist: raw.artist.unwrap_or_default().trim().to_string(),
        app_name,
        is_playing: raw.playing.unwrap_or(false),
    })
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
