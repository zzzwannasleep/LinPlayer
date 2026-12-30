use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Model, ModelRc, SharedString, VecModel};

use crate::OnlineSubSourceStatusData;
use crate::pages::player::online_sub::{
    decode_data_uri_to_rgba, rgba_to_slint_image, verify_state_label,
};
use crate::pages::{AppCtx, str_field};
use crate::win_chrome;

fn parse_source_statuses(v: &Value) -> Vec<OnlineSubSourceStatusData> {
    let Some(arr) = v.get("source_statuses").and_then(Value::as_array) else {
        return Vec::new();
    };
    arr.iter()
        .map(|s| {
            let requires_verify = s
                .get("requires_verify")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let verify_state = str_field(s, "verify_state");
            let verify_label = verify_state_label(&verify_state, requires_verify);
            OnlineSubSourceStatusData {
                source: SharedString::from(str_field(s, "source")),
                name: SharedString::from(str_field(s, "name")),
                enabled: s.get("enabled").and_then(Value::as_bool).unwrap_or(true),
                requires_verify,
                verify_state: SharedString::from(verify_state),
                verify_label: SharedString::from(verify_label),
                configured: s.get("configured").and_then(Value::as_bool).unwrap_or(false),
                active_mirror: SharedString::from(str_field(s, "active_mirror")),
                message: SharedString::from(str_field(s, "message")),
            }
        })
        .collect()
}

pub fn refresh_online_sub_config(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(v) = ctx.core.subtitles_get_config(json!({})) else {
            return;
        };
        let sources = parse_source_statuses(&v);
        let assrt_token = str_field(&v, "assrt_token");
        let os_api_key = str_field(&v, "opensubtitles_api_key");
        let os_user = str_field(&v, "opensubtitles_user");
        let os_pass = str_field(&v, "opensubtitles_pass");
        let zimuku_mirror = str_field(&v, "zimuku_mirror");
        let subhd_mirror = str_field(&v, "subhd_mirror");
        let auto_suggest_zh = v
            .get("auto_suggest_zh")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let using_default_assrt = v
            .get("using_default_assrt_token")
            .and_then(Value::as_bool)
            .unwrap_or(assrt_token.trim().is_empty());

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_online_sub_sources(ModelRc::from(Rc::new(VecModel::from(sources))));
                ui.set_pref_online_sub_assrt_token(assrt_token.into());
                ui.set_pref_online_sub_os_api_key(os_api_key.into());
                ui.set_pref_online_sub_os_user(os_user.into());
                ui.set_pref_online_sub_os_pass(os_pass.into());
                ui.set_pref_online_sub_zimuku_mirror(zimuku_mirror.into());
                ui.set_pref_online_sub_subhd_mirror(subhd_mirror.into());
                ui.set_pref_online_sub_auto_suggest_zh(auto_suggest_zh);
                ui.set_pref_online_sub_using_default_assrt(using_default_assrt);
            }
        });
    });
}

pub fn toggle_online_sub_source(ctx: &AppCtx, source: String, enabled: bool) {
    let mut next_enabled = Vec::new();
    if let Some(ui) = ctx.ui.upgrade() {
        let model = ui.get_pref_online_sub_sources();
        let mut updated = Vec::with_capacity(model.row_count());
        for i in 0..model.row_count() {
            if let Some(mut row) = model.row_data(i) {
                if row.source.as_str() == source {
                    row.enabled = enabled;
                }
                if row.enabled {
                    next_enabled.push(row.source.to_string());
                }
                updated.push(row);
            }
        }
        ui.set_pref_online_sub_sources(ModelRc::from(Rc::new(VecModel::from(updated))));
    }
    let c = ctx.clone();
    std::thread::spawn(move || {
        match c
            .core
            .subtitles_set_config(json!({ "enabled_sources": next_enabled }))
        {
            Ok(_) => refresh_online_sub_config(&c),
            Err(e) => {
                c.toast(e.advice(), true);
                refresh_online_sub_config(&c);
            }
        }
    });
}

pub fn set_online_sub_auto_suggest(ctx: &AppCtx, enabled: bool) {
    if let Some(ui) = ctx.ui.upgrade() {
        ui.set_pref_online_sub_auto_suggest_zh(enabled);
    }
    let c = ctx.clone();
    std::thread::spawn(move || {
        match c
            .core
            .subtitles_set_config(json!({ "auto_suggest_zh": enabled }))
        {
            Ok(_) => c.toast(
                if enabled {
                    "已开启无中文字幕时自动匹配提示"
                } else {
                    "已关闭无中文字幕自动提示"
                },
                false,
            ),
            Err(e) => {
                c.toast(e.advice(), true);
                refresh_online_sub_config(&c);
            }
        }
    });
}

pub fn save_online_sub_config(
    ctx: &AppCtx,
    assrt_token: String,
    os_api_key: String,
    os_user: String,
    os_pass: String,
    zimuku_mirror: String,
    subhd_mirror: String,
) {
    let c = ctx.clone();
    std::thread::spawn(move || {
        match c.core.subtitles_set_config(json!({
            "assrt_token": assrt_token.trim(),
            "opensubtitles_api_key": os_api_key.trim(),
            "opensubtitles_user": os_user.trim(),
            "opensubtitles_pass": os_pass,
            "zimuku_mirror": zimuku_mirror.trim(),
            "subhd_mirror": subhd_mirror.trim(),
        })) {
            Ok(_) => {
                c.toast("在线字幕配置已保存", false);
                refresh_online_sub_config(&c);
            }
            Err(e) => c.toast(e.advice(), true),
        }
    });
}

