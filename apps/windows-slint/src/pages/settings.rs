use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::rc::Rc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{LazyLock, Mutex};
use std::time::{Duration, Instant};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ComponentHandle, Model, ModelRc, SharedString, VecModel};

use crate::{
    BlockedItemRow, CfSpeedResultRow, DanmakuSourceRow, HomeServerToggleRow, InterpLevelData,
    NetworkLineRow, RestoreCandidateRow, ShaderLevelData, ShortcutRowData, Theme, WatchHistoryRow,
    WritebackTaskRow, win_chrome,
};

use super::{AppCtx, UpdateInfoCache, servers, str_field};

#[derive(Clone)]
struct ShaderLevelDto {
    id: String,
    name: String,
    subtitle: String,
    group: String,
    selected: bool,
}

impl ShaderLevelDto {
    fn into_slint(self) -> ShaderLevelData {
        ShaderLevelData {
            id: SharedString::from(self.id),
            name: SharedString::from(self.name),
            subtitle: SharedString::from(self.subtitle),
            group: SharedString::from(self.group),
            selected: self.selected,
        }
    }
}

fn shader_subtitle_for(id: &str) -> &'static str {
    match id {
        "off" => "原画直出 · 最低 GPU 负载",
        "ak_a" => "标准线条恢复 + 2× 超分 · 全分辨率适用",
        "ak_b" => "柔和去噪 + 2× 超分 · 全分辨率适用",
        "ak_c" => "强力降噪与轮廓锐化 · 全分辨率适用",
        "ak_aa" => "双重 Restore · 精细纹理超采样",
        "ak_bb" => "双重柔和修复 · 推荐独显全分辨率",
        "ak_ca" => "深度去噪 + 二次细节重建 · 全分辨率",
        _ => "Anime4K 实时着色器链",
    }
}

/// 左侧设置导航关键词实时匹配(支持中文功能名与英文参数关键词)
pub fn tab_matches(tab_id: i32, query: &str) -> bool {
    let q = query.trim().to_lowercase();
    if q.is_empty() {
        return true;
    }
    let hay = match tab_id {
        0 => "外观 首页 主题 深色 浅色 纯黑 纯白 详情页 背景 模糊 合集 日历 提醒 通知 theme dark light blur calendar",
        1 => "播放 解码 硬解 软解 d3d11va 倍速 速度 跳过 片头 片尾 在线 杜比 缩略图 阈值 已看 字幕 音轨 语言 正则 缩放 位置 黑边 描边 粗体 窗口 截图 外部 mpv.conf hwdec speed skip dolby subtitle audio regex screenshot",
        8 => "ai 字幕 翻译 听译 语音 识别 asr whisper sensevoice kotoba cpu gpu vulkan cuda deepseek openai ollama 硅基流动 样式 排布 术语 导出 模型 引擎 translate",
        2 => "画质 增强 超分 着色器 anime4k 清晰 补帧 帧率 显卡 gpu 插帧 shader upscale interp",
        3 => "弹幕 透明 不透明度 区域 字号 速度 行数 置顶 置底 合并 加粗 热力图 弹幕源 弹弹play 屏蔽词 缓存 danmaku",
        4 => "网络 加速 代理 http socks5 多线程 预取 缓存 线程 预加载 预热 片头 cf cloudflare 优选 ip 测速 proxy prefetch preload",
        5 => "同步 账号 跨服 续播 回传 trakt bangumi 番组 观看 记录 历史 恢复 屏蔽 解除 webdav 云同步 cloud sync history blocked",
        6 => "快捷键 键位 改键 鼠标 手势 冲突 shortcut hotkey mouse",
        7 => "存储 数据 目录 缓存 清理 快捷方式 备份 导出 导入 口令 搬迁 更新 检查 镜像 诊断 反馈 版本 关于 storage cache backup update diagnostics about",
        _ => "",
    };
    q.split_whitespace().all(|tok| hay.contains(tok))
}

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

#[derive(Clone)]
struct InterpLevelDto {
    id: String,
    name: String,
    group: String,
    note: String,
    selected: bool,
    requires_runtime: bool,
}

impl InterpLevelDto {
    fn into_slint(self) -> InterpLevelData {
        InterpLevelData {
            id: SharedString::from(self.id),
            name: SharedString::from(self.name),
            group: SharedString::from(self.group),
            note: SharedString::from(self.note),
            selected: self.selected,
            requires_runtime: self.requires_runtime,
        }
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

/// 并发拉取设置页全部核心层真值(改完即生效，失败回滚)。
pub fn load(ctx: &AppCtx, app_version: &str) {
    let ctx = ctx.clone();
    let ver = app_version.to_string();
    refresh_shaders(&ctx);
    refresh_interp(&ctx);
    refresh_ai_translate(&ctx);
    refresh_asr(&ctx);
    refresh_network_settings(&ctx);
    refresh_sync_and_history(&ctx);
    refresh_blocked_and_storage(&ctx);
    refresh_update_and_about(&ctx, &ver);

    std::thread::spawn(move || {
        let prefs = ctx.core.prefs_get_prefs(json!({})).unwrap_or(Value::Null);
        let danmaku_on = prefs
            .get("danmaku_enabled")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let detail_blur = prefs
            .get("detail_blur")
            .and_then(Value::as_i64)
            .unwrap_or(40) as i32;
        let calendar_notify = prefs
            .get("calendar_notify")
            .and_then(Value::as_bool)
            .unwrap_or(true);
        let sub_enabled = prefs
            .get("sub_enabled")
            .and_then(Value::as_bool)
            .unwrap_or(true);
        let audio_lang = str_field(&prefs, "audio_lang");
        let sub_lang = str_field(&prefs, "sub_lang");
        let version_rx = str_field(&prefs, "version_regex");
        let audio_rx = str_field(&prefs, "audio_regex");
        let sub_rx = str_field(&prefs, "sub_regex");

        // 首页各服合集开关
        let home_servers: Vec<HomeServerToggleRow> = ctx
            .core
            .prefs_get_home_settings(json!({}))
            .ok()
            .and_then(|v| {
                v.get("servers").and_then(Value::as_array).map(|arr| {
                    arr.iter()
                        .map(|s| HomeServerToggleRow {
                            server: SharedString::from(str_field(s, "server")),
                            name: SharedString::from(str_field(s, "name")),
                            enabled: s.get("enabled").and_then(Value::as_bool).unwrap_or(true),
                            active: s.get("active").and_then(Value::as_bool).unwrap_or(false),
                        })
                        .collect()
                })
            })
            .unwrap_or_default();

        // 播放器偏好 + 快捷键表
        let pb = ctx
            .core
            .player_get_playback_prefs(json!({}))
            .unwrap_or(Value::Null);
        let hwdec = {
            let h = str_field(&pb, "hwdec");
            if h.is_empty() { "auto-safe".to_string() } else { h }
        };
        let def_speed = pb
            .get("default_speed")
            .and_then(Value::as_f64)
            .filter(|s| *s > 0.0)
            .map(|s| format!("{s:.2}").trim_end_matches('0').trim_end_matches('.').to_string())
            .map(|s| if s == "1" || s == "2" { format!("{s}.0") } else { s })
            .unwrap_or_else(|| "1.0".to_string());
        let watched_threshold = pb
            .get("watched_threshold_percent")
            .and_then(Value::as_i64)
            .unwrap_or(90)
            .clamp(50, 100) as i32;
        let skip_intro = pb.get("skip_intro").and_then(Value::as_bool).unwrap_or(false);
        let skip_outro = pb.get("skip_outro").and_then(Value::as_bool).unwrap_or(false);
        let skip_auto = pb.get("skip_auto").and_then(Value::as_bool).unwrap_or(false);
        let skip_use_online = pb.get("skip_use_online").and_then(Value::as_bool).unwrap_or(true);
        let preview_thumbs = pb.get("preview_thumbs").and_then(Value::as_bool).unwrap_or(true);
        let dolby_auto_sw = pb.get("dolby_auto_sw").and_then(Value::as_bool).unwrap_or(true);
        let external_player = str_field(&pb, "external_player");
        let external_player_default = pb
            .get("external_player_default")
            .and_then(Value::as_bool)
            .unwrap_or(false)
            && !external_player.trim().is_empty();
        let external_player_name = external_player_display_name(&external_player);

        if let Some(sc_map) = pb.get("shortcuts").and_then(Value::as_object) {
            if let Ok(mut reg) = ctx.shortcuts.write() {
                reg.load_overrides(sc_map);
            }
        }
        sync_shortcuts_to_ui(&ctx);

        // 字幕样式(对齐 core/player/subtitle.go 哨兵: 0/-1/nil = mpv 默认值)
        let sub_st = ctx.core.player_get_sub_style(json!({})).unwrap_or(Value::Null);
        let sub_scale = sub_st
            .get("scale")
            .and_then(Value::as_f64)
            .filter(|v| *v > 0.0)
            .unwrap_or(1.0) as f32;
        let sub_pos = sub_st
            .get("position")
            .and_then(Value::as_f64)
            .filter(|v| *v >= 0.0)
            .unwrap_or(100.0) as f32;
        let sub_border = sub_st
            .get("border_size")
            .and_then(Value::as_f64)
            .filter(|v| *v >= 0.0)
            .unwrap_or(2.0) as f32;
        let sub_bold = sub_st
            .get("bold")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let sub_scale_by_window = sub_st
            .get("scale_by_window")
            .and_then(Value::as_bool)
            .unwrap_or(true);
        let sub_bg = sub_st
            .get("background")
            .and_then(Value::as_bool)
            .unwrap_or(false);

        // 截图目录 & mpv.conf (核心层字段是 dir / resolved)
        let screenshot_dir = ctx
            .core
            .player_get_screenshot_dir(json!({}))
            .ok()
            .map(|v| {
                let d = str_field(&v, "dir");
                if d.is_empty() { str_field(&v, "resolved") } else { d }
            })
            .unwrap_or_default();
        let mpv_conf = ctx
            .core
            .player_get_mpv_conf(json!({}))
            .ok()
            .map(|v| str_field(&v, "text"))
            .unwrap_or_default();

        // 弹幕样式 + 官方弹幕源 + 自建源 + 屏蔽词 + 缓存
        let dm_style = ctx
            .core
            .player_get_danmaku_style(json!({}))
            .unwrap_or(Value::Null);
        let dm_opacity = dm_style
            .get("opacity")
            .and_then(Value::as_f64)
            .map(|v| (v * 100.0).clamp(10.0, 100.0) as f32)
            .unwrap_or(85.0);
        let dm_area = dm_style
            .get("area")
            .and_then(Value::as_f64)
            .filter(|v| *v > 0.0)
            .unwrap_or(0.5) as f32;
        let dm_scale = dm_style
            .get("scale")
            .and_then(Value::as_f64)
            .filter(|v| *v > 0.0)
            .unwrap_or(1.0) as f32;
        let dm_speed = dm_style
            .get("speed")
            .and_then(Value::as_f64)
            .filter(|v| *v > 0.0)
            .unwrap_or(1.0) as f32;
        let dm_top = dm_style.get("top_lines").and_then(Value::as_i64).unwrap_or(4) as i32;
        let dm_bot = dm_style.get("bottom_lines").and_then(Value::as_i64).unwrap_or(2) as i32;
        let dm_merge = dm_style.get("merge").and_then(Value::as_bool).unwrap_or(true);
        let dm_bold = dm_style.get("bold").and_then(Value::as_bool).unwrap_or(true);
        let dm_heat = dm_style.get("heatmap").and_then(Value::as_bool).unwrap_or(true);

        let official_dm_note = ctx
            .core
            .danmaku_get_official_danmaku(json!({}))
            .ok()
            .map(|v| {
                if v.get("enabled").and_then(Value::as_bool).unwrap_or(false) {
                    "官方弹弹Play 源已就绪".to_string()
                } else {
                    let r = str_field(&v, "reason");
                    if r.is_empty() { "官方源未启用".into() } else { r }
                }
            })
            .unwrap_or_default();

        let dm_sources: Vec<DanmakuSourceRow> = ctx
            .core
            .danmaku_get_danmaku_config(json!({}))
            .ok()
            .and_then(|v| {
                v.as_array().map(|arr| {
                    arr.iter()
                        .map(|s| DanmakuSourceRow {
                            id: SharedString::from(str_field(s, "id")),
                            name: SharedString::from(str_field(s, "name")),
                            url: SharedString::from(str_field(s, "api_url")),
                            official: s.get("official").and_then(Value::as_bool).unwrap_or(false),
                        })
                        .collect()
                })
            })
            .unwrap_or_default();

        let blockwords = ctx
            .core
            .danmaku_get_blockwords(json!({}))
            .ok()
            .and_then(|v| {
                v.get("words")
                    .and_then(Value::as_array)
                    .or_else(|| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(Value::as_str)
                            .collect::<Vec<_>>()
                            .join(",")
                    })
            })
            .unwrap_or_default();

        let cache_size = ctx
            .core
            .danmaku_cache_size(json!({}))
            .ok()
            .and_then(|v| {
                v.as_u64()
                    .or_else(|| v.get("bytes").and_then(Value::as_u64))
                    .or_else(|| v.get("size_bytes").and_then(Value::as_u64))
            })
            .map(fmt_bytes)
            .unwrap_or_else(|| "0 KB".to_string());

        let core_ver = ctx
            .core
            .system_capabilities(json!({}))
            .ok()
            .and_then(|v| v.get("version").and_then(Value::as_str).map(ToString::to_string))
            .unwrap_or_else(|| ver.clone());
        let status = format!("Go 核心层 ({core_ver}) + libmpv D3D11 零拷贝管线运行正常");

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_app_version(ver.into());
                ui.set_settings_core_status(status.into());
                ui.set_pref_detail_blur(detail_blur);
                ui.set_pref_calendar_notify(calendar_notify);
                ui.set_pref_home_servers(ModelRc::from(Rc::new(VecModel::from(home_servers))));

                ui.set_pref_hwdec_mode(hwdec.into());
                ui.set_pref_default_speed(def_speed.into());
                ui.set_pref_watched_threshold(watched_threshold);
                ui.set_pref_skip_intro(skip_intro);
                ui.set_pref_skip_outro(skip_outro);
                ui.set_pref_skip_auto(skip_auto);
                ui.set_pref_skip_use_online(skip_use_online);
                ui.set_pref_preview_thumbs(preview_thumbs);
                ui.set_pref_dolby_auto_sw(dolby_auto_sw);
                ui.set_pref_external_player(external_player.into());
                ui.set_pref_external_player_default(external_player_default);
                ui.set_pref_external_player_name(external_player_name.into());
                ui.set_pref_sub_enabled(sub_enabled);
                ui.set_pref_audio_lang(audio_lang.into());
                ui.set_pref_sub_lang(sub_lang.into());
                ui.set_pref_version_regex(version_rx.into());
                ui.set_pref_audio_regex(audio_rx.into());
                ui.set_pref_sub_regex(sub_rx.into());
                ui.set_pref_sub_scale(sub_scale);
                ui.set_pref_sub_position(sub_pos);
                ui.set_pref_sub_border_size(sub_border);
                ui.set_pref_sub_bold(sub_bold);
                ui.set_pref_sub_scale_by_window(sub_scale_by_window);
                ui.set_pref_sub_background(sub_bg);
                ui.set_pref_screenshot_dir(screenshot_dir.into());
                ui.set_pref_mpv_conf(mpv_conf.into());

                ui.set_pref_danmaku_enabled(danmaku_on);
                ui.set_pref_danmaku_opacity(dm_opacity);
                ui.set_pref_danmaku_area(dm_area);
                ui.set_pref_danmaku_scale(dm_scale);
                ui.set_pref_danmaku_speed(dm_speed);
                ui.set_pref_danmaku_top_lines(dm_top);
                ui.set_pref_danmaku_bottom_lines(dm_bot);
                ui.set_pref_danmaku_merge(dm_merge);
                ui.set_pref_danmaku_bold(dm_bold);
                ui.set_pref_danmaku_heatmap(dm_heat);
                ui.set_pref_danmaku_official_note(official_dm_note.into());
                ui.set_pref_danmaku_sources(ModelRc::from(Rc::new(VecModel::from(dm_sources))));
                ui.set_pref_danmaku_blockwords(blockwords.into());
                ui.set_pref_danmaku_cache_size(cache_size.into());
            }
        });
    });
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
            load(&ctx, &ctx.app_version);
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
            load(&ctx, &ctx.app_version);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

/// 从核心层实时拉取真实 Anime4K 画面增强档位表(已解除分辨率门槛，全档位均可用)
pub fn refresh_shaders(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(raw) = ctx.core.player_shader_levels(json!({})) else {
            return;
        };
        let mut selected_id = "off".to_string();
        let mut list = Vec::new();
        if let Some(arr) = raw.as_array() {
            for it in arr {
                let id = str_field(it, "id");
                let name = str_field(it, "name");
                let group = str_field(it, "group");
                let selected = it.get("selected").and_then(Value::as_bool).unwrap_or(false);
                if selected {
                    selected_id = id.clone();
                }
                let subtitle = shader_subtitle_for(&id).to_string();
                list.push(ShaderLevelDto {
                    id,
                    name,
                    subtitle,
                    group,
                    selected,
                });
            }
        }
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_shader_level(selected_id.into());
                let rows: Vec<ShaderLevelData> =
                    list.into_iter().map(ShaderLevelDto::into_slint).collect();
                ui.set_pref_shader_levels(ModelRc::from(Rc::new(VecModel::from(rows))));
            }
        });
    });
}

// ── 2. 播放器(超分/补帧/字幕样式/正则/截图目录/外部播放器/mpv.conf) ──
pub fn refresh_interp(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(st) = ctx.core.player_interp_levels(json!({})) else {
            return;
        };
        let supported = st.get("supported").and_then(Value::as_bool).unwrap_or(false);
        let installed = st.get("installed").and_then(Value::as_bool).unwrap_or(false);
        let installing = st.get("installing").and_then(Value::as_bool).unwrap_or(false);
        let gpu = str_field(&st, "gpu");
        let reason = str_field(&st, "reason");
        let backend = str_field(&st, "backend");
        let display_hz = st
            .get("display_hz")
            .and_then(Value::as_i64)
            .filter(|v| *v >= 30 && *v <= 500)
            .map(|v| v as i32)
            .unwrap_or_else(|| win_chrome::monitor_refresh_hz(0) as i32);
        let dl_size = st
            .get("download_bytes")
            .and_then(Value::as_u64)
            .filter(|b| *b > 0)
            .map(fmt_bytes)
            .unwrap_or_default();

        let trt = st.get("trt");
        let trt_available = trt
            .and_then(|t| t.get("available"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let trt_ready = trt
            .and_then(|t| t.get("ready"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let trt_preparing = trt
            .and_then(|t| t.get("preparing"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let trt_size = trt
            .and_then(|t| t.get("bytes"))
            .and_then(Value::as_u64)
            .filter(|b| *b > 0)
            .map(fmt_bytes)
            .unwrap_or_default();

        let mut levels = Vec::new();
        if let Some(arr) = st.get("levels").and_then(Value::as_array) {
            for lv in arr {
                let id = str_field(lv, "id");
                let name = str_field(lv, "name");
                let fps = str_field(lv, "fps");
                let note_raw = str_field(lv, "note");
                let group = str_field(lv, "group");
                let note = if !note_raw.is_empty() {
                    note_raw
                } else if !fps.is_empty() {
                    fps
                } else {
                    group.clone()
                };
                let selected = lv.get("selected").and_then(Value::as_bool).unwrap_or(false);
                let requires_runtime = id != "off" && id != "mpv_smooth";
                levels.push(InterpLevelDto {
                    id,
                    name,
                    group,
                    note,
                    selected,
                    requires_runtime,
                });
            }
        }

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_interp_supported(supported);
                ui.set_pref_interp_installed(installed);
                ui.set_pref_interp_installing(installing);
                ui.set_pref_interp_gpu(gpu.into());
                ui.set_pref_interp_reason(reason.into());
                ui.set_pref_interp_download_size(dl_size.into());
                ui.set_pref_interp_backend(backend.into());
                ui.set_pref_interp_display_hz(display_hz);
                ui.set_pref_interp_trt_available(trt_available);
                ui.set_pref_interp_trt_ready(trt_ready);
                ui.set_pref_interp_trt_preparing(trt_preparing);
                ui.set_pref_interp_trt_size(trt_size.into());
                if !installing && !trt_preparing {
                    ui.set_pref_interp_progress("".into());
                }
                let rows: Vec<InterpLevelData> =
                    levels.into_iter().map(InterpLevelDto::into_slint).collect();
                ui.set_pref_interp_levels(ModelRc::from(Rc::new(VecModel::from(rows))));
            }
        });
    });
}

pub fn select_interp_level(ctx: &AppCtx, level: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.player_set_interp_level(json!({ "level": level })) {
        Ok(_) => {
            ctx.toast("补帧档位已更新", false);
            refresh_interp(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_interp(&ctx);
        }
    });
}

pub fn install_interp(ctx: &AppCtx, pack: String) {
    let is_trt = pack.trim() == "trt";
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            if is_trt {
                ui.set_pref_interp_trt_preparing(true);
                ui.set_pref_interp_progress("正在准备 N 卡 TensorRT 加速包...".into());
            } else {
                ui.set_pref_interp_installing(true);
                ui.set_pref_interp_progress("正在准备 AI 补帧运行库...".into());
            }
        }
    });
    let ctx = ctx.clone();
    ctx.toast(
        if is_trt {
            "正在后台下载并预建 TensorRT 补帧引擎，请稍候..."
        } else {
            "开始后台下载 AI 补帧运行库，请稍候..."
        },
        false,
    );
    std::thread::spawn(move || {
        let args = if is_trt {
            json!({ "pack": "trt" })
        } else {
            json!({})
        };
        match ctx.core.player_interp_install(args) {
            Ok(_) => {
                ctx.toast(
                    if is_trt {
                        "TensorRT 补帧加速包已就绪"
                    } else {
                        "AI 补帧运行库安装完成"
                    },
                    false,
                );
                refresh_interp(&ctx);
            }
            Err(e) => {
                ctx.toast(e.advice(), true);
                refresh_interp(&ctx);
            }
        }
    });
}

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
            load(&ctx, &ctx.app_version);
        }
    });
}

