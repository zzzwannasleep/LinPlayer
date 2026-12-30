use std::rc::Rc;
use std::sync::Arc;
use std::sync::atomic::Ordering;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::pages::{AppCtx, str_field};
use crate::player::DanmakuLayout;
use crate::{DanmakuEpisodeHit, DanmakuSearchHit, PlayerOverlayWindow, win_chrome};

use super::PlayerController;

impl PlayerController {
    pub(super) fn wire_danmaku_callbacks(
        self: &Arc<Self>,
        ctx: &AppCtx,
        overlay: &PlayerOverlayWindow,
    ) {
        let ctrl = self;
        // 弹幕开关 / 排版显示同步 / 搜索 / 选集加载 / 本地弹幕
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_toggle_danmaku(move || {
                let next = {
                    let mut g = ctrl_c.danmaku_on.lock().unwrap_or_else(|e| e.into_inner());
                    *g = !*g;
                    *g
                };
                ctrl_c.danmaku_rev.fetch_add(1, Ordering::AcqRel);
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_danmaku_enabled(next);
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    ui.set_pref_danmaku_enabled(next);
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let _ = c.core.player_set_danmaku_enabled(json!({ "enabled": next }));
                    if next {
                        let empty = ctrl_bg
                            .danmaku
                            .read()
                            .map(|l| l.items.is_empty())
                            .unwrap_or(true);
                        if empty {
                            ctrl_bg.auto_load_danmaku_from_active(&c, true);
                        }
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_danmaku_float(move |key, val| {
                let k = key.to_string();
                let clamped = match k.as_str() {
                    "opacity" | "area" => val.clamp(0.1, 1.0),
                    "scale" | "speed" => val.clamp(0.2, 4.0),
                    _ => val,
                };
                if k == "area" {
                    ctrl_c.clock.lock().unwrap_or_else(|e| e.into_inner()).danmaku_area =
                        clamped as f64;
                    ctrl_c.danmaku_rev.fetch_add(1, Ordering::AcqRel);
                }
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    match k.as_str() {
                        "opacity" => ov.set_danmaku_opacity(clamped),
                        "area" => ov.set_danmaku_area(clamped),
                        "scale" => {
                            ov.set_danmaku_scale(clamped);
                            ov.set_danmaku_font_ratio(
                                ((40.0 * clamped as f64) / 1080.0).clamp(0.01, 0.25) as f32,
                            );
                        }
                        "speed" => ov.set_danmaku_speed(clamped),
                        _ => {}
                    }
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    match k.as_str() {
                        "opacity" => ui.set_pref_danmaku_opacity((clamped * 100.0).round()),
                        "area" => ui.set_pref_danmaku_area(clamped),
                        "scale" => ui.set_pref_danmaku_scale(clamped),
                        "speed" => ui.set_pref_danmaku_speed(clamped),
                        _ => {}
                    }
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let mut obj = serde_json::Map::new();
                    obj.insert(k, json!(clamped));
                    let _ = c.core.player_set_danmaku_style(Value::Object(obj));
                    ctrl_bg.relayout_danmaku(&c);
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_danmaku_int(move |key, val| {
                let k = key.to_string();
                let clamped = val.clamp(0, 999);
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    match k.as_str() {
                        "top_lines" => ov.set_danmaku_top_lines(clamped),
                        "bottom_lines" => ov.set_danmaku_bottom_lines(clamped),
                        _ => {}
                    }
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    match k.as_str() {
                        "top_lines" => ui.set_pref_danmaku_top_lines(clamped),
                        "bottom_lines" => ui.set_pref_danmaku_bottom_lines(clamped),
                        _ => {}
                    }
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let mut obj = serde_json::Map::new();
                    obj.insert(k, json!(clamped));
                    let _ = c.core.player_set_danmaku_style(Value::Object(obj));
                    ctrl_bg.relayout_danmaku(&c);
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_danmaku_bool(move |key, val| {
                let k = key.to_string();
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    match k.as_str() {
                        "merge" => ov.set_danmaku_merge(val),
                        "bold" => ov.set_danmaku_bold(val),
                        "heatmap" => ov.set_danmaku_heatmap(val),
                        _ => {}
                    }
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    match k.as_str() {
                        "merge" => ui.set_pref_danmaku_merge(val),
                        "bold" => ui.set_pref_danmaku_bold(val),
                        "heatmap" => ui.set_pref_danmaku_heatmap(val),
                        _ => {}
                    }
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let mut obj = serde_json::Map::new();
                    obj.insert(k, json!(val));
                    let _ = c.core.player_set_danmaku_style(Value::Object(obj));
                    ctrl_bg.relayout_danmaku(&c);
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_search_danmaku(move |kw| {
                let q = kw.trim().to_string();
                if q.is_empty() {
                    return;
                }
                let c = ctx.clone();
                let ov_w = ov_weak.clone();
                std::thread::spawn(move || match c.core.danmaku_search(json!({ "keyword": q })) {
                    Ok(v) => {
                        let mut hits = Vec::new();
                        let mut errs = Vec::new();
                        if let Some(groups) = v.as_array() {
                            for grp in groups {
                                let sid = str_field(grp, "source_id");
                                let sname = str_field(grp, "source_name");
                                if let Some(err) = grp
                                    .get("error")
                                    .and_then(Value::as_str)
                                    .map(str::trim)
                                    .filter(|s| !s.is_empty())
                                {
                                    errs.push(format!("{sname}: {err}"));
                                }
                                if let Some(animes) = grp.get("animes").and_then(Value::as_array) {
                                    for a in animes.iter().take(8) {
                                        hits.push(DanmakuSearchHit {
                                            source_id: SharedString::from(sid.as_str()),
                                            anime_id: SharedString::from(str_field(a, "anime_id")),
                                            title: SharedString::from(str_field(a, "anime_title")),
                                            source_name: SharedString::from(sname.as_str()),
                                        });
                                    }
                                }
                            }
                        }
                        if hits.is_empty() {
                            if !errs.is_empty() {
                                c.toast(errs.join("；"), true);
                            } else {
                                c.toast("未找到匹配作品，可尝试简化关键词", false);
                            }
                        }
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ov) = ov_w.upgrade() {
                                ov.set_dm_search_hits(ModelRc::from(Rc::new(VecModel::from(hits))));
                                ov.set_dm_episode_hits(ModelRc::from(Rc::new(
                                    VecModel::<DanmakuEpisodeHit>::default(),
                                )));
                            }
                        });
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_select_danmaku_anime(move |sid, aid, title| {
                let c = ctx.clone();
                let ov_w = ov_weak.clone();
                let (sid_s, aid_s, t_s) = (sid.to_string(), aid.to_string(), title.to_string());
                std::thread::spawn(move || match c.core.danmaku_episodes(json!({
                    "source_id": sid_s,
                    "anime_id": aid_s,
                    "anime_title": t_s,
                })) {
                    Ok(v) => {
                        let mut eps = Vec::new();
                        if let Some(arr) = v.as_array() {
                            for ep in arr.iter().take(40) {
                                eps.push(DanmakuEpisodeHit {
                                    episode_id: SharedString::from(str_field(ep, "episode_id")),
                                    source_id: SharedString::from(sid_s.as_str()),
                                    title: SharedString::from(str_field(ep, "episode_title")),
                                });
                            }
                        }
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ov) = ov_w.upgrade() {
                                ov.set_dm_episode_hits(ModelRc::from(Rc::new(VecModel::from(eps))));
                            }
                        });
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_load_danmaku_episode(move |sid, eid| {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                let (sid_s, eid_s) = (sid.to_string(), eid.to_string());
                std::thread::spawn(move || match c.core.danmaku_load(json!({
                    "episode_id": eid_s,
                    "source_id": sid_s,
                })) {
                    Ok(items) => {
                        ctrl_bg.apply_danmaku_items(&c, items);
                        c.toast("已载入所选弹幕", false);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_load_local_danmaku(move || {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let Some(path) = win_chrome::pick_file("加载本地弹幕文件", "弹幕文件", "*.xml;*.ass") else {
                        return;
                    };
                    match c.core.danmaku_load_local(json!({ "path": path })) {
                        Ok(items) => {
                            ctrl_bg.apply_danmaku_items(&c, items);
                            c.toast("已载入本地弹幕文件", false);
                        }
                        Err(e) => c.toast(e.advice(), true),
                    }
                });
            });
        }

    }

    pub(super) fn relayout_danmaku(&self, ctx: &AppCtx) {
        if let Ok(layout_json) = ctx.core.player_danmaku_layout(json!({})) {
            if let Some(parsed) = DanmakuLayout::from_json(&layout_json) {
                let font_ratio = parsed.font_ratio();
                let bold = parsed.bold;
                let opacity = parsed.opacity.clamp(0.1, 1.0) as f32;
                *self.danmaku.write().unwrap_or_else(|e| e.into_inner()) = parsed;
                self.danmaku_rev.fetch_add(1, Ordering::AcqRel);
                let ov_weak = self.overlay.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ov) = ov_weak.upgrade() {
                        ov.set_danmaku_font_ratio(font_ratio);
                        ov.set_danmaku_bold(bold);
                        ov.set_danmaku_opacity(opacity);
                    }
                });
            }
        }
    }

    pub(super) fn auto_load_danmaku_from_active(&self, ctx: &AppCtx, loud: bool) {
        let act = self
            .active_item
            .read()
            .map(|g| g.clone())
            .unwrap_or_default();
        let title = if !act.title.trim().is_empty() {
            act.title.trim().to_string()
        } else {
            act.file_name.trim().to_string()
        };
        if title.is_empty() {
            if loud {
                ctx.toast("缺少片名，请在弹幕面板手动搜索", false);
            }
            return;
        }
        let mut input = json!({ "title": title });
        if !act.aliases.is_empty() {
            input["alt_titles"] = json!(act.aliases);
        }
        if !act.file_name.is_empty() {
            input["file_name"] = json!(act.file_name);
        }
        if act.season > 0 {
            input["season_no"] = json!(act.season);
        }
        if act.episode > 0 {
            input["episode_no"] = json!(act.episode);
        }
        if !act.genres.is_empty() {
            input["genres"] = json!(act.genres);
        }
        if let Some(bgm) = act.bgm_id.filter(|n| *n > 0) {
            input["bgm_id"] = json!(bgm);
        }
        match ctx.core.danmaku_auto_load(json!({ "input": input })) {
            Ok(items) => {
                let count = items.as_array().map(|a| a.len()).unwrap_or(0);
                self.apply_danmaku_items(ctx, items);
                if loud {
                    if count > 0 {
                        ctx.toast(format!("已自动载入 {count} 条弹幕"), false);
                    } else {
                        ctx.toast("未自动匹配到弹幕，可在右侧面板手动搜索", false);
                    }
                }
            }
            Err(e) => {
                if loud {
                    ctx.toast(e.advice(), true);
                }
            }
        }
    }

    pub(super) fn apply_danmaku_items(&self, ctx: &AppCtx, items: Value) {
        let count = items.as_array().map(|a| a.len()).unwrap_or(0);
        let _ = ctx.core.player_danmaku_set(json!({ "items": items }));
        self.relayout_danmaku(ctx);
        let ov_weak = self.overlay.clone();
        let msg = if count > 0 {
            format!("当前已载入 {count} 条弹幕")
        } else {
            String::new()
        };
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_danmaku_count_text(msg.into());
            }
        });
    }

}
