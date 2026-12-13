//! Real Windows Virtual Extended Display powered by Parsec Virtual Display Driver (IddCx).
//!
//! Creates and removes a genuine second extended monitor ("Desktop 2") dynamically via
//! DeviceIoControl — zero reboot, full multi-monitor cursor edge traversal, and clean
//! automatic teardown when disabled or when OneControll exits.

use crate::screen::ScreenStreamer;
use std::ffi::c_void;
use std::ptr::{null, null_mut};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

#[cfg(windows)]
mod win {
    use super::*;

    #[repr(C)]
    #[derive(Clone, Copy)]
    pub struct Guid {
        pub data1: u32,
        pub data2: u16,
        pub data3: u16,
        pub data4: [u8; 8],
    }

    /// Parsec Virtual Display Adapter device interface GUID:
    /// {00b41627-04c4-429e-a26e-0265cf50c8fa}
    pub const PARSEC_VDD_DEVINTERFACE: Guid = Guid {
        data1: 0x00b41627,
        data2: 0x04c4,
        data3: 0x429e,
        data4: [0xa2, 0x6e, 0x02, 0x65, 0xcf, 0x50, 0xc8, 0xfa],
    };

    pub const VDD_IOCTL_ADD: u32 = 0x0022_e004;
    pub const VDD_IOCTL_REMOVE: u32 = 0x0022_a008;
    pub const VDD_IOCTL_UPDATE: u32 = 0x0022_a00c;

    pub const DIGCF_PRESENT: u32 = 0x0000_0002;
    pub const DIGCF_DEVICEINTERFACE: u32 = 0x0000_0010;

    pub const GENERIC_READ: u32 = 0x8000_0000;
    pub const GENERIC_WRITE: u32 = 0x4000_0000;
    pub const FILE_SHARE_READ: u32 = 0x0000_0001;
    pub const FILE_SHARE_WRITE: u32 = 0x0000_0002;
    pub const OPEN_EXISTING: u32 = 3;
    pub const FILE_ATTRIBUTE_NORMAL: u32 = 0x0000_0080;
    pub const FILE_FLAG_OVERLAPPED: u32 = 0x4000_0000;
    pub const INVALID_HANDLE_VALUE: *mut c_void = -1isize as *mut c_void;
    pub const WAIT_OBJECT_0: u32 = 0;
    pub const SDC_TOPOLOGY_EXTEND: u32 = 0x0000_0004;
    pub const SDC_APPLY: u32 = 0x0000_0080;

    #[repr(C)]
    pub struct SpDeviceInterfaceData {
        pub cb_size: u32,
        pub interface_class_guid: Guid,
        pub flags: u32,
        pub reserved: usize,
    }

    #[repr(C)]
    pub struct Overlapped {
        pub internal: usize,
        pub internal_high: usize,
        pub offset: u32,
        pub offset_high: u32,
        pub h_event: *mut c_void,
    }

    #[link(name = "setupapi")]
    unsafe extern "system" {
        pub fn SetupDiGetClassDevsW(
            class_guid: *const Guid,
            enumerator: *const u16,
            hwnd_parent: *mut c_void,
            flags: u32,
        ) -> *mut c_void;

        pub fn SetupDiEnumDeviceInterfaces(
            device_info_set: *mut c_void,
            device_info_data: *mut c_void,
            interface_class_guid: *const Guid,
            member_index: u32,
            device_interface_data: *mut SpDeviceInterfaceData,
        ) -> i32;

        pub fn SetupDiGetDeviceInterfaceDetailW(
            device_info_set: *mut c_void,
            device_interface_data: *mut SpDeviceInterfaceData,
            device_interface_detail_data: *mut c_void,
            device_interface_detail_data_size: u32,
            required_size: *mut u32,
            device_info_data: *mut c_void,
        ) -> i32;

        pub fn SetupDiDestroyDeviceInfoList(device_info_set: *mut c_void) -> i32;
    }

    #[link(name = "kernel32")]
    unsafe extern "system" {
        pub fn CreateFileW(
            lp_file_name: *const u16,
            dw_desired_access: u32,
            dw_share_mode: u32,
            lp_security_attributes: *mut c_void,
            dw_creation_disposition: u32,
            dw_flags_and_attributes: u32,
            h_template_file: *mut c_void,
        ) -> *mut c_void;

        pub fn DeviceIoControl(
            h_device: *mut c_void,
            dw_io_control_code: u32,
            lp_in_buffer: *const c_void,
            n_in_buffer_size: u32,
            lp_out_buffer: *mut c_void,
            n_out_buffer_size: u32,
            lp_bytes_returned: *mut u32,
            lp_overlapped: *mut Overlapped,
        ) -> i32;

        pub fn CreateEventW(
            lp_event_attributes: *mut c_void,
            b_manual_reset: i32,
            b_initial_state: i32,
            lp_name: *const u16,
        ) -> *mut c_void;

        pub fn WaitForSingleObject(h_handle: *mut c_void, dw_milliseconds: u32) -> u32;

        pub fn GetOverlappedResult(
            h_file: *mut c_void,
            lp_overlapped: *mut Overlapped,
            lp_number_of_bytes_transferred: *mut u32,
            b_wait: i32,
        ) -> i32;

        pub fn CloseHandle(h_object: *mut c_void) -> i32;
    }

