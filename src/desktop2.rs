//! Desktop 2 Window Manager & Non-Intrusive (Isolated) Input Engine.
//!
//! Enables interacting with apps on Desktop 2 (moving windows, launching apps, clicking,
//! scrolling, typing) WITHOUT moving the user's real PC mouse cursor or stealing keyboard
//! focus from the main monitor (Desktop 1).

use crate::screen::ScreenStreamer;
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::ffi::c_void;
use std::ptr::null_mut;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::thread;
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WindowInfo {
    pub hwnd: u64,
    pub title: String,
    pub on_desktop2: bool,
}

#[cfg(windows)]
mod win {
    use super::*;

    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    pub struct Point {
        pub x: i32,
        pub y: i32,
    }

    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    pub struct Rect {
        pub left: i32,
        pub top: i32,
        pub right: i32,
        pub bottom: i32,
    }

    pub const GWL_EXSTYLE: i32 = -20;
    pub const WS_EX_TOOLWINDOW: i32 = 0x0000_0080;
    pub const SW_SHOWNOACTIVATE: i32 = 4;
    pub const SW_RESTORE: i32 = 9;
    pub const SWP_NOZORDER: u32 = 0x0004;
    pub const SWP_NOACTIVATE: u32 = 0x0010;
    pub const DWMWA_CLOAKED: u32 = 14;
    pub const CWP_SKIPINVISIBLE: u32 = 0x0001;
    pub const CWP_SKIPTRANSPARENT: u32 = 0x0004;

    pub const WM_MOUSEMOVE: u32 = 0x0200;
    pub const WM_LBUTTONDOWN: u32 = 0x0201;
    pub const WM_LBUTTONUP: u32 = 0x0202;
    pub const WM_LBUTTONDBLCLK: u32 = 0x0203;
    pub const WM_RBUTTONDOWN: u32 = 0x0204;
    pub const WM_RBUTTONUP: u32 = 0x0205;
    pub const WM_MBUTTONDOWN: u32 = 0x0207;
    pub const WM_MBUTTONUP: u32 = 0x0208;
    pub const WM_MOUSEWHEEL: u32 = 0x020A;
    pub const WM_KEYDOWN: u32 = 0x0100;
    pub const WM_KEYUP: u32 = 0x0101;
    pub const WM_CHAR: u32 = 0x0102;

    pub const MK_LBUTTON: usize = 0x0001;
    pub const MK_RBUTTON: usize = 0x0002;
    pub const MK_MBUTTON: usize = 0x0010;

    #[link(name = "user32")]
    unsafe extern "system" {
        pub fn EnumWindows(
            lp_enum_func: unsafe extern "system" fn(*mut c_void, isize) -> i32,
            lparam: isize,
        ) -> i32;
        pub fn IsWindowVisible(hwnd: *mut c_void) -> i32;
        pub fn IsWindow(hwnd: *mut c_void) -> i32;
        pub fn IsIconic(hwnd: *mut c_void) -> i32;
        pub fn IsZoomed(hwnd: *mut c_void) -> i32;
        pub fn GetWindowTextW(hwnd: *mut c_void, lp_string: *mut u16, n_max_count: i32) -> i32;
        pub fn GetWindowLongW(hwnd: *mut c_void, n_index: i32) -> i32;
        pub fn GetWindowRect(hwnd: *mut c_void, lp_rect: *mut Rect) -> i32;
        pub fn SetWindowPos(
            hwnd: *mut c_void,
            hwnd_insert_after: *mut c_void,
            x: i32,
            y: i32,
            cx: i32,
            cy: i32,
            u_flags: u32,
        ) -> i32;
        pub fn ShowWindow(hwnd: *mut c_void, n_cmd_show: i32) -> i32;
        pub fn GetForegroundWindow() -> *mut c_void;
        pub fn SetForegroundWindow(hwnd: *mut c_void) -> i32;
        pub fn WindowFromPoint(point: Point) -> *mut c_void;
        pub fn ChildWindowFromPointEx(
            hwnd: *mut c_void,
            pt: Point,
            flags: u32,
        ) -> *mut c_void;
        pub fn ScreenToClient(hwnd: *mut c_void, lp_point: *mut Point) -> i32;
        pub fn PostMessageW(hwnd: *mut c_void, msg: u32, wparam: usize, lparam: isize) -> i32;
    }

