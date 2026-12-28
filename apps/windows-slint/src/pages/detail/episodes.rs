use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Model, VecModel};

use crate::EpisodeItemData;
use crate::core::images::{self, Scope};
use crate::core::metacache;
use crate::pages::{AppCtx, fetch_all_season_episodes, str_field};

use super::actions::open_download_picker;
use super::load::fetch_detail_cached;
use super::media::load_media_specs_and_streams;
use super::models::{
    SeasonDto, build_prefilled_episodes, build_prefilled_seasons, format_episode_cta,
    parse_episodes, patch_episode_thumbs, patch_season_posters, pick_and_mark_episode,
    prefill_episodes, prefill_seasons, store_episode_meta,
};

const DETAIL_SEASONS_FRESH: Duration = Duration::from_secs(300);
const DETAIL_EPS_FRESH: Duration = Duration::from_secs(120);

pub(super) fn bind_tracks_to_item(ctx: &AppCtx, target_item_id: &str) {
    if let Ok(mut ms) = ctx.selected_media_source_id.write() {
        ms.clear();
    }
    if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
        *tid = target_item_id.to_string();
    }
    if let Ok(mut a) = ctx.selected_audio_index.write() {
        *a = None;
    }
    if let Ok(mut s) = ctx.selected_sub_index.write() {
        *s = None;
    }
}

pub(super) fn fetch_season_episodes_cached(
    ctx: &AppCtx,
    sess: &crate::core::Session,
    parent_id: &str,
    on_bg_updated: Option<Box<dyn FnOnce(Value) + Send>>,
) -> Value {
    let eps_key = format!("{}|eps:{parent_id}", sess.cache_scope());
    if let Some(hit) = metacache::get(&eps_key, DETAIL_EPS_FRESH) {
        if !hit.is_fresh {
            let c_bg = ctx.clone();
            let s_bg = sess.clone();
            let pid_bg = parent_id.to_string();
            let ek = eps_key.clone();
            let old_v = hit.value.clone();
            metacache::schedule_bg_refresh(ek.clone(), Duration::from_millis(650), move || {
                let fresh_vec = fetch_all_season_episodes(&c_bg, &s_bg, &pid_bg);
                if !fresh_vec.is_empty() {
                    let fresh = Value::Array(fresh_vec);
                    metacache::put(&ek, fresh.clone());
                    if fresh != old_v {
                        if let Some(cb) = on_bg_updated {
                            cb(fresh);
                        }
                    }
                }
            });
        }
        return hit.value;
    }
    let all = fetch_all_season_episodes(ctx, sess, parent_id);
    let val = Value::Array(all);
    if val.as_array().is_some_and(|a| !a.is_empty()) {
        metacache::put(&eps_key, val.clone());
    }
    val
}

