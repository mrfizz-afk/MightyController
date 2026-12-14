//! Ultra-fast Windows Core Audio master volume & per-app audio mixer
//! (IAudioEndpointVolume + IAudioSessionManager2 + ISimpleAudioVolume via COM).

use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::ffi::c_void;
use std::ptr;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppAudioSession {
    pub pid: u32,
    pub name: String,
    pub volume: u8,
    pub muted: bool,
}

#[repr(C)]
struct Guid {
    data1: u32,
    data2: u16,
    data3: u16,
    data4: [u8; 8],
}

// CLSID_MMDeviceEnumerator {BCDE0395-E52F-467C-8E3D-C4579291692E}
const CLSID_MMDEVICE_ENUMERATOR: Guid = Guid {
    data1: 0xBCDE0395,
    data2: 0xE52F,
    data3: 0x467C,
    data4: [0x8E, 0x3D, 0xC4, 0x57, 0x92, 0x91, 0x69, 0x2E],
};

// IID_IMMDeviceEnumerator {A95664D2-9614-4F35-A746-DE8DB63617E6}
const IID_IMMDEVICE_ENUMERATOR: Guid = Guid {
    data1: 0xA95664D2,
    data2: 0x9614,
    data3: 0x4F35,
    data4: [0xA7, 0x46, 0xDE, 0x8D, 0xB6, 0x36, 0x17, 0xE6],
};

// IID_IAudioEndpointVolume {5CDF2C82-841E-4546-9722-0CF74078229A}
const IID_IAUDIO_ENDPOINT_VOLUME: Guid = Guid {
    data1: 0x5CDF2C82,
    data2: 0x841E,
    data3: 0x4546,
    data4: [0x97, 0x22, 0x0C, 0xF7, 0x40, 0x78, 0x22, 0x9A],
};

#[repr(C)]
struct IMMDeviceEnumeratorVtbl {
    query_interface: *const std::ffi::c_void,
    add_ref: unsafe extern "system" fn(*mut IMMDeviceEnumerator) -> u32,
    release: unsafe extern "system" fn(*mut IMMDeviceEnumerator) -> u32,
    enum_audio_endpoints: *const std::ffi::c_void,
    get_default_audio_endpoint: unsafe extern "system" fn(
        *mut IMMDeviceEnumerator,
        u32, // eRender = 0
        u32, // eMultimedia = 1
        *mut *mut IMMDevice,
    ) -> i32,
}

#[repr(C)]
struct IMMDeviceEnumerator {
    vtbl: *const IMMDeviceEnumeratorVtbl,
}

#[repr(C)]
struct IMMDeviceVtbl {
    query_interface: *const std::ffi::c_void,
    add_ref: unsafe extern "system" fn(*mut IMMDevice) -> u32,
    release: unsafe extern "system" fn(*mut IMMDevice) -> u32,
    activate: unsafe extern "system" fn(
        *mut IMMDevice,
        *const Guid,
        u32,
        *mut std::ffi::c_void,
        *mut *mut std::ffi::c_void,
    ) -> i32,
}

#[repr(C)]
struct IMMDevice {
    vtbl: *const IMMDeviceVtbl,
}

#[repr(C)]
struct IAudioEndpointVolumeVtbl {
    query_interface: *const std::ffi::c_void,
    add_ref: unsafe extern "system" fn(*mut IAudioEndpointVolume) -> u32,
    release: unsafe extern "system" fn(*mut IAudioEndpointVolume) -> u32,
    register_cb: *const std::ffi::c_void,
    unregister_cb: *const std::ffi::c_void,
    get_channel_count: *const std::ffi::c_void,
    set_master_vol_db: *const std::ffi::c_void,
    set_master_vol_scalar: unsafe extern "system" fn(*mut IAudioEndpointVolume, f32, *const Guid) -> i32,
    get_master_vol_db: *const std::ffi::c_void,
    get_master_vol_scalar: unsafe extern "system" fn(*mut IAudioEndpointVolume, *mut f32) -> i32,
    _ch: [*const std::ffi::c_void; 4],
    set_mute: unsafe extern "system" fn(*mut IAudioEndpointVolume, i32, *const Guid) -> i32,
    get_mute: unsafe extern "system" fn(*mut IAudioEndpointVolume, *mut i32) -> i32,
}

