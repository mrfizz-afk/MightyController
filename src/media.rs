use crate::vcam::VirtualCamController;
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use image::codecs::jpeg::JpegEncoder;
use image::{DynamicImage, ExtendedColorType};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU8, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::{broadcast, watch};

pub struct MediaReceiver {
    pub mic_active: Arc<AtomicBool>,
    /// Defaults to `true` when outputting to speakers to prevent acoustic echo/feedback;
    /// automatically unmuted when routing to a Virtual Audio Cable (e.g. VB-Cable).
    pub mic_muted: Arc<AtomicBool>,
    pub mic_level: Arc<AtomicU32>,
    pub output_device_name: Arc<Mutex<String>>,
    pub available_output_devices: Arc<Mutex<Vec<String>>>,
    pub camera_active: Arc<AtomicBool>,
    /// 0, 90, 180, 270 degrees clockwise
    pub camera_rotation: Arc<AtomicU32>,
    pub camera_mirror: Arc<AtomicBool>,
    /// Raw incoming camera JPEG from WebSocket (non-blocking watch channel — always latest only!)
    raw_camera_tx: watch::Sender<Arc<Vec<u8>>>,
    /// Processed JPEG broadcast for `/stream/camera.mjpeg`
    pub camera_tx: broadcast::Sender<Vec<u8>>,
    pub vcam: Arc<VirtualCamController>,
    pcm_queue: Arc<Mutex<VecDeque<f32>>>,
    audio_restart_flag: Arc<AtomicU8>,
}

impl MediaReceiver {
    pub fn new(camera_preview_notify: Arc<dyn Fn(u32, u32, Vec<u8>) + Send + Sync>) -> Self {
        let (camera_tx, _) = broadcast::channel(2);
        let (raw_camera_tx, raw_camera_rx) = watch::channel(Arc::new(Vec::new()));
        let devices = list_output_devices();
        // Auto-select VB-Audio Virtual Cable ("CABLE Input") specifically — never NVIDIA Virtual Audio!
        let virtual_cable = find_vb_cable_device(&devices);
        let (initial_dev, initial_muted) = match virtual_cable {
            Some(name) => (name, false),
            None => (
                devices
                    .first()
                    .cloned()
                    .unwrap_or_else(|| "Default Speakers".into()),
                true,
            ),
        };

        let receiver = Self {
            mic_active: Arc::new(AtomicBool::new(false)),
            mic_muted: Arc::new(AtomicBool::new(initial_muted)),
            mic_level: Arc::new(AtomicU32::new(0)),
            output_device_name: Arc::new(Mutex::new(initial_dev)),
            available_output_devices: Arc::new(Mutex::new(devices)),
            camera_active: Arc::new(AtomicBool::new(false)),
            camera_rotation: Arc::new(AtomicU32::new(0)),
            camera_mirror: Arc::new(AtomicBool::new(false)),
            raw_camera_tx,
            camera_tx,
            vcam: Arc::new(VirtualCamController::new()),
            pcm_queue: Arc::new(Mutex::new(VecDeque::with_capacity(24_000))),
            audio_restart_flag: Arc::new(AtomicU8::new(0)),
        };
        receiver.spawn_audio_output();
        receiver.spawn_camera_worker(raw_camera_rx, camera_preview_notify);
        receiver
    }

    pub fn refresh_devices(&self) -> Vec<String> {
        let fresh = list_output_devices();
        *self.available_output_devices.lock().unwrap() = fresh.clone();
        fresh
    }

    pub fn auto_select_vb_cable(&self) -> Option<String> {
        let fresh = self.refresh_devices();
        if let Some(vb) = find_vb_cable_device(&fresh) {
            self.select_output_device(&vb);
            return Some(vb);
        }
        None
    }

