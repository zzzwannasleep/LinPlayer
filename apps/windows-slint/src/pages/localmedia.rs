use std::rc::Rc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{LazyLock, Mutex};
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, ModelRc, Rgba8Pixel, SharedPixelBuffer, SharedString, VecModel};

use crate::{
    CloudDriverItem, CloudSpaceItem, LocalFileEntry, TmdbCandidateRow, UnmatchedFileRow,
    win_chrome,
};

use super::{AppCtx, detail, home, library, servers, str_field};

static QR_POLL_GEN: AtomicU64 = AtomicU64::new(0);
static ACTIVE_QR_SESSION: LazyLock<Mutex<String>> = LazyLock::new(|| Mutex::new(String::new()));
static SOURCE_DIR_STACK: LazyLock<Mutex<Vec<(String, String)>>> =
    LazyLock::new(|| Mutex::new(Vec::new()));

#[derive(Clone, Default)]
struct RematchTarget {
    server_id: String,
    target_id: String,
    file_ids: Vec<String>,
}

static REMATCH_TARGET: LazyLock<Mutex<RematchTarget>> =
    LazyLock::new(|| Mutex::new(RematchTarget::default()));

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

fn format_bytes(size: i64) -> String {
    if size <= 0 {
        return String::new();
    }
    let f = size as f64;
    if f >= 1_073_741_824.0 {
        format!("{:.2} GB", f / 1_073_741_824.0)
    } else if f >= 1_048_576.0 {
        format!("{:.1} MB", f / 1_048_576.0)
    } else {
        format!("{:.0} KB", (f / 1024.0).max(1.0))
    }
}

fn phase_label(phase: &str) -> &'static str {
    match phase {
        "probing" => "探测根目录",
        "listing" => "遍历目录",
        "clustering" => "目录聚类",
        "ai" => "AI 语义识别",
        "matching" => "TMDB 匹配",
        "saving" => "写入索引",
        "done" => "扫描完成",
        _ => "准备中",
    }
}

// ── 1. 本地文件夹源注册与刮削配置 ────────────────────────────────────────────

pub fn pick_local_source_folder(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(dir) = win_chrome::pick_folder("选择本地媒体库文件夹") else {
            return;
        };
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_local_add_folder_path(dir.into());
            }
        });
    });
}

pub fn add_local_source(
    ctx: &AppCtx,
    folder_path: String,
    name: String,
    enable_scrape: bool,
    scan_roots_text: String,
) {
    let folder = folder_path.trim().to_string();
    if folder.is_empty() {
        ctx.toast("请先选择本地文件夹路径", true);
        return;
    }
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_servers_busy(true);
            ui.set_servers_status("正在注册本地文件夹源...".into());
        }
    });

    std::thread::spawn(move || {
        let display = if name.trim().is_empty() {
            std::path::Path::new(&folder)
                .file_name()
                .map(|s| s.to_string_lossy().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| folder.clone())
        } else {
            name.trim().to_string()
        };

        let res = ctx.core.source_login(json!({
            "kind": "local",
            "base_url": folder,
            "username": display,
        }));

        if let Err(e) = res {
            let msg = e.advice();
            let ui_weak = ctx.ui.clone();
            let msg2 = msg.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_servers_busy(false);
                    ui.set_servers_status(msg2.into());
                }
            });
            ctx.toast(msg, true);
            return;
        }

        let roots: Vec<String> = scan_roots_text
            .split([',', ';', '\n'])
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(String::from)
            .collect();
        let default_view = if enable_scrape { "library" } else { "folder" };
        let _ = ctx.core.localmedia_set_source_config(json!({
            "server_id": folder,
            "enabled": enable_scrape,
            "scan_roots": roots,
            "default_view": default_view,
        }));

        let _ = ctx
            .core
            .account_set_active_server(json!({ "server_id": folder }));

        if enable_scrape {
            let _ = ctx
                .core
                .localmedia_scan(json!({ "server_id": folder, "full": false }));
        }

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_servers_busy(false);
                ui.set_servers_status("".into());
                ui.set_local_add_folder_path("".into());
            }
        });
        ctx.toast(
            if enable_scrape {
                "本地媒体库已添加并开始刮削扫描"
            } else {
                "本地文件夹源已添加"
            },
            false,
        );
        servers::refresh_accounts(&ctx);
        ctx.navigate("library");
        sync_active_source_state(&ctx);
    });
}

