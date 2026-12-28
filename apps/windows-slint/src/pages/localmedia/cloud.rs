use std::rc::Rc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{LazyLock, Mutex};
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, ModelRc, Rgba8Pixel, SharedPixelBuffer, SharedString, VecModel};

use crate::pages::{AppCtx, poster_wall, servers, str_field};
use crate::{CloudDriverItem, CloudSpaceItem, win_chrome};

use super::SOURCE_DIR_STACK;

static QR_POLL_GEN: AtomicU64 = AtomicU64::new(0);
static ACTIVE_QR_SESSION: LazyLock<Mutex<String>> = LazyLock::new(|| Mutex::new(String::new()));

// ── Base64 + PNG 解码为 Slint Image（零新增 crate 依赖）─────────────────────

fn decode_base64(input: &str) -> Option<Vec<u8>> {
    let cleaned = input
        .strip_prefix("data:image/png;base64,")
        .unwrap_or(input);
    let mut out = Vec::with_capacity(cleaned.len() * 3 / 4);
    let mut buf: u32 = 0;
    let mut bits: u8 = 0;
    for b in cleaned.bytes() {
        let val = match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => b - b'a' + 26,
            b'0'..=b'9' => b - b'0' + 52,
            b'+' | b'-' => 62,
            b'/' | b'_' => 63,
            b'=' | b'\r' | b'\n' | b' ' | b'\t' => continue,
            _ => return None,
        };
        buf = (buf << 6) | (val as u32);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push(((buf >> bits) & 0xFF) as u8);
        }
    }
    Some(out)
}

fn png_base64_to_rgba(b64: &str) -> Option<(u32, u32, Vec<u8>)> {
    let bytes = decode_base64(b64)?;
    let img = image::load_from_memory(&bytes).ok()?.to_rgba8();
    let (w, h) = img.dimensions();
    Some((w, h, img.into_raw()))
}

fn rgba_to_slint_image(w: u32, h: u32, rgba: Vec<u8>) -> Image {
    let buf = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(&rgba, w, h);
    Image::from_rgba8(buf)
}

// ── 网盘驱动列表 / 登录方式 / 多空间切换 ─────────────────────────────────────

pub fn load_cloud_drivers(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(v) = ctx.core.clouddrive_list_drivers(json!({})) else {
            return;
        };
        let mut rows = Vec::new();
        if let Some(arr) = v.get("drivers").and_then(Value::as_array) {
            for d in arr {
                let kind = str_field(d, "kind");
                let name = str_field(d, "name");
                let modes: Vec<String> = d
                    .get("login_modes")
                    .and_then(Value::as_array)
                    .map(|a| {
                        a.iter()
                            .filter_map(Value::as_str)
                            .map(str::to_lowercase)
                            .collect()
                    })
                    .unwrap_or_default();
                let has_mode = |m: &str| modes.iter().any(|x| x == m);
                let has_qr_clients = d
                    .get("qr_clients")
                    .and_then(Value::as_array)
                    .map(|a| !a.is_empty())
                    .unwrap_or(kind == "115");
                let supports_spaces = d
                    .get("supports_spaces")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let safe_threads = d
                    .get("default_safe_threads")
                    .and_then(Value::as_i64)
                    .unwrap_or(2) as i32;
                rows.push(CloudDriverItem {
                    kind: SharedString::from(kind),
                    name: SharedString::from(name),
                    supports_qr: has_mode("qr"),
                    supports_password: has_mode("password"),
                    supports_sms: has_mode("sms"),
                    supports_cookie: has_mode("cookie"),
                    supports_token: has_mode("token"),
                    supports_spaces,
                    has_qr_clients,
                    default_safe_threads: safe_threads,
                });
            }
        }
        let default_mode = rows
            .first()
            .map(|d| {
                if d.supports_qr {
                    "qr"
                } else if d.supports_password {
                    "password"
                } else if d.supports_cookie {
                    "cookie"
                } else if d.supports_token {
                    "token"
                } else if d.supports_sms {
                    "sms"
                } else {
                    "password"
                }
            })
            .unwrap_or("password")
            .to_string();
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_cloud_drivers(ModelRc::from(Rc::new(VecModel::from(rows))));
                ui.set_cloud_driver_idx(0);
                ui.set_cloud_login_mode(default_mode.into());
            }
        });
    });
}