#[repr(C)]
struct IAudioEndpointVolume {
    vtbl: *const IAudioEndpointVolumeVtbl,
}

#[link(name = "ole32")]
unsafe extern "system" {
    fn CoInitializeEx(reserved: *mut std::ffi::c_void, coinit: u32) -> i32;
    fn CoCreateInstance(
        rclsid: *const Guid,
        outer: *mut std::ffi::c_void,
        clsctx: u32,
        riid: *const Guid,
        ppv: *mut *mut std::ffi::c_void,
    ) -> i32;
}

fn with_endpoint<T>(f: impl FnOnce(*mut IAudioEndpointVolume) -> T) -> Option<T> {
    unsafe {
        let _ = CoInitializeEx(ptr::null_mut(), 0);
        let mut enumerator: *mut IMMDeviceEnumerator = ptr::null_mut();
        let hr = CoCreateInstance(
            &CLSID_MMDEVICE_ENUMERATOR,
            ptr::null_mut(),
            0x17, // CLSCTX_ALL
            &IID_IMMDEVICE_ENUMERATOR,
            (&mut enumerator as *mut *mut IMMDeviceEnumerator).cast(),
        );
        if hr < 0 || enumerator.is_null() {
            return None;
        }

        let mut device: *mut IMMDevice = ptr::null_mut();
        let hr_dev = ((*(*enumerator).vtbl).get_default_audio_endpoint)(
            enumerator,
            0, // eRender
            1, // eMultimedia
            &mut device,
        );
        if hr_dev < 0 || device.is_null() {
            ((*(*enumerator).vtbl).release)(enumerator);
            return None;
        }

        let mut vol: *mut IAudioEndpointVolume = ptr::null_mut();
        let hr_act = ((*(*device).vtbl).activate)(
            device,
            &IID_IAUDIO_ENDPOINT_VOLUME,
            0x17,
            ptr::null_mut(),
            (&mut vol as *mut *mut IAudioEndpointVolume).cast(),
        );

        let result = if hr_act >= 0 && !vol.is_null() {
            let r = f(vol);
            ((*(*vol).vtbl).release)(vol);
            Some(r)
        } else {
            None
        };

        ((*(*device).vtbl).release)(device);
        ((*(*enumerator).vtbl).release)(enumerator);
        result
    }
}

// IID_IAudioSessionManager2 {77AA99A0-1BD6-484F-8BC7-2C654C9A9B6F}
const IID_IAUDIO_SESSION_MANAGER2: Guid = Guid {
    data1: 0x77AA99A0,
    data2: 0x1BD6,
    data3: 0x484F,
    data4: [0x8B, 0xC7, 0x2C, 0x65, 0x4C, 0x9A, 0x9B, 0x6F],
};

// IID_IAudioSessionControl2 {BFB7FF88-7239-4FC9-8FA2-07C950BE9C6D}
const IID_IAUDIO_SESSION_CONTROL2: Guid = Guid {
    data1: 0xBFB7FF88,
    data2: 0x7239,
    data3: 0x4FC9,
    data4: [0x8F, 0xA2, 0x07, 0xC9, 0x50, 0xBE, 0x9C, 0x6D],
};

// IID_ISimpleAudioVolume {87CE5498-68D6-44E5-9215-6DA47EF883D8}
const IID_ISIMPLE_AUDIO_VOLUME: Guid = Guid {
    data1: 0x87CE5498,
    data2: 0x68D6,
    data3: 0x44E5,
    data4: [0x92, 0x15, 0x6D, 0xA4, 0x7E, 0xF8, 0x83, 0xD8],
};

#[repr(C)]
struct IUnknownVtbl {
    query_interface: unsafe extern "system" fn(*mut c_void, *const Guid, *mut *mut c_void) -> i32,
    add_ref: unsafe extern "system" fn(*mut c_void) -> u32,
    release: unsafe extern "system" fn(*mut c_void) -> u32,
}

#[repr(C)]
struct IAudioSessionManager2Vtbl {
    base: IUnknownVtbl,
    _get_audio_session_control: *const c_void,
    _get_simple_audio_volume: *const c_void,
    get_session_enumerator: unsafe extern "system" fn(*mut IAudioSessionManager2, *mut *mut IAudioSessionEnumerator) -> i32,
}

