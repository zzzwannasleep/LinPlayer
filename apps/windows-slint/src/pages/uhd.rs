use std::rc::Rc;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Model, ModelRc, SharedString, VecModel};

use crate::{UhdLibraryItem, UhdSpeedLineItem, UhdWatchPartyMemberItem, win_chrome};

use super::{AppCtx, home, library, player, servers, str_field};

const GIB: f64 = 1073741824.0;
const UHD_PORTAL_BASE: &str = "https://www.uhdnow.com";

fn fmt_bytes(bytes: i64) -> String {
    if bytes <= 0 {
        return "0 GB".to_string();
    }
    let gb = (bytes as f64) / GIB;
    if gb >= 1024.0 {
        format!("{:.2} TB", gb / 1024.0)
    } else if gb >= 100.0 {
        format!("{gb:.0} GB")
    } else {
        format!("{gb:.1} GB")
    }
}

fn short_iso(s: &str) -> String {
    if s.len() >= 16 {
        s[5..16].replace('T', " ")
    } else {
        s.to_string()
    }
}

fn short_date(s: &str) -> String {
    if s.len() >= 10 {
        s[..10].to_string()
    } else {
        s.to_string()
    }
}

fn now_unix_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn is_anime_hall_key(sys_key: &str) -> bool {
    // 严格对齐 UHD streaming.json：动漫馆仅允许以下 5 个 system_key
    //（提交 anime_series 等范围外集合会导致服务端把排列退回普通馆！）
    matches!(
        sys_key,
        "anime_ongoing" | "anime_asia" | "anime_cn" | "anime_other" | "anime_movies"
    )
}

fn phase_label(phase: &str) -> &'static str {
    match phase {
        "preparing" => "等待房主起播",
        "loading" => "正在加载",
        "aligning" => "对齐进度中",
        "waiting" => "等待房主恢复",
        "playing" => "同步播放中",
        "paused" => "已暂停",
        "buffering" => "缓冲中",
        "ended" => "已播完",
        _ => "待同步",
    }
}

fn member_status_label(st: &str) -> &'static str {
    match st {
        "ready" => "已就绪",
        "loading" => "加载中",
        "buffering" => "缓冲中",
        "error" => "异常",
        "gesture" => "待确认",
        "" => "在线",
        _ => "在线",
    }
}

// ---------------------------------------------------------------- 同看实时双向同步状态

#[derive(Default)]
struct WpRuntimeState {
    connected: bool,
    is_host: bool,
    room_id: String,
    revision: i64,
    epoch: i64,
    phase: String,
    position_ms: i64,
    server_ms: i64,
    clock_offset_ms: i64,
    rate: f64,
    media_item_id: String,
    media_asset_id: String,
    // 本地播放器状态缓存
    player_active: bool,
    local_pos_ms: i64,
    local_paused: bool,
    local_rate: f64,
    // 防抖与防回环标记
    last_host_emit_at: Option<Instant>,
    last_host_paused: Option<bool>,
    last_host_pos_ms: i64,
    last_host_rate: f64,
    last_align_rev: i64,
    last_member_seek_at: Option<Instant>,
    last_loaded_epoch: i64,
}

static WP_STATE: OnceLock<Mutex<WpRuntimeState>> = OnceLock::new();

fn wp_state() -> &'static Mutex<WpRuntimeState> {
    WP_STATE.get_or_init(|| {
        Mutex::new(WpRuntimeState {
            rate: 1.0,
            local_rate: 1.0,
            last_host_rate: 1.0,
            ..Default::default()
        })
    })
}

pub fn is_watch_party_active() -> bool {
    wp_state().lock().map(|g| g.connected).unwrap_or(false)
}

fn mask_danmu_url(raw: &str) -> String {
    if let Some(pos) = raw.find("/api/v1/danmu/") {
        let prefix = &raw[..pos + "/api/v1/danmu/".len()];
        let tok = &raw[pos + "/api/v1/danmu/".len()..];
        if tok.len() > 8 {
            return format!("{prefix}{}••••{}", &tok[..4], &tok[tok.len() - 4..]);
        }
    }
    raw.to_string()
}

fn read_account_lines(ctx: &AppCtx) -> (String, Vec<UhdSpeedLineItem>) {
    let accounts = ctx
        .core
        .account_list_accounts(json!({}))
        .unwrap_or(Value::Null);
    let mut srv_id = String::new();
    let mut rows = Vec::new();
    if let Some(arr) = accounts.as_array() {
        if let Some(acc) = arr
            .iter()
            .find(|a| a.get("active").and_then(Value::as_bool).unwrap_or(false))
        {
            srv_id = str_field(acc, "server");
            let active_idx = acc
                .get("active_line")
                .and_then(Value::as_u64)
                .unwrap_or(0) as usize;
            if let Some(larr) = acc.get("lines").and_then(Value::as_array) {
                for (i, l) in larr.iter().enumerate() {
                    let id = str_field(l, "id");
                    let name = str_field(l, "name");
                    let url = str_field(l, "url");
                    let desc_raw = str_field(l, "remark");
                    // 防隐私泄露：绝不在界面备注里回显 URL/域名
                    let desc = if desc_raw.starts_with("http://") || desc_raw.starts_with("https://") {
                        String::new()
                    } else {
                        desc_raw
                    };
                    rows.push(UhdSpeedLineItem {
                        id: SharedString::from(id),
                        name: SharedString::from(name),
                        url: SharedString::from(url),
                        description: SharedString::from(desc),
                        active: i == active_idx,
                        result_text: SharedString::default(),
                        testing: false,
                    });
                }
            }
        }
    }
    (srv_id, rows)
}

