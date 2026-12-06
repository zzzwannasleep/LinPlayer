use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, Priority, Scope};
use crate::{
    EpisodeItemData, MediaSpecBadge, PersonItemData, SeasonItemData, StreamChoiceData,
};

use super::{
    AppCtx, json_array_to_media_items, patch_model_poster_scoped, str_field, to_slint_model,
};

#[derive(Clone)]
struct EpisodeDto {
    id: String,
    index_label: String,
    name: String,
    overview: String,
    duration: String,
    progress: f32,
    played: bool,
    current: bool,
}

impl EpisodeDto {
    fn into_slint(self) -> EpisodeItemData {
        EpisodeItemData {
            id: SharedString::from(self.id),
            index_label: SharedString::from(self.index_label),
            name: SharedString::from(self.name),
            overview: SharedString::from(self.overview),
            duration: SharedString::from(self.duration),
            progress: self.progress,
            played: self.played,
            current: self.current,
            thumb: Image::default(),
            has_thumb: false,
        }
    }
}

#[derive(Clone)]
struct PersonDto {
    id: String,
    name: String,
    role: String,
    initial: String,
}

impl PersonDto {
    fn into_slint(self) -> PersonItemData {
        PersonItemData {
            id: SharedString::from(self.id),
            name: SharedString::from(self.name),
            role: SharedString::from(self.role),
            initial: SharedString::from(self.initial),
            photo: Image::default(),
            has_photo: false,
        }
    }
}

