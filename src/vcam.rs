use std::ffi::OsStr;
use std::fs::{self, OpenOptions};
use std::os::windows::ffi::OsStrExt;
use std::path::PathBuf;
use std::process::Command;
use std::ptr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;

const CAM_WIDTH: usize = 1280;
const CAM_HEIGHT: usize = 720;
const NV12_SIZE: usize = CAM_WIDTH * CAM_HEIGHT * 3 / 2;
const SHM_HEADER_SIZE: usize = 20; // seq(4) + width(4) + height(4) + active(4) + front_idx(4)
const SHM_TOTAL_SIZE: usize = SHM_HEADER_SIZE + NV12_SIZE * 2; // Double-buffered (zero flicker!)
const SHM_FILE_PATH: &str = r"C:\ProgramData\OneControll\cam_shm.bin";
const VCAM_CLSID: &str = "{7E4A91B2-5C3D-4F18-9A62-1D8E3B5F7A21}";
const VCAM_DSHOW_CLSID: &str = "{8F5B02C3-6D4E-4A29-8B73-2E9F4C6A8B32}";

#[repr(C)]
struct IMFVirtualCameraVtbl {
    // IUnknown
    query_interface: unsafe extern "system" fn(*mut IMFVirtualCamera, *const [u8; 16], *mut *mut std::ffi::c_void) -> i32,
    add_ref: unsafe extern "system" fn(*mut IMFVirtualCamera) -> u32,
    release: unsafe extern "system" fn(*mut IMFVirtualCamera) -> u32,
    // IMFAttributes (30 methods)
    _attrs: [*const std::ffi::c_void; 30],
    // IMFVirtualCamera
    add_device_source_info: *const std::ffi::c_void,
    add_property: *const std::ffi::c_void,
    add_registry_entry: *const std::ffi::c_void,
    start: unsafe extern "system" fn(*mut IMFVirtualCamera, *mut std::ffi::c_void) -> i32,
    stop: unsafe extern "system" fn(*mut IMFVirtualCamera) -> i32,
    remove: unsafe extern "system" fn(*mut IMFVirtualCamera) -> i32,
}

#[repr(C)]
struct IMFVirtualCamera {
    lp_vtbl: *const IMFVirtualCameraVtbl,
}

#[link(name = "kernel32")]
unsafe extern "system" {
    fn LoadLibraryW(name: *const u16) -> *mut std::ffi::c_void;
    fn GetProcAddress(module: *mut std::ffi::c_void, name: *const u8) -> *mut std::ffi::c_void;
    fn CreateFileW(
        name: *const u16,
        access: u32,
        share: u32,
        sec: *mut std::ffi::c_void,
        disp: u32,
        flags: u32,
        tmpl: *mut std::ffi::c_void,
    ) -> *mut std::ffi::c_void;
    fn CreateFileMappingW(
        file: *mut std::ffi::c_void,
        attrs: *mut std::ffi::c_void,
        protect: u32,
        max_high: u32,
        max_low: u32,
        name: *const u16,
    ) -> *mut std::ffi::c_void;
    fn MapViewOfFile(
        map: *mut std::ffi::c_void,
        access: u32,
        off_high: u32,
        off_low: u32,
        bytes: usize,
    ) -> *const u8;
    fn UnmapViewOfFile(addr: *const u8) -> i32;
    fn CloseHandle(h: *mut std::ffi::c_void) -> i32;
}

#[link(name = "ole32")]
unsafe extern "system" {
    fn CoInitializeEx(reserved: *mut std::ffi::c_void, coinit: u32) -> i32;
}

type FnMfStartup = unsafe extern "system" fn(u32, u32) -> i32;
type FnMfCreateVirtualCamera = unsafe extern "system" fn(
    i32,               // MFVirtualCameraType_SoftwareCameraSource = 0
    i32,               // MFVirtualCameraLifetime_Session = 0
    i32,               // MFVirtualCameraAccess_CurrentUser = 0
    *const u16,        // friendlyName
    *const u16,        // sourceId (CLSID string)
    *const [u8; 16],   // categories
    u32,               // categoryCount
    *mut *mut IMFVirtualCamera,
) -> i32;