pub fn set_shader_level(ctx: &AppCtx, level: String) {
    let ui_weak = ctx.ui.clone();
    let lvl_ui = level.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_shader_level(lvl_ui.into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.player_set_shader_level(json!({ "level": level })) {
        Ok(res) => {
            let reverted = res.get("reverted").and_then(Value::as_bool).unwrap_or(false);
            let note = str_field(&res, "note");
            if reverted {
                let msg = if note.is_empty() {
                    "当前显卡无法编译该着色器，已自动回退为关闭".to_string()
                } else {
                    note
                };
                ctx.toast(msg, true);
            } else {
                ctx.toast("画面增强档位已更新（已记住）", false);
            }
            refresh_shaders(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_shaders(&ctx);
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
            load(&ctx, &ctx.app_version);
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
            load(&ctx, &ctx.app_version);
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
            load(&ctx, &ctx.app_version);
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

// ── 3. 快捷键管理(含同范围冲突标红, UI_PC.md §5.1) ─────────────────────
pub fn sync_shortcuts_to_ui(ctx: &AppCtx) {
    let rows: Vec<ShortcutRowData> = ctx
        .shortcuts
        .read()
        .map(|reg| {
            reg.rows()
                .into_iter()
                .map(|r| ShortcutRowData {
                    id: SharedString::from(r.id),
                    scope: SharedString::from(r.scope),
                    label: SharedString::from(r.label),
                    combo: SharedString::from(r.combo),
                    editable: r.editable,
                    conflict: r.conflict,
                    conflict_with: SharedString::from(r.conflict_with),
                })
                .collect()
        })
        .unwrap_or_default();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_shortcuts_rows(ModelRc::from(Rc::new(VecModel::from(rows))));
        }
    });
}

pub fn update_shortcut(ctx: &AppCtx, id: String, combo: String) {
    let (res, map_val) = {
        let Ok(mut reg) = ctx.shortcuts.write() else {
            return;
        };
        let r = reg.set_binding(&id, &combo);
        let m = reg.to_json_map();
        (r, m)
    };
    match res {
        Ok(Some(conflict_label)) => {
            ctx.toast(format!("警告：该快捷键与「{conflict_label}」冲突（已标红）"), true);
        }
        Ok(None) => ctx.toast("快捷键已更新", false),
        Err(msg) => {
            ctx.toast(msg, true);
            return;
        }
    }
    sync_shortcuts_to_ui(ctx);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.invoke_focus_root();
        }
    });
    let c = ctx.clone();
    std::thread::spawn(move || {
        let _ = c
            .core
            .player_set_playback_prefs(json!({ "settings": { "shortcuts": Value::Object(map_val) } }));
    });
}

pub fn reset_shortcuts(ctx: &AppCtx) {
    if let Ok(mut reg) = ctx.shortcuts.write() {
        reg.reset_all();
    }
    sync_shortcuts_to_ui(ctx);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.invoke_focus_root();
        }
    });
    let c = ctx.clone();
    std::thread::spawn(move || {
        let _ = c
            .core
            .player_set_playback_prefs(json!({ "settings": { "shortcuts": {} } }));
        c.toast("已恢复全部默认快捷键", false);
    });
}

// ── 4. 弹幕(开关 / 9 项样式 / 源管理 / 屏蔽词 / 缓存) ──────────────────
pub fn set_danmaku_enabled(ctx: &AppCtx, enabled: bool) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_danmaku_enabled(enabled);
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Err(e) = ctx
            .core
            .player_set_danmaku_enabled(json!({ "enabled": enabled }))
        {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn update_danmaku_num(ctx: &AppCtx, key: String, val: f32) {
    // 支持 SliderNumberRow 手动数字输入回传（"<field>_text:<raw>"）
    if let Some((prefix, raw)) = key.split_once("_text:") {
        let trimmed = raw.trim().trim_end_matches(['%', '×', 'x', 'X', '行']).trim();
        match prefix {
            "opacity" => match trimmed.parse::<f32>() {
                Ok(n) => {
                    let clamped = n.clamp(10.0, 100.0);
                    update_danmaku_num(ctx, "opacity".into(), clamped / 100.0);
                }
                Err(_) => ctx.toast("请输入 10~100 之间的数字", true),
            },
            "area" => match trimmed.parse::<f32>() {
                Ok(n) => {
                    let clamped = n.clamp(10.0, 100.0);
                    update_danmaku_num(ctx, "area".into(), clamped / 100.0);
                }
                Err(_) => ctx.toast("请输入 10~100 之间的数字", true),
            },
            "scale" => match trimmed.parse::<f32>() {
                Ok(n) => {
                    let clamped = n.clamp(0.1, 4.0);
                    update_danmaku_num(ctx, "scale".into(), clamped);
                }
                Err(_) => ctx.toast("请输入 0.1~4.0 之间的倍率", true),
            },
            "speed" => match trimmed.parse::<f32>() {
                Ok(n) => {
                    let clamped = n.clamp(0.1, 4.0);
                    update_danmaku_num(ctx, "speed".into(), clamped);
                }
                Err(_) => ctx.toast("请输入 0.1~4.0 之间的速度倍率", true),
            },
            "top_lines" => match trimmed.parse::<i32>() {
                Ok(n) => update_danmaku_int(ctx, "top_lines".into(), n.clamp(0, 999)),
                Err(_) => ctx.toast("请输入 0~999 之间的整数行数", true),
            },
            "bottom_lines" => match trimmed.parse::<i32>() {
                Ok(n) => update_danmaku_int(ctx, "bottom_lines".into(), n.clamp(0, 999)),
                Err(_) => ctx.toast("请输入 0~999 之间的整数行数", true),
            },
            _ => {}
        }
        return;
    }

    let ui_weak = ctx.ui.clone();
    let k_ui = key.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            match k_ui.as_str() {
                "opacity" => ui.set_pref_danmaku_opacity((val * 100.0).clamp(10.0, 100.0)),
                "area" => ui.set_pref_danmaku_area(val.clamp(0.1, 1.0)),
                "scale" => ui.set_pref_danmaku_scale(val.clamp(0.1, 4.0)),
                "speed" => ui.set_pref_danmaku_speed(val.clamp(0.1, 4.0)),
                _ => {}
            }
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut obj = serde_json::Map::new();
        obj.insert(key, json!(val));
        if let Err(e) = ctx.core.player_set_danmaku_style(Value::Object(obj)) {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn update_danmaku_int(ctx: &AppCtx, key: String, val: i32) {
    let clamped = val.clamp(0, 999);
    let ui_weak = ctx.ui.clone();
    let k_ui = key.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            match k_ui.as_str() {
                "top_lines" => ui.set_pref_danmaku_top_lines(clamped),
                "bottom_lines" => ui.set_pref_danmaku_bottom_lines(clamped),
                _ => {}
            }
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut obj = serde_json::Map::new();
        obj.insert(key, json!(clamped));
        if let Err(e) = ctx.core.player_set_danmaku_style(Value::Object(obj)) {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn update_danmaku_bool(ctx: &AppCtx, key: String, val: bool) {
    let ui_weak = ctx.ui.clone();
    let k_ui = key.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            match k_ui.as_str() {
                "merge" => ui.set_pref_danmaku_merge(val),
                "bold" => ui.set_pref_danmaku_bold(val),
                "heatmap" => ui.set_pref_danmaku_heatmap(val),
                _ => {}
            }
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut obj = serde_json::Map::new();
        obj.insert(key, json!(val));
        if let Err(e) = ctx.core.player_set_danmaku_style(Value::Object(obj)) {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn add_danmaku_source(ctx: &AppCtx, name: String, url: String) {
    let u = url.trim().to_string();
    if u.is_empty() {
        ctx.toast("请输入弹幕源 API 地址", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut list = ctx
            .core
            .danmaku_get_danmaku_config(json!({}))
            .ok()
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default();
        let n = if name.trim().is_empty() {
            format!("自建弹幕源 {}", list.len() + 1)
        } else {
            name.trim().to_string()
        };
        list.push(json!({
            "id": format!("custom-{}", list.len() + 1),
            "name": n,
            "api_url": u,
            "official": false,
        }));
        match ctx
            .core
            .danmaku_set_danmaku_config(json!({ "sources": list }))
        {
            Ok(_) => {
                ctx.toast("已添加弹幕源", false);
                load(&ctx, &ctx.app_version);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn remove_danmaku_source(ctx: &AppCtx, id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let list: Vec<Value> = ctx
            .core
            .danmaku_get_danmaku_config(json!({}))
            .ok()
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default()
            .into_iter()
            .filter(|s| str_field(s, "id") != id)
            .collect();
        match ctx
            .core
            .danmaku_set_danmaku_config(json!({ "sources": list }))
        {
            Ok(_) => {
                ctx.toast("已移除弹幕源", false);
                load(&ctx, &ctx.app_version);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn save_danmaku_blockwords(ctx: &AppCtx, raw: String) {
    let words: Vec<String> = raw
        .split([',', '，', '\n'])
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect();
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .danmaku_set_blockwords(json!({ "words": words }))
    {
        Ok(_) => ctx.toast("弹幕屏蔽词已生效", false),
        Err(e) => ctx.toast(e.advice(), true),
    });
}

/// 导入弹弹Play 导出的 XML 屏蔽列表（合并去重并持久化）
pub fn import_danmaku_blocklist(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(path) = win_chrome::pick_file("选择弹弹Play 屏蔽词 XML 文件", "XML 文件", "*.xml") else {
            return;
        };
        let xml = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                ctx.toast(format!("读取屏蔽词文件失败：{e}"), true);
                return;
            }
        };
        match ctx.core.danmaku_import_blocklist(json!({ "xml": xml })) {
            Ok(res) => {
                let added_w = res
                    .get("text_words")
                    .and_then(Value::as_array)
                    .map(|a| a.len())
                    .unwrap_or(0);
                let added_u = res
                    .get("user_ids")
                    .and_then(Value::as_array)
                    .map(|a| a.len())
                    .unwrap_or(0);
                let total_w = res.get("total_words").and_then(Value::as_u64).unwrap_or(0);
                ctx.toast(
                    format!("导入成功：解析 {added_w} 个屏蔽词、{added_u} 个用户（现共 {total_w} 条）"),
                    false,
                );
                load(&ctx, &ctx.app_version);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn clear_danmaku_cache(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.danmaku_cache_clear(json!({})) {
        Ok(_) => {
            ctx.toast("弹幕缓存已清空", false);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_danmaku_cache_size("0 KB".into());
                }
            });
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

fn normalize_line_key(u: &str) -> String {
    u.trim().trim_end_matches('/').to_lowercase()
}

fn extract_host(raw_url: &str) -> String {
    let trimmed = raw_url.trim();
    let no_scheme = trimmed
        .strip_prefix("https://")
        .or_else(|| trimmed.strip_prefix("http://"))
        .unwrap_or(trimmed);
    let authority = no_scheme.split('/').next().unwrap_or("");
    let no_userinfo = authority.rsplit('@').next().unwrap_or(authority);
    if no_userinfo.starts_with('[') {
        no_userinfo
            .split(']')
            .next()
            .unwrap_or("")
            .trim_start_matches('[')
            .to_string()
    } else {
        no_userinfo.split(':').next().unwrap_or("").to_string()
    }
}

// ── 5-8. 网络(按线路粒度的 CF 优选 / 多线程预取 / 详情预加载 / 代理) ──────
pub fn refresh_network_settings(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        // 多线程预取：按「服务器名：线路名」列出全部线路，默认不开启，按需单条选择
        let pf = ctx
            .core
            .prefs_get_prefetch_settings(json!({}))
            .unwrap_or(Value::Null);
        let pf_threads = pf.get("threads").and_then(Value::as_i64).unwrap_or(3) as i32;
        let pf_cache_mb = (pf
            .get("cache_bytes")
            .and_then(Value::as_i64)
            .unwrap_or(536_870_912)
            / 1_048_576) as i32;
        let enabled_lines: HashSet<String> = pf
            .get("lines")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .map(normalize_line_key)
                    .collect()
            })
            .unwrap_or_default();

        // CF 反代活跃映射表（normalized line_url -> pinned_ip）
        let cf_arr = ctx
            .core
            .prefs_cf_proxy_status(json!({}))
            .ok()
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default();
        let mut cf_pinned: HashMap<String, String> = HashMap::new();
        for item in &cf_arr {
            let lu = normalize_line_key(&str_field(item, "line_url"));
            let ip = str_field(item, "ip");
            if !lu.is_empty() && !ip.is_empty() {
                cf_pinned.insert(lu, ip);
            }
        }

        // 读取全量线路（格式：服务器名：线路名）
        let mut all_lines_raw: Vec<(String, String, String, bool, bool)> = Vec::new();
        if let Some(arr) = pf.get("all_lines").and_then(Value::as_array) {
            for l in arr {
                let server = str_field(l, "server");
                let line_url = str_field(l, "line_url");
                let display = str_field(l, "display_name");
                let active = l.get("active").and_then(Value::as_bool).unwrap_or(false);
                let enabled = l
                    .get("enabled")
                    .and_then(Value::as_bool)
                    .unwrap_or_else(|| enabled_lines.contains(&normalize_line_key(&line_url)));
                if !line_url.is_empty() {
                    all_lines_raw.push((server, line_url, display, enabled, active));
                }
            }
        }

        let enabled_count = all_lines_raw.iter().filter(|x| x.3).count();
        let default_cf_line = all_lines_raw
            .iter()
            .find(|x| x.4)
            .or_else(|| all_lines_raw.first())
            .map(|x| x.1.clone())
            .unwrap_or_default();

        let cf_status = if cf_pinned.is_empty() {
            "未启用优选反代 · 请在上方选择线路后测速并一键启用".to_string()
        } else {
            format!("已为 {} 条线路启用 CF 优选反代", cf_pinned.len())
        };

        // 详情预加载
        let pl = ctx
            .core
            .prefs_get_preload_settings(json!({}))
            .unwrap_or(Value::Null);
        let pl_enabled = pl.get("enabled").and_then(Value::as_bool).unwrap_or(true);
        let pl_head_mb = pl.get("head_mb").and_then(Value::as_i64).unwrap_or(8) as i32;

        // 代理
        let px = ctx.core.prefs_get_proxy(json!({})).unwrap_or(Value::Null);
        let px_type = {
            let t = str_field(&px, "type");
            if t.is_empty() { "none".into() } else { t }
        };
        let px_host = str_field(&px, "host");
        let px_port = px
            .get("port")
            .and_then(Value::as_i64)
            .filter(|p| *p > 0)
            .map(|p| p.to_string())
            .unwrap_or_default();
        let px_user = str_field(&px, "username");
        let px_pass = str_field(&px, "password");

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_prefetch_threads(pf_threads);
                ui.set_pref_prefetch_cache_mb(pf_cache_mb);

                let pf_rows: Vec<NetworkLineRow> = all_lines_raw
                    .iter()
                    .map(|(server, line_url, display, enabled, active)| NetworkLineRow {
                        server: SharedString::from(server.as_str()),
                        line_url: SharedString::from(line_url.as_str()),
                        display_name: SharedString::from(display.as_str()),
                        enabled: *enabled,
                        active: *active,
                        pinned_ip: SharedString::default(),
                    })
                    .collect();
                let cf_rows: Vec<NetworkLineRow> = all_lines_raw
                    .iter()
                    .map(|(server, line_url, display, _, active)| {
                        let pin = cf_pinned
                            .get(&normalize_line_key(line_url))
                            .cloned()
                            .unwrap_or_default();
                        NetworkLineRow {
                            server: SharedString::from(server.as_str()),
                            line_url: SharedString::from(line_url.as_str()),
                            display_name: SharedString::from(display.as_str()),
                            enabled: !pin.is_empty(),
                            active: *active,
                            pinned_ip: SharedString::from(pin),
                        }
                    })
                    .collect();

                ui.set_pref_prefetch_lines(ModelRc::from(Rc::new(VecModel::from(pf_rows))));
                ui.set_pref_cf_lines(ModelRc::from(Rc::new(VecModel::from(cf_rows))));
                let cur_sel = ui.get_pref_cf_selected_line().to_string();
                let sel_exists = !cur_sel.is_empty()
                    && all_lines_raw
                        .iter()
                        .any(|x| normalize_line_key(&x.1) == normalize_line_key(&cur_sel));
                if !sel_exists && !default_cf_line.is_empty() {
                    ui.set_pref_cf_selected_line(default_cf_line.into());
                }

                ui.set_pref_prefetch_summary(
                    format!("已对 {enabled_count} 条线路启用多线程预取").into(),
                );
                ui.set_pref_preload_enabled(pl_enabled);
                ui.set_pref_preload_head_mb(pl_head_mb);
                ui.set_pref_proxy_type(px_type.into());
                ui.set_pref_proxy_host(px_host.into());
                ui.set_pref_proxy_port(px_port.into());
                ui.set_pref_proxy_user(px_user.into());
                ui.set_pref_proxy_pass(px_pass.into());
                ui.set_pref_cf_status(cf_status.into());
            }
        });
    });
}

pub fn run_cf_speed_test(ctx: &AppCtx, line_url: String) {
    let target_line = line_url.trim().to_string();
    let validate_host = extract_host(&target_line);
    let ui_weak = ctx.ui.clone();
    let status_msg = if validate_host.is_empty() {
        "正在三阶段直连测速 Cloudflare 节点（真实 TLS 握手 + 吞吐压测）...".to_string()
    } else {
        format!("正在针对 {validate_host} 三阶段直连优选测速（绕过代理）...")
    };
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_cf_testing(true);
            ui.set_pref_cf_status(status_msg.into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut req = serde_json::Map::new();
        req.insert("top_n".into(), json!(8));
        if !validate_host.is_empty() {
            req.insert("validate_host".into(), json!(validate_host));
        }
        match ctx.core.prefs_cf_speed_test(Value::Object(req)) {
            Ok(v) => {
                // 核心层返回 { "results": [...], "configured": bool }，同时兼容直接数组
                let arr = v
                    .get("results")
                    .and_then(Value::as_array)
                    .or_else(|| v.as_array());
                let rows: Vec<CfSpeedResultRow> = arr
                    .map(|items| {
                        items
                            .iter()
                            .take(12)
                            .map(|r| {
                                let ip = str_field(r, "ip");
                                let colo = str_field(r, "colo");
                                let ms = r.get("latency_ms").and_then(Value::as_i64).unwrap_or(0) as i32;
                                let kbps = r.get("download_kbps").and_then(Value::as_f64).unwrap_or(0.0);
                                let speed_text = if kbps > 0.0 {
                                    let mbps = kbps / 1024.0;
                                    if mbps >= 1.0 {
                                        format!("{mbps:.2} MB/s")
                                    } else {
                                        format!("{kbps:.0} KB/s")
                                    }
                                } else {
                                    format!("{ms} ms")
                                };
                                CfSpeedResultRow {
                                    ip: SharedString::from(ip),
                                    colo: SharedString::from(colo),
                                    latency_ms: ms,
                                    speed_text: SharedString::from(speed_text),
                                    active: false,
                                }
                            })
                            .collect()
                    })
                    .unwrap_or_default();
                let cnt = rows.len();
                let best_hint = rows
                    .first()
                    .map(|r| format!("最优 {}（{} · {}ms）", r.ip, r.speed_text, r.latency_ms))
                    .unwrap_or_else(|| "未找到可用节点，请检查网络或尝试关闭代理后重试".to_string());
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_cf_testing(false);
                        ui.set_pref_cf_results(ModelRc::from(Rc::new(VecModel::from(rows))));
                        ui.set_pref_cf_status(
                            format!("测速完成（{cnt} 个节点）：{best_hint}").into(),
                        );
                    }
                });
            }
            Err(e) => {
                let msg = e.advice();
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_cf_testing(false);
                        ui.set_pref_cf_status(msg.into());
                    }
                });
            }
        }
    });
}

pub fn enable_cf_ip(ctx: &AppCtx, line_url: String, ip: String) {
    let target = line_url.trim().to_string();
    if target.is_empty() {
        ctx.toast("请先在上方选择要加速的目标线路", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.prefs_cf_proxy_enable(json!({
        "line_url": target,
        "ip": ip,
    })) {
        Ok(res) => {
            let local_url = str_field(&res, "local_url");
            ctx.toast(
                if local_url.is_empty() {
                    format!("已为所选线路启用优选 IP {ip}")
                } else {
                    format!("已启用优选 IP {ip}（反代出口 {local_url}）")
                },
                false,
            );
            // 关键：立即刷新 Rust Session，使后续 Emby API/封面/起播马上切到 127.0.0.1 反代口
            servers::refresh_accounts_silent(&ctx);
            refresh_network_settings(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn disable_cf_proxy(ctx: &AppCtx, line_url: String) {
    let target = line_url.trim().to_string();
    if target.is_empty() {
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .prefs_cf_proxy_disable(json!({ "line_url": target }))
    {
        Ok(_) => {
            ctx.toast("已停用该线路的 CF 优选反代", false);
            servers::refresh_accounts_silent(&ctx);
            refresh_network_settings(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn save_prefetch(ctx: &AppCtx, threads: i32, cache_mb: i32) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let pf = ctx
            .core
            .prefs_get_prefetch_settings(json!({}))
            .unwrap_or(Value::Null);
        let lines: Vec<String> = pf
            .get("lines")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .map(ToString::to_string)
                    .collect()
            })
            .unwrap_or_default();
        let cache_bytes = (cache_mb as i64) * 1_048_576;
        match ctx.core.prefs_set_prefetch_settings(json!({
            "settings": {
                "lines": lines,
                "threads": threads,
                "cache_bytes": cache_bytes,
            }
        })) {
            Ok(_) => {
                ctx.toast("多线程预取参数已生效", false);
                refresh_network_settings(&ctx);
            }
            Err(e) => {
                ctx.toast(e.advice(), true);
                refresh_network_settings(&ctx);
            }
        }
    });
}

pub fn toggle_prefetch_line(ctx: &AppCtx, line_url: String, enabled: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let pf = ctx
            .core
            .prefs_get_prefetch_settings(json!({}))
            .unwrap_or(Value::Null);
        let threads = pf.get("threads").and_then(Value::as_i64).unwrap_or(3) as i32;
        let cache_bytes = pf
            .get("cache_bytes")
            .and_then(Value::as_i64)
            .unwrap_or(536_870_912);
        let target_norm = normalize_line_key(&line_url);
        let mut lines: Vec<String> = pf
            .get("lines")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .map(ToString::to_string)
                    .collect()
            })
            .unwrap_or_default();
        lines.retain(|l| normalize_line_key(l) != target_norm);
        if enabled {
            lines.push(line_url.trim().trim_end_matches('/').to_string());
        }
        match ctx.core.prefs_set_prefetch_settings(json!({
            "settings": {
                "lines": lines,
                "threads": threads,
                "cache_bytes": cache_bytes,
            }
        })) {
            Ok(_) => {
                ctx.toast(
                    if enabled {
                        "已为该线路开启多线程预取"
                    } else {
                        "已为该线路关闭多线程预取"
                    },
                    false,
                );
                refresh_network_settings(&ctx);
            }
            Err(e) => {
                ctx.toast(e.advice(), true);
                refresh_network_settings(&ctx);
            }
        }
    });
}

pub fn save_preload(ctx: &AppCtx, enabled: bool, head_mb: i32) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.prefs_set_preload_settings(json!({
        "settings": {
            "enabled": enabled,
            "head_mb": head_mb,
        }
    })) {
        Ok(_) => {
            ctx.toast("详情预加载设置已生效", false);
            refresh_network_settings(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_network_settings(&ctx);
        }
    });
}

pub fn save_proxy(ctx: &AppCtx, ptype: String, host: String, port_str: String, user: String, pass: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let port: i64 = port_str.trim().parse().unwrap_or(0);
        match ctx.core.prefs_set_proxy(json!({
            "config": {
                "type": ptype,
                "host": host.trim(),
                "port": port,
                "username": user.trim(),
                "password": pass,
            }
        })) {
            Ok(_) => {
                ctx.toast("代理设置已即时生效", false);
                refresh_network_settings(&ctx);
            }
            Err(e) => {
                ctx.toast(e.advice(), true);
                refresh_network_settings(&ctx);
            }
        }
    });
}