pub fn open(ctx: &AppCtx, item_id: String, from_route: &str) {
    let Some(sess) = ctx.current_session() else {
        ctx.toast("请先连接 Emby 服务器", true);
        return;
    };
    if !from_route.is_empty() && from_route != "detail" {
        if let Ok(mut stack) = ctx.nav_stack.write() {
            if stack.last().map(String::as_str) != Some(from_route) {
                stack.push(from_route.to_string());
            }
        }
    }
    if let Ok(mut ms) = ctx.selected_media_source_id.write() {
        ms.clear();
    }
    if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
        *tid = item_id.clone();
    }
    if let Ok(mut a) = ctx.selected_audio_index.write() {
        *a = None;
    }
    if let Ok(mut s) = ctx.selected_sub_index.write() {
        *s = None;
    }

    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let id_ui = item_id.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_detail_item_id(id_ui.into());
                ui.set_detail_trailer_url("".into());
                ui.set_detail_loading(true);
                ui.set_detail_has_poster(false);
                ui.set_detail_has_backdrop(false);
                ui.set_detail_series_id("".into());
                ui.set_detail_series_name("".into());
                ui.set_detail_episode_badge("".into());
                ui.set_detail_tech_summary("".into());
                ui.set_detail_active_audio_label("自动 (按设置偏好)".into());
                ui.set_detail_active_sub_label("自动 (按设置偏好)".into());
                ui.set_detail_spec_badges(ModelRc::from(Rc::new(VecModel::<MediaSpecBadge>::default())));
                ui.set_detail_media_versions(ModelRc::from(Rc::new(VecModel::<StreamChoiceData>::default())));
                ui.set_detail_audio_choices(ModelRc::from(Rc::new(VecModel::<StreamChoiceData>::default())));
                ui.set_detail_subtitle_choices(ModelRc::from(Rc::new(VecModel::<StreamChoiceData>::default())));
                ui.set_detail_lines(ModelRc::from(Rc::new(VecModel::<StreamChoiceData>::default())));
                ui.set_detail_lines_error("".into());
                ui.set_detail_seasons(ModelRc::from(Rc::new(VecModel::<SeasonItemData>::default())));
                ui.set_detail_episodes(ModelRc::from(Rc::new(VecModel::<EpisodeItemData>::default())));
                ui.set_detail_cast(ModelRc::from(Rc::new(VecModel::<PersonItemData>::default())));
                ui.set_detail_similar(to_slint_model(Vec::new()));
                ui.set_detail_collection_movies(to_slint_model(Vec::new()));
                ui.set_detail_collection_series(to_slint_model(Vec::new()));
            }
        });
    let detail_gen = images::begin_scope(Scope::Detail);
    ctx.navigate("detail");

    // 取消上一次详情预热
    {
        let c_pre = ctx.clone();
        std::thread::spawn(move || {
            let _ = c_pre.core.prefs_preload_cancel(json!({}));
        });
    }

    // 并发加载当前服务器线路表(UI_PC.md §7.3: 线路清单失败不能静默)
    load_detail_lines(&ctx, &sess.server);

    std::thread::spawn(move || {
        let cache_key = format!("detail:{}#{}", sess.server, item_id);
        let d = if let Some(cached) = ctx.get_cached(&cache_key, std::time::Duration::from_secs(300)) {
            cached
        } else {
            let res = ctx.core.emby_item_detail(sess.to_args_with(json!({
                "item_id": item_id,
                "with_children": true,
            })));
            match res {
                Ok(v) => {
                    ctx.put_cached(cache_key, v.clone());
                    v
                }
                Err(e) => {
                    ctx.toast(e.advice(), true);
                    let ui_weak = ctx.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_weak.upgrade() {
                            ui.set_detail_loading(false);
                        }
                    });
                    return;
                }
            }
        };

        let title = str_field(&d, "name");
        let raw_type = str_field(&d, "type_");
        let item_type = match raw_type.as_str() {
            "Series" => "Series".to_string(),
            "Episode" => "Episode".to_string(),
            "BoxSet" => "BoxSet".to_string(),
            _ => "Movie".to_string(),
        };
        if let Ok(mut t) = ctx.detail_item_type.write() {
            *t = item_type.clone();
        }

        let series_id = str_field(&d, "series_id");
        let series_name = str_field(&d, "series_name");
        let season_id = str_field(&d, "season_id");
        let season_no = d.get("season_no").and_then(Value::as_i64);
        let ep_no = d.get("episode_no").and_then(Value::as_i64);
        let ep_badge = match (season_no, ep_no) {
            (Some(s), Some(e)) => format!("S{s}E{e}"),
            (None, Some(e)) => format!("E{e}"),
            _ => String::new(),
        };

        let overview = str_field(&d, "overview");
        let trailer_url = str_field(&d, "trailer_url");
        let year = d
            .get("year")
            .and_then(Value::as_i64)
            .map(|y| y.to_string())
            .unwrap_or_default();
        let rating = d
            .get("rating")
            .and_then(Value::as_f64)
            .filter(|r| *r > 0.0)
            .map(|r| format!("{r:.1}"))
            .unwrap_or_default();
        let runtime = d.get("runtime_secs").and_then(Value::as_f64).unwrap_or(0.0);
        let resume = d.get("resume_secs").and_then(Value::as_f64).unwrap_or(0.0);
        let duration_text = if runtime >= 60.0 {
            format!("{} 分钟", (runtime / 60.0).round() as i64)
        } else {
            String::new()
        };
        let genres = d
            .get("genres")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .take(4)
                    .collect::<Vec<_>>()
                    .join(" · ")
            })
            .unwrap_or_default();
        let is_fav = d
            .get("is_favorite")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let is_played = d.get("played").and_then(Value::as_bool).unwrap_or(false);
        let has_backdrop = d
            .get("has_backdrop")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let has_primary = d
            .get("has_primary")
            .and_then(Value::as_bool)
            .unwrap_or(true);

        // #68: 多 CD / 多分段电影(additional_parts len > 1)复用到详情页分段选集区展示
        let (ep_dtos, ep_urls) = if let Some(parts) = d
            .get("additional_parts")
            .and_then(Value::as_array)
            .filter(|a| a.len() > 1)
        {
            parse_movie_parts(parts, &sess.server, &item_id)
        } else {
            parse_episodes(d.get("children"), &sess.server, &item_id)
        };
        let (people_dtos, people_urls) = parse_people(d.get("people"), &sess.server);

        let play_cta = if resume > 10.0 {
            let mins = (resume as u64) / 60;
            let secs = (resume as u64) % 60;
            format!("继续播放 · 已看到 {mins:02}:{secs:02}")
        } else if item_type == "Series" {
            if let Some(first_ep) = ep_dtos.first() {
                format!("播放 · {}", first_ep.index_label)
            } else {
                "立即播放".to_string()
            }
        } else if item_type == "Episode" && !ep_badge.is_empty() {
            format!("播放 · {ep_badge}")
        } else {
            "立即播放".to_string()
        };

        let ui_weak = ctx.ui.clone();
        let it_ui = item_type.clone();
        let sid_ui = series_id.clone();
        let sname_ui = series_name.clone();
        let badge_ui = ep_badge.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_detail_item_type(it_ui.into());
                ui.set_detail_series_id(sid_ui.into());
                ui.set_detail_series_name(sname_ui.into());
                ui.set_detail_episode_badge(badge_ui.into());
                ui.set_detail_title(title.into());
                ui.set_detail_year(year.into());
                ui.set_detail_rating(rating.into());
                ui.set_detail_duration(duration_text.into());
                ui.set_detail_genres(genres.into());
                ui.set_detail_overview(overview.into());
                ui.set_detail_trailer_url(trailer_url.into());
                ui.set_detail_is_favorite(is_fav);
                ui.set_detail_is_played(is_played);
                ui.set_detail_play_cta(play_cta.into());
                let eps: Vec<EpisodeItemData> =
                    ep_dtos.into_iter().map(EpisodeDto::into_slint).collect();
                ui.set_detail_episodes(ModelRc::from(Rc::new(VecModel::from(eps))));
                let ppl: Vec<PersonItemData> =
                    people_dtos.into_iter().map(PersonDto::into_slint).collect();
                ui.set_detail_cast(ModelRc::from(Rc::new(VecModel::from(ppl))));
                ui.set_detail_loading(false);
            }
        });

        if images::current_generation(Scope::Detail) != detail_gen {
            return;
        }
        // 按视觉优先级加载主图(海报/单集剧照) + 顶部 Backdrop + 分集缩略图 + 演职人员头像
        if has_primary {
            let p_url = images::emby_image_url(&sess.server, &item_id, "Primary");
            let ui_w = ctx.ui.clone();
            let want = item_id.clone();
            images::load_with_priority(
                &ctx.core,
                Scope::Detail,
                Priority::Hero,
                p_url,
                520,
                move |decoded| {
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w.upgrade() {
                            if ui.get_detail_item_id().as_str() == want {
                                ui.set_detail_poster(decoded.to_slint());
                                ui.set_detail_has_poster(true);
                            }
                        }
                    });
                },
            );
        }

        // 单集若自身无 Backdrop,优先使用父剧集 Backdrop 营造影院氛围
        let bg_url = if has_backdrop {
            images::emby_image_url(&sess.server, &item_id, "Backdrop")
        } else if item_type == "Episode" && !series_id.is_empty() {
            images::emby_image_url(&sess.server, &series_id, "Backdrop")
        } else {
            images::emby_image_url(&sess.server, &item_id, "Primary")
        };
        let ui_w_bg = ctx.ui.clone();
        let want_bg = item_id.clone();
        images::load_with_priority(
            &ctx.core,
            Scope::Detail,
            Priority::Hero,
            bg_url,
            1080,
            move |decoded| {
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w_bg.upgrade() {
                        if ui.get_detail_item_id().as_str() == want_bg {
                            ui.set_detail_backdrop(decoded.to_slint());
                            ui.set_detail_has_backdrop(true);
                        }
                    }
                });
            },
        );

        patch_episode_thumbs(&ctx, ep_urls);
        patch_people_avatars(&ctx, people_urls);

        // 按四种详情版式加载专属数据:
        if item_type == "BoxSet" {
            // 合集: 影片与剧集分开展示(emby.collectionItems)
            if let Ok(col_val) = ctx
                .core
                .emby_collection_items(sess.to_args_with(json!({ "item_id": item_id })))
            {
                let (movies, m_urls) = json_array_to_media_items(
                    &col_val.get("movies").cloned().unwrap_or(Value::Null),
                    &sess.server,
                    false,
                );
                let (series, s_urls) = json_array_to_media_items(
                    &col_val.get("series").cloned().unwrap_or(Value::Null),
                    &sess.server,
                    false,
                );
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_detail_collection_movies(to_slint_model(movies));
                        ui.set_detail_collection_series(to_slint_model(series));
                    }
                });
                patch_model_poster_scoped(
                    ctx.ui.clone(),
                    Scope::Detail,
                    Priority::Normal,
                    m_urls,
                    &ctx.core,
                    330,
                    |ui| ui.get_detail_collection_movies(),
                );
                patch_model_poster_scoped(
                    ctx.ui.clone(),
                    Scope::Detail,
                    Priority::Low,
                    s_urls,
                    &ctx.core,
                    330,
                    |ui| ui.get_detail_collection_series(),
                );
            }
        } else if item_type == "Series" {
            if let Ok(seasons_val) = ctx
                .core
                .emby_series_seasons(sess.to_args_with(json!({ "series_id": item_id })))
            {
                let mut seasons = Vec::new();
                if let Some(arr) = seasons_val.as_array() {
                    for (idx, s) in arr.iter().enumerate() {
                        seasons.push(SeasonItemData {
                            id: SharedString::from(str_field(s, "id")),
                            name: SharedString::from(str_field(s, "name")),
                            index: idx as i32,
                        });
                    }
                }
                let active = seasons.first().map(|s| s.id.to_string()).unwrap_or_default();
                let ui_weak = ctx.ui.clone();
                let active_ui = active.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_detail_seasons(ModelRc::from(Rc::new(VecModel::from(seasons))));
                        ui.set_detail_active_season(active_ui.into());
                    }
                });
            }
            // 剧集页预热即将播放的首集(fire-and-forget, 失败全吞)
            if let Some(first_ep_id) = d
                .get("children")
                .and_then(Value::as_array)
                .and_then(|a| a.first())
                .map(|e| str_field(e, "id"))
                .filter(|s| !s.is_empty())
            {
                let _ = ctx
                    .core
                    .prefs_preload_item(json!({ "item_id": first_ep_id }));
            }
        } else {
            // Movie 和 Episode 均展示片源版本、技术规格徽章与音轨/字幕预选 + 静默预热
            load_media_specs_and_streams(&ctx, &sess, &item_id);
            let _ = ctx.core.prefs_preload_item(json!({ "item_id": item_id }));

            // Episode 额外分页拉满同季全部分集并高亮当前集(UI_PC.md §7.3, 支持超长剧集)
            if item_type == "Episode" {
                let target_parent = if !season_id.is_empty() {
                    season_id
                } else {
                    series_id.clone()
                };
                if !target_parent.is_empty() {
                    let all_eps = super::fetch_all_season_episodes(&ctx, &sess, &target_parent);
                    if !all_eps.is_empty() {
                        let eps_val = Value::Array(all_eps);
                        let (sib_dtos, sib_urls) =
                            parse_episodes(Some(&eps_val), &sess.server, &item_id);
                        let ui_weak = ctx.ui.clone();
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ui) = ui_weak.upgrade() {
                                let eps: Vec<EpisodeItemData> =
                                    sib_dtos.into_iter().map(EpisodeDto::into_slint).collect();
                                ui.set_detail_episodes(ModelRc::from(Rc::new(VecModel::from(eps))));
                            }
                        });
                        patch_episode_thumbs(&ctx, sib_urls);
                    }
                }
            }
        }

        // 更多类似推荐(电影 / 剧集)
        if item_type != "Episode" {
            if let Ok(sim_val) = ctx
                .core
                .emby_similar_items(sess.to_args_with(json!({ "item_id": item_id, "limit": 12 })))
            {
                let (sim_items, sim_urls) = json_array_to_media_items(&sim_val, &sess.server, false);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_detail_similar(to_slint_model(sim_items));
                    }
                });
                patch_model_poster_scoped(
                    ctx.ui.clone(),
                    Scope::Detail,
                    Priority::Low,
                    sim_urls,
                    &ctx.core,
                    330,
                    |ui| ui.get_detail_similar(),
                );
            }
        }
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
            ui.set_detail_active_season(sid_ui.into());
        }
    });

    std::thread::spawn(move || {
        let all_eps = super::fetch_all_season_episodes(&ctx, &sess, &season_id);
        let eps_val = Value::Array(all_eps);
        let (ep_dtos, ep_urls) = parse_episodes(Some(&eps_val), &sess.server, "");
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let eps: Vec<EpisodeItemData> =
                    ep_dtos.into_iter().map(EpisodeDto::into_slint).collect();
                ui.set_detail_episodes(ModelRc::from(Rc::new(VecModel::from(eps))));
            }
        });
        patch_episode_thumbs(&ctx, ep_urls);
    });
}