pub fn open_source_scrape_modal(ctx: &AppCtx, server_id: String, server_name: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let cfg = ctx
            .core
            .localmedia_get_source_config(json!({ "server_id": server_id }))
            .unwrap_or_else(|_| json!({}));
        let enabled = cfg.get("enabled").and_then(Value::as_bool).unwrap_or(false);
        let default_view = {
            let s = str_field(&cfg, "default_view");
            if s.is_empty() { "library".to_string() } else { s }
        };
        let roots = cfg
            .get("scan_roots")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .collect::<Vec<_>>()
                    .join(", ")
            })
            .unwrap_or_default();

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_scrape_cfg_server_id(server_id.into());
                ui.set_scrape_cfg_server_name(server_name.into());
                ui.set_scrape_cfg_enabled(enabled);
                ui.set_scrape_cfg_roots(roots.into());
                ui.set_scrape_cfg_default_view(default_view.into());
                ui.set_scrape_cfg_modal_open(true);
            }
        });
    });
}

pub fn save_source_scrape_config(
    ctx: &AppCtx,
    server_id: String,
    enabled: bool,
    roots_text: String,
    default_view: String,
) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let roots: Vec<String> = roots_text
            .split([',', ';', '\n'])
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(String::from)
            .collect();
        let dv = if default_view == "folder" {
            "folder"
        } else {
            "library"
        };
        match ctx.core.localmedia_set_source_config(json!({
            "server_id": server_id,
            "enabled": enabled,
            "scan_roots": roots,
            "default_view": dv,
        })) {
            Ok(_) => {
                ctx.toast("已保存源刮削配置", false);
                if enabled {
                    let _ = ctx
                        .core
                        .localmedia_scan(json!({ "server_id": server_id, "full": false }));
                }
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_scrape_cfg_modal_open(false);
                    }
                });
                sync_active_source_state(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

// ── 2. 网盘驱动列表 / 登录方式 / 多空间切换 ──────────────────────────────────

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
                                    servers::refresh_accounts(&ctx);
                                    ctx.navigate("library");
                                    sync_active_source_state(&ctx);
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
            servers::refresh_accounts(ctx);
            ctx.navigate("library");
            sync_active_source_state(ctx);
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
            sync_active_source_state(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

// ── 3. 媒体库顶栏双模式视图 / 扫描进度 / 未识别面板 ───────────────────────────

pub fn sync_active_source_state(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    if !sess.is_scrapable() {
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_view_mode("library".into());
                ui.set_scan_active(false);
                ui.set_scan_unmatched_count(0);
            }
        });
        return;
    }

    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let sid = sess.canonical_server().to_string();
        let cfg = ctx
            .core
            .localmedia_get_source_config(json!({ "server_id": sid }))
            .unwrap_or_else(|_| json!({}));
        let default_view = {
            let dv = str_field(&cfg, "default_view");
            if dv == "folder" { "folder".to_string() } else { "library".to_string() }
        };

        let status = ctx
            .core
            .localmedia_scan_status(json!({ "server_id": sid }))
            .ok();
        let unmatched_total = ctx
            .core
            .localmedia_unmatched(json!({ "server_id": sid, "start": 0, "limit": 1 }))
            .ok()
            .and_then(|v| v.get("total").and_then(Value::as_i64))
            .unwrap_or(0) as i32;

        let ui_weak = ctx.ui.clone();
        let dv_ui = default_view.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_view_mode(dv_ui.into());
                ui.set_scan_unmatched_count(unmatched_total);
            }
        });

        if let Some(st) = status {
            apply_scan_status_value(&ctx, &st);
        }

        if default_view == "folder" {
            load_source_dir(&ctx, String::new(), String::new(), true);
        }
    });
}

