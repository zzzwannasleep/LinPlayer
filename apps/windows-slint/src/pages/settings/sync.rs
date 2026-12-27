use std::collections::HashMap;
use std::rc::Rc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{LazyLock, Mutex};
use std::time::{Duration, Instant};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Model, ModelRc, SharedString, VecModel};

use crate::pages::{AppCtx, str_field};
use crate::{RestoreCandidateRow, WatchHistoryRow, WritebackTaskRow, win_chrome};

use super::format_epoch_ts;

// ── 9. 同步记录 · 跨服回传 · Trakt & Bangumi · 观看历史 · WebDAV 云同步 ──
const TICKS_PER_SEC: f64 = 10_000_000.0;
const RESTORE_SCAN_PAGE_LIMIT: i64 = 15;
const TRAKT_MAX_TRANSIENT_ERRORS: u32 = 6;

static TRAKT_POLL_GEN: AtomicU64 = AtomicU64::new(0);
static DUCKLOG_POLL_GEN: AtomicU64 = AtomicU64::new(0);
static RESTORE_CANDIDATE_RAW: LazyLock<Mutex<Vec<Value>>> =
    LazyLock::new(|| Mutex::new(Vec::new()));
static WEBDAV_PRESERVED_SCOPES: LazyLock<Mutex<HashMap<String, bool>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

#[derive(Clone, Debug, PartialEq)]
pub(super) struct WritebackStatusDto {
    pub(super) enabled: bool,
    pub(super) pending: i32,
    pub(super) running: i32,
    pub(super) succeeded_recent: i32,
    pub(super) failed_recent: i32,
    pub(super) last_error: String,
    pub(super) items: Vec<WritebackTaskDto>,
}

#[derive(Clone, Debug, PartialEq)]
pub(super) struct WritebackTaskDto {
    pub(super) task_id: String,
    pub(super) title: String,
    pub(super) target_server: String,
    pub(super) state: String,
    pub(super) state_label: String,
    pub(super) progress_text: String,
    pub(super) attempts: i32,
    pub(super) last_error: String,
}

#[derive(Clone, Debug, PartialEq)]
pub(super) struct RestoreCandidateDto {
    pub(super) index: i32,
    pub(super) record_id: String,
    pub(super) source_title: String,
    pub(super) matched_title: String,
    pub(super) confidence: String,
    pub(super) confidence_label: String,
    pub(super) reason: String,
    pub(super) progress_text: String,
    pub(super) raw: Value,
}

#[derive(Clone, Debug, PartialEq)]
pub(super) struct RestoreReportDto {
    pub(super) scanned: i32,
    pub(super) total_records: i32,
    #[allow(dead_code)]
    pub(super) offset: i32,
    pub(super) next_offset: i32,
    pub(super) truncated: bool,
    pub(super) auto_restored: i32,
    pub(super) updated_records: i32,
    pub(super) errors: Vec<String>,
    pub(super) prompt_candidates: Vec<RestoreCandidateDto>,
}

#[derive(Clone, Debug, PartialEq)]
pub(super) struct WebdavConfigDto {
    pub(super) enabled: bool,
    pub(super) endpoint: String,
    pub(super) username: String,
    pub(super) has_password: bool,
    pub(super) has_passphrase: bool,
    pub(super) etag_supported: bool,
    pub(super) state: String,
    pub(super) last_sync_at: String,
    pub(super) last_error: String,
    pub(super) pending_plugins: String,
    pub(super) scope_accounts: bool,
    pub(super) scope_prefs: bool,
    pub(super) scope_history: bool,
    pub(super) scope_favorites: bool,
    pub(super) scope_hidden_resume: bool,
    pub(super) scope_credentials: bool,
    pub(super) extra_scopes: HashMap<String, bool>,
    pub(super) initial_summary: String,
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

pub(super) fn parse_cross_server_resume(v: &Value) -> bool {
    v.as_bool()
        .or_else(|| v.get("enabled").and_then(Value::as_bool))
        .unwrap_or(false)
}

pub(super) fn parse_writeback_settings(wb: &Value) -> (bool, String, bool) {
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

pub(super) fn parse_sync_account(v: &Value) -> (bool, String, bool) {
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

pub(super) fn parse_watch_history_list(v: &Value) -> Vec<WatchHistoryRow> {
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

pub(super) fn parse_writeback_status(v: &Value) -> WritebackStatusDto {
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

pub(super) fn parse_restore_report(v: &Value) -> RestoreReportDto {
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
    if let Some(n) = summary
        .get("history_count")
        .or_else(|| summary.get("history"))
        .and_then(Value::as_i64)
    {
        parts.push(format!("历史 {n} 条"));
    }
    if let Some(n) = summary.get("devices").and_then(Value::as_i64) {
        parts.push(format!("设备 {n} 台"));
    }
    if let Some(ts) = summary
        .get("prefs_updated_at")
        .or_else(|| summary.get("updated_at_ms"))
        .and_then(Value::as_i64)
    {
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

pub(super) fn parse_webdav_config(v: &Value) -> WebdavConfigDto {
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

pub(super) fn is_non_lan_http_url(url: &str) -> bool {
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
