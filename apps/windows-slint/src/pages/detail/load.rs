use std::rc::Rc;
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::core::images::{self, CachedMatch, Priority, Scope};
use crate::core::metacache;
use crate::pages::{
    AppCtx, build_prefilled_model, json_array_to_media_items, patch_model_poster_scoped,
    split_prefilled_posters, str_field, to_slint_model,
};
use crate::{
    DownloadPickEpisodeData, EpisodeItemData, MediaInfoBlock, MediaSpecBadge, PersonItemData,
    SeasonItemData, StreamChoiceData,
};

use super::episodes::{bind_tracks_to_item, load_series_content};
use super::media::{load_detail_lines, load_media_specs_and_streams};
use super::models::{
    build_prefilled_episodes, build_prefilled_people, format_duration_text, format_status_label,
    parse_movie_parts, parse_people, patch_episode_thumbs, patch_people_avatars,
    pick_and_mark_episode, prefill_episodes, prefill_people, store_episode_meta,
};

const DETAIL_ITEM_FRESH: Duration = Duration::from_secs(90);
const DETAIL_SIMILAR_FRESH: Duration = Duration::from_secs(900);
const DETAIL_COL_FRESH: Duration = Duration::from_secs(600);

/// 持久化 + 后台慢拉更新获取条目详情：命中缓存 0ms 返回；过期则后台慢拉同步最新进度/收藏态。
pub(super) fn fetch_detail_cached(
    ctx: &AppCtx,
    sess: &crate::core::Session,
    item_id: &str,
) -> Result<Value, String> {
    let scope = sess.cache_scope();
    let meta_key = format!("{scope}|detail:{item_id}");
    if let Some(hit) = metacache::get(&meta_key, DETAIL_ITEM_FRESH) {
        if !hit.is_fresh {
            let c_bg = ctx.clone();
            let s_bg = sess.clone();
            let id_bg = item_id.to_string();
            let mk = meta_key.clone();
            let old_v = hit.value.clone();
            metacache::schedule_bg_refresh(mk.clone(), Duration::from_millis(450), move || {
                if let Ok(fresh) = c_bg.core.emby_item_detail(s_bg.to_args_with(json!({
                    "item_id": id_bg,
                    "with_children": false,
                }))) {
                    metacache::put(&mk, fresh.clone());
                    if fresh != old_v {
                        let is_fav = fresh
                            .get("is_favorite")
                            .and_then(Value::as_bool)
                            .unwrap_or(false);
                        let is_played = fresh
                            .get("played")
                            .and_then(Value::as_bool)
                            .unwrap_or(false);
                        let runtime = fresh
                            .get("runtime_secs")
                            .and_then(Value::as_f64)
                            .unwrap_or(0.0);
                        let resume = fresh
                            .get("resume_secs")
                            .and_then(Value::as_f64)
                            .unwrap_or(0.0);
                        let progress = if runtime > 0.0 && resume > 0.0 {
                            (resume / runtime).clamp(0.0, 1.0) as f32
                        } else {
                            0.0
                        };
                        let ui_w = c_bg.ui.clone();
                        let want_id = id_bg;
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ui) = ui_w.upgrade() {
                                if ui.get_detail_item_id().as_str() == want_id {
                                    ui.set_detail_is_favorite(is_fav);
                                    ui.set_detail_is_played(is_played);
                                    ui.set_detail_progress(progress);
                                }
                            }
                        });
                    }
                }
            });
        }
        return Ok(hit.value);
    }
    match ctx.core.emby_item_detail(sess.to_args_with(json!({
        "item_id": item_id,
        "with_children": false,
    }))) {
        Ok(v) => {
            metacache::put(&meta_key, v.clone());
            Ok(v)
        }
        Err(e) => Err(e.advice().to_string()),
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
    if let Ok(mut srcs) = ctx.detail_media_sources.write() {
        srcs.clear();
    }
    if let Ok(mut fnm) = ctx.detail_file_name.write() {
        fnm.clear();
    }

    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let id_ui = item_id.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_detail_scroll_y(0.0);
            ui.set_detail_item_id(id_ui.into());
            ui.set_detail_play_target_id("".into());
            ui.set_detail_trailer_url("".into());
            ui.set_detail_loading(true);
            ui.set_detail_has_poster(false);
            ui.set_detail_has_backdrop(false);
            ui.set_detail_backdrop_dark(ui.get_dark_theme());
            ui.set_detail_has_logo(false);
            ui.set_detail_logo_aspect(2.5);
            ui.set_detail_series_id("".into());
            ui.set_detail_series_name("".into());
            ui.set_detail_episode_badge("".into());
            ui.set_detail_title("".into());
            ui.set_detail_original_title("".into());
            ui.set_detail_tagline("".into());
            ui.set_detail_overview("".into());
            ui.set_detail_overview_long(false);
            ui.set_detail_year("".into());
            ui.set_detail_official_rating("".into());
            ui.set_detail_status("".into());
            ui.set_detail_rating("".into());
            ui.set_detail_duration("".into());
            ui.set_detail_genres("".into());
            ui.set_detail_genre_tags(ModelRc::from(Rc::new(VecModel::<SharedString>::default())));
            ui.set_detail_directors("".into());
            ui.set_detail_studios("".into());
            ui.set_detail_tags("".into());
            ui.set_detail_progress(0.0);
            ui.set_detail_tech_summary("".into());
            ui.set_detail_active_line_label("".into());
            ui.set_detail_active_version_label("".into());
            ui.set_detail_active_audio_label("自动 (按设置偏好)".into());
            ui.set_detail_active_sub_label("自动 (按设置偏好)".into());
            ui.set_detail_active_season("".into());
            ui.set_detail_active_season_name("".into());
            ui.set_detail_spec_badges(ModelRc::from(Rc::new(VecModel::<MediaSpecBadge>::default())));
            ui.set_detail_media_info(ModelRc::from(Rc::new(VecModel::<MediaInfoBlock>::default())));
            ui.set_detail_media_versions(ModelRc::from(Rc::new(
                VecModel::<StreamChoiceData>::default(),
            )));
            ui.set_detail_audio_choices(ModelRc::from(Rc::new(
                VecModel::<StreamChoiceData>::default(),
            )));
            ui.set_detail_subtitle_choices(ModelRc::from(Rc::new(
                VecModel::<StreamChoiceData>::default(),
            )));
            ui.set_detail_lines(ModelRc::from(Rc::new(
                VecModel::<StreamChoiceData>::default(),
            )));
            ui.set_detail_lines_error("".into());
            ui.set_detail_seasons(ModelRc::from(Rc::new(VecModel::<SeasonItemData>::default())));
            ui.set_detail_episodes(ModelRc::from(Rc::new(
                VecModel::<EpisodeItemData>::default(),
            )));
            ui.set_detail_cast(ModelRc::from(Rc::new(VecModel::<PersonItemData>::default())));
            ui.set_detail_similar(to_slint_model(Vec::new()));
            ui.set_detail_collection_movies(to_slint_model(Vec::new()));
            ui.set_detail_collection_series(to_slint_model(Vec::new()));
            ui.set_detail_dl_modal_open(false);
            ui.set_detail_dl_selected_count(0);
            ui.set_detail_dl_episodes(ModelRc::from(Rc::new(
                VecModel::<DownloadPickEpisodeData>::default(),
            )));
        }
    });
    if let Ok(mut g) = ctx.detail_season_episodes.write() {
        g.clear();
    }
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
    load_detail_lines(&ctx, sess.canonical_server());

    std::thread::spawn(move || {
        let initial = match fetch_detail_cached(&ctx, &sess, &item_id) {
            Ok(v) => v,
            Err(msg) => {
                ctx.toast(msg, true);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_detail_loading(false);
                    }
                });
                return;
            }
        };

        // 统一详情页架构：彻底取消独立的「集详情页」。
        // 从首页继续观看/搜索/日历点进单集时，自动定位到其所属父剧集详情页，并聚焦该季与该集。
        let mut focus_episode_id: Option<String> = None;
        let mut focus_season_id: Option<String> = None;
        let mut effective_item_id = item_id.clone();
        let d = if str_field(&initial, "type_") == "Episode" {
            let sid = str_field(&initial, "series_id");
            let seas_id = str_field(&initial, "season_id");
            if !sid.is_empty() {
                if let Ok(series_d) = fetch_detail_cached(&ctx, &sess, &sid) {
                    focus_episode_id = Some(item_id.clone());
                    if !seas_id.is_empty() {
                        focus_season_id = Some(seas_id);
                    }
                    effective_item_id = sid;
                    series_d
                } else {
                    initial
                }
            } else {
                initial
            }
        } else {
            initial
        };

        let title = str_field(&d, "name");
        let raw_original_title = str_field(&d, "original_title");
        let original_title = if !raw_original_title.is_empty()
            && !raw_original_title.eq_ignore_ascii_case(&title)
        {
            raw_original_title
        } else {
            String::new()
        };
        let tagline = str_field(&d, "tagline");
        let official_rating = str_field(&d, "official_rating");
        let status = format_status_label(&str_field(&d, "status"));
        let file_name = str_field(&d, "file_name");
        if let Ok(mut fnm) = ctx.detail_file_name.write() {
            *fnm = file_name;
        }

        let raw_type = str_field(&d, "type_");
        let item_type = match raw_type.as_str() {
            "Series" => "Series".to_string(),
            "BoxSet" => "BoxSet".to_string(),
            _ => "Movie".to_string(),
        };
        if let Ok(mut t) = ctx.detail_item_type.write() {
            *t = item_type.clone();
        }

        let overview = str_field(&d, "overview");
        let overview_long = overview.chars().count() > 110;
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
        let progress = if runtime > 0.0 && resume > 0.0 {
            (resume / runtime).clamp(0.0, 1.0) as f32
        } else {
            0.0
        };
        let duration_text = format_duration_text(runtime);

        // 合并去重类型与标签，直接作为简介上方清爽芯片展示
        let mut genre_tags_vec: Vec<SharedString> = Vec::new();
        let mut seen_tags = std::collections::HashSet::<String>::new();
        if let Some(arr) = d.get("genres").and_then(Value::as_array) {
            for s in arr.iter().filter_map(Value::as_str) {
                let t = s.trim();
                if !t.is_empty() && seen_tags.insert(t.to_lowercase()) && genre_tags_vec.len() < 8 {
                    genre_tags_vec.push(SharedString::from(t));
                }
            }
        }
        if let Some(arr) = d.get("tags").and_then(Value::as_array) {
            for s in arr.iter().filter_map(Value::as_str) {
                let t = s.trim();
                if !t.is_empty() && seen_tags.insert(t.to_lowercase()) && genre_tags_vec.len() < 8 {
                    genre_tags_vec.push(SharedString::from(t));
                }
            }
        }
        let genres = d
            .get("genres")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .take(5)
                    .collect::<Vec<_>>()
                    .join(" · ")
            })
            .unwrap_or_default();
        let studios = d
            .get("studios")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(|s| {
                        s.get("name")
                            .and_then(Value::as_str)
                            .or_else(|| s.as_str())
                    })
                    .filter(|s| !s.is_empty())
                    .take(4)
                    .collect::<Vec<_>>()
                    .join(" · ")
            })
            .unwrap_or_default();
        let tags = d
            .get("tags")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .take(6)
                    .collect::<Vec<_>>()
                    .join(" · ")
            })
            .unwrap_or_default();
        let directors = d
            .get("people")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter(|p| str_field(p, "type_").eq_ignore_ascii_case("Director"))
                    .map(|p| str_field(p, "name"))
                    .filter(|s| !s.is_empty())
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
        let direct_poster_url = str_field(&d, "poster_url");
        let direct_backdrop_url = str_field(&d, "backdrop_url");
        let direct_logo_url = str_field(&d, "logo_url");
        let uhd_resume_id = str_field(&d, "resume_item_id");
        let uhd_next_id = str_field(&d, "next_up_item_id");
        let uhd_next_label = str_field(&d, "next_up_label");

        // #68: 多 CD / 多分段电影(additional_parts len > 1)复用到分集卡片区展示
        let (mut movie_parts_dtos, movie_parts_urls) = if let Some(parts) = d
            .get("additional_parts")
            .and_then(Value::as_array)
            .filter(|a| a.len() > 1)
        {
            parse_movie_parts(parts, &sess.server, &effective_item_id)
        } else {
            (Vec::new(), Vec::new())
        };
        let movie_part_target = if !movie_parts_dtos.is_empty() {
            store_episode_meta(&ctx, &movie_parts_dtos);
            pick_and_mark_episode(&mut movie_parts_dtos, Some(&effective_item_id))
        } else {
            None
        };
        let (people_dtos, people_urls) = parse_people(d.get("people"), &sess.server);

        let play_cta = if let Some((_, ref cta)) = movie_part_target {
            cta.clone()
        } else if !uhd_next_label.is_empty() {
            uhd_next_label.clone()
        } else if resume > 10.0 {
            let mins = (resume as u64) / 60;
            let secs = (resume as u64) % 60;
            format!("继续播放 · {mins:02}:{secs:02}")
        } else {
            "立即播放".to_string()
        };
        let initial_target_id = movie_part_target
            .as_ref()
            .map(|(id, _)| id.clone())
            .unwrap_or_else(|| {
                if !uhd_resume_id.is_empty() {
                    uhd_resume_id.clone()
                } else if !uhd_next_id.is_empty() {
                    uhd_next_id.clone()
                } else if item_type == "Movie" {
                    effective_item_id.clone()
                } else {
                    String::new()
                }
            });

        // 预查海报/背景/Logo/演职员/多段视频内存缓存（含低档位零闪烁预览），首帧同步上屏
        let p_url = if has_primary || !direct_poster_url.is_empty() {
            if !direct_poster_url.is_empty() {
                direct_poster_url.clone()
            } else if sess.is_uhd() || sess.is_scrapable() {
                String::new()
            } else {
                images::emby_image_url(&sess.server, &effective_item_id, "Primary")
            }
        } else {
            String::new()
        };
        let pre_poster = if !p_url.is_empty() {
            images::try_cached_best(&p_url, 520)
        } else {
            None
        };
        let poster_exact = pre_poster.as_ref().is_some_and(CachedMatch::is_exact);
        let pre_poster_img = pre_poster.map(CachedMatch::into_image);

        let bg_url = if !direct_backdrop_url.is_empty() {
            direct_backdrop_url.clone()
        } else if !direct_poster_url.is_empty() {
            direct_poster_url.clone()
        } else if sess.is_uhd() || sess.is_scrapable() {
            String::new()
        } else if has_backdrop {
            images::emby_image_url(&sess.server, &effective_item_id, "Backdrop")
        } else {
            images::emby_image_url(&sess.server, &effective_item_id, "Primary")
        };
        let pre_bg = if !bg_url.is_empty() {
            images::try_cached_best(&bg_url, 1440)
        } else {
            None
        };
        let bg_exact = pre_bg.as_ref().is_some_and(CachedMatch::is_exact);
        let pre_bg_img = pre_bg.map(CachedMatch::into_image);
        let pre_bg_dark = pre_bg_img.as_ref().map(|d| d.hero_region_is_dark());

        let logo_url = if !direct_logo_url.is_empty() {
            direct_logo_url.clone()
        } else if sess.is_uhd() || sess.is_scrapable() {
            String::new()
        } else {
            images::emby_image_url(&sess.server, &effective_item_id, "Logo")
        };
        let pre_logo = if !logo_url.is_empty() {
            images::try_cached_best(&logo_url, 600)
        } else {
            None
        };
        let logo_exact = pre_logo.as_ref().is_some_and(CachedMatch::is_exact);
        let pre_logo_prepared = pre_logo.map(|m| m.into_image().prepare_clearlogo());

        let (prefilled_parts, missing_parts_urls) =
            prefill_episodes(movie_parts_dtos, movie_parts_urls);
        let (prefilled_people, missing_people_urls) = prefill_people(people_dtos, people_urls);

        let ui_weak = ctx.ui.clone();
        let eff_id_ui = effective_item_id.clone();
        let it_ui = item_type.clone();
        let target_ui = initial_target_id.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_detail_item_id(eff_id_ui.into());
                ui.set_detail_item_type(it_ui.into());
                ui.set_detail_play_target_id(target_ui.into());
                ui.set_detail_title(title.into());
                ui.set_detail_original_title(original_title.into());
                ui.set_detail_tagline(tagline.into());
                ui.set_detail_year(year.into());
                ui.set_detail_official_rating(official_rating.into());
                ui.set_detail_status(status.into());
                ui.set_detail_rating(rating.into());
                ui.set_detail_duration(duration_text.into());
                ui.set_detail_genres(genres.into());
                ui.set_detail_genre_tags(ModelRc::from(Rc::new(VecModel::from(genre_tags_vec))));
                ui.set_detail_directors(directors.into());
                ui.set_detail_studios(studios.into());
                ui.set_detail_tags(tags.into());
                ui.set_detail_progress(progress);
                ui.set_detail_overview(overview.into());
                ui.set_detail_overview_long(overview_long);
                ui.set_detail_trailer_url(trailer_url.into());
                ui.set_detail_is_favorite(is_fav);
                ui.set_detail_is_played(is_played);
                ui.set_detail_play_cta(play_cta.into());
                if let Some(dec) = pre_poster_img {
                    ui.set_detail_poster(dec.to_slint());
                    ui.set_detail_has_poster(true);
                }
                if let Some(dec) = pre_bg_img {
                    ui.set_detail_backdrop(dec.to_slint());
                    if let Some(is_dark) = pre_bg_dark {
                        ui.set_detail_backdrop_dark(is_dark);
                    }
                    ui.set_detail_has_backdrop(true);
                }
                if let Some((dec, aspect)) = pre_logo_prepared {
                    ui.set_detail_logo(dec.to_slint());
                    ui.set_detail_logo_aspect(aspect);
                    ui.set_detail_has_logo(true);
                }
                if !prefilled_parts.is_empty() {
                    ui.set_detail_episodes(build_prefilled_episodes(prefilled_parts));
                }
                ui.set_detail_cast(build_prefilled_people(prefilled_people));
                ui.set_detail_loading(false);
            }
        });

        if images::current_generation(Scope::Detail) != detail_gen {
            return;
        }

        // 1) 主海报（未精确命中高清档位时再后台拉取/升级清晰度）
        if !p_url.is_empty() && !poster_exact {
            let ui_w = ctx.ui.clone();
            let want = effective_item_id.clone();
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

        // 2) 顶部通栏 Backdrop（未精确命中高清档位时再后台拉取/升级）
        if !bg_url.is_empty() && !bg_exact {
            let ui_w_bg = ctx.ui.clone();
            let want_bg = effective_item_id.clone();
            images::load_with_priority(
                &ctx.core,
                Scope::Detail,
                Priority::Hero,
                bg_url,
                1440,
                move |decoded| {
                    let is_dark = decoded.hero_region_is_dark();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w_bg.upgrade() {
                            if ui.get_detail_item_id().as_str() == want_bg {
                                ui.set_detail_backdrop(decoded.to_slint());
                                ui.set_detail_backdrop_dark(is_dark);
                                ui.set_detail_has_backdrop(true);
                            }
                        }
                    });
                },
            );
        }

        // 3) ClearLogo 艺术字（无 Logo 时负缓存静默）
        if !logo_url.is_empty() && !logo_exact {
            let ui_w_logo = ctx.ui.clone();
            let want_logo = effective_item_id.clone();
            images::load_with_priority(
                &ctx.core,
                Scope::Detail,
                Priority::Primary,
                logo_url,
                600,
                move |decoded| {
                    let (trimmed, aspect) = decoded.prepare_clearlogo();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w_logo.upgrade() {
                            if ui.get_detail_item_id().as_str() == want_logo {
                                ui.set_detail_logo(trimmed.to_slint());
                                ui.set_detail_logo_aspect(aspect);
                                ui.set_detail_has_logo(true);
                            }
                        }
                    });
                },
            );
        }

        if !missing_parts_urls.is_empty() {
            patch_episode_thumbs(&ctx, missing_parts_urls);
        }
        if !missing_people_urls.is_empty() {
            patch_people_avatars(&ctx, missing_people_urls);
        }

        // 按内容类型加载专属数据：
        if item_type == "BoxSet" {
            load_boxset_items(&ctx, &sess, &effective_item_id);
        } else if item_type == "Series" {
            if !load_series_content(
                &ctx,
                &sess,
                &effective_item_id,
                &direct_poster_url,
                focus_season_id.as_deref(),
                focus_episode_id.as_deref(),
                detail_gen,
            ) {
                return;
            }
        } else {
            // Movie：加载片源版本、画质规格徽章、音轨/字幕预选与底部媒体信息 + 静默预热
            let target_id = if !initial_target_id.is_empty() {
                initial_target_id
            } else {
                effective_item_id.clone()
            };
            bind_tracks_to_item(&ctx, &target_id);
            load_media_specs_and_streams(&ctx, &sess, &target_id);
            let _ = ctx.core.prefs_preload_item(json!({ "item_id": target_id }));
        }

        load_similar_items(&ctx, &sess, &effective_item_id, detail_gen);
    });
}

