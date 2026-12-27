use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};

use crate::pages::AppCtx;
use crate::win_chrome;

pub fn update_playback_bool(ctx: &AppCtx, key: String, val: bool) {
    let ui_weak = ctx.ui.clone();
    let k_ui = key.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            match k_ui.as_str() {
                "skip_intro" => ui.set_pref_skip_intro(val),
                "skip_outro" => ui.set_pref_skip_outro(val),
                "skip_auto" => ui.set_pref_skip_auto(val),
                "skip_use_online" => ui.set_pref_skip_use_online(val),
                "preview_thumbs" => ui.set_pref_preview_thumbs(val),
                "dolby_auto_sw" => ui.set_pref_dolby_auto_sw(val),
                _ => {}
            }
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut s = serde_json::Map::new();
        s.insert(key.clone(), json!(val));
        if let Err(e) = ctx
            .core
            .player_set_playback_prefs(json!({ "settings": Value::Object(s) }))
        {
            // UI_PC.md §6.2: 失败必须回滚
            ctx.toast(e.advice(), true);
            super::load(&ctx, &ctx.app_version);
        }
    });
}

pub fn set_watched_threshold(ctx: &AppCtx, pct: i32) {
    let clamped = pct.clamp(50, 100);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_watched_threshold(clamped);
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Err(e) = ctx.core.player_set_playback_prefs(json!({
            "settings": { "watched_threshold_percent": clamped }
        })) {
            ctx.toast(e.advice(), true);
            super::load(&ctx, &ctx.app_version);
        }
    });
}

pub fn save_lang_prefs(ctx: &AppCtx, sub_enabled: bool, audio_lang: String, sub_lang: String) {
    let ui_weak = ctx.ui.clone();
    let al_ui = audio_lang.trim().to_string();
    let sl_ui = sub_lang.trim().to_string();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_sub_enabled(sub_enabled);
            ui.set_pref_audio_lang(al_ui.into());
            ui.set_pref_sub_lang(sl_ui.into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.prefs_set_prefs(json!({
        "sub_enabled": sub_enabled,
        "audio_lang": audio_lang.trim(),
        "sub_lang": sub_lang.trim(),
    })) {
        Ok(_) => ctx.toast("默认音轨与字幕语言偏好已生效", false),
        Err(e) => {
            ctx.toast(e.advice(), true);
            super::load(&ctx, &ctx.app_version);
        }
    });
}

pub fn set_hwdec(ctx: &AppCtx, mode: String) {
    let ui_weak = ctx.ui.clone();
    let m_ui = mode.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_hwdec_mode(m_ui.into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Err(e) = ctx
            .core
            .player_set_playback_prefs(json!({ "settings": { "hwdec": mode } }))
        {
            ctx.toast(e.advice(), true);
            super::load(&ctx, &ctx.app_version);
        } else {
            ctx.toast(format!("解码策略已切换为 {mode}"), false);
        }
    });
}

pub fn set_default_speed(ctx: &AppCtx, speed_str: String) {
    let ui_weak = ctx.ui.clone();
    let s_ui = speed_str.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_default_speed(s_ui.into());
        }
    });
    let spd: f64 = speed_str.parse().unwrap_or(1.0);
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx
            .core
            .player_set_playback_prefs(json!({ "settings": { "default_speed": spd } }));
        ctx.toast(format!("默认播放倍速已设为 {speed_str}x"), false);
    });
}