pub fn select_version(ctx: &AppCtx, version_id: String) {
    if let Ok(mut ms) = ctx.selected_media_source_id.write() {
        *ms = version_id.clone();
    }
    let item_id = ctx
        .ui
        .upgrade()
        .map(|u| u.get_detail_item_id().to_string())
        .unwrap_or_default();
    if !item_id.is_empty() {
        let c_pre = ctx.clone();
        let vid = version_id.clone();
        std::thread::spawn(move || {
            let _ = c_pre.core.prefs_preload_cancel(json!({}));
            let _ = c_pre.core.prefs_preload_item(json!({
                "item_id": item_id,
                "media_source_id": vid,
            }));
        });
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        let Some(ui) = ui_weak.upgrade() else {
            return;
        };
        let model = ui.get_detail_media_versions();
        if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<StreamChoiceData>>() {
            for i in 0..vec_model.row_count() {
                if let Some(mut v) = vec_model.row_data(i) {
                    v.active = v.id.as_str() == version_id;
                    vec_model.set_row_data(i, v);
                }
            }
        }
    });
}

pub fn select_line(ctx: &AppCtx, index_str: String) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let Ok(idx) = index_str.parse::<usize>() else {
        return;
    };
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.account_set_active_line(json!({
        "server_id": sess.server,
        "index": idx,
    })) {
        Ok(_) => {
            ctx.clear_caches();
            ctx.toast("已切换服务器线路", false);
            load_detail_lines(&ctx, &sess.server);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

fn load_detail_lines(ctx: &AppCtx, server_id: &str) {
    let ctx = ctx.clone();
    let srv = server_id.to_string();
    std::thread::spawn(move || match ctx.core.account_list_accounts(json!({})) {
        Ok(list) => {
            let mut choices = Vec::new();
            if let Some(arr) = list.as_array() {
                for acc in arr {
                    if str_field(acc, "server") != srv {
                        continue;
                    }
                    let active_line = acc.get("active_line").and_then(Value::as_i64).unwrap_or(0) as usize;
                    if let Some(lines) = acc.get("lines").and_then(Value::as_array) {
                        for (idx, l) in lines.iter().enumerate() {
                            let label = {
                                let n = str_field(l, "name");
                                if n.is_empty() {
                                    format!("线路 {}", idx + 1)
                                } else {
                                    n
                                }
                            };
                            choices.push(StreamChoiceData {
                                id: SharedString::from(idx.to_string()),
                                label: SharedString::from(label),
                                sublabel: SharedString::new(),
                                active: idx == active_line,
                            });
                        }
                    }
                    break;
                }
            }
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_detail_lines(ModelRc::from(Rc::new(VecModel::from(choices))));
                    ui.set_detail_lines_error("".into());
                }
            });
        }
        Err(e) => {
            let msg = format!("线路清单获取失败：{}", e.advice());
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_detail_lines_error(msg.into());
                }
            });
        }
    });
}