fn read_uhd_danmu_url(ctx: &AppCtx) -> String {
    ctx.core
        .danmaku_get_danmaku_config(json!({}))
        .ok()
        .and_then(|v| {
            v.as_array().and_then(|arr| {
                arr.iter()
                    .find(|s| str_field(s, "id") == "uhd-builtin")
                    .map(|s| str_field(s, "api_url"))
            })
        })
        .unwrap_or_default()
}

// ---------------------------------------------------------------- 1. 概览与账户服务

pub fn load_account_panel(ctx: &AppCtx) {
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_uhd_loading(true);
            ui.set_uhd_status("".into());
        }
    });

    std::thread::spawn(move || {
        let mut status_err = String::new();
        // uhd.traffic 内部同时会触发 SyncDanmuSource 自动回填弹幕源
        let tr = ctx.core.uhd_traffic(json!({}));
        let sub = ctx.core.uhd_subscription(json!({}));
        let (_, lines) = read_account_lines(&ctx);
        let danmu_url = read_uhd_danmu_url(&ctx);
        let danmu_display = if danmu_url.is_empty() {
            "暂未生成（请先刷新线路）".to_string()
        } else {
            mask_danmu_url(&danmu_url)
        };

        let (unlimited, headline, detail, ratio, updated) = match tr {
            Ok(v) => {
                let unl = v
                    .get("display_unlimited_traffic")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let used = v.get("used_bytes").and_then(Value::as_i64).unwrap_or(0);
                let limit = v.get("limit_bytes").and_then(Value::as_i64).unwrap_or(0);
                let upd = short_iso(&str_field(&v, "updated_at"));
                let left = (limit - used).max(0);
                let r = if limit > 0 {
                    ((used as f64) / (limit as f64)).clamp(0.0, 1.0) as f32
                } else {
                    0.0
                };
                let hl = if unl {
                    "不限流量".to_string()
                } else {
                    fmt_bytes(left)
                };
                let det = if unl {
                    format!("本月已用 {}", fmt_bytes(used))
                } else {
                    format!("已用 {} / 月额 {}", fmt_bytes(used), fmt_bytes(limit))
                };
                (unl, hl, det, r, upd)
            }
            Err(e) => {
                status_err = format!("流量读取失败：{}", e.advice());
                (false, "—".into(), String::new(), 0.0, String::new())
            }
        };

        let (plan_name, plan_type, is_trial, expires, sub_at, renew_txt, limits_txt, allow_dl) =
            match sub {
                Ok(v) => {
                    let plan = v.get("plan");
                    let pname = plan
                        .and_then(|p| p.get("name"))
                        .and_then(Value::as_str)
                        .unwrap_or("UHD 订阅")
                        .to_string();
                    let ptype = plan
                        .and_then(|p| p.get("plan_type"))
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .to_string();
                    let trial = v.get("is_trial").and_then(Value::as_bool).unwrap_or(false);
                    let exp = short_date(&str_field(&v, "expires_at"));
                    let sat = short_date(&str_field(&v, "subscribed_at"));
                    let rday = v.get("renew_day").and_then(Value::as_i64).unwrap_or(0);
                    let auto_r = v.get("auto_renew").and_then(Value::as_bool).unwrap_or(false);
                    let renew = format!(
                        "每月 {rday} 日重置 · {}",
                        if auto_r { "已开自动续费" } else { "手动续费" }
                    );
                    let dl = v
                        .get("allow_download")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    (pname, ptype, trial, exp, sat, renew, String::new(), dl)
                }
                Err(e) => {
                    if status_err.is_empty() {
                        status_err = format!("套餐读取失败：{}", e.advice());
                    }
                    (
                        String::new(),
                        String::new(),
                        false,
                        String::new(),
                        String::new(),
                        String::new(),
                        String::new(),
                        false,
                    )
                }
            };

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_uhd_loading(false);
                ui.set_uhd_status(status_err.into());
                ui.set_uhd_traffic_unlimited(unlimited);
                ui.set_uhd_traffic_headline(headline.into());
                ui.set_uhd_traffic_detail(detail.into());
                ui.set_uhd_traffic_ratio(ratio);
                ui.set_uhd_traffic_updated(updated.into());
                ui.set_uhd_sub_plan_name(plan_name.into());
                ui.set_uhd_sub_plan_type(plan_type.into());
                ui.set_uhd_sub_is_trial(is_trial);
                ui.set_uhd_sub_expires_at(expires.into());
                ui.set_uhd_sub_subscribed_at(sub_at.into());
                ui.set_uhd_sub_renew_text(renew_txt.into());
                ui.set_uhd_sub_limits_text(limits_txt.into());
                ui.set_uhd_sub_allow_download(allow_dl);
                ui.set_uhd_danmu_url(danmu_url.into());
                ui.set_uhd_danmu_display(danmu_display.into());
                ui.set_uhd_speed_lines(ModelRc::from(Rc::new(VecModel::from(lines))));
            }
        });
    });
}

pub fn sync_lines(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let (srv_id, _) = read_account_lines(&ctx);
        if srv_id.is_empty() {
            ctx.toast("未找到当前活跃的 UHD 账号", true);
            return;
        }
        match ctx.core.account_sync_lines(json!({ "server_id": srv_id })) {
            Ok(_) => {
                ctx.toast("已重新获取最新播放线路并同步弹幕源", false);
                servers::refresh_accounts_silent(&ctx);
                load_account_panel(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn sync_danmu_source(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx.core.uhd_traffic(json!({}));
        let url = read_uhd_danmu_url(&ctx);
        let disp = mask_danmu_url(&url);
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_uhd_danmu_url(url.into());
                ui.set_uhd_danmu_display(disp.into());
            }
        });
        ctx.toast("UHD 官方弹幕 API 已自动回填至「设置 → 弹幕源」", false);
    });
}

