//! Ultra-fast Windows Core Audio master volume getter/setter (IAudioEndpointVolume via COM).

use std::ptr;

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
