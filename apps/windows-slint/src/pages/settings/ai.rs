use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};

use crate::pages::{AppCtx, localmedia, str_field};

use super::fmt_bytes;

pub fn refresh_ai_translate(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(v) = ctx.core.prefs_get_ai_translate(json!({})) else {
            return;
        };
        let provider = str_field(&v, "provider");
        let base_url = str_field(&v, "base_url");
        let api_key = str_field(&v, "api_key");
        let model = str_field(&v, "model");
        let target_lang = str_field(&v, "target_lang");
        let style_preset = v.get("style_preset").and_then(Value::as_i64).unwrap_or(1) as i32;
        let layout_order = str_field(&v, "layout_order");
        let force_style = v.get("force_style").and_then(Value::as_bool).unwrap_or(false);
        let bilingual_mode = str_field(&v, "bilingual_mode");
        let concurrency = v.get("concurrency").and_then(Value::as_i64).unwrap_or(3) as i32;
        let glossary = str_field(&v, "glossary");
        let custom_orig_font = str_field(&v, "custom_orig_font");
        let custom_trans_font = str_field(&v, "custom_trans_font");
        let custom_orig_size = v.get("custom_orig_size").and_then(Value::as_i64).unwrap_or(72) as i32;
        let custom_trans_size = v.get("custom_trans_size").and_then(Value::as_i64).unwrap_or(56) as i32;
        let custom_line_gap = v.get("custom_line_gap").and_then(Value::as_i64).unwrap_or(4) as i32;
        let custom_orig_color = {
            let s = str_field(&v, "custom_orig_color");
            if s.is_empty() { "#FFD54F".to_string() } else { s }
        };
        let custom_orig_outline = {
            let s = str_field(&v, "custom_orig_outline");
            if s.is_empty() { "#000000".to_string() } else { s }
        };
        let custom_trans_color = {
            let s = str_field(&v, "custom_trans_color");
            if s.is_empty() { "#FFFFFF".to_string() } else { s }
        };
        let custom_trans_outline = {
            let s = str_field(&v, "custom_trans_outline");
            if s.is_empty() { "#000000".to_string() } else { s }
        };

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_ai_provider(provider.into());
                ui.set_pref_ai_base_url(base_url.into());
                ui.set_pref_ai_api_key(api_key.into());
                ui.set_pref_ai_model(model.into());
                ui.set_pref_ai_target_lang(target_lang.into());
                ui.set_pref_ai_style_preset(style_preset);
                ui.set_pref_ai_layout_order(layout_order.into());
                ui.set_pref_ai_force_style(force_style);
                ui.set_pref_ai_bilingual_mode(bilingual_mode.into());
                ui.set_pref_ai_concurrency(concurrency);
                ui.set_pref_ai_glossary(glossary.into());
                ui.set_pref_ai_custom_orig_font(custom_orig_font.into());
                ui.set_pref_ai_custom_trans_font(custom_trans_font.into());
                ui.set_pref_ai_custom_orig_size(custom_orig_size);
                ui.set_pref_ai_custom_trans_size(custom_trans_size);
                ui.set_pref_ai_custom_line_gap(custom_line_gap);
                ui.set_pref_ai_custom_orig_color_val(parse_hex_color(
                    &custom_orig_color,
                    slint::Color::from_rgb_u8(255, 213, 79),
                ));
                ui.set_pref_ai_custom_orig_outline_val(parse_hex_color(
                    &custom_orig_outline,
                    slint::Color::from_rgb_u8(0, 0, 0),
                ));
                ui.set_pref_ai_custom_trans_color_val(parse_hex_color(
                    &custom_trans_color,
                    slint::Color::from_rgb_u8(255, 255, 255),
                ));
                ui.set_pref_ai_custom_trans_outline_val(parse_hex_color(
                    &custom_trans_outline,
                    slint::Color::from_rgb_u8(0, 0, 0),
                ));
                ui.set_pref_ai_custom_orig_color(custom_orig_color.into());
                ui.set_pref_ai_custom_orig_outline(custom_orig_outline.into());
                ui.set_pref_ai_custom_trans_color(custom_trans_color.into());
                ui.set_pref_ai_custom_trans_outline(custom_trans_outline.into());
            }
        });
    });
}