#[repr(C)]
struct IAudioSessionManager2 {
    vtbl: *const IAudioSessionManager2Vtbl,
}

#[repr(C)]
struct IAudioSessionEnumeratorVtbl {
    base: IUnknownVtbl,
    get_count: unsafe extern "system" fn(*mut IAudioSessionEnumerator, *mut i32) -> i32,
    get_session: unsafe extern "system" fn(*mut IAudioSessionEnumerator, i32, *mut *mut IAudioSessionControl) -> i32,
}

#[repr(C)]
struct IAudioSessionEnumerator {
    vtbl: *const IAudioSessionEnumeratorVtbl,
}

#[repr(C)]
struct IAudioSessionControlVtbl {
    base: IUnknownVtbl,
    get_state: unsafe extern "system" fn(*mut IAudioSessionControl, *mut i32) -> i32,
}

#[repr(C)]
struct IAudioSessionControl {
    vtbl: *const IAudioSessionControlVtbl,
}

#[repr(C)]
struct IAudioSessionControl2Vtbl {
    base: IUnknownVtbl,
    _ctrl_methods: [*const c_void; 9], // IAudioSessionControl methods (GetState..Unregister)
    _get_session_identifier: *const c_void,
    _get_session_instance_identifier: *const c_void,
    get_process_id: unsafe extern "system" fn(*mut IAudioSessionControl2, *mut u32) -> i32,
    is_system_sounds_session: unsafe extern "system" fn(*mut IAudioSessionControl2) -> i32,
}

#[repr(C)]
struct IAudioSessionControl2 {
    vtbl: *const IAudioSessionControl2Vtbl,
}

#[repr(C)]
struct ISimpleAudioVolumeVtbl {
    base: IUnknownVtbl,
    set_master_volume: unsafe extern "system" fn(*mut ISimpleAudioVolume, f32, *const Guid) -> i32,
    get_master_volume: unsafe extern "system" fn(*mut ISimpleAudioVolume, *mut f32) -> i32,
    set_mute: unsafe extern "system" fn(*mut ISimpleAudioVolume, i32, *const Guid) -> i32,
    get_mute: unsafe extern "system" fn(*mut ISimpleAudioVolume, *mut i32) -> i32,
}

#[repr(C)]
struct ISimpleAudioVolume {
    vtbl: *const ISimpleAudioVolumeVtbl,
}

#[link(name = "kernel32")]
unsafe extern "system" {
    fn OpenProcess(desired_access: u32, inherit_handle: i32, process_id: u32) -> *mut c_void;
    fn QueryFullProcessImageNameW(
        h_process: *mut c_void,
        flags: u32,
        exe_name: *mut u16,
        size: *mut u32,
    ) -> i32;
    fn CloseHandle(h_object: *mut c_void) -> i32;
}

fn process_name_for_pid(pid: u32) -> String {
    if pid == 0 {
        return "System Sounds".into();
    }
    unsafe {
        let h = OpenProcess(0x1000, 0, pid); // PROCESS_QUERY_LIMITED_INFORMATION
        if h.is_null() {
            return format!("App ({})", pid);
        }
        let mut buf = [0u16; 512];
        let mut len = buf.len() as u32;
        let ok = QueryFullProcessImageNameW(h, 0, buf.as_mut_ptr(), &mut len);
        CloseHandle(h);
        if ok == 0 || len == 0 {
            return format!("App ({})", pid);
        }
        let full = String::from_utf16_lossy(&buf[..len as usize]);
        let stem = full
            .rsplit(['\\', '/'])
            .next()
            .unwrap_or(&full)
            .strip_suffix(".exe")
            .or_else(|| full.rsplit(['\\', '/']).next())
            .unwrap_or("App");
        let mut chars = stem.chars();
        match chars.next() {
            Some(c) => format!("{}{}", c.to_uppercase(), chars.as_str()),
            None => format!("App ({})", pid),
        }
    }
}