fn load_boxset_items(ctx: &AppCtx, sess: &crate::core::Session, effective_item_id: &str) {
    let col_key = format!("{}|col:{effective_item_id}", sess.cache_scope());
    let col_val = if let Some(hit) = metacache::get(&col_key, DETAIL_COL_FRESH) {
        if !hit.is_fresh {
            let c_bg = ctx.clone();
            let s_bg = sess.clone();
            let cid_bg = effective_item_id.to_string();
            let ck = col_key.clone();
            metacache::schedule_bg_refresh(ck.clone(), Duration::from_millis(800), move || {
                if let Ok(fresh) = c_bg
                    .core
                    .emby_collection_items(s_bg.to_args_with(json!({ "item_id": cid_bg })))
                {
                    metacache::put(&ck, fresh);
                }
            });
        }
        Some(hit.value)
    } else if let Ok(v) = ctx
        .core
        .emby_collection_items(sess.to_args_with(json!({ "item_id": effective_item_id })))
    {
        metacache::put(&col_key, v.clone());
        Some(v)
    } else {
        None
    };
    if let Some(col_val) = col_val {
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
        let (pre_m, miss_m) = split_prefilled_posters(movies, m_urls, 330);
        let (pre_s, miss_s) = split_prefilled_posters(series, s_urls, 330);
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_detail_collection_movies(build_prefilled_model(pre_m));
                ui.set_detail_collection_series(build_prefilled_model(pre_s));
            }
        });
        if !miss_m.is_empty() {
            patch_model_poster_scoped(
                ctx.ui.clone(),
                Scope::Detail,
                Priority::Normal,
                miss_m,
                &ctx.core,
                330,
                |ui| ui.get_detail_collection_movies(),
            );
        }
        if !miss_s.is_empty() {
            patch_model_poster_scoped(
                ctx.ui.clone(),
                Scope::Detail,
                Priority::Low,
                miss_s,
                &ctx.core,
                330,
                |ui| ui.get_detail_collection_series(),
            );
        }
    }
}