pub fn select_ai_provider(ctx: &AppCtx, provider: String) {
    let (def_url, def_model) = match provider.as_str() {
        "deepseek" => ("https://api.deepseek.com", "deepseek-chat"),
        "openai" => ("https://api.openai.com/v1", "gpt-4o-mini"),
        "siliconflow" => ("https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-7B-Instruct"),
        "ollama" => ("http://127.0.0.1:11434/v1", "qwen2.5:7b"),
        _ => ("", ""),
    };
    let ui_weak = ctx.ui.clone();
    let p_clone = provider.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_ai_provider(p_clone.into());
            if !def_url.is_empty() {
                ui.set_pref_ai_base_url(def_url.into());
            }
            if !def_model.is_empty() {
                ui.set_pref_ai_model(def_model.into());
            }
            ui.set_pref_ai_test_status("".into());
        }
    });
}

#[allow(clippy::too_many_arguments)]
pub fn save_ai_translate(
    ctx: &AppCtx,
    provider: String,
    base_url: String,
    api_key: String,
    model: String,
    target_lang: String,
    style_preset: i32,
    layout_order: String,
    force_style: bool,
    bilingual_mode: String,
    concurrency: i32,
    glossary: String,
) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_set_ai_translate(json!({
            "provider": provider,
            "base_url": base_url,
            "api_key": api_key,
            "model": model,
            "target_lang": target_lang,
            "style_preset": style_preset,
            "layout_order": layout_order,
            "force_style": force_style,
            "bilingual_mode": bilingual_mode,
            "concurrency": concurrency,
            "glossary": glossary,
        })) {
            Ok(_) => {
                ctx.toast("已保存 AI 字幕翻译设置", false);
                refresh_ai_translate(&ctx);
                refresh_asr(&ctx);
                localmedia::load_scraper_settings(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

fn parse_hex_color(raw: &str, fallback: slint::Color) -> slint::Color {
    let s = raw.trim().trim_start_matches('#');
    if s.len() != 6 {
        return fallback;
    }
    let Ok(r) = u8::from_str_radix(&s[0..2], 16) else { return fallback; };
    let Ok(g) = u8::from_str_radix(&s[2..4], 16) else { return fallback; };
    let Ok(b) = u8::from_str_radix(&s[4..6], 16) else { return fallback; };
    slint::Color::from_rgb_u8(r, g, b)
}

pub fn preview_ai_custom_colors(
    ctx: &AppCtx,
    orig_color: String,
    orig_outline: String,
    trans_color: String,
    trans_outline: String,
) {
    if let Some(ui) = ctx.ui.upgrade() {
        let cur_oc = ui.get_pref_ai_custom_orig_color_val();
        let cur_oo = ui.get_pref_ai_custom_orig_outline_val();
        let cur_tc = ui.get_pref_ai_custom_trans_color_val();
        let cur_to = ui.get_pref_ai_custom_trans_outline_val();
        ui.set_pref_ai_custom_orig_color_val(parse_hex_color(&orig_color, cur_oc));
        ui.set_pref_ai_custom_orig_outline_val(parse_hex_color(&orig_outline, cur_oo));
        ui.set_pref_ai_custom_trans_color_val(parse_hex_color(&trans_color, cur_tc));
        ui.set_pref_ai_custom_trans_outline_val(parse_hex_color(&trans_outline, cur_to));
    }
}

#[allow(clippy::too_many_arguments)]
pub fn save_ai_custom_style(
    ctx: &AppCtx,
    orig_font: String,
    trans_font: String,
    orig_size: i32,
    trans_size: i32,
    line_gap: i32,
    orig_color: String,
    orig_outline: String,
    trans_color: String,
    trans_outline: String,
) {
    let ui_weak = ctx.ui.clone();
    let oc = orig_color.clone();
    let oo = orig_outline.clone();
    let tc = trans_color.clone();
    let to = trans_outline.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_ai_style_preset(4);
            ui.set_pref_ai_custom_orig_color_val(parse_hex_color(
                &oc,
                slint::Color::from_rgb_u8(255, 213, 79),
            ));
            ui.set_pref_ai_custom_orig_outline_val(parse_hex_color(
                &oo,
                slint::Color::from_rgb_u8(0, 0, 0),
            ));
            ui.set_pref_ai_custom_trans_color_val(parse_hex_color(
                &tc,
                slint::Color::from_rgb_u8(255, 255, 255),
            ));
            ui.set_pref_ai_custom_trans_outline_val(parse_hex_color(
                &to,
                slint::Color::from_rgb_u8(0, 0, 0),
            ));
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_set_ai_translate(json!({
            "style_preset": 4,
            "custom_orig_font": orig_font,
            "custom_trans_font": trans_font,
            "custom_orig_size": orig_size,
            "custom_trans_size": trans_size,
            "custom_line_gap": line_gap,
            "custom_orig_color": orig_color,
            "custom_orig_outline": orig_outline,
            "custom_trans_color": trans_color,
            "custom_trans_outline": trans_outline,
        })) {
            Ok(_) => {
                ctx.toast("已保存自定义字幕样式", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn test_ai_translate(
    ctx: &AppCtx,
    provider: String,
    base_url: String,
    api_key: String,
    model: String,
) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_ai_testing(true);
            ui.set_pref_ai_test_status("正在测试接口连通性…".into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = ctx.core.prefs_test_ai_translate(json!({
            "provider": provider,
            "base_url": base_url,
            "api_key": api_key,
            "model": model,
        }));
        let msg = match res {
            Ok(v) => {
                let lat = v.get("latency_ms").and_then(Value::as_i64).unwrap_or(0);
                let mdl = str_field(&v, "model");
                let reply = str_field(&v, "reply");
                ctx.toast(format!("AI 接口连接成功（{} ms）", lat), false);
                format!("连接成功 · 模型：{} · 延迟 {} ms · 试译：「{}」", mdl, lat, reply)
            }
            Err(e) => {
                let err_txt = e.advice();
                ctx.toast(err_txt.clone(), true);
                format!("连接失败：{}", err_txt)
            }
        };
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_ai_testing(false);
                ui.set_pref_ai_test_status(msg.into());
            }
        });
    });
}

fn apply_asr_snapshot_to_ui(ctx: &AppCtx, v: &Value) {
    let enabled = v.get("enabled").and_then(Value::as_bool).unwrap_or(true);
    let default_model = str_field(v, "default_model");
    let backend = str_field(v, "backend");
    let language = str_field(v, "language");
    let auto_translate = v.get("auto_translate").and_then(Value::as_bool).unwrap_or(true);
    let mirror_base = str_field(v, "mirror_base");

    let mut sv_dl = false;
    let mut ko_dl = false;
    let mut tb_dl = false;
    if let Some(models) = v.get("models").and_then(Value::as_array) {
        for m in models {
            let key = str_field(m, "key");
            let dl = m.get("downloaded").and_then(Value::as_bool).unwrap_or(false);
            match key.as_str() {
                "sensevoice-small" => sv_dl = dl,
                "kotoba-whisper" => ko_dl = dl,
                "whisper-turbo" => tb_dl = dl,
                _ => {}
            }
        }
    }

    let eng = v.get("engine").unwrap_or(&Value::Null);
    let cpu_ready = eng.get("cpu_ready").and_then(Value::as_bool).unwrap_or(false);
    let gpu_ready = eng.get("gpu_ready").and_then(Value::as_bool).unwrap_or(false);
    let ffmpeg_ready = eng.get("ffmpeg_ready").and_then(Value::as_bool).unwrap_or(false);

    let hw = v.get("hardware").unwrap_or(&Value::Null);
    let has_vulkan = hw.get("has_vulkan").and_then(Value::as_bool).unwrap_or(false);
    let has_cuda = hw.get("has_cuda").and_then(Value::as_bool).unwrap_or(false);
    let gpu_render_active = hw.get("gpu_render_active").and_then(Value::as_bool).unwrap_or(false);
    let hw_reason = str_field(hw, "reason");
    let recommended_mode = str_field(hw, "recommended_mode");

    let mut legacy_count = 0i32;
    let mut legacy_bytes = 0u64;
    if let Some(arr) = v.get("legacy_models").and_then(Value::as_array) {
        legacy_count = arr.len() as i32;
        for item in arr {
            legacy_bytes += item.get("size").and_then(Value::as_u64).unwrap_or(0);
        }
    }
    let legacy_size = fmt_bytes(legacy_bytes);

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_asr_enabled(enabled);
            if !default_model.is_empty() {
                ui.set_pref_asr_default_model(default_model.into());
            }
            if !backend.is_empty() {
                ui.set_pref_asr_backend(backend.into());
            }
            if !language.is_empty() {
                ui.set_pref_asr_language(language.into());
            }
            ui.set_pref_asr_auto_translate(auto_translate);
            ui.set_pref_asr_mirror_base(mirror_base.into());
            ui.set_pref_asr_model_sensevoice_dl(sv_dl);
            ui.set_pref_asr_model_kotoba_dl(ko_dl);
            ui.set_pref_asr_model_turbo_dl(tb_dl);
            ui.set_pref_asr_cpu_ready(cpu_ready);
            ui.set_pref_asr_gpu_ready(gpu_ready);
            ui.set_pref_asr_ffmpeg_ready(ffmpeg_ready);
            ui.set_pref_asr_has_vulkan(has_vulkan);
            ui.set_pref_asr_has_cuda(has_cuda);
            ui.set_pref_asr_gpu_render_active(gpu_render_active);
            ui.set_pref_asr_hw_reason(hw_reason.into());
            if !recommended_mode.is_empty() {
                ui.set_pref_asr_recommended_mode(recommended_mode.into());
            }
            ui.set_pref_asr_legacy_count(legacy_count);
            ui.set_pref_asr_legacy_size(legacy_size.into());
        }
    });
}