pub fn start_cloud_qr(ctx: &AppCtx, kind: String, qr_client: String) {
    cancel_cloud_qr(ctx);
    let poll_gen = QR_POLL_GEN.fetch_add(1, Ordering::SeqCst) + 1;

    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_cloud_qr_status("loading".into());
            ui.set_cloud_qr_tip("正在获取登录二维码...".into());
            ui.set_cloud_qr_has_image(false);
        }
    });

    std::thread::spawn(move || {
        let mut payload = json!({ "kind": kind });
        if !qr_client.trim().is_empty() {
            payload["qr_client"] = json!(qr_client.trim());
        }
        let res = ctx.core.clouddrive_start_qr(payload);
        match res {
            Ok(v) => {
                if QR_POLL_GEN.load(Ordering::SeqCst) != poll_gen {
                    return;
                }
                let sid = str_field(&v, "session_id");
                let b64 = str_field(&v, "qr_png_base64");
                let tip = {
                    let t = str_field(&v, "tip");
                    if t.is_empty() {
                        "请使用对应网盘 App 扫描二维码".to_string()
                    } else {
                        t
                    }
                };
                if let Ok(mut g) = ACTIVE_QR_SESSION.lock() {
                    *g = sid.clone();
                }
                let rgba = png_base64_to_rgba(&b64);
                let ui_weak = ctx.ui.clone();
                let tip_ui = tip.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        if let Some((w, h, pixels)) = rgba {
                            ui.set_cloud_qr_image(rgba_to_slint_image(w, h, pixels));
                            ui.set_cloud_qr_has_image(true);
                        }
                        ui.set_cloud_qr_status("waiting".into());
                        ui.set_cloud_qr_tip(tip_ui.into());
                    }
                });

                // 后台轮询 clouddrive.pollQR，直到 confirmed / expired / error 或取消
                loop {
                    std::thread::sleep(Duration::from_secs(2));
                    if QR_POLL_GEN.load(Ordering::SeqCst) != poll_gen {
                        return;
                    }
                    match ctx.core.clouddrive_poll_qr(json!({ "session_id": sid })) {
                        Ok(pv) => {
                            if QR_POLL_GEN.load(Ordering::SeqCst) != poll_gen {
                                return;
                            }
                            let st = str_field(&pv, "status");
                            let msg = str_field(&pv, "message");
                            match st.as_str() {
                                "waiting" => {}
                                "scanned" => {
                                    let ui_w = ctx.ui.clone();
                                    let m = if msg.is_empty() {
                                        "已扫码，请在手机端确认登录".to_string()
                                    } else {
                                        msg
                                    };
                                    let _ = slint::invoke_from_event_loop(move || {
                                        if let Some(ui) = ui_w.upgrade() {
                                            ui.set_cloud_qr_status("scanned".into());
                                            ui.set_cloud_qr_tip(m.into());
                                        }
                                    });
                                }
                                "confirmed" => {
                                    if let Ok(mut g) = ACTIVE_QR_SESSION.lock() {
                                        g.clear();
                                    }
                                    let server_id = pv
                                        .get("account")
                                        .and_then(|a| a.get("server_id"))
                                        .and_then(Value::as_str)
                                        .unwrap_or("")
                                        .to_string();
                                    if !server_id.is_empty() {
                                        let _ = ctx.core.account_set_active_server(json!({
                                            "server_id": server_id,
                                        }));
                                    }
                                    let ui_w = ctx.ui.clone();
                                    let _ = slint::invoke_from_event_loop(move || {
                                        if let Some(ui) = ui_w.upgrade() {
                                            ui.set_cloud_qr_status("confirmed".into());
                                            ui.set_cloud_qr_tip("登录成功！".into());
                                            ui.set_cloud_qr_has_image(false);
                                        }
                                    });
                                    ctx.toast("网盘扫码登录成功", false);
                                    servers::refresh_accounts_sync(&ctx, false);
                                    ctx.navigate("poster_wall");
                                    poster_wall::load(&ctx);
                                    return;
                                }
                                "expired" => {
                                    if let Ok(mut g) = ACTIVE_QR_SESSION.lock() {
                                        g.clear();
                                    }
                                    let ui_w = ctx.ui.clone();
                                    let _ = slint::invoke_from_event_loop(move || {
                                        if let Some(ui) = ui_w.upgrade() {
                                            ui.set_cloud_qr_status("expired".into());
                                            ui.set_cloud_qr_tip("二维码已过期，请重新获取".into());
                                        }
                                    });
                                    return;
                                }
                                "error" => {
                                    if let Ok(mut g) = ACTIVE_QR_SESSION.lock() {
                                        g.clear();
                                    }
                                    let ui_w = ctx.ui.clone();
                                    let m = if msg.is_empty() {
                                        "扫码登录失败".to_string()
                                    } else {
                                        msg
                                    };
                                    let _ = slint::invoke_from_event_loop(move || {
                                        if let Some(ui) = ui_w.upgrade() {
                                            ui.set_cloud_qr_status("error".into());
                                            ui.set_cloud_qr_tip(m.into());
                                        }
                                    });
                                    return;
                                }
                                _ => {}
                            }
                        }
                        Err(e) => {
                            let ui_w = ctx.ui.clone();
                            let msg = e.advice();
                            let _ = slint::invoke_from_event_loop(move || {
                                if let Some(ui) = ui_w.upgrade() {
                                    ui.set_cloud_qr_status("error".into());
                                    ui.set_cloud_qr_tip(msg.into());
                                }
                            });
                            return;
                        }
                    }
                }
            }
            Err(e) => {
                let msg = e.advice();
                let ui_weak = ctx.ui.clone();
                let msg2 = msg.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_cloud_qr_status("error".into());
                        ui.set_cloud_qr_tip(msg2.into());
                        ui.set_cloud_qr_has_image(false);
                    }
                });
                ctx.toast(msg, true);
            }
        }
    });
}