// ── 9. 同步记录 · 跨服回传 · Trakt & Bangumi · 观看历史 · WebDAV 云同步 ──
const TICKS_PER_SEC: f64 = 10_000_000.0;
const RESTORE_SCAN_PAGE_LIMIT: i64 = 15;
const TRAKT_MAX_TRANSIENT_ERRORS: u32 = 6;

static TRAKT_POLL_GEN: AtomicU64 = AtomicU64::new(0);
static RESTORE_CANDIDATE_RAW: LazyLock<Mutex<Vec<Value>>> =
    LazyLock::new(|| Mutex::new(Vec::new()));
static PENDING_BACKUP_IMPORT: LazyLock<Mutex<Option<PendingImportSource>>> =
    LazyLock::new(|| Mutex::new(None));
static WEBDAV_PRESERVED_SCOPES: LazyLock<Mutex<HashMap<String, bool>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

#[derive(Clone, Debug)]
enum PendingImportSource {
    Path(String),
    Content(String),
}

#[derive(Clone, Debug, PartialEq)]
struct WritebackStatusDto {
    enabled: bool,
    pending: i32,
    running: i32,
    succeeded_recent: i32,
    failed_recent: i32,
    last_error: String,
    items: Vec<WritebackTaskDto>,
}

#[derive(Clone, Debug, PartialEq)]
struct WritebackTaskDto {
    task_id: String,
    title: String,
    target_server: String,
    state: String,
    state_label: String,
    progress_text: String,
    attempts: i32,
    last_error: String,
}

#[derive(Clone, Debug, PartialEq)]
struct RestoreCandidateDto {
    index: i32,
    record_id: String,
    source_title: String,
    matched_title: String,
    confidence: String,
    confidence_label: String,
    reason: String,
    progress_text: String,
    raw: Value,
}

#[derive(Clone, Debug, PartialEq)]
struct RestoreReportDto {
    scanned: i32,
    total_records: i32,
    offset: i32,
    next_offset: i32,
    truncated: bool,
    auto_restored: i32,
    updated_records: i32,
    errors: Vec<String>,
    prompt_candidates: Vec<RestoreCandidateDto>,
}

#[derive(Clone, Debug, PartialEq)]
struct BackupPreviewDto {
    from: String,
    export_time: i64,
    accounts: i32,
    has_accounts: bool,
    account_names: Vec<String>,
    has_prefs: bool,
    has_danmaku: bool,
    has_proxy: bool,
    has_sync_accounts: bool,
    has_companion: bool,
    has_theme: bool,
    warnings: Vec<String>,
}

#[derive(Clone, Debug, PartialEq)]
struct WebdavConfigDto {
    enabled: bool,
    endpoint: String,
    username: String,
    has_password: bool,
    has_passphrase: bool,
    etag_supported: bool,
    state: String,
    last_sync_at: String,
    last_error: String,
    pending_plugins: String,
    scope_accounts: bool,
    scope_prefs: bool,
    scope_history: bool,
    scope_favorites: bool,
    scope_hidden_resume: bool,
    scope_credentials: bool,
    extra_scopes: HashMap<String, bool>,
    initial_summary: String,
}

fn format_local_filename_timestamp() -> String {
    #[cfg(windows)]
    unsafe {
        use windows::Win32::System::SystemInformation::GetLocalTime;
        let st = GetLocalTime();
        return format!(
            "{:04}{:02}{:02}-{:02}{:02}{:02}",
            st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond
        );
    }
    #[cfg(not(windows))]
    {
        let secs = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        format!("{secs}")
    }
}

/// 将 epoch 秒或毫秒格式化为可读日期时间（UTC+0 / 简易 Gregorian 转换，无需引入 chrono）
fn format_epoch_ts(raw: i64) -> String {
    if raw <= 0 {
        return String::new();
    }
    let secs = if raw >= 100_000_000_000 { raw / 1000 } else { raw };
    let secs = secs.saturating_add(8 * 3600); // 本地展示统一按东八区（UTC+8）近似偏移，避免错位一天
    let days = secs.div_euclid(86_400);
    let rem = secs.rem_euclid(86_400);
    let hour = rem / 3600;
    let min = (rem % 3600) / 60;
    // Civil date from days since 1970-01-01 (Howard Hinnant algorithm)
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!("{y:04}-{m:02}-{d:02} {hour:02}:{min:02}")
}

fn format_duration_ticks(ticks: i64) -> String {
    if ticks <= 0 {
        return String::new();
    }
    let total_secs = (ticks as f64 / TICKS_PER_SEC).round() as i64;
    let h = total_secs / 3600;
    let m = (total_secs % 3600) / 60;
    let s = total_secs % 60;
    if h > 0 {
        format!("{h}:{m:02}:{s:02}")
    } else {
        format!("{m:02}:{s:02}")
    }
}

fn format_progress_text(played: bool, pos_ticks: i64, runtime_ticks: Option<i64>) -> String {
    if played {
        return "已看完".into();
    }
    if let Some(dur) = runtime_ticks
        && dur > 0
        && pos_ticks > 0
    {
        let pct = ((pos_ticks as f64 / dur as f64) * 100.0).clamp(0.0, 100.0);
        return format!("{pct:.0}%");
    }
    if pos_ticks > 0 {
        return format!("已看 {}", format_duration_ticks(pos_ticks));
    }
    "已记录".into()
}

fn parse_cross_server_resume(v: &Value) -> bool {
    v.as_bool()
        .or_else(|| v.get("enabled").and_then(Value::as_bool))
        .unwrap_or(false)
}

fn parse_writeback_settings(wb: &Value) -> (bool, String, bool) {
    let enabled = wb.get("enabled").and_then(Value::as_bool).unwrap_or(false);
    let range = {
        let r = str_field(wb, "range");
        if r.is_empty() { "all".into() } else { r }
    };
    let include_progress = wb
        .get("include_progress")
        .and_then(Value::as_bool)
        .unwrap_or(true);
    (enabled, range, include_progress)
}

fn parse_sync_account(v: &Value) -> (bool, String, bool) {
    let connected = v.get("connected").and_then(Value::as_bool).unwrap_or(false);
    let needs_reauth = v.get("needs_reauth").and_then(Value::as_bool).unwrap_or(false);
    let username = str_field(v, "username");
    let display = if !username.is_empty() {
        username
    } else {
        str_field(v, "user_id")
    };
    (connected, display, needs_reauth)
}

fn server_from_scope(scope_key: &str) -> &str {
    scope_key
        .rsplit_once(':')
        .map(|(srv, _)| srv)
        .unwrap_or(scope_key)
}

fn parse_watch_history_row(r: &Value) -> WatchHistoryRow {
    let record_id = str_field(r, "record_id");
    let item_id = str_field(r, "last_emby_item_id");
    let raw_title = str_field(r, "title");
    let series = str_field(r, "series_title");
    let title = if series.is_empty() {
        if raw_title.is_empty() {
            "未知影片".into()
        } else {
            raw_title
        }
    } else if raw_title.is_empty() {
        series
    } else {
        format!("{series} · {raw_title}")
    };

    let media_kind = str_field(r, "media_kind");
    let kind_label = match media_kind.as_str() {
        "movie" => "电影",
        "episode" => "剧集",
        other => other,
    };
    let s_no = r.get("season_number").and_then(Value::as_i64);
    let e_no = r.get("episode_number").and_then(Value::as_i64);
    let subtitle = match (s_no, e_no) {
        (Some(s), Some(e)) if !kind_label.is_empty() => format!("{kind_label} S{s:02}E{e:02}"),
        (Some(s), Some(e)) => format!("S{s:02}E{e:02}"),
        _ => kind_label.into(),
    };

    let removed = r.get("removed").and_then(Value::as_bool).unwrap_or(false);
    let raw_srv = str_field(r, "server_name");
    let scope_key = str_field(r, "scope_key");
    let server_name = if !raw_srv.is_empty() {
        if removed && !raw_srv.contains("已移除") {
            format!("{raw_srv}（已移除）")
        } else {
            raw_srv
        }
    } else if removed {
        "已移除服务器".into()
    } else {
        server_from_scope(&scope_key).to_string()
    };

    let played = r.get("played").and_then(Value::as_bool).unwrap_or(false);
    let pos_ticks = r.get("last_position_ticks").and_then(Value::as_i64).unwrap_or(0);
    let runtime_ticks = r.get("run_time_ticks").and_then(Value::as_i64);
    let progress_text = format_progress_text(played, pos_ticks, runtime_ticks);

    let watched_at = r
        .get("last_played_at")
        .and_then(Value::as_i64)
        .map(format_epoch_ts)
        .unwrap_or_default();

    WatchHistoryRow {
        id: SharedString::from(record_id),
        item_id: SharedString::from(item_id),
        title: SharedString::from(title),
        subtitle: SharedString::from(subtitle),
        server_name: SharedString::from(server_name),
        progress_text: SharedString::from(progress_text),
        watched_at: SharedString::from(watched_at),
    }
}

fn parse_watch_history_list(v: &Value) -> Vec<WatchHistoryRow> {
    v.as_array()
        .map(|arr| arr.iter().take(60).map(parse_watch_history_row).collect())
        .unwrap_or_default()
}

fn writeback_state_label(state: &str) -> &'static str {
    match state {
        "pending" => "待执行",
        "running" => "执行中",
        "succeeded" => "已回传",
        "skipped" => "已跳过",
        "failed" => "失败",
        "cancelled" => "已取消",
        _ => "未知",
    }
}

fn parse_writeback_status(v: &Value) -> WritebackStatusDto {
    let enabled = v.get("enabled").and_then(Value::as_bool).unwrap_or(false);
    let pending = v.get("pending").and_then(Value::as_i64).unwrap_or(0) as i32;
    let running = v.get("running").and_then(Value::as_i64).unwrap_or(0) as i32;
    let succeeded_recent = v.get("succeeded_recent").and_then(Value::as_i64).unwrap_or(0) as i32;
    let failed_recent = v.get("failed_recent").and_then(Value::as_i64).unwrap_or(0) as i32;
    let last_error = str_field(v, "last_error");
    let items = v
        .get("items")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .take(20)
                .map(|it| {
                    let state = str_field(it, "state");
                    let played = it.get("played").and_then(Value::as_bool).unwrap_or(false);
                    let pos = it.get("position_ticks").and_then(Value::as_i64).unwrap_or(0);
                    let rt = it.get("run_time_ticks").and_then(Value::as_i64);
                    WritebackTaskDto {
                        task_id: str_field(it, "task_id"),
                        title: {
                            let t = str_field(it, "title");
                            if t.is_empty() { "未命名条目".into() } else { t }
                        },
                        target_server: str_field(it, "target_server"),
                        state_label: writeback_state_label(&state).into(),
                        state,
                        progress_text: format_progress_text(played, pos, rt),
                        attempts: it.get("attempts").and_then(Value::as_i64).unwrap_or(0) as i32,
                        last_error: str_field(it, "last_error"),
                    }
                })
                .collect()
        })
        .unwrap_or_default();
    WritebackStatusDto {
        enabled,
        pending,
        running,
        succeeded_recent,
        failed_recent,
        last_error,
        items,
    }
}

fn confidence_label(conf: &str) -> &'static str {
    match conf {
        "strong" => "强匹配",
        "possible" => "可能匹配",
        "weak" => "弱匹配",
        _ => "未匹配",
    }
}

fn parse_restore_report(v: &Value) -> RestoreReportDto {
    let scanned = v.get("scanned").and_then(Value::as_i64).unwrap_or(0) as i32;
    let total_records = v.get("total_records").and_then(Value::as_i64).unwrap_or(0) as i32;
    let offset = v.get("offset").and_then(Value::as_i64).unwrap_or(0) as i32;
    let next_offset = v
        .get("next_offset")
        .and_then(Value::as_i64)
        .unwrap_or((offset + scanned) as i64) as i32;
    let truncated = v.get("truncated").and_then(Value::as_bool).unwrap_or(false);
    let auto_restored = v.get("auto_restored").and_then(Value::as_i64).unwrap_or(0) as i32;
    let updated_records = v.get("updated_records").and_then(Value::as_i64).unwrap_or(0) as i32;
    let errors = v
        .get("errors")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(|s| s.to_string())
                .collect()
        })
        .unwrap_or_default();

    let prompt_candidates = v
        .get("prompt_candidates")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .enumerate()
                .map(|(idx, c)| {
                    let rec = c.get("record").unwrap_or(&Value::Null);
                    let item = c.get("matched_item").unwrap_or(&Value::Null);
                    let series = str_field(rec, "series_title");
                    let title = str_field(rec, "title");
                    let source_title = if series.is_empty() {
                        title
                    } else if title.is_empty() {
                        series
                    } else {
                        format!("{series} · {title}")
                    };
                    let item_series = str_field(item, "series_name");
                    let item_name = str_field(item, "name");
                    let matched_title = if item_series.is_empty() {
                        item_name
                    } else if item_name.is_empty() {
                        item_series
                    } else {
                        format!("{item_series} · {item_name}")
                    };
                    let conf = str_field(c, "confidence");
                    let played = rec.get("played").and_then(Value::as_bool).unwrap_or(false);
                    let pos = rec.get("last_position_ticks").and_then(Value::as_i64).unwrap_or(0);
                    let rt = rec.get("run_time_ticks").and_then(Value::as_i64);
                    RestoreCandidateDto {
                        index: idx as i32,
                        record_id: str_field(rec, "record_id"),
                        source_title,
                        matched_title,
                        confidence_label: confidence_label(&conf).into(),
                        confidence: conf,
                        reason: str_field(c, "reason"),
                        progress_text: format_progress_text(played, pos, rt),
                        raw: c.clone(),
                    }
                })
                .collect()
        })
        .unwrap_or_default();

    RestoreReportDto {
        scanned,
        total_records,
        offset,
        next_offset,
        truncated,
        auto_restored,
        updated_records,
        errors,
        prompt_candidates,
    }
}

fn secret_label(key: &str) -> &str {
    match key {
        "trakt_token" => "Trakt 令牌",
        "ducklog_token" => "Ducklog 令牌",
        "bangumi_token" => "Bangumi 令牌",
        "proxy_credentials" => "代理账密",
        "ai_api_key" => "AI API Key",
        "calendar_unlock_order" => "爱发电订单号",
        "uhd_danmaku_token" => "UHD 弹幕源 Token",
        other => other,
    }
}

fn format_stripped_secrets(items: &[String]) -> String {
    items
        .iter()
        .map(|s| secret_label(s))
        .collect::<Vec<_>>()
        .join("、")
}

fn parse_backup_preview(v: &Value) -> BackupPreviewDto {
    let accounts = v.get("accounts").and_then(Value::as_i64).unwrap_or(0) as i32;
    let has_accounts = v
        .get("has_accounts")
        .and_then(Value::as_bool)
        .unwrap_or(accounts > 0);
    let account_names = v
        .get("account_names")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(|s| s.to_string())
                .collect()
        })
        .unwrap_or_default();
    let warnings = v
        .get("warnings")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(|s| s.to_string())
                .collect()
        })
        .unwrap_or_default();
    BackupPreviewDto {
        from: str_field(v, "from"),
        export_time: v.get("export_time").and_then(Value::as_i64).unwrap_or(0),
        accounts,
        has_accounts,
        account_names,
        has_prefs: v.get("has_prefs").and_then(Value::as_bool).unwrap_or(false),
        has_danmaku: v.get("has_danmaku").and_then(Value::as_bool).unwrap_or(false),
        has_proxy: v.get("has_proxy").and_then(Value::as_bool).unwrap_or(false),
        has_sync_accounts: v
            .get("has_sync_accounts")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        has_companion: v
            .get("has_companion")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        has_theme: v.get("has_theme").and_then(Value::as_bool).unwrap_or(false),
        warnings,
    }
}

fn webdav_state_label(state: &str) -> &'static str {
    match state {
        "disabled" | "" => "未启用",
        "idle" => "空闲",
        "checking" => "检查中",
        "merging" => "合并中",
        "uploading" => "上传中",
        "syncing" => "同步中",
        "needs_initial_choice" => "待选择初始化",
        "error" => "同步出错",
        _ => "状态未知",
    }
}

fn format_webdav_initial_summary(v: &Value) -> String {
    let summary = v.get("summary").or_else(|| v.get("remote_summary")).unwrap_or(v);
    let mut parts = Vec::new();
    if let Some(n) = summary.get("accounts").and_then(Value::as_i64) {
        parts.push(format!("账号 {n} 个"));
    }
    if let Some(n) = summary.get("history_count").or_else(|| summary.get("history")).and_then(Value::as_i64) {
        parts.push(format!("历史 {n} 条"));
    }
    if let Some(n) = summary.get("devices").and_then(Value::as_i64) {
        parts.push(format!("设备 {n} 台"));
    }
    if let Some(ts) = summary.get("prefs_updated_at").or_else(|| summary.get("updated_at_ms")).and_then(Value::as_i64) {
        let fmt = format_epoch_ts(ts);
        if !fmt.is_empty() {
            parts.push(format!("最近更新 {fmt}"));
        }
    }
    if parts.is_empty() {
        "云端已存在同步库，请选择首次接入策略。".into()
    } else {
        format!("云端摘要：{}。请选择首次接入策略。", parts.join(" · "))
    }
}

