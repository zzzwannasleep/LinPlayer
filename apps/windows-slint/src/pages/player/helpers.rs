use std::time::{Duration, Instant};

use linplayer_core::LinPlayerCommands;
use raw_window_handle::{HasWindowHandle, RawWindowHandle};
use serde_json::json;
use windows::Win32::Foundation::{HWND, POINT, RECT};
use windows::Win32::UI::WindowsAndMessaging::{GetClientRect, GetCursorPos, GetWindowRect};

use crate::pages::AppCtx;
use crate::win_chrome;

use super::state::PlaybackClock;

pub(super) fn hwnd_from_slint_window(w: &slint::Window) -> Option<isize> {
    let wh = w.window_handle();
    let handle = wh.window_handle().ok()?;
    match handle.as_raw() {
        RawWindowHandle::Win32(h) => Some(h.hwnd.get()),
        _ => None,
    }
}

pub(super) fn client_size(parent_hwnd: isize) -> (i32, i32) {
    let mut rc = RECT::default();
    unsafe {
        if GetClientRect(HWND(parent_hwnd as *mut std::ffi::c_void), &mut rc).is_ok() {
            return ((rc.right - rc.left).max(1), (rc.bottom - rc.top).max(1));
        }
    }
    (1280, 720)
}

pub(super) fn fmt_time(secs: f64) -> String {
    let s = secs.max(0.0) as u64;
    let h = s / 3600;
    let m = (s % 3600) / 60;
    let sec = s % 60;
    if h > 0 {
        format!("{h:02}:{m:02}:{sec:02}")
    } else {
        format!("{m:02}:{sec:02}")
    }
}

/// #55: 计算长按右键的临时快进倍速：当当前/默认倍速本身已 ≥2.0x 时自动递增至更高档，
/// 杜绝「默认 2.0x 时长按快进还是 2.0x 等于没加速」。
pub fn compute_temp_boost_speed(base: f64) -> f64 {
    let b = base.clamp(0.25, 4.0);
    if b < 1.5 {
        2.0
    } else if b < 2.0 {
        3.0
    } else {
        ((b * 1.5) * 10.0).round() / 10.0
    }
    .min(4.0)
}

/// #63: 将 Slint `KeyEvent` 文本与修饰键转换为 mpv `keypress` 认识的键名，
/// 使 `userdata/mpv/effective/input.conf` 中的自定义快捷键正常生效。
pub fn slint_key_to_mpv_name(text: &str, ctrl: bool, alt: bool, shift: bool) -> Option<String> {
    if text.is_empty() {
        return None;
    }
    let ch = text.chars().next()?;
    let special = match ch {
        '\u{0008}' => Some("BS"),
        '\u{0009}' => Some("TAB"),
        '\u{000a}' | '\u{000d}' => Some("ENTER"),
        '\u{001b}' => Some("ESC"),
        '\u{007f}' => Some("DEL"),
        ' ' => Some("SPACE"),
        '\u{f700}' => Some("UP"),
        '\u{f701}' => Some("DOWN"),
        '\u{f702}' => Some("LEFT"),
        '\u{f703}' => Some("RIGHT"),
        '\u{f704}' => Some("F1"),
        '\u{f705}' => Some("F2"),
        '\u{f706}' => Some("F3"),
        '\u{f707}' => Some("F4"),
        '\u{f708}' => Some("F5"),
        '\u{f709}' => Some("F6"),
        '\u{f70a}' => Some("F7"),
        '\u{f70b}' => Some("F8"),
        '\u{f70c}' => Some("F9"),
        '\u{f70d}' => Some("F10"),
        '\u{f70e}' => Some("F11"),
        '\u{f70f}' => Some("F12"),
        '\u{f727}' => Some("INS"),
        '\u{f728}' => Some("DEL"),
        '\u{f729}' => Some("HOME"),
        '\u{f72b}' => Some("END"),
        '\u{f72c}' => Some("PGUP"),
        '\u{f72d}' => Some("PGDWN"),
        _ => None,
    };

    let (base, include_shift) = if let Some(sp) = special {
        (sp.to_string(), shift)
    } else if ch.is_control() || ('\u{e000}'..='\u{f8ff}').contains(&ch) {
        // 忽略独立修饰键或未知私有区码位
        return None;
    } else {
        // 可打印字符：Shift+字母在 mpv 里直接表示大写字母（如 G），仅对非字母或特殊键显式加 Shift+
        (text.to_string(), shift && !ch.is_ascii_alphabetic() && !ch.is_ascii_punctuation())
    };

    let mut out = String::new();
    if ctrl {
        out.push_str("Ctrl+");
    }
    if alt {
        out.push_str("Alt+");
    }
    if include_shift {
        out.push_str("Shift+");
    }
    out.push_str(&base);
    Some(out)
}

pub(super) const OSD_TOP_HOT_ZONE_LOGICAL: f64 = 78.0;
pub(super) const OSD_BOTTOM_HOT_ZONE_LOGICAL: f64 = 118.0;
pub(super) const OSD_LEAVE_GRACE_MS: u64 = 180;

/// 纯逻辑判定光标坐标（相对窗口顶部的逻辑像素）落入顶部热区还是底部热区。
pub(super) fn classify_osd_hover_zone(rel_y_logical: f64, win_h_logical: f64) -> (bool, bool) {
    if win_h_logical <= 1.0 || rel_y_logical < 0.0 || rel_y_logical > win_h_logical {
        return (false, false);
    }
    let in_top = rel_y_logical <= OSD_TOP_HOT_ZONE_LOGICAL;
    let in_bottom = rel_y_logical >= (win_h_logical - OSD_BOTTOM_HOT_ZONE_LOGICAL).max(0.0);
    (in_top, in_bottom)
}