pub fn set_library_view_mode(ctx: &AppCtx, mode: String) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let mode = if mode == "folder" { "folder" } else { "library" };
    let ui_weak = ctx.ui.clone();
    let mode_s = mode.to_string();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_library_view_mode(mode_s.into());
        }
    });

    if sess.is_scrapable() {
        let core = ctx.core.clone();
        let sid = sess.canonical_server().to_string();
        let dv = mode.to_string();
        std::thread::spawn(move || {
            let _ = core.localmedia_set_source_config(json!({
                "server_id": sid,
                "default_view": dv,
            }));
        });
    }

    if mode == "folder" {
        load_source_dir(ctx, String::new(), String::new(), true);
    } else {
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_local_dir("".into());
            }
        });
        library::load_views_only_force(ctx);
    }
}

pub fn load_source_dir(ctx: &AppCtx, dir_id: String, dir_name: String, reset_stack: bool) {
    let ctx = ctx.clone();
    if let Ok(mut st) = SOURCE_DIR_STACK.lock() {
        if reset_stack {
            st.clear();
        }
        if !dir_id.is_empty() {
            st.push((dir_id.clone(), dir_name.clone()));
        }
    }
    let breadcrumb = SOURCE_DIR_STACK
        .lock()
        .ok()
        .map(|st| {
            if st.is_empty() {
                "根目录".to_string()
            } else {
                format!(
                    "根目录 / {}",
                    st.iter()
                        .map(|(_, n)| n.as_str())
                        .collect::<Vec<_>>()
                        .join(" / ")
                )
            }
        })
        .unwrap_or_else(|| "根目录".to_string());

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_library_loading(true);
            ui.set_source_dir_path(breadcrumb.into());
        }
    });

    std::thread::spawn(move || match ctx.core.source_list_dir(json!({ "dir_id": dir_id })) {
        Ok(v) => {
            let mut rows = Vec::new();
            let arr = v
                .as_array()
                .or_else(|| v.get("entries").and_then(Value::as_array))
                .or_else(|| v.get("items").and_then(Value::as_array));
            if let Some(list) = arr {
                for ent in list {
                    let id = str_field(ent, "id");
                    let name = str_field(ent, "name");
                    let is_dir = ent.get("is_dir").and_then(Value::as_bool).unwrap_or(false);
                    let size = ent.get("size").and_then(Value::as_i64).unwrap_or(0);
                    rows.push(LocalFileEntry {
                        id: SharedString::from(id),
                        name: SharedString::from(name),
                        is_dir,
                        size_text: SharedString::from(if is_dir {
                            "文件夹".to_string()
                        } else {
                            format_bytes(size)
                        }),
                        modified_text: SharedString::new(),
                    });
                }
            }
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_source_dir_entries(ModelRc::from(Rc::new(VecModel::from(rows))));
                    ui.set_library_loading(false);
                }
            });
        }
        Err(e) => {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_library_loading(false);
                }
            });
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn source_dir_up(ctx: &AppCtx) {
    let parent_id = {
        let Ok(mut st) = SOURCE_DIR_STACK.lock() else {
            return;
        };
        st.pop();
        st.last().map(|(id, _)| id.clone()).unwrap_or_default()
    };
    let breadcrumb = SOURCE_DIR_STACK
        .lock()
        .ok()
        .map(|st| {
            if st.is_empty() {
                "根目录".to_string()
            } else {
                format!(
                    "根目录 / {}",
                    st.iter()
                        .map(|(_, n)| n.as_str())
                        .collect::<Vec<_>>()
                        .join(" / ")
                )
            }
        })
        .unwrap_or_else(|| "根目录".to_string());

    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_library_loading(true);
            ui.set_source_dir_path(breadcrumb.into());
        }
    });
    std::thread::spawn(move || match ctx.core.source_list_dir(json!({ "dir_id": parent_id })) {
        Ok(v) => {
            let mut rows = Vec::new();
            let arr = v
                .as_array()
                .or_else(|| v.get("entries").and_then(Value::as_array))
                .or_else(|| v.get("items").and_then(Value::as_array));
            if let Some(list) = arr {
                for ent in list {
                    let id = str_field(ent, "id");
                    let name = str_field(ent, "name");
                    let is_dir = ent.get("is_dir").and_then(Value::as_bool).unwrap_or(false);
                    let size = ent.get("size").and_then(Value::as_i64).unwrap_or(0);
                    rows.push(LocalFileEntry {
                        id: SharedString::from(id),
                        name: SharedString::from(name),
                        is_dir,
                        size_text: SharedString::from(if is_dir {
                            "文件夹".to_string()
                        } else {
                            format_bytes(size)
                        }),
                        modified_text: SharedString::new(),
                    });
                }
            }
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_source_dir_entries(ModelRc::from(Rc::new(VecModel::from(rows))));
                    ui.set_library_loading(false);
                }
            });
        }
        Err(e) => {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_library_loading(false);
                }
            });
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn play_source_entry(ctx: &AppCtx, entry_id: String, name: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.source_play(json!({
        "entry": { "id": entry_id, "name": name, "is_dir": false, "is_video": true },
    })) {
        Ok(_) => {}
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn start_scan(ctx: &AppCtx, full: bool) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let sid = sess.canonical_server().to_string();
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.localmedia_scan(json!({
        "server_id": sid,
        "full": full,
    })) {
        Ok(v) => {
            let started = v.get("started").and_then(Value::as_bool).unwrap_or(false);
            if started {
                ctx.toast("已开始扫描与刮削", false);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_scan_active(true);
                        ui.set_scan_phase_text("准备中".into());
                    }
                });
            } else {
                ctx.toast("当前源已在扫描中", false);
            }
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn cancel_scan(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let sid = sess.canonical_server().to_string();
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .localmedia_cancel_scan(json!({ "server_id": sid }))
    {
        Ok(_) => ctx.toast("已请求取消扫描", false),
        Err(e) => ctx.toast(e.advice(), true),
    });
}