pub fn copy_text(ctx: &AppCtx, text: String, label: &str) {
    if text.trim().is_empty() {
        ctx.toast("没有可复制的内容", true);
        return;
    }
    win_chrome::copy_to_clipboard(&text);
    ctx.toast(format!("已复制{label}"), false);
}

pub fn open_portal(ctx: &AppCtx, subpath: String) {
    let clean = subpath.trim().trim_start_matches('/');
    let url = if clean.is_empty() {
        format!("{UHD_PORTAL_BASE}/user")
    } else {
        format!("{UHD_PORTAL_BASE}/{clean}")
    };
    win_chrome::open_external(&url);
    ctx.toast("已在浏览器打开 UHDNow 官方服务页", false);
}

// ---------------------------------------------------------------- 2. 馆与合集开关/排序

pub fn load_library_prefs(ctx: &AppCtx) {
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_uhd_loading(true);
            ui.set_uhd_status("".into());
        }
    });

    std::thread::spawn(move || match ctx.core.uhd_get_library_prefs(json!({})) {
        Ok(v) => {
            let prefs = v.get("preferences");
            let mode = prefs
                .and_then(|p| p.get("mode"))
                .and_then(Value::as_str)
                .unwrap_or("normal")
                .to_string();
            let pref_ids: Option<Vec<String>> = {
                let key = if mode == "anime" {
                    "anime_collection_ids"
                } else {
                    "normal_collection_ids"
                };
                prefs
                    .and_then(|p| p.get(key))
                    .and_then(Value::as_array)
                    .map(|arr| {
                        arr.iter()
                            .filter_map(Value::as_str)
                            .map(|s| s.to_string())
                            .collect()
                    })
            };

            let mut all_cols: Vec<(i64, String, String, String, String)> = Vec::new();
            if let Some(arr) = v.get("collections").and_then(Value::as_array) {
                for c in arr {
                    let id = str_field(c, "id");
                    let name = str_field(c, "name");
                    let mtype = str_field(c, "media_type");
                    let kind = str_field(c, "kind");
                    let sys_key = str_field(c, "system_key");
                    let ord = c.get("ord").and_then(Value::as_i64).unwrap_or(999);
                    if !id.is_empty() {
                        if mode == "anime" && !is_anime_hall_key(&sys_key) {
                            continue;
                        }
                        all_cols.push((ord, id, name, mtype, kind));
                    }
                }
            }
            all_cols.sort_by_key(|x| x.0);

            let mut ordered: Vec<(String, String, String, String, bool)> = Vec::new();
            if let Some(ids) = pref_ids {
                for pid in &ids {
                    if let Some((_, id, name, mt, k)) = all_cols.iter().find(|x| &x.1 == pid) {
                        ordered.push((id.clone(), name.clone(), mt.clone(), k.clone(), true));
                    }
                }
                for (_, id, name, mt, k) in &all_cols {
                    if !ids.iter().any(|x| x == id) {
                        ordered.push((id.clone(), name.clone(), mt.clone(), k.clone(), false));
                    }
                }
            } else {
                for (_, id, name, mt, k) in all_cols {
                    ordered.push((id, name, mt, k, true));
                }
            }

            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    let rows: Vec<UhdLibraryItem> = ordered
                        .into_iter()
                        .map(|(id, name, mt, k, vis)| UhdLibraryItem {
                            id: SharedString::from(id),
                            name: SharedString::from(name),
                            media_type: SharedString::from(mt),
                            kind: SharedString::from(k),
                            visible: vis,
                        })
                        .collect();
                    ui.set_uhd_library_mode(mode.into());
                    ui.set_uhd_library_items(ModelRc::from(Rc::new(VecModel::from(rows))));
                    ui.set_uhd_loading(false);
                }
            });
        }
        Err(e) => {
            let msg = e.advice();
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_uhd_loading(false);
                    ui.set_uhd_status(msg.into());
                }
            });
        }
    });
}