    #[link(name = "user32")]
    unsafe extern "system" {
        pub fn SetDisplayConfig(
            num_path_array_elements: u32,
            path_array: *const c_void,
            num_mode_info_array_elements: u32,
            mode_info_array: *const c_void,
            flags: u32,
        ) -> i32;
    }

    /// Switches Windows display topology to Extend (same Win32 API as Win+P -> Extend)
    /// so the virtual 2nd monitor is an independent extended display, never a mirror.
    pub fn set_extend_topology() -> bool {
        unsafe {
            SetDisplayConfig(0, null(), 0, null(), SDC_TOPOLOGY_EXTEND | SDC_APPLY) == 0
        }
    }

    pub fn open_vdd_handle() -> Result<*mut c_void, String> {
        unsafe {
            let dev_info = SetupDiGetClassDevsW(
                &PARSEC_VDD_DEVINTERFACE,
                null(),
                null_mut(),
                DIGCF_PRESENT | DIGCF_DEVICEINTERFACE,
            );
            if dev_info.is_null() || dev_info == INVALID_HANDLE_VALUE {
                return Err("Parsec Virtual Display Driver is not installed.".into());
            }

            let mut iface_data = SpDeviceInterfaceData {
                cb_size: std::mem::size_of::<SpDeviceInterfaceData>() as u32,
                interface_class_guid: PARSEC_VDD_DEVINTERFACE,
                flags: 0,
                reserved: 0,
            };

            let mut found_handle: Option<*mut c_void> = None;
            let mut idx = 0u32;
            while SetupDiEnumDeviceInterfaces(
                dev_info,
                null_mut(),
                &PARSEC_VDD_DEVINTERFACE,
                idx,
                &mut iface_data,
            ) != 0
            {
                idx += 1;
                let mut required_size = 0u32;
                SetupDiGetDeviceInterfaceDetailW(
                    dev_info,
                    &mut iface_data,
                    null_mut(),
                    0,
                    &mut required_size,
                    null_mut(),
                );
                if required_size <= 4 {
                    continue;
                }

                let mut buf = vec![0u8; required_size as usize];
                // On 64-bit Windows, sizeof(SP_DEVICE_INTERFACE_DETAIL_DATA_W) == 8 (4-byte cbSize + 2-byte WCHAR + 2-byte pad)
                let cb_size: u32 = if cfg!(target_pointer_width = "64") { 8 } else { 6 };
                buf[0..4].copy_from_slice(&cb_size.to_le_bytes());

                if SetupDiGetDeviceInterfaceDetailW(
                    dev_info,
                    &mut iface_data,
                    buf.as_mut_ptr() as *mut c_void,
                    required_size,
                    null_mut(),
                    null_mut(),
                ) != 0
                {
                    let path_ptr = buf.as_ptr().add(4) as *const u16;
                    let handle = CreateFileW(
                        path_ptr,
                        GENERIC_READ | GENERIC_WRITE,
                        FILE_SHARE_READ | FILE_SHARE_WRITE,
                        null_mut(),
                        OPEN_EXISTING,
                        FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OVERLAPPED,
                        null_mut(),
                    );
                    if !handle.is_null() && handle != INVALID_HANDLE_VALUE {
                        found_handle = Some(handle);
                        break;
                    }
                }
            }

            SetupDiDestroyDeviceInfoList(dev_info);
            found_handle.ok_or_else(|| {
                "Parsec Virtual Display Adapter device not found. Install Parsec VDD first.".into()
            })
        }
    }

