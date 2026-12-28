use std::rc::Rc;
use std::sync::{LazyLock, Mutex};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::pages::{AppCtx, detail, home, library, poster_wall, str_field};
use crate::{TmdbCandidateRow, UnmatchedFileRow};

use super::{LAST_SEEN_MATCHED, format_bytes};

#[derive(Clone, Default)]
struct RematchTarget {
    server_id: String,
    target_id: String,
    file_ids: Vec<String>,
}

static REMATCH_TARGET: LazyLock<Mutex<RematchTarget>> =
    LazyLock::new(|| Mutex::new(RematchTarget::default()));

// ── 独立未识别管理页 & AI 一键识别 & TMDB 重新匹配弹窗 ──────────────────────

/// 加载独立「未识别文件」管理页数据（不打开旧弹窗）。
pub fn load_unmatched_page(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let sid = sess.canonical_server().to_string();
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_unmatched_loading(true);
        }
    });
    std::thread::spawn(move || match ctx.core.localmedia_unmatched(json!({
        "server_id": sid,
        "start": 0,
        "limit": 500,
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
                    ui.set_unmatched_loading(false);
                }
            });
        }
        Err(e) => {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_unmatched_loading(false);
                }
            });
            ctx.toast(e.advice(), true);
        }
    });
}

/// AI 一键识别全部未识别文件（调用后端 `localmedia.aiRecognizeUnmatched`）。
pub fn ai_recognize_unmatched(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let sid = sess.canonical_server().to_string();
    if let Ok(mut m) = LAST_SEEN_MATCHED.lock() {
        *m = -1;
    }
    let ui_pre = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_pre.upgrade() {
            ui.set_scan_active(true);
            ui.set_scan_phase_text("AI 语义识别".into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx
            .core
            .call("localmedia.aiRecognizeUnmatched", json!({ "server_id": sid }))
        {
            Ok(v) => {
                let started = v.get("started").and_then(Value::as_bool).unwrap_or(true);
                if started {
                    ctx.toast("已开始 AI 批量识别未识别文件", false);
                } else {
                    let ui_weak = ctx.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_weak.upgrade() {
                            ui.set_scan_active(false);
                        }
                    });
                    let msg = str_field(&v, "message");
                    ctx.toast(
                        if msg.is_empty() {
                            "没有可识别的未匹配文件或当前正在扫描中".to_string()
                        } else {
                            msg
                        },
                        false,
                    );
                }
            }
            Err(e) => {
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_scan_active(false);
                    }
                });
                ctx.toast(e.advice(), true);
            }
        }
    });
}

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
                if !new_id.is_empty() {
                    ctx.invalidate_detail_cache(&target.server_id, &new_id);
                }
                let ui_weak = ctx.ui.clone();
                let (reopen_unmatched, in_detail, in_unmatched_page) = ui_weak
                    .upgrade()
                    .map(|u| {
                        let r = u.get_current_route().to_string();
                        (u.get_unmatched_modal_open(), r == "detail", r == "unmatched")
                    })
                    .unwrap_or((false, false, false));
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_rematch_modal_open(false);
                    }
                });
                if reopen_unmatched {
                    open_unmatched_panel(&ctx);
                }
                if in_unmatched_page {
                    load_unmatched_page(&ctx);
                }
                if ctx
                    .current_session()
                    .map(|s| s.is_scrapable())
                    .unwrap_or(false)
                {
                    poster_wall::refresh_live(&ctx);
                    if in_detail {
                        let refresh_id = if !new_id.is_empty() {
                            new_id
                        } else {
                            target.target_id
                        };
                        if !refresh_id.is_empty() {
                            detail::open(&ctx, refresh_id, "poster_wall");
                        }
                    }
                } else {
                    library::load_views_only_force(&ctx);
                    home::load_force(&ctx);
                    if in_detail && !new_id.is_empty() {
                        detail::open(&ctx, new_id, "library");
                    }
                }
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

// ── 设置页 — "刮削与 AI" ─────────────────────────────────────────────────────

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
    let threads = v
        .get("threads")
        .and_then(Value::as_i64)
        .unwrap_or(2)
        .clamp(2, 12) as i32;
    let ai_mode = {
        let m = str_field(v, "ai_mode");
        if m.is_empty() {
            "fallback".to_string()
        } else {
            m
        }
    };
    let ai_model = str_field(v, "ai_model_override");
    let rules_url = str_field(v, "rules_url");
    let rules_ver = str_field(v, "rules_version");
    let rules_ts = v
        .get("rules_updated_at")
        .and_then(Value::as_i64)
        .unwrap_or(0);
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