pub fn refresh_asr(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Ok(v) = ctx.core.prefs_get_asr(json!({})) {
            apply_asr_snapshot_to_ui(&ctx, &v);
        }
    });
}

pub fn save_asr_prefs(
    ctx: &AppCtx,
    enabled: bool,
    default_model: String,
    backend: String,
    language: String,
    auto_translate: bool,
    mirror_base: String,
) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_set_asr(json!({
            "enabled": enabled,
            "default_model": default_model,
            "backend": backend,
            "language": language,
            "auto_translate": auto_translate,
            "mirror_base": mirror_base,
        })) {
            Ok(v) => {
                apply_asr_snapshot_to_ui(&ctx, &v);
                ctx.toast("已保存 AI 听译设置", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn download_asr_engine(ctx: &AppCtx, mode: String) {
    let ui_weak = ctx.ui.clone();
    let mode_label = match mode.as_str() {
        "cpu" => "CPU 引擎",
        "gpu" => "GPU 引擎",
        _ => "CPU + GPU 双引擎",
    };
    let start_msg = format!("正在准备下载 {}…", mode_label);
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_asr_downloading(true);
            ui.set_pref_asr_download_percent(0);
            ui.set_pref_asr_download_status(start_msg.into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = ctx.core.prefs_download_asr_engine(json!({ "mode": mode }));
        let (ok_msg, is_err) = match res {
            Ok(v) => {
                apply_asr_snapshot_to_ui(&ctx, &v);
                ctx.toast(format!("{} 安装完成", mode_label), false);
                (format!("{} 已就绪", mode_label), false)
            }
            Err(e) => {
                let err = e.advice();
                ctx.toast(err.clone(), true);
                (format!("下载失败：{}", err), true)
            }
        };
        let _ = is_err;
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_asr_downloading(false);
                ui.set_pref_asr_download_status(ok_msg.into());
            }
        });
    });
}

