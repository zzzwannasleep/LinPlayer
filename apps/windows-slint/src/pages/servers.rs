use std::collections::HashMap;
use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::Session;
use crate::{BatchPreviewItem, ServerItemData, ServerLineItem, win_chrome};

use super::{AppCtx, home, str_field};

#[derive(Clone)]
struct AccountMeta {
    server: String,
    name: String,
    username: String,
    remark: String,
    source_kind: String,
    lines: Vec<(String, String)>, // (name, url)
    active_line: usize,
    allow_insecure_tls: bool,
    active: bool,
}

fn parse_accounts(list: &Value) -> Vec<AccountMeta> {
    let mut out = Vec::new();
    let Some(arr) = list.as_array() else {
        return out;
    };
    for item in arr {
        let server = str_field(item, "server");
        let name = {
            let n = str_field(item, "name");
            if n.is_empty() { server.clone() } else { n }
        };
        let username = str_field(item, "user_name");
        let remark = str_field(item, "remark");
        let source_kind = {
            let k = str_field(item, "source_kind");
            if k.is_empty() { "emby".into() } else { k }
        };
        let active_line = item.get("active_line").and_then(Value::as_u64).unwrap_or(0) as usize;
        let allow_insecure_tls = item
            .get("allow_insecure_tls")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let active = item.get("active").and_then(Value::as_bool).unwrap_or(false);

        let mut lines = Vec::new();
        if let Some(larr) = item.get("lines").and_then(Value::as_array) {
            for (idx, l) in larr.iter().enumerate() {
                let u = str_field(l, "url");
                if u.is_empty() {
                    continue;
                }
                let ln = {
                    let n = str_field(l, "name");
                    if n.is_empty() {
                        format!("线路 {}", idx + 1)
                    } else {
                        n
                    }
                };
                lines.push((ln, u));
            }
        }
        out.push(AccountMeta {
            server,
            name,
            username,
            remark,
            source_kind,
            lines,
            active_line,
            allow_insecure_tls,
            active,
        });
    }
    out
}

pub fn refresh_accounts(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        refresh_accounts_sync(&ctx, true);
    });
}

pub fn refresh_accounts_silent(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        refresh_accounts_sync(&ctx, false);
    });
}