pub fn select_audio(ctx: &AppCtx, id: String) {
    if let Some(ui) = ctx.ui.upgrade() {
        if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
            *tid = ui.get_detail_item_id().to_string();
        }
    }
    if let Ok(mut g) = ctx.selected_audio_index.write() {
        *g = if id == "auto" { None } else { Some(id.clone()) };
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        let Some(ui) = ui_weak.upgrade() else {
            return;
        };
        let model = ui.get_detail_audio_choices();
        if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<StreamChoiceData>>() {
            for i in 0..vec_model.row_count() {
                if let Some(mut v) = vec_model.row_data(i) {
                    v.active = v.id.as_str() == id;
                    if v.active {
                        ui.set_detail_active_audio_label(v.label.clone());
                    }
                    vec_model.set_row_data(i, v);
                }
            }
        }
    });
}

pub fn select_subtitle(ctx: &AppCtx, id: String) {
    if let Some(ui) = ctx.ui.upgrade() {
        if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
            *tid = ui.get_detail_item_id().to_string();
        }
    }
    if let Ok(mut g) = ctx.selected_sub_index.write() {
        *g = if id == "auto" { None } else { Some(id.clone()) };
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        let Some(ui) = ui_weak.upgrade() else {
            return;
        };
        let model = ui.get_detail_subtitle_choices();
        if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<StreamChoiceData>>() {
            for i in 0..vec_model.row_count() {
                if let Some(mut v) = vec_model.row_data(i) {
                    v.active = v.id.as_str() == id;
                    if v.active {
                        ui.set_detail_active_sub_label(v.label.clone());
                    }
                    vec_model.set_row_data(i, v);
                }
            }
        }
    });
}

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
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_detail_is_played(next);
                }
            });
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
    let series_name = ui.get_detail_series_name().to_string();
    let item_type = ctx
        .detail_item_type
        .read()
        .map(|s| s.clone())
        .unwrap_or_default();
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = if item_type == "Series" || item_type == "Season" {
            let parent_id = if !active_season.is_empty() {
                active_season
            } else {
                item_id.clone()
            };
            ctx.core
                .download_enqueue_season(sess.to_args_with(json!({ "parent_id": parent_id })))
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
            let mut payload = json!({
                "item_id": item_id,
                "type_": item_type,
                "title": title,
                "container": "mkv",
            });
            if !series_name.is_empty() {
                payload["series_name"] = json!(series_name);
            }
            ctx.core
                .download_enqueue(payload)
                .map(|_| "已加入离线下载队列".to_string())
        };
        match res {
            Ok(msg) => ctx.toast(msg, false),
            Err(e) => ctx.toast(e.advice(), true),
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
            ctx.clear_caches();
            ctx.toast("已屏蔽此条目，可在「设置 → 已屏蔽的内容」解除", false);
            super::home::load(&ctx);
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
            ctx.clear_caches();
            ctx.toast("已通知服务器刷新该条目元数据", false);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn go_back(ctx: &AppCtx) {
    let c_pre = ctx.clone();
    std::thread::spawn(move || {
        let _ = c_pre.core.prefs_preload_cancel(json!({}));
    });
    let prev = ctx
        .nav_stack
        .write()
        .ok()
        .and_then(|mut s| s.pop())
        .unwrap_or_else(|| "home".to_string());
    ctx.navigate(&prev);
}

fn load_media_specs_and_streams(ctx: &AppCtx, sess: &crate::core::Session, item_id: &str) {
    let Ok(v) = ctx
        .core
        .emby_item_media(sess.to_args_with(json!({ "item_id": item_id })))
    else {
        return;
    };
    let arr = v
        .as_array()
        .or_else(|| v.get("sources").and_then(Value::as_array));
    let Some(list) = arr else {
        return;
    };
    if list.is_empty() {
        return;
    }

    let mut versions = Vec::new();
    let mut active_idx = 0usize;
    for (idx, s) in list.iter().enumerate() {
        let id = str_field(s, "id");
        let name = str_field(s, "name");
        let preferred = s.get("preferred").and_then(Value::as_bool).unwrap_or(false);
        if preferred {
            active_idx = idx;
        }
        versions.push((id, name, preferred));
    }
    // UI_PC.md §7.3: 未手动选择版本时保持空(null), 让核心层的版本筛选正则真正生效!
    // 这里仅在界面高亮核心层标注的 preferred 版本, 不预先写死 selected_media_source_id。
    if !versions.iter().any(|(_, _, p)| *p) {
        if let Some(first) = versions.first_mut() {
            first.2 = true;
        }
    }

    let active_src = &list[active_idx];
    let mut badges: Vec<(String, bool)> = Vec::new();
    let mut audio_list: Vec<(String, String)> = vec![("auto".into(), "自动 (按设置偏好)".into())];
    let mut sub_list: Vec<(String, String)> = vec![
        ("auto".into(), "自动 (按设置偏好)".into()),
        ("no".into(), "关闭字幕".into()),
    ];
    let mut audio_cnt = 0usize;
    let mut sub_cnt = 0usize;

    if let Some(streams) = active_src.get("streams").and_then(Value::as_array) {
        for st in streams {
            let stype = str_field(st, "type_");
            let codec = str_field(st, "codec").to_uppercase();
            if stype == "Video" && badges.is_empty() {
                if let Some(h) = st.get("height").and_then(Value::as_i64) {
                    let res = if h >= 2000 {
                        ("4K".to_string(), true)
                    } else if h >= 1000 {
                        ("1080P".to_string(), false)
                    } else if h >= 700 {
                        ("720P".to_string(), false)
                    } else {
                        (format!("{h}p"), false)
                    };
                    badges.push(res);
                }
                let vr = str_field(st, "video_range_type");
                let vr_base = str_field(st, "video_range");
                if vr.contains("DOVI") || vr.contains("Dolby") {
                    badges.push(("Dolby Vision".into(), true));
                } else if vr.contains("HDR") || vr_base.eq_ignore_ascii_case("HDR") {
                    badges.push(("HDR".into(), true));
                }
                if !codec.is_empty() {
                    badges.push((codec, false));
                }
            } else if stype == "Audio" {
                audio_cnt += 1;
                if audio_cnt == 1 {
                    let layout = str_field(st, "channel_layout");
                    if !layout.is_empty() {
                        badges.push((layout, false));
                    }
                }
                let idx_str = st
                    .get("index")
                    .and_then(Value::as_i64)
                    .map(|n| n.to_string())
                    .unwrap_or_else(|| audio_cnt.to_string());
                let label = {
                    let dt = str_field(st, "display_title");
                    let t = str_field(st, "title");
                    let lang = str_field(st, "language");
                    if !dt.is_empty() {
                        dt
                    } else if !t.is_empty() {
                        t
                    } else if !lang.is_empty() {
                        format!("{lang} · {codec}")
                    } else {
                        format!("音轨 {audio_cnt}")
                    }
                };
                audio_list.push((idx_str, label));
            } else if stype == "Subtitle" {
                sub_cnt += 1;
                let idx_str = st
                    .get("index")
                    .and_then(Value::as_i64)
                    .map(|n| n.to_string())
                    .unwrap_or_else(|| sub_cnt.to_string());
                let label = {
                    let dt = str_field(st, "display_title");
                    let t = str_field(st, "title");
                    let lang = str_field(st, "language");
                    if !dt.is_empty() {
                        dt
                    } else if !t.is_empty() {
                        t
                    } else if !lang.is_empty() {
                        lang
                    } else {
                        format!("字幕 {sub_cnt}")
                    }
                };
                sub_list.push((idx_str, label));
            }
        }
    }

    let size_text = active_src
        .get("size_bytes")
        .and_then(Value::as_f64)
        .filter(|b| *b > 0.0)
        .map(|b| {
            if b >= 1_073_741_824.0 {
                format!("{:.1} GB", b / 1_073_741_824.0)
            } else {
                format!("{:.0} MB", b / 1_048_576.0)
            }
        })
        .unwrap_or_default();
    if !size_text.is_empty() {
        badges.push((size_text, false));
    }

    let mut summary_parts = Vec::new();
    if audio_cnt > 0 {
        summary_parts.push(format!("{audio_cnt} 条音轨"));
    }
    if sub_cnt > 0 {
        summary_parts.push(format!("{sub_cnt} 条字幕"));
    }
    let tech_summary = summary_parts.join(" · ");

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let b_rows: Vec<MediaSpecBadge> = badges
                .into_iter()
                .map(|(label, highlight)| MediaSpecBadge {
                    label: SharedString::from(label),
                    highlight,
                })
                .collect();
            let v_rows: Vec<StreamChoiceData> = versions
                .into_iter()
                .map(|(id, label, active)| StreamChoiceData {
                    id: SharedString::from(id),
                    label: SharedString::from(label),
                    sublabel: SharedString::new(),
                    active,
                })
                .collect();
            let a_rows: Vec<StreamChoiceData> = audio_list
                .into_iter()
                .enumerate()
                .map(|(i, (id, label))| StreamChoiceData {
                    id: SharedString::from(id),
                    label: SharedString::from(label),
                    sublabel: SharedString::new(),
                    active: i == 0,
                })
                .collect();
            let s_rows: Vec<StreamChoiceData> = sub_list
                .into_iter()
                .enumerate()
                .map(|(i, (id, label))| StreamChoiceData {
                    id: SharedString::from(id),
                    label: SharedString::from(label),
                    sublabel: SharedString::new(),
                    active: i == 0,
                })
                .collect();

            ui.set_detail_spec_badges(ModelRc::from(Rc::new(VecModel::from(b_rows))));
            ui.set_detail_tech_summary(tech_summary.into());
            ui.set_detail_media_versions(ModelRc::from(Rc::new(VecModel::from(v_rows))));
            if a_rows.len() > 1 {
                ui.set_detail_audio_choices(ModelRc::from(Rc::new(VecModel::from(a_rows))));
            }
            if s_rows.len() > 2 {
                ui.set_detail_subtitle_choices(ModelRc::from(Rc::new(VecModel::from(s_rows))));
            }
        }
    });
}

