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
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicUsize, Ordering};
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
    pub const WM_MOUSEHWHEEL: u32 = 0x020E;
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
static D2_DRAG_HWND: AtomicUsize = AtomicUsize::new(0);
static D2_LEFT_DOWN: AtomicBool = AtomicBool::new(false);
static LAST_D2_SCREEN_X: AtomicI32 = AtomicI32::new(0);
static LAST_D2_SCREEN_Y: AtomicI32 = AtomicI32::new(0);
static TAP_WATCHER_ACTIVE: AtomicBool = AtomicBool::new(false);

/// Returns the topmost visible window currently located on Desktop 2.
#[cfg(windows)]
fn topmost_desktop2_hwnd() -> Option<*mut c_void> {
    if ScreenStreamer::monitor_count() < 2 {
        return None;
    }
    list_windows()
        .into_iter()
        .find(|w| w.on_desktop2)
        .map(|w| w.hwnd as usize as *mut c_void)
}

/// Checks whether a window's center currently lies on Desktop 2.
#[cfg(windows)]
fn is_hwnd_on_desktop2(hwnd: *mut c_void) -> bool {
    if ScreenStreamer::monitor_count() < 2 || hwnd.is_null() {
        return false;
    }
    unsafe {
        let mut r = win::Rect::default();
        if win::GetWindowRect(hwnd, &mut r) == 0 {
            return false;
        }
        let cx = r.left + (r.right - r.left) / 2;
        let cy = r.top + (r.bottom - r.top) / 2;
        let (dx, dy, dw, dh) = ScreenStreamer::monitor_bounds(1);
        cx >= dx && cx < (dx + dw) && cy >= dy && cy < (dy + dh)
    }
}

/// Watches for newly created windows for `watch_ms` and relocates any that appear on Desktop 1
/// straight onto Desktop 2, while restoring `prev_fg` on Desktop 1.
#[cfg(windows)]
fn spawn_new_window_relocator(
    before: HashSet<u64>,
    prev_fg: usize,
    watch_ms: u64,
    clear_tap_flag: bool,
) {
    thread::spawn(move || {
        let deadline = Instant::now() + Duration::from_millis(watch_ms);
        let mut relocated: Vec<(u64, Instant)> = Vec::new();
        let mut seen: HashSet<u64> = before;

        while Instant::now() < deadline {
            thread::sleep(Duration::from_millis(80));
            if ScreenStreamer::monitor_count() < 2 {
                break;
            }
            let current = list_windows();
            for w in current {
                if !seen.contains(&w.hwnd) {
                    seen.insert(w.hwnd);
                    if !w.on_desktop2 {
                        let _ = move_window_to_monitor(w.hwnd, 1);
                    }
                    relocated.push((w.hwnd, Instant::now() + Duration::from_millis(1600)));
                    if prev_fg != 0 {
                        unsafe {
                            let fg = prev_fg as *mut c_void;
                            if win::IsWindow(fg) != 0 && !is_hwnd_on_desktop2(fg) {
                                win::SetForegroundWindow(fg);
                            }
                        }
                    }
                }
            }
            // Re-verify recently relocated windows in case an app restores its saved position on Desktop 1
            let now = Instant::now();
            relocated.retain(|(hwnd_val, until)| {
                if now >= *until {
                    return false;
                }
                let h = *hwnd_val as usize as *mut c_void;
                if unsafe { win::IsWindow(h) != 0 } && !is_hwnd_on_desktop2(h) {
                    let _ = move_window_to_monitor(*hwnd_val, 1);
                }
                true
            });
        }

        if clear_tap_flag {
            TAP_WATCHER_ACTIVE.store(false, Ordering::Relaxed);
        }
    });
}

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
    if ScreenStreamer::monitor_count() < 2 {
        return Err("Desktop 2 is not active yet. Enable Desktop 2 first.".into());
    }

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;

        let prev_fg = unsafe { win::GetForegroundWindow() } as usize;
        let before: HashSet<u64> = list_windows().into_iter().map(|w| w.hwnd).collect();

        // For browsers, pass --new-window so they open a dedicated window on Desktop 2
        // instead of adding a tab to an existing browser window on Desktop 1.
        let lower = trimmed.to_lowercase();
        let spawn_res = match lower.as_str() {
            "chrome" | "msedge" | "brave" => std::process::Command::new("cmd")
                .args(["/C", "start", "", &trimmed, "--new-window"])
                .creation_flags(CREATE_NO_WINDOW)
                .spawn(),
            "firefox" => std::process::Command::new("cmd")
                .args(["/C", "start", "", "firefox", "-new-window"])
                .creation_flags(CREATE_NO_WINDOW)
                .spawn(),
            _ => std::process::Command::new("cmd")
                .args(["/C", "start", "", &trimmed])
                .creation_flags(CREATE_NO_WINDOW)
                .spawn(),
        };

        if let Err(e) = spawn_res {
            return Err(format!("Failed to launch '{}': {}", trimmed, e));
        }

        // Persistent multi-pass watcher relocates newly spawned windows straight onto Desktop 2
        // and keeps them there even if the app tries to restore a saved Desktop 1 position.
        spawn_new_window_relocator(before, prev_fg, 6000, false);

        Ok(format!("Launching '{}' on Desktop 2...", trimmed))
    }

    #[cfg(not(windows))]
    {
        Err("Unsupported platform".into())
    }
}