fn apply_scan_status_value(ctx: &AppCtx, data: &Value) {
    let state = str_field(data, "state");
    let phase = str_field(data, "phase");
    let scanned = data
        .get("scanned_files")
        .and_then(Value::as_i64)
        .unwrap_or(0) as i32;
    let total = data
        .get("total_discovered")
        .and_then(Value::as_i64)
        .unwrap_or(0) as i32;
    let unmatched = data
        .get("unmatched")
        .and_then(Value::as_i64)
        .unwrap_or(0) as i32;
    let current = str_field(data, "current_name");
    let active = state == "scanning";
    let frac = if total > 0 {
        (scanned as f32 / total as f32).clamp(0.0, 1.0)
    } else {
        0.0
    };
    let phase_txt = phase_label(&phase).to_string();

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_scan_active(active);
            ui.set_scan_phase_text(phase_txt.into());
            ui.set_scan_scanned(scanned);
            ui.set_scan_total(total);
            ui.set_scan_current_name(current.into());
            ui.set_scan_progress_frac(frac);
            if unmatched > 0 || !active {
                ui.set_scan_unmatched_count(unmatched);
            }
        }
    });
}

pub fn handle_scan_progress_event(ctx: &AppCtx, data: &Value) {
    apply_scan_status_value(ctx, data);
}

pub fn handle_scan_finished_event(ctx: &AppCtx, data: &Value) {
    apply_scan_status_value(ctx, data);
    let state = str_field(data, "state");
    let err_msg = str_field(data, "error");
    let matched = data.get("matched").and_then(Value::as_i64).unwrap_or(0);
    let unmatched = data.get("unmatched").and_then(Value::as_i64).unwrap_or(0);
    match state.as_str() {
        "done" => ctx.toast(
            format!("扫描完成：已识别 {matched} 项，未识别 {unmatched} 项"),
            false,
        ),
        "canceled" => ctx.toast("扫描已取消", false),
        "paused" => ctx.toast(
            if err_msg.is_empty() {
                "触发网盘限流保护，已暂停本次扫描".to_string()
            } else {
                format!("扫描已暂停：{err_msg}")
            },
            true,
        ),
        "error" if !err_msg.is_empty() => ctx.toast(format!("扫描失败：{err_msg}"), true),
        _ => {}
    }

    ctx.invalidate_home_views_cache();
    library::load_views_only_force(ctx);
    home::load_force(ctx);
}

// ── 4. 未识别面板 & TMDB 重新识别弹窗 ─────────────────────────────────────────