    pub fn vdd_ioctl(handle: *mut c_void, code: u32, data: &[u8]) -> Result<u32, String> {
        unsafe {
            let mut in_buf = [0u8; 32];
            let copy_len = data.len().min(in_buf.len());
            in_buf[..copy_len].copy_from_slice(&data[..copy_len]);

            let mut out_val: u32 = 0;
            let event = CreateEventW(null_mut(), 1, 0, null());
            if event.is_null() {
                return Err("Failed to create overlapped event".into());
            }

            let mut ov = Overlapped {
                internal: 0,
                internal_high: 0,
                offset: 0,
                offset_high: 0,
                h_event: event,
            };

            let mut returned: u32 = 0;
            let ok = DeviceIoControl(
                handle,
                code,
                in_buf.as_ptr() as *const c_void,
                in_buf.len() as u32,
                &mut out_val as *mut u32 as *mut c_void,
                std::mem::size_of::<u32>() as u32,
                &mut returned,
                &mut ov,
            );

            if ok == 0 {
                let wait = WaitForSingleObject(event, 4000);
                if wait != WAIT_OBJECT_0 {
                    CloseHandle(event);
                    return Err(format!("VDD IOCTL 0x{:08x} timed out", code));
                }
                if GetOverlappedResult(handle, &mut ov, &mut returned, 0) == 0 {
                    CloseHandle(event);
                    return Err(format!("VDD IOCTL 0x{:08x} failed", code));
                }
            }

            CloseHandle(event);
            Ok(out_val)
        }
    }

    pub fn vdd_add(handle: *mut c_void) -> Result<u32, String> {
        let idx = vdd_ioctl(handle, VDD_IOCTL_ADD, &[])?;
        let _ = vdd_ioctl(handle, VDD_IOCTL_UPDATE, &[]);
        Ok(idx)
    }

    pub fn vdd_update(handle: *mut c_void) {
        let _ = vdd_ioctl(handle, VDD_IOCTL_UPDATE, &[]);
    }

    pub fn vdd_remove(handle: *mut c_void, index: u32) {
        // Parsec VDD expects 16-bit big-endian display index
        let be = (index as u16).to_be_bytes();
        let _ = vdd_ioctl(handle, VDD_IOCTL_REMOVE, &be);
        let _ = vdd_ioctl(handle, VDD_IOCTL_UPDATE, &[]);
    }

    pub fn close_handle(handle: *mut c_void) {
        unsafe {
            CloseHandle(handle);
        }
    }
}

pub struct VirtualDisplayManager {
    active: Arc<AtomicBool>,
    display_index: Arc<AtomicU32>,
    lock: Mutex<()>,
}

impl VirtualDisplayManager {
    pub fn new() -> Self {
        Self {
            active: Arc::new(AtomicBool::new(false)),
            display_index: Arc::new(AtomicU32::new(0)),
            lock: Mutex::new(()),
        }
    }

    pub fn is_active(&self) -> bool {
        self.active.load(Ordering::Relaxed)
    }

    pub fn is_driver_installed(&self) -> bool {
        #[cfg(windows)]
        {
            if let Ok(h) = win::open_vdd_handle() {
                win::close_handle(h);
                return true;
            }
        }
        false
    }

    /// Creates a real extended Desktop 2 virtual monitor via Parsec VDD and enforces
    /// Windows Extend topology (`SetDisplayConfig`) so it acts as an independent 2nd display
    /// (never a mirror of the primary monitor).
    pub fn enable(&self) -> Result<u32, String> {
        let _guard = self.lock.lock().unwrap();
        if self.active.load(Ordering::Relaxed) {
            #[cfg(windows)]
            {
                if ScreenStreamer::monitor_count() < 2 {
                    let _ = win::set_extend_topology();
                    thread::sleep(Duration::from_millis(400));
                }
            }
            return Ok(ScreenStreamer::monitor_count());
        }

        #[cfg(windows)]
        {
            let handle = win::open_vdd_handle()?;
            let idx = match win::vdd_add(handle) {
                Ok(i) => i,
                Err(e) => {
                    win::close_handle(handle);
                    return Err(e);
                }
            };

            self.display_index.store(idx, Ordering::Relaxed);
            self.active.store(true, Ordering::Relaxed);

            // Keep-alive worker thread owns the handle until `active` becomes false.
            let active_flag = self.active.clone();
            let raw_handle = handle as usize;
            thread::spawn(move || {
                let h = raw_handle as *mut c_void;
                while active_flag.load(Ordering::Relaxed) {
                    win::vdd_update(h);
                    thread::sleep(Duration::from_millis(100));
                }
                win::vdd_remove(h, idx);
                thread::sleep(Duration::from_millis(80));
                win::close_handle(h);
            });

            // Wait briefly for Windows PnP to attach the new Parsec virtual monitor, then force Extend mode
            // (identical to Win+P -> Extend) and retry until Windows exposes 2 distinct non-overlapping monitors.
            thread::sleep(Duration::from_millis(300));
            let _ = win::set_extend_topology();

            let deadline = Instant::now() + Duration::from_millis(4500);
            let mut last_extend_try = Instant::now();
            let mut tried_display_switch = false;
            let mut count = ScreenStreamer::monitor_count();
            while count < 2 && Instant::now() < deadline {
                if last_extend_try.elapsed() >= Duration::from_millis(650) {
                    if !win::set_extend_topology() && !tried_display_switch {
                        tried_display_switch = true;
                        let _ = std::process::Command::new("DisplaySwitch.exe")
                            .arg("/extend")
                            .spawn();
                    }
                    last_extend_try = Instant::now();
                }
                thread::sleep(Duration::from_millis(120));
                count = ScreenStreamer::monitor_count();
            }

            if count < 2 {
                // Clean up virtual display if Windows failed to extend onto it
                self.active.store(false, Ordering::Relaxed);
                return Err(
                    "Virtual display was added but Windows stayed in single/mirror mode. Press Win+P -> Extend and try again."
                        .into(),
                );
            }

            Ok(count)
        }

        #[cfg(not(windows))]
        {
            Err("Virtual Display is only supported on Windows.".into())
        }
    }