    pub fn select_output_device(&self, name: &str) {
        *self.output_device_name.lock().unwrap() = name.to_string();
        let lower = name.to_lowercase();
        if lower.contains("cable input") || lower.contains("vb-audio") {
            self.mic_muted.store(false, Ordering::Relaxed);
        } else {
            // Mute speaker output by default when switching away from VB-Cable to prevent echo
            self.mic_muted.store(true, Ordering::Relaxed);
        }
        self.audio_restart_flag.fetch_add(1, Ordering::Relaxed);
    }

    pub fn push_mic_pcm16(&self, bytes: &[u8]) {
        if !self.mic_active.load(Ordering::Relaxed) {
            self.mic_active.store(true, Ordering::Relaxed);
        }

        let muted = self.mic_muted.load(Ordering::Relaxed);
        let mut sum_sq: f64 = 0.0;
        let sample_count = bytes.len() / 2;

        if let Ok(mut q) = self.pcm_queue.lock() {
            if q.len() > 7200 {
                let drain = q.len() - 3600;
                q.drain(..drain);
            }
            for chunk in bytes.chunks_exact(2) {
                let sample_i16 = i16::from_le_bytes([chunk[0], chunk[1]]);
                let sample_f32 = (sample_i16 as f32) / 32768.0;
                sum_sq += (sample_f32 as f64) * (sample_f32 as f64);
                if !muted {
                    q.push_back(sample_f32);
                }
            }
        }

        if sample_count > 0 {
            let rms = (sum_sq / sample_count as f64).sqrt();
            let pct = ((rms * 320.0).min(100.0)) as u32;
            self.mic_level.store(pct, Ordering::Relaxed);
        }
    }

    /// Ultra-fast non-blocking ingest called from the WebSocket receive loop (~0.001ms).
    /// Drops any older unprocessed frame automatically via `watch` channel.
    pub fn push_camera_jpeg(&self, jpeg_bytes: Vec<u8>) {
        self.camera_active.store(true, Ordering::Relaxed);
        let rot = self.camera_rotation.load(Ordering::Relaxed);
        let mirror = self.camera_mirror.load(Ordering::Relaxed);
        // Zero-latency passthrough to OBS/Browser MJPEG when no rotation/mirror is needed
        if rot == 0 && !mirror {
            let _ = self.camera_tx.send(jpeg_bytes.clone());
        }
        let _ = self.raw_camera_tx.send(Arc::new(jpeg_bytes));
    }