fn with_audio_sessions<T>(
    mut f: impl FnMut(u32, bool, i32, *mut ISimpleAudioVolume),
    finish: impl FnOnce() -> T,
) -> Option<T> {
    unsafe {
        let _ = CoInitializeEx(ptr::null_mut(), 0);
        let mut enumerator: *mut IMMDeviceEnumerator = ptr::null_mut();
        let hr = CoCreateInstance(
            &CLSID_MMDEVICE_ENUMERATOR,
            ptr::null_mut(),
            0x17,
            &IID_IMMDEVICE_ENUMERATOR,
            (&mut enumerator as *mut *mut IMMDeviceEnumerator).cast(),
        );
        if hr < 0 || enumerator.is_null() {
            return None;
        }
        // Check all 3 default render roles: eConsole (0), eMultimedia (1), eCommunications (2)
        // so Discord/Zoom (Communications) and Chrome/Games/Spotify (Console/Multimedia) are all picked up!
        for role in [0u32, 1u32, 2u32] {
            let mut device: *mut IMMDevice = ptr::null_mut();
            let hr_dev = ((*(*enumerator).vtbl).get_default_audio_endpoint)(enumerator, 0, role, &mut device);
            if hr_dev < 0 || device.is_null() {
                continue;
            }
            let mut mgr: *mut IAudioSessionManager2 = ptr::null_mut();
            let hr_mgr = ((*(*device).vtbl).activate)(
                device,
                &IID_IAUDIO_SESSION_MANAGER2,
                0x17,
                ptr::null_mut(),
                (&mut mgr as *mut *mut IAudioSessionManager2).cast(),
            );
            if hr_mgr >= 0 && !mgr.is_null() {
                let mut sess_enum: *mut IAudioSessionEnumerator = ptr::null_mut();
                if ((*(*mgr).vtbl).get_session_enumerator)(mgr, &mut sess_enum) >= 0 && !sess_enum.is_null() {
                    let mut count: i32 = 0;
                    if ((*(*sess_enum).vtbl).get_count)(sess_enum, &mut count) >= 0 {
                        for idx in 0..count {
                            let mut ctrl: *mut IAudioSessionControl = ptr::null_mut();
                            if ((*(*sess_enum).vtbl).get_session)(sess_enum, idx, &mut ctrl) >= 0
                                && !ctrl.is_null()
                            {
                                let mut state: i32 = 0;
                                let _ = ((*(*ctrl).vtbl).get_state)(ctrl, &mut state);
                                let mut ctrl2: *mut IAudioSessionControl2 = ptr::null_mut();
                                let mut sav: *mut ISimpleAudioVolume = ptr::null_mut();
                                let q1 = ((*(*ctrl).vtbl).base.query_interface)(
                                    ctrl.cast(),
                                    &IID_IAUDIO_SESSION_CONTROL2,
                                    (&mut ctrl2 as *mut *mut IAudioSessionControl2).cast(),
                                );
                                let q2 = ((*(*ctrl).vtbl).base.query_interface)(
                                    ctrl.cast(),
                                    &IID_ISIMPLE_AUDIO_VOLUME,
                                    (&mut sav as *mut *mut ISimpleAudioVolume).cast(),
                                );
                                if q1 >= 0 && !ctrl2.is_null() && q2 >= 0 && !sav.is_null() {
                                    let mut pid: u32 = 0;
                                    let _ = ((*(*ctrl2).vtbl).get_process_id)(ctrl2, &mut pid);
                                    let is_sys = ((*(*ctrl2).vtbl).is_system_sounds_session)(ctrl2) == 0;
                                    f(if is_sys { 0 } else { pid }, is_sys, state, sav);
                                }
                                if !sav.is_null() {
                                    ((*(*sav).vtbl).base.release)(sav.cast());
                                }
                                if !ctrl2.is_null() {
                                    ((*(*ctrl2).vtbl).base.release)(ctrl2.cast());
                                }
                                ((*(*ctrl).vtbl).base.release)(ctrl.cast());
                            }
                        }
                    }
                    ((*(*sess_enum).vtbl).base.release)(sess_enum.cast());
                }
                ((*(*mgr).vtbl).base.release)(mgr.cast());
            }
            ((*(*device).vtbl).release)(device);
        }
        ((*(*enumerator).vtbl).release)(enumerator);
        Some(finish())
    }
}

