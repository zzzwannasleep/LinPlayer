use std::rc::Rc;
use std::sync::{LazyLock, Mutex};
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::LocalFileEntry;
use crate::pages::{AppCtx, home, library, poster_wall, str_field};

use super::rematch::load_unmatched_page;
use super::{LAST_SEEN_MATCHED, SOURCE_DIR_STACK, format_bytes};

static LAST_LIVE_REFRESH: LazyLock<Mutex<Option<std::time::Instant>>> =
    LazyLock::new(|| Mutex::new(None));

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
            if dv == "folder" {
                "folder".to_string()
            } else {
                "library".to_string()
            }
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
    } else if sess.is_scrapable() {
        poster_wall::refresh_live(ctx);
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

pub fn refresh_current_source_dir(ctx: &AppCtx) {
    let cur_id = SOURCE_DIR_STACK
        .lock()
        .ok()
        .and_then(|st| st.last().map(|(id, _)| id.clone()))
        .unwrap_or_default();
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
    std::thread::spawn(move || match ctx.core.source_list_dir(json!({ "dir_id": cur_id })) {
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

pub fn start_scan(ctx: &AppCtx, full: bool) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let sid = sess.canonical_server().to_string();
    if let Ok(mut m) = LAST_SEEN_MATCHED.lock() {
        *m = -1;
    }
    // 先置为 scanning 再触发后端，避免快速扫描先发 scanFinished 后被此处的 set_scan_active(true) 覆盖残留进度条
    let ui_pre = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_pre.upgrade() {
            ui.set_scan_active(true);
            ui.set_scan_phase_text("准备中".into());
            ui.set_scan_scanned(0);
            ui.set_scan_total(0);
            ui.set_scan_matched(0);
            ui.set_scan_progress_frac(0.0);
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.localmedia_scan(json!({
        "server_id": sid,
        "full": full,
    })) {
        Ok(v) => {
            let started = v.get("started").and_then(Value::as_bool).unwrap_or(false);
            if started {
                ctx.toast("已开始扫描与刮削", false);
            } else {
                ctx.toast("当前源已在扫描中", false);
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
    let matched = data
        .get("matched")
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
            ui.set_scan_matched(matched);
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
    let idx_updated = data
        .get("index_updated")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let matched = data
        .get("matched")
        .and_then(Value::as_i64)
        .unwrap_or(0) as i32;
    let matched_grew = LAST_SEEN_MATCHED
        .lock()
        .ok()
        .map(|mut prev| {
            if matched > *prev && matched > 0 {
                *prev = matched;
                true
            } else {
                false
            }
        })
        .unwrap_or(false);
    if !idx_updated && !matched_grew {
        return;
    }
    let should_refresh = LAST_LIVE_REFRESH
        .lock()
        .ok()
        .map(|mut last| {
            let now = std::time::Instant::now();
            if last
                .map(|t| now.duration_since(t) >= Duration::from_millis(1000))
                .unwrap_or(true)
            {
                *last = Some(now);
                true
            } else {
                false
            }
        })
        .unwrap_or(false);
    if !should_refresh {
        return;
    }

    ctx.invalidate_home_views_cache();
    if ctx
        .current_session()
        .map(|s| s.is_scrapable())
        .unwrap_or(false)
    {
        poster_wall::refresh_live(ctx);
        let on_unmatched = ctx
            .ui
            .upgrade()
            .map(|u| u.get_current_route().as_str() == "unmatched")
            .unwrap_or(false);
        if on_unmatched {
            load_unmatched_page(ctx);
        }
        return;
    }
    library::load_views_only_force(ctx);

    let ui_weak = ctx.ui.clone();
    let c2 = ctx.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let vid = ui.get_library_active_view().to_string();
            let sort = ui.get_library_sort_by().to_string();
            let route = ui.get_current_route().to_string();
            if route == "library"
                && !vid.is_empty()
                && ui.get_library_view_mode().as_str() != "folder"
            {
                library::open_view(&c2, vid, sort);
            } else if route == "home" {
                home::load_force(&c2);
            }
        }
    });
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
    if ctx
        .current_session()
        .map(|s| s.is_scrapable())
        .unwrap_or(false)
    {
        poster_wall::refresh_live(ctx);
        load_unmatched_page(ctx);
    } else {
        library::load_views_only_force(ctx);
        home::load_force(ctx);
    }
}