pub fn refresh_accounts_sync(ctx: &AppCtx, allow_auto_nav: bool) {
    let accounts = ctx
        .core
        .account_list_accounts(json!({}))
        .map(|v| parse_accounts(&v))
        .unwrap_or_default();

    let mut active_acc: Option<AccountMeta> = None;
    for a in &accounts {
        if a.active {
            active_acc = Some(a.clone());
        }
    }
    let accounts_for_ui = accounts.clone();

    let mut active_session: Option<Session> = ctx
        .core
        .emby_current_session(json!({}))
        .ok()
        .and_then(|cur| Session::from_account_json(&cur));
    if active_session.is_none() {
        if let Some(ref a) = active_acc {
            if a.source_kind == "local" || Session::is_cloud_kind(&a.source_kind) {
                active_session = Some(Session {
                    server: a.server.clone(),
                    account_server: a.server.clone(),
                    token: String::new(),
                    user_id: String::new(),
                    device_id: "linplayer-desktop".to_string(),
                    server_name: a.name.clone(),
                    source_kind: a.source_kind.clone(),
                });
            }
        }
    }
    if let (Some(s), Some(a)) = (active_session.as_mut(), active_acc.as_ref()) {
        if !a.name.is_empty() {
            s.server_name = a.name.clone();
        }
        if !a.source_kind.is_empty() {
            s.source_kind = a.source_kind.clone();
        }
    }

    let is_scrapable_active = active_session
        .as_ref()
        .map(|s| s.is_scrapable())
        .unwrap_or(false);
    let has_active = active_session.is_some();
    ctx.set_session(active_session);

    let auto_gate = allow_auto_nav && std::env::var("LP_START_ROUTE").is_err();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            // 保留既有探测状态（up/down），避免切服或刷新列表时状态点闪烁
            let mut prev_status: HashMap<String, (SharedString, SharedString)> = HashMap::new();
            let old_model = ui.get_servers_list();
            for i in 0..old_model.row_count() {
                if let Some(r) = old_model.row_data(i) {
                    if r.status == "up" || r.status == "down" {
                        prev_status.insert(r.id.to_string(), (r.status, r.status_tip));
                    }
                }
            }
            let rows: Vec<ServerItemData> = accounts_for_ui
                .into_iter()
                .map(|a| {
                    let (st, tip) = prev_status
                        .get(a.server.as_str())
                        .cloned()
                        .unwrap_or_else(|| {
                            (
                                SharedString::from("up"),
                                SharedString::from("正在检测连通性..."),
                            )
                        });
                    ServerItemData {
                        id: SharedString::from(a.server.as_str()),
                        name: SharedString::from(a.name.as_str()),
                        url: SharedString::from(a.server.as_str()),
                        username: SharedString::from(a.username.as_str()),
                        remark: SharedString::from(a.remark.as_str()),
                        source_kind: SharedString::from(a.source_kind.as_str()),
                        line_count: a.lines.len().max(1) as i32,
                        allow_insecure_tls: a.allow_insecure_tls,
                        status: st,
                        status_tip: tip,
                        active: a.active,
                        icon: Image::default(),
                        has_icon: false,
                    }
                })
                .collect();
            ui.set_servers_list(ModelRc::from(Rc::new(VecModel::from(rows))));
            if !has_active && auto_gate {
                ui.set_current_route("servers".into());
            }
        }
    });

    if has_active && auto_gate {
        if is_scrapable_active {
            ctx.navigate("poster_wall");
            super::poster_wall::load(ctx);
        } else {
            home::load(ctx);
        }
    }

    // 异步探测各台服务器连通性（仅区分在线绿 up / 离线红 down）
    if !accounts.is_empty() {
        probe_all_accounts(ctx);
    }
}

pub fn probe_all_accounts(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(val) = ctx.core.account_probe_accounts(json!({})) else {
            return;
        };
        let mut status_map: HashMap<String, (String, String)> = HashMap::new();
        if let Some(arr) = val.as_array() {
            for p in arr {
                let srv = str_field(p, "server");
                if srv.is_empty() {
                    continue;
                }
                let ok = p.get("ok").and_then(Value::as_bool).unwrap_or(false);
                let ms = p.get("ms").and_then(Value::as_i64);
                let err = str_field(p, "error");
                if ok {
                    let tip = match ms {
                        Some(m) => format!("连通正常 · {m} ms"),
                        None => "连通正常".to_string(),
                    };
                    status_map.insert(srv, ("up".into(), tip));
                } else {
                    let tip = if err.is_empty() {
                        "探测不通，请检查网络或切换线路".to_string()
                    } else {
                        format!("探测不通：{err}")
                    };
                    status_map.insert(srv, ("down".into(), tip));
                }
            }
        }
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            let Some(ui) = ui_weak.upgrade() else {
                return;
            };
            let model = ui.get_servers_list();
            if let Some(vm) = model.as_any().downcast_ref::<VecModel<ServerItemData>>() {
                for i in 0..vm.row_count() {
                    if let Some(mut row) = vm.row_data(i) {
                        if let Some((st, tip)) = status_map.get(row.id.as_str()) {
                            row.status = SharedString::from(st.as_str());
                            row.status_tip = SharedString::from(tip.as_str());
                            vm.set_row_data(i, row);
                        }
                    }
                }
            }
        });
    });
}