fn load_similar_items(
    ctx: &AppCtx,
    sess: &crate::core::Session,
    effective_item_id: &str,
    detail_gen: u64,
) {
    // 更多类似内容（缓存秒开 + 预填已缓存海报 + 过期后台慢拉更新）
    let sim_key = format!("{}|similar:{effective_item_id}", sess.cache_scope());
    let sim_val_opt = if let Some(hit) = metacache::get(&sim_key, DETAIL_SIMILAR_FRESH) {
        if !hit.is_fresh {
            let c_bg = ctx.clone();
            let s_bg = sess.clone();
            let id_bg = effective_item_id.to_string();
            let sk = sim_key.clone();
            metacache::schedule_bg_refresh(sk.clone(), Duration::from_millis(1000), move || {
                if let Ok(fresh) = c_bg
                    .core
                    .emby_similar_items(s_bg.to_args_with(json!({ "item_id": id_bg, "limit": 12 })))
                {
                    metacache::put(&sk, fresh);
                }
            });
        }
        Some(hit.value)
    } else if let Ok(v) = ctx
        .core
        .emby_similar_items(sess.to_args_with(json!({ "item_id": effective_item_id, "limit": 12 })))
    {
        metacache::put(&sim_key, v.clone());
        Some(v)
    } else {
        None
    };
    if let Some(sim_val) = sim_val_opt {
        if images::current_generation(Scope::Detail) != detail_gen {
            return;
        }
        let (sim_items, sim_urls) = json_array_to_media_items(&sim_val, &sess.server, false);
        let (pre_sim, miss_sim) = split_prefilled_posters(sim_items, sim_urls, 330);
        let ui_weak = ctx.ui.clone();
        let want_sim = effective_item_id.to_string();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                if ui.get_detail_item_id().as_str() == want_sim {
                    ui.set_detail_similar(build_prefilled_model(pre_sim));
                }
            }
        });
        if !miss_sim.is_empty() {
            patch_model_poster_scoped(
                ctx.ui.clone(),
                Scope::Detail,
                Priority::Low,
                miss_sim,
                &ctx.core,
                330,
                |ui| ui.get_detail_similar(),
            );
        }
    }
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
