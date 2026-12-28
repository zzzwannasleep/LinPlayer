use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Model, ModelRc, SharedString, VecModel};

use crate::DownloadPickEpisodeData;
use crate::core::images;
use crate::pages::{AppCtx, downloads, home, str_field};

use super::load::go_back;
use super::models::DetailEpisodeMeta;

pub fn toggle_favorite(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let item_id = ui.get_detail_item_id().to_string();
    let next = !ui.get_detail_is_favorite();
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.emby_set_favorite(sess.to_args_with(json!({
        "item_id": item_id,
        "fav": next,
    }))) {
        Ok(_) => {
            ctx.invalidate_detail_cache(&sess.server, &item_id);
            ctx.invalidate_favorites_cache();
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_detail_is_favorite(next);
                }
            });
            ctx.toast(if next { "已添加到收藏" } else { "已取消收藏" }, false);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn toggle_played(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let item_id = ui.get_detail_item_id().to_string();
    let next = !ui.get_detail_is_played();
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.emby_set_played(sess.to_args_with(json!({
        "item_id": item_id,
        "played": next,
    }))) {
        Ok(_) => {
            ctx.invalidate_detail_cache(&sess.server, &item_id);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_detail_is_played(next);
                }
            });
            home::refresh_resume_only(&ctx);
            ctx.toast(if next { "已标为已看" } else { "已标为未看" }, false);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn enqueue_download(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let item_id = ui.get_detail_item_id().to_string();
    let title = ui.get_detail_title().to_string();
    let active_season = ui.get_detail_active_season().to_string();
    let item_type = ctx
        .detail_item_type
        .read()
        .map(|s| s.clone())
        .unwrap_or_default();
    let poster_url = images::emby_image_url(&sess.server, &item_id, "Primary");
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = if item_type == "Series" || item_type == "Season" {
            let parent_id = if !active_season.is_empty() {
                active_season
            } else {
                item_id.clone()
            };
            ctx.core
                .download_enqueue_season(sess.to_args_with(json!({
                    "parent_id": parent_id,
                    "poster_url": poster_url,
                })))
                .map(|r| {
                    let q = r.get("queued").and_then(Value::as_i64).unwrap_or(0);
                    let sk = r.get("skipped").and_then(Value::as_i64).unwrap_or(0);
                    if sk > 0 {
                        format!("整季已入队 {q} 集（跳过已在队列的 {sk} 集）")
                    } else {
                        format!("整季已入队 {q} 集")
                    }
                })
        } else {
            let payload = json!({
                "item_id": item_id,
                "type_": item_type,
                "title": title,
                "container": "mkv",
                "poster_url": poster_url,
            });
            ctx.core
                .download_enqueue(payload)
                .map(|_| "已加入离线下载队列".to_string())
        };
        match res {
            Ok(msg) => {
                ctx.toast(msg, false);
                downloads::refresh(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

/// 打开详情页「选择下载集数」弹窗，拉取已有下载状态并标出已下载/队列中分集。
pub fn open_download_picker(ctx: &AppCtx) {
    let metas = ctx
        .detail_season_episodes
        .read()
        .map(|g| g.clone())
        .unwrap_or_default();
    let ctx_bg = ctx.clone();
    std::thread::spawn(move || {
        let existing_list = ctx_bg.core.download_list(json!({})).unwrap_or(Value::Null);
        let mut status_by_item: std::collections::HashMap<String, String> =
            std::collections::HashMap::new();
        if let Some(arr) = existing_list.as_array() {
            for d in arr {
                let iid = str_field(d, "item_id");
                let st = str_field(d, "status");
                if !iid.is_empty() && st != "canceled" && st != "failed" {
                    status_by_item.insert(iid, st);
                }
            }
        }
        let rows: Vec<DownloadPickEpisodeData> = metas
            .into_iter()
            .map(|m| {
                let st = status_by_item.get(&m.id).cloned().unwrap_or_default();
                DownloadPickEpisodeData {
                    id: SharedString::from(m.id),
                    index_label: SharedString::from(m.index_label),
                    name: SharedString::from(m.name),
                    selected: false,
                    state: SharedString::from(st),
                }
            })
            .collect();
        let ui_weak = ctx_bg.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_detail_dl_episodes(ModelRc::from(Rc::new(VecModel::from(rows))));
                ui.set_detail_dl_selected_count(0);
                ui.set_detail_dl_modal_open(true);
            }
        });
    });
}

pub fn dl_toggle_episode(ctx: &AppCtx, ep_id: String) {
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let model = ui.get_detail_dl_episodes();
    let mut selected_cnt = 0i32;
    if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<DownloadPickEpisodeData>>() {
        for i in 0..vec_model.row_count() {
            if let Some(mut row) = vec_model.row_data(i) {
                if row.id.as_str() == ep_id && row.state.is_empty() {
                    row.selected = !row.selected;
                    vec_model.set_row_data(i, row.clone());
                }
                if row.selected && row.state.is_empty() {
                    selected_cnt += 1;
                }
            }
        }
    }
    ui.set_detail_dl_selected_count(selected_cnt);
}

pub fn dl_select_all(ctx: &AppCtx, select: bool) {
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let model = ui.get_detail_dl_episodes();
    let mut selected_cnt = 0i32;
    if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<DownloadPickEpisodeData>>() {
        for i in 0..vec_model.row_count() {
            if let Some(mut row) = vec_model.row_data(i) {
                if row.state.is_empty() {
                    if row.selected != select {
                        row.selected = select;
                        vec_model.set_row_data(i, row.clone());
                    }
                    if row.selected {
                        selected_cnt += 1;
                    }
                }
            }
        }
    }
    ui.set_detail_dl_selected_count(selected_cnt);
}

pub fn dl_confirm_selected(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let series_id = ui.get_detail_item_id().to_string();
    let series_name = ui.get_detail_title().to_string();
    let poster_url = images::emby_image_url(&sess.server, &series_id, "Primary");

    let mut picked_ids: Vec<String> = Vec::new();
    let model = ui.get_detail_dl_episodes();
    for i in 0..model.row_count() {
        if let Some(row) = model.row_data(i) {
            if row.selected && row.state.is_empty() {
                picked_ids.push(row.id.to_string());
            }
        }
    }
    if picked_ids.is_empty() {
        ctx.toast("请先勾选要下载的集数", false);
        return;
    }
    ui.set_detail_dl_modal_open(false);

    let metas = ctx
        .detail_season_episodes
        .read()
        .map(|g| g.clone())
        .unwrap_or_default();
    let meta_map: std::collections::HashMap<String, DetailEpisodeMeta> =
        metas.into_iter().map(|m| (m.id.clone(), m)).collect();

    let ctx_bg = ctx.clone();
    std::thread::spawn(move || {
        let existing_list = ctx_bg.core.download_list(json!({})).unwrap_or(Value::Null);
        let mut already: std::collections::HashSet<String> = std::collections::HashSet::new();
        if let Some(arr) = existing_list.as_array() {
            for d in arr {
                let iid = str_field(d, "item_id");
                let st = str_field(d, "status");
                if !iid.is_empty() && st != "canceled" && st != "failed" {
                    already.insert(iid);
                }
            }
        }

        let mut queued = 0usize;
        let mut skipped = 0usize;
        let mut last_err: Option<String> = None;

        for ep_id in picked_ids {
            if already.contains(&ep_id) {
                skipped += 1;
                continue;
            }
            let meta = meta_map.get(&ep_id);
            let title = meta
                .map(|m| m.name.clone())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "剧集".to_string());
            let mut payload = json!({
                "item_id": ep_id,
                "type_": "Episode",
                "title": title,
                "series_name": series_name,
                "container": "mkv",
                "poster_url": poster_url,
            });
            if let Some(s) = meta.and_then(|m| m.season_no) {
                payload["season_number"] = json!(s);
            }
            if let Some(e) = meta.and_then(|m| m.episode_no) {
                payload["episode_number"] = json!(e);
            }
            match ctx_bg.core.download_enqueue(payload) {
                Ok(_) => queued += 1,
                Err(e) => last_err = Some(e.advice().to_string()),
            }
        }

        if queued > 0 {
            let msg = if skipped > 0 {
                format!("已加入 {queued} 集到下载队列（跳过已在队列的 {skipped} 集）")
            } else {
                format!("已加入 {queued} 集到下载队列")
            };
            ctx_bg.toast(msg, false);
            downloads::refresh(&ctx_bg);
        } else if let Some(err) = last_err {
            ctx_bg.toast(err, true);
        } else if skipped > 0 {
            ctx_bg.toast(format!("所选 {skipped} 集已在下载队列或已完成"), false);
        }
    });
}