fn parse_webdav_config(v: &Value) -> WebdavConfigDto {
    let scopes_obj = v.get("scopes").and_then(Value::as_object);
    let get_scope = |k: &str, def: bool| -> bool {
        scopes_obj
            .and_then(|m| m.get(k))
            .and_then(Value::as_bool)
            .unwrap_or(def)
    };
    let mut extra_scopes = HashMap::new();
    if let Some(m) = scopes_obj {
        for (k, val) in m {
            if !matches!(
                k.as_str(),
                "accounts" | "prefs" | "history" | "favorites" | "hidden_resume" | "credentials"
            ) && let Some(b) = val.as_bool()
            {
                extra_scopes.insert(k.clone(), b);
            }
        }
    }
    let enabled = v.get("enabled").and_then(Value::as_bool).unwrap_or(false);
    let raw_state = {
        let s = str_field(v, "state");
        if s.is_empty() {
            str_field(v, "last_state")
        } else {
            s
        }
    };
    let state = if raw_state.is_empty() {
        if enabled { "idle".into() } else { "disabled".into() }
    } else {
        raw_state
    };
    let last_sync_at = v
        .get("last_sync_at")
        .and_then(Value::as_i64)
        .map(format_epoch_ts)
        .unwrap_or_else(|| str_field(v, "last_sync_at"));
    let pending_plugins = v
        .get("pending_plugins")
        .and_then(Value::as_array)
        .map(|arr| {
            let names: Vec<String> = arr
                .iter()
                .filter_map(|p| p.get("name").or_else(|| p.get("id")).and_then(Value::as_str))
                .map(|s| s.to_string())
                .collect();
            if names.is_empty() {
                String::new()
            } else {
                format!("可安装 {} 个插件（{}）", names.len(), names.join("、"))
            }
        })
        .unwrap_or_default();

    let initial_summary = if state == "needs_initial_choice" {
        format_webdav_initial_summary(v)
    } else {
        String::new()
    };

    WebdavConfigDto {
        enabled,
        endpoint: str_field(v, "endpoint"),
        username: str_field(v, "username"),
        has_password: v.get("has_password").and_then(Value::as_bool).unwrap_or(false),
        has_passphrase: v.get("has_passphrase").and_then(Value::as_bool).unwrap_or(false),
        etag_supported: v.get("etag_supported").and_then(Value::as_bool).unwrap_or(true),
        state,
        last_sync_at,
        last_error: str_field(v, "last_error"),
        pending_plugins,
        scope_accounts: get_scope("accounts", false),
        scope_prefs: get_scope("prefs", true),
        scope_history: get_scope("history", true),
        scope_favorites: get_scope("favorites", true),
        scope_hidden_resume: get_scope("hidden_resume", true),
        scope_credentials: get_scope("credentials", false),
        extra_scopes,
        initial_summary,
    }
}

fn is_non_lan_http_url(url: &str) -> bool {
    let lower = url.trim().to_ascii_lowercase();
    let Some(rest) = lower.strip_prefix("http://") else {
        return false;
    };
    let host_port = rest.split('/').next().unwrap_or("");
    let host = if let Some(h) = host_port.strip_prefix('[') {
        h.split(']').next().unwrap_or("")
    } else {
        host_port.split(':').next().unwrap_or("")
    };
    if host == "localhost" || host == "::1" || host.ends_with(".local") {
        return false;
    }
    if let Ok(ip) = host.parse::<std::net::Ipv4Addr>() {
        return !(ip.is_loopback() || ip.is_private() || ip.is_link_local());
    }
    true
}

fn apply_writeback_status_to_ui(ui: &crate::MainWindow, dto: WritebackStatusDto) {
    let summary = format!(
        "待执行 {} · 执行中 {} · 成功 {} · 失败 {}",
        dto.pending, dto.running, dto.succeeded_recent, dto.failed_recent
    );
    let rows: Vec<WritebackTaskRow> = dto
        .items
        .into_iter()
        .map(|it| WritebackTaskRow {
            task_id: SharedString::from(it.task_id),
            title: SharedString::from(it.title),
            target_server: SharedString::from(it.target_server),
            state: SharedString::from(it.state),
            state_label: SharedString::from(it.state_label),
            progress_text: SharedString::from(it.progress_text),
            attempts: it.attempts,
            last_error: SharedString::from(it.last_error),
        })
        .collect();
    ui.set_pref_wb_pending(dto.pending);
    ui.set_pref_wb_running(dto.running);
    ui.set_pref_wb_succeeded(dto.succeeded_recent);
    ui.set_pref_wb_failed(dto.failed_recent);
    ui.set_pref_wb_status_summary(summary.into());
    ui.set_pref_wb_last_error(dto.last_error.into());
    ui.set_pref_wb_tasks(ModelRc::from(Rc::new(VecModel::from(rows))));
}

fn apply_webdav_status_to_ui(ui: &crate::MainWindow, v: &Value, update_inputs: bool) {
    let dto = parse_webdav_config(v);
    if update_inputs {
        if !dto.endpoint.is_empty() {
            ui.set_pref_webdav_endpoint(dto.endpoint.clone().into());
        }
        if !dto.username.is_empty() {
            ui.set_pref_webdav_username(dto.username.clone().into());
        }
        ui.set_pref_webdav_has_password(dto.has_password);
        ui.set_pref_webdav_has_passphrase(dto.has_passphrase);
        ui.set_pref_webdav_scope_accounts(dto.scope_accounts);
        ui.set_pref_webdav_scope_prefs(dto.scope_prefs);
        ui.set_pref_webdav_scope_history(dto.scope_history);
        ui.set_pref_webdav_scope_favorites(dto.scope_favorites);
        ui.set_pref_webdav_scope_hidden_resume(dto.scope_hidden_resume);
        ui.set_pref_webdav_scope_credentials(dto.scope_credentials);
        if let Ok(mut guard) = WEBDAV_PRESERVED_SCOPES.lock() {
            *guard = dto.extra_scopes.clone();
        }
    }
    if v.get("enabled").is_some() {
        ui.set_pref_webdav_enabled(dto.enabled);
    }
    ui.set_pref_webdav_etag_supported(dto.etag_supported);
    ui.set_pref_webdav_state_label(webdav_state_label(&dto.state).into());
    ui.set_pref_webdav_state(dto.state.clone().into());
    if !dto.last_sync_at.is_empty() {
        ui.set_pref_webdav_last_sync_at(dto.last_sync_at.into());
    }
    ui.set_pref_webdav_last_error(dto.last_error.into());
    ui.set_pref_webdav_pending_plugins(dto.pending_plugins.into());
    if dto.state == "needs_initial_choice" {
        let local_empty = ui.get_pref_watch_history().row_count() == 0
            && ui.get_pref_home_servers().row_count() == 0;
        ui.set_pref_webdav_local_empty(local_empty);
        ui.set_pref_webdav_initial_summary(dto.initial_summary.into());
        ui.set_pref_webdav_initial_visible(true);
    }
}

pub fn apply_cloudsync_event(ctx: &AppCtx, data: &Value) {
    let payload = data.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            apply_webdav_status_to_ui(&ui, &payload, false);
        }
    });
}

pub fn refresh_writeback_status(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Ok(v) = ctx.core.call("emby.writebackStatus", json!({})) {
            let dto = parse_writeback_status(&v);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    apply_writeback_status_to_ui(&ui, dto);
                }
            });
        }
    });
}

pub fn retry_writeback(ctx: &AppCtx, task_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let args = if task_id.trim().is_empty() {
            json!({})
        } else {
            json!({ "task_id": task_id.trim() })
        };
        match ctx.core.call("emby.writebackRetry", args) {
            Ok(v) => {
                let n = v.get("retried").and_then(Value::as_i64).unwrap_or(0);
                ctx.toast(format!("已将 {n} 条失败任务重新加入回传队列"), false);
                refresh_writeback_status(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn clear_finished_writeback(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.call("emby.writebackClearFinished", json!({})) {
        Ok(v) => {
            let n = v.get("cleared").and_then(Value::as_i64).unwrap_or(0);
            ctx.toast(format!("已清理 {n} 条已结束的回传记录"), false);
            refresh_writeback_status(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn refresh_webdav(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let cfg_res = ctx.core.call("sync.webdavGetConfig", json!({}));
        let st_res = ctx.core.call("sync.webdavStatus", json!({}));
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                if let Ok(cfg) = cfg_res {
                    apply_webdav_status_to_ui(&ui, &cfg, true);
                }
                if let Ok(st) = st_res {
                    apply_webdav_status_to_ui(&ui, &st, false);
                }
            }
        });
    });
}

#[allow(clippy::too_many_arguments)]
pub fn webdav_save_config(
    ctx: &AppCtx,
    endpoint: String,
    username: String,
    password: String,
    passphrase: String,
    scope_accounts: bool,
    scope_prefs: bool,
    scope_history: bool,
    scope_favorites: bool,
    scope_hidden_resume: bool,
    scope_credentials: bool,
) {
    let ep = endpoint.trim().to_string();
    if ep.is_empty() {
        ctx.toast("请填写 WebDAV 服务地址", true);
        return;
    }
    if is_non_lan_http_url(&ep) {
        ctx.toast("警告：非局域网建议使用 HTTPS，避免明文传输账号与请求头", true);
    }
    let mut scopes = serde_json::Map::new();
    if let Ok(extra) = WEBDAV_PRESERVED_SCOPES.lock() {
        for (k, v) in extra.iter() {
            scopes.insert(k.clone(), Value::Bool(*v));
        }
    }
    scopes.insert("accounts".into(), Value::Bool(scope_accounts));
    scopes.insert("prefs".into(), Value::Bool(scope_prefs));
    scopes.insert("history".into(), Value::Bool(scope_history));
    scopes.insert("favorites".into(), Value::Bool(scope_favorites));
    scopes.insert("hidden_resume".into(), Value::Bool(scope_hidden_resume));
    scopes.insert("credentials".into(), Value::Bool(scope_credentials));

    let mut payload = json!({
        "enabled": true,
        "endpoint": ep,
        "username": username.trim(),
        "scopes": Value::Object(scopes),
    });
    if !password.is_empty() {
        payload["password"] = Value::String(password);
    }
    if !passphrase.is_empty() {
        payload["passphrase"] = Value::String(passphrase);
    }

    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.call("sync.webdavSetConfig", payload) {
        Ok(v) => {
            ctx.toast("WebDAV 云同步配置已保存", false);
            apply_cloudsync_event(&ctx, &v);
            refresh_webdav(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn webdav_test_connection(ctx: &AppCtx, endpoint: String, username: String, password: String) {
    let ep = endpoint.trim().to_string();
    if ep.is_empty() {
        ctx.toast("请先填写 WebDAV 服务地址", true);
        return;
    }
    if is_non_lan_http_url(&ep) {
        ctx.toast("警告：非局域网建议使用 HTTPS 连接 WebDAV", true);
    }
    let mut payload = json!({
        "endpoint": ep,
        "username": username.trim(),
    });
    if !password.is_empty() {
        payload["password"] = Value::String(password);
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.call("sync.webdavTest", payload) {
        Ok(v) => {
            let has_manifest = v
                .get("manifest_exists")
                .or_else(|| v.get("exists"))
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let etag_ok = v.get("etag_supported").and_then(Value::as_bool).unwrap_or(true);
            let state = str_field(&v, "state");
            let hint = if has_manifest {
                format!(
                    "连接成功：检测到已有云端同步库（ETag 乐观锁：{}）",
                    if etag_ok { "支持" } else { "不支持，将降级校验" }
                )
            } else {
                format!(
                    "连接成功：目录可读写，尚未初始化同步库（ETag：{}）",
                    if etag_ok { "支持" } else { "不支持，将降级校验" }
                )
            };
            ctx.toast(&hint, false);
            let summary = if has_manifest || state == "needs_initial_choice" {
                Some(format_webdav_initial_summary(&v))
            } else {
                None
            };
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_webdav_test_hint(hint.into());
                    ui.set_pref_webdav_etag_supported(etag_ok);
                    if let Some(s) = summary
                        && state == "needs_initial_choice"
                    {
                        let local_empty = ui.get_pref_watch_history().row_count() == 0
                            && ui.get_pref_home_servers().row_count() == 0;
                        ui.set_pref_webdav_local_empty(local_empty);
                        ui.set_pref_webdav_initial_summary(s.into());
                        ui.set_pref_webdav_initial_visible(true);
                    }
                }
            });
        }
        Err(e) => {
            let msg = e.advice();
            ctx.toast(&msg, true);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_webdav_test_hint(format!("连接测试失败：{msg}").into());
                }
            });
        }
    });
}

pub fn webdav_sync_now(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.call("sync.webdavSyncNow", json!({})) {
        Ok(v) => {
            let st = str_field(&v, "state");
            if st == "needs_initial_choice" {
                ctx.toast("检测到云端已有同步库，请选择首次同步策略", false);
            } else if st == "error" {
                let err = str_field(&v, "last_error");
                ctx.toast(if err.is_empty() { "同步失败" } else { &err }, true);
            } else {
                ctx.toast("WebDAV 同步完成", false);
            }
            apply_cloudsync_event(&ctx, &v);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn webdav_disable(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.call("sync.webdavDisable", json!({})) {
        Ok(_) => {
            ctx.toast("已断开 WebDAV 云同步（保留本地与云端数据）", false);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_webdav_enabled(false);
                    ui.set_pref_webdav_state("disabled".into());
                    ui.set_pref_webdav_state_label("未启用".into());
                    ui.set_pref_webdav_initial_visible(false);
                }
            });
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn webdav_resolve_initial(ctx: &AppCtx, mode: String) {
    let mode_norm = match mode.as_str() {
        "merge" | "pull_overwrite" | "push_overwrite" => mode,
        _ => {
            ctx.toast("未知的初始化同步策略", true);
            return;
        }
    };
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .call("sync.webdavResolveInitial", json!({ "mode": mode_norm }))
    {
        Ok(v) => {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_webdav_initial_visible(false);
                }
            });
            apply_cloudsync_event(&ctx, &v);
            ctx.toast("首次同步策略已执行", false);
            refresh_sync_and_history(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn webdav_dismiss_initial(ctx: &AppCtx) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_webdav_initial_visible(false);
        }
    });
}

pub fn refresh_sync_and_history(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let cross_resume = ctx
            .core
            .account_get_cross_server_resume(json!({}))
            .ok()
            .map(|v| parse_cross_server_resume(&v))
            .unwrap_or(false);

        let wb = ctx
            .core
            .prefs_get_writeback_settings(json!({}))
            .unwrap_or(Value::Null);
        let (wb_en, wb_range, wb_prog) = parse_writeback_settings(&wb);

        let wb_status = ctx
            .core
            .call("emby.writebackStatus", json!({}))
            .ok()
            .map(|v| parse_writeback_status(&v));

        let (trakt_connected, trakt_user, trakt_needs_reauth) = ctx
            .core
            .sync_trakt_account(json!({}))
            .ok()
            .map(|v| parse_sync_account(&v))
            .unwrap_or((false, String::new(), false));
        let (ducklog_connected, ducklog_user, ducklog_needs_reauth) = ctx
            .core
            .sync_ducklog_account(json!({}))
            .ok()
            .map(|v| parse_sync_account(&v))
            .unwrap_or((false, String::new(), false));
        let (bgm_connected, bgm_user, bgm_needs_reauth) = ctx
            .core
            .sync_bangumi_account(json!({}))
            .ok()
            .map(|v| parse_sync_account(&v))
            .unwrap_or((false, String::new(), false));

        let history: Vec<WatchHistoryRow> = ctx
            .core
            .emby_watch_history_list(json!({ "current_only": false }))
            .ok()
            .map(|v| parse_watch_history_list(&v))
            .unwrap_or_default();

        let webdav_cfg = ctx.core.call("sync.webdavGetConfig", json!({})).ok();
        let webdav_st = ctx.core.call("sync.webdavStatus", json!({})).ok();

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_cross_server_resume(cross_resume);
                ui.set_pref_writeback_enabled(wb_en);
                ui.set_pref_writeback_range(wb_range.into());
                ui.set_pref_writeback_progress(wb_prog);
                if let Some(st) = wb_status {
                    apply_writeback_status_to_ui(&ui, st);
                }
                ui.set_pref_trakt_connected(trakt_connected);
                ui.set_pref_trakt_needs_reauth(trakt_needs_reauth);
                ui.set_pref_trakt_user(trakt_user.into());
                ui.set_pref_ducklog_connected(ducklog_connected);
                ui.set_pref_ducklog_needs_reauth(ducklog_needs_reauth);
                ui.set_pref_ducklog_user(ducklog_user.into());
                ui.set_pref_bangumi_connected(bgm_connected);
                ui.set_pref_bangumi_needs_reauth(bgm_needs_reauth);
                ui.set_pref_bangumi_user(bgm_user.into());
                ui.set_pref_watch_history(ModelRc::from(Rc::new(VecModel::from(history))));
                if let Some(cfg) = webdav_cfg {
                    apply_webdav_status_to_ui(&ui, &cfg, true);
                }
                if let Some(st) = webdav_st {
                    apply_webdav_status_to_ui(&ui, &st, false);
                }
            }
        });
    });
}

pub fn set_cross_server_resume(ctx: &AppCtx, enabled: bool) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_cross_server_resume(enabled);
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Err(e) = ctx
            .core
            .account_set_cross_server_resume(json!({ "enabled": enabled }))
        {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn save_writeback(ctx: &AppCtx, enabled: bool, range: String, include_progress: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.prefs_set_writeback_settings(json!({
        "settings": {
            "enabled": enabled,
            "range": range,
            "include_progress": include_progress,
        }
    })) {
        Ok(_) => {
            ctx.toast("跨服进度回传设置已更新", false);
            refresh_sync_and_history(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_sync_and_history(&ctx);
        }
    });
}

fn clear_trakt_hint(ctx: &AppCtx) {
    let ui_w = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_w.upgrade() {
            ui.set_pref_trakt_code_hint("".into());
            ui.set_pref_trakt_auth_pending(false);
        }
    });
}

pub fn cancel_trakt_auth(ctx: &AppCtx) {
    TRAKT_POLL_GEN.fetch_add(1, Ordering::SeqCst);
    clear_trakt_hint(ctx);
    ctx.toast("已取消 Trakt 授权等待", false);
}

pub fn start_trakt_auth(ctx: &AppCtx) {
    let my_gen = TRAKT_POLL_GEN.fetch_add(1, Ordering::SeqCst) + 1;
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.sync_trakt_device_code(json!({})) {
        Ok(v) => {
            if TRAKT_POLL_GEN.load(Ordering::SeqCst) != my_gen {
                return;
            }
            let user_code = str_field(&v, "user_code");
            let dev_code = str_field(&v, "device_code");
            let url = str_field(&v, "verification_url");
            let mut interval = v
                .get("interval")
                .and_then(Value::as_u64)
                .unwrap_or(5)
                .clamp(3, 30);
            let expires_in = v
                .get("expires_in")
                .and_then(Value::as_u64)
                .unwrap_or(600)
                .clamp(30, 600);
            let deadline = Instant::now() + Duration::from_secs(expires_in);
            if !url.is_empty() {
                win_chrome::open_external(&url);
            }
            let _ = win_chrome::copy_to_clipboard(&user_code);
            let note = format!("已打开授权页并复制设备码 {user_code}，请在浏览器确认授权...");
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_trakt_code_hint(note.into());
                    ui.set_pref_trakt_auth_pending(true);
                }
            });

            let mut consecutive_errors: u32 = 0;
            while Instant::now() < deadline {
                // 500ms 切片休眠，确保取消或重新授权时立刻退出
                let sleep_until = (Instant::now() + Duration::from_secs(interval)).min(deadline);
                while Instant::now() < sleep_until {
                    if TRAKT_POLL_GEN.load(Ordering::SeqCst) != my_gen {
                        return;
                    }
                    let remain = sleep_until.saturating_duration_since(Instant::now());
                    std::thread::sleep(remain.min(Duration::from_millis(500)));
                }
                if TRAKT_POLL_GEN.load(Ordering::SeqCst) != my_gen {
                    return;
                }

                let p = match ctx.core.sync_trakt_poll(json!({ "device_code": dev_code })) {
                    Ok(v) => v,
                    Err(_) => {
                        consecutive_errors += 1;
                        if consecutive_errors >= TRAKT_MAX_TRANSIENT_ERRORS {
                            clear_trakt_hint(&ctx);
                            ctx.toast("Trakt 轮询连续网络失败，请检查网络后重试", true);
                            return;
                        }
                        continue;
                    }
                };
                if TRAKT_POLL_GEN.load(Ordering::SeqCst) != my_gen {
                    return;
                }

                match str_field(&p, "state").as_str() {
                    "authorized" => {
                        clear_trakt_hint(&ctx);
                        ctx.toast("Trakt 账号连接成功", false);
                        refresh_sync_and_history(&ctx);
                        return;
                    }
                    "slowDown" => {
                        consecutive_errors = 0;
                        interval = (interval + 5).min(30);
                    }
                    "pending" => {
                        consecutive_errors = 0;
                    }
                    "expired" | "denied" => {
                        clear_trakt_hint(&ctx);
                        ctx.toast("Trakt 授权已过期或被拒绝", true);
                        return;
                    }
                    "error" => {
                        consecutive_errors += 1;
                        if consecutive_errors >= TRAKT_MAX_TRANSIENT_ERRORS {
                            clear_trakt_hint(&ctx);
                            let err = str_field(&p, "error");
                            ctx.toast(
                                if err.is_empty() {
                                    "Trakt 授权出错，请重试".to_string()
                                } else {
                                    format!("Trakt 授权出错：{err}")
                                },
                                true,
                            );
                            return;
                        }
                    }
                    _ => {}
                }
            }
            if TRAKT_POLL_GEN.load(Ordering::SeqCst) == my_gen {
                clear_trakt_hint(&ctx);
                ctx.toast("Trakt 授权已超时，请重新发起", true);
            }
        }
        Err(e) => {
            if TRAKT_POLL_GEN.load(Ordering::SeqCst) == my_gen {
                clear_trakt_hint(&ctx);
                ctx.toast(e.advice(), true);
            }
        }
    });
}