    #[link(name = "dwmapi")]
    unsafe extern "system" {
        pub fn DwmGetWindowAttribute(
            hwnd: *mut c_void,
            dw_attribute: u32,
            pv_attribute: *mut c_void,
            cb_attribute: u32,
        ) -> i32;
    }

    pub fn is_cloaked(hwnd: *mut c_void) -> bool {
        let mut cloaked: u32 = 0;
        let hr = unsafe {
            DwmGetWindowAttribute(
                hwnd,
                DWMWA_CLOAKED,
                &mut cloaked as *mut u32 as *mut c_void,
                std::mem::size_of::<u32>() as u32,
            )
        };
        hr == 0 && cloaked != 0
    }

    pub fn window_title(hwnd: *mut c_void) -> String {
        let mut buf = [0u16; 256];
        let len = unsafe { GetWindowTextW(hwnd, buf.as_mut_ptr(), buf.len() as i32) };
        if len <= 0 {
            return String::new();
        }
        String::from_utf16_lossy(&buf[..len as usize]).trim().to_string()
    }

    pub fn pack_lparam(x: i32, y: i32) -> isize {
        (((y as u16 as u32) << 16) | (x as u16 as u32)) as isize
    }
}

/// Remembers the last Desktop 2 window interacted with so typing & shortcuts go straight to it.
static LAST_D2_HWND: AtomicUsize = AtomicUsize::new(0);

/// Lists visible user-facing top-level windows and tags whether each is currently on Desktop 2.
pub fn list_windows() -> Vec<WindowInfo> {
    #[cfg(windows)]
    {
        struct Collector {
            items: Vec<WindowInfo>,
            has_d2: bool,
            d2_rect: (i32, i32, i32, i32),
        }

        unsafe extern "system" fn enum_cb(hwnd: *mut c_void, lparam: isize) -> i32 {
            unsafe {
                let col = &mut *(lparam as *mut Collector);
                if win::IsWindowVisible(hwnd) == 0 {
                    return 1;
                }
                let ex = win::GetWindowLongW(hwnd, win::GWL_EXSTYLE);
                if (ex & win::WS_EX_TOOLWINDOW) != 0 {
                    return 1;
                }
                if win::is_cloaked(hwnd) {
                    return 1;
                }
                let title = win::window_title(hwnd);
                if title.is_empty()
                    || title == "Program Manager"
                    || title == "Windows Input Experience"
                {
                    return 1;
                }

                let mut r = win::Rect::default();
                if win::GetWindowRect(hwnd, &mut r) == 0 {
                    return 1;
                }
                let w = r.right - r.left;
                let h = r.bottom - r.top;
                if w < 80 || h < 50 {
                    return 1;
                }

                let cx = r.left + w / 2;
                let cy = r.top + h / 2;
                let (dx, dy, dw, dh) = col.d2_rect;
                let on_d2 =
                    col.has_d2 && cx >= dx && cx < (dx + dw) && cy >= dy && cy < (dy + dh);

                col.items.push(WindowInfo {
                    hwnd: hwnd as usize as u64,
                    title,
                    on_desktop2: on_d2,
                });
                1
            }
        }

        let has_d2 = ScreenStreamer::monitor_count() >= 2;
        let d2_rect = if has_d2 {
            ScreenStreamer::monitor_bounds(1)
        } else {
            (0, 0, 0, 0)
        };

        let mut collector = Collector {
            items: Vec::new(),
            has_d2,
            d2_rect,
        };
        unsafe {
            win::EnumWindows(enum_cb, &mut collector as *mut Collector as isize);
        }
        // Sort Desktop 2 windows first, then alphabetically
        collector.items.sort_by(|a, b| {
            b.on_desktop2
                .cmp(&a.on_desktop2)
                .then_with(|| a.title.to_lowercase().cmp(&b.title.to_lowercase()))
        });
        collector.items
    }

    #[cfg(not(windows))]
    {
        Vec::new()
    }
}