pub fn download_asr_model(ctx: &AppCtx, model: String, mirror_base: String) {
    let ui_weak = ctx.ui.clone();
    let start_msg = format!("正在下载模型 {}…", model);
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_asr_downloading(true);
            ui.set_pref_asr_download_percent(0);
            ui.set_pref_asr_download_status(start_msg.into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = ctx.core.prefs_download_asr_model(json!({
            "model": model,
            "mirror_base": mirror_base,
        }));
        let msg = match res {
            Ok(v) => {
                apply_asr_snapshot_to_ui(&ctx, &v);
                ctx.toast("模型下载完成", false);
                "模型已下载就绪".to_string()
            }
            Err(e) => {
                let err = e.advice();
                ctx.toast(err.clone(), true);
                format!("模型下载失败：{}", err)
            }
        };
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_asr_downloading(false);
                ui.set_pref_asr_download_status(msg.into());
            }
        });
    });
}

pub fn delete_asr_model(ctx: &AppCtx, model: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_delete_asr_model(json!({ "model": model })) {
            Ok(v) => {
                apply_asr_snapshot_to_ui(&ctx, &v);
                ctx.toast("已删除听写模型", false);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn purge_legacy_asr_models(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.prefs_purge_legacy_whisper_models(json!({})) {
            Ok(v) => {
                if let Some(st) = v.get("settings") {
                    apply_asr_snapshot_to_ui(&ctx, st);
                }
                let removed = v.get("removed").and_then(Value::as_u64).unwrap_or(0);
                let freed = v.get("freed_bytes").and_then(Value::as_u64).unwrap_or(0);
                ctx.toast(
                    format!("已清理 {} 个旧模型，释放 {}", removed, fmt_bytes(freed)),
                    false,
                );
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn handle_asr_download_progress(ctx: &AppCtx, data: &Value) {
    let stage = str_field(data, "stage");
    let pct = data.get("percent").and_then(Value::as_i64).unwrap_or(0) as i32;
    let done = data.get("done").and_then(Value::as_u64).unwrap_or(0);
    let total = data.get("total").and_then(Value::as_u64).unwrap_or(0);
    let msg = if total > 0 {
        format!("{} · {}%（{} / {}）", stage, pct, fmt_bytes(done), fmt_bytes(total))
    } else {
        format!("{} · {}", stage, fmt_bytes(done))
    };
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_asr_downloading(true);
            ui.set_pref_asr_download_percent(pct.clamp(0, 100));
            ui.set_pref_asr_download_status(msg.into());
        }
    });
}