/// 加载剧集的季列表、默认季分集列表与首集媒体参数。返回 `false` 表示详情页已切换应中止后续加载。
pub(super) fn load_series_content(
    ctx: &AppCtx,
    sess: &crate::core::Session,
    effective_item_id: &str,
    direct_poster_url: &str,
    focus_season_id: Option<&str>,
    focus_episode_id: Option<&str>,
    detail_gen: u64,
) -> bool {
    let mut seasons_dtos: Vec<SeasonDto> = Vec::new();
    let mut season_poster_urls: Vec<(usize, String)> = Vec::new();

    let seasons_key = format!("{}|seasons:{effective_item_id}", sess.cache_scope());
    let seasons_val_opt = if let Some(hit) = metacache::get(&seasons_key, DETAIL_SEASONS_FRESH) {
        if !hit.is_fresh {
            let c_bg = ctx.clone();
            let s_bg = sess.clone();
            let sid_bg = effective_item_id.to_string();
            let sk = seasons_key.clone();
            metacache::schedule_bg_refresh(sk.clone(), Duration::from_millis(600), move || {
                if let Ok(fresh) = c_bg
                    .core
                    .emby_series_seasons(s_bg.to_args_with(json!({ "series_id": sid_bg })))
                {
                    metacache::put(&sk, fresh);
                }
            });
        }
        Some(hit.value)
    } else if let Ok(v) = ctx
        .core
        .emby_series_seasons(sess.to_args_with(json!({ "series_id": effective_item_id })))
    {
        metacache::put(&seasons_key, v.clone());
        Some(v)
    } else {
        None
    };

    if let Some(seasons_val) = seasons_val_opt {
        if let Some(arr) = seasons_val.as_array() {
            for (idx, s) in arr.iter().enumerate() {
                let sid = str_field(s, "id");
                let sname = str_field(s, "name");
                let index_no = s.get("index_no").and_then(Value::as_i64);
                let child_count = s.get("child_count").and_then(Value::as_i64).unwrap_or(0) as i32;
                let unplayed = s.get("unplayed").and_then(Value::as_i64).unwrap_or(0) as i32;
                let s_has_primary = s
                    .get("has_primary")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let s_poster_direct = str_field(s, "poster_url");
                if !s_poster_direct.is_empty() {
                    season_poster_urls.push((idx, s_poster_direct));
                } else if !direct_poster_url.is_empty() {
                    season_poster_urls.push((idx, direct_poster_url.to_string()));
                } else if !sess.is_uhd() {
                    if s_has_primary && !sid.is_empty() {
                        season_poster_urls
                            .push((idx, images::emby_image_url(&sess.server, &sid, "Primary")));
                    } else if !effective_item_id.is_empty() {
                        season_poster_urls.push((
                            idx,
                            images::emby_image_url(&sess.server, effective_item_id, "Primary"),
                        ));
                    }
                }
                seasons_dtos.push(SeasonDto {
                    id: sid,
                    name: sname,
                    index: idx as i32,
                    index_no,
                    episode_count: child_count,
                    unplayed_count: unplayed,
                });
            }
        }
    }

    // 优先定位单集指定的季，否则选中首个正片待看季 → 首个正片季 → 第 0 季
    let default_season = focus_season_id
        .and_then(|fsid| seasons_dtos.iter().find(|s| s.id == fsid))
        .or_else(|| {
            seasons_dtos
                .iter()
                .find(|s| s.index_no.unwrap_or(1) > 0 && s.unplayed_count > 0)
        })
        .or_else(|| seasons_dtos.iter().find(|s| s.index_no.unwrap_or(1) > 0))
        .or_else(|| seasons_dtos.first())
        .cloned();

    let active_season_id = default_season
        .as_ref()
        .map(|s| s.id.clone())
        .unwrap_or_default();
    let active_season_name = default_season
        .as_ref()
        .map(|s| s.name.clone())
        .unwrap_or_default();

    let (prefilled_seasons, missing_season_posters) =
        prefill_seasons(seasons_dtos, season_poster_urls);

    let ui_weak = ctx.ui.clone();
    let active_ui = active_season_id.clone();
    let active_name_ui = active_season_name.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_detail_seasons(build_prefilled_seasons(prefilled_seasons));
            ui.set_detail_active_season(active_ui.into());
            ui.set_detail_active_season_name(active_name_ui.into());
        }
    });
    if !missing_season_posters.is_empty() {
        patch_season_posters(ctx, missing_season_posters);
    }

    // 拉取默认季（或无季单季剧）的全部分集（缓存秒开 + 过期后台慢拉更新）
    let parent_for_eps = if !active_season_id.is_empty() {
        active_season_id
    } else {
        effective_item_id.to_string()
    };
    let ctx_bg_ep = ctx.clone();
    let sess_bg_ep = sess.clone();
    let want_series_bg = effective_item_id.to_string();
    let parent_bg = parent_for_eps.clone();
    let eps_val = fetch_season_episodes_cached(
        ctx,
        sess,
        &parent_for_eps,
        Some(Box::new(move |fresh_eps| {
            if images::current_generation(Scope::Detail) != detail_gen {
                return;
            }
            let (mut ep_dtos, ep_urls) = parse_episodes(Some(&fresh_eps), &sess_bg_ep.server, "");
            store_episode_meta(&ctx_bg_ep, &ep_dtos);
            let cur_target = ctx_bg_ep
                .ui
                .upgrade()
                .map(|u| u.get_detail_play_target_id().to_string())
                .unwrap_or_default();
            let _ = pick_and_mark_episode(
                &mut ep_dtos,
                if cur_target.is_empty() {
                    None
                } else {
                    Some(cur_target.as_str())
                },
            );
            let (prefilled, missing) = prefill_episodes(ep_dtos, ep_urls);
            let ui_w = ctx_bg_ep.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_w.upgrade() {
                    if ui.get_detail_item_id().as_str() == want_series_bg
                        && (ui.get_detail_active_season().as_str() == parent_bg
                            || ui.get_detail_active_season().is_empty())
                    {
                        ui.set_detail_episodes(build_prefilled_episodes(prefilled));
                    }
                }
            });
            if !missing.is_empty() {
                patch_episode_thumbs(&ctx_bg_ep, missing);
            }
        })),
    );
    if images::current_generation(Scope::Detail) != detail_gen {
        return false;
    }
    let (mut ep_dtos, ep_urls) = parse_episodes(Some(&eps_val), &sess.server, "");
    store_episode_meta(ctx, &ep_dtos);
    let play_target = pick_and_mark_episode(&mut ep_dtos, focus_episode_id);
    let selected_ep_id = play_target.as_ref().map(|(id, _)| id.clone());
    let (prefilled_eps, missing_ep_urls) = prefill_episodes(ep_dtos, ep_urls);

    let ui_weak = ctx.ui.clone();
    let want_series = effective_item_id.to_string();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            if ui.get_detail_item_id().as_str() == want_series {
                ui.set_detail_episodes(build_prefilled_episodes(prefilled_eps));
                if let Some((tid, cta)) = play_target {
                    ui.set_detail_play_target_id(tid.into());
                    ui.set_detail_play_cta(cta.into());
                }
            }
        }
    });
    if !missing_ep_urls.is_empty() {
        patch_episode_thumbs(ctx, missing_ep_urls);
    }

    if let Some(target_ep_id) = selected_ep_id {
        bind_tracks_to_item(ctx, &target_ep_id);
        if let Ok(ep_d) = fetch_detail_cached(ctx, sess, &target_ep_id) {
            let fname = str_field(&ep_d, "file_name");
            if let Ok(mut fnm) = ctx.detail_file_name.write() {
                *fnm = fname;
            }
        }
        load_media_specs_and_streams(ctx, sess, &target_ep_id);
        let _ = ctx
            .core
            .prefs_preload_item(json!({ "item_id": target_ep_id }));
    }
    true
}