/// Lists Windows audio sessions grouped cleanly by app name (so multi-process apps like
/// Discord or Chrome show as a single slider that controls all their audio streams).
pub fn list_app_audio_sessions() -> Vec<AppAudioSession> {
    let mut by_name: HashMap<String, AppAudioSession> = HashMap::new();
    let _ = with_audio_sessions(
        |pid, is_sys, state, sav| unsafe {
            // AudioSessionStateExpired = 2; skip expired sessions
            if state == 2 {
                return;
            }
            let mut scalar: f32 = 1.0;
            let mut muted: i32 = 0;
            let _ = ((*(*sav).vtbl).get_master_volume)(sav, &mut scalar);
            let _ = ((*(*sav).vtbl).get_mute)(sav, &mut muted);
            let vol = (scalar.clamp(0.0, 1.0) * 100.0).round() as u8;
            let name = if is_sys {
                "System Sounds".into()
            } else {
                process_name_for_pid(pid)
            };
            let key = name.to_lowercase();
            // Prefer active session (state == 1) when deduplicating multi-process apps
            let replace = match by_name.get(&key) {
                None => true,
                Some(_) => state == 1,
            };
            if replace {
                by_name.insert(
                    key,
                    AppAudioSession {
                        pid,
                        name,
                        volume: vol,
                        muted: muted != 0,
                    },
                );
            }
        },
        || {},
    );
    let mut list: Vec<AppAudioSession> = by_name.into_values().collect();
    list.sort_by(|a, b| {
        (a.pid == 0)
            .cmp(&(b.pid == 0))
            .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });
    list
}

pub fn set_app_volume(target_pid: u32, percent: u8) {
    let scalar = (percent.min(100) as f32) / 100.0;
    let target_name = if target_pid == 0 {
        "system sounds".to_string()
    } else {
        process_name_for_pid(target_pid).to_lowercase()
    };
    let _ = with_audio_sessions(
        |pid, is_sys, _, sav| unsafe {
            let matches = if target_pid == 0 {
                is_sys || pid == 0
            } else {
                pid == target_pid || (!is_sys && process_name_for_pid(pid).to_lowercase() == target_name)
            };
            if matches {
                let _ = ((*(*sav).vtbl).set_master_volume)(sav, scalar, ptr::null());
                if percent > 0 {
                    let _ = ((*(*sav).vtbl).set_mute)(sav, 0, ptr::null());
                }
            }
        },
        || {},
    );
}

pub fn set_app_muted(target_pid: u32, muted: bool) {
    let target_name = if target_pid == 0 {
        "system sounds".to_string()
    } else {
        process_name_for_pid(target_pid).to_lowercase()
    };
    let _ = with_audio_sessions(
        |pid, is_sys, _, sav| unsafe {
            let matches = if target_pid == 0 {
                is_sys || pid == 0
            } else {
                pid == target_pid || (!is_sys && process_name_for_pid(pid).to_lowercase() == target_name)
            };
            if matches {
                let _ = ((*(*sav).vtbl).set_mute)(sav, if muted { 1 } else { 0 }, ptr::null());
            }
        },
        || {},
    );
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_list_audio_sessions_live() {
        let sessions = list_app_audio_sessions();
        println!("Detected audio sessions ({}): {:?}", sessions.len(), sessions);
        assert!(!sessions.is_empty(), "Expected at least System Sounds or an active audio session");
    }
}

pub fn set_master_volume(percent: u8) -> Option<(u8, bool)> {
    let clamped = percent.min(100);
    let scalar = (clamped as f32) / 100.0;
    with_endpoint(|vol| unsafe {
        let _ = ((*(*vol).vtbl).set_master_vol_scalar)(vol, scalar, ptr::null());
        if clamped > 0 {
            let _ = ((*(*vol).vtbl).set_mute)(vol, 0, ptr::null());
        }
        let mut muted: i32 = 0;
        let _ = ((*(*vol).vtbl).get_mute)(vol, &mut muted);
        (clamped, muted != 0)
    })
}

pub fn get_master_volume() -> (u8, bool) {
    with_endpoint(|vol| unsafe {
        let mut scalar: f32 = 0.5;
        let mut muted: i32 = 0;
        let _ = ((*(*vol).vtbl).get_master_vol_scalar)(vol, &mut scalar);
        let _ = ((*(*vol).vtbl).get_mute)(vol, &mut muted);
        ((scalar.clamp(0.0, 1.0) * 100.0).round() as u8, muted != 0)
    })
    .unwrap_or((50, false))
}