pub fn switch_library_mode(ctx: &AppCtx, mode: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.uhd_set_library_prefs(json!({ "mode": mode })) {
        Ok(_) => {
            ctx.clear_caches();
            ctx.invalidate_home_views_cache();
            ctx.toast(
                if mode == "anime" {
                    "已切换至动画馆（UHDAnime）"
                } else {
                    "已切换至普通馆（UHDNow）"
                },
                false,
            );
            load_library_prefs(&ctx);
            home::load_force(&ctx);
            library::load_views_only_force(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn toggle_library_item(ctx: &AppCtx, idx: i32) {
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let model = ui.get_uhd_library_items();
    if let Some(vm) = model.as_any().downcast_ref::<VecModel<UhdLibraryItem>>() {
        let i = idx as usize;
        if let Some(mut row) = vm.row_data(i) {
            row.visible = !row.visible;
            vm.set_row_data(i, row);
        }
    }
}

pub fn enable_all_library_items(ctx: &AppCtx) {
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let model = ui.get_uhd_library_items();
    if let Some(vm) = model.as_any().downcast_ref::<VecModel<UhdLibraryItem>>() {
        for i in 0..vm.row_count() {
            if let Some(mut row) = vm.row_data(i) {
                if !row.visible {
                    row.visible = true;
                    vm.set_row_data(i, row);
                }
            }
        }
    }
}

pub fn move_library_item(ctx: &AppCtx, from: i32, to: i32) {
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let model = ui.get_uhd_library_items();
    if let Some(vm) = model.as_any().downcast_ref::<VecModel<UhdLibraryItem>>() {
        let f = from as usize;
        let t = to as usize;
        if f < vm.row_count() && t < vm.row_count() {
            if let (Some(a), Some(b)) = (vm.row_data(f), vm.row_data(t)) {
                vm.set_row_data(f, b);
                vm.set_row_data(t, a);
            }
        }
    }
}

pub fn save_library_prefs(ctx: &AppCtx, reset_default: bool) {
    let (mode, ids): (String, Vec<String>) = match ctx.ui.upgrade() {
        Some(ui) => {
            let m = ui.get_uhd_library_mode().to_string();
            let model = ui.get_uhd_library_items();
            let mut list = Vec::new();
            for i in 0..model.row_count() {
                if let Some(row) = model.row_data(i) {
                    if reset_default || row.visible {
                        list.push(row.id.to_string());
                    }
                }
            }
            (m, list)
        }
        None => return,
    };

    let ctx = ctx.clone();
    std::thread::spawn(move || {
        // reset_default 时从服务端重新按 ord 排序全部候选项写回
        let final_ids = if reset_default {
            if let Ok(v) = ctx.core.uhd_get_library_prefs(json!({})) {
                let mut cols: Vec<(i64, String)> = Vec::new();
                if let Some(arr) = v.get("collections").and_then(Value::as_array) {
                    for c in arr {
                        let id = str_field(c, "id");
                        let sys_key = str_field(c, "system_key");
                        let ord = c.get("ord").and_then(Value::as_i64).unwrap_or(999);
                        if !id.is_empty() && (mode != "anime" || is_anime_hall_key(&sys_key)) {
                            cols.push((ord, id));
                        }
                    }
                }
                cols.sort_by_key(|x| x.0);
                cols.into_iter().map(|x| x.1).collect()
            } else {
                ids
            }
        } else {
            ids
        };

        let payload = json!({
            "mode": mode,
            "collection_ids": final_ids,
        });
        match ctx.core.uhd_set_library_prefs(payload) {
            Ok(_) => {
                ctx.clear_caches();
                ctx.invalidate_home_views_cache();
                ctx.toast(
                    if reset_default {
                        "已恢复默认媒体库设置"
                    } else {
                        "媒体库设置已同步至云端"
                    },
                    false,
                );
                load_library_prefs(&ctx);
                home::load_force(&ctx);
                library::load_views_only_force(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

// ---------------------------------------------------------------- 3. 线路测速

pub fn load_speed_panel(ctx: &AppCtx) {
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_uhd_loading(true);
            ui.set_uhd_status("".into());
        }
    });

    std::thread::spawn(move || {
        let (_, lines) = read_account_lines(&ctx);

        let net_text = match ctx.core.uhd_speed_test_network_info(json!({})) {
            Ok(v) => {
                // 隐私保护：仅展示地区，不展示本机公网 IP
                let loc = str_field(&v, "display_location");
                if !loc.is_empty() {
                    loc
                } else {
                    let country = str_field(&v, "country_name");
                    let prov = str_field(&v, "province_name");
                    let reg = str_field(&v, "region_name");
                    let sub = if !prov.is_empty() { prov } else { reg };
                    let parts: Vec<&str> = [country.as_str(), sub.as_str()]
                        .into_iter()
                        .filter(|s| !s.is_empty())
                        .collect();
                    if parts.is_empty() {
                        "未知地区".to_string()
                    } else {
                        parts.join(" ")
                    }
                }
            }
            Err(_) => "地区探测暂不可用".to_string(),
        };

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_uhd_net_info_text(net_text.into());
                ui.set_uhd_speed_lines(ModelRc::from(Rc::new(VecModel::from(lines))));
                ui.set_uhd_loading(false);
            }
        });
    });
}

static LIVE_SPEED_PEAK: OnceLock<Mutex<f64>> = OnceLock::new();

/// 非线性分段映射 Mbps -> 仪表盘归一化比例 [0.0, 1.0]，精确对应刻度 0 / 50 / 100 / 250 / 500 / 1000 Mbps。
fn mbps_to_gauge_ratio(mbps: f64) -> f32 {
    let m = mbps.max(0.0);
    let r = if m <= 50.0 {
        (m / 50.0) * 0.2
    } else if m <= 100.0 {
        0.2 + ((m - 50.0) / 50.0) * 0.2
    } else if m <= 250.0 {
        0.4 + ((m - 100.0) / 150.0) * 0.2
    } else if m <= 500.0 {
        0.6 + ((m - 250.0) / 250.0) * 0.2
    } else {
        0.8 + ((m - 500.0) / 500.0).min(1.0) * 0.2
    };
    r.clamp(0.0, 1.0) as f32
}

pub fn run_speed_test(ctx: &AppCtx, domain_id: String, domain_name: String, size_mib: i32) {
    let ctx = ctx.clone();
    let did_ui = domain_id.clone();
    let dname_ui = domain_name.clone();
    if let Ok(mut pk) = LIVE_SPEED_PEAK.get_or_init(|| Mutex::new(0.0)).lock() {
        *pk = 0.0;
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_uhd_speed_running(true);
            ui.set_uhd_speed_progress(0.0);
            ui.set_uhd_speed_target_name(dname_ui.into());
            ui.set_uhd_speed_mbps_text("0.0".into());
            ui.set_uhd_speed_mbs_text("准备连接测速节点...".into());
            ui.set_uhd_speed_gauge_ratio(0.0);
            ui.set_uhd_speed_avg_text("—".into());
            ui.set_uhd_speed_peak_text("—".into());
            ui.set_uhd_speed_meta_text(format!("{size_mib} MiB").into());
            ui.set_uhd_speed_live_text("正在解析交付节点并建立测速会话...".into());
            let model = ui.get_uhd_speed_lines();
            if let Some(vm) = model.as_any().downcast_ref::<VecModel<UhdSpeedLineItem>>() {
                for i in 0..vm.row_count() {
                    if let Some(mut row) = vm.row_data(i) {
                        row.testing = row.id.as_str() == did_ui;
                        vm.set_row_data(i, row);
                    }
                }
            }
        }
    });

    std::thread::spawn(move || {
        let res = ctx.core.uhd_speed_test_run(json!({
            "domain_id": domain_id,
            "domain_name": domain_name,
            "size_mib": size_mib,
        }));
        let ui_weak = ctx.ui.clone();
        match res {
            Ok(v) => {
                let avg = v.get("average_mbps").and_then(Value::as_f64).unwrap_or(0.0);
                let peak = v.get("peak_mbps").and_then(Value::as_f64).unwrap_or(0.0);
                let ms = v.get("elapsed_ms").and_then(Value::as_i64).unwrap_or(0);
                let dl = v
                    .get("downloaded_bytes")
                    .and_then(Value::as_i64)
                    .unwrap_or(0);
                let text = format!(
                    "均值 {:.1} Mbps · 峰值 {:.1} Mbps（{:.0} MiB / {:.1}s）",
                    avg,
                    peak,
                    (dl as f64) / 1048576.0,
                    (ms as f64) / 1000.0
                );
                let mbps_str = format!("{avg:.1}");
                let mbs_str = format!("≈ {:.1} MB/s", avg / 8.0);
                let ratio = mbps_to_gauge_ratio(avg);
                let avg_str = format!("{avg:.1} Mbps");
                let peak_str = format!("{peak:.1} Mbps");
                let meta_str = format!("{:.1}s · {:.0} MiB", (ms as f64) / 1000.0, (dl as f64) / 1048576.0);
                let did = domain_id.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_uhd_speed_running(false);
                        ui.set_uhd_speed_progress(1.0);
                        ui.set_uhd_speed_mbps_text(mbps_str.into());
                        ui.set_uhd_speed_mbs_text(mbs_str.into());
                        ui.set_uhd_speed_gauge_ratio(ratio);
                        ui.set_uhd_speed_avg_text(avg_str.into());
                        ui.set_uhd_speed_peak_text(peak_str.into());
                        ui.set_uhd_speed_meta_text(meta_str.into());
                        ui.set_uhd_speed_live_text("".into());
                        let model = ui.get_uhd_speed_lines();
                        if let Some(vm) = model.as_any().downcast_ref::<VecModel<UhdSpeedLineItem>>()
                        {
                            for i in 0..vm.row_count() {
                                if let Some(mut row) = vm.row_data(i) {
                                    row.testing = false;
                                    if row.id.as_str() == did {
                                        row.result_text = SharedString::from(text.as_str());
                                    }
                                    vm.set_row_data(i, row);
                                }
                            }
                        }
                    }
                });
                ctx.toast(format!("{domain_name} 测速完成：{avg:.1} Mbps"), false);
            }
            Err(e) => {
                let msg = e.advice();
                let did = domain_id.clone();
                let msg2 = msg.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_uhd_speed_running(false);
                        ui.set_uhd_speed_gauge_ratio(0.0);
                        ui.set_uhd_speed_mbps_text("0.0".into());
                        ui.set_uhd_speed_mbs_text("测速未完成".into());
                        ui.set_uhd_speed_live_text("".into());
                        let model = ui.get_uhd_speed_lines();
                        if let Some(vm) = model.as_any().downcast_ref::<VecModel<UhdSpeedLineItem>>()
                        {
                            for i in 0..vm.row_count() {
                                if let Some(mut row) = vm.row_data(i) {
                                    row.testing = false;
                                    if row.id.as_str() == did {
                                        row.result_text = SharedString::from(msg.as_str());
                                    }
                                    vm.set_row_data(i, row);
                                }
                            }
                        }
                    }
                });
                ctx.toast(msg2, true);
            }
        }
    });
}

