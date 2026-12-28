use std::sync::Arc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};

use crate::pages::{AppCtx, str_field};
use crate::{PlayerOverlayWindow, win_chrome};

use super::PlayerController;

impl PlayerController {
    pub(super) fn wire_ai_sub_callbacks(
        self: &Arc<Self>,
        ctx: &AppCtx,
        overlay: &PlayerOverlayWindow,
    ) {
        let ctrl = self;
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_start_ai_translate(move || {
                let media_title = ctrl_c
                    .overlay
                    .upgrade()
                    .map(|ov| ov.get_media_title().to_string())
                    .unwrap_or_default();
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    match c.core.player_translate_subtitle(json!({
                        "media_title": media_title,
                    })) {
                        Ok(st) => {
                            ctrl_bg.apply_ai_translate_status(&st);
                        }
                        Err(e) => {
                            let msg = e.advice();
                            ctrl_bg.apply_ai_translate_status(&json!({
                                "state": "error",
                                "message": msg,
                            }));
                            c.toast(msg, true);
                        }
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_cancel_ai_translate(move || {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    if let Ok(st) = c.core.player_cancel_translate(json!({})) {
                        ctrl_bg.apply_ai_translate_status(&st);
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_start_asr_translate(move |model, backend, lang| {
                let media_title = ctrl_c
                    .overlay
                    .upgrade()
                    .map(|ov| ov.get_media_title().to_string())
                    .unwrap_or_default();
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                let m = model.to_string();
                let b = backend.to_string();
                let l = lang.to_string();
                std::thread::spawn(move || {
                    match c.core.player_asr_translate(json!({
                        "model": m,
                        "backend": b,
                        "language": l,
                        "media_title": media_title,
                    })) {
                        Ok(st) => ctrl_bg.apply_asr_status(&st),
                        Err(e) => {
                            let msg = e.advice();
                            ctrl_bg.apply_asr_status(&json!({
                                "state": "error",
                                "message": msg,
                            }));
                            c.toast(msg, true);
                        }
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_cancel_asr_translate(move || {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    if let Ok(st) = c.core.player_cancel_asr_translate(json!({})) {
                        ctrl_bg.apply_asr_status(&st);
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_restyle_ai_sub(move |style_preset, layout_order, force_style| {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                let lo = layout_order.to_string();
                std::thread::spawn(move || {
                    match c.core.player_restyle_translated_sub(json!({
                        "style_preset": style_preset,
                        "layout_order": lo,
                        "force_style": force_style,
                    })) {
                        Ok(st) => {
                            ctrl_bg.apply_ai_translate_status(&st);
                        }
                        Err(e) => c.toast(e.advice(), true),
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            overlay.on_export_ai_sub(move |fmt| {
                let c = ctx.clone();
                let format = fmt.to_string();
                std::thread::spawn(move || {
                    let st = c.core.player_translate_status(json!({})).unwrap_or(Value::Null);
                    let mut def_name = str_field(&st, "suggested_name");
                    if def_name.is_empty() {
                        def_name = "subtitle.chs.ass".to_string();
                    }
                    if format == "srt" && def_name.to_lowercase().ends_with(".ass") {
                        def_name.truncate(def_name.len() - 4);
                        def_name.push_str(".srt");
                    }
                    let (filter_name, filter_spec) = if format == "srt" {
                        ("SRT 字幕文件", "*.srt")
                    } else {
                        ("ASS 字幕文件", "*.ass")
                    };
                    let Some(path) =
                        win_chrome::save_file("导出 AI 翻译字幕", &def_name, filter_name, filter_spec)
                    else {
                        return;
                    };
                    match c.core.player_export_translated_sub(json!({
                        "path": path,
                        "format": format,
                    })) {
                        Ok(v) => {
                            let fname = str_field(&v, "filename");
                            c.toast(format!("已导出字幕：{}", fname), false);
                        }
                        Err(e) => c.toast(e.advice(), true),
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            overlay.on_open_ai_sub_folder(move || {
                let c = ctx.clone();
                std::thread::spawn(move || {
                    if let Err(e) = c.core.player_open_translated_sub_folder(json!({})) {
                        c.toast(e.advice(), true);
                    }
                });
            });
        }
    }

    pub(super) fn apply_ai_translate_status(&self, st: &Value) {
        let state = str_field(st, "state");
        let pct = st.get("percent").and_then(Value::as_f64).unwrap_or(0.0) as f32;
        let msg = str_field(st, "message");
        let style = st.get("style_preset").and_then(Value::as_i64).unwrap_or(0) as i32;
        let layout = str_field(st, "layout_order");
        let force = st.get("force_style").and_then(Value::as_bool);
        let can_export = st.get("can_export").and_then(Value::as_bool).unwrap_or(false);

        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                if !state.is_empty() {
                    ov.set_ai_sub_state(state.into());
                }
                ov.set_ai_sub_percent(pct);
                ov.set_ai_sub_message(msg.into());
                if (1..=5).contains(&style) {
                    ov.set_ai_sub_style(style);
                }
                if !layout.is_empty() {
                    ov.set_ai_sub_layout(layout.into());
                }
                if let Some(f) = force {
                    ov.set_ai_sub_force_style(f);
                }
                ov.set_ai_sub_can_export(can_export);
            }
        });
    }

    pub fn refresh_ai_translate_status(&self, ctx: &AppCtx) {
        if let Ok(cfg) = ctx.core.prefs_get_ai_translate(json!({})) {
            let style = cfg.get("style_preset").and_then(Value::as_i64).unwrap_or(1) as i32;
            let layout = str_field(&cfg, "layout_order");
            let force = cfg.get("force_style").and_then(Value::as_bool).unwrap_or(false);
            let ov_weak = self.overlay.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_ai_sub_style(style);
                    if !layout.is_empty() {
                        ov.set_ai_sub_layout(layout.into());
                    }
                    ov.set_ai_sub_force_style(force);
                }
            });
        }
        if let Ok(st) = ctx.core.player_translate_status(json!({})) {
            self.apply_ai_translate_status(&st);
        }
        if let Ok(cfg) = ctx.core.prefs_get_asr(json!({})) {
            let model = str_field(&cfg, "default_model");
            let backend = str_field(&cfg, "backend");
            let lang = str_field(&cfg, "language");
            let ov_weak = self.overlay.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_weak.upgrade() {
                    if !model.is_empty() {
                        ov.set_asr_model(model.into());
                    }
                    if !backend.is_empty() {
                        ov.set_asr_backend(backend.into());
                    }
                    if !lang.is_empty() {
                        ov.set_asr_language(lang.into());
                    }
                }
            });
        }
        if let Ok(st) = ctx.core.player_asr_translate_status(json!({})) {
            self.apply_asr_status(&st);
        }
    }

    pub fn apply_asr_status(&self, st: &Value) {
        let state = str_field(st, "state");
        let msg = str_field(st, "message");
        let model = str_field(st, "model");
        let backend = str_field(st, "backend");
        let lang = str_field(st, "language");
        let has_text_subs = st.get("has_text_subs").and_then(Value::as_bool).unwrap_or(true);
        let can_export = st.get("can_export").and_then(Value::as_bool).unwrap_or(false);
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                if !state.is_empty() {
                    ov.set_asr_state(state.into());
                }
                ov.set_asr_message(msg.into());
                if !model.is_empty() {
                    ov.set_asr_model(model.into());
                }
                if !backend.is_empty() {
                    ov.set_asr_backend(backend.into());
                }
                if !lang.is_empty() {
                    ov.set_asr_language(lang.into());
                }
                ov.set_asr_has_text_subs(has_text_subs);
                if can_export {
                    ov.set_ai_sub_can_export(true);
                }
            }
        });
    }

}