pub fn logout_trakt(ctx: &AppCtx) {
    TRAKT_POLL_GEN.fetch_add(1, Ordering::SeqCst);
    clear_trakt_hint(ctx);
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.sync_trakt_logout(json!({})) {
        Ok(_) => {
            ctx.toast("已断开 Trakt 连接", false);
            refresh_sync_and_history(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_sync_and_history(&ctx);
        }
    });
}

static DUCKLOG_POLL_GEN: AtomicU64 = AtomicU64::new(0);

fn clear_ducklog_hint(ctx: &AppCtx) {
    let ui_w = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_w.upgrade() {
            ui.set_pref_ducklog_code_hint("".into());
            ui.set_pref_ducklog_user_code("".into());
            ui.set_pref_ducklog_verify_url("".into());
            ui.set_pref_ducklog_auth_pending(false);
        }
    });
}

pub fn copy_ducklog_code(ctx: &AppCtx) {
    if let Some(ui) = ctx.ui.upgrade() {
        let code = ui.get_pref_ducklog_user_code().to_string();
        if !code.is_empty() {
            let _ = win_chrome::copy_to_clipboard(&code);
            ctx.toast(format!("已复制设备码：{code}"), false);
        }
    }
}

pub fn open_ducklog_auth_url(ctx: &AppCtx) {
    if let Some(ui) = ctx.ui.upgrade() {
        let code = ui.get_pref_ducklog_user_code().to_string();
        let url = ui.get_pref_ducklog_verify_url().to_string();
        if !code.is_empty() {
            let _ = win_chrome::copy_to_clipboard(&code);
        }
        if !url.is_empty() {
            win_chrome::open_external(&url);
            ctx.toast("已复制设备码并打开授权页，请在浏览器粘贴确认", false);
        }
    }
}

pub fn cancel_ducklog_auth(ctx: &AppCtx) {
    DUCKLOG_POLL_GEN.fetch_add(1, Ordering::SeqCst);
    clear_ducklog_hint(ctx);
    ctx.toast("已取消 Ducklog 授权等待", false);
}

pub fn start_ducklog_auth(ctx: &AppCtx) {
    let my_gen = DUCKLOG_POLL_GEN.fetch_add(1, Ordering::SeqCst) + 1;
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.sync_ducklog_device_code(json!({})) {
        Ok(v) => {
            if DUCKLOG_POLL_GEN.load(Ordering::SeqCst) != my_gen {
                return;
            }
            let user_code = str_field(&v, "user_code");
            let dev_code = str_field(&v, "device_code");
            let url = str_field(&v, "verification_url");
            let mut interval = v
                .get("interval")
                .and_then(Value::as_u64)
                .unwrap_or(5)
                .clamp(3, 30);
            let expires_in = v
                .get("expires_in")
                .and_then(Value::as_u64)
                .unwrap_or(600)
                .clamp(30, 600);
            let deadline = Instant::now() + Duration::from_secs(expires_in);
            let _ = win_chrome::copy_to_clipboard(&user_code);
            let note = format!("设备码 {user_code} 已复制，请在浏览器打开 {url} 完成授权...");
            let ui_code = user_code.clone();
            let ui_url = url.clone();
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_ducklog_code_hint(note.into());
                    ui.set_pref_ducklog_user_code(ui_code.into());
                    ui.set_pref_ducklog_verify_url(ui_url.into());
                    ui.set_pref_ducklog_auth_pending(true);
                }
            });

            let mut consecutive_errors: u32 = 0;
            while Instant::now() < deadline {
                let sleep_until = (Instant::now() + Duration::from_secs(interval)).min(deadline);
                while Instant::now() < sleep_until {
                    if DUCKLOG_POLL_GEN.load(Ordering::SeqCst) != my_gen {
                        return;
                    }
                    let remain = sleep_until.saturating_duration_since(Instant::now());
                    std::thread::sleep(remain.min(Duration::from_millis(500)));
                }
                if DUCKLOG_POLL_GEN.load(Ordering::SeqCst) != my_gen {
                    return;
                }

                let p = match ctx.core.sync_ducklog_poll(json!({ "device_code": dev_code })) {
                    Ok(v) => v,
                    Err(_) => {
                        consecutive_errors += 1;
                        if consecutive_errors >= TRAKT_MAX_TRANSIENT_ERRORS {
                            clear_ducklog_hint(&ctx);
                            ctx.toast("Ducklog 轮询连续网络失败，请检查网络后重试", true);
                            return;
                        }
                        continue;
                    }
                };
                if DUCKLOG_POLL_GEN.load(Ordering::SeqCst) != my_gen {
                    return;
                }

                match str_field(&p, "state").as_str() {
                    "authorized" => {
                        clear_ducklog_hint(&ctx);
                        ctx.toast("Ducklog 账号连接成功", false);
                        refresh_sync_and_history(&ctx);
                        return;
                    }
                    "slowDown" => {
                        consecutive_errors = 0;
                        interval = (interval + 5).min(30);
                    }
                    "pending" => {
                        consecutive_errors = 0;
                    }
                    "expired" | "denied" => {
                        clear_ducklog_hint(&ctx);
                        ctx.toast("Ducklog 授权已过期或被拒绝", true);
                        return;
                    }
                    "error" => {
                        consecutive_errors += 1;
                        if consecutive_errors >= TRAKT_MAX_TRANSIENT_ERRORS {
                            clear_ducklog_hint(&ctx);
                            let err = str_field(&p, "error");
                            ctx.toast(
                                if err.is_empty() {
                                    "Ducklog 授权出错，请重试".to_string()
                                } else {
                                    format!("Ducklog 授权出错：{err}")
                                },
                                true,
                            );
                            return;
                        }
                    }
                    _ => {}
                }
            }
            if DUCKLOG_POLL_GEN.load(Ordering::SeqCst) == my_gen {
                clear_ducklog_hint(&ctx);
                ctx.toast("Ducklog 授权已超时，请重新发起", true);
            }
        }
        Err(e) => {
            if DUCKLOG_POLL_GEN.load(Ordering::SeqCst) == my_gen {
                clear_ducklog_hint(&ctx);
                ctx.toast(e.advice(), true);
            }
        }
    });
}

pub fn logout_ducklog(ctx: &AppCtx) {
    DUCKLOG_POLL_GEN.fetch_add(1, Ordering::SeqCst);
    clear_ducklog_hint(ctx);
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.sync_ducklog_logout(json!({})) {
        Ok(_) => {
            ctx.toast("已断开 Ducklog 连接", false);
            refresh_sync_and_history(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_sync_and_history(&ctx);
        }
    });
}

pub fn migrate_trakt_to_ducklog(
    ctx: &AppCtx,
    include_history: bool,
    include_watchlist: bool,
    include_favorites: bool,
) {
    let ui_w = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_w.upgrade() {
            ui.set_pref_ducklog_migrating(true);
            ui.set_pref_ducklog_migrate_result("正在从 Trakt 拉取并写入 Ducklog，请稍候…".into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = ctx.core.sync_migrate_trakt_to_ducklog(json!({
            "include_history": include_history,
            "include_watchlist": include_watchlist,
            "include_favorites": include_favorites,
        }));
        match res {
            Ok(v) => {
                let hm = v.get("history_movies_added").and_then(Value::as_i64).unwrap_or(0);
                let he = v.get("history_episodes_added").and_then(Value::as_i64).unwrap_or(0);
                let wm = v.get("watchlist_movies_added").and_then(Value::as_i64).unwrap_or(0);
                let ws = v.get("watchlist_shows_added").and_then(Value::as_i64).unwrap_or(0);
                let fa = v.get("favorites_added").and_then(Value::as_i64).unwrap_or(0);
                let nf = v.get("history_not_found").and_then(Value::as_i64).unwrap_or(0)
                    + v.get("watchlist_not_found").and_then(Value::as_i64).unwrap_or(0)
                    + v.get("favorites_not_found").and_then(Value::as_i64).unwrap_or(0);
                let mut parts = Vec::new();
                if include_history {
                    parts.push(format!("电影 {hm} / 剧集 {he}"));
                }
                if include_watchlist {
                    parts.push(format!("待看 {}", wm + ws));
                }
                if include_favorites {
                    parts.push(format!("收藏 {fa}"));
                }
                let mut summary = format!("迁移完成：{}", parts.join(" · "));
                if nf > 0 {
                    summary.push_str(&format!("（未匹配 {nf} 条）"));
                }
                ctx.toast(summary.clone(), false);
                let ui_w = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        ui.set_pref_ducklog_migrating(false);
                        ui.set_pref_ducklog_migrate_result(summary.into());
                    }
                });
            }
            Err(e) => {
                let msg = e.advice();
                ctx.toast(msg.clone(), true);
                let ui_w = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        ui.set_pref_ducklog_migrating(false);
                        ui.set_pref_ducklog_migrate_result(format!("迁移失败：{msg}").into());
                    }
                });
            }
        }
    });
}

pub fn login_bangumi_token(ctx: &AppCtx, token: String) {
    let tok = token.trim().to_string();
    if tok.is_empty() {
        ctx.toast("请输入 Bangumi Access Token", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .sync_bangumi_login_token(json!({ "token": tok }))
    {
        Ok(_) => {
            ctx.toast("Bangumi 账号连接成功", false);
            refresh_sync_and_history(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn logout_bangumi(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.sync_bangumi_logout(json!({})) {
        Ok(_) => {
            ctx.toast("已断开 Bangumi 连接", false);
            refresh_sync_and_history(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_sync_and_history(&ctx);
        }
    });
}

pub fn delete_watch_history(ctx: &AppCtx, id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx
            .core
            .emby_watch_history_delete(json!({ "record_id": id }))
        {
            Ok(_) => {
                ctx.toast("已删除该条观看记录", false);
                refresh_sync_and_history(&ctx);
            }
            Err(e) => {
                ctx.toast(e.advice(), true);
                refresh_sync_and_history(&ctx);
            }
        }
    });
}

pub fn clear_watch_history(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.emby_watch_history_clear(json!({})) {
        Ok(v) => {
            let n = v.get("cleared").and_then(Value::as_i64).unwrap_or(0);
            ctx.toast(format!("本地观看记录已清空（{n} 条）"), false);
            refresh_sync_and_history(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_sync_and_history(&ctx);
        }
    });
}

pub fn scan_restore_watch_history(ctx: &AppCtx) {
    scan_restore_watch_history_page(ctx, 0);
}

pub fn scan_restore_watch_history_page(ctx: &AppCtx, offset: i32) {
    let ctx = ctx.clone();
    let off = offset.max(0);
    std::thread::spawn(move || match ctx.core.emby_watch_history_scan_restore(json!({
        "offset": off,
        "limit": RESTORE_SCAN_PAGE_LIMIT,
    })) {
        Ok(v) => {
            let report = parse_restore_report(&v);
            if let Ok(mut guard) = RESTORE_CANDIDATE_RAW.lock() {
                *guard = report.prompt_candidates.iter().map(|c| c.raw.clone()).collect();
            }
            let cand_rows: Vec<RestoreCandidateRow> = report
                .prompt_candidates
                .iter()
                .map(|c| RestoreCandidateRow {
                    index: c.index,
                    record_id: SharedString::from(c.record_id.clone()),
                    source_title: SharedString::from(c.source_title.clone()),
                    matched_title: SharedString::from(c.matched_title.clone()),
                    confidence: SharedString::from(c.confidence.clone()),
                    confidence_label: SharedString::from(c.confidence_label.clone()),
                    reason: SharedString::from(c.reason.clone()),
                    progress_text: SharedString::from(c.progress_text.clone()),
                })
                .collect();
            let err_text = report.errors.join("；");
            let toast_msg = format!(
                "扫描 {}/{} 条：自动恢复 {}，待确认 {}{}",
                report.scanned,
                report.total_records,
                report.auto_restored,
                cand_rows.len(),
                if report.truncated { "（可点下一页继续）" } else { "" }
            );
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_restore_report_visible(true);
                    ui.set_pref_restore_scanned(report.scanned);
                    ui.set_pref_restore_total(report.total_records);
                    ui.set_pref_restore_auto_restored(report.auto_restored);
                    ui.set_pref_restore_updated(report.updated_records);
                    ui.set_pref_restore_truncated(report.truncated);
                    ui.set_pref_restore_next_offset(report.next_offset);
                    ui.set_pref_restore_errors_text(err_text.into());
                    ui.set_pref_restore_candidates(ModelRc::from(Rc::new(VecModel::from(cand_rows))));
                }
            });
            ctx.toast(toast_msg, !report.errors.is_empty());
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn restore_candidate(ctx: &AppCtx, index: i32) {
    let raw_cand = RESTORE_CANDIDATE_RAW
        .lock()
        .ok()
        .and_then(|g| g.get(index as usize).cloned());
    let Some(cand) = raw_cand else {
        ctx.toast("候选项已失效，请重新扫描", true);
        return;
    };
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .call("emby.watchHistoryRestoreCandidate", json!({ "candidate": cand }))
    {
        Ok(v) => {
            let done = v.get("restored").and_then(Value::as_bool).unwrap_or(false);
            if done {
                ctx.toast("已将该条进度恢复到当前服务器", false);
                if let Ok(mut guard) = RESTORE_CANDIDATE_RAW.lock()
                    && let Some(slot) = guard.get_mut(index as usize)
                {
                    *slot = Value::Null;
                }
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        let old = ui.get_pref_restore_candidates();
                        let mut kept = Vec::new();
                        for i in 0..slint::Model::row_count(&old) {
                            if let Some(row) = slint::Model::row_data(&old, i)
                                && row.index != index
                            {
                                kept.push(row);
                            }
                        }
                        ui.set_pref_restore_candidates(ModelRc::from(Rc::new(VecModel::from(kept))));
                    }
                });
                refresh_sync_and_history(&ctx);
            } else {
                ctx.toast("该条记录没有可恢复的进度", false);
            }
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn dismiss_restore_report(ctx: &AppCtx) {
    if let Ok(mut guard) = RESTORE_CANDIDATE_RAW.lock() {
        guard.clear();
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_restore_report_visible(false);
            ui.set_pref_restore_candidates(ModelRc::from(Rc::new(VecModel::from(Vec::new()))));
        }
    });
}

// ── 10-11. 已屏蔽内容 · 存储与数据目录 · 桌面快捷方式 ──────────────────
pub fn refresh_blocked_and_storage(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let blocked: Vec<BlockedItemRow> = ctx
            .core
            .emby_blocked_list(json!({}))
            .ok()
            .and_then(|v| {
                v.as_array().map(|arr| {
                    arr.iter()
                        .map(|it| BlockedItemRow {
                            id: SharedString::from(str_field(it, "id")),
                            name: SharedString::from(str_field(it, "name")),
                            kind: SharedString::from(str_field(it, "kind")),
                        })
                        .collect()
                })
            })
            .unwrap_or_default();

        let paths = ctx.core.system_data_paths(json!({})).unwrap_or(Value::Null);
        let root_dir = str_field(&paths, "root");
        let cache_dir = str_field(&paths, "cache");
        let dl_dir = str_field(&paths, "downloads");
        let data_kind = str_field(&paths, "kind");

        let sys_cache = ctx
            .core
            .system_cache_size(json!({}))
            .ok()
            .and_then(|v| v.get("bytes").and_then(Value::as_u64))
            .map(fmt_bytes)
            .unwrap_or_else(|| "0 KB".into());

        let sc_status: String = ctx
            .core
            .system_shortcut_status(json!({}))
            .ok()
            .map(|v| {
                if !v.get("supported").and_then(Value::as_bool).unwrap_or(false) {
                    "当前平台不支持桌面快捷方式体检".to_string()
                } else if v.get("ok").and_then(Value::as_bool).unwrap_or(false) {
                    "桌面快捷方式指向正常".to_string()
                } else {
                    "未建桌面快捷方式或指向已过期（可一键创建/修复）".to_string()
                }
            })
            .unwrap_or_default();

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_blocked_items(ModelRc::from(Rc::new(VecModel::from(blocked))));
                ui.set_pref_data_root(root_dir.into());
                ui.set_pref_data_kind(data_kind.into());
                ui.set_pref_cache_dir(cache_dir.into());
                ui.set_pref_downloads_dir(dl_dir.into());
                ui.set_pref_system_cache_size(sys_cache.into());
                ui.set_pref_shortcut_status(sc_status.into());
            }
        });
    });
}