pub fn handle_speed_progress_event(ctx: &AppCtx, data: &Value) {
    let dl = data
        .get("downloaded_bytes")
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let total = data
        .get("total_bytes")
        .and_then(Value::as_i64)
        .unwrap_or(1)
        .max(1);
    let mbps = data
        .get("inst_mbps")
        .and_then(Value::as_f64)
        .unwrap_or(0.0);
    let live_peak = if let Ok(mut pk) = LIVE_SPEED_PEAK.get_or_init(|| Mutex::new(0.0)).lock() {
        if mbps > *pk {
            *pk = mbps;
        }
        *pk
    } else {
        mbps
    };
    let pct = ((dl as f64) / (total as f64)).clamp(0.0, 1.0) as f32;
    let ratio = mbps_to_gauge_ratio(mbps);
    let mbps_str = format!("{mbps:.1}");
    let mbs_str = format!("≈ {:.1} MB/s", mbps / 8.0);
    let peak_str = format!("{live_peak:.1} Mbps");
    let meta_str = format!("{:.1} / {:.0} MiB", (dl as f64) / 1048576.0, (total as f64) / 1048576.0);
    let txt = format!("已下载 {:.1} / {:.0} MiB", (dl as f64) / 1048576.0, (total as f64) / 1048576.0);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_uhd_speed_progress(pct);
            ui.set_uhd_speed_gauge_ratio(ratio);
            ui.set_uhd_speed_mbps_text(mbps_str.into());
            ui.set_uhd_speed_mbs_text(mbs_str.into());
            ui.set_uhd_speed_peak_text(peak_str.into());
            ui.set_uhd_speed_meta_text(meta_str.into());
            ui.set_uhd_speed_live_text(txt.into());
        }
    });
}

