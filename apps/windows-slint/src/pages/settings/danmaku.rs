use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};

use crate::pages::{AppCtx, str_field};
use crate::win_chrome;

// ── 4. 弹幕(开关 / 9 项样式 / 源管理 / 屏蔽词 / 缓存) ──────────────────
pub fn set_danmaku_enabled(ctx: &AppCtx, enabled: bool) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_danmaku_enabled(enabled);
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Err(e) = ctx
            .core
            .player_set_danmaku_enabled(json!({ "enabled": enabled }))
        {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn update_danmaku_num(ctx: &AppCtx, key: String, val: f32) {
    // 支持 SliderNumberRow 手动数字输入回传（"<field>_text:<raw>"）
    if let Some((prefix, raw)) = key.split_once("_text:") {
        let trimmed = raw.trim().trim_end_matches(['%', '×', 'x', 'X', '行']).trim();
        match prefix {
            "opacity" => match trimmed.parse::<f32>() {
                Ok(n) => {
                    let clamped = n.clamp(10.0, 100.0);
                    update_danmaku_num(ctx, "opacity".into(), clamped / 100.0);
                }
                Err(_) => ctx.toast("请输入 10~100 之间的数字", true),
            },
            "area" => match trimmed.parse::<f32>() {
                Ok(n) => {
                    let clamped = n.clamp(10.0, 100.0);
                    update_danmaku_num(ctx, "area".into(), clamped / 100.0);
                }
                Err(_) => ctx.toast("请输入 10~100 之间的数字", true),
            },
            "scale" => match trimmed.parse::<f32>() {
                Ok(n) => {
                    let clamped = n.clamp(0.1, 4.0);
                    update_danmaku_num(ctx, "scale".into(), clamped);
                }
                Err(_) => ctx.toast("请输入 0.1~4.0 之间的倍率", true),
            },
            "speed" => match trimmed.parse::<f32>() {
                Ok(n) => {
                    let clamped = n.clamp(0.1, 4.0);
                    update_danmaku_num(ctx, "speed".into(), clamped);
                }
                Err(_) => ctx.toast("请输入 0.1~4.0 之间的速度倍率", true),
            },
            "top_lines" => match trimmed.parse::<i32>() {
                Ok(n) => update_danmaku_int(ctx, "top_lines".into(), n.clamp(0, 999)),
                Err(_) => ctx.toast("请输入 0~999 之间的整数行数", true),
            },
            "bottom_lines" => match trimmed.parse::<i32>() {
                Ok(n) => update_danmaku_int(ctx, "bottom_lines".into(), n.clamp(0, 999)),
                Err(_) => ctx.toast("请输入 0~999 之间的整数行数", true),
            },
            _ => {}
        }
        return;
    }

    let ui_weak = ctx.ui.clone();
    let k_ui = key.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            match k_ui.as_str() {
                "opacity" => ui.set_pref_danmaku_opacity((val * 100.0).clamp(10.0, 100.0)),
                "area" => ui.set_pref_danmaku_area(val.clamp(0.1, 1.0)),
                "scale" => ui.set_pref_danmaku_scale(val.clamp(0.1, 4.0)),
                "speed" => ui.set_pref_danmaku_speed(val.clamp(0.1, 4.0)),
                _ => {}
            }
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut obj = serde_json::Map::new();
        obj.insert(key, json!(val));
        if let Err(e) = ctx.core.player_set_danmaku_style(Value::Object(obj)) {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn update_danmaku_int(ctx: &AppCtx, key: String, val: i32) {
    let clamped = val.clamp(0, 999);
    let ui_weak = ctx.ui.clone();
    let k_ui = key.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            match k_ui.as_str() {
                "top_lines" => ui.set_pref_danmaku_top_lines(clamped),
                "bottom_lines" => ui.set_pref_danmaku_bottom_lines(clamped),
                _ => {}
            }
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut obj = serde_json::Map::new();
        obj.insert(key, json!(clamped));
        if let Err(e) = ctx.core.player_set_danmaku_style(Value::Object(obj)) {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn update_danmaku_bool(ctx: &AppCtx, key: String, val: bool) {
    let ui_weak = ctx.ui.clone();
    let k_ui = key.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            match k_ui.as_str() {
                "merge" => ui.set_pref_danmaku_merge(val),
                "bold" => ui.set_pref_danmaku_bold(val),
                "heatmap" => ui.set_pref_danmaku_heatmap(val),
                _ => {}
            }
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut obj = serde_json::Map::new();
        obj.insert(key, json!(val));
        if let Err(e) = ctx.core.player_set_danmaku_style(Value::Object(obj)) {
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn add_danmaku_source(ctx: &AppCtx, name: String, url: String) {
    let u = url.trim().to_string();
    if u.is_empty() {
        ctx.toast("请输入弹幕源 API 地址", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut list = ctx
            .core
            .danmaku_get_danmaku_config(json!({}))
            .ok()
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default();
        let n = if name.trim().is_empty() {
            format!("自建弹幕源 {}", list.len() + 1)
        } else {
            name.trim().to_string()
        };
        list.push(json!({
            "id": format!("custom-{}", list.len() + 1),
            "name": n,
            "api_url": u,
            "official": false,
        }));
        match ctx
            .core
            .danmaku_set_danmaku_config(json!({ "sources": list }))
        {
            Ok(_) => {
                ctx.toast("已添加弹幕源", false);
                super::load(&ctx, &ctx.app_version);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn remove_danmaku_source(ctx: &AppCtx, id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let list: Vec<Value> = ctx
            .core
            .danmaku_get_danmaku_config(json!({}))
            .ok()
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default()
            .into_iter()
            .filter(|s| str_field(s, "id") != id)
            .collect();
        match ctx
            .core
            .danmaku_set_danmaku_config(json!({ "sources": list }))
        {
            Ok(_) => {
                ctx.toast("已移除弹幕源", false);
                super::load(&ctx, &ctx.app_version);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn save_danmaku_blockwords(ctx: &AppCtx, raw: String) {
    let words: Vec<String> = raw
        .split([',', '，', '\n'])
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect();
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .danmaku_set_blockwords(json!({ "words": words }))
    {
        Ok(_) => ctx.toast("弹幕屏蔽词已生效", false),
        Err(e) => ctx.toast(e.advice(), true),
    });
}

/// 导入弹弹Play 导出的 XML 屏蔽列表（合并去重并持久化）
pub fn import_danmaku_blocklist(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(path) = win_chrome::pick_file("选择弹弹Play 屏蔽词 XML 文件", "XML 文件", "*.xml") else {
            return;
        };
        let xml = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                ctx.toast(format!("读取屏蔽词文件失败：{e}"), true);
                return;
            }
        };
        match ctx.core.danmaku_import_blocklist(json!({ "xml": xml })) {
            Ok(res) => {
                let added_w = res
                    .get("text_words")
                    .and_then(Value::as_array)
                    .map(|a| a.len())
                    .unwrap_or(0);
                let added_u = res
                    .get("user_ids")
                    .and_then(Value::as_array)
                    .map(|a| a.len())
                    .unwrap_or(0);
                let total_w = res.get("total_words").and_then(Value::as_u64).unwrap_or(0);
                ctx.toast(
                    format!("导入成功：解析 {added_w} 个屏蔽词、{added_u} 个用户（现共 {total_w} 条）"),
                    false,
                );
                super::load(&ctx, &ctx.app_version);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn clear_danmaku_cache(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.danmaku_cache_clear(json!({})) {
        Ok(_) => {
            ctx.toast("弹幕缓存已清空", false);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_danmaku_cache_size("0 KB".into());
                }
            });
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}
