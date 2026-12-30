mod ai;
mod arnet;
mod danmaku;
mod interp;
mod network;
mod online_sub;
mod playback;
mod shortcuts;
mod storage;
mod sync;
mod theme;
mod update;

#[cfg(test)]
mod tests;

use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::{DanmakuSourceRow, HomeServerToggleRow};

use super::{AppCtx, localmedia, str_field};

pub use ai::*;
pub use arnet::{
    prepare_arnet, refresh_arnet, refresh_shaders, remove_arnet, set_shader_level,
};
pub(crate) use arnet::shader_subtitle_for;
pub use danmaku::*;
pub use interp::*;
pub use network::*;
pub use online_sub::*;
pub use playback::*;
pub use shortcuts::*;
pub use storage::*;
pub use sync::*;
pub use theme::*;
pub use update::*;

/// 左侧设置导航关键词实时匹配(支持中文功能名与英文参数关键词)
pub fn tab_matches(tab_id: i32, query: &str) -> bool {
    let q = query.trim().to_lowercase();
    if q.is_empty() {
        return true;
    }
    let hay = match tab_id {
        0 => "外观 首页 主题 深色 浅色 纯黑 纯白 详情页 背景 模糊 合集 日历 提醒 通知 theme dark light blur calendar",
        1 => "播放 解码 硬解 软解 d3d11va 倍速 速度 跳过 片头 片尾 在线 杜比 缩略图 阈值 已看 字幕 音轨 语言 正则 缩放 位置 黑边 描边 粗体 窗口 截图 外部 mpv.conf hwdec speed skip dolby subtitle audio regex screenshot 在线字幕 迅雷 伪射手 assrt opensubtitles subhd zimuku 字幕库 射手 验证码 扫码",
        8 => "ai 字幕 翻译 听译 语音 识别 asr whisper sensevoice kotoba cpu gpu vulkan cuda deepseek openai ollama 硅基流动 样式 排布 术语 导出 模型 引擎 translate",
        9 => "刮削 媒体库 本地 网盘 线程 并发 ai 规则包 tmdb scraper localmedia clouddrive rules",
        2 => "画质 增强 超分 着色器 anime4k arnet 神经网络 老番 线条 修复 清晰 补帧 帧率 显卡 gpu 插帧 shader upscale interp",
        3 => "弹幕 透明 不透明度 区域 字号 速度 行数 置顶 置底 合并 加粗 热力图 弹幕源 弹弹play 屏蔽词 缓存 danmaku",
        4 => "网络 加速 代理 http socks5 多线程 预取 缓存 线程 预加载 预热 片头 cf cloudflare 优选 ip 测速 proxy prefetch preload",
        5 => "同步 账号 跨服 续播 回传 trakt bangumi 番组 观看 记录 历史 恢复 屏蔽 解除 webdav 云同步 cloud sync history blocked",
        6 => "快捷键 键位 改键 鼠标 手势 冲突 shortcut hotkey mouse",
        7 => "存储 数据 目录 缓存 清理 快捷方式 备份 导出 导入 口令 搬迁 更新 检查 镜像 诊断 反馈 版本 关于 storage cache backup update diagnostics about",
        _ => "",
    };
    q.split_whitespace().all(|tok| hay.contains(tok))
}

/// 并发拉取设置页全部核心层真值(改完即生效，失败回滚)。
pub fn load(ctx: &AppCtx, app_version: &str) {
    let ctx = ctx.clone();
    let ver = app_version.to_string();
    refresh_shaders(&ctx);
    refresh_arnet(&ctx);
    refresh_interp(&ctx);
    refresh_ai_translate(&ctx);
    refresh_asr(&ctx);
    refresh_online_sub_config(&ctx);
    localmedia::load_scraper_settings(&ctx);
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

pub(super) fn fmt_bytes(b: u64) -> String {
    if b >= 1_073_741_824 {
        format!("{:.1} GB", b as f64 / 1_073_741_824.0)
    } else if b >= 1_048_576 {
        format!("{:.1} MB", b as f64 / 1_048_576.0)
    } else {
        format!("{:.0} KB", (b as f64 / 1024.0).max(0.0))
    }
}

/// 将 epoch 秒或毫秒格式化为可读日期时间（UTC+0 / 简易 Gregorian 转换，无需引入 chrono）
pub(super) fn format_epoch_ts(raw: i64) -> String {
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