pub fn select_speed_line(ctx: &AppCtx, domain_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(accounts) = ctx.core.account_list_accounts(json!({})) else {
            return;
        };
        let Some(arr) = accounts.as_array() else {
            return;
        };
        let Some(acc) = arr
            .iter()
            .find(|a| a.get("active").and_then(Value::as_bool).unwrap_or(false))
        else {
            return;
        };
        let srv_id = str_field(acc, "server");
        if let Some(lines) = acc.get("lines").and_then(Value::as_array) {
            if let Some(idx) = lines.iter().position(|l| str_field(l, "id") == domain_id) {
                if let Err(e) = ctx.core.account_set_active_line(json!({
                    "server_id": srv_id,
                    "index": idx,
                })) {
                    ctx.toast(e.advice(), true);
                    return;
                }
                // 切线后立即刷新弹幕源地址并同步线路展示
                let _ = ctx.core.uhd_traffic(json!({}));
                ctx.toast("已切换 UHD 主线路并更新弹幕源", false);
                servers::refresh_accounts_silent(&ctx);
                load_account_panel(&ctx);
                load_speed_panel(&ctx);
            }
        }
    });
}

// ---------------------------------------------------------------- 4. 同看（Watch Party 双向同步）

pub fn apply_watch_party_snapshot(
    ctx: &AppCtx,
    ctrl: Option<&Arc<player::PlayerController>>,
    data: &Value,
) {
    let connected = data
        .get("connected")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let room_id = str_field(data, "id");
    let invite = str_field(data, "invite");
    let host_id = str_field(data, "host_id");
    let is_host = data
        .get("is_host")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let phase = str_field(data, "phase");
    let locked = data.get("locked").and_then(Value::as_bool).unwrap_or(false);
    let end_reason = str_field(data, "end_reason");
    let revision = data.get("revision").and_then(Value::as_i64).unwrap_or(0);
    let epoch = data.get("epoch").and_then(Value::as_i64).unwrap_or(0);
    let position_ms = data
        .get("position_ms")
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let server_ms = data.get("server_ms").and_then(Value::as_i64).unwrap_or(0);
    let clock_offset_ms = data
        .get("clock_offset_ms")
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let rate = data
        .get("rate")
        .and_then(Value::as_f64)
        .filter(|r| *r > 0.0)
        .unwrap_or(1.0);
    let media_title = str_field(data, "media_title");

    let (media_info, media_item_id, media_asset_id) = if let Some(m) = data.get("media") {
        let itype = str_field(m, "item_type");
        let iid = str_field(m, "item_id");
        let aid = str_field(m, "asset_id");
        let secs = position_ms / 1000;
        let info = format!(
            "{} · 进度 {:02}:{:02} · {:.2}x",
            if itype == "episode" { "剧集分集" } else { "电影" },
            secs / 60,
            secs % 60,
            rate
        );
        (info, iid, aid)
    } else {
        (String::new(), String::new(), String::new())
    };

    let share_url = if !invite.is_empty() {
        format!("{UHD_PORTAL_BASE}/stream/play?invite={invite}")
    } else {
        String::new()
    };

    let mut members: Vec<UhdWatchPartyMemberItem> = Vec::new();
    if let Some(arr) = data.get("members").and_then(Value::as_array) {
        for m in arr {
            let uid = str_field(m, "user_id");
            let name = str_field(m, "name");
            let online = m.get("online").and_then(Value::as_bool).unwrap_or(false);
            let status_raw = str_field(m, "status");
            members.push(UhdWatchPartyMemberItem {
                is_host: !host_id.is_empty() && uid == host_id,
                user_id: SharedString::from(uid),
                name: SharedString::from(name),
                online,
                status: SharedString::from(member_status_label(&status_raw)),
            });
        }
    }

    // 更新运行时状态并决定是否触发房主对齐 / 成员同步动作
    let mut host_align_action: Option<(i64, i64, f64)> = None;
    let mut member_sync_action: Option<(bool, f64, Option<f64>)> = None;
    let mut member_switch_media: Option<(String, String, f64)> = None;

    if let Ok(mut st) = wp_state().lock() {
        st.connected = connected;
        st.is_host = is_host;
        st.room_id = room_id.clone();
        st.revision = revision;
        st.epoch = epoch;
        st.phase = phase.clone();
        st.position_ms = position_ms;
        st.server_ms = server_ms;
        st.clock_offset_ms = clock_offset_ms;
        st.rate = rate;
        st.media_item_id = media_item_id.clone();
        st.media_asset_id = media_asset_id.clone();

        if connected && st.player_active {
            if is_host {
                // 新成员加入触发 aligning：房主立即暂停并上报暂停位置
                if phase == "aligning" && revision > 0 && st.last_align_rev != revision {
                    st.last_align_rev = revision;
                    let r = if st.local_rate >= 0.25 && st.local_rate <= 3.0 {
                        st.local_rate
                    } else {
                        1.0
                    };
                    host_align_action = Some((revision, st.local_pos_ms, r));
                }
            } else {
                // 成员跟随房主换片
                if epoch > 0
                    && st.last_loaded_epoch > 0
                    && epoch != st.last_loaded_epoch
                    && !media_item_id.is_empty()
                {
                    st.last_loaded_epoch = epoch;
                    member_switch_media = Some((
                        media_item_id.clone(),
                        media_asset_id.clone(),
                        (position_ms as f64) / 1000.0,
                    ));
                } else {
                    // 成员跟随房主播放/暂停/倍速/进度
                    let want_paused = phase != "playing";
                    let target_ms = if phase == "playing" && server_ms > 0 {
                        let est_server_now = now_unix_ms() + clock_offset_ms;
                        let elapsed = (est_server_now - server_ms).max(0) as f64;
                        position_ms + (elapsed * rate) as i64
                    } else {
                        position_ms
                    };
                    let drift = (st.local_pos_ms - target_ms).abs();
                    let can_seek = st
                        .last_member_seek_at
                        .map(|t| t.elapsed().as_millis() >= 1800)
                        .unwrap_or(true);
                    let seek_to = if drift > 1800 && can_seek && target_ms >= 0 {
                        st.last_member_seek_at = Some(Instant::now());
                        Some((target_ms as f64) / 1000.0)
                    } else {
                        None
                    };
                    let need_pause = want_paused != st.local_paused;
                    let need_rate = (rate - st.local_rate).abs() > 0.05;
                    if need_pause || need_rate || seek_to.is_some() {
                        member_sync_action = Some((want_paused, rate, seek_to));
                    }
                }
            }
        }
    }

    // 执行房主对齐暂停
    if let Some((rev, pos_ms, spd)) = host_align_action {
        let c = ctx.clone();
        ctx.toast("有新成员加入同看，已自动暂停对齐进度，点击播放继续", false);
        std::thread::spawn(move || {
            let _ = c.core.player_set_pause(json!({ "paused": true }));
            let _ = c.core.uhd_watch_party_control(json!({
                "type": "playback",
                "revision": rev,
                "state": "paused",
                "position_ms": pos_ms.max(0),
                "rate": spd.clamp(0.25, 3.0),
            }));
        });
    }

    // 执行成员自动切集/切版本
    if let Some((iid, aid, start_secs)) = member_switch_media {
        if let Some(pctrl) = ctrl {
            if !aid.is_empty() {
                if let Ok(mut g) = ctx.selected_media_source_id.write() {
                    *g = aid;
                }
            }
            ctx.toast("房主已切换视频，正在同步加载...", false);
            pctrl.play_item_internal_at(ctx, iid, start_secs);
        }
    }

    // 执行成员播放/暂停/倍速/进度跟随
    if let Some((want_paused, spd, seek_to)) = member_sync_action {
        let c = ctx.clone();
        std::thread::spawn(move || {
            if let Some(sec) = seek_to {
                let _ = c.core.player_seek(json!({ "pos": sec }));
            }
            if spd >= 0.25 && spd <= 3.0 {
                let _ = c.core.player_set_speed(json!({ "speed": spd }));
            }
            let _ = c.core.player_set_pause(json!({ "paused": want_paused }));
        });
    }

    let phase_zh = phase_label(&phase).to_string();
    let title_disp = if !media_title.is_empty() {
        media_title
    } else if !media_item_id.is_empty() {
        "正在读取影片名称...".to_string()
    } else {
        String::new()
    };

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_uhd_wp_connected(connected);
            ui.set_uhd_wp_is_host(is_host);
            ui.set_uhd_wp_room_id(room_id.into());
            ui.set_uhd_wp_invite(invite.into());
            ui.set_uhd_wp_share_url(share_url.into());
            ui.set_uhd_wp_phase(phase_zh.into());
            ui.set_uhd_wp_locked(locked);
            ui.set_uhd_wp_media_title(title_disp.into());
            ui.set_uhd_wp_media_info(media_info.into());
            ui.set_uhd_wp_media_item_id(media_item_id.into());
            ui.set_uhd_wp_media_asset_id(media_asset_id.into());
            ui.set_uhd_wp_end_reason(end_reason.into());
            ui.set_uhd_wp_members(ModelRc::from(Rc::new(VecModel::from(members))));
        }
    });
}