pub fn add_uhd_server(ctx: &AppCtx, name: String, url: String, user: String, pass: String) {
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_servers_busy(true);
            ui.set_servers_status("正在登录 UHD 并拉取播放线路...".into());
        }
    });

    std::thread::spawn(move || {
        let server = url.trim().trim_end_matches('/').to_string();
        let res = ctx.core.uhd_login(json!({
            "server": server,
            "username": user.trim(),
            "password": pass,
            "name": name.trim(),
        }));

        let ui_weak = ctx.ui.clone();
        match res {
            Ok(data) => {
                let lc = data.get("line_count").and_then(Value::as_i64).unwrap_or(0);
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_servers_busy(false);
                        ui.set_servers_status("".into());
                    }
                });
                let tip = if lc > 0 {
                    format!("UHD 登录成功，已自动同步 {lc} 条播放线路")
                } else {
                    "UHD 登录成功，正在载入媒体库".to_string()
                };
                ctx.toast(tip, false);
                refresh_accounts(&ctx);
                ctx.navigate("home");
            }
            Err(e) => {
                let msg = e.advice();
                let msg2 = msg.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_servers_busy(false);
                        ui.set_servers_status(msg.into());
                    }
                });
                ctx.toast(msg2, true);
            }
        }
    });
}

pub fn add_uhd_code(ctx: &AppCtx, name: String, url: String, code: String) {
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_servers_busy(true);
            ui.set_servers_status("正在使用 8 位登录码换取 UHD 会话...".into());
        }
    });

    std::thread::spawn(move || {
        let server = url.trim().trim_end_matches('/').to_string();
        let res = ctx.core.uhd_login_code(json!({
            "server": server,
            "code": code.trim(),
            "name": name.trim(),
        }));

        let ui_weak = ctx.ui.clone();
        match res {
            Ok(data) => {
                let lc = data.get("line_count").and_then(Value::as_i64).unwrap_or(0);
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_servers_busy(false);
                        ui.set_servers_status("".into());
                    }
                });
                let tip = if lc > 0 {
                    format!("UHD 登录成功，已自动同步 {lc} 条播放线路")
                } else {
                    "UHD 登录成功，正在载入媒体库".to_string()
                };
                ctx.toast(tip, false);
                refresh_accounts(&ctx);
                ctx.navigate("home");
            }
            Err(e) => {
                let msg = e.advice();
                let msg2 = msg.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_servers_busy(false);
                        ui.set_servers_status(msg.into());
                    }
                });
                ctx.toast(msg2, true);
            }
        }
    });
}

pub fn open_uhd_authorize(ctx: &AppCtx, url: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let server = url.trim().trim_end_matches('/').to_string();
        match ctx.core.uhd_build_authorize_url(json!({
            "server": server,
            "callback": "uhdnow://linplayer/auth",
            "client": "LinPlayer",
        })) {
            Ok(v) => {
                let auth_url = str_field(&v, "url");
                if !auth_url.is_empty() {
                    win_chrome::open_external(&auth_url);
                    ctx.toast("已打开浏览器授权页，完成后请将 8 位登录码粘贴到输入框", false);
                }
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

/// 归一化反代子路径：去首尾空白、折叠连续 `/`（保留内嵌 `http://` / `https://`）、去尾 `/`、非空补前导 `/`。
pub fn normalize_subpath(raw_path: &str) -> String {
    let trimmed_input = raw_path.trim();
    let bytes = trimmed_input.as_bytes();
    let mut collapsed = String::with_capacity(trimmed_input.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] != b'/' {
            let ch = trimmed_input[i..].chars().next().unwrap();
            collapsed.push(ch);
            i += ch.len_utf8();
            continue;
        }
        let mut j = i;
        while j < bytes.len() && bytes[j] == b'/' {
            j += 1;
        }
        let run_len = j - i;
        let keep_double = run_len >= 2 && {
            let low = collapsed.to_ascii_lowercase();
            ["https:", "http:"].iter().any(|pref| {
                low.ends_with(pref) && {
                    let pos = low.len() - pref.len();
                    pos == 0 || low.as_bytes()[pos - 1] == b'/'
                }
            })
        };
        if keep_double {
            collapsed.push_str("//");
        } else {
            collapsed.push('/');
        }
        i = j;
    }
    let trimmed = collapsed.trim_matches('/');
    if trimmed.is_empty() {
        String::new()
    } else {
        format!("/{trimmed}")
    }
}

fn strip_suffix_ignore_ascii_case<'a>(s: &'a str, suffix: &str) -> Option<&'a str> {
    let sb = s.as_bytes();
    let pb = suffix.as_bytes();
    if sb.len() >= pb.len() && sb[sb.len() - pb.len()..].eq_ignore_ascii_case(pb) {
        Some(&s[..sb.len() - pb.len()])
    } else {
        None
    }
}