pub fn open_unmatched_panel(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let sid = sess.canonical_server().to_string();
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.localmedia_unmatched(json!({
        "server_id": sid,
        "start": 0,
        "limit": 200,
    })) {
        Ok(v) => {
            let total = v.get("total").and_then(Value::as_i64).unwrap_or(0) as i32;
            let mut rows = Vec::new();
            if let Some(arr) = v.get("items").and_then(Value::as_array) {
                for item in arr {
                    rows.push(UnmatchedFileRow {
                        file_id: SharedString::from(str_field(item, "file_id")),
                        file_name: SharedString::from(str_field(item, "file_name")),
                        rel_path: SharedString::from(str_field(item, "rel_path")),
                        size_text: SharedString::from(format_bytes(
                            item.get("size_bytes").and_then(Value::as_i64).unwrap_or(0),
                        )),
                    });
                }
            }
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_scan_unmatched_count(total);
                    ui.set_unmatched_items(ModelRc::from(Rc::new(VecModel::from(rows))));
                    ui.set_unmatched_modal_open(true);
                }
            });
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn open_rematch_modal(
    ctx: &AppCtx,
    target_id: String,
    file_id: String,
    display_name: String,
) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let sid = sess.canonical_server().to_string();
    if let Ok(mut g) = REMATCH_TARGET.lock() {
        *g = RematchTarget {
            server_id: sid,
            target_id,
            file_ids: if file_id.is_empty() {
                Vec::new()
            } else {
                vec![file_id]
            },
        };
    }

    let cleaned_query = display_name
        .rsplit_once('.')
        .map(|(stem, _)| stem.to_string())
        .unwrap_or_else(|| display_name.clone());
    let ui_weak = ctx.ui.clone();
    let q_for_search = cleaned_query.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_rematch_title(display_name.into());
            ui.set_rematch_query(cleaned_query.into());
            ui.set_rematch_year("".into());
            ui.set_rematch_media_type("all".into());
            ui.set_rematch_season("".into());
            ui.set_rematch_episode("".into());
            ui.set_rematch_candidates(ModelRc::from(Rc::new(VecModel::from(Vec::new()))));
            ui.set_rematch_modal_open(true);
        }
    });

    if !q_for_search.trim().is_empty() {
        search_tmdb_match(ctx, q_for_search, "all".into(), String::new());
    }
}

pub fn search_tmdb_match(ctx: &AppCtx, query: String, media_type: String, year_text: String) {
    let q = query.trim().to_string();
    if q.is_empty() {
        ctx.toast("请输入搜索关键词或 TMDB ID", true);
        return;
    }
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_rematch_loading(true);
        }
    });

    std::thread::spawn(move || {
        let mut payload = json!({
            "query": q,
            "media_type": media_type,
        });
        if let Ok(y) = year_text.trim().parse::<i64>() {
            if y > 1800 {
                payload["year"] = json!(y);
            }
        }
        match ctx.core.localmedia_search_match(payload) {
            Ok(v) => {
                let mut rows = Vec::new();
                if let Some(arr) = v.get("candidates").and_then(Value::as_array) {
                    for c in arr {
                        let tmdb_id = c.get("tmdb_id").and_then(Value::as_i64).unwrap_or(0) as i32;
                        let mt = str_field(c, "media_type");
                        let title = str_field(c, "title");
                        let orig = str_field(c, "original_title");
                        let year = c.get("year").and_then(Value::as_i64).unwrap_or(0);
                        let rating = c.get("rating").and_then(Value::as_f64).unwrap_or(0.0);
                        let overview = str_field(c, "overview");
                        rows.push(TmdbCandidateRow {
                            tmdb_id,
                            media_type: SharedString::from(mt),
                            title: SharedString::from(title),
                            original_title: SharedString::from(orig),
                            year_text: SharedString::from(if year > 0 {
                                year.to_string()
                            } else {
                                String::new()
                            }),
                            rating_text: SharedString::from(if rating > 0.0 {
                                format!("{rating:.1}")
                            } else {
                                String::new()
                            }),
                            overview: SharedString::from(overview),
                        });
                    }
                }
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_rematch_candidates(ModelRc::from(Rc::new(VecModel::from(rows))));
                        ui.set_rematch_loading(false);
                    }
                });
            }
            Err(e) => {
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_rematch_loading(false);
                    }
                });
                ctx.toast(e.advice(), true);
            }
        }
    });
}