pub fn cancel_cloud_qr(ctx: &AppCtx) {
    QR_POLL_GEN.fetch_add(1, Ordering::SeqCst);
    let sid = ACTIVE_QR_SESSION
        .lock()
        .ok()
        .map(|mut g| std::mem::take(&mut *g))
        .unwrap_or_default();
    if !sid.is_empty() {
        let core = ctx.core.clone();
        std::thread::spawn(move || {
            let _ = core.clouddrive_cancel_qr(json!({ "session_id": sid }));
        });
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_cloud_qr_status("".into());
            ui.set_cloud_qr_tip("".into());
            ui.set_cloud_qr_has_image(false);
        }
    });
}

pub fn login_cloud_password(
    ctx: &AppCtx,
    kind: String,
    base_url: String,
    username: String,
    password: String,
) {
    let ctx = ctx.clone();
    set_servers_busy(&ctx, true, "正在登录网盘...");
    std::thread::spawn(move || {
        let mut payload = json!({
            "kind": kind,
            "username": username.trim(),
            "password": password,
        });
        if !base_url.trim().is_empty() {
            payload["base_url"] = json!(base_url.trim());
        }
        finish_cloud_login(&ctx, ctx.core.clouddrive_login_password(payload));
    });
}

pub fn send_cloud_sms(ctx: &AppCtx, kind: String, phone: String) {
    let phone = phone.trim().to_string();
    if phone.is_empty() {
        ctx.toast("请输入手机号", true);
        return;
    }
    let ctx = ctx.clone();
    set_servers_busy(&ctx, true, "正在发送短信验证码...");
    std::thread::spawn(move || {
        match ctx.core.clouddrive_send_sms(json!({
            "kind": kind,
            "phone": phone,
        })) {
            Ok(v) => {
                let sid = str_field(&v, "session_id");
                let cd = v.get("cooldown_secs").and_then(Value::as_i64).unwrap_or(60);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_servers_busy(false);
                        ui.set_servers_status(format!("验证码已发送（{cd}s 后可重发）").into());
                        ui.set_cloud_sms_session_id(sid.into());
                    }
                });
                ctx.toast("短信验证码已发送", false);
            }
            Err(e) => {
                let msg = e.advice();
                set_servers_busy(&ctx, false, &msg);
                ctx.toast(msg, true);
            }
        }
    });
}

pub fn login_cloud_sms(
    ctx: &AppCtx,
    kind: String,
    session_id: String,
    phone: String,
    code: String,
) {
    let ctx = ctx.clone();
    set_servers_busy(&ctx, true, "正在校验短信验证码...");
    std::thread::spawn(move || {
        let res = ctx.core.clouddrive_login_sms(json!({
            "kind": kind,
            "session_id": session_id.trim(),
            "phone": phone.trim(),
            "code": code.trim(),
        }));
        finish_cloud_login(&ctx, res);
    });
}

pub fn login_cloud_cookie(ctx: &AppCtx, kind: String, cookie: String, name: String) {
    let cookie = cookie.trim().to_string();
    if cookie.is_empty() {
        ctx.toast("请粘贴 Cookie 凭据", true);
        return;
    }
    let ctx = ctx.clone();
    set_servers_busy(&ctx, true, "正在校验 Cookie 并登录...");
    std::thread::spawn(move || {
        let mut payload = json!({
            "kind": kind,
            "cookie": cookie,
        });
        if !name.trim().is_empty() {
            payload["name"] = json!(name.trim());
        }
        finish_cloud_login(&ctx, ctx.core.clouddrive_login_cookie(payload));
    });
}