pub fn unblock_item(ctx: &AppCtx, id: String, name: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.emby_set_blocked(json!({
        "item_id": id,
        "name": name,
        "blocked": false,
    })) {
        Ok(_) => {
            ctx.invalidate_home_views_cache();
            ctx.toast("已解除屏蔽", false);
            refresh_blocked_and_storage(&ctx);
            super::home::load_force(&ctx);
            super::library::load_views_only_force(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn clear_system_cache(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        // 同步清空前端内存解码封面 + 持久化元数据缓存 + 核心层磁盘/内存图片缓存
        crate::core::images::clear_memory_cache();
        crate::core::metacache::clear_all();
        ctx.clear_caches();
        match ctx.core.system_clear_cache(json!({})) {
            Ok(v) => {
                let freed = v.get("freed_bytes").and_then(Value::as_u64).unwrap_or(0);
                ctx.toast(format!("已清理缓存，释放 {}", fmt_bytes(freed)), false);
                refresh_blocked_and_storage(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn open_data_dir(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if ctx.core.system_open_data_dir(json!({})).is_err() {
            if let Ok(p) = ctx.core.system_data_paths(json!({})) {
                let root = str_field(&p, "root");
                if !root.is_empty() {
                    win_chrome::open_external(&root);
                }
            }
        }
    });
}

pub fn fix_desktop_shortcut(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.system_make_shortcut(json!({})) {
        Ok(_) => {
            ctx.toast("桌面快捷方式已创建/修复", false);
            refresh_blocked_and_storage(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

// ── 12. 更新 · 备份搬迁 · 诊断反馈 · 关于 ──────────────────────────────

#[derive(Clone, Debug, PartialEq)]
struct ParsedUpdateSettings {
    channel: String,
    auto_check: bool,
    proxy: String,
    proxies: Vec<String>,
    current_version: String,
    can_self_update: bool,
    ignored_version: String,
    last_update_error: String,
}

fn parse_update_settings(v: &Value, fallback_version: &str) -> ParsedUpdateSettings {
    let ch = {
        let c = str_field(v, "channel");
        if c == "prerelease" {
            "prerelease".to_string()
        } else {
            "stable".to_string()
        }
    };
    // 红线：默认与读取失败兜底一律为 false，严禁默认 true
    let auto_check = v.get("auto_check").and_then(Value::as_bool).unwrap_or(false);
    let proxy = str_field(v, "proxy");
    let proxies = v
        .get("proxies")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .collect()
        })
        .unwrap_or_default();
    let current_version = {
        let c = str_field(v, "current_version");
        if c.is_empty() {
            fallback_version.to_string()
        } else {
            c
        }
    };
    let can_self_update = v
        .get("can_self_update")
        .and_then(Value::as_bool)
        .unwrap_or(true);
    let ignored_version = str_field(v, "ignored_version");
    let last_update_error = str_field(v, "last_update_error");

    ParsedUpdateSettings {
        channel: ch,
        auto_check,
        proxy,
        proxies,
        current_version,
        can_self_update,
        ignored_version,
        last_update_error,
    }
}

#[derive(Clone, Debug)]
struct ParsedCheckResult {
    has_update: bool,
    current: String,
    can_self_update: bool,
    ignored: bool,
    last_update_error: String,
    proxy_used: String,
    info: Option<UpdateInfoCache>,
}

fn parse_check_result(v: &Value, fallback_version: &str) -> ParsedCheckResult {
    let has_update = v.get("has_update").and_then(Value::as_bool).unwrap_or(false);
    let current = {
        let c = str_field(v, "current");
        if c.is_empty() {
            fallback_version.to_string()
        } else {
            c
        }
    };
    let can_self_update = v
        .get("can_self_update")
        .and_then(Value::as_bool)
        .unwrap_or(true);
    let ignored = v.get("ignored").and_then(Value::as_bool).unwrap_or(false);
    let last_update_error = str_field(v, "last_update_error");
    let proxy_used = str_field(v, "proxy_used");

    let info = v.get("update").and_then(Value::as_object).map(|u| {
        let uv = Value::Object(u.clone());
        let tag = str_field(&uv, "tag");
        let raw_ver = str_field(&uv, "version");
        let version = if raw_ver.is_empty() {
            tag.trim_start_matches(['v', 'V']).to_string()
        } else {
            raw_ver
        };
        UpdateInfoCache {
            tag,
            version,
            name: str_field(&uv, "name"),
            notes: str_field(&uv, "notes"),
            html_url: str_field(&uv, "html_url"),
            asset_name: str_field(&uv, "asset_name"),
            asset_url: str_field(&uv, "asset_url"),
            asset_size: uv.get("asset_size").and_then(Value::as_i64).unwrap_or(0),
            published_at: str_field(&uv, "published_at"),
            prerelease: uv.get("prerelease").and_then(Value::as_bool).unwrap_or(false),
            can_self_update,
            ignored,
            current: current.clone(),
            last_update_error: last_update_error.clone(),
        }
    });

    ParsedCheckResult {
        has_update: has_update && info.is_some(),
        current,
        can_self_update,
        ignored,
        last_update_error,
        proxy_used,
        info,
    }
}

#[derive(Clone, Debug, PartialEq)]
struct ParsedUpdateProgress {
    phase: String,
    downloaded: i64,
    total: i64,
    percent: i32,
    error: String,
    error_code: String,
    proxy_used: String,
    tag: String,
    asset_name: String,
    file: String,
}

fn parse_update_progress(p: &Value) -> ParsedUpdateProgress {
    let phase = {
        let ph = str_field(p, "phase");
        if ph.is_empty() { "idle".to_string() } else { ph }
    };
    let downloaded = p.get("downloaded").and_then(Value::as_i64).unwrap_or(0).max(0);
    let total = p.get("total").and_then(Value::as_i64).unwrap_or(0).max(0);
    let percent = if let Some(raw_pct) = p.get("percent").and_then(Value::as_i64) {
        if raw_pct < 0 { -1 } else { raw_pct.clamp(0, 100) as i32 }
    } else if total > 0 {
        ((downloaded.saturating_mul(100)) / total).clamp(0, 100) as i32
    } else {
        -1
    };
    ParsedUpdateProgress {
        phase,
        downloaded,
        total,
        percent,
        error: str_field(p, "error"),
        error_code: str_field(p, "error_code"),
        proxy_used: str_field(p, "proxy_used"),
        tag: str_field(p, "tag"),
        asset_name: str_field(p, "asset_name"),
        file: str_field(p, "file"),
    }
}

fn proxy_short_host(proxy: &str) -> String {
    let trimmed = proxy.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return String::new();
    }
    let without_scheme = trimmed
        .strip_prefix("https://")
        .or_else(|| trimmed.strip_prefix("http://"))
        .unwrap_or(trimmed);
    without_scheme
        .split('/')
        .next()
        .unwrap_or(without_scheme)
        .to_string()
}

fn fmt_mb(bytes: i64) -> String {
    format!("{:.1} MB", (bytes.max(0) as f64) / 1_048_576.0)
}

fn format_progress_status(p: &ParsedUpdateProgress) -> String {
    let proxy_hint = {
        let host = proxy_short_host(&p.proxy_used);
        if host.is_empty() {
            String::new()
        } else {
            format!(" · 经 {host}")
        }
    };
    match p.phase.as_str() {
        "downloading" => {
            if p.total > 0 {
                let pct = if p.percent >= 0 {
                    p.percent
                } else {
                    ((p.downloaded.saturating_mul(100)) / p.total).clamp(0, 100) as i32
                };
                format!(
                    "正在下载 {} / {} ({pct}%){proxy_hint}",
                    fmt_mb(p.downloaded),
                    fmt_mb(p.total)
                )
            } else {
                format!("正在下载 {}{proxy_hint}", fmt_mb(p.downloaded))
            }
        }
        "verifying" => format!("正在校验安装包完整性 (SHA-256)…{proxy_hint}"),
        "staging" => "正在解压并准备安装…".to_string(),
        "ready" => "校验通过，正在准备重启安装…".to_string(),
        "restarting" => "更新已就绪，正在退出并自动重启完成更新…".to_string(),
        "failed" => {
            if !p.error.is_empty() {
                format!("更新失败：{}", p.error)
            } else {
                let hint = match p.error_code.as_str() {
                    "network" => "网络连接失败，请检查网络或切换代理重试",
                    "rate_limit" => "GitHub API 请求受限，请稍后重试或切换镜像代理",
                    "checksum_missing" => "该版本缺少 SHA256SUMS.txt 校验文件，已阻止安装",
                    "checksum_mismatch" => "安装包校验失败，临时文件已删除，请重新下载",
                    "disk_full" => "磁盘空间不足，请清理空间后重试",
                    "extract_failed" => "安装包解压失败，请重试下载",
                    "not_writable" => "安装目录不可写，请前往发布页手动下载覆盖",
                    "cancelled" => "已取消下载（已保留断点，下次可续传）",
                    _ => "未知错误，请前往发布页手动下载或查看日志",
                };
                format!("更新失败：{hint}")
            }
        }
        "idle" => "已取消下载（已保留断点，下次可续传）".to_string(),
        other => format!("更新状态：{other}"),
    }
}

fn format_found_update_status(info: &UpdateInfoCache, proxy_used: &str) -> String {
    let ver = if info.version.is_empty() {
        info.tag.trim_start_matches(['v', 'V'])
    } else {
        info.version.as_str()
    };
    let size_hint = if info.asset_size > 0 {
        format!(" · {}", fmt_bytes(info.asset_size as u64))
    } else {
        String::new()
    };
    let proxy_hint = {
        let host = proxy_short_host(proxy_used);
        if host.is_empty() {
            String::new()
        } else {
            format!(" · 经 {host}")
        }
    };
    if info.ignored {
        format!("发现新版本 v{ver}（已忽略此版本）")
    } else if !info.can_self_update {
        format!("发现新版本 v{ver}{size_hint}（安装目录不可写，请前往发布页手动下载）")
    } else if info.asset_url.is_empty() {
        format!("发现新版本 v{ver}（当前版本暂无适用于本平台的安装包，请前往发布页下载）")
    } else {
        format!("发现新版本 v{ver}{size_hint}{proxy_hint}")
    }
}

fn apply_update_settings_to_ui(ctx: &AppCtx, st: ParsedUpdateSettings, toast_last_error: bool) {
    let last_err = st.last_update_error.clone();
    let should_toast = if toast_last_error && !last_err.is_empty() {
        ctx.update_state
            .write()
            .map(|mut g| {
                if g.last_error_prompted {
                    false
                } else {
                    g.last_error_prompted = true;
                    true
                }
            })
            .unwrap_or(false)
    } else {
        false
    };

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_update_channel(st.channel.into());
            ui.set_pref_update_auto(st.auto_check);
            ui.set_pref_update_proxy(st.proxy.into());
            let px_labels: Vec<SharedString> = st
                .proxies
                .iter()
                .map(|p| SharedString::from(proxy_short_host(p)))
                .collect();
            let px_rows: Vec<SharedString> = st.proxies.into_iter().map(SharedString::from).collect();
            ui.set_pref_update_proxies(ModelRc::from(Rc::new(VecModel::from(px_rows))));
            ui.set_pref_update_proxy_labels(ModelRc::from(Rc::new(VecModel::from(px_labels))));
            ui.set_pref_update_current_version(st.current_version.into());
            ui.set_pref_update_can_self_update(st.can_self_update);
            ui.set_pref_update_ignored_version(st.ignored_version.into());
            ui.set_pref_update_last_error(st.last_update_error.into());
        }
    });

    if should_toast {
        ctx.toast(format!("上次更新失败：{last_err}"), true);
    }
}

fn apply_check_result_to_ui(ctx: &AppCtx, parsed: &ParsedCheckResult, show_badge: bool) {
    let has_new = parsed.has_update;
    let current = parsed.current.clone();
    let can_self = parsed.can_self_update;
    let last_err = parsed.last_update_error.clone();
    let ignored = parsed.ignored;

    if let Some(ref info) = parsed.info {
        let status = format_found_update_status(info, &parsed.proxy_used);
        let latest_ver = info.version.clone();
        let latest_tag = info.tag.clone();
        let notes = info.notes.clone();
        let html_url = info.html_url.clone();
        let asset_name = info.asset_name.clone();
        let asset_size = if info.asset_size > 0 {
            fmt_bytes(info.asset_size as u64)
        } else {
            String::new()
        };
        let has_asset = !info.asset_url.is_empty();
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_update_current_version(current.into());
                ui.set_pref_update_can_self_update(can_self);
                if !last_err.is_empty() {
                    ui.set_pref_update_last_error(last_err.into());
                }
                ui.set_update_available_badge(show_badge && has_new && !ignored);
                ui.set_pref_update_has_new(has_new);
                ui.set_pref_update_ignored(ignored);
                ui.set_pref_update_has_asset(has_asset);
                ui.set_pref_update_html_url(html_url.into());
                ui.set_pref_update_latest_version(latest_ver.into());
                ui.set_pref_update_latest_tag(latest_tag.into());
                ui.set_pref_update_asset_name(asset_name.into());
                ui.set_pref_update_asset_size(asset_size.into());
                ui.set_pref_update_status(status.into());
                ui.set_pref_update_notes(notes.into());
            }
        });
    } else {
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_update_current_version(current.into());
                ui.set_pref_update_can_self_update(can_self);
                if !last_err.is_empty() {
                    ui.set_pref_update_last_error(last_err.into());
                }
                ui.set_update_available_badge(false);
                ui.set_pref_update_has_new(false);
                ui.set_pref_update_ignored(false);
                ui.set_pref_update_has_asset(false);
                ui.set_pref_update_html_url("".into());
                ui.set_pref_update_latest_version("".into());
                ui.set_pref_update_latest_tag("".into());
                ui.set_pref_update_asset_name("".into());
                ui.set_pref_update_asset_size("".into());
                ui.set_pref_update_status("当前已是最新版本".into());
                ui.set_pref_update_notes("".into());
            }
        });
    }
}

pub fn refresh_update_and_about(ctx: &AppCtx, _ver: &str) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_get_update_settings(json!({})) {
            Ok(upd) => {
                let parsed = parse_update_settings(&upd, &ctx.app_version);
                apply_update_settings_to_ui(&ctx, parsed, true);
            }
            Err(_) => {
                // 读取失败时 auto_check 必须默认为 false
                let fallback = ParsedUpdateSettings {
                    channel: "stable".into(),
                    auto_check: false,
                    proxy: String::new(),
                    proxies: Vec::new(),
                    current_version: ctx.app_version.clone(),
                    can_self_update: true,
                    ignored_version: String::new(),
                    last_update_error: String::new(),
                };
                apply_update_settings_to_ui(&ctx, fallback, false);
            }
        }
    });
}

pub fn save_update_settings(ctx: &AppCtx, channel: String, auto_check: bool, proxy: String) {
    let ctx = ctx.clone();
    let proxy_trimmed = proxy.trim().to_string();
    std::thread::spawn(move || match ctx.core.prefs_set_update_settings(json!({
        "channel": channel,
        "auto_check": auto_check,
        "proxy": proxy_trimmed,
    })) {
        Ok(_) => {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_update_proxy_error("".into());
                }
            });
            ctx.toast("更新设置已保存", false);
            refresh_update_and_about(&ctx, &ctx.app_version);
        }
        Err(e) => {
            let msg = e.advice();
            let ui_weak = ctx.ui.clone();
            let msg_ui = msg.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_update_proxy_error(msg_ui.into());
                }
            });
            ctx.toast(msg, true);
            refresh_update_and_about(&ctx, &ctx.app_version);
        }
    });
}

pub fn ignore_update_version(ctx: &AppCtx) {
    let latest = ctx
        .update_state
        .read()
        .ok()
        .and_then(|g| g.latest.clone());
    let Some(info) = latest else {
        return;
    };
    if info.tag.is_empty() {
        return;
    }
    let ctx = ctx.clone();
    let tag = info.tag.clone();
    let ver = info.version.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_set_update_settings(json!({ "ignored_version": tag })) {
            Ok(_) => {
                if let Ok(mut g) = ctx.update_state.write() {
                    if let Some(ref mut l) = g.latest {
                        l.ignored = true;
                    }
                    g.pending_offer = None;
                }
                let ui_weak = ctx.ui.clone();
                let tag_ui = tag.clone();
                let status = format!("发现新版本 v{ver}（已忽略此版本）");
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_update_available_badge(false);
                        ui.set_pref_update_ignored(true);
                        ui.set_pref_update_ignored_version(tag_ui.into());
                        ui.set_pref_update_status(status.into());
                    }
                });
                ctx.toast("已忽略此版本，可在设置页恢复提醒", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn restore_ignored_version(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_set_update_settings(json!({ "ignored_version": "" })) {
            Ok(_) => {
                let latest_opt = ctx
                    .update_state
                    .write()
                    .ok()
                    .and_then(|mut g| {
                        if let Some(ref mut l) = g.latest {
                            l.ignored = false;
                            return Some(l.clone());
                        }
                        None
                    });
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_update_ignored_version("".into());
                        ui.set_pref_update_ignored(false);
                        if let Some(info) = latest_opt {
                            ui.set_update_available_badge(true);
                            ui.set_pref_update_status(format_found_update_status(&info, "").into());
                        }
                    }
                });
                ctx.toast("已恢复版本更新提醒", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn clear_last_update_error(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_set_update_settings(json!({ "clear_last_error": true })) {
            Ok(_) => {
                if let Ok(mut g) = ctx.update_state.write() {
                    g.last_error_prompted = false;
                }
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_update_last_error("".into());
                    }
                });
                ctx.toast("已清除上次更新失败提示", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn open_update_release_page(ctx: &AppCtx) {
    let url = ctx
        .update_state
        .read()
        .ok()
        .and_then(|g| g.latest.as_ref().map(|i| i.html_url.clone()))
        .filter(|u| u.starts_with("https://") || u.starts_with("http://"))
        .unwrap_or_else(|| "https://github.com/zzzwannasleep/LinPlayer/releases".to_string());
    win_chrome::open_external(&url);
}

pub fn check_update(ctx: &AppCtx) {
    let already_checking = ctx
        .update_state
        .write()
        .map(|mut g| {
            if g.checking {
                true
            } else {
                g.checking = true;
                false
            }
        })
        .unwrap_or(false);
    if already_checking {
        return;
    }

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_update_checking(true);
            ui.set_pref_update_status("正在检查新版本...".into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = ctx.core.system_check_update(json!({
            "force": true,
            "variant": "desktop",
        }));
        match res {
            Ok(v) => {
                let parsed = parse_check_result(&v, &ctx.app_version);
                if let Ok(mut g) = ctx.update_state.write() {
                    g.checking = false;
                    g.latest = parsed.info.clone();
                    if !parsed.has_update || parsed.ignored {
                        g.pending_offer = None;
                    }
                }
                apply_check_result_to_ui(&ctx, &parsed, true);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_update_checking(false);
                    }
                });
            }
            Err(e) => {
                if let Ok(mut g) = ctx.update_state.write() {
                    g.checking = false;
                }
                let err_txt = e.advice();
                let msg = format!("检查更新失败：{err_txt}");
                ctx.toast(msg.clone(), true);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_update_checking(false);
                        ui.set_pref_update_status(msg.into());
                    }
                });
            }
        }
    });
}

fn present_update_offer(ctx: &AppCtx, info: &UpdateInfoCache) {
    let ver = if info.version.is_empty() {
        info.tag.trim_start_matches(['v', 'V'])
    } else {
        info.version.as_str()
    };
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_update_available_badge(true);
        }
    });
    ctx.toast(
        format!("发现新版本 v{ver}，可前往「设置 → 存储 · 备份 · 关于」查看并更新"),
        false,
    );
}

/// 退出播放后检查是否有延后的自动更新提醒。
pub fn flush_pending_update_offer(ctx: &AppCtx) {
    let pending = {
        let Ok(mut g) = ctx.update_state.try_write() else {
            return;
        };
        g.pending_offer.take()
    };
    if let Some(info) = pending {
        present_update_offer(ctx, &info);
    }
}

/// 启动后延迟自动检查更新（遵循 auto_check，默认 false，播放中绝不打断）。
pub fn startup_auto_check(ctx: AppCtx) {
    std::thread::spawn(move || {
        std::thread::sleep(std::time::Duration::from_secs(6));
        let Ok(upd) = ctx.core.prefs_get_update_settings(json!({})) else {
            return;
        };
        let st = parse_update_settings(&upd, &ctx.app_version);
        let auto_check = st.auto_check;
        apply_update_settings_to_ui(&ctx, st, true);
        if !auto_check {
            return;
        }
        let Ok(v) = ctx.core.system_check_update(json!({
            "force": false,
            "variant": "desktop",
        })) else {
            return;
        };
        let parsed = parse_check_result(&v, &ctx.app_version);
        if let Ok(mut g) = ctx.update_state.write() {
            g.latest = parsed.info.clone();
        }
        if !parsed.has_update || parsed.ignored {
            apply_check_result_to_ui(&ctx, &parsed, false);
            return;
        }
        let Some(info) = parsed.info.clone() else {
            return;
        };
        // 查询当前是否在播放：播放中暂存 pending_offer，绝不打断观影
        let (tx, rx) = std::sync::mpsc::channel();
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            let playing = ui_weak
                .upgrade()
                .map(|u| u.get_playing_active())
                .unwrap_or(false);
            let _ = tx.send(playing);
        });
        let is_playing = rx.recv_timeout(std::time::Duration::from_secs(2)).unwrap_or(false);
        // 静默同步设置页元数据，红点与弹窗按播放状态决定
        apply_check_result_to_ui(&ctx, &parsed, !is_playing);
        if is_playing {
            if let Ok(mut g) = ctx.update_state.write() {
                g.pending_offer = Some(info);
            }
        } else {
            present_update_offer(&ctx, &info);
        }
    });
}

pub fn cancel_update_download(ctx: &AppCtx) {
    if let Ok(mut g) = ctx.update_state.write() {
        g.downloading = false;
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_update_downloading(false);
            ui.set_pref_update_phase("idle".into());
            ui.set_pref_update_progress(0);
            ui.set_pref_update_status("正在取消下载…".into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.system_cancel_update(json!({})) {
        Ok(_) => {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_update_status("已取消下载（已保留断点，下次可续传）".into());
                }
            });
            ctx.toast("已取消下载，已保留断点以便续传", false);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn download_and_install_update(ctx: &AppCtx) {
    let cached = ctx.update_state.read().ok().and_then(|g| g.latest.clone());
    if let Some(ref info) = cached {
        if !info.can_self_update || info.asset_url.is_empty() {
            let msg = if !info.can_self_update {
                "当前安装目录不可写，已为您打开版本发布页"
            } else {
                "当前版本暂无适用于本平台的安装包，已为您打开版本发布页"
            };
            ctx.toast(msg, false);
            open_update_release_page(ctx);
            return;
        }
    }

    let already_dl = ctx
        .update_state
        .write()
        .map(|mut g| {
            if g.downloading {
                true
            } else {
                g.downloading = true;
                false
            }
        })
        .unwrap_or(false);
    if already_dl {
        return;
    }

    let mut args = json!({ "variant": "desktop" });
    if let Some(ref info) = cached {
        if !info.tag.is_empty() {
            args["tag"] = Value::String(info.tag.clone());
        }
    }

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_update_downloading(true);
            ui.set_pref_update_phase("downloading".into());
            ui.set_pref_update_progress(-1);
            ui.set_pref_update_status("正在准备下载更新包…".into());
        }
    });

    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Err(e) = ctx.core.system_download_update(args) {
            if let Ok(mut g) = ctx.update_state.write() {
                g.downloading = false;
            }
            let msg = format!("启动下载失败：{}", e.advice());
            ctx.toast(msg.clone(), true);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_update_downloading(false);
                    ui.set_pref_update_phase("failed".into());
                    ui.set_pref_update_progress(0);
                    ui.set_pref_update_status(msg.into());
                }
            });
            return;
        }

        ctx.toast("开始后台下载更新包，可继续使用软件", false);
        // 最多轮询 60 分钟（300ms * 12000）
        for _ in 0..12_000 {
            std::thread::sleep(std::time::Duration::from_millis(300));
            let still_active = ctx
                .update_state
                .read()
                .map(|g| g.downloading)
                .unwrap_or(false);
            if !still_active {
                break;
            }

            let Ok(p) = ctx.core.system_update_progress(json!({})) else {
                break;
            };
            let parsed = parse_update_progress(&p);
            let msg = format_progress_status(&parsed);
            let phase_ui = parsed.phase.clone();
            let pct_ui = if matches!(parsed.phase.as_str(), "verifying" | "staging") {
                -1
            } else {
                parsed.percent
            };
            let ui_weak = ctx.ui.clone();
            let msg_ui = msg.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_update_phase(phase_ui.into());
                    ui.set_pref_update_progress(pct_ui);
                    ui.set_pref_update_status(msg_ui.into());
                }
            });

            match parsed.phase.as_str() {
                "downloading" | "verifying" | "staging" => continue,
                "ready" => {
                    let ui_weak = ctx.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_weak.upgrade() {
                            ui.set_pref_update_phase("staging".into());
                            ui.set_pref_update_progress(-1);
                            ui.set_pref_update_status("校验通过，正在解压并准备安装…".into());
                        }
                    });
                    match ctx.core.system_install_update(json!({})) {
                        Ok(res) => {
                            let action = str_field(&res, "action");
                            if let Ok(mut g) = ctx.update_state.write() {
                                g.downloading = false;
                            }
                            if action == "restart" {
                                let ui_weak = ctx.ui.clone();
                                let _ = slint::invoke_from_event_loop(move || {
                                    if let Some(ui) = ui_weak.upgrade() {
                                        ui.set_pref_update_downloading(false);
                                        ui.set_pref_update_phase("restarting".into());
                                        ui.set_pref_update_progress(100);
                                        ui.set_pref_update_status(
                                            "更新已就绪，正在退出并自动重启完成更新…".into(),
                                        );
                                    }
                                });
                                ctx.toast("更新已准备就绪，即将退出并自动重启完成更新", false);
                                // 短暂刷新 UI 后优雅退出：停播、保存进度/窗口尺寸、释放 DLL 锁、退出事件循环
                                std::thread::sleep(std::time::Duration::from_millis(1200));
                                let ui_weak = ctx.ui.clone();
                                let _ = slint::invoke_from_event_loop(move || {
                                    if let Some(ui) = ui_weak.upgrade() {
                                        ui.invoke_window_close();
                                    } else {
                                        let _ = slint::quit_event_loop();
                                    }
                                });
                            } else {
                                let ui_weak = ctx.ui.clone();
                                let _ = slint::invoke_from_event_loop(move || {
                                    if let Some(ui) = ui_weak.upgrade() {
                                        ui.set_pref_update_downloading(false);
                                        ui.set_pref_update_phase("ready".into());
                                        ui.set_pref_update_progress(100);
                                        ui.set_pref_update_status(
                                            "更新已就绪，请重启软件完成升级".into(),
                                        );
                                    }
                                });
                                ctx.toast("更新已准备就绪，重启软件即可完成升级", false);
                            }
                        }
                        Err(e) => {
                            if let Ok(mut g) = ctx.update_state.write() {
                                g.downloading = false;
                            }
                            let err_msg = format!("安装失败：{}", e.advice());
                            ctx.toast(err_msg.clone(), true);
                            let ui_weak = ctx.ui.clone();
                            let _ = slint::invoke_from_event_loop(move || {
                                if let Some(ui) = ui_weak.upgrade() {
                                    ui.set_pref_update_downloading(false);
                                    ui.set_pref_update_phase("failed".into());
                                    ui.set_pref_update_progress(0);
                                    ui.set_pref_update_status(err_msg.into());
                                }
                            });
                        }
                    }
                    break;
                }
                "failed" => {
                    if let Ok(mut g) = ctx.update_state.write() {
                        g.downloading = false;
                    }
                    ctx.toast(msg.clone(), true);
                    let ui_weak = ctx.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_weak.upgrade() {
                            ui.set_pref_update_downloading(false);
                            ui.set_pref_update_phase("failed".into());
                        }
                    });
                    break;
                }
                "restarting" => {
                    if let Ok(mut g) = ctx.update_state.write() {
                        g.downloading = false;
                    }
                    break;
                }
                "idle" => {
                    if let Ok(mut g) = ctx.update_state.write() {
                        g.downloading = false;
                    }
                    let ui_weak = ctx.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_weak.upgrade() {
                            ui.set_pref_update_downloading(false);
                            ui.set_pref_update_phase("idle".into());
                            ui.set_pref_update_progress(0);
                        }
                    });
                    break;
                }
                _ => continue,
            }
        }
    });
}

