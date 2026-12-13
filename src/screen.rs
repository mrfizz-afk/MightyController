use crate::protocol::BIN_SCREEN_JPEG;
use axum::body::Bytes;
use image::codecs::jpeg::JpegEncoder;
use image::ExtendedColorType;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU8, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::watch;

#[cfg(windows)]
mod win_capture {
    use std::ffi::c_void;
    use std::ptr::null_mut;

    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    pub struct Point {
        pub x: i32,
        pub y: i32,
    }

    #[repr(C)]
    struct CursorInfo {
        cb_size: u32,
        flags: u32,
        h_cursor: *mut c_void,
        pt_screen_pos: Point,
    }

    #[repr(C)]
    struct BitmapInfoHeader {
        bi_size: u32,
        bi_width: i32,
        bi_height: i32,
        bi_planes: u16,
        bi_bit_count: u16,
        bi_compression: u32,
        bi_size_image: u32,
        bi_x_pels_per_meter: i32,
        bi_y_pels_per_meter: i32,
        bi_clr_used: u32,
        bi_clr_important: u32,
    }

    #[repr(C)]
    struct BitmapInfo {
        bmi_header: BitmapInfoHeader,
        bmi_colors: [u32; 1],
    }

    const CURSOR_SHOWING: u32 = 0x0000_0001;
    const SRCCOPY: u32 = 0x00CC_0020;
    const DIB_RGB_COLORS: u32 = 0;
    const COLORONCOLOR: i32 = 3;

    #[link(name = "user32")]
    unsafe extern "system" {
        fn GetCursorInfo(pci: *mut CursorInfo) -> i32;
        fn GetDC(hwnd: *mut c_void) -> *mut c_void;
        fn ReleaseDC(hwnd: *mut c_void, hdc: *mut c_void) -> i32;
    }

    #[link(name = "gdi32")]
    unsafe extern "system" {
        fn CreateCompatibleDC(hdc: *mut c_void) -> *mut c_void;
        fn DeleteDC(hdc: *mut c_void) -> i32;
        fn SelectObject(hdc: *mut c_void, h: *mut c_void) -> *mut c_void;
        fn DeleteObject(ho: *mut c_void) -> i32;
        fn SetStretchBltMode(hdc: *mut c_void, mode: i32) -> i32;
        fn CreateDIBSection(
            hdc: *mut c_void,
            lpbmi: *const BitmapInfo,
            usage: u32,
            ppv_bits: *mut *mut c_void,
            h_section: *mut c_void,
            offset: u32,
        ) -> *mut c_void;
        fn BitBlt(
            hdc: *mut c_void,
            x: i32,
            y: i32,
            cx: i32,
            cy: i32,
            hdc_src: *mut c_void,
            x1: i32,
            y1: i32,
            rop: u32,
        ) -> i32;
        fn StretchBlt(
            hdc_dest: *mut c_void,
            x_dest: i32,
            y_dest: i32,
            w_dest: i32,
            h_dest: i32,
            hdc_src: *mut c_void,
            x_src: i32,
            y_src: i32,
            w_src: i32,
            h_src: i32,
            rop: u32,
        ) -> i32;
        fn GdiFlush() -> i32;
    }

    #[link(name = "winmm")]
    unsafe extern "system" {
        fn timeBeginPeriod(u_period: u32) -> u32;
        fn timeEndPeriod(u_period: u32) -> u32;
    }

    /// Raises Windows sleep timer resolution to 1 ms while streaming so 60 FPS pacing doesn't
    /// oversleep to 15.6 ms ticks.
    pub struct HighResTimerGuard {
        active: bool,
    }

    impl HighResTimerGuard {
        pub fn new() -> Self {
            Self { active: false }
        }

        pub fn set_enabled(&mut self, enable: bool) {
            if enable && !self.active {
                unsafe {
                    timeBeginPeriod(1);
                }
                self.active = true;
            } else if !enable && self.active {
                unsafe {
                    timeEndPeriod(1);
                }
                self.active = false;
            }
        }
    }