/// 合成 Emby 服务器地址与可选反代子路径（防呆去重，避免 `/emby/emby`）。
pub fn compose_server_url(raw_server: &str, raw_path: &str) -> String {
    let mut base = raw_server.trim();
    if let Some((before_frag, _)) = base.split_once('#') {
        base = before_frag;
    }
    if let Some((before_query, _)) = base.split_once('?') {
        base = before_query;
    }
    let mut base = base.trim_end_matches('/');
    if let Some(stripped) = strip_suffix_ignore_ascii_case(base, "/web/index.html") {
        base = stripped.trim_end_matches('/');
    } else if let Some(stripped) = strip_suffix_ignore_ascii_case(base, "/web") {
        base = stripped.trim_end_matches('/');
    }
    if base.is_empty() {
        return String::new();
    }

    let norm_path = normalize_subpath(raw_path);
    if norm_path.is_empty() {
        return base.to_string();
    }

    let existing_path = if let Some(scheme_pos) = base.find("://") {
        let rest = &base[scheme_pos + 3..];
        rest.find('/').map(|idx| &rest[idx..]).unwrap_or("")
    } else {
        base.find('/').map(|idx| &base[idx..]).unwrap_or("")
    };

    if existing_path.eq_ignore_ascii_case(&norm_path)
        || strip_suffix_ignore_ascii_case(existing_path, &norm_path).is_some()
    {
        base.to_string()
    } else {
        format!("{base}{norm_path}")
    }
}

pub fn add_server(
    ctx: &AppCtx,
    name: String,
    url: String,
    path: String,
    user: String,
    pass: String,
) {
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_servers_busy(true);
            ui.set_servers_status("正在登录 Emby 服务器...".into());
        }
    });

    std::thread::spawn(move || {
        let norm_path = normalize_subpath(&path);
        let server = compose_server_url(&url, &path);
        let mut payload = json!({
            "server": server,
            "username": user.trim(),
            "password": pass,
            "device_id": "linplayer-desktop",
            "name": name.trim(),
        });
        if !norm_path.is_empty() {
            payload["path"] = json!(norm_path);
        }
        let res = ctx.core.emby_login(payload);

        let ui_weak = ctx.ui.clone();
        match res {
            Ok(_) => {
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_servers_busy(false);
                        ui.set_servers_status("".into());
                        ui.set_servers_form_path("".into());
                    }
                });
                ctx.toast("登录成功，正在载入媒体库", false);
                refresh_accounts(&ctx);
                ctx.navigate("home");
            }
            Err(e) => {
                let msg = e.advice();
                let msg2 = msg.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_servers_busy(false);
                        ui.set_servers_status(msg2.into());
                    }
                });
                ctx.toast(msg, true);
            }
        }
    });
}