fn present_settings_challenge(ctx: &AppCtx, challenge: &Value) {
    let cid = str_field(challenge, "challenge_id");
    let source = str_field(challenge, "source");
    let kind = str_field(challenge, "kind");
    let title = str_field(challenge, "title");
    let hint = str_field(challenge, "hint");
    let placeholder = str_field(challenge, "input_placeholder");
    let fallback_url = str_field(challenge, "fallback_url");
    let can_refresh = challenge
        .get("can_refresh")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let img_uri = str_field(challenge, "image_data_uri");
    let rgba = if img_uri.is_empty() {
        None
    } else {
        decode_data_uri_to_rgba(&img_uri)
    };
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_settings_sub_challenge_id(cid.into());
            ui.set_settings_sub_challenge_source(source.into());
            ui.set_settings_sub_challenge_kind(kind.into());
            ui.set_settings_sub_challenge_title(title.into());
            ui.set_settings_sub_challenge_hint(hint.into());
            ui.set_settings_sub_challenge_placeholder(placeholder.into());
            ui.set_settings_sub_challenge_fallback_url(fallback_url.into());
            ui.set_settings_sub_challenge_can_refresh(can_refresh);
            ui.set_settings_sub_challenge_busy(false);
            ui.set_settings_sub_challenge_error("".into());
            ui.set_settings_sub_challenge_code("".into());
            if let Some((w, h, px)) = rgba {
                ui.set_settings_sub_challenge_image(rgba_to_slint_image(w, h, px));
                ui.set_settings_sub_challenge_has_image(true);
            } else {
                ui.set_settings_sub_challenge_has_image(false);
            }
            ui.set_settings_sub_challenge_open(true);
        }
    });
}

pub fn begin_online_sub_verify(ctx: &AppCtx, source: String, refresh: bool) {
    if let Some(ui) = ctx.ui.upgrade() {
        if ui.get_settings_sub_challenge_open() {
            ui.set_settings_sub_challenge_busy(true);
            ui.set_settings_sub_challenge_error("".into());
        }
    }
    let c = ctx.clone();
    std::thread::spawn(move || {
        match c.core.subtitles_begin_verify(json!({
            "source": source,
            "refresh": refresh,
        })) {
            Ok(v) => {
                let verified = v.get("verified").and_then(Value::as_bool).unwrap_or(false);
                let msg = str_field(&v, "message");
                if verified && !refresh {
                    c.toast(
                        if msg.is_empty() {
                            "该字幕源当前已验证有效，无需重复验证"
                        } else {
                            msg.as_str()
                        },
                        false,
                    );
                    refresh_online_sub_config(&c);
                    return;
                }
                if let Some(ch) = v.get("challenge").filter(|x| !x.is_null()) {
                    present_settings_challenge(&c, ch);
                } else {
                    let ui_w = c.ui.clone();
                    let err_m = if msg.is_empty() {
                        "未获取到验证挑战信息".to_string()
                    } else {
                        msg
                    };
                    c.toast(&err_m, true);
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w.upgrade() {
                            ui.set_settings_sub_challenge_busy(false);
                            ui.set_settings_sub_challenge_error(err_m.into());
                        }
                    });
                }
            }
            Err(e) => {
                let advice = e.advice();
                c.toast(&advice, true);
                let ui_w = c.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        ui.set_settings_sub_challenge_busy(false);
                        ui.set_settings_sub_challenge_error(advice.into());
                    }
                });
            }
        }
    });
}

pub fn submit_online_sub_challenge(ctx: &AppCtx, challenge_id: String, code: String) {
    if let Some(ui) = ctx.ui.upgrade() {
        ui.set_settings_sub_challenge_busy(true);
        ui.set_settings_sub_challenge_error("".into());
    }
    let c = ctx.clone();
    std::thread::spawn(move || {
        match c.core.subtitles_verify_challenge(json!({
            "challenge_id": challenge_id,
            "code": code.trim(),
        })) {
            Ok(v) => {
                let ok = v.get("ok").and_then(Value::as_bool).unwrap_or(false);
                let msg = str_field(&v, "message");
                if ok {
                    close_online_sub_challenge(&c);
                    c.toast(
                        if msg.is_empty() {
                            "验证成功，已持久化保存会话 Cookie"
                        } else {
                            msg.as_str()
                        },
                        false,
                    );
                    refresh_online_sub_config(&c);
                } else {
                    if let Some(ch) = v.get("challenge").filter(|x| !x.is_null()) {
                        present_settings_challenge(&c, ch);
                    }
                    let err_m = if msg.is_empty() {
                        "验证失败，请重试".to_string()
                    } else {
                        msg
                    };
                    let ui_w = c.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w.upgrade() {
                            ui.set_settings_sub_challenge_busy(false);
                            ui.set_settings_sub_challenge_error(err_m.into());
                        }
                    });
                }
            }
            Err(e) => {
                let advice = e.advice();
                let ui_w = c.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        ui.set_settings_sub_challenge_busy(false);
                        ui.set_settings_sub_challenge_error(advice.into());
                    }
                });
            }
        }
    });
}

pub fn close_online_sub_challenge(ctx: &AppCtx) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_settings_sub_challenge_open(false);
            ui.set_settings_sub_challenge_busy(false);
            ui.set_settings_sub_challenge_error("".into());
            ui.set_settings_sub_challenge_code("".into());
        }
    });
}

pub fn open_external_url(url: String) {
    let u = url.trim();
    if !u.is_empty() {
        win_chrome::open_external(u);
    }
}