/// Converts normalized `[0..1, 0..1]` Desktop 2 coordinates to virtual screen coordinates.
/// Returns `None` if Desktop 2 does not exist (never resolves onto Desktop 1).
#[cfg(windows)]
fn desktop2_screen_point(x_norm: f32, y_norm: f32) -> Option<win::Point> {
    if ScreenStreamer::monitor_count() < 2 {
        return None;
    }
    let (mx, my, mw, mh) = ScreenStreamer::monitor_bounds(1);
    let sx = mx + (x_norm.clamp(0.0, 1.0) * (mw - 1).max(1) as f32).round() as i32;
    let sy = my + (y_norm.clamp(0.0, 1.0) * (mh - 1).max(1) as f32).round() as i32;
    Some(win::Point { x: sx, y: sy })
}

/// Finds the deepest child HWND at `(x_norm, y_norm)` on Desktop 2 and converts to client coords.
#[cfg(windows)]
fn resolve_d2_target(x_norm: f32, y_norm: f32) -> Option<(*mut c_void, win::Point, win::Point)> {
    let screen_pt = desktop2_screen_point(x_norm, y_norm)?;

    unsafe {
        let mut hwnd = win::WindowFromPoint(screen_pt);
        if hwnd.is_null() {
            return None;
        }
        // Drill recursively into deepest visible child control so modern apps receive input
        let mut client_pt = screen_pt;
        win::ScreenToClient(hwnd, &mut client_pt);
        for _ in 0..8 {
            let child = win::ChildWindowFromPointEx(
                hwnd,
                client_pt,
                win::CWP_SKIPINVISIBLE | win::CWP_SKIPTRANSPARENT,
            );
            if child.is_null() || child == hwnd {
                break;
            }
            hwnd = child;
            client_pt = screen_pt;
            win::ScreenToClient(hwnd, &mut client_pt);
        }
        LAST_D2_HWND.store(hwnd as usize, Ordering::Relaxed);
        LAST_D2_SCREEN_X.store(screen_pt.x, Ordering::Relaxed);
        LAST_D2_SCREEN_Y.store(screen_pt.y, Ordering::Relaxed);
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

        // If a Desktop 2 tap/double-click launches an app (e.g. taskbar or desktop icon),
        // catch any new window that Windows opens on Desktop 1 and move it straight to Desktop 2.
        if !TAP_WATCHER_ACTIVE.swap(true, Ordering::Relaxed) {
            let prev_fg = unsafe { win::GetForegroundWindow() } as usize;
            let before: HashSet<u64> = list_windows().into_iter().map(|w| w.hwnd).collect();
            spawn_new_window_relocator(before, prev_fg, 2200, true);
        }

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
        let dragging = D2_LEFT_DOWN.load(Ordering::Relaxed);
        if dragging {
            let raw = D2_DRAG_HWND.load(Ordering::Relaxed);
            if raw != 0 {
                let hwnd = raw as *mut c_void;
                if let Some(screen_pt) = desktop2_screen_point(x_norm, y_norm) {
                    unsafe {
                        if win::IsWindow(hwnd) != 0 {
                            let mut pt = screen_pt;
                            win::ScreenToClient(hwnd, &mut pt);
                            let lp = win::pack_lparam(pt.x, pt.y);
                            win::PostMessageW(hwnd, win::WM_MOUSEMOVE, win::MK_LBUTTON, lp);
                            LAST_D2_SCREEN_X.store(screen_pt.x, Ordering::Relaxed);
                            LAST_D2_SCREEN_Y.store(screen_pt.y, Ordering::Relaxed);
                            return true;
                        }
                    }
                }
            }
        }
        let Some((hwnd, pt, _)) = resolve_d2_target(x_norm, y_norm) else {
            return false;
        };
        let lp = win::pack_lparam(pt.x, pt.y);
        let wp = if dragging { win::MK_LBUTTON } else { 0 };
        unsafe {
            win::PostMessageW(hwnd, win::WM_MOUSEMOVE, wp, lp);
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
        let btn = button.to_lowercase();
        if btn != "right" && btn != "middle" {
            D2_LEFT_DOWN.store(true, Ordering::Relaxed);
            D2_DRAG_HWND.store(hwnd as usize, Ordering::Relaxed);
        }
        unsafe {
            win::PostMessageW(hwnd, win::WM_MOUSEMOVE, 0, lp);
            match btn.as_str() {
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
        let btn = button.to_lowercase();
        let is_left = btn != "right" && btn != "middle";
        if is_left {
            D2_LEFT_DOWN.store(false, Ordering::Relaxed);
            let raw = D2_DRAG_HWND.swap(0, Ordering::Relaxed);
            if raw != 0 {
                let hwnd = raw as *mut c_void;
                if let Some(screen_pt) = desktop2_screen_point(x_norm, y_norm) {
                    unsafe {
                        if win::IsWindow(hwnd) != 0 {
                            let mut pt = screen_pt;
                            win::ScreenToClient(hwnd, &mut pt);
                            let lp = win::pack_lparam(pt.x, pt.y);
                            win::PostMessageW(hwnd, win::WM_LBUTTONUP, 0, lp);
                            return true;
                        }
                    }
                }
            }
        }
        let Some((hwnd, pt, _)) = resolve_d2_target(x_norm, y_norm) else {
            return false;
        };
        let lp = win::pack_lparam(pt.x, pt.y);
        unsafe {
            match btn.as_str() {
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

pub fn isolated_scroll(dx: i32, dy: i32) -> bool {
    #[cfg(windows)]
    {
        if ScreenStreamer::monitor_count() < 2 {
            return false;
        }
        let raw = LAST_D2_HWND.load(Ordering::Relaxed);
        let hwnd = if raw != 0 && unsafe { win::IsWindow(raw as *mut c_void) != 0 } {
            raw as *mut c_void
        } else if let Some(top) = topmost_desktop2_hwnd() {
            LAST_D2_HWND.store(top as usize, Ordering::Relaxed);
            top
        } else {
            return false;
        };
        unsafe {
            let mut sx = LAST_D2_SCREEN_X.load(Ordering::Relaxed);
            let mut sy = LAST_D2_SCREEN_Y.load(Ordering::Relaxed);
            let (mx, my, mw, mh) = ScreenStreamer::monitor_bounds(1);
            if sx < mx || sx >= mx + mw || sy < my || sy >= my + mh {
                sx = mx + mw / 2;
                sy = my + mh / 2;
            }
            let lp = win::pack_lparam(sx, sy);
            if dy != 0 {
                let delta = (dy.clamp(-10, 10) * 120) as i16 as u16 as usize;
                win::PostMessageW(hwnd, win::WM_MOUSEWHEEL, delta << 16, lp);
            }
            if dx != 0 {
                let delta = (dx.clamp(-10, 10) * 120) as i16 as u16 as usize;
                win::PostMessageW(hwnd, win::WM_MOUSEHWHEEL, delta << 16, lp);
            }
        }
        true
    }
    #[cfg(not(windows))]
    {
        let _ = (dx, dy);
        false
    }
}

/// Sends Unicode characters directly to the last-interacted Desktop 2 window (or topmost Desktop 2
/// window) without stealing keyboard focus from Desktop 1.
pub fn isolated_type_text(text: &str) -> bool {
    #[cfg(windows)]
    {
        if ScreenStreamer::monitor_count() < 2 {
            return false;
        }
        let raw = LAST_D2_HWND.load(Ordering::Relaxed);
        let hwnd = if raw != 0 && unsafe { win::IsWindow(raw as *mut c_void) != 0 } {
            raw as *mut c_void
        } else if let Some(top) = topmost_desktop2_hwnd() {
            LAST_D2_HWND.store(top as usize, Ordering::Relaxed);
            top
        } else {
            return false;
        };
        unsafe {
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

/// Sends a virtual key directly to the last-interacted Desktop 2 window (or topmost Desktop 2
/// window) without stealing focus from Desktop 1.
pub fn isolated_key_press(key_name: &str) -> bool {
    #[cfg(windows)]
    {
        if ScreenStreamer::monitor_count() < 2 {
            return false;
        }
        let raw = LAST_D2_HWND.load(Ordering::Relaxed);
        let hwnd = if raw != 0 && unsafe { win::IsWindow(raw as *mut c_void) != 0 } {
            raw as *mut c_void
        } else if let Some(top) = topmost_desktop2_hwnd() {
            LAST_D2_HWND.store(top as usize, Ordering::Relaxed);
            top
        } else {
            return false;
        };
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