    fn spawn_camera_worker(
        &self,
        mut rx: watch::Receiver<Arc<Vec<u8>>>,
        preview_notify: Arc<dyn Fn(u32, u32, Vec<u8>) + Send + Sync>,
    ) {
        let camera_tx = self.camera_tx.clone();
        let rotation = self.camera_rotation.clone();
        let mirror_flag = self.camera_mirror.clone();
        let vcam = self.vcam.clone();

        std::thread::spawn(move || {
            let rt = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .expect("camera worker rt");

            rt.block_on(async move {
                let mut last_preview_at = std::time::Instant::now()
                    .checked_sub(std::time::Duration::from_millis(100))
                    .unwrap_or_else(std::time::Instant::now);

                while rx.changed().await.is_ok() {
                    let jpeg_bytes = rx.borrow_and_update().clone();
                    if jpeg_bytes.is_empty() {
                        continue;
                    }
                    let rot = rotation.load(Ordering::Relaxed);
                    let mirror = mirror_flag.load(Ordering::Relaxed);
                    let need_vcam = vcam.active.load(Ordering::Relaxed);
                    let need_transformed_mjpeg = (rot != 0 || mirror) && camera_tx.receiver_count() > 0;
                    let need_preview = last_preview_at.elapsed() >= std::time::Duration::from_millis(100);

                    // Skip CPU JPEG decode completely on frames that only need raw MJPEG passthrough
                    if !need_vcam && !need_transformed_mjpeg && !need_preview {
                        continue;
                    }

                    if let Ok(mut img) = image::load_from_memory(&jpeg_bytes) {
                        if rot != 0 {
                            img = match rot {
                                90 => img.rotate90(),
                                180 => img.rotate180(),
                                270 => img.rotate270(),
                                _ => img,
                            };
                        }
                        if mirror {
                            img = img.fliph();
                        }

                        let rgb = match img {
                            DynamicImage::ImageRgb8(r) => r,
                            other => other.to_rgb8(),
                        };
                        let (w, h) = rgb.dimensions();

                        // Feed native Windows 11 Virtual Camera FIRST for lowest Discord/Zoom latency
                        if need_vcam {
                            vcam.write_rgb_frame(w, h, rgb.as_raw());
                        }

                        // If rotated/mirrored, push transformed JPEG to OBS/Browser MJPEG stream
                        if need_transformed_mjpeg {
                            let mut out_jpeg = Vec::with_capacity(jpeg_bytes.len());
                            let mut enc = JpegEncoder::new_with_quality(&mut out_jpeg, 62);
                            if enc
                                .encode(rgb.as_raw(), w, h, ExtendedColorType::Rgb8)
                                .is_ok()
                            {
                                let _ = camera_tx.send(out_jpeg);
                            }
                        }

                        // Throttled (~15 FPS) downscaled Slint UI preview so 1080p60 never swamps the UI thread
                        if need_preview {
                            last_preview_at = std::time::Instant::now();
                            if w > 480 {
                                let pw = 480u32;
                                let ph = ((h as f32 * (pw as f32 / w as f32)).round() as u32).max(2);
                                let src = rgb.as_raw();
                                let mut small = vec![0u8; (pw * ph * 3) as usize];
                                let sw = w as usize;
                                let sh = h as usize;
                                let mut x_map = [0usize; 480];
                                for dx in 0..pw as usize {
                                    x_map[dx] = ((dx * sw) / pw as usize) * 3;
                                }
                                let src_stride = sw * 3;
                                for (dy, dst_row) in small.chunks_exact_mut((pw * 3) as usize).enumerate() {
                                    let sy = (dy * sh) / ph as usize;
                                    let srow = &src[sy * src_stride..(sy + 1) * src_stride];
                                    for (dst_px, &sx_off) in dst_row.chunks_exact_mut(3).zip(x_map.iter()) {
                                        dst_px[0] = srow[sx_off];
                                        dst_px[1] = srow[sx_off + 1];
                                        dst_px[2] = srow[sx_off + 2];
                                    }
                                }
                                preview_notify(pw, ph, small);
                            } else {
                                preview_notify(w, h, rgb.into_raw());
                            }
                        }
                    }
                }
            });
        });
    }