fn parse_episodes(
    val: Option<&Value>,
    server: &str,
    current_id: &str,
) -> (Vec<EpisodeDto>, Vec<(usize, String)>) {
    let Some(v) = val else {
        return (Vec::new(), Vec::new());
    };
    let arr = v
        .as_array()
        .or_else(|| v.get("items").and_then(Value::as_array));
    let Some(list) = arr else {
        return (Vec::new(), Vec::new());
    };
    let mut eps = Vec::new();
    let mut urls = Vec::new();
    for (i, ep) in list.iter().enumerate() {
        let id = str_field(ep, "id");
        let s_no = ep.get("season_no").and_then(Value::as_i64);
        let e_no = ep.get("episode_no").and_then(Value::as_i64);
        let idx = match (s_no, e_no) {
            (Some(s), Some(e)) => format!("S{s}E{e}"),
            (None, Some(e)) => format!("E{e:02}"),
            _ => format!("EP{}", i + 1),
        };
        let name = str_field(ep, "name");
        let overview = str_field(ep, "overview");
        let runtime = ep.get("runtime_secs").and_then(Value::as_f64).unwrap_or(0.0);
        let resume = ep.get("resume_secs").and_then(Value::as_f64).unwrap_or(0.0);
        let mins = (runtime / 60.0).round() as i64;
        let dur = if mins > 0 {
            format!("{mins} 分钟")
        } else {
            String::new()
        };
        let played = ep.get("played").and_then(Value::as_bool).unwrap_or(false);
        let pct = if runtime > 0.0 && resume > 0.0 {
            (resume / runtime).clamp(0.0, 1.0) as f32
        } else {
            0.0
        };
        if ep.get("has_primary").and_then(Value::as_bool).unwrap_or(true) {
            urls.push((i, images::emby_image_url(server, &id, "Primary")));
        }
        let current = !current_id.is_empty() && id == current_id;
        eps.push(EpisodeDto {
            id,
            index_label: idx,
            name,
            overview,
            duration: dur,
            progress: pct,
            played,
            current,
        });
    }
    (eps, urls)
}