/// Moves a window onto Desktop 1 (`target_monitor = 0`) or Desktop 2 (`target_monitor = 1`)
/// using `SWP_NOACTIVATE` so it does NOT steal keyboard focus from the main monitor.
pub fn move_window_to_monitor(hwnd_val: u64, target_monitor: u32) -> Result<String, String> {
    #[cfg(windows)]
    {
        let hwnd = hwnd_val as usize as *mut c_void;
        unsafe {
            if win::IsWindow(hwnd) == 0 {
                return Err("Window no longer exists".into());
            }

            let (mx, my, mw, mh) = ScreenStreamer::monitor_bounds(target_monitor);
            let mut r = win::Rect::default();
            win::GetWindowRect(hwnd, &mut r);

            let was_maximized = win::IsZoomed(hwnd) != 0;
            let was_minimized = win::IsIconic(hwnd) != 0;
            if was_minimized {
                win::ShowWindow(hwnd, win::SW_SHOWNOACTIVATE);
            } else if was_maximized {
                win::ShowWindow(hwnd, win::SW_RESTORE);
            }

            let cur_w = (r.right - r.left).max(400);
            let cur_h = (r.bottom - r.top).max(300);

            let (new_x, new_y, new_w, new_h) = if was_maximized {
                // Fill Desktop 2 cleanly without stealing foreground focus
                (mx + 8, my + 8, (mw - 16).max(640), (mh - 56).max(400))
            } else {
                let w = cur_w.min((mw - 40).max(400));
                let h = cur_h.min((mh - 80).max(300));
                let x = mx + ((mw - w) / 2).max(16);
                let y = my + ((mh - h) / 2).max(16);
                (x, y, w, h)
            };

            win::SetWindowPos(
                hwnd,
                null_mut(),
                new_x,
                new_y,
                new_w,
                new_h,
                win::SWP_NOZORDER | win::SWP_NOACTIVATE,
            );

            if target_monitor >= 1 {
                LAST_D2_HWND.store(hwnd as usize, Ordering::Relaxed);
            }

            let title = win::window_title(hwnd);
            let dest = if target_monitor >= 1 {
                "Desktop 2"
            } else {
                "Desktop 1"
            };
            Ok(format!("Moved '{}' to {}", title, dest))
        }
    }

    #[cfg(not(windows))]
    {
        let _ = (hwnd_val, target_monitor);
        Err("Unsupported platform".into())
    }
}

/// Launches an application directly onto Desktop 2 without disturbing the user's active
/// window on Desktop 1.
pub fn launch_on_desktop2(app_cmd: &str) -> Result<String, String> {
    let trimmed = app_cmd.trim().to_string();
    if trimmed.is_empty() {
        return Err("App command cannot be empty".into());
    }

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;

        let prev_fg = unsafe { win::GetForegroundWindow() } as usize;
        let before: HashSet<u64> = list_windows().into_iter().map(|w| w.hwnd).collect();

        // Launch via shell so aliases like "notepad", "calc", "chrome", "msedge", "wt", "explorer" all work
        let spawn_res = std::process::Command::new("cmd")
            .args(["/C", "start", "", &trimmed])
            .creation_flags(CREATE_NO_WINDOW)
            .spawn();

        if let Err(e) = spawn_res {
            return Err(format!("Failed to launch '{}': {}", trimmed, e));
        }

        // Background watcher relocates the new window straight to Desktop 2 and restores Desktop 1 focus
        thread::spawn(move || {
            let deadline = Instant::now() + Duration::from_secs(5);
            while Instant::now() < deadline {
                thread::sleep(Duration::from_millis(160));
                let current = list_windows();
                if let Some(new_win) = current.into_iter().find(|w| !before.contains(&w.hwnd)) {
                    let _ = move_window_to_monitor(new_win.hwnd, 1);
                    if prev_fg != 0 {
                        unsafe {
                            let fg = prev_fg as *mut c_void;
                            if win::IsWindow(fg) != 0 {
                                win::SetForegroundWindow(fg);
                            }
                        }
                    }
                    break;
                }
            }
        });

        Ok(format!("Launching '{}' on Desktop 2...", trimmed))
    }

    #[cfg(not(windows))]
    {
        Err("Unsupported platform".into())
    }
}