    fn spawn_audio_output(&self) {
        let queue = self.pcm_queue.clone();
        let dev_name_arc = self.output_device_name.clone();
        let restart_flag = self.audio_restart_flag.clone();

        std::thread::spawn(move || {
            let mut last_gen = restart_flag.load(Ordering::Relaxed);
            loop {
                let host = cpal::default_host();
                let wanted = dev_name_arc.lock().unwrap().clone();
                let device = host
                    .output_devices()
                    .ok()
                    .and_then(|mut devs| {
                        devs.find(|d| d.name().ok().as_deref() == Some(wanted.as_str()))
                    })
                    .or_else(|| host.default_output_device());

                let Some(device) = device else {
                    std::thread::sleep(std::time::Duration::from_secs(2));
                    continue;
                };
                let Ok(config) = device.default_output_config() else {
                    std::thread::sleep(std::time::Duration::from_secs(2));
                    continue;
                };

                let channels = config.channels() as usize;
                let sample_rate = config.sample_rate().0;
                let step = 48_000.0_f64 / (sample_rate.max(8000) as f64);
                let mut frac = 0.0_f64;
                let mut s0 = 0.0_f32;
                let mut s1 = 0.0_f32;
                let mut primed = false;

                let q_cb = queue.clone();
                let err_fn = |_err| {};
                let stream = match config.sample_format() {
                    cpal::SampleFormat::F32 => device.build_output_stream(
                        &config.into(),
                        move |data: &mut [f32], _| {
                            let mut q = q_cb.lock().unwrap();
                            if !primed {
                                if q.len() >= 960 {
                                    primed = true;
                                    s0 = q.pop_front().unwrap_or(0.0);
                                    s1 = q.pop_front().unwrap_or(0.0);
                                } else {
                                    data.fill(0.0);
                                    return;
                                }
                            }
                            for frame in data.chunks_mut(channels) {
                                frac += step;
                                while frac >= 1.0 {
                                    frac -= 1.0;
                                    s0 = s1;
                                    if let Some(next) = q.pop_front() {
                                        s1 = next;
                                    } else {
                                        s1 *= 0.90;
                                        if s1.abs() < 0.0005 {
                                            primed = false;
                                        }
                                    }
                                }
                                // +5 dB clean soft-limited voice gain for Discord/Messenger
                                let sample = ((s0 + (s1 - s0) * (frac as f32)) * 1.75).clamp(-0.98, 0.98);
                                for out in frame.iter_mut() {
                                    *out = sample;
                                }
                            }
                        },
                        err_fn,
                        None,
                    ),
                    cpal::SampleFormat::I16 => device.build_output_stream(
                        &config.into(),
                        move |data: &mut [i16], _| {
                            let mut q = q_cb.lock().unwrap();
                            if !primed {
                                if q.len() >= 960 {
                                    primed = true;
                                    s0 = q.pop_front().unwrap_or(0.0);
                                    s1 = q.pop_front().unwrap_or(0.0);
                                } else {
                                    data.fill(0);
                                    return;
                                }
                            }
                            for frame in data.chunks_mut(channels) {
                                frac += step;
                                while frac >= 1.0 {
                                    frac -= 1.0;
                                    s0 = s1;
                                    if let Some(next) = q.pop_front() {
                                        s1 = next;
                                    } else {
                                        s1 *= 0.90;
                                        if s1.abs() < 0.0005 {
                                            primed = false;
                                        }
                                    }
                                }
                                let sample = ((s0 + (s1 - s0) * (frac as f32)) * 1.75).clamp(-0.98, 0.98);
                                let v = (sample * 32767.0) as i16;
                                for out in frame.iter_mut() {
                                    *out = v;
                                }
                            }
                        },
                        err_fn,
                        None,
                    ),
                    _ => {
                        std::thread::sleep(std::time::Duration::from_secs(2));
                        continue;
                    }
                };

                if let Ok(stream) = stream {
                    let _ = stream.play();
                    while restart_flag.load(Ordering::Relaxed) == last_gen {
                        std::thread::sleep(std::time::Duration::from_millis(250));
                    }
                    last_gen = restart_flag.load(Ordering::Relaxed);
                } else {
                    std::thread::sleep(std::time::Duration::from_secs(2));
                }
            }
        });
    }
}

fn find_vb_cable_device(devices: &[String]) -> Option<String> {
    devices
        .iter()
        .find(|d| {
            let l = d.to_lowercase();
            l.contains("cable input") && !l.contains("nvidia")
        })
        .or_else(|| {
            devices.iter().find(|d| {
                let l = d.to_lowercase();
                l.contains("vb-audio") && !l.contains("nvidia")
            })
        })
        .cloned()
}

fn list_output_devices() -> Vec<String> {
    let host = cpal::default_host();
    let mut names = Vec::new();
    if let Ok(devs) = host.output_devices() {
        for d in devs {
            if let Ok(n) = d.name() {
                if !names.contains(&n) {
                    names.push(n);
                }
            }
        }
    }
    if names.is_empty() {
        names.push("Default Speakers".into());
    }
    names
}