/// #68: 将 Emby 多 CD / 多分段电影解析为详情页可点播的分段卡片(CD 1, CD 2...)。
fn parse_movie_parts(
    list: &[Value],
    server: &str,
    current_id: &str,
) -> (Vec<EpisodeDto>, Vec<(usize, String)>) {
    let mut eps = Vec::with_capacity(list.len());
    let mut urls = Vec::new();
    for (i, part) in list.iter().enumerate() {
        let id = str_field(part, "id");
        let part_no = part
            .get("episode_no")
            .and_then(Value::as_i64)
            .unwrap_or((i + 1) as i64);
        let idx = format!("CD {part_no}");
        let raw_name = str_field(part, "name");
        let name = if raw_name.is_empty() {
            idx.clone()
        } else {
            raw_name
        };
        let runtime = part.get("runtime_secs").and_then(Value::as_f64).unwrap_or(0.0);
        let resume = part.get("resume_secs").and_then(Value::as_f64).unwrap_or(0.0);
        let mins = (runtime / 60.0).round() as i64;
        let dur = if mins > 0 {
            format!("{mins} 分钟")
        } else {
            String::new()
        };
        let played = part.get("played").and_then(Value::as_bool).unwrap_or(false);
        let pct = if runtime > 0.0 && resume > 0.0 {
            (resume / runtime).clamp(0.0, 1.0) as f32
        } else {
            0.0
        };
        if part.get("has_primary").and_then(Value::as_bool).unwrap_or(true) {
            urls.push((i, images::emby_image_url(server, &id, "Primary")));
        }
        let current = !current_id.is_empty() && id == current_id;
        eps.push(EpisodeDto {
            id,
            index_label: idx,
            name,
            overview: String::new(),
            duration: dur,
            progress: pct,
            played,
            current,
        });
    }
    (eps, urls)
}