pub fn apply_tmdb_match(
    ctx: &AppCtx,
    tmdb_id: i32,
    media_type: String,
    season_text: String,
    episode_text: String,
) {
    let target = REMATCH_TARGET
        .lock()
        .ok()
        .map(|g| g.clone())
        .unwrap_or_default();
    if target.server_id.is_empty() || tmdb_id <= 0 {
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut payload = json!({
            "server_id": target.server_id,
            "target_id": target.target_id,
            "media_type": media_type,
            "tmdb_id": tmdb_id,
        });
        if !target.file_ids.is_empty() {
            payload["file_ids"] = json!(target.file_ids);
        }
        if let Ok(s) = season_text.trim().parse::<i64>() {
            if s > 0 {
                payload["season"] = json!(s);
            }
        }
        if let Ok(ep) = episode_text.trim().parse::<i64>() {
            if ep > 0 {
                payload["episode"] = json!(ep);
            }
        }

        match ctx.core.localmedia_apply_match(payload) {
            Ok(v) => {
                let new_id = str_field(&v, "new_item_id");
                ctx.toast("已绑定新的 TMDB 元数据", false);
                ctx.invalidate_home_views_cache();
                if !target.target_id.is_empty() {
                    ctx.invalidate_detail_cache(&target.server_id, &target.target_id);
                }
                let ui_weak = ctx.ui.clone();
                let reopen_unmatched = ui_weak
                    .upgrade()
                    .map(|u| u.get_unmatched_modal_open())
                    .unwrap_or(false);
                let in_detail = ui_weak
                    .upgrade()
                    .map(|u| u.get_current_route().as_str() == "detail")
                    .unwrap_or(false);
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_rematch_modal_open(false);
                    }
                });
                if reopen_unmatched {
                    open_unmatched_panel(&ctx);
                }
                library::load_views_only_force(&ctx);
                home::load_force(&ctx);
                if in_detail && !new_id.is_empty() {
                    detail::open(&ctx, new_id, "library");
                }
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

// ── 5. 设置页 — "刮削与 AI" ──────────────────────────────────────────────────

pub fn load_scraper_settings(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(v) = ctx.core.localmedia_get_settings(json!({})) else {
            return;
        };
        apply_scraper_settings_to_ui(&ctx, &v);
    });
}

fn apply_scraper_settings_to_ui(ctx: &AppCtx, v: &Value) {
    let threads = v.get("threads").and_then(Value::as_i64).unwrap_or(2).clamp(2, 12) as i32;
    let ai_mode = {
        let m = str_field(v, "ai_mode");
        if m.is_empty() { "fallback".to_string() } else { m }
    };
    let ai_model = str_field(v, "ai_model_override");
    let rules_url = str_field(v, "rules_url");
    let rules_ver = str_field(v, "rules_version");
    let rules_ts = v.get("rules_updated_at").and_then(Value::as_i64).unwrap_or(0);
    let updated_text = if rules_ts > 0 {
        format!("版本 {rules_ver} · 已缓存")
    } else if !rules_ver.is_empty() {
        format!("内置基线版本 {rules_ver}")
    } else {
        "内置基线规则".to_string()
    };

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_scraper_threads(threads);
            ui.set_pref_scraper_ai_mode(ai_mode.into());
            ui.set_pref_scraper_ai_model(ai_model.into());
            ui.set_pref_scraper_rules_url(rules_url.into());
            ui.set_pref_scraper_rules_version(updated_text.into());
        }
    });
}

pub fn save_scraper_settings(
    ctx: &AppCtx,
    threads: i32,
    ai_mode: String,
    ai_model_override: String,
    rules_url: String,
) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.localmedia_set_settings(json!({
            "threads": threads.clamp(2, 12),
            "ai_mode": ai_mode,
            "ai_model_override": ai_model_override.trim(),
            "rules_url": rules_url.trim(),
        })) {
            Ok(v) => {
                apply_scraper_settings_to_ui(&ctx, &v);
                ctx.toast("已保存刮削与 AI 设置", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn refresh_scraper_rules(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.localmedia_refresh_rules(json!({})) {
        Ok(v) => {
            let ver = str_field(&v, "version");
            let updated = v.get("updated").and_then(Value::as_bool).unwrap_or(false);
            if updated {
                ctx.toast(format!("云端规则包已更新至 {ver}"), false);
            } else {
                ctx.toast(format!("规则包已是最新（{ver}）"), false);
            }
            load_scraper_settings(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}