pub fn export_backup_file(ctx: &AppCtx) {
    export_backup_file_opts(ctx, true, true);
}

pub fn export_backup_file_opts(ctx: &AppCtx, with_accounts: bool, with_settings: bool) {
    if !with_accounts && !with_settings {
        ctx.toast("请至少勾选「包含账号凭据」或「包含设置」之一", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let default_name = format!("LinPlayer-备份-{}.lpbak", format_local_filename_timestamp());
        let title = if with_accounts {
            "导出 LinPlayer 配置备份（含凭据，请勿公开分享）"
        } else {
            "导出 LinPlayer 设置备份（已自动剥离敏感凭据）"
        };
        let Some(path) = win_chrome::save_file(
            title,
            &default_name,
            "LinPlayer 备份文件",
            "*.lpbak",
        ) else {
            return;
        };
        match ctx.core.prefs_backup_export(json!({
            "accounts": with_accounts,
            "settings": with_settings,
            "path": path,
        })) {
            Ok(v) => {
                let warn = str_field(&v, "warning");
                let stripped: Vec<String> = v
                    .get("stripped_secrets")
                    .and_then(Value::as_array)
                    .map(|arr| {
                        arr.iter()
                            .filter_map(Value::as_str)
                            .map(|s| s.to_string())
                            .collect()
                    })
                    .unwrap_or_default();
                let mut notice = format!("备份已导出至 {path}");
                if !warn.is_empty() {
                    notice.push_str(&format!("\n{warn}"));
                }
                if !stripped.is_empty() {
                    notice.push_str(&format!(
                        "\n已剥离敏感项：{}",
                        format_stripped_secrets(&stripped)
                    ));
                }
                let is_warn = with_accounts;
                let notice_ui = notice.clone();
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_backup_last_notice(notice_ui.into());
                        ui.set_pref_backup_last_notice_is_warn(is_warn);
                    }
                });
                ctx.toast(
                    if warn.is_empty() {
                        format!("备份已导出至 {path}")
                    } else {
                        format!("备份已导出 · {warn}")
                    },
                    false,
                );
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

fn show_backup_preview_modal(ctx: &AppCtx, source_label: String, src: PendingImportSource, v: &Value) {
    let preview = parse_backup_preview(v);
    if let Ok(mut guard) = PENDING_BACKUP_IMPORT.lock() {
        *guard = Some(src);
    }
    let names_joined = preview.account_names.join("、");
    let warnings_joined = preview.warnings.join("\n");
    let time_str = if preview.export_time > 0 {
        format_epoch_ts(preview.export_time)
    } else {
        String::new()
    };
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_backup_preview_source(source_label.into());
            ui.set_pref_backup_preview_from(preview.from.into());
            ui.set_pref_backup_preview_time(time_str.into());
            ui.set_pref_backup_preview_accounts_count(preview.accounts);
            ui.set_pref_backup_preview_account_names(names_joined.into());
            ui.set_pref_backup_preview_has_accounts(preview.has_accounts);
            ui.set_pref_backup_preview_has_prefs(preview.has_prefs);
            ui.set_pref_backup_preview_has_danmaku(preview.has_danmaku);
            ui.set_pref_backup_preview_has_proxy(preview.has_proxy);
            ui.set_pref_backup_preview_has_sync(preview.has_sync_accounts);
            ui.set_pref_backup_preview_has_companion(preview.has_companion);
            ui.set_pref_backup_preview_has_theme(preview.has_theme);
            ui.set_pref_backup_preview_warnings(warnings_joined.into());
            ui.set_pref_backup_sec_accounts(preview.has_accounts);
            ui.set_pref_backup_sec_prefs(preview.has_prefs);
            ui.set_pref_backup_sec_danmaku(preview.has_danmaku);
            ui.set_pref_backup_sec_proxy(preview.has_proxy);
            ui.set_pref_backup_sec_sync(preview.has_sync_accounts);
            ui.set_pref_backup_sec_companion(preview.has_companion);
            ui.set_pref_backup_sec_theme(preview.has_theme);
            ui.set_pref_backup_preview_visible(true);
        }
    });
}

pub fn import_backup_file(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(path) = win_chrome::pick_file(
            "选择要预览并合并导入的备份文件",
            "LinPlayer 备份或口令文件",
            "*.lpbak;*.json;*.txt",
        ) else {
            return;
        };
        match ctx.core.prefs_backup_preview(json!({ "path": path })) {
            Ok(v) => {
                let fname = Path::new(&path)
                    .file_name()
                    .and_then(|s| s.to_str())
                    .unwrap_or(&path)
                    .to_string();
                show_backup_preview_modal(&ctx, fname, PendingImportSource::Path(path), &v);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn import_qr_payload(ctx: &AppCtx, payload: String) {
    let p = payload.trim().to_string();
    if p.is_empty() {
        ctx.toast("请先粘贴搬迁口令", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .prefs_backup_preview(json!({ "content": p }))
    {
        Ok(v) => {
            show_backup_preview_modal(
                &ctx,
                "LPSYNC1: 搬迁口令".into(),
                PendingImportSource::Content(p),
                &v,
            );
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

#[allow(clippy::too_many_arguments)]
pub fn confirm_backup_import(
    ctx: &AppCtx,
    accounts: bool,
    prefs: bool,
    danmaku_sources: bool,
    proxy: bool,
    sync_accounts: bool,
    companion: bool,
    theme: bool,
) {
    let src = PENDING_BACKUP_IMPORT
        .lock()
        .ok()
        .and_then(|mut g| g.take());
    let Some(src) = src else {
        cancel_backup_import(ctx);
        return;
    };
    let any_settings = prefs || danmaku_sources || proxy || sync_accounts || companion || theme;
    let mut args = json!({
        "accounts": accounts,
        "settings": any_settings,
        "sections": {
            "accounts": accounts,
            "prefs": prefs,
            "danmaku_sources": danmaku_sources,
            "proxy": proxy,
            "sync_accounts": sync_accounts,
            "companion": companion,
            "theme": theme,
        }
    });
    match src {
        PendingImportSource::Path(p) => args["path"] = Value::String(p),
        PendingImportSource::Content(c) => args["content"] = Value::String(c),
    }

    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.prefs_backup_import(args) {
        Ok(v) => {
            let imp = v.get("imported").and_then(Value::as_i64).unwrap_or(0);
            let skipped = v.get("skipped").and_then(Value::as_i64).unwrap_or(0);
            let tot = v.get("total").and_then(Value::as_i64).unwrap_or(0);
            let settings_restored = v
                .get("settings_restored")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_backup_preview_visible(false);
                }
            });
            let mut msg = format!("合并导入完成：导入 {imp} 台（共 {tot} 台）");
            if skipped > 0 {
                msg.push_str(&format!("，跳过损坏 {skipped} 条"));
            }
            if settings_restored {
                msg.push_str("，所选设置已安全合并");
            }
            ctx.toast(msg, false);
            super::servers::refresh_accounts_silent(&ctx);
            load(&ctx, &ctx.app_version);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn cancel_backup_import(ctx: &AppCtx) {
    if let Ok(mut guard) = PENDING_BACKUP_IMPORT.lock() {
        *guard = None;
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_backup_preview_visible(false);
        }
    });
}

pub fn export_qr_payload(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.prefs_config_export_qr(json!({})) {
        Ok(v) => {
            let payload = str_field(&v, "payload");
            let warning = str_field(&v, "warning");
            let _ = win_chrome::copy_to_clipboard(&payload);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_transfer_payload(payload.into());
                }
            });
            ctx.toast(
                if warning.is_empty() {
                    "搬迁口令已复制到剪贴板"
                } else {
                    "搬迁口令已复制（含服务器凭据，请勿公开分享）"
                },
                false,
            );
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn copy_diagnostics(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.system_export_diagnostics(json!({})) {
        Ok(v) => {
            let pretty = serde_json::to_string_pretty(&v).unwrap_or_default();
            win_chrome::copy_to_clipboard(&pretty);
            ctx.toast("已复制脱敏诊断信息到剪贴板", false);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn send_feedback(ctx: &AppCtx, text: String) {
    let t = text.trim().to_string();
    if t.is_empty() {
        ctx.toast("请输入反馈描述", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.system_send_report(json!({
        "kind": "feedback",
        "text": t,
    })) {
        Ok(_) => ctx.toast("问题反馈已脱敏提交，感谢支持", false),
        Err(e) => ctx.toast(e.advice(), true),
    });
}

fn fmt_bytes(b: u64) -> String {
    if b >= 1_073_741_824 {
        format!("{:.1} GB", b as f64 / 1_073_741_824.0)
    } else if b >= 1_048_576 {
        format!("{:.1} MB", b as f64 / 1_048_576.0)
    } else {
        format!("{:.0} KB", (b as f64 / 1024.0).max(0.0))
    }
}

pub fn refresh_ai_translate(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(v) = ctx.core.prefs_get_ai_translate(json!({})) else {
            return;
        };
        let provider = str_field(&v, "provider");
        let base_url = str_field(&v, "base_url");
        let api_key = str_field(&v, "api_key");
        let model = str_field(&v, "model");
        let target_lang = str_field(&v, "target_lang");
        let style_preset = v.get("style_preset").and_then(Value::as_i64).unwrap_or(1) as i32;
        let layout_order = str_field(&v, "layout_order");
        let force_style = v.get("force_style").and_then(Value::as_bool).unwrap_or(false);
        let bilingual_mode = str_field(&v, "bilingual_mode");
        let concurrency = v.get("concurrency").and_then(Value::as_i64).unwrap_or(3) as i32;
        let glossary = str_field(&v, "glossary");
        let custom_orig_font = str_field(&v, "custom_orig_font");
        let custom_trans_font = str_field(&v, "custom_trans_font");
        let custom_orig_size = v.get("custom_orig_size").and_then(Value::as_i64).unwrap_or(72) as i32;
        let custom_trans_size = v.get("custom_trans_size").and_then(Value::as_i64).unwrap_or(56) as i32;
        let custom_line_gap = v.get("custom_line_gap").and_then(Value::as_i64).unwrap_or(4) as i32;
        let custom_orig_color = {
            let s = str_field(&v, "custom_orig_color");
            if s.is_empty() { "#FFD54F".to_string() } else { s }
        };
        let custom_orig_outline = {
            let s = str_field(&v, "custom_orig_outline");
            if s.is_empty() { "#000000".to_string() } else { s }
        };
        let custom_trans_color = {
            let s = str_field(&v, "custom_trans_color");
            if s.is_empty() { "#FFFFFF".to_string() } else { s }
        };
        let custom_trans_outline = {
            let s = str_field(&v, "custom_trans_outline");
            if s.is_empty() { "#000000".to_string() } else { s }
        };

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_ai_provider(provider.into());
                ui.set_pref_ai_base_url(base_url.into());
                ui.set_pref_ai_api_key(api_key.into());
                ui.set_pref_ai_model(model.into());
                ui.set_pref_ai_target_lang(target_lang.into());
                ui.set_pref_ai_style_preset(style_preset);
                ui.set_pref_ai_layout_order(layout_order.into());
                ui.set_pref_ai_force_style(force_style);
                ui.set_pref_ai_bilingual_mode(bilingual_mode.into());
                ui.set_pref_ai_concurrency(concurrency);
                ui.set_pref_ai_glossary(glossary.into());
                ui.set_pref_ai_custom_orig_font(custom_orig_font.into());
                ui.set_pref_ai_custom_trans_font(custom_trans_font.into());
                ui.set_pref_ai_custom_orig_size(custom_orig_size);
                ui.set_pref_ai_custom_trans_size(custom_trans_size);
                ui.set_pref_ai_custom_line_gap(custom_line_gap);
                ui.set_pref_ai_custom_orig_color_val(parse_hex_color(&custom_orig_color, slint::Color::from_rgb_u8(255, 213, 79)));
                ui.set_pref_ai_custom_orig_outline_val(parse_hex_color(&custom_orig_outline, slint::Color::from_rgb_u8(0, 0, 0)));
                ui.set_pref_ai_custom_trans_color_val(parse_hex_color(&custom_trans_color, slint::Color::from_rgb_u8(255, 255, 255)));
                ui.set_pref_ai_custom_trans_outline_val(parse_hex_color(&custom_trans_outline, slint::Color::from_rgb_u8(0, 0, 0)));
                ui.set_pref_ai_custom_orig_color(custom_orig_color.into());
                ui.set_pref_ai_custom_orig_outline(custom_orig_outline.into());
                ui.set_pref_ai_custom_trans_color(custom_trans_color.into());
                ui.set_pref_ai_custom_trans_outline(custom_trans_outline.into());
            }
        });
    });
}

pub fn select_ai_provider(ctx: &AppCtx, provider: String) {
    let (def_url, def_model) = match provider.as_str() {
        "deepseek" => ("https://api.deepseek.com", "deepseek-chat"),
        "openai" => ("https://api.openai.com/v1", "gpt-4o-mini"),
        "siliconflow" => ("https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-7B-Instruct"),
        "ollama" => ("http://127.0.0.1:11434/v1", "qwen2.5:7b"),
        _ => ("", ""),
    };
    let ui_weak = ctx.ui.clone();
    let p_clone = provider.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_ai_provider(p_clone.into());
            if !def_url.is_empty() {
                ui.set_pref_ai_base_url(def_url.into());
            }
            if !def_model.is_empty() {
                ui.set_pref_ai_model(def_model.into());
            }
            ui.set_pref_ai_test_status("".into());
        }
    });
}

#[allow(clippy::too_many_arguments)]
pub fn save_ai_translate(
    ctx: &AppCtx,
    provider: String,
    base_url: String,
    api_key: String,
    model: String,
    target_lang: String,
    style_preset: i32,
    layout_order: String,
    force_style: bool,
    bilingual_mode: String,
    concurrency: i32,
    glossary: String,
) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_set_ai_translate(json!({
            "provider": provider,
            "base_url": base_url,
            "api_key": api_key,
            "model": model,
            "target_lang": target_lang,
            "style_preset": style_preset,
            "layout_order": layout_order,
            "force_style": force_style,
            "bilingual_mode": bilingual_mode,
            "concurrency": concurrency,
            "glossary": glossary,
        })) {
            Ok(_) => {
                ctx.toast("已保存 AI 字幕翻译设置", false);
                refresh_ai_translate(&ctx);
    refresh_asr(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

fn parse_hex_color(raw: &str, fallback: slint::Color) -> slint::Color {
    let s = raw.trim().trim_start_matches('#');
    if s.len() != 6 {
        return fallback;
    }
    let Ok(r) = u8::from_str_radix(&s[0..2], 16) else { return fallback; };
    let Ok(g) = u8::from_str_radix(&s[2..4], 16) else { return fallback; };
    let Ok(b) = u8::from_str_radix(&s[4..6], 16) else { return fallback; };
    slint::Color::from_rgb_u8(r, g, b)
}

pub fn preview_ai_custom_colors(
    ctx: &AppCtx,
    orig_color: String,
    orig_outline: String,
    trans_color: String,
    trans_outline: String,
) {
    if let Some(ui) = ctx.ui.upgrade() {
        let cur_oc = ui.get_pref_ai_custom_orig_color_val();
        let cur_oo = ui.get_pref_ai_custom_orig_outline_val();
        let cur_tc = ui.get_pref_ai_custom_trans_color_val();
        let cur_to = ui.get_pref_ai_custom_trans_outline_val();
        ui.set_pref_ai_custom_orig_color_val(parse_hex_color(&orig_color, cur_oc));
        ui.set_pref_ai_custom_orig_outline_val(parse_hex_color(&orig_outline, cur_oo));
        ui.set_pref_ai_custom_trans_color_val(parse_hex_color(&trans_color, cur_tc));
        ui.set_pref_ai_custom_trans_outline_val(parse_hex_color(&trans_outline, cur_to));
    }
}

#[allow(clippy::too_many_arguments)]
pub fn save_ai_custom_style(
    ctx: &AppCtx,
    orig_font: String,
    trans_font: String,
    orig_size: i32,
    trans_size: i32,
    line_gap: i32,
    orig_color: String,
    orig_outline: String,
    trans_color: String,
    trans_outline: String,
) {
    let ui_weak = ctx.ui.clone();
    let oc = orig_color.clone();
    let oo = orig_outline.clone();
    let tc = trans_color.clone();
    let to = trans_outline.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_ai_style_preset(4);
            ui.set_pref_ai_custom_orig_color_val(parse_hex_color(&oc, slint::Color::from_rgb_u8(255, 213, 79)));
            ui.set_pref_ai_custom_orig_outline_val(parse_hex_color(&oo, slint::Color::from_rgb_u8(0, 0, 0)));
            ui.set_pref_ai_custom_trans_color_val(parse_hex_color(&tc, slint::Color::from_rgb_u8(255, 255, 255)));
            ui.set_pref_ai_custom_trans_outline_val(parse_hex_color(&to, slint::Color::from_rgb_u8(0, 0, 0)));
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_set_ai_translate(json!({
            "style_preset": 4,
            "custom_orig_font": orig_font,
            "custom_trans_font": trans_font,
            "custom_orig_size": orig_size,
            "custom_trans_size": trans_size,
            "custom_line_gap": line_gap,
            "custom_orig_color": orig_color,
            "custom_orig_outline": orig_outline,
            "custom_trans_color": trans_color,
            "custom_trans_outline": trans_outline,
        })) {
            Ok(_) => {
                ctx.toast("已保存自定义字幕样式", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn test_ai_translate(
    ctx: &AppCtx,
    provider: String,
    base_url: String,
    api_key: String,
    model: String,
) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_ai_testing(true);
            ui.set_pref_ai_test_status("正在测试接口连通性…".into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = ctx.core.prefs_test_ai_translate(json!({
            "provider": provider,
            "base_url": base_url,
            "api_key": api_key,
            "model": model,
        }));
        let msg = match res {
            Ok(v) => {
                let lat = v.get("latency_ms").and_then(Value::as_i64).unwrap_or(0);
                let mdl = str_field(&v, "model");
                let reply = str_field(&v, "reply");
                ctx.toast(format!("AI 接口连接成功（{} ms）", lat), false);
                format!("连接成功 · 模型：{} · 延迟 {} ms · 试译：「{}」", mdl, lat, reply)
            }
            Err(e) => {
                let err_txt = e.advice();
                ctx.toast(err_txt.clone(), true);
                format!("连接失败：{}", err_txt)
            }
        };
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_ai_testing(false);
                ui.set_pref_ai_test_status(msg.into());
            }
        });
    });
}

fn apply_asr_snapshot_to_ui(ctx: &AppCtx, v: &Value) {
    let enabled = v.get("enabled").and_then(Value::as_bool).unwrap_or(true);
    let default_model = str_field(v, "default_model");
    let backend = str_field(v, "backend");
    let language = str_field(v, "language");
    let auto_translate = v.get("auto_translate").and_then(Value::as_bool).unwrap_or(true);
    let mirror_base = str_field(v, "mirror_base");

    let mut sv_dl = false;
    let mut ko_dl = false;
    let mut tb_dl = false;
    if let Some(models) = v.get("models").and_then(Value::as_array) {
        for m in models {
            let key = str_field(m, "key");
            let dl = m.get("downloaded").and_then(Value::as_bool).unwrap_or(false);
            match key.as_str() {
                "sensevoice-small" => sv_dl = dl,
                "kotoba-whisper" => ko_dl = dl,
                "whisper-turbo" => tb_dl = dl,
                _ => {}
            }
        }
    }

    let eng = v.get("engine").unwrap_or(&Value::Null);
    let cpu_ready = eng.get("cpu_ready").and_then(Value::as_bool).unwrap_or(false);
    let gpu_ready = eng.get("gpu_ready").and_then(Value::as_bool).unwrap_or(false);
    let ffmpeg_ready = eng.get("ffmpeg_ready").and_then(Value::as_bool).unwrap_or(false);

    let hw = v.get("hardware").unwrap_or(&Value::Null);
    let has_vulkan = hw.get("has_vulkan").and_then(Value::as_bool).unwrap_or(false);
    let has_cuda = hw.get("has_cuda").and_then(Value::as_bool).unwrap_or(false);
    let gpu_render_active = hw.get("gpu_render_active").and_then(Value::as_bool).unwrap_or(false);
    let hw_reason = str_field(hw, "reason");
    let recommended_mode = str_field(hw, "recommended_mode");

    let mut legacy_count = 0i32;
    let mut legacy_bytes = 0u64;
    if let Some(arr) = v.get("legacy_models").and_then(Value::as_array) {
        legacy_count = arr.len() as i32;
        for item in arr {
            legacy_bytes += item.get("size").and_then(Value::as_u64).unwrap_or(0);
        }
    }
    let legacy_size = fmt_bytes(legacy_bytes);

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_asr_enabled(enabled);
            if !default_model.is_empty() {
                ui.set_pref_asr_default_model(default_model.into());
            }
            if !backend.is_empty() {
                ui.set_pref_asr_backend(backend.into());
            }
            if !language.is_empty() {
                ui.set_pref_asr_language(language.into());
            }
            ui.set_pref_asr_auto_translate(auto_translate);
            ui.set_pref_asr_mirror_base(mirror_base.into());
            ui.set_pref_asr_model_sensevoice_dl(sv_dl);
            ui.set_pref_asr_model_kotoba_dl(ko_dl);
            ui.set_pref_asr_model_turbo_dl(tb_dl);
            ui.set_pref_asr_cpu_ready(cpu_ready);
            ui.set_pref_asr_gpu_ready(gpu_ready);
            ui.set_pref_asr_ffmpeg_ready(ffmpeg_ready);
            ui.set_pref_asr_has_vulkan(has_vulkan);
            ui.set_pref_asr_has_cuda(has_cuda);
            ui.set_pref_asr_gpu_render_active(gpu_render_active);
            ui.set_pref_asr_hw_reason(hw_reason.into());
            if !recommended_mode.is_empty() {
                ui.set_pref_asr_recommended_mode(recommended_mode.into());
            }
            ui.set_pref_asr_legacy_count(legacy_count);
            ui.set_pref_asr_legacy_size(legacy_size.into());
        }
    });
}

pub fn refresh_asr(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Ok(v) = ctx.core.prefs_get_asr(json!({})) {
            apply_asr_snapshot_to_ui(&ctx, &v);
        }
    });
}