/// Finds the deepest child HWND at `(x_norm, y_norm)` on Desktop 2 and converts to client coords.
#[cfg(windows)]
fn resolve_d2_target(x_norm: f32, y_norm: f32) -> Option<(*mut c_void, win::Point, win::Point)> {
    let (mx, my, mw, mh) = ScreenStreamer::monitor_bounds(1);
    let sx = mx + (x_norm.clamp(0.0, 1.0) * (mw - 1).max(1) as f32).round() as i32;
    let sy = my + (y_norm.clamp(0.0, 1.0) * (mh - 1).max(1) as f32).round() as i32;
    let screen_pt = win::Point { x: sx, y: sy };

    unsafe {
        let mut hwnd = win::WindowFromPoint(screen_pt);
        if hwnd.is_null() {
            return None;
        }
        // Drill into immediate child control if present
        let mut client_pt = screen_pt;
        win::ScreenToClient(hwnd, &mut client_pt);
        let child = win::ChildWindowFromPointEx(
            hwnd,
            client_pt,
            win::CWP_SKIPINVISIBLE | win::CWP_SKIPTRANSPARENT,
        );
        if !child.is_null() && child != hwnd {
            hwnd = child;
            client_pt = screen_pt;
            win::ScreenToClient(hwnd, &mut client_pt);
        }
        LAST_D2_HWND.store(hwnd as usize, Ordering::Relaxed);
        Some((hwnd, client_pt, screen_pt))
    }
}

/// Non-intrusive click directly on a Desktop 2 window (never moves real PC mouse or steals focus).
pub fn isolated_tap(x_norm: f32, y_norm: f32, button: &str, double: bool) -> bool {
    #[cfg(windows)]
    {
        let Some((hwnd, pt, _)) = resolve_d2_target(x_norm, y_norm) else {
            return false;
        };
        let lp = win::pack_lparam(pt.x, pt.y);
        unsafe {
            win::PostMessageW(hwnd, win::WM_MOUSEMOVE, 0, lp);
            match button.to_lowercase().as_str() {
                "right" => {
                    win::PostMessageW(hwnd, win::WM_RBUTTONDOWN, win::MK_RBUTTON, lp);
                    win::PostMessageW(hwnd, win::WM_RBUTTONUP, 0, lp);
                }
                "middle" => {
                    win::PostMessageW(hwnd, win::WM_MBUTTONDOWN, win::MK_MBUTTON, lp);
                    win::PostMessageW(hwnd, win::WM_MBUTTONUP, 0, lp);
                }
                _ => {
                    win::PostMessageW(hwnd, win::WM_LBUTTONDOWN, win::MK_LBUTTON, lp);
                    win::PostMessageW(hwnd, win::WM_LBUTTONUP, 0, lp);
                    if double {
                        win::PostMessageW(hwnd, win::WM_LBUTTONDBLCLK, win::MK_LBUTTON, lp);
                        win::PostMessageW(hwnd, win::WM_LBUTTONUP, 0, lp);
                    }
                }
            }
        }
        true
    }
    #[cfg(not(windows))]
    {
        let _ = (x_norm, y_norm, button, double);
        false
    }
}

pub fn isolated_move(x_norm: f32, y_norm: f32) -> bool {
    #[cfg(windows)]
    {
        let Some((hwnd, pt, _)) = resolve_d2_target(x_norm, y_norm) else {
            return false;
        };
        let lp = win::pack_lparam(pt.x, pt.y);
        unsafe {
            win::PostMessageW(hwnd, win::WM_MOUSEMOVE, 0, lp);
        }
        true
    }
    #[cfg(not(windows))]
    {
        let _ = (x_norm, y_norm);
        false
    }
}

