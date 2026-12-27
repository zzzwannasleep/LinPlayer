use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::pages::{AppCtx, servers, str_field};
use crate::{CfSpeedResultRow, NetworkLineRow};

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