fn to_wide(s: &str) -> Vec<u16> {
    OsStr::new(s).encode_wide().chain(Some(0)).collect()
}

struct ShmMapping {
    _file: *mut std::ffi::c_void,
    _map: *mut std::ffi::c_void,
    ptr: *mut u8,
    seq: i32,
    front_idx: i32,
}

unsafe impl Send for ShmMapping {}

impl Drop for ShmMapping {
    fn drop(&mut self) {
        unsafe {
            if !self.ptr.is_null() {
                UnmapViewOfFile(self.ptr);
            }
            if !self._map.is_null() {
                CloseHandle(self._map);
            }
            if !self._file.is_null() {
                CloseHandle(self._file);
            }
        }
    }
}

struct VCamHandle(*mut IMFVirtualCamera);
unsafe impl Send for VCamHandle {}

pub struct VirtualCamController {
    pub active: AtomicBool,
    shm: Mutex<Option<ShmMapping>>,
    vcam: Mutex<Option<VCamHandle>>,
}

impl VirtualCamController {
    pub fn new() -> Self {
        let shm = Self::open_or_create_shm();
        Self {
            active: AtomicBool::new(false),
            shm: Mutex::new(shm),
            vcam: Mutex::new(None),
        }
    }

    fn open_or_create_shm() -> Option<ShmMapping> {
        let path = PathBuf::from(SHM_FILE_PATH);
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
            // Ensure Windows Frame Server (LOCAL SERVICE) can always read cam_shm.bin
            let _ = Command::new("icacls")
                .args([parent.to_string_lossy().as_ref(), "/grant", "*S-1-1-0:(OI)(CI)RX", "/Q"])
                .output();
        }
        // Pre-size the shared memory backing file to SHM_TOTAL_SIZE
        if let Ok(f) = OpenOptions::new().create(true).read(true).write(true).open(&path) {
            let _ = f.set_len(SHM_TOTAL_SIZE as u64);
        }