pub fn isolated_down(x_norm: f32, y_norm: f32, button: &str) -> bool {
    #[cfg(windows)]
    {
        let Some((hwnd, pt, _)) = resolve_d2_target(x_norm, y_norm) else {
            return false;
        };
        let lp = win::pack_lparam(pt.x, pt.y);
        unsafe {
            win::PostMessageW(hwnd, win::WM_MOUSEMOVE, 0, lp);
            match button.to_lowercase().as_str() {
                "right" => win::PostMessageW(hwnd, win::WM_RBUTTONDOWN, win::MK_RBUTTON, lp),
                "middle" => win::PostMessageW(hwnd, win::WM_MBUTTONDOWN, win::MK_MBUTTON, lp),
                _ => win::PostMessageW(hwnd, win::WM_LBUTTONDOWN, win::MK_LBUTTON, lp),
            };
        }
        true
    }
    #[cfg(not(windows))]
    {
        let _ = (x_norm, y_norm, button);
        false
    }
}

pub fn isolated_up(x_norm: f32, y_norm: f32, button: &str) -> bool {
    #[cfg(windows)]
    {
        let Some((hwnd, pt, _)) = resolve_d2_target(x_norm, y_norm) else {
            return false;
        };
        let lp = win::pack_lparam(pt.x, pt.y);
        unsafe {
            match button.to_lowercase().as_str() {
                "right" => win::PostMessageW(hwnd, win::WM_RBUTTONUP, 0, lp),
                "middle" => win::PostMessageW(hwnd, win::WM_MBUTTONUP, 0, lp),
                _ => win::PostMessageW(hwnd, win::WM_LBUTTONUP, 0, lp),
            };
        }
        true
    }
    #[cfg(not(windows))]
    {
        let _ = (x_norm, y_norm, button);
        false
    }
}

pub fn isolated_scroll(dy: i32) -> bool {
    #[cfg(windows)]
    {
        let raw = LAST_D2_HWND.load(Ordering::Relaxed);
        if raw == 0 {
            return false;
        }
        let hwnd = raw as *mut c_void;
        unsafe {
            if win::IsWindow(hwnd) == 0 {
                return false;
            }
            let (mx, my, mw, mh) = ScreenStreamer::monitor_bounds(1);
            let lp = win::pack_lparam(mx + mw / 2, my + mh / 2);
            let delta = (dy.clamp(-10, 10) * 120) as i16 as u16 as usize;
            let wp = delta << 16;
            win::PostMessageW(hwnd, win::WM_MOUSEWHEEL, wp, lp);
        }
        true
    }
    #[cfg(not(windows))]
    {
        let _ = dy;
        false
    }
}

/// Sends Unicode characters directly to the last-interacted Desktop 2 window without stealing
/// keyboard focus from Desktop 1.
pub fn isolated_type_text(text: &str) -> bool {
    #[cfg(windows)]
    {
        let raw = LAST_D2_HWND.load(Ordering::Relaxed);
        if raw == 0 {
            return false;
        }
        let hwnd = raw as *mut c_void;
        unsafe {
            if win::IsWindow(hwnd) == 0 {
                return false;
            }
            for ch in text.encode_utf16() {
                win::PostMessageW(hwnd, win::WM_CHAR, ch as usize, 1);
            }
        }
        true
    }
    #[cfg(not(windows))]
    {
        let _ = text;
        false
    }
}

/// Sends a virtual key directly to the last-interacted Desktop 2 window without stealing focus.
pub fn isolated_key_press(key_name: &str) -> bool {
    #[cfg(windows)]
    {
        let raw = LAST_D2_HWND.load(Ordering::Relaxed);
        if raw == 0 {
            return false;
        }
        let hwnd = raw as *mut c_void;
        let vk: usize = match key_name.to_lowercase().as_str() {
            "enter" | "return" => 0x0D,
            "backspace" => 0x08,
            "tab" => 0x09,
            "escape" | "esc" => 0x1B,
            "space" => 0x20,
            "left" => 0x25,
            "up" => 0x26,
            "right" => 0x27,
            "down" => 0x28,
            "delete" => 0x2E,
            "home" => 0x24,
            "end" => 0x23,
            "pageup" => 0x21,
            "pagedown" => 0x22,
            _ => return false,
        };
        unsafe {
            if win::IsWindow(hwnd) == 0 {
                return false;
            }
            win::PostMessageW(hwnd, win::WM_KEYDOWN, vk, 1);
            win::PostMessageW(hwnd, win::WM_KEYUP, vk, 1);
        }
        true
    }
    #[cfg(not(windows))]
    {
        let _ = key_name;
        false
    }
}
