use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::pages::{AppCtx, UpdateInfoCache, str_field};
use crate::win_chrome;

use super::fmt_bytes;

// ── 12. 更新 ──────────────────────────────────────────────────────────

#[derive(Clone, Debug, PartialEq)]
pub(super) struct ParsedUpdateSettings {
    pub(super) channel: String,
    pub(super) auto_check: bool,
    pub(super) proxy: String,
    pub(super) proxies: Vec<String>,
    pub(super) current_version: String,
    pub(super) can_self_update: bool,
    pub(super) ignored_version: String,
    pub(super) last_update_error: String,
}

pub(super) fn parse_update_settings(v: &Value, fallback_version: &str) -> ParsedUpdateSettings {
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
pub(super) struct ParsedCheckResult {
    pub(super) has_update: bool,
    pub(super) current: String,
    pub(super) can_self_update: bool,
    pub(super) ignored: bool,
    pub(super) last_update_error: String,
    pub(super) proxy_used: String,
    pub(super) info: Option<UpdateInfoCache>,
}

pub(super) fn parse_check_result(v: &Value, fallback_version: &str) -> ParsedCheckResult {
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
pub(super) struct ParsedUpdateProgress {
    pub(super) phase: String,
    pub(super) downloaded: i64,
    pub(super) total: i64,
    pub(super) percent: i32,
    pub(super) error: String,
    pub(super) error_code: String,
    pub(super) proxy_used: String,
    #[allow(dead_code)]
    pub(super) tag: String,
    #[allow(dead_code)]
    pub(super) asset_name: String,
    #[allow(dead_code)]
    pub(super) file: String,
}

pub(super) fn parse_update_progress(p: &Value) -> ParsedUpdateProgress {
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

pub(super) fn format_progress_status(p: &ParsedUpdateProgress) -> String {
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

pub(super) fn format_found_update_status(info: &UpdateInfoCache, proxy_used: &str) -> String {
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