pub(super) fn sample_cursor_osd_zones(parent_hwnd: isize, scale_factor: f64) -> (bool, bool) {
    if parent_hwnd == 0 || !win_chrome::is_player_window_foreground(parent_hwnd) {
        return (false, false);
    }
    let mut pt = POINT::default();
    let mut wrc = RECT::default();
    let ok = unsafe {
        GetCursorPos(&mut pt).is_ok()
            && GetWindowRect(HWND(parent_hwnd as *mut std::ffi::c_void), &mut wrc).is_ok()
    };
    if !ok {
        return (false, false);
    }
    if pt.x < wrc.left || pt.x > wrc.right || pt.y < wrc.top || pt.y > wrc.bottom {
        return (false, false);
    }
    let sf = scale_factor.max(1.0);
    let rel_y = (pt.y - wrc.top) as f64 / sf;
    let win_h = (wrc.bottom - wrc.top) as f64 / sf;
    classify_osd_hover_zone(rel_y, win_h)
}

/// 顶栏与底部进度条独立显隐规则：
/// - 鼠标在顶部热区（或右侧抽屉打开）→ 显示上栏；移开约 180ms 后隐藏
/// - 鼠标在底部进度条热区（或正在拖动进度条 / 抽屉打开 / 键盘快进短暂预览）→ 显示底部控制栏；移开约 180ms 后隐藏
/// - 鼠标在画面中间移动或移出窗口 → 两者均隐藏，绝不遮挡画面与字幕
pub(super) fn compute_osd_visibility(ck: &PlaybackClock, now: Instant) -> (bool, bool) {
    let grace = Duration::from_millis(OSD_LEAVE_GRACE_MS);
    let top_grace = ck
        .last_top_hover
        .map(|t| now.saturating_duration_since(t) < grace)
        .unwrap_or(false);
    let bottom_grace = ck
        .last_bottom_hover
        .map(|t| now.saturating_duration_since(t) < grace)
        .unwrap_or(false);
    let bottom_peek = ck.bottom_peek_until.map(|t| now < t).unwrap_or(false);

    let top = ck.drawer_open || ck.in_top_zone || top_grace;
    let bottom = ck.drawer_open || ck.seek_dragging || ck.in_bottom_zone || bottom_grace || bottom_peek;
    (top, bottom)
}

pub(super) fn format_shortcut_badge(combo: &str) -> String {
    combo
        .split('+')
        .map(|part| match part {
            "enter" => "Enter".to_string(),
            "space" => "Space".to_string(),
            "escape" => "Esc".to_string(),
            "tab" => "Tab".to_string(),
            "ctrl" => "Ctrl".to_string(),
            "alt" => "Alt".to_string(),
            "shift" => "Shift".to_string(),
            other => {
                let mut chs = other.chars();
                match chs.next() {
                    Some(c) => format!("{}{}", c.to_ascii_uppercase(), chs.as_str()),
                    None => String::new(),
                }
            }
        })
        .collect::<Vec<_>>()
        .join("+")
}

pub(super) fn load_persisted_aspect(data_dir: &std::path::Path) -> String {
    let raw = std::fs::read_to_string(data_dir.join("aspect_ratio.txt")).unwrap_or_default();
    let trimmed = raw.trim();
    match trimmed {
        "auto" | "cover" | "autocrop" | "stretch" | "4:3" | "16:9" | "16:10" | "2.35:1"
        | "21:9" | "mirror" => trimmed.to_string(),
        _ => "auto".to_string(),
    }
}

pub(super) fn apply_aspect_ratio(ctx: &AppCtx, mode: &str) {
    let _ = ctx
        .core
        .player_mpv_command(json!({ "args": ["vf", "remove", "@autocrop"] }));
    let _ = ctx
        .core
        .player_mpv_command(json!({ "args": ["vf", "remove", "@mirror"] }));
    match mode {
        "auto" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "-1" }));
        }
        "cover" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "cover" }));
        }
        "stretch" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "-2" }));
        }
        "autocrop" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "-1" }));
            let _ = ctx
                .core
                .player_mpv_command(json!({ "args": ["vf", "add", "@autocrop:cropdetect=24:2:0"] }));
        }
        "mirror" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "-1" }));
            let _ = ctx.core.player_mpv_command(json!({
                "args": [
                    "vf",
                    "add",
                    "@mirror:lavfi=[split[a][b];[a]scale=iw*16/9:ih,boxblur=20:5[bg];[b]scale=iw:ih[fg];[bg][fg]overlay=(W-w)/2:(H-h)/2]"
                ]
            }));
        }
        other => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": other }));
        }
    }
}

pub(super) fn format_version_sublabel(container: &str, bitrate: i64, size_bytes: f64) -> String {
    let mut parts: Vec<String> = Vec::with_capacity(3);
    if !container.trim().is_empty() {
        parts.push(container.trim().to_string());
    }
    if bitrate > 0 {
        if bitrate >= 1_000_000 {
            parts.push(format!("{:.2} Mbps", bitrate as f64 / 1_000_000.0));
        } else {
            parts.push(format!("{} kbps", bitrate / 1000));
        }
    }
    if size_bytes > 0.0 {
        if size_bytes >= 1_073_741_824.0 {
            parts.push(format!("{:.2} GB", size_bytes / 1_073_741_824.0));
        } else {
            parts.push(format!("{:.0} MB", size_bytes / 1_048_576.0));
        }
    }
    parts.join(" · ")
}