    impl Drop for HighResTimerGuard {
        fn drop(&mut self) {
            self.set_enabled(false);
        }
    }

    /// Persistent GDI capture context that reuses a single target-resolution `DIBSection` and
    /// stretches directly from any monitor (Desktop 1 or Extended Desktop 2) with zero per-frame
    /// GDI object or full-res buffer allocations.
    pub struct FastGdiCapture {
        hdc_screen: *mut c_void,
        hdc_mem: *mut c_void,
        hbitmap: *mut c_void,
        old_obj: *mut c_void,
        bits_ptr: *const u8,
        dst_w: u32,
        dst_h: u32,
    }

    impl FastGdiCapture {
        pub fn new() -> Self {
            Self {
                hdc_screen: null_mut(),
                hdc_mem: null_mut(),
                hbitmap: null_mut(),
                old_obj: null_mut(),
                bits_ptr: std::ptr::null(),
                dst_w: 0,
                dst_h: 0,
            }
        }

        pub fn release(&mut self) {
            unsafe {
                if !self.hdc_mem.is_null() {
                    if !self.old_obj.is_null() {
                        SelectObject(self.hdc_mem, self.old_obj);
                        self.old_obj = null_mut();
                    }
                    DeleteDC(self.hdc_mem);
                    self.hdc_mem = null_mut();
                }
                if !self.hbitmap.is_null() {
                    DeleteObject(self.hbitmap);
                    self.hbitmap = null_mut();
                }
                if !self.hdc_screen.is_null() {
                    ReleaseDC(null_mut(), self.hdc_screen);
                    self.hdc_screen = null_mut();
                }
            }
            self.bits_ptr = std::ptr::null();
            self.dst_w = 0;
            self.dst_h = 0;
        }

        fn ensure_size(&mut self, w: u32, h: u32) -> bool {
            if self.dst_w == w && self.dst_h == h && !self.bits_ptr.is_null() {
                return true;
            }
            self.release();
            unsafe {
                let hdc_screen = GetDC(null_mut());
                if hdc_screen.is_null() {
                    return false;
                }
                let hdc_mem = CreateCompatibleDC(hdc_screen);
                if hdc_mem.is_null() {
                    ReleaseDC(null_mut(), hdc_screen);
                    return false;
                }
                SetStretchBltMode(hdc_mem, COLORONCOLOR);

                let bmi = BitmapInfo {
                    bmi_header: BitmapInfoHeader {
                        bi_size: std::mem::size_of::<BitmapInfoHeader>() as u32,
                        bi_width: w as i32,
                        bi_height: -(h as i32), // Top-down DIB
                        bi_planes: 1,
                        bi_bit_count: 32,
                        bi_compression: 0,
                        bi_size_image: 0,
                        bi_x_pels_per_meter: 0,
                        bi_y_pels_per_meter: 0,
                        bi_clr_used: 0,
                        bi_clr_important: 0,
                    },
                    bmi_colors: [0],
                };
                let mut bits: *mut c_void = null_mut();
                let hbitmap = CreateDIBSection(
                    hdc_mem,
                    &bmi,
                    DIB_RGB_COLORS,
                    &mut bits,
                    null_mut(),
                    0,
                );
                if hbitmap.is_null() || bits.is_null() {
                    DeleteDC(hdc_mem);
                    ReleaseDC(null_mut(), hdc_screen);
                    return false;
                }
                let old_obj = SelectObject(hdc_mem, hbitmap);
                self.hdc_screen = hdc_screen;
                self.hdc_mem = hdc_mem;
                self.hbitmap = hbitmap;
                self.old_obj = old_obj;
                self.bits_ptr = bits as *const u8;
                self.dst_w = w;
                self.dst_h = h;
                true
            }
        }