        unsafe {
            let wide = to_wide(SHM_FILE_PATH);
            let h_file = CreateFileW(
                wide.as_ptr(),
                0xC000_0000, // GENERIC_READ | GENERIC_WRITE
                0x0000_0007, // FILE_SHARE_READ | WRITE | DELETE
                ptr::null_mut(),
                4, // OPEN_ALWAYS
                0x80, // FILE_ATTRIBUTE_NORMAL
                ptr::null_mut(),
            );
            if h_file.is_null() || h_file as isize == -1 {
                return None;
            }
            let h_map = CreateFileMappingW(
                h_file,
                ptr::null_mut(),
                0x04, // PAGE_READWRITE
                0,
                SHM_TOTAL_SIZE as u32,
                ptr::null(),
            );
            if h_map.is_null() {
                CloseHandle(h_file);
                return None;
            }
            let ptr = MapViewOfFile(h_map, 0x0002 | 0x0004, 0, 0, SHM_TOTAL_SIZE) as *mut u8;
            if ptr.is_null() {
                CloseHandle(h_map);
                CloseHandle(h_file);
                return None;
            }

            // Initialize header
            let header = std::slice::from_raw_parts_mut(ptr as *mut u32, 5);
            header[0] = 0;
            header[1] = CAM_WIDTH as u32;
            header[2] = CAM_HEIGHT as u32;
            header[3] = 0;
            header[4] = 0;

            Some(ShmMapping {
                _file: h_file,
                _map: h_map,
                ptr,
                seq: 0,
                front_idx: 0,
            })
        }
    }

    pub fn is_dll_registered() -> bool {
        Self::is_clsid_registered(VCAM_CLSID)
    }

    pub fn is_dshow_dll_registered() -> bool {
        Self::is_clsid_registered(VCAM_DSHOW_CLSID)
    }

    fn is_clsid_registered(clsid: &str) -> bool {
        Command::new("reg")
            .args([
                "query",
                &format!(r"HKLM\SOFTWARE\Classes\CLSID\{}\InprocServer32", clsid),
            ])
            .output()
            .map(|o| o.status.success())
            .unwrap_or(false)
    }

    fn find_dll_by_name(file_name: &str) -> Option<PathBuf> {
        if let Ok(exe) = std::env::current_exe() {
            if let Some(dir) = exe.parent() {
                let candidate = dir.join(file_name);
                if candidate.exists() {
                    return Some(candidate);
                }
            }
        }
        let fallback = PathBuf::from(r"target\release").join(file_name);
        if fallback.exists() {
            return Some(fs::canonicalize(&fallback).unwrap_or(fallback));
        }
        None
    }

    #[allow(dead_code)]
    pub fn find_vcam_dll() -> Option<PathBuf> {
        Self::find_dll_by_name("onecontroll_vcam.dll")
    }

    #[allow(dead_code)]
    pub fn find_dshow_vcam_dll() -> Option<PathBuf> {
        Self::find_dll_by_name("onecontroll_vcam_dshow.dll")
    }

    fn register_specific_dll_elevated(dll_name: &str, clsid: &str) -> Result<(), String> {
        let dll = Self::find_dll_by_name(dll_name)
            .ok_or_else(|| format!("{} not found next to one-controll.exe", dll_name))?;
        let dll_str = dll.to_string_lossy().replace('\'', "''");
        let ps = format!(
            "Start-Process regsvr32.exe -ArgumentList '/s','\"{}\"' -Verb RunAs -Wait",
            dll_str
        );
        let status = Command::new("powershell")
            .args(["-NoProfile", "-Command", &ps])
            .status()
            .map_err(|e| format!("Failed to invoke regsvr32: {}", e))?;
        if status.success() && Self::is_clsid_registered(clsid) {
            Ok(())
        } else {
            Err("Virtual camera DLL registration was cancelled or failed.".into())
        }
    }

    pub fn register_dll_elevated() -> Result<(), String> {
        Self::register_specific_dll_elevated("onecontroll_vcam.dll", VCAM_CLSID)
    }

    pub fn register_dshow_dll_elevated() -> Result<(), String> {
        Self::register_specific_dll_elevated("onecontroll_vcam_dshow.dll", VCAM_DSHOW_CLSID)
    }

    fn supports_win11_mf_vcam() -> bool {
        unsafe {
            let mfsensor = LoadLibraryW(to_wide("mfsensorgroup.dll").as_ptr());
            if mfsensor.is_null() {
                return false;
            }
            !GetProcAddress(mfsensor, b"MFCreateVirtualCamera\0".as_ptr()).is_null()
        }
    }

    pub fn start_virtual_camera(&self) -> Result<String, String> {
        if self.active.load(Ordering::Relaxed) {
            return Ok("OneControll Camera is already active.".into());
        }

        // Automatic Windows 10 DirectShow fallback when MFCreateVirtualCamera (Win 11+) is unavailable
        if !Self::supports_win11_mf_vcam() {
            if !Self::is_dshow_dll_registered() {
                Self::register_dshow_dll_elevated()?;
            }
            self.active.store(true, Ordering::Relaxed);
            return Ok(
                "OneControll Camera (Windows 10 DirectShow) is live! Select 'OneControll Camera' in Discord, Zoom, or OBS."
                    .into(),
            );
        }

        if !Self::is_dll_registered() {
            Self::register_dll_elevated()?;
        }

        unsafe {
            let _ = CoInitializeEx(ptr::null_mut(), 0); // COINIT_MULTITHREADED

            let mfplat = LoadLibraryW(to_wide("mfplat.dll").as_ptr());
            if !mfplat.is_null() {
                let p_startup = GetProcAddress(mfplat, b"MFStartup\0".as_ptr());
                if !p_startup.is_null() {
                    let startup: FnMfStartup = std::mem::transmute(p_startup);
                    let _ = startup(0x0002_0070, 0); // MF_VERSION
                }
            }

            let mfsensor = LoadLibraryW(to_wide("mfsensorgroup.dll").as_ptr());
            if mfsensor.is_null() {
                return Err("MFCreateVirtualCamera requires Windows 11.".into());
            }
            let p_create = GetProcAddress(mfsensor, b"MFCreateVirtualCamera\0".as_ptr());
            if p_create.is_null() {
                return Err("MFCreateVirtualCamera not available on this Windows build.".into());
            }
            let create_vcam: FnMfCreateVirtualCamera = std::mem::transmute(p_create);

            let friendly = to_wide("OneControll Camera");
            let clsid = to_wide(VCAM_CLSID);
            let mut vcam_ptr: *mut IMFVirtualCamera = ptr::null_mut();

            let hr = create_vcam(
                0, // MFVirtualCameraType_SoftwareCameraSource
                0, // MFVirtualCameraLifetime_Session
                0, // MFVirtualCameraAccess_CurrentUser
                friendly.as_ptr(),
                clsid.as_ptr(),
                ptr::null(),
                0,
                &mut vcam_ptr,
            );
            if hr < 0 || vcam_ptr.is_null() {
                return Err(format!("MFCreateVirtualCamera failed (HRESULT 0x{:08X})", hr as u32));
            }

            let hr_start = ((*(*vcam_ptr).lp_vtbl).start)(vcam_ptr, ptr::null_mut());
            if hr_start < 0 {
                ((*(*vcam_ptr).lp_vtbl).release)(vcam_ptr);
                return Err(format!("VirtualCamera.Start failed (HRESULT 0x{:08X})", hr_start as u32));
            }

            *self.vcam.lock().unwrap() = Some(VCamHandle(vcam_ptr));
            self.active.store(true, Ordering::Relaxed);
            Ok("OneControll Camera is live! Select 'OneControll Camera' in Discord or Messenger.".into())
        }
    }

    pub fn stop_virtual_camera(&self) {
        self.active.store(false, Ordering::Relaxed);
        self.set_stream_active(false);
        if let Some(handle) = self.vcam.lock().unwrap().take() {
            unsafe {
                let _ = ((*(*handle.0).lp_vtbl).stop)(handle.0);
                let _ = ((*(*handle.0).lp_vtbl).remove)(handle.0);
                ((*(*handle.0).lp_vtbl).release)(handle.0);
            }
        }
    }

    pub fn set_stream_active(&self, active: bool) {
        if let Some(shm) = self.shm.lock().unwrap().as_mut() {
            unsafe {
                let header = std::slice::from_raw_parts_mut(shm.ptr as *mut u32, 4);
                header[3] = if active { 1 } else { 0 };
            }
        }
    }

    /// Scales/letterboxes incoming RGB8 phone camera frame into the BACK NV12 buffer,
    /// then atomically flips `front_idx` so Frame Server never reads a half-written frame (zero flicker!).
    pub fn write_rgb_frame(&self, src_w: u32, src_h: u32, rgb: &[u8]) {
        if !self.active.load(Ordering::Relaxed) {
            return;
        }
        let mut guard = self.shm.lock().unwrap();
        let Some(shm) = guard.as_mut() else { return };
        if src_w == 0 || src_h == 0 || rgb.len() < (src_w * src_h * 3) as usize {
            return;
        }

        let back_idx: usize = if shm.front_idx == 0 { 1 } else { 0 };

        unsafe {
            let dst = std::slice::from_raw_parts_mut(
                shm.ptr.add(SHM_HEADER_SIZE + back_idx * NV12_SIZE),
                NV12_SIZE,
            );
            let (y_plane, uv_plane) = dst.split_at_mut(CAM_WIDTH * CAM_HEIGHT);

            // Compute letterboxed fit inside 1280x720
            let scale_x = CAM_WIDTH as f32 / src_w as f32;
            let scale_y = CAM_HEIGHT as f32 / src_h as f32;
            let scale = scale_x.min(scale_y);
            let draw_w = ((src_w as f32 * scale).round() as usize).clamp(2, CAM_WIDTH) & !1;
            let draw_h = ((src_h as f32 * scale).round() as usize).clamp(2, CAM_HEIGHT) & !1;
            let off_x = ((CAM_WIDTH - draw_w) / 2) & !1;
            let off_y = ((CAM_HEIGHT - draw_h) / 2) & !1;

            // Clear background to matte dark if letterboxed
            if draw_w < CAM_WIDTH || draw_h < CAM_HEIGHT {
                y_plane.fill(16);
                uv_plane.fill(128);
            }

            let sw = src_w as usize;
            let sh = src_h as usize;

            // Precompute X source byte offsets once per frame (eliminates ~920k divisions/frame!)
            let mut x_map = [0usize; CAM_WIDTH];
            for dx in 0..draw_w {
                x_map[dx] = ((dx * sw) / draw_w) * 3;
            }
            let src_stride = sw * 3;

            for dy in 0..draw_h {
                let sy = (dy * sh) / draw_h;
                let dst_y_row = (off_y + dy) * CAM_WIDTH + off_x;
                let srow = &rgb[sy * src_stride..(sy + 1) * src_stride];
                let is_even_y = (dy & 1) == 0;
                let dst_uv_row = ((off_y + dy) / 2) * CAM_WIDTH + off_x;

                for dx in 0..draw_w {
                    let si = x_map[dx];
                    let r = srow[si] as i32;
                    let g = srow[si + 1] as i32;
                    let b = srow[si + 2] as i32;

                    let y = (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16).clamp(16, 235) as u8;
                    y_plane[dst_y_row + dx] = y;

                    if is_even_y && (dx & 1) == 0 {
                        let u = (((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128).clamp(16, 240) as u8;
                        let v = (((112 * r - 94 * g - 18 * b + 128) >> 8) + 128).clamp(16, 240) as u8;
                        uv_plane[dst_uv_row + dx] = u;
                        uv_plane[dst_uv_row + dx + 1] = v;
                    }
                }
            }

            // Publish completed back buffer atomically
            std::sync::atomic::fence(Ordering::Release);
            shm.front_idx = back_idx as i32;
            shm.seq = shm.seq.wrapping_add(1);
            let header = std::slice::from_raw_parts_mut(shm.ptr as *mut u32, 5);
            header[1] = CAM_WIDTH as u32;
            header[2] = CAM_HEIGHT as u32;
            header[3] = 1;
            std::ptr::write_volatile(shm.ptr.add(16) as *mut i32, shm.front_idx);
            std::ptr::write_volatile(shm.ptr as *mut i32, shm.seq);
        }
    }
}

/// 1-click installer using the VB-Cable driver files bundled directly inside the app folder
pub fn install_virtual_mic_driver() -> Result<String, String> {
    let mut candidates = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            candidates.push(dir.join("vbcable").join("VBCABLE_Setup_x64.exe"));
        }
    }
    candidates.push(PathBuf::from(r"target\release\vbcable\VBCABLE_Setup_x64.exe"));
    candidates.push(PathBuf::from(r"assets\vbcable\VBCABLE_Setup_x64.exe"));

    let setup = candidates
        .into_iter()
        .find(|p| p.exists())
        .ok_or_else(|| "Bundled vbcable\\VBCABLE_Setup_x64.exe not found.".to_string())?;
    let abs = fs::canonicalize(&setup).unwrap_or(setup);
    let setup_str = abs.to_string_lossy().replace('\'', "''");

    let ps = format!(
        "Start-Process -FilePath '{}' -ArgumentList '-i','-h' -Verb RunAs -Wait",
        setup_str
    );
    let status = Command::new("powershell")
        .args(["-NoProfile", "-Command", &ps])
        .status()
        .map_err(|e| format!("Failed to run bundled VB-Cable installer: {}", e))?;
    if status.success() {
        Ok("Bundled Virtual Mic driver installed! Restart OneControll or click Switch Output to select CABLE Input.".into())
    } else {
        Err("Virtual Mic driver installation was cancelled or failed.".into())
    }
}
