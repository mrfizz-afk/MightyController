use crate::protocol::BIN_SCREEN_JPEG;
use image::codecs::jpeg::JpegEncoder;
use image::ExtendedColorType;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU8, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::watch;

pub struct ScreenStreamer {
    pub active: Arc<AtomicBool>,
    pub fps: Arc<AtomicU32>,
    pub quality: Arc<AtomicU8>,
    pub max_width: Arc<AtomicU32>,
    /// 0 = Primary Monitor (Mirror), 1+ = 2nd / Extended Monitor
    pub monitor_index: Arc<AtomicU32>,
    /// Set to true when monitors are added/removed so the capture loop re-enumerates immediately.
    pub force_refresh: Arc<AtomicBool>,
    /// `watch` channel always holds ONLY the newest frame—zero queue buildup!
    pub frame_tx: watch::Sender<Arc<Vec<u8>>>,
    pub frame_rx: watch::Receiver<Arc<Vec<u8>>>,
}

impl ScreenStreamer {
    pub fn new(initial_fps: u32, initial_quality: u8) -> Self {
        let (frame_tx, frame_rx) = watch::channel(Arc::new(Vec::new()));
        Self {
            active: Arc::new(AtomicBool::new(false)),
            fps: Arc::new(AtomicU32::new(initial_fps.clamp(5, 60))),
            quality: Arc::new(AtomicU8::new(initial_quality.clamp(25, 95))),
            max_width: Arc::new(AtomicU32::new(960)),
            monitor_index: Arc::new(AtomicU32::new(0)),
            force_refresh: Arc::new(AtomicBool::new(false)),
            frame_tx,
            frame_rx,
        }
    }

    pub fn ordered_monitors() -> Vec<xcap::Monitor> {
        let mut list = xcap::Monitor::all().unwrap_or_default();
        // Ensure Primary monitor is always index 0, and secondary/extended monitors are index 1+
        list.sort_by_key(|m| if m.is_primary() { 0 } else { 1 });
        list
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

        std::thread::spawn(move || {
            let mut cached_monitor: Option<xcap::Monitor> = None;
            let mut cached_idx: u32 = u32::MAX;
            let mut rgb_scratch: Vec<u8> = Vec::new();
            let mut last_hash: u64 = 0;
            let mut idle_ticks: u32 = 0;

            loop {
                // receiver_count == 1 means only our own Self::frame_rx exists (no viewers)
                if !active.load(Ordering::Relaxed) || frame_tx.receiver_count() <= 1 {
                    cached_monitor = None;
                    cached_idx = u32::MAX;
                    last_hash = 0;
                    std::thread::sleep(Duration::from_millis(60));
                    continue;
                }

                let wanted_idx = monitor_index.load(Ordering::Relaxed);
                let refresh_now = force_refresh.swap(false, Ordering::Relaxed);
                if cached_monitor.is_none() || cached_idx != wanted_idx || refresh_now {
                    let monitors = Self::ordered_monitors();
                    cached_monitor = monitors
                        .into_iter()
                        .nth(wanted_idx as usize)
                        .or_else(|| Self::ordered_monitors().into_iter().next());
                    cached_idx = wanted_idx;
                    last_hash = 0;
                }

                let Some(monitor) = cached_monitor.as_ref() else {
                    std::thread::sleep(Duration::from_millis(200));
                    continue;
                };

                let started = Instant::now();
                let target_fps = fps.load(Ordering::Relaxed).clamp(5, 60);
                let target_quality = quality.load(Ordering::Relaxed).clamp(25, 90);
                let cap_w = max_width.load(Ordering::Relaxed).clamp(640, 1920);

                match monitor.capture_image() {
                    Ok(rgba) => {
                        let src_w = rgba.width();
                        let src_h = rgba.height();
                        let (dst_w, dst_h) = if src_w > cap_w {
                            let scale = cap_w as f32 / src_w as f32;
                            (cap_w, ((src_h as f32 * scale).round() as u32).max(2))
                        } else {
                            (src_w, src_h)
                        };

                        let dst_len = (dst_w * dst_h * 3) as usize;
                        rgb_scratch.resize(dst_len, 0);
                        let src_raw = rgba.as_raw();

                        // Single-pass downscale + fast sampled hash to skip identical static frames
                        let mut frame_hash: u64 = 0xcbf29ce484222325;
                        if dst_w == src_w && dst_h == src_h {
                            let mut di = 0;
                            for (idx, chunk) in src_raw.chunks_exact(4).enumerate() {
                                rgb_scratch[di] = chunk[0];
                                rgb_scratch[di + 1] = chunk[1];
                                rgb_scratch[di + 2] = chunk[2];
                                if (idx & 255) == 0 {
                                    frame_hash ^= (chunk[0] as u64)
                                        | ((chunk[1] as u64) << 8)
                                        | ((chunk[2] as u64) << 16);
                                    frame_hash = frame_hash.wrapping_mul(0x100000001b3);
                                }
                                di += 3;
                            }
                        } else {
                            let x_ratio = ((src_w as u64) << 16) / (dst_w as u64);
                            let y_ratio = ((src_h as u64) << 16) / (dst_h as u64);
                            let src_stride = (src_w * 4) as usize;
                            let mut di = 0;
                            for dy in 0..dst_h {
                                let sy = (((dy as u64) * y_ratio) >> 16) as usize;
                                let row_off = sy * src_stride;
                                let sample_row = (dy & 7) == 0;
                                for dx in 0..dst_w {
                                    let sx = (((dx as u64) * x_ratio) >> 16) as usize;
                                    let si = row_off + sx * 4;
                                    let r = src_raw[si];
                                    let g = src_raw[si + 1];
                                    let b = src_raw[si + 2];
                                    rgb_scratch[di] = r;
                                    rgb_scratch[di + 1] = g;
                                    rgb_scratch[di + 2] = b;
                                    if sample_row && (dx & 15) == 0 {
                                        frame_hash ^=
                                            (r as u64) | ((g as u64) << 8) | ((b as u64) << 16);
                                        frame_hash = frame_hash.wrapping_mul(0x100000001b3);
                                    }
                                    di += 3;
                                }
                            }
                        }

                        // Skip re-encoding if identical, but refresh every ~1s so new viewers get a frame
                        if frame_hash == last_hash && idle_ticks < target_fps {
                            idle_ticks += 1;
                        } else {
                            last_hash = frame_hash;
                            idle_ticks = 0;
                            let mut jpeg_buf = Vec::with_capacity(48 * 1024);
                            jpeg_buf.push(BIN_SCREEN_JPEG);
                            let mut encoder =
                                JpegEncoder::new_with_quality(&mut jpeg_buf, target_quality);
                            if encoder
                                .encode(&rgb_scratch, dst_w, dst_h, ExtendedColorType::Rgb8)
                                .is_ok()
                            {
                                let _ = frame_tx.send(Arc::new(jpeg_buf));
                            }
                        }
                    }
                    Err(_) => {
                        cached_monitor = None;
                    }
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