        /// Captures `(mon_x, mon_y, mon_w, mon_h)` directly into `rgb_out` at `(dst_w, dst_h)`
        /// and returns a fast sampled FNV-1a frame hash.
        pub fn capture_rgb(
            &mut self,
            mon_x: i32,
            mon_y: i32,
            mon_w: i32,
            mon_h: i32,
            dst_w: u32,
            dst_h: u32,
            rgb_out: &mut Vec<u8>,
        ) -> Option<u64> {
            if !self.ensure_size(dst_w, dst_h) {
                return None;
            }
            unsafe {
                let ok = if mon_w == dst_w as i32 && mon_h == dst_h as i32 {
                    BitBlt(
                        self.hdc_mem,
                        0,
                        0,
                        dst_w as i32,
                        dst_h as i32,
                        self.hdc_screen,
                        mon_x,
                        mon_y,
                        SRCCOPY,
                    )
                } else {
                    StretchBlt(
                        self.hdc_mem,
                        0,
                        0,
                        dst_w as i32,
                        dst_h as i32,
                        self.hdc_screen,
                        mon_x,
                        mon_y,
                        mon_w,
                        mon_h,
                        SRCCOPY,
                    )
                };
                if ok == 0 {
                    return None;
                }
                GdiFlush();

                let px_count = (dst_w * dst_h) as usize;
                let bgra = std::slice::from_raw_parts(self.bits_ptr, px_count * 4);
                rgb_out.resize(px_count * 3, 0);

                // Single-pass BGRx -> RGB8 conversion + sampled frame hash
                let mut hash: u64 = 0xcbf29ce484222325;
                for (idx, (dst_px, src_px)) in rgb_out
                    .chunks_exact_mut(3)
                    .zip(bgra.chunks_exact(4))
                    .enumerate()
                {
                    let b = src_px[0];
                    let g = src_px[1];
                    let r = src_px[2];
                    dst_px[0] = r;
                    dst_px[1] = g;
                    dst_px[2] = b;
                    if (idx & 127) == 0 {
                        hash ^= (r as u64) | ((g as u64) << 8) | ((b as u64) << 16);
                        hash = hash.wrapping_mul(0x100000001b3);
                    }
                }
                Some(hash)
            }
        }
    }

    impl Drop for FastGdiCapture {
        fn drop(&mut self) {
            self.release();
        }
    }

    /// Returns the current global Windows cursor screen position if visible.
    pub fn cursor_screen_pos() -> Option<(i32, i32)> {
        unsafe {
            let mut ci = CursorInfo {
                cb_size: std::mem::size_of::<CursorInfo>() as u32,
                flags: 0,
                h_cursor: null_mut(),
                pt_screen_pos: Point::default(),
            };
            if GetCursorInfo(&mut ci) != 0 && (ci.flags & CURSOR_SHOWING) != 0 {
                Some((ci.pt_screen_pos.x, ci.pt_screen_pos.y))
            } else {
                None
            }
        }
    }

    /// Draws a crisp 13x19 white arrow pointer with a 1px black outline onto an RGB8 buffer.
    /// '.' = transparent, 'B' = black outline, 'W' = white fill.
    const ARROW_BITMAP: [&str; 19] = [
        "B............",
        "BB...........",
        "BWB..........",
        "BWWB.........",
        "BWWWB........",
        "BWWWWB.......",
        "BWWWWWB......",
        "BWWWWWWB.....",
        "BWWWWWWWB....",
        "BWWWWWWWWB...",
        "BWWWWWWWWWB..",
        "BWWWWWWWWWWB.",
        "BWWWWWWBBBBB.",
        "BWWWBWWB.....",
        "BWWB.BWWB....",
        "BWB..BWWB....",
        "BB....BWWB...",
        "B.....BWWB...",
        ".......BB....",
    ];

    pub fn draw_arrow_cursor(rgb: &mut [u8], width: u32, height: u32, cx: i32, cy: i32) {
        let w = width as i32;
        let h = height as i32;
        for (ry, row) in ARROW_BITMAP.iter().enumerate() {
            let py = cy + ry as i32;
            if py < 0 || py >= h {
                continue;
            }
            for (rx, ch) in row.bytes().enumerate() {
                if ch == b'.' {
                    continue;
                }
                let px = cx + rx as i32;
                if px < 0 || px >= w {
                    continue;
                }
                let off = ((py as u32 * width + px as u32) * 3) as usize;
                if off + 2 < rgb.len() {
                    let v = if ch == b'W' { 255u8 } else { 10u8 };
                    rgb[off] = v;
                    rgb[off + 1] = v;
                    rgb[off + 2] = v;
                }
            }
        }
    }
}