/// 单击分集卡片 / 紧凑选集：选中该集并实时刷新顶部的片源版本、音频、字幕、画质徽章与底部媒体信息（不跳独立单集页）。
pub fn select_episode(ctx: &AppCtx, ep_id: String) {
    if ep_id.is_empty() {
        return;
    }
    let Some(sess) = ctx.current_session() else {
        return;
    };
    bind_tracks_to_item(ctx, &ep_id);
    if let Ok(mut srcs) = ctx.detail_media_sources.write() {
        srcs.clear();
    }
    if let Ok(mut fnm) = ctx.detail_file_name.write() {
        fnm.clear();
    }

    let ui_weak = ctx.ui.clone();
    let ep_ui = ep_id.clone();
    let _ = slint::invoke_from_event_loop(move || {
        let Some(ui) = ui_weak.upgrade() else {
            return;
        };
        let model = ui.get_detail_episodes();
        let mut next_cta = String::new();
        if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<EpisodeItemData>>() {
            for i in 0..vec_model.row_count() {
                if let Some(mut row) = vec_model.row_data(i) {
                    let is_cur = row.id.as_str() == ep_ui;
                    if row.current != is_cur {
                        row.current = is_cur;
                        vec_model.set_row_data(i, row.clone());
                    }
                    if is_cur {
                        next_cta =
                            format_episode_cta(row.index_label.as_str(), row.progress, row.played);
                    }
                }
            }
        }
        ui.set_detail_play_target_id(ep_ui.into());
        if !next_cta.is_empty() {
            ui.set_detail_play_cta(next_cta.into());
        }
        ui.set_detail_active_version_label("加载中...".into());
        ui.set_detail_active_audio_label("自动 (按设置偏好)".into());
        ui.set_detail_active_sub_label("自动 (按设置偏好)".into());
    });

    let ctx_bg = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx_bg.core.prefs_preload_cancel(json!({}));
        // 顺带查一下文件名以丰富底部媒体信息卡（走缓存，无额外阻塞感）
        if let Ok(ep_d) = fetch_detail_cached(&ctx_bg, &sess, &ep_id) {
            let fname = str_field(&ep_d, "file_name");
            if let Ok(mut fnm) = ctx_bg.detail_file_name.write() {
                *fnm = fname;
            }
        }
        load_media_specs_and_streams(&ctx_bg, &sess, &ep_id);
        let _ = ctx_bg.core.prefs_preload_item(json!({ "item_id": ep_id }));
    });
}