/// #3: 退出播放页后，如果当前正停留在详情页则作废缓存并重新拉取最新观看进度/已看状态。
pub fn refresh_current_if_open(ctx: &AppCtx) {
    let ctx_ui = ctx.clone();
    let _ = slint::invoke_from_event_loop(move || {
        let Some(ui) = ctx_ui.ui.upgrade() else {
            return;
        };
        if ui.get_current_route().as_str() != "detail" {
            return;
        }
        let item_id = ui.get_detail_item_id().to_string();
        if item_id.is_empty() {
            return;
        }
        if let Some(sess) = ctx_ui.current_session() {
            ctx_ui.invalidate_detail_cache(&sess.server, &item_id);
        }
        open(&ctx_ui, item_id, "detail");
    });
}

fn parse_people(val: Option<&Value>, server: &str) -> (Vec<PersonDto>, Vec<(usize, String)>) {
    let Some(arr) = val.and_then(Value::as_array) else {
        return (Vec::new(), Vec::new());
    };
    let mut out = Vec::new();
    let mut urls = Vec::new();
    for p in arr.iter().take(24) {
        let id = str_field(p, "id");
        let name = str_field(p, "name");
        if name.is_empty() {
            continue;
        }
        let role = str_field(p, "role");
        let initial = name.chars().next().map(|c| c.to_string()).unwrap_or_default();
        if p.get("has_primary").and_then(Value::as_bool).unwrap_or(false) {
            urls.push((out.len(), images::emby_image_url(server, &id, "Primary")));
        }
        out.push(PersonDto {
            id,
            name,
            role,
            initial,
        });
    }
    (out, urls)
}