pub fn select_server(ctx: &AppCtx, server_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .account_set_active_server(json!({ "server_id": server_id }))
    {
        Ok(_) => {
            // 先同步更新当前 Session 与服务器列表，再根据源类型跳转并刷新，避免竞态读到旧服
            refresh_accounts_sync(&ctx, false);
            let is_scrapable = ctx
                .current_session()
                .map(|s| s.is_scrapable())
                .unwrap_or(false);
            if is_scrapable {
                ctx.navigate("poster_wall");
                super::poster_wall::load(&ctx);
            } else {
                ctx.navigate("home");
                home::load(&ctx);
            }
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn remove_server(ctx: &AppCtx, server_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .account_remove_account(json!({ "server_id": server_id }))
    {
        Ok(_) => {
            ctx.toast("已移除服务器", false);
            refresh_accounts(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

/// 排序服务器(上移/下移, 对应 UI_PC.md §7.5 的 account.reorderAccounts)。
pub fn move_server(ctx: &AppCtx, from_idx: i32, delta: i32) {
    let to_idx = from_idx + delta;
    if from_idx < 0 || to_idx < 0 {
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.account_reorder_accounts(json!({
        "from": from_idx,
        "to": to_idx,
    })) {
        Ok(_) => refresh_accounts_silent(&ctx),
        Err(e) => ctx.toast(e.advice(), true),
    });
}

/// 编辑服务器弹窗保存(UI_PC.md §7.5: 名称 / 账号 / 密码 / 备注 / TLS; 改账密必须走 emby.relogin 换新 token)。
pub fn save_edit_server(
    ctx: &AppCtx,
    server_id: String,
    name: String,
    username: String,
    password: String,
    remark: String,
    allow_insecure_tls: bool,
) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        // 先更新备注/名称/TLS
        let upd = ctx.core.account_update_account(json!({
            "server_id": server_id,
            "name": name.trim(),
            "remark": remark.trim(),
            "allow_insecure_tls": allow_insecure_tls,
        }));
        if let Err(e) = upd {
            ctx.toast(e.advice(), true);
            return;
        }
        // 如果填了新密码, 走 emby.relogin 真登一次换新 token!
        if !password.is_empty() {
            if let Err(e) = ctx.core.emby_relogin(json!({
                "server_id": server_id,
                "username": username.trim(),
                "password": password,
            })) {
                ctx.toast(format!("重新登录失败：{}", e.advice()), true);
                return;
            }
            ctx.toast("已重新登录并更新服务器信息", false);
        } else {
            ctx.toast("服务器信息已保存", false);
        }
        refresh_accounts_silent(&ctx);
    });
}

pub fn pick_server_icon(ctx: &AppCtx, server_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(file) = win_chrome::pick_file("选择服务器图标", "图片文件", "*.png;*.jpg;*.jpeg;*.webp;*.ico") else {
            return;
        };
        match ctx.core.account_set_account_icon_file(json!({
            "server_id": server_id,
            "file_path": file,
        })) {
            Ok(_) => {
                ctx.toast("服务器图标已更新", false);
                refresh_accounts_silent(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn clear_server_icon(ctx: &AppCtx, server_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .account_clear_account_icon(json!({ "server_id": server_id }))
    {
        Ok(_) => {
            ctx.toast("已清除自定义图标", false);
            refresh_accounts_silent(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

/// 打开某台服务器的线路管理弹窗(UI_PC.md §7.5: 先出表零等待, 空表回落主线, 不展示线路地址)。
pub fn open_lines_modal(ctx: &AppCtx, server_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let accounts = ctx
            .core
            .account_list_accounts(json!({}))
            .map(|v| parse_accounts(&v))
            .unwrap_or_default();
        let Some(acc) = accounts.into_iter().find(|a| a.server == server_id) else {
            ctx.toast("找不到该服务器", true);
            return;
        };
        let mut items = Vec::new();
        if acc.lines.is_empty() {
            items.push(ServerLineItem {
                index: 0,
                name: SharedString::from("主线路"),
                url: SharedString::from(acc.server.as_str()),
                latency_text: SharedString::from("未测速"),
                latency_tier: SharedString::from("pending"),
                active: true,
            });
        } else {
            for (idx, (lname, lurl)) in acc.lines.iter().enumerate() {
                items.push(ServerLineItem {
                    index: idx as i32,
                    name: SharedString::from(lname.as_str()),
                    url: SharedString::from(lurl.as_str()),
                    latency_text: SharedString::from("未测速"),
                    latency_tier: SharedString::from("pending"),
                    active: idx == acc.active_line,
                });
            }
        }
        let sname = acc.name;
        let sid = acc.server;
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_lines_modal_server_id(sid.into());
                ui.set_lines_modal_server_name(sname.into());
                ui.set_lines_modal_items(ModelRc::from(Rc::new(VecModel::from(items))));
                ui.set_lines_modal_open(true);
            }
        });
    });
}

/// 逐条并发测速(UI_PC.md §7.5 & §8.2: 零等待先出表, 逐条更新延迟, 三态: 测速中 / — / ms)。
pub fn probe_server_lines(ctx: &AppCtx, server_id: String) {
    let count = ctx
        .ui
        .upgrade()
        .map(|u| u.get_lines_modal_items().row_count())
        .unwrap_or(0);
    if count == 0 {
        return;
    }
    // 全部先标「测速中...」
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let model = ui.get_lines_modal_items();
            if let Some(vm) = model.as_any().downcast_ref::<VecModel<ServerLineItem>>() {
                for i in 0..vm.row_count() {
                    if let Some(mut r) = vm.row_data(i) {
                        r.latency_text = SharedString::from("测速中...");
                        r.latency_tier = SharedString::from("pending");
                        vm.set_row_data(i, r);
                    }
                }
            }
        }
    });

    for idx in 0..count {
        let c = ctx.clone();
        let sid = server_id.clone();
        std::thread::spawn(move || {
            let res = c.core.account_probe_line(json!({
                "server_id": sid,
                "index": idx,
            }));
            let (text, tier) = match res {
                Ok(v) => match v.get("ms").and_then(Value::as_i64) {
                    Some(ms) => {
                        let tier = if ms < 150 {
                            "good"
                        } else if ms < 400 {
                            "mid"
                        } else {
                            "slow"
                        };
                        (format!("{ms} ms"), tier.to_string())
                    }
                    None => ("—".to_string(), "dead".to_string()),
                },
                Err(_) => ("—".to_string(), "dead".to_string()),
            };
            let ui_w = c.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_w.upgrade() {
                    let model = ui.get_lines_modal_items();
                    if let Some(vm) = model.as_any().downcast_ref::<VecModel<ServerLineItem>>() {
                        if let Some(mut row) = vm.row_data(idx) {
                            row.latency_text = SharedString::from(text);
                            row.latency_tier = SharedString::from(tier);
                            vm.set_row_data(idx, row);
                        }
                    }
                }
            });
        });
    }
}

/// 同步线路(UI_PC.md §7.5: 服主未部署同步服务是常态, 不当严重报错)。
pub fn sync_server_lines(ctx: &AppCtx, server_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .account_sync_lines(json!({ "server_id": server_id }))
    {
        Ok(_) => {
            ctx.toast("已同步服务器线路", false);
            open_lines_modal(&ctx, server_id);
        }
        Err(e) => {
            ctx.toast(format!("未同步到新线路：{}", e.advice()), false);
        }
    });
}

pub fn set_active_line(ctx: &AppCtx, server_id: String, index: i32) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.account_set_active_line(json!({
        "server_id": server_id,
        "index": index,
    })) {
        Ok(_) => {
            ctx.toast("已切换生效线路", false);
            open_lines_modal(&ctx, server_id);
            refresh_accounts_silent(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn add_server_line(ctx: &AppCtx, server_id: String, name: String, url: String) {
    let u = compose_server_url(&url, "");
    if u.is_empty() {
        ctx.toast("请输入线路地址", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let accounts = ctx
            .core
            .account_list_accounts(json!({}))
            .map(|v| parse_accounts(&v))
            .unwrap_or_default();
        let Some(acc) = accounts.into_iter().find(|a| a.server == server_id) else {
            return;
        };
        let mut lines: Vec<Value> = if acc.lines.is_empty() {
            vec![json!({ "name": "主线路", "url": acc.server })]
        } else {
            acc.lines
                .into_iter()
                .map(|(n, l)| json!({ "name": n, "url": l }))
                .collect()
        };
        let label = if name.trim().is_empty() {
            format!("线路 {}", lines.len() + 1)
        } else {
            name.trim().to_string()
        };
        lines.push(json!({ "name": label, "url": u }));
        match ctx.core.account_set_lines(json!({
            "server_id": server_id,
            "lines": lines,
        })) {
            Ok(_) => {
                ctx.toast("已添加线路", false);
                open_lines_modal(&ctx, server_id);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn remove_server_line(ctx: &AppCtx, server_id: String, index: i32) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let accounts = ctx
            .core
            .account_list_accounts(json!({}))
            .map(|v| parse_accounts(&v))
            .unwrap_or_default();
        let Some(acc) = accounts.into_iter().find(|a| a.server == server_id) else {
            return;
        };
        let mut lines = acc.lines;
        let idx = index as usize;
        if idx >= lines.len() {
            return;
        }
        lines.remove(idx);
        let payload: Vec<Value> = lines
            .into_iter()
            .map(|(n, l)| json!({ "name": n, "url": l }))
            .collect();
        match ctx.core.account_set_lines(json!({
            "server_id": server_id,
            "lines": payload,
        })) {
            Ok(_) => {
                ctx.toast("已删除线路", false);
                open_lines_modal(&ctx, server_id);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

/// 批量解析服务器文本(account.batchParse)。
pub fn parse_batch_text(ctx: &AppCtx, text: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let rows: Vec<BatchPreviewItem> = ctx
            .core
            .account_batch_parse(json!({ "text": text }))
            .ok()
            .and_then(|v| {
                v.as_array().map(|arr| {
                    arr.iter()
                        .map(|b| {
                            let name = str_field(b, "name");
                            let url = str_field(b, "server");
                            let username = str_field(b, "username");
                            let lcnt = b
                                .get("lines")
                                .and_then(Value::as_array)
                                .map(|l| l.len())
                                .unwrap_or(1) as i32;
                            BatchPreviewItem {
                                name: SharedString::from(if name.is_empty() {
                                    url.as_str()
                                } else {
                                    name.as_str()
                                }),
                                url: SharedString::from(url),
                                username: SharedString::from(username),
                                line_count: lcnt,
                            }
                        })
                        .collect()
                })
            })
            .unwrap_or_default();
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_batch_preview_items(ModelRc::from(Rc::new(VecModel::from(rows))));
            }
        });
    });
}

pub fn commit_batch_add(ctx: &AppCtx, text: String, fallback_user: String, fallback_pass: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(blocks) = ctx.core.account_batch_parse(json!({ "text": text })) else {
            ctx.toast("无法解析批量文本", true);
            return;
        };
        let mut payload = json!({ "blocks": blocks });
        if !fallback_user.trim().is_empty() {
            payload["fallback_username"] = json!(fallback_user.trim());
        }
        if !fallback_pass.is_empty() {
            payload["fallback_password"] = json!(fallback_pass);
        }
        match ctx.core.account_batch_add_servers(payload) {
            Ok(res) => {
                let total = res.as_array().map(|a| a.len()).unwrap_or(0);
                let ok_cnt = res
                    .as_array()
                    .map(|a| {
                        a.iter()
                            .filter(|r| r.get("ok").and_then(Value::as_bool).unwrap_or(false))
                            .count()
                    })
                    .unwrap_or(0);
                ctx.toast(format!("批量添加完成：成功 {ok_cnt} / {total} 台"), false);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_batch_modal_open(false);
                    }
                });
                refresh_accounts(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn test_connection(ctx: &AppCtx, url: String, path: String, user: String, pass: String) {
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_servers_status("正在检测服务器连通性...".into());
        }
    });
    std::thread::spawn(move || {
        let norm_path = normalize_subpath(&path);
        let server = compose_server_url(&url, &path);
        let username = user.trim();
        let mut payload = json!({ "server": server });
        if !norm_path.is_empty() {
            payload["path"] = json!(norm_path);
        }
        if !username.is_empty() {
            payload["username"] = json!(username);
            payload["password"] = json!(pass);
            payload["device_id"] = json!("linplayer-desktop");
        }
        let ui_weak = ctx.ui.clone();
        match ctx.core.account_test_connection(payload) {
            Ok(info) => {
                let name = str_field(&info, "name");
                let ver = str_field(&info, "version");
                let logged_in = info
                    .get("logged_in")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let logged_user = str_field(&info, "user_name");
                let server_desc = [name.as_str(), ver.as_str()]
                    .into_iter()
                    .filter(|s| !s.is_empty())
                    .collect::<Vec<_>>()
                    .join(" ");
                let msg = if logged_in && !logged_user.is_empty() {
                    if server_desc.is_empty() {
                        format!("连接正常 · 已用 {logged_user} 登录成功")
                    } else {
                        format!("连接正常 · {server_desc}（已用 {logged_user} 登录成功）")
                    }
                } else if !server_desc.is_empty() {
                    format!("连接正常 · {server_desc}")
                } else {
                    "连接正常".to_string()
                };
                let msg2 = msg.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_servers_status(msg2.into());
                    }
                });
                ctx.toast(msg, false);
            }
            Err(e) => {
                let msg = e.advice();
                let msg2 = msg.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_servers_status(msg2.into());
                    }
                });
                ctx.toast(msg, true);
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::{compose_server_url, normalize_subpath};

    #[test]
    fn normalize_subpath_handles_whitespace_and_slashes() {
        assert_eq!(normalize_subpath(""), "");
        assert_eq!(normalize_subpath("   "), "");
        assert_eq!(normalize_subpath("/"), "");
        assert_eq!(normalize_subpath("///"), "");
        assert_eq!(normalize_subpath("emby"), "/emby");
        assert_eq!(normalize_subpath(" /emby/ "), "/emby");
        assert_eq!(normalize_subpath("///xxx//emby///"), "/xxx/emby");
    }

    #[test]
    fn compose_server_url_strips_query_fragment_web_and_trailing_slash() {
        assert_eq!(
            compose_server_url("  https://a.com:8920/web/index.html?foo=1#bar  ", ""),
            "https://a.com:8920"
        );
        assert_eq!(
            compose_server_url("https://a.com/emby/web/index.html/", ""),
            "https://a.com/emby"
        );
        assert_eq!(
            compose_server_url("https://a.com/emby/web/", ""),
            "https://a.com/emby"
        );
        assert_eq!(
            compose_server_url("https://a.com/WEB/INDEX.HTML", ""),
            "https://a.com"
        );
        assert_eq!(
            compose_server_url("https://a.com/myweb/", ""),
            "https://a.com/myweb"
        );
        assert_eq!(compose_server_url("   ", "/emby"), "");
    }

    #[test]
    fn compose_server_url_joins_and_deduplicates_subpath() {
        assert_eq!(
            compose_server_url("https://a.com", "emby"),
            "https://a.com/emby"
        );
        assert_eq!(
            compose_server_url("https://a.com/xxx/", "///emby///"),
            "https://a.com/xxx/emby"
        );
        assert_eq!(
            compose_server_url("https://a.com/emby", "/emby"),
            "https://a.com/emby"
        );
        assert_eq!(
            compose_server_url("https://a.com/emby/", "emby/"),
            "https://a.com/emby"
        );
        assert_eq!(
            compose_server_url("https://a.com/proxy/EMBY", "/emby"),
            "https://a.com/proxy/EMBY"
        );
        assert_eq!(
            compose_server_url("https://a.com/emby/web/index.html", "/emby"),
            "https://a.com/emby"
        );
        assert_eq!(
            compose_server_url("https://a.com/myemby", "/emby"),
            "https://a.com/myemby/emby"
        );
        assert_eq!(
            compose_server_url("https://a.com/emby/sub", "/emby"),
            "https://a.com/emby/sub/emby"
        );
        assert_eq!(
            compose_server_url("https://a.com/emby/", "/"),
            "https://a.com/emby"
        );
        assert_eq!(
            compose_server_url("a.com:8096", "emby"),
            "a.com:8096/emby"
        );
        assert_eq!(
            compose_server_url("a.com:8096/emby", "/emby"),
            "a.com:8096/emby"
        );
    }
}