pub fn load_season_episodes(ctx: &AppCtx, season_id: String) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let sid_ui = season_id.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_detail_active_season(sid_ui.clone().into());
            let seasons = ui.get_detail_seasons();
            for i in 0..seasons.row_count() {
                if let Some(s) = seasons.row_data(i) {
                    if s.id.as_str() == sid_ui {
                        ui.set_detail_active_season_name(s.name.clone());
                        break;
                    }
                }
            }
        }
    });

    std::thread::spawn(move || {
        let eps_val = fetch_season_episodes_cached(&ctx, &sess, &season_id, None);
        let (mut ep_dtos, ep_urls) = parse_episodes(Some(&eps_val), &sess.server, "");
        store_episode_meta(&ctx, &ep_dtos);
        let play_target = pick_and_mark_episode(&mut ep_dtos, None);
        let selected_ep_id = play_target.as_ref().map(|(id, _)| id.clone());
        let (prefilled_eps, missing_ep_urls) = prefill_episodes(ep_dtos, ep_urls);
        let ui_weak = ctx.ui.clone();
        let sid_check = season_id.clone();
        let ctx_picker = ctx.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                if ui.get_detail_active_season().as_str() == sid_check {
                    ui.set_detail_episodes(build_prefilled_episodes(prefilled_eps));
                    if let Some((tid, cta)) = play_target {
                        ui.set_detail_play_target_id(tid.into());
                        ui.set_detail_play_cta(cta.into());
                    }
                    if ui.get_detail_dl_modal_open() {
                        open_download_picker(&ctx_picker);
                    }
                }
            }
        });
        if !missing_ep_urls.is_empty() {
            patch_episode_thumbs(&ctx, missing_ep_urls);
        }

        if let Some(target_ep_id) = selected_ep_id {
            bind_tracks_to_item(&ctx, &target_ep_id);
            let _ = ctx.core.prefs_preload_cancel(json!({}));
            if let Ok(ep_d) = fetch_detail_cached(&ctx, &sess, &target_ep_id) {
                let fname = str_field(&ep_d, "file_name");
                if let Ok(mut fnm) = ctx.detail_file_name.write() {
                    *fnm = fname;
                }
            }
            load_media_specs_and_streams(&ctx, &sess, &target_ep_id);
            let _ = ctx
                .core
                .prefs_preload_item(json!({ "item_id": target_ep_id }));
        }
    });
}