pub struct ScreenStreamer {
    pub active: Arc<AtomicBool>,
    pub fps: Arc<AtomicU32>,
    pub quality: Arc<AtomicU8>,
    pub max_width: Arc<AtomicU32>,
    /// 0 = Primary Monitor (Mirror), 1+ = 2nd / Extended Monitor
    pub monitor_index: Arc<AtomicU32>,
    /// Set to true when monitors are added/removed so the capture loop re-enumerates immediately.
    pub force_refresh: Arc<AtomicBool>,
    /// `watch` channel always holds ONLY the newest frame—zero queue buildup and zero-copy Bytes!
    pub frame_tx: watch::Sender<Bytes>,
    pub frame_rx: watch::Receiver<Bytes>,
}

impl ScreenStreamer {
    pub fn new(initial_fps: u32, initial_quality: u8) -> Self {
        let (frame_tx, frame_rx) = watch::channel(Bytes::new());
        Self {
            active: Arc::new(AtomicBool::new(false)),
            fps: Arc::new(AtomicU32::new(initial_fps.clamp(5, 60))),
            quality: Arc::new(AtomicU8::new(initial_quality.clamp(25, 95))),
            max_width: Arc::new(AtomicU32::new(854)),
            monitor_index: Arc::new(AtomicU32::new(0)),
            force_refresh: Arc::new(AtomicBool::new(false)),
            frame_tx,
            frame_rx,
        }
    }

    /// Returns all distinct (non-mirrored) monitors, with Primary always at index 0
    /// and true extended secondary monitors at index 1+.
    /// If Windows is in Duplicate/Clone mode, cloned outputs share the same (x, y) origin
    /// and are excluded so Desktop 2 never mirrors Desktop 1.
    pub fn ordered_monitors() -> Vec<xcap::Monitor> {
        let mut list = xcap::Monitor::all().unwrap_or_default();
        list.sort_by_key(|m| if m.is_primary() { 0 } else { 1 });
        let mut distinct: Vec<xcap::Monitor> = Vec::with_capacity(list.len());
        for m in list {
            let same_origin = distinct
                .iter()
                .any(|existing| existing.x() == m.x() && existing.y() == m.y());
            if !same_origin {
                distinct.push(m);
            }
        }
        distinct
    }

    pub fn monitor_count() -> u32 {
        Self::ordered_monitors().len().max(1) as u32
    }

    pub fn monitor_bounds(index: u32) -> (i32, i32, i32, i32) {
        let monitors = Self::ordered_monitors();
        if let Some(m) = monitors.get(index as usize).or_else(|| monitors.first()) {
            return (m.x(), m.y(), m.width() as i32, m.height() as i32);
        }
        (0, 0, 1920, 1080)
    }

    pub fn primary_monitor_label() -> String {
        if let Ok(monitors) = xcap::Monitor::all() {
            if let Some(m) = monitors
                .iter()
                .find(|m| m.is_primary())
                .or_else(|| monitors.first())
            {
                let w = m.width();
                let h = m.height();
                if w > 0 && h > 0 {
                    return format!("Primary monitor ({}×{})", w, h);
                }
            }
        }
        "Primary monitor".to_string()
    }