/// 由 player.rs 的 `player.status` 高频回调调用：
/// - 房主：自动把播放/暂停/进度变化/播完上报到同看房间；
/// - 成员：更新本地位置缓存供快照对齐比较。
pub fn on_player_status(ctx: &AppCtx, pos_secs: f64, paused: bool, speed: f64, eof: bool) {
    let pos_ms = (pos_secs.max(0.0) * 1000.0) as i64;
    let clamped_rate = speed.clamp(0.25, 3.0);
    let mut emit_payload: Option<Value> = None;

    if let Ok(mut st) = wp_state().lock() {
        if !st.connected {
            return;
        }
        st.player_active = true;
        st.local_pos_ms = pos_ms;
        st.local_paused = paused;
        st.local_rate = clamped_rate;

        if st.is_host {
            let now = Instant::now();
            let elapsed_ms = st
                .last_host_emit_at
                .map(|t| t.elapsed().as_millis())
                .unwrap_or(u128::MAX);
            let pause_changed = st.last_host_paused != Some(paused);
            let rate_changed = (st.last_host_rate - clamped_rate).abs() > 0.05;
            let jumped = (pos_ms - st.last_host_pos_ms).abs() > 2500;
            let periodic = !paused && elapsed_ms >= 1200;

            if eof || pause_changed || rate_changed || jumped || periodic {
                let state_str = if eof {
                    "ended"
                } else if paused {
                    "paused"
                } else {
                    "playing"
                };
                st.last_host_emit_at = Some(now);
                st.last_host_paused = Some(paused);
                st.last_host_pos_ms = pos_ms;
                st.last_host_rate = clamped_rate;
                let mut payload = json!({
                    "type": "playback",
                    "state": state_str,
                    "position_ms": pos_ms.min(604_800_000),
                    "rate": clamped_rate,
                });
                if st.revision > 0 {
                    payload["revision"] = json!(st.revision);
                }
                emit_payload = Some(payload);
            }
        }
    }

    if let Some(payload) = emit_payload {
        let c = ctx.clone();
        std::thread::spawn(move || {
            let _ = c.core.uhd_watch_party_control(payload);
        });
    }
}

/// 房主主动点击暂停/拖动/调倍速时立即向房间广播，不等待下一个 status 节拍。
pub fn on_host_control(ctx: &AppCtx, pos_secs: f64, paused: bool, speed: f64) {
    let pos_ms = (pos_secs.max(0.0) * 1000.0) as i64;
    let clamped_rate = speed.clamp(0.25, 3.0);
    let mut emit_payload: Option<Value> = None;

    if let Ok(mut st) = wp_state().lock() {
        if !st.connected || !st.is_host {
            return;
        }
        st.player_active = true;
        st.local_pos_ms = pos_ms;
        st.local_paused = paused;
        st.local_rate = clamped_rate;
        st.last_host_emit_at = Some(Instant::now());
        st.last_host_paused = Some(paused);
        st.last_host_pos_ms = pos_ms;
        st.last_host_rate = clamped_rate;

        let mut payload = json!({
            "type": "playback",
            "state": if paused { "paused" } else { "playing" },
            "position_ms": pos_ms.min(604_800_000),
            "rate": clamped_rate,
        });
        if st.revision > 0 {
            payload["revision"] = json!(st.revision);
        }
        emit_payload = Some(payload);
    }

    if let Some(payload) = emit_payload {
        let c = ctx.clone();
        std::thread::spawn(move || {
            let _ = c.core.uhd_watch_party_control(payload);
        });
    }
}