    /// Cleanly removes the virtual Desktop 2 monitor.
    pub fn disable(&self) -> u32 {
        let _guard = self.lock.lock().unwrap();
        if self.active.swap(false, Ordering::Relaxed) {
            // Wait briefly for the keep-alive thread to send VDD_IOCTL_REMOVE
            thread::sleep(Duration::from_millis(300));
        }
        ScreenStreamer::monitor_count()
    }

    /// Installs Parsec VDD if missing, OR automatically repairs/restarts it (elevated UAC
    /// Disable -> Enable / pnputil /restart-device) if it is already installed in an Error/Disabled
    /// state (e.g. Code 43 CM_PROB_FAILED_POST_START). Calls `on_done(is_ready)` when finished.
    pub fn install_or_repair_driver_async<F>(on_done: F)
    where
        F: Fn(bool) + Send + 'static,
    {
        thread::spawn(move || {
            #[cfg(windows)]
            {
                use std::os::windows::process::CommandExt;
                const CREATE_NO_WINDOW: u32 = 0x0800_0000;

                // 1. Check whether Parsec Virtual Display Adapter is already present in PnP
                let check_ps = r#"
$d = Get-PnpDevice -Class Display -ErrorAction SilentlyContinue | Where-Object { $_.FriendlyName -like '*Parsec Virtual Display*' } | Select-Object -First 1
if ($d) { Write-Output "$($d.Status)|$($d.InstanceId)" }
"#;
                let existing = std::process::Command::new("powershell")
                    .args(["-NoProfile", "-Command", check_ps])
                    .creation_flags(CREATE_NO_WINDOW)
                    .output()
                    .ok()
                    .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
                    .unwrap_or_default();

                if !existing.is_empty() {
                    // Driver is already on the PC (likely Status=Error / CM_PROB_FAILED_POST_START or Disabled) -> repair/restart it!
                    let repair_cmd = r#"
$devs = Get-PnpDevice -Class Display -ErrorAction SilentlyContinue | Where-Object { $_.FriendlyName -like '*Parsec Virtual Display*' }
foreach ($d in $devs) {
    Disable-PnpDevice -InstanceId $d.InstanceId -Confirm:$false -ErrorAction SilentlyContinue
    Start-Sleep -Milliseconds 700
    Enable-PnpDevice -InstanceId $d.InstanceId -Confirm:$false -ErrorAction SilentlyContinue
    Start-Sleep -Milliseconds 700
    pnputil /restart-device "$($d.InstanceId)" | Out-Null
}
"#;
                    let launcher = format!(
                        "Start-Process powershell -Verb RunAs -Wait -WindowStyle Hidden -ArgumentList '-NoProfile','-Command',@'\n{}\n'@",
                        repair_cmd
                    );
                    let _ = std::process::Command::new("powershell")
                        .args(["-NoProfile", "-Command", &launcher])
                        .creation_flags(CREATE_NO_WINDOW)
                        .status();
                } else {
                    // Not installed yet -> install via winget
                    let _ = std::process::Command::new("winget")
                        .args([
                            "install",
                            "--id",
                            "Parsec.ParsecVDD",
                            "--silent",
                            "--accept-package-agreements",
                            "--accept-source-agreements",
                        ])
                        .creation_flags(CREATE_NO_WINDOW)
                        .status();
                }

                thread::sleep(Duration::from_millis(800));
                let ready = if let Ok(h) = win::open_vdd_handle() {
                    win::close_handle(h);
                    true
                } else {
                    false
                };
                on_done(ready);
            }
            #[cfg(not(windows))]
            {
                on_done(false);
            }
        });
    }
}

impl Drop for VirtualDisplayManager {
    fn drop(&mut self) {
        if self.active.swap(false, Ordering::Relaxed) {
            thread::sleep(Duration::from_millis(250));
        }
    }
}