    pub fn spawn_capture_loop(&self) {
        let active = self.active.clone();
        let fps = self.fps.clone();
        let quality = self.quality.clone();
        let max_width = self.max_width.clone();
        let monitor_index = self.monitor_index.clone();
        let force_refresh = self.force_refresh.clone();
        let frame_tx = self.frame_tx.clone();

        // Multi-threaded 3-worker JPEG encoder pool with monotonic sequence ordering
        // and RGB buffer recycling — unlocks 1080p @ 60 FPS on multi-core CPUs with zero alloc churn!
        struct RawFrame {
            seq: u64,
            rgb: Vec<u8>,
            width: u32,
            height: u32,
            quality: u8,
        }
        let work_queue: Arc<(
            std::sync::Mutex<std::collections::VecDeque<RawFrame>>,
            std::sync::Condvar,
        )> = Arc::new((
            std::sync::Mutex::new(std::collections::VecDeque::with_capacity(4)),
            std::sync::Condvar::new(),
        ));
        let rgb_pool: Arc<std::sync::Mutex<Vec<Vec<u8>>>> =
            Arc::new(std::sync::Mutex::new(Vec::with_capacity(6)));
        let last_published_seq = Arc::new(std::sync::atomic::AtomicU64::new(0));

        let worker_count = std::thread::available_parallelism()
            .map(|n| n.get().clamp(2, 4))
            .unwrap_or(3);

        for _ in 0..worker_count {
            let q = work_queue.clone();
            let pool = rgb_pool.clone();
            let enc_tx = frame_tx.clone();
            let pub_seq = last_published_seq.clone();
            std::thread::spawn(move || {
                loop {
                    let frame = {
                        let (lock, cvar) = &*q;
                        let mut guard = lock.lock().unwrap();
                        while guard.is_empty() {
                            guard = cvar.wait(guard).unwrap();
                        }
                        guard.pop_front().unwrap()
                    };
                    let mut jpeg_buf: Vec<u8> = Vec::with_capacity(96 * 1024);
                    jpeg_buf.push(BIN_SCREEN_JPEG);
                    let mut encoder = JpegEncoder::new_with_quality(&mut jpeg_buf, frame.quality);
                    if encoder
                        .encode(&frame.rgb, frame.width, frame.height, ExtendedColorType::Rgb8)
                        .is_ok()
                    {
                        // Guarantee monotonic frame order so slower earlier frames never overwrite newer ones
                        let prev = pub_seq.fetch_max(frame.seq, Ordering::AcqRel);
                        if frame.seq > prev {
                            let _ = enc_tx.send(Bytes::from(jpeg_buf));
                        }
                    }
                    // Recycle RGB buffer into pool (keep at most 6 buffers)
                    let mut p = pool.lock().unwrap();
                    if p.len() < 6 {
                        p.push(frame.rgb);
                    }
                }
            });
        }

        std::thread::spawn(move || {
            let mut cached_bounds: Option<(i32, i32, i32, i32)> = None;
            let mut cached_idx: u32 = u32::MAX;
            let mut last_hash: u64 = 0;
            let mut idle_ticks: u32 = 0;
            let mut next_seq: u64 = 1;

            #[cfg(windows)]
            let mut gdi = win_capture::FastGdiCapture::new();
            #[cfg(windows)]
            let mut timer_guard = win_capture::HighResTimerGuard::new();

            loop {
                // receiver_count == 1 means only our own Self::frame_rx exists (no viewers)
                if !active.load(Ordering::Relaxed) || frame_tx.receiver_count() <= 1 {
                    cached_bounds = None;
                    cached_idx = u32::MAX;
                    last_hash = 0;
                    #[cfg(windows)]
                    {
                        timer_guard.set_enabled(false);
                        gdi.release();
                    }
                    std::thread::sleep(Duration::from_millis(50));
                    continue;
                }

                #[cfg(windows)]
                timer_guard.set_enabled(true);

                let wanted_idx = monitor_index.load(Ordering::Relaxed);
                let refresh_now = force_refresh.swap(false, Ordering::Relaxed);
                if cached_bounds.is_none() || cached_idx != wanted_idx || refresh_now {
                    let monitors = Self::ordered_monitors();
                    let mon = if wanted_idx == 0 {
                        monitors.into_iter().next()
                    } else {
                        // Never silently fall back to primary (index 0) when Desktop 2 is requested
                        monitors.into_iter().nth(wanted_idx as usize)
                    };
                    cached_bounds = mon.map(|m| (m.x(), m.y(), m.width() as i32, m.height() as i32));
                    cached_idx = wanted_idx;
                    last_hash = 0;
                }

                let Some((mon_x, mon_y, mon_w, mon_h)) = cached_bounds else {
                    std::thread::sleep(Duration::from_millis(120));
                    continue;
                };
                if mon_w <= 0 || mon_h <= 0 {
                    cached_bounds = None;
                    continue;
                }

                let started = Instant::now();
                let target_fps = fps.load(Ordering::Relaxed).clamp(5, 60);
                let target_quality = quality.load(Ordering::Relaxed).clamp(25, 90);
                let cap_w = max_width.load(Ordering::Relaxed).clamp(640, 1920);

                let (dst_w, dst_h) = if (mon_w as u32) > cap_w {
                    let scale = cap_w as f32 / mon_w as f32;
                    // Align height to multiple of 2 for clean JPEG MCU blocks
                    let h = (((mon_h as f32 * scale).round() as u32) & !1).max(2);
                    (cap_w & !1, h)
                } else {
                    (mon_w as u32, mon_h as u32)
                };

                let mut rgb_buf = rgb_pool
                    .lock()
                    .unwrap()
                    .pop()
                    .unwrap_or_else(|| Vec::with_capacity((dst_w * dst_h * 3) as usize));

                #[cfg(windows)]
                let capture_res = gdi.capture_rgb(mon_x, mon_y, mon_w, mon_h, dst_w, dst_h, &mut rgb_buf);

                #[cfg(not(windows))]
                let capture_res: Option<u64> = None;

                if let Some(mut frame_hash) = capture_res {
                    // Composite the live Windows mouse cursor when it is on this monitor
                    // so crossing from Desktop 1 onto Desktop 2 shows the cursor on the phone!
                    #[cfg(windows)]
                    {
                        if let Some((gx, gy)) = win_capture::cursor_screen_pos() {
                            if gx >= mon_x
                                && gx < mon_x + mon_w
                                && gy >= mon_y
                                && gy < mon_y + mon_h
                            {
                                let rel_x = ((gx - mon_x) as f32 / mon_w as f32 * dst_w as f32)
                                    .round() as i32;
                                let rel_y = ((gy - mon_y) as f32 / mon_h as f32 * dst_h as f32)
                                    .round() as i32;
                                win_capture::draw_arrow_cursor(
                                    &mut rgb_buf,
                                    dst_w,
                                    dst_h,
                                    rel_x,
                                    rel_y,
                                );
                                frame_hash ^= ((rel_x as u64) << 16) ^ (rel_y as u64) ^ 0x9e3779b97f4a7c15;
                                frame_hash = frame_hash.wrapping_mul(0x100000001b3);
                            }
                        }
                    }

                    // Skip re-encoding if identical, but refresh every ~1s so new viewers get a frame
                    if frame_hash == last_hash && idle_ticks < target_fps {
                        idle_ticks += 1;
                        let mut p = rgb_pool.lock().unwrap();
                        if p.len() < 6 {
                            p.push(rgb_buf);
                        }
                    } else {
                        last_hash = frame_hash;
                        idle_ticks = 0;
                        let seq = next_seq;
                        next_seq += 1;
                        let (lock, cvar) = &*work_queue;
                        let mut guard = lock.lock().unwrap();
                        // Keep queue capped at 2 pending frames so latency never builds up
                        while guard.len() >= 2 {
                            if let Some(dropped) = guard.pop_front() {
                                let mut p = rgb_pool.lock().unwrap();
                                if p.len() < 6 {
                                    p.push(dropped.rgb);
                                }
                            }
                        }
                        guard.push_back(RawFrame {
                            seq,
                            rgb: rgb_buf,
                            width: dst_w,
                            height: dst_h,
                            quality: target_quality,
                        });
                        cvar.notify_one();
                    }
                } else {
                    let mut p = rgb_pool.lock().unwrap();
                    if p.len() < 6 {
                        p.push(rgb_buf);
                    }
                    cached_bounds = None;
                }

                let frame_budget = Duration::from_millis((1000 / target_fps.max(1)) as u64);
                let elapsed = started.elapsed();
                if elapsed < frame_budget {
                    std::thread::sleep(frame_budget - elapsed);
                }
            }
        });
    }
}
