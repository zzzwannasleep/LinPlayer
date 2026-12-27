use std::path::Path;

use linplayer_core::LinPlayerCommands;
use serde_json::json;
use slint::{ComponentHandle, SharedString};

use crate::pages::AppCtx;
use crate::{Theme, win_chrome};

#[derive(Clone, Debug, serde::Serialize, serde::Deserialize)]
#[serde(default)]
pub struct UiThemeConfig {
    pub dark: bool,
    pub font_family: String,
    pub accent_hex: String,
    pub bg_hex: String,
    pub surface_hex: String,
    pub detail_scrim: i32,
    pub radius_scale: i32,
    pub surface_alpha: i32,
}

impl Default for UiThemeConfig {
    fn default() -> Self {
        Self {
            dark: true,
            font_family: "Microsoft YaHei UI".into(),
            accent_hex: String::new(),
            bg_hex: String::new(),
            surface_hex: String::new(),
            detail_scrim: 72,
            radius_scale: 100,
            surface_alpha: 100,
        }
    }
}

fn parse_theme_hex(hex: &str) -> Option<slint::Color> {
    let s = hex.trim().trim_start_matches('#');
    if s.len() != 6 {
        return None;
    }
    let r = u8::from_str_radix(&s[0..2], 16).ok()?;
    let g = u8::from_str_radix(&s[2..4], 16).ok()?;
    let b = u8::from_str_radix(&s[4..6], 16).ok()?;
    Some(slint::Color::from_rgb_u8(r, g, b))
}

fn normalize_hex_opt(raw: &str) -> String {
    let s = raw.trim().trim_start_matches('#');
    if s.len() == 6 && s.chars().all(|c| c.is_ascii_hexdigit()) {
        format!("#{}", s.to_ascii_uppercase())
    } else {
        String::new()
    }
}

pub fn load_persisted_theme_config(data_dir: &Path) -> UiThemeConfig {
    let json_path = data_dir.join("ui_theme.json");
    if let Ok(raw) = std::fs::read_to_string(&json_path) {
        if let Ok(mut cfg) = serde_json::from_str::<UiThemeConfig>(&raw) {
            cfg.detail_scrim = cfg.detail_scrim.clamp(0, 100);
            cfg.radius_scale = cfg.radius_scale.clamp(0, 160);
            cfg.surface_alpha = cfg.surface_alpha.clamp(55, 100);
            if cfg.font_family.trim().is_empty() {
                cfg.font_family = "Microsoft YaHei UI".into();
            }
            return cfg;
        }
    }
    let mut cfg = UiThemeConfig::default();
    cfg.dark = load_persisted_dark_theme(data_dir);
    cfg
}

fn save_theme_config(data_dir: &Path, cfg: &UiThemeConfig) {
    let _ = std::fs::create_dir_all(data_dir);
    let _ = std::fs::write(
        data_dir.join("ui_theme.txt"),
        if cfg.dark { "dark" } else { "light" },
    );
    if let Ok(text) = serde_json::to_string_pretty(cfg) {
        let _ = std::fs::write(data_dir.join("ui_theme.json"), text);
    }
}

pub fn apply_theme_to_ui(ui: &crate::MainWindow, cfg: &UiThemeConfig) {
    let t = ui.global::<Theme>();
    t.set_dark(cfg.dark);
    let font = if cfg.font_family.trim().is_empty() {
        "Microsoft YaHei UI"
    } else {
        cfg.font_family.trim()
    };
    t.set_font_family(SharedString::from(font));

    if let Some(c) = parse_theme_hex(&cfg.accent_hex) {
        t.set_custom_accent(c);
        t.set_use_custom_accent(true);
    } else {
        t.set_use_custom_accent(false);
    }
    if let Some(c) = parse_theme_hex(&cfg.bg_hex) {
        t.set_custom_bg(c);
        t.set_use_custom_bg(true);
    } else {
        t.set_use_custom_bg(false);
    }
    if let Some(c) = parse_theme_hex(&cfg.surface_hex) {
        t.set_custom_surface(c);
        t.set_use_custom_surface(true);
    } else {
        t.set_use_custom_surface(false);
    }

    t.set_detail_scrim_opacity((cfg.detail_scrim.clamp(0, 100) as f32) / 100.0);
    t.set_radius_scale((cfg.radius_scale.clamp(0, 160) as f32) / 100.0);
    t.set_surface_alpha((cfg.surface_alpha.clamp(55, 100) as f32) / 100.0);

    ui.set_dark_theme(cfg.dark);
    ui.set_pref_theme_font_family(SharedString::from(font));
    ui.set_pref_theme_accent_hex(SharedString::from(cfg.accent_hex.as_str()));
    ui.set_pref_theme_bg_hex(SharedString::from(cfg.bg_hex.as_str()));
    ui.set_pref_theme_surface_hex(SharedString::from(cfg.surface_hex.as_str()));
    ui.set_pref_theme_detail_scrim(cfg.detail_scrim.clamp(0, 100));
    ui.set_pref_theme_radius_scale(cfg.radius_scale.clamp(0, 160));
    ui.set_pref_theme_surface_alpha(cfg.surface_alpha.clamp(55, 100));
    win_chrome::set_window_theme(ui.window(), cfg.dark);
}