pub fn on_player_stopped() {
    if let Ok(mut st) = wp_state().lock() {
        st.player_active = false;
        st.last_host_paused = None;
    }
}

pub fn refresh_watch_party(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Ok(v) = ctx.core.uhd_watch_party_status(json!({})) {
            if !v.is_null() {
                apply_watch_party_snapshot(&ctx, None, &v);
            }
        }
    });
}

pub fn create_watch_party_for_current_detail(ctx: &AppCtx) {
    let (target_id, asset_id) = match ctx.ui.upgrade() {
        Some(ui) => {
            let mut tid = ui.get_detail_play_target_id().to_string();
            if tid.is_empty() {
                tid = ui.get_detail_item_id().to_string();
            }
            let aid = ctx
                .selected_media_source_id
                .read()
                .ok()
                .map(|g| g.clone())
                .unwrap_or_default();
            (tid, aid)
        }
        None => return,
    };
    if target_id.is_empty() && asset_id.is_empty() {
        ctx.toast("请先选择具体的影片或分集", true);
        return;
    }

    let ctx = ctx.clone();
    std::thread::spawn(move || {
        // 同时传 item_id 和 asset_id，Go 端会校验 asset_id 是否属于 item_id，避免残留旧片源 ID 报 404
        let mut args = json!({ "max_members": 10 });
        if !target_id.is_empty() {
            args["item_id"] = json!(target_id);
        }
        if !asset_id.is_empty() {
            args["asset_id"] = json!(asset_id);
        }
        match ctx.core.uhd_watch_party_create(args) {
            Ok(v) => {
                let invite = str_field(&v, "invite");
                ctx.toast(format!("同看房间已创建，邀请码：{invite}"), false);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_uhd_active_tab(3);
                    }
                });
                ctx.navigate("uhd");
                refresh_watch_party(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn wp_join(ctx: &AppCtx, invite: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx
            .core
            .uhd_watch_party_join(json!({ "invite": invite.trim() }))
        {
            Ok(_) => {
                ctx.toast("已加入同看房间，点击「进入同看播放」开始同步", false);
                refresh_watch_party(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn wp_toggle_lock(ctx: &AppCtx, locked: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx
            .core
            .uhd_watch_party_set_locked(json!({ "locked": locked }))
        {
            Ok(_) => ctx.toast(if locked { "房间已锁定" } else { "房间已解锁" }, false),
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn wp_leave(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx.core.uhd_watch_party_leave(json!({}));
        ctx.toast("已离开同看房间", false);
    });
}

pub fn wp_close(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.uhd_watch_party_close(json!({})) {
        Ok(_) => ctx.toast("同看房间已解散", false),
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn wp_kick(ctx: &AppCtx, user_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.uhd_watch_party_kick(json!({ "user_id": user_id })) {
            Ok(_) => ctx.toast("已移出该成员", false),
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn wp_transfer_host(ctx: &AppCtx, user_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx
            .core
            .uhd_watch_party_transfer_host(json!({ "user_id": user_id }))
        {
            Ok(_) => ctx.toast("已转让房主权限", false),
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn wp_play_sync(ctx: &AppCtx, ctrl: &Arc<player::PlayerController>) {
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let item_id = ui.get_uhd_wp_media_item_id().to_string();
    let asset_id = ui.get_uhd_wp_media_asset_id().to_string();
    if item_id.is_empty() {
        ctx.toast("正在同步房间影片信息，请稍后再点", true);
        return;
    }

    let (start_secs, is_host, rev, epoch, phase) = wp_state()
        .lock()
        .map(|mut st| {
            st.player_active = true;
            st.last_loaded_epoch = st.epoch;
            let pos = if st.phase == "playing" && st.server_ms > 0 {
                let est = now_unix_ms() + st.clock_offset_ms;
                st.position_ms + (((est - st.server_ms).max(0) as f64) * st.rate) as i64
            } else {
                st.position_ms
            };
            (
                (pos.max(0) as f64) / 1000.0,
                st.is_host,
                st.revision,
                st.epoch,
                st.phase.clone(),
            )
        })
        .unwrap_or((0.0, false, 0, 0, String::new()));

    let _ = epoch;
    if !asset_id.is_empty() {
        if let Ok(mut g) = ctx.selected_media_source_id.write() {
            *g = asset_id;
        }
    }

    // 通知服务端本端已就绪（若是房主且房间处于 preparing，同时发送 loading+playing:true 触发起播）
    let c = ctx.clone();
    std::thread::spawn(move || {
        let mut status_msg = json!({ "type": "status", "status": "ready" });
        if rev > 0 {
            status_msg["revision"] = json!(rev);
        }
        let _ = c.core.uhd_watch_party_control(status_msg);
        if is_host && phase == "preparing" {
            let mut pb = json!({
                "type": "playback",
                "state": "loading",
                "position_ms": (start_secs * 1000.0) as i64,
                "rate": 1.0,
                "playing": true,
            });
            if rev > 0 {
                pb["revision"] = json!(rev);
            }
            let _ = c.core.uhd_watch_party_control(pb);
        }
    });

    ctrl.play_item_internal_at(ctx, item_id, start_secs);
}
