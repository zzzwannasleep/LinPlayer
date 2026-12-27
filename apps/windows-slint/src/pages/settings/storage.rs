use std::path::Path;
use std::rc::Rc;
use std::sync::{LazyLock, Mutex};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::pages::{AppCtx, home, library, servers, str_field};
use crate::{BlockedItemRow, win_chrome};

use super::{fmt_bytes, format_epoch_ts};

static PENDING_BACKUP_IMPORT: LazyLock<Mutex<Option<PendingImportSource>>> =
    LazyLock::new(|| Mutex::new(None));

#[derive(Clone, Debug)]
enum PendingImportSource {
    Path(String),
    Content(String),
}

#[derive(Clone, Debug, PartialEq)]
pub(super) struct BackupPreviewDto {
    pub(super) from: String,
    pub(super) export_time: i64,
    pub(super) accounts: i32,
    pub(super) has_accounts: bool,
    pub(super) account_names: Vec<String>,
    pub(super) has_prefs: bool,
    pub(super) has_danmaku: bool,
    pub(super) has_proxy: bool,
    pub(super) has_sync_accounts: bool,
    pub(super) has_companion: bool,
    pub(super) has_theme: bool,
    pub(super) warnings: Vec<String>,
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

pub(super) fn format_stripped_secrets(items: &[String]) -> String {
    items
        .iter()
        .map(|s| secret_label(s))
        .collect::<Vec<_>>()
        .join("、")
}

pub(super) fn parse_backup_preview(v: &Value) -> BackupPreviewDto {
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
            home::load_force(&ctx);
            library::load_views_only_force(&ctx);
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

// ── 备份搬迁 · 二维码口令 · 诊断反馈 ──────────────────────────────────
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
            servers::refresh_accounts_silent(&ctx);
            super::load(&ctx, &ctx.app_version);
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