pub fn save_asr_prefs(
    ctx: &AppCtx,
    enabled: bool,
    default_model: String,
    backend: String,
    language: String,
    auto_translate: bool,
    mirror_base: String,
) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_set_asr(json!({
            "enabled": enabled,
            "default_model": default_model,
            "backend": backend,
            "language": language,
            "auto_translate": auto_translate,
            "mirror_base": mirror_base,
        })) {
            Ok(v) => {
                apply_asr_snapshot_to_ui(&ctx, &v);
                ctx.toast("已保存 AI 听译设置", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn download_asr_engine(ctx: &AppCtx, mode: String) {
    let ui_weak = ctx.ui.clone();
    let mode_label = match mode.as_str() {
        "cpu" => "CPU 引擎",
        "gpu" => "GPU 引擎",
        _ => "CPU + GPU 双引擎",
    };
    let start_msg = format!("正在准备下载 {}…", mode_label);
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_asr_downloading(true);
            ui.set_pref_asr_download_percent(0);
            ui.set_pref_asr_download_status(start_msg.into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = ctx.core.prefs_download_asr_engine(json!({ "mode": mode }));
        let (ok_msg, is_err) = match res {
            Ok(v) => {
                apply_asr_snapshot_to_ui(&ctx, &v);
                ctx.toast(format!("{} 安装完成", mode_label), false);
                (format!("{} 已就绪", mode_label), false)
            }
            Err(e) => {
                let err = e.advice();
                ctx.toast(err.clone(), true);
                (format!("下载失败：{}", err), true)
            }
        };
        let _ = is_err;
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_asr_downloading(false);
                ui.set_pref_asr_download_status(ok_msg.into());
            }
        });
    });
}

pub fn download_asr_model(ctx: &AppCtx, model: String, mirror_base: String) {
    let ui_weak = ctx.ui.clone();
    let start_msg = format!("正在下载模型 {}…", model);
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_asr_downloading(true);
            ui.set_pref_asr_download_percent(0);
            ui.set_pref_asr_download_status(start_msg.into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = ctx.core.prefs_download_asr_model(json!({
            "model": model,
            "mirror_base": mirror_base,
        }));
        let msg = match res {
            Ok(v) => {
                apply_asr_snapshot_to_ui(&ctx, &v);
                ctx.toast("模型下载完成", false);
                "模型已下载就绪".to_string()
            }
            Err(e) => {
                let err = e.advice();
                ctx.toast(err.clone(), true);
                format!("模型下载失败：{}", err)
            }
        };
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_asr_downloading(false);
                ui.set_pref_asr_download_status(msg.into());
            }
        });
    });
}

pub fn delete_asr_model(ctx: &AppCtx, model: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_delete_asr_model(json!({ "model": model })) {
            Ok(v) => {
                apply_asr_snapshot_to_ui(&ctx, &v);
                ctx.toast("已删除听写模型", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn purge_legacy_asr_models(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_purge_legacy_whisper_models(json!({})) {
            Ok(v) => {
                if let Some(st) = v.get("settings") {
                    apply_asr_snapshot_to_ui(&ctx, st);
                }
                let removed = v.get("removed").and_then(Value::as_u64).unwrap_or(0);
                let freed = v.get("freed_bytes").and_then(Value::as_u64).unwrap_or(0);
                ctx.toast(format!("已清理 {} 个旧模型，释放 {}", removed, fmt_bytes(freed)), false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn handle_asr_download_progress(ctx: &AppCtx, data: &Value) {
    let stage = str_field(data, "stage");
    let pct = data.get("percent").and_then(Value::as_i64).unwrap_or(0) as i32;
    let done = data.get("done").and_then(Value::as_u64).unwrap_or(0);
    let total = data.get("total").and_then(Value::as_u64).unwrap_or(0);
    let msg = if total > 0 {
        format!("{} · {}%（{} / {}）", stage, pct, fmt_bytes(done), fmt_bytes(total))
    } else {
        format!("{} · {}", stage, fmt_bytes(done))
    };
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_asr_downloading(true);
            ui.set_pref_asr_download_percent(pct.clamp(0, 100));
            ui.set_pref_asr_download_status(msg.into());
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn settings_nav_search_matches_chinese_and_english_keywords() {
        assert!(tab_matches(0, ""));
        assert!(tab_matches(0, "深色"));
        assert!(!tab_matches(0, "mpv.conf"));
        assert!(tab_matches(1, "mpv.conf"));
        assert!(tab_matches(1, "字幕 黑边"));
        assert!(tab_matches(8, "AI 翻译 DeepSeek"));
        assert!(tab_matches(8, "听译 SenseVoice GPU"));
        assert!(tab_matches(2, "Anime4K"));
        assert!(tab_matches(2, "补帧"));
        assert!(tab_matches(3, "弹幕"));
        assert!(tab_matches(4, "SOCKS5"));
        assert!(tab_matches(4, "优选"));
        assert!(tab_matches(5, "Trakt"));
        assert!(tab_matches(6, "快捷键"));
        assert!(tab_matches(7, "备份"));
    }

    #[test]
    fn shader_subtitles_cover_all_official_anime4k_levels() {
        for id in ["off", "ak_a", "ak_b", "ak_c", "ak_aa", "ak_bb", "ak_ca"] {
            assert!(!shader_subtitle_for(id).is_empty());
        }
    }

    #[test]
    fn update_settings_defaults_auto_check_to_false() {
        let parsed = parse_update_settings(&Value::Null, "2.0.0-dev");
        assert!(!parsed.auto_check);
        assert_eq!(parsed.channel, "stable");
        assert_eq!(parsed.current_version, "2.0.0-dev");
        assert!(parsed.can_self_update);

        let full = parse_update_settings(
            &json!({
                "channel": "prerelease",
                "auto_check": true,
                "proxy": "https://gh-proxy.com",
                "proxies": ["https://gh-proxy.com", "https://ghproxy.net"],
                "current_version": "2.0.0-build91",
                "can_self_update": false,
                "ignored_version": "v2.0.0-build92-pre",
                "last_update_error": "robocopy exit 16",
            }),
            "2.0.0",
        );
        assert!(full.auto_check);
        assert_eq!(full.channel, "prerelease");
        assert_eq!(full.proxies.len(), 2);
        assert_eq!(full.current_version, "2.0.0-build91");
        assert!(!full.can_self_update);
        assert_eq!(full.ignored_version, "v2.0.0-build92-pre");
        assert_eq!(full.last_update_error, "robocopy exit 16");
    }

    #[test]
    fn parse_check_result_matches_core_json_contract() {
        let payload = json!({
            "has_update": true,
            "current": "2.0.0-build91",
            "can_self_update": true,
            "ignored": false,
            "last_update_error": "",
            "proxy_used": "https://gh-proxy.com",
            "update": {
                "tag": "v2.0.0-build95",
                "version": "2.0.0-build95",
                "name": "LinPlayer 2.0.0-build95",
                "notes": "• 修复更新契约\n• 增加进度条",
                "html_url": "https://github.com/zzzwannasleep/LinPlayer/releases/tag/v2.0.0-build95",
                "asset_name": "LinPlayer-Windows-Native-v2.0.0-build95.zip",
                "asset_size": 44040192,
                "asset_url": "https://github.com/.../LinPlayer-Windows-Native-v2.0.0-build95.zip",
                "published_at": "2026-12-19T00:00:00Z",
                "prerelease": false
            }
        });
        let res = parse_check_result(&payload, "2.0.0");
        assert!(res.has_update);
        assert_eq!(res.current, "2.0.0-build91");
        assert!(res.can_self_update);
        assert!(!res.ignored);
        assert_eq!(res.proxy_used, "https://gh-proxy.com");
        let info = res.info.expect("update info should be parsed");
        assert_eq!(info.tag, "v2.0.0-build95");
        assert_eq!(info.version, "2.0.0-build95");
        assert_eq!(info.asset_size, 44_040_192);
        assert_eq!(info.published_at, "2026-12-19T00:00:00Z");
        assert!(!info.prerelease);
        assert!(format_found_update_status(&info, &res.proxy_used).contains("gh-proxy.com"));

        let none = parse_check_result(&json!({ "has_update": false, "update": null }), "2.0.0");
        assert!(!none.has_update);
        assert!(none.info.is_none());
    }

    #[test]
    fn parse_update_progress_handles_all_phases() {
        let dl = parse_update_progress(&json!({
            "phase": "downloading",
            "downloaded": 10_485_760,
            "total": 20_971_520,
            "percent": 50,
            "error": "",
            "error_code": "",
            "proxy_used": "https://ghproxy.net"
        }));
        assert_eq!(dl.phase, "downloading");
        assert_eq!(dl.percent, 50);
        let msg = format_progress_status(&dl);
        assert!(msg.contains("10.0 MB"));
        assert!(msg.contains("20.0 MB"));
        assert!(msg.contains("50%"));
        assert!(msg.contains("ghproxy.net"));

        let unknown = parse_update_progress(&json!({
            "phase": "downloading",
            "downloaded": 5_242_880,
            "total": 0,
            "percent": -1
        }));
        assert_eq!(unknown.percent, -1);
        assert!(format_progress_status(&unknown).contains("5.0 MB"));

        let ver = parse_update_progress(&json!({ "phase": "verifying" }));
        assert!(format_progress_status(&ver).contains("SHA-256"));

        let stg = parse_update_progress(&json!({ "phase": "staging" }));
        assert!(format_progress_status(&stg).contains("解压"));

        let fail = parse_update_progress(&json!({
            "phase": "failed",
            "error": "",
            "error_code": "checksum_mismatch"
        }));
        assert!(format_progress_status(&fail).contains("校验失败"));
    }

    #[test]
    fn sync_defaults_align_with_spec() {
        assert!(!parse_cross_server_resume(&Value::Null));
        assert!(!parse_cross_server_resume(&json!({})));
        assert!(parse_cross_server_resume(&json!({ "enabled": true })));

        let (en, range, prog) = parse_writeback_settings(&Value::Null);
        assert!(!en);
        assert_eq!(range, "all");
        assert!(prog);

        let (en2, range2, prog2) = parse_writeback_settings(&json!({
            "enabled": true,
            "range": "latest",
            "include_progress": false
        }));
        assert!(en2);
        assert_eq!(range2, "latest");
        assert!(!prog2);

        assert!(tab_matches(5, "WebDAV"));
        assert!(tab_matches(5, "云同步"));
    }

    #[test]
    fn watch_history_list_matches_core_contract() {
        let payload = json!([
            {
                "record_id": "https://emby.example:u1:episode:series:tmdb:123:s01:e02",
                "scope_key": "https://emby.example:u1",
                "server_name": "主力 Emby",
                "media_kind": "episode",
                "title": "第 2 集",
                "series_title": "某剧",
                "season_number": 1,
                "episode_number": 2,
                "last_emby_item_id": "456",
                "last_position_ticks": 12_000_000_000_i64,
                "run_time_ticks": 24_000_000_000_i64,
                "played": false,
                "last_played_at": 1_760_000_000_000_i64
            },
            {
                "record_id": "https://old.example:u2:movie:movie:tmdb:99",
                "scope_key": "https://old.example:u2",
                "server_name": "",
                "removed": true,
                "media_kind": "movie",
                "title": "沙丘",
                "last_emby_item_id": "789",
                "last_position_ticks": 0,
                "run_time_ticks": 90_000_000_000_i64,
                "played": true,
                "last_played_at": 1_760_000_100_000_i64
            }
        ]);
        let rows = parse_watch_history_list(&payload);
        assert_eq!(rows.len(), 2);
        assert_eq!(
            rows[0].id.as_str(),
            "https://emby.example:u1:episode:series:tmdb:123:s01:e02"
        );
        assert_eq!(rows[0].item_id.as_str(), "456");
        assert_eq!(rows[0].title.as_str(), "某剧 · 第 2 集");
        assert_eq!(rows[0].subtitle.as_str(), "剧集 S01E02");
        assert_eq!(rows[0].server_name.as_str(), "主力 Emby");
        assert_eq!(rows[0].progress_text.as_str(), "50%");
        assert!(!rows[0].watched_at.is_empty());

        assert_eq!(rows[1].server_name.as_str(), "已移除服务器");
        assert_eq!(rows[1].subtitle.as_str(), "电影");
        assert_eq!(rows[1].progress_text.as_str(), "已看完");
    }

    #[test]
    fn restore_report_matches_core_contract() {
        let payload = json!({
            "scanned": 15,
            "total_records": 82,
            "offset": 0,
            "next_offset": 15,
            "truncated": true,
            "auto_restored": 4,
            "updated_records": 7,
            "errors": ["搜索「某剧」失败: timeout"],
            "prompt_candidates": [
                {
                    "record": {
                        "record_id": "r1",
                        "title": "第 3 集",
                        "series_title": "某剧",
                        "last_position_ticks": 6_000_000_000_i64,
                        "run_time_ticks": 24_000_000_000_i64,
                        "played": false
                    },
                    "matched_item": {
                        "id": "m1",
                        "name": "第 3 集",
                        "series_name": "某剧（重制版）"
                    },
                    "confidence": "possible",
                    "reason": "剧名 + 季集号匹配"
                }
            ]
        });
        let r = parse_restore_report(&payload);
        assert_eq!(r.scanned, 15);
        assert_eq!(r.total_records, 82);
        assert_eq!(r.next_offset, 15);
        assert!(r.truncated);
        assert_eq!(r.auto_restored, 4);
        assert_eq!(r.updated_records, 7);
        assert_eq!(r.errors.len(), 1);
        assert_eq!(r.prompt_candidates.len(), 1);
        let c = &r.prompt_candidates[0];
        assert_eq!(c.source_title, "某剧 · 第 3 集");
        assert_eq!(c.matched_title, "某剧（重制版） · 第 3 集");
        assert_eq!(c.confidence_label, "可能匹配");
        assert_eq!(c.progress_text, "25%");
    }

    #[test]
    fn writeback_status_and_sync_account_parse_correctly() {
        let wb = parse_writeback_status(&json!({
            "enabled": true,
            "pending": 1,
            "running": 0,
            "succeeded_recent": 3,
            "failed_recent": 1,
            "last_error": "HTTP 404",
            "items": [{
                "task_id": "wb-1",
                "title": "沙丘",
                "target_server": "https://b.example",
                "state": "failed",
                "played": true,
                "position_ticks": 0,
                "attempts": 5,
                "last_error": "目标条目不存在(HTTP 404)"
            }]
        }));
        assert!(wb.enabled);
        assert_eq!(wb.pending, 1);
        assert_eq!(wb.failed_recent, 1);
        assert_eq!(wb.items[0].state_label, "失败");
        assert_eq!(wb.items[0].progress_text, "已看完");

        // connected 布尔为 true 时即使 username 为空也必须视为已连接
        let (conn, name, reauth) = parse_sync_account(&json!({
            "service": "trakt",
            "connected": true,
            "username": "",
            "user_id": "12345",
            "needs_reauth": true
        }));
        assert!(conn);
        assert_eq!(name, "12345");
        assert!(reauth);

        let (conn2, _, _) = parse_sync_account(&json!({
            "service": "bangumi",
            "connected": false,
            "username": "stale_name"
        }));
        assert!(!conn2);
    }

    #[test]
    fn backup_preview_and_webdav_config_parse_correctly() {
        let p = parse_backup_preview(&json!({
            "from": "windows-slint",
            "export_time": 1_760_000_000,
            "accounts": 2,
            "has_accounts": true,
            "account_names": ["主力服", "备用服"],
            "has_prefs": true,
            "has_danmaku": false,
            "has_proxy": true,
            "has_sync_accounts": false,
            "has_companion": true,
            "has_theme": true,
            "warnings": ["检测到 1 条损坏条目"]
        }));
        assert_eq!(p.accounts, 2);
        assert_eq!(p.account_names, vec!["主力服", "备用服"]);
        assert!(p.has_prefs && !p.has_danmaku && p.has_proxy && p.has_companion);
        assert_eq!(p.warnings.len(), 1);
        assert_eq!(
            format_stripped_secrets(&["trakt_token".into(), "uhd_danmaku_token".into()]),
            "Trakt 令牌、UHD 弹幕源 Token"
        );

        let wd = parse_webdav_config(&json!({
            "enabled": true,
            "endpoint": "https://dav.example.com/lp/",
            "username": "alice",
            "has_password": true,
            "has_passphrase": true,
            "state": "needs_initial_choice",
            "etag_supported": false,
            "summary": { "accounts": 3, "history_count": 42, "devices": 2 }
        }));
        assert!(!wd.scope_accounts);
        assert!(!wd.scope_credentials);
        assert!(wd.scope_prefs && wd.scope_history && wd.scope_favorites && wd.scope_hidden_resume);
        assert!(!wd.etag_supported);
        assert!(wd.initial_summary.contains("账号 3 个"));
        assert!(wd.initial_summary.contains("历史 42 条"));

        assert!(is_non_lan_http_url("http://dav.example.com/"));
        assert!(!is_non_lan_http_url("http://192.168.1.10:5005/"));
        assert!(!is_non_lan_http_url("http://localhost:8080/"));
        assert!(!is_non_lan_http_url("https://dav.example.com/"));
    }
}