pub fn update_sub_style(
    ctx: &AppCtx,
    scale: f32,
    pos: f32,
    border_size: f32,
    bold: bool,
    scale_by_window: bool,
    bg: bool,
) {
    let sc = scale.clamp(0.2, 4.0);
    let ps = pos.clamp(0.0, 150.0);
    let bdr = border_size.clamp(0.0, 10.0);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_sub_scale(sc);
            ui.set_pref_sub_position(ps);
            ui.set_pref_sub_border_size(bdr);
            ui.set_pref_sub_bold(bold);
            ui.set_pref_sub_scale_by_window(scale_by_window);
            ui.set_pref_sub_background(bg);
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Err(e) = ctx.core.player_set_sub_style(json!({
            "scale": sc,
            "position": ps,
            "border_size": bdr,
            "bold": bold,
            "scale_by_window": scale_by_window,
            "background": bg,
        })) {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn save_track_regexes(ctx: &AppCtx, version_rx: String, audio_rx: String, sub_rx: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        for (label, pat) in [
            ("版本正则", &version_rx),
            ("音轨正则", &audio_rx),
            ("字幕正则", &sub_rx),
        ] {
            if !pat.trim().is_empty() {
                if let Err(e) = ctx
                    .core
                    .player_validate_track_regex(json!({ "pattern": pat.trim() }))
                {
                    ctx.toast(format!("{label}语法错误：{}", e.advice()), true);
                    return;
                }
            }
        }
        match ctx.core.player_set_track_regexes(json!({
            "version_regex": version_rx.trim(),
            "audio_regex": audio_rx.trim(),
            "sub_regex": sub_rx.trim(),
        })) {
            Ok(_) => ctx.toast("自动选轨正则已生效", false),
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn pick_screenshot_dir(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(dir) = win_chrome::pick_folder("选择截图保存目录") else {
            return;
        };
        match ctx.core.player_set_screenshot_dir(json!({ "dir": dir })) {
            Ok(_) => {
                let ui_weak = ctx.ui.clone();
                let d_ui = dir.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_screenshot_dir(d_ui.into());
                    }
                });
                ctx.toast("截图保存目录已更新", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn external_player_display_name(path: &str) -> String {
    let p = path.trim();
    if p.is_empty() {
        return String::new();
    }
    std::path::Path::new(p)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or(p)
        .to_string()
}

pub fn pick_external_player(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(exe) = win_chrome::pick_file("选择外部播放器程序", "可执行程序", "*.exe") else {
            return;
        };
        set_external_player(&ctx, exe);
    });
}

pub fn set_external_player(ctx: &AppCtx, path: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .player_set_playback_prefs(json!({ "settings": { "external_player": path.trim() } }))
    {
        Ok(_) => {
            let p_ui = path.trim().to_string();
            let name_ui = external_player_display_name(&p_ui);
            let cleared = p_ui.is_empty();
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_external_player(p_ui.into());
                    ui.set_pref_external_player_name(name_ui.into());
                    if cleared {
                        ui.set_pref_external_player_default(false);
                    }
                }
            });
            ctx.toast(
                if cleared {
                    "已清空外部播放器路径（默认使用内置播放器）"
                } else {
                    "外部播放器路径已保存"
                },
                false,
            );
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn set_external_player_default(ctx: &AppCtx, use_external: bool) {
    let has_path = ctx
        .ui
        .upgrade()
        .map(|ui| !ui.get_pref_external_player().trim().is_empty())
        .unwrap_or(false);
    if use_external && !has_path {
        if let Some(ui) = ctx.ui.upgrade() {
            ui.set_pref_external_player_default(false);
        }
        ctx.toast("请先在下方选择外部播放器程序路径，再设为默认", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.player_set_playback_prefs(json!({
        "settings": { "external_player_default": use_external }
    })) {
        Ok(_) => {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_external_player_default(use_external);
                }
            });
            ctx.toast(
                if use_external {
                    "已设为默认使用外部播放器（详情页下拉仍可临时切内置）"
                } else {
                    "已设为默认使用内置播放器（详情页下拉可临时切外部）"
                },
                false,
            );
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn save_mpv_conf(ctx: &AppCtx, text: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.player_set_mpv_conf(json!({ "text": text })) {
        Ok(_) => ctx.toast("mpv.conf 已保存（下次起播生效）", false),
        Err(e) => ctx.toast(e.advice(), true),
    });
}