pub fn open_cloud_web_login(ctx: &AppCtx, kind: String) {
    let url = match kind.as_str() {
        "115" => "https://115.com/",
        "quark" => "https://pan.quark.cn/",
        "uc" => "https://drive.uc.cn/",
        "baidu" => "https://pan.baidu.com/",
        "cloud189" => "https://cloud.189.cn/",
        "cloud139" => "https://yun.139.com/",
        "aliyun" => "https://www.alipan.com/",
        "123pan" => "https://www.123pan.com/",
        "thunder" => "https://pan.xunlei.com/",
        "pikpak" => "https://mypikpak.com/",
        _ => "https://api.oplist.org/",
    };
    win_chrome::open_external(url);
    ctx.toast("已在浏览器打开网盘登录页，登录后复制 Cookie 粘贴即可", false);
}

pub fn paste_clipboard_to_cookie(ctx: &AppCtx) {
    if let Some(text) = win_chrome::read_clipboard() {
        let trimmed = text.trim().to_string();
        if trimmed.is_empty() {
            ctx.toast("剪贴板为空", true);
            return;
        }
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_cloud_cookie_input(trimmed.into());
            }
        });
        ctx.toast("已从剪贴板粘贴 Cookie", false);
    } else {
        ctx.toast("无法读取剪贴板文本", true);
    }
}

pub fn login_cloud_token(
    ctx: &AppCtx,
    kind: String,
    refresh_token: String,
    auth_proxy_base: String,
    name: String,
) {
    let rt = refresh_token.trim().to_string();
    if rt.is_empty() {
        ctx.toast("请输入 Refresh Token", true);
        return;
    }
    let ctx = ctx.clone();
    set_servers_busy(&ctx, true, "正在通过 Token 授权登录...");
    std::thread::spawn(move || {
        let mut payload = json!({
            "kind": kind,
            "refresh_token": rt,
        });
        if !auth_proxy_base.trim().is_empty() {
            payload["auth_proxy_base"] = json!(auth_proxy_base.trim());
        }
        if !name.trim().is_empty() {
            payload["name"] = json!(name.trim());
        }
        finish_cloud_login(&ctx, ctx.core.clouddrive_login_token(payload));
    });
}

fn set_servers_busy(ctx: &AppCtx, busy: bool, status: &str) {
    let ui_weak = ctx.ui.clone();
    let st = status.to_string();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_servers_busy(busy);
            ui.set_servers_status(st.into());
        }
    });
}

fn finish_cloud_login(ctx: &AppCtx, res: Result<Value, crate::core::client::CoreError>) {
    match res {
        Ok(v) => {
            let server_id = v
                .get("account")
                .and_then(|a| a.get("server_id"))
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string();
            if !server_id.is_empty() {
                let _ = ctx
                    .core
                    .account_set_active_server(json!({ "server_id": server_id }));
            }
            set_servers_busy(ctx, false, "");
            ctx.toast("网盘添加成功", false);
            servers::refresh_accounts_sync(ctx, false);
            ctx.navigate("poster_wall");
            poster_wall::load(ctx);
        }
        Err(e) => {
            let msg = e.advice();
            set_servers_busy(ctx, false, &msg);
            ctx.toast(msg, true);
        }
    }
}

pub fn open_spaces_modal(ctx: &AppCtx, server_id: String, server_name: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .clouddrive_list_spaces(json!({ "server_id": server_id }))
    {
        Ok(v) => {
            let mut rows = Vec::new();
            if let Some(arr) = v.get("spaces").and_then(Value::as_array) {
                for sp in arr {
                    rows.push(CloudSpaceItem {
                        id: SharedString::from(str_field(sp, "id")),
                        name: SharedString::from(str_field(sp, "name")),
                        space_type: SharedString::from(str_field(sp, "type")),
                    });
                }
            }
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_spaces_modal_server_id(server_id.into());
                    ui.set_spaces_modal_server_name(server_name.into());
                    ui.set_spaces_modal_items(ModelRc::from(Rc::new(VecModel::from(rows))));
                    ui.set_spaces_modal_open(true);
                }
            });
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn set_cloud_space(ctx: &AppCtx, server_id: String, space_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.clouddrive_set_space(json!({
        "server_id": server_id,
        "space_id": space_id,
    })) {
        Ok(_) => {
            ctx.toast("已切换网盘挂载空间", false);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_spaces_modal_open(false);
                }
            });
            if let Ok(mut st) = SOURCE_DIR_STACK.lock() {
                st.clear();
            }
            poster_wall::load(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}