fn patch_episode_thumbs(ctx: &AppCtx, mut urls: Vec<(usize, String)>) {
    // 超长剧集（如几百集长番）仅预加载前 120 集缩略图，避免单页排队数百张图吃风控
    urls.truncate(120);
    let ui_weak = ctx.ui.clone();
    images::batch_load_for_indices_scoped(
        &ctx.core,
        Scope::Detail,
        Priority::Primary,
        urls,
        260,
        move |idx, decoded| {
            let ui_weak = ui_weak.clone();
            let _ = slint::invoke_from_event_loop(move || {
                let Some(ui) = ui_weak.upgrade() else {
                    return;
                };
                let model = ui.get_detail_episodes();
                let Some(vec_model) = model.as_any().downcast_ref::<VecModel<EpisodeItemData>>()
                else {
                    return;
                };
                if let Some(mut row) = vec_model.row_data(idx) {
                    row.thumb = decoded.to_slint();
                    row.has_thumb = true;
                    vec_model.set_row_data(idx, row);
                }
            });
        },
    );
}

fn patch_people_avatars(ctx: &AppCtx, urls: Vec<(usize, String)>) {
    let ui_weak = ctx.ui.clone();
    images::batch_load_for_indices_scoped(
        &ctx.core,
        Scope::Detail,
        Priority::Low,
        urls,
        180,
        move |idx, decoded| {
            let ui_weak = ui_weak.clone();
            let _ = slint::invoke_from_event_loop(move || {
                let Some(ui) = ui_weak.upgrade() else {
                    return;
                };
                let model = ui.get_detail_cast();
                let Some(vec_model) = model.as_any().downcast_ref::<VecModel<PersonItemData>>()
                else {
                    return;
                };
                if let Some(mut row) = vec_model.row_data(idx) {
                    row.photo = decoded.to_slint();
                    row.has_photo = true;
                    vec_model.set_row_data(idx, row);
                }
            });
        },
    );
}