/// 弹窗内「下载全集」：按剧集 ID 递归拉取全部正片分集并入队（自动跳过已在队列/已下载的集）。
pub fn dl_download_all(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let series_id = ui.get_detail_item_id().to_string();
    if series_id.is_empty() {
        return;
    }
    ui.set_detail_dl_modal_open(false);
    let poster_url = images::emby_image_url(&sess.server, &series_id, "Primary");
    let ctx_bg = ctx.clone();
    std::thread::spawn(move || {
        match ctx_bg.core.download_enqueue_season(sess.to_args_with(json!({
            "parent_id": series_id,
            "poster_url": poster_url,
        }))) {
            Ok(r) => {
                let q = r.get("queued").and_then(Value::as_i64).unwrap_or(0);
                let sk = r.get("skipped").and_then(Value::as_i64).unwrap_or(0);
                let msg = if q == 0 && sk > 0 {
                    format!("全集 {sk} 集已在下载队列或已完成")
                } else if sk > 0 {
                    format!("全集已入队 {q} 集（跳过已在队列的 {sk} 集）")
                } else {
                    format!("全集已入队 {q} 集")
                };
                ctx_bg.toast(msg, false);
                downloads::refresh(&ctx_bg);
            }
            Err(e) => ctx_bg.toast(e.advice(), true),
        }
    });
}

pub fn block_current(ctx: &AppCtx) {
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let item_id = ui.get_detail_item_id().to_string();
    let title = ui.get_detail_title().to_string();
    if item_id.is_empty() {
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.emby_set_blocked(json!({
        "item_id": item_id,
        "name": title,
        "blocked": true,
    })) {
        Ok(_) => {
            ctx.invalidate_home_views_cache();
            ctx.invalidate_detail_cache("", &item_id);
            ctx.toast("已屏蔽此条目，可在「设置 → 已屏蔽的内容」解除", false);
            home::load_force(&ctx);
            go_back(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn refresh_metadata(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let item_id = ui.get_detail_item_id().to_string();
    if item_id.is_empty() {
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.emby_refresh_item(sess.to_args_with(json!({
        "item_id": item_id,
        "full": true,
    }))) {
        Ok(_) => {
            ctx.invalidate_detail_cache(&sess.server, &item_id);
            ctx.toast("已通知服务器刷新该条目元数据", false);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}
