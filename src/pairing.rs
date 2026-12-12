use qrcode::{Color, QrCode};
use rand::distributions::Alphanumeric;
use rand::Rng;
use slint::{Image, Rgb8Pixel, SharedPixelBuffer};

pub fn generate_pin() -> String {
    let mut rng = rand::thread_rng();
    let code: u32 = rng.gen_range(100_000..=999_999);
    format!("{:06}", code)
}

pub fn format_pin_display(pin: &str) -> String {
    if pin.len() == 6 {
        format!("{} {}", &pin[0..3], &pin[3..6])
    } else {
        pin.to_string()
    }
}

pub fn generate_token(len: usize) -> String {
    rand::thread_rng()
        .sample_iter(&Alphanumeric)
        .take(len)
        .map(char::from)
        .collect()
}

pub fn build_qr_payload(ip: &str, port: u16, pin: &str, pc_name: &str) -> String {
    let safe_name = pc_name.replace('&', "").replace('=', "");
    format!(
        "onecontroll://pair?ip={}&port={}&pin={}&name={}",
        ip, port, pin, safe_name
    )
}

pub fn render_qr_image(payload: &str) -> Image {
    let Ok(code) = QrCode::new(payload.as_bytes()) else {
        return Image::default();
    };

    let width = code.width();
    let scale = 6usize;
    let img_size = (width * scale) as u32;

    let mut buffer = SharedPixelBuffer::<Rgb8Pixel>::new(img_size, img_size);
    let pixels = buffer.make_mut_slice();

    for y in 0..width {
        for x in 0..width {
            let color = match code[(x, y)] {
                Color::Dark => Rgb8Pixel::new(14, 17, 22),
                Color::Light => Rgb8Pixel::new(255, 255, 255),
            };
            for sy in 0..scale {
                for sx in 0..scale {
                    let px = x * scale + sx;
                    let py = y * scale + sy;
                    pixels[py * (img_size as usize) + px] = color;
                }
            }
        }
    }

    Image::from_rgb8(buffer)
}

pub fn detect_lan_ip() -> String {
    local_ip_address::local_ip()
        .map(|ip| ip.to_string())
        .unwrap_or_else(|_| "127.0.0.1".to_string())
}

pub fn detect_pc_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "Windows PC".to_string())
}