fn mutate_theme_config(ctx: &AppCtx, f: impl FnOnce(&mut UiThemeConfig)) {
    let mut cfg = load_persisted_theme_config(&ctx.data_dir);
    f(&mut cfg);
    save_theme_config(&ctx.data_dir, &cfg);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            apply_theme_to_ui(&ui, &cfg);
        }
    });
}

/// 读取持久化主题偏好（默认 true = 纯黑深色）
pub fn load_persisted_dark_theme(data_dir: &Path) -> bool {
    let path = data_dir.join("ui_theme.txt");
    match std::fs::read_to_string(path) {
        Ok(s) => s.trim() != "light",
        Err(_) => true,
    }
}

/// 即时无闪烁切换纯黑深色 / 纯白浅色主题，同步 Win11 DWM 窗口边框并落盘记忆。
pub fn set_dark_theme(ctx: &AppCtx, dark: bool) {
    mutate_theme_config(ctx, |cfg| {
        cfg.dark = dark;
    });
}

pub fn set_theme_font(ctx: &AppCtx, font: String) {
    let f = font.trim().to_string();
    mutate_theme_config(ctx, |cfg| {
        cfg.font_family = if f.is_empty() {
            "Microsoft YaHei UI".into()
        } else {
            f
        };
    });
}

pub fn set_theme_accent(ctx: &AppCtx, hex: String) {
    let trimmed = hex.trim();
    if !trimmed.is_empty() && parse_theme_hex(trimmed).is_none() {
        return;
    }
    let norm = normalize_hex_opt(trimmed);
    mutate_theme_config(ctx, |cfg| {
        cfg.accent_hex = norm;
    });
}

pub fn set_theme_bg(ctx: &AppCtx, hex: String) {
    let trimmed = hex.trim();
    if !trimmed.is_empty() && parse_theme_hex(trimmed).is_none() {
        return;
    }
    let norm = normalize_hex_opt(trimmed);
    mutate_theme_config(ctx, |cfg| {
        cfg.bg_hex = norm;
    });
}

pub fn set_theme_surface(ctx: &AppCtx, hex: String) {
    let trimmed = hex.trim();
    if !trimmed.is_empty() && parse_theme_hex(trimmed).is_none() {
        return;
    }
    let norm = normalize_hex_opt(trimmed);
    mutate_theme_config(ctx, |cfg| {
        cfg.surface_hex = norm;
    });
}

pub fn set_theme_detail_scrim(ctx: &AppCtx, v: i32) {
    let clamped = v.clamp(0, 100);
    mutate_theme_config(ctx, |cfg| {
        cfg.detail_scrim = clamped;
    });
}

pub fn set_theme_radius_scale(ctx: &AppCtx, v: i32) {
    let clamped = v.clamp(0, 160);
    mutate_theme_config(ctx, |cfg| {
        cfg.radius_scale = clamped;
    });
}

pub fn set_theme_surface_alpha(ctx: &AppCtx, v: i32) {
    let clamped = v.clamp(55, 100);
    mutate_theme_config(ctx, |cfg| {
        cfg.surface_alpha = clamped;
    });
}

pub fn reset_theme_custom(ctx: &AppCtx) {
    mutate_theme_config(ctx, |cfg| {
        let keep_dark = cfg.dark;
        *cfg = UiThemeConfig {
            dark: keep_dark,
            ..UiThemeConfig::default()
        };
    });
    ctx.toast("已恢复默认界面样式", false);
}

// ── 1. 外观与首页 ──────────────────────────────────────────────────────
pub fn set_detail_blur(ctx: &AppCtx, val: i32) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.prefs_set_detail_blur(json!({ "value": val })) {
        Ok(_) => {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_detail_blur(val);
                }
            });
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn set_calendar_notify(ctx: &AppCtx, enabled: bool) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_calendar_notify(enabled);
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Err(e) = ctx
            .core
            .prefs_set_prefs(json!({ "calendar_notify": enabled }))
        {
            ctx.toast(e.advice(), true);
            super::load(&ctx, &ctx.app_version);
        }
    });
}

pub fn toggle_home_server_collections(ctx: &AppCtx, server: String, enabled: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.prefs_set_home_settings(json!({
        "settings": { "server": server, "collections_enabled": enabled }
    })) {
        Ok(_) => {
            ctx.toast("首页合集栏设置已更新", false);
            super::load(&ctx, &ctx.app_version);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}
