use enigo::{Axis, Button, Coordinate, Direction, Enigo, Key, Keyboard, Mouse, Settings};

pub struct InputController {
    enigo: Enigo,
    screen_origin_x: i32,
    screen_origin_y: i32,
    screen_w: i32,
    screen_h: i32,
}

impl InputController {
    pub fn new() -> Result<Self, String> {
        let enigo = Enigo::new(&Settings::default()).map_err(|e| e.to_string())?;
        let (ox, oy, w, h) = detect_primary_bounds();
        Ok(Self {
            enigo,
            screen_origin_x: ox,
            screen_origin_y: oy,
            screen_w: w.max(1),
            screen_h: h.max(1),
        })
    }

    pub fn move_mouse(&mut self, dx: i32, dy: i32) -> Result<(), String> {
        self.enigo
            .move_mouse(dx, dy, Coordinate::Rel)
            .map_err(|e| e.to_string())
    }

    pub fn move_mouse_abs(&mut self, x_norm: f32, y_norm: f32) -> Result<(), String> {
        let cx = self.screen_origin_x
            + (x_norm.clamp(0.0, 1.0) * (self.screen_w - 1) as f32).round() as i32;
        let cy = self.screen_origin_y
            + (y_norm.clamp(0.0, 1.0) * (self.screen_h - 1) as f32).round() as i32;
        self.enigo
            .move_mouse(cx, cy, Coordinate::Abs)
            .map_err(|e| e.to_string())
    }

    pub fn mouse_click(&mut self, button: &str, double: bool) -> Result<(), String> {
        let btn = parse_button(button);
        self.enigo
            .button(btn, Direction::Click)
            .map_err(|e| e.to_string())?;
        if double {
            self.enigo
                .button(btn, Direction::Click)
                .map_err(|e| e.to_string())?;
        }
        Ok(())
    }

    pub fn mouse_down(&mut self, button: &str) -> Result<(), String> {
        self.enigo
            .button(parse_button(button), Direction::Press)
            .map_err(|e| e.to_string())
    }

    pub fn mouse_up(&mut self, button: &str) -> Result<(), String> {
        self.enigo
            .button(parse_button(button), Direction::Release)
            .map_err(|e| e.to_string())
    }

    pub fn mouse_scroll(&mut self, dx: i32, dy: i32) -> Result<(), String> {
        if dy != 0 {
            self.enigo
                .scroll(dy, Axis::Vertical)
                .map_err(|e| e.to_string())?;
        }
        if dx != 0 {
            self.enigo
                .scroll(dx, Axis::Horizontal)
                .map_err(|e| e.to_string())?;
        }
        Ok(())
    }

    pub fn type_text(&mut self, text: &str) -> Result<(), String> {
        self.enigo.text(text).map_err(|e| e.to_string())
    }

    pub fn press_key(&mut self, key_name: &str) -> Result<(), String> {
        let lower = key_name.to_lowercase();
        // Support multi-key shortcuts like "ctrl+c", "alt+tab", "win+d"
        if lower.contains('+') {
            let parts: Vec<&str> = lower.split('+').collect();
            if parts.len() == 2 {
                let modifier = match parts[0] {
                    "ctrl" | "control" => Key::Control,
                    "alt" => Key::Alt,
                    "shift" => Key::Shift,
                    "win" | "meta" => Key::Meta,
                    _ => return Err(format!("Unsupported modifier: {}", parts[0])),
                };
                let target = parse_single_key(parts[1])?;
                let _ = self.enigo.key(modifier, Direction::Press);
                let res = self.enigo.key(target, Direction::Click);
                let _ = self.enigo.key(modifier, Direction::Release);
                return res.map_err(|e| e.to_string());
            }
        }

        let key = parse_single_key(&lower)?;
        self.enigo
            .key(key, Direction::Click)
            .map_err(|e| e.to_string())
    }
}

fn parse_single_key(name: &str) -> Result<Key, String> {
    let key = match name {
        "enter" | "return" => Key::Return,
        "backspace" => Key::Backspace,
        "tab" => Key::Tab,
        "escape" | "esc" => Key::Escape,
        "space" => Key::Space,
        "up" => Key::UpArrow,
        "down" => Key::DownArrow,
        "left" => Key::LeftArrow,
        "right" => Key::RightArrow,
        "home" => Key::Home,
        "end" => Key::End,
        "pageup" => Key::PageUp,
        "pagedown" => Key::PageDown,
        "delete" => Key::Delete,
        "f4" => Key::F4,
        "f5" => Key::F5,
        "f11" => Key::F11,
        "volume_up" => Key::VolumeUp,
        "volume_down" => Key::VolumeDown,
        "volume_mute" => Key::VolumeMute,
        "media_play_pause" => Key::MediaPlayPause,
        "media_next" => Key::MediaNextTrack,
        "media_prev" => Key::MediaPrevTrack,
        "win" | "meta" => Key::Meta,
        single if single.chars().count() == 1 => {
            Key::Unicode(single.chars().next().unwrap_or(' '))
        }
        other => return Err(format!("Unsupported key: {}", other)),
    };
    Ok(key)
}

fn detect_primary_bounds() -> (i32, i32, i32, i32) {
    if let Ok(monitors) = xcap::Monitor::all() {
        if let Some(m) = monitors
            .iter()
            .find(|m| m.is_primary())
            .or_else(|| monitors.first())
        {
            return (m.x(), m.y(), m.width() as i32, m.height() as i32);
        }
    }
    (0, 0, 1920, 1080)
}

fn parse_button(button: &str) -> Button {
    match button.to_lowercase().as_str() {
        "right" => Button::Right,
        "middle" => Button::Middle,
        _ => Button::Left,
    }
}

pub fn read_clipboard_text() -> Result<String, String> {
    let mut cb = arboard::Clipboard::new().map_err(|e| e.to_string())?;
    cb.get_text().map_err(|e| e.to_string())
}

pub fn write_clipboard_text(text: &str) -> Result<(), String> {
    let mut cb = arboard::Clipboard::new().map_err(|e| e.to_string())?;
    cb.set_text(text.to_string()).map_err(|e| e.to_string())
}