pub fn get_default_output_name() -> String {
    use cpal::traits::{DeviceTrait, HostTrait};
    cpal::default_host()
        .default_output_device()
        .and_then(|d| d.name().ok())
        .unwrap_or_else(|| "Default Speakers".into())
}

/// Cycles the Windows default playback device (e.g., Headset <-> Speakers) using IPolicyConfig COM.
pub fn cycle_windows_audio_output() -> Result<String, String> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let ps = r#"
$ErrorActionPreference = 'Stop'
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;

[Guid("F8679F50-850A-41CF-9C72-430F290290C8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IPolicyConfig {
    int GetMixFormat(string id, IntPtr fmt);
    int GetDeviceFormat(string id, int def, IntPtr fmt);
    int ResetDeviceFormat(string id);
    int SetDeviceFormat(string id, IntPtr ep, IntPtr mix);
    int GetProcessingPeriod(string id, int def, IntPtr pm, IntPtr pd);
    int SetProcessingPeriod(string id, IntPtr pm);
    int GetShareMode(string id, IntPtr mode);
    int SetShareMode(string id, IntPtr mode);
    int GetPropertyValue(string id, int store, IntPtr key, IntPtr pv);
    int SetPropertyValue(string id, int store, IntPtr key, IntPtr pv);
    int SetDefaultEndpoint(string id, int role);
    int SetEndpointVisibility(string id, int vis);
}
[ComImport, Guid("870AF99C-171D-4F9E-AF0D-E63DF40C2BC9")]
class PolicyConfigClient {}

public static class AudioSwitcher {
    public static void SetDefault(string id) {
        var cfg = (IPolicyConfig)(new PolicyConfigClient());
        cfg.SetDefaultEndpoint(id, 0);
        cfg.SetDefaultEndpoint(id, 1);
        cfg.SetDefaultEndpoint(id, 2);
    }
}
"@
$cur = Get-CimInstance -Namespace root/cimv2 -ClassName Win32_SoundDevice -ErrorAction SilentlyContinue | Out-Null
$regPath = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Render'
$active = @()
Get-ChildItem $regPath -ErrorAction SilentlyContinue | ForEach-Object {
    $st = (Get-ItemProperty $_.PSPath -Name 'DeviceState' -ErrorAction SilentlyContinue).DeviceState
    if ($st -eq 1) {
        $props = Get-ItemProperty (Join-Path $_.PSPath 'Properties') -ErrorAction SilentlyContinue
        $friendly = $props.'{a45c254e-df1c-4efd-8020-67d146a850e0},2'
        $desc = $props.'{b3f8fa53-0004-438e-9003-51a46e139bfc},6'
        $label = if ($friendly -and $desc) { "$friendly ($desc)" } elseif ($friendly) { $friendly } else { $_.PSChildName }
        $active += [PSCustomObject]@{ Id = "{0.0.0.00000000}.$($_.PSChildName)"; Name = $label }
    }
}
if ($active.Count -lt 2) {
    Write-Output "SINGLE"
    exit 0
}
Add-Type -AssemblyName System.Windows.Forms | Out-Null
$sorted = $active | Sort-Object Name
$stateFile = Join-Path $env:LOCALAPPDATA 'OneControll\last_audio_idx.txt'
$idx = 0
if (Test-Path $stateFile) {
    $raw = Get-Content $stateFile -ErrorAction SilentlyContinue
    if ($raw -match '^\d+$') { $idx = ([int]$raw + 1) % $sorted.Count }
}
$next = $sorted[$idx]
[AudioSwitcher]::SetDefault($next.Id)
$null = New-Item -ItemType Directory -Force -Path (Split-Path $stateFile)
Set-Content -Path $stateFile -Value $idx
Write-Output $next.Name
"#;
    let out = std::process::Command::new("powershell")
        .args(["-NoProfile", "-Command", ps])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .map_err(|e| format!("Failed to switch audio: {}", e))?;
    let txt = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if txt == "SINGLE" {
        Ok(get_default_output_name())
    } else if !txt.is_empty() && out.status.success() {
        Ok(txt)
    } else {
        Ok(get_default_output_name())
    }
}
