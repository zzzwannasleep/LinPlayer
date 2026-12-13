use std::fs;
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Map, Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, CachedMatch, Priority, Scope};
use crate::core::metacache;
use crate::{LibraryViewData, LocalFileEntry, MediaItemData, win_chrome};

use super::{
    AppCtx, build_prefilled_model, json_array_to_media_items, patch_model_poster_scoped,
    split_prefilled_posters, str_field,
};

const LIB_COUNTS_FRESH: Duration = Duration::from_secs(300);
const LIB_VIEWS_FRESH: Duration = Duration::from_secs(300);
const LIB_FILTERS_FRESH: Duration = Duration::from_secs(600);
const LIB_PAGE0_FRESH: Duration = Duration::from_secs(180);

fn format_counts_summary(c: &Value) -> String {
    let movies = c
        .get("movie")
        .or_else(|| c.get("movie_count"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let series = c
        .get("series")
        .or_else(|| c.get("series_count"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let eps = c
        .get("episode")
        .or_else(|| c.get("episode_count"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let mut parts = Vec::new();
    if movies > 0 {
        parts.push(format!("{movies} 部电影"));
    }
    if series > 0 {
        parts.push(format!("{series} 部剧集"));
    }
    if eps > 0 {
        parts.push(format!("{eps} 集"));
    }
    parts.join(" · ")
}

#[derive(Clone)]
struct LibraryViewDto {
    id: String,
    name: String,
    collection_type: String,
    blocked: bool,
}

impl LibraryViewDto {
    fn into_slint(self, cached_cover: Option<images::DecodedImage>) -> LibraryViewData {
        let (cover, has_cover) = match cached_cover {
            Some(d) => (d.to_slint(), true),
            None => (Image::default(), false),
        };
        LibraryViewData {
            id: SharedString::from(self.id),
            name: SharedString::from(self.name),
            collection_type: SharedString::from(self.collection_type),
            blocked: self.blocked,
            cover,
            has_cover,
        }
    }
}

/// 单独刷新全库数量统计（缓存优先 + 后台慢拉更新）。
pub fn load_counts_only(ctx: &AppCtx) {
    load_counts_inner(ctx, false);
}

pub fn load_counts_only_force(ctx: &AppCtx) {
    load_counts_inner(ctx, true);
}

fn load_counts_inner(ctx: &AppCtx, force: bool) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let counts_key = format!("{}|home:counts", sess.cache_scope());
    let ctx_c = ctx.clone();
    std::thread::spawn(move || {
        if !force {
            if let Some(hit) = metacache::get(&counts_key, LIB_COUNTS_FRESH) {
                let summary = format_counts_summary(&hit.value);
                let ui_weak = ctx_c.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_library_counts_text(summary.into());
                    }
                });
                if !hit.is_fresh {
                    let c_bg = ctx_c.clone();
                    let s_bg = sess.clone();
                    let ck = counts_key.clone();
                    let old_v = hit.value;
                    metacache::schedule_bg_refresh(ck.clone(), Duration::from_millis(900), move || {
                        if let Ok(fresh) = c_bg.core.emby_counts(s_bg.to_args()) {
                            metacache::put(&ck, fresh.clone());
                            if fresh != old_v {
                                let summary = format_counts_summary(&fresh);
                                let ui_weak = c_bg.ui.clone();
                                let _ = slint::invoke_from_event_loop(move || {
                                    if let Some(ui) = ui_weak.upgrade() {
                                        ui.set_library_counts_text(summary.into());
                                    }
                                });
                            }
                        }
                    });
                }
                return;
            }
        }
        if let Ok(c) = ctx_c.core.emby_counts(sess.to_args()) {
            metacache::put(&counts_key, c.clone());
            let summary = format_counts_summary(&c);
            let ui_weak = ctx_c.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_library_counts_text(summary.into());
                }
            });
        }
    });
}

fn apply_views_value(
    ctx: &AppCtx,
    sess: &crate::core::Session,
    v: &Value,
    blocked_ids: &std::collections::HashSet<String>,
) {
    let mut all_views: Vec<(LibraryViewDto, Option<images::DecodedImage>)> = Vec::new();
    let mut visible_views: Vec<(LibraryViewDto, Option<images::DecodedImage>)> = Vec::new();
    let mut cover_targets: Vec<(usize, Option<usize>, String)> = Vec::new();

    if let Some(arr) = v.as_array() {
        for item in arr {
            let id = str_field(item, "id");
            let name = str_field(item, "name");
            let ctype = str_field(item, "collection_type");
            let blocked = item.get("blocked").and_then(Value::as_bool).unwrap_or(false)
                || blocked_ids.contains(&id);
            let direct_cover = str_field(item, "poster_url");
            let cover_url = if !direct_cover.is_empty() {
                direct_cover
            } else if sess.is_uhd() {
                String::new()
            } else {
                images::emby_image_url(&sess.server, &id, "Primary")
            };

            let (cached_cov, need_fetch) = if cover_url.is_empty() {
                (None, false)
            } else {
                match images::try_cached_best(&cover_url, 360) {
                    Some(CachedMatch::Exact(dec)) => (Some(dec.to_rounded_landscape_card()), false),
                    Some(CachedMatch::Preview(dec)) => (Some(dec.to_rounded_landscape_card()), true),
                    None => (None, true),
                }
            };

            let idx_all = all_views.len();
            let dto = LibraryViewDto {
                id,
                name,
                collection_type: ctype,
                blocked,
            };
            let idx_vis = if !blocked {
                let vi = visible_views.len();
                visible_views.push((dto.clone(), cached_cov.clone()));
                Some(vi)
            } else {
                None
            };
            all_views.push((dto, cached_cov));
            if need_fetch {
                cover_targets.push((idx_all, idx_vis, cover_url));
            }
        }
    }

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let list_lib: Vec<LibraryViewData> = all_views
                .into_iter()
                .map(|(dto, cov)| dto.into_slint(cov))
                .collect();
            let list_home: Vec<LibraryViewData> = visible_views
                .into_iter()
                .map(|(dto, cov)| dto.into_slint(cov))
                .collect();
            ui.set_library_views(ModelRc::from(Rc::new(VecModel::from(list_lib))));
            ui.set_home_libraries(ModelRc::from(Rc::new(VecModel::from(list_home))));
            ui.set_library_loading(false);
        }
    });

    if !cover_targets.is_empty() {
        let cover_urls: Vec<(usize, String)> = cover_targets
            .iter()
            .enumerate()
            .map(|(k, (_, _, u))| (k, u.clone()))
            .collect();
        let cover_map: Vec<(usize, Option<usize>)> = cover_targets
            .into_iter()
            .map(|(a, v, _)| (a, v))
            .collect();
        let ui_weak_cov = ctx.ui.clone();
        images::batch_load_for_indices_scoped(
            &ctx.core,
            Scope::Library,
            Priority::Primary,
            cover_urls,
            360,
            move |k, decoded| {
                let Some(&(all_idx, vis_idx)) = cover_map.get(k) else {
                    return;
                };
                let rounded = decoded.to_rounded_landscape_card();
                let ui_weak = ui_weak_cov.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        let img = rounded.to_slint();
                        if let Some(vm) = ui
                            .get_library_views()
                            .as_any()
                            .downcast_ref::<VecModel<LibraryViewData>>()
                        {
                            if let Some(mut row) = vm.row_data(all_idx) {
                                row.cover = img.clone();
                                row.has_cover = true;
                                vm.set_row_data(all_idx, row);
                            }
                        }
                        if let Some(vi) = vis_idx {
                            if let Some(vm) = ui
                                .get_home_libraries()
                                .as_any()
                                .downcast_ref::<VecModel<LibraryViewData>>()
                            {
                                if let Some(mut row) = vm.row_data(vi) {
                                    row.cover = img;
                                    row.has_cover = true;
                                    vm.set_row_data(vi, row);
                                }
                            }
                        }
                    }
                });
            },
        );
    }
}

/// 刷新媒体库封面列表 + 全库数量统计（缓存优先秒开 + 后台慢拉更新）:
/// - 媒体库总览页拿全量(include_blocked: true, 方便解除屏蔽, UI_PC.md §7.2)
/// - 首页媒体库横条只显示未屏蔽的库
pub fn load_views_only(ctx: &AppCtx) {
    load_views_inner(ctx, false);
}

pub fn load_views_only_force(ctx: &AppCtx) {
    load_views_inner(ctx, true);
}

fn load_views_inner(ctx: &AppCtx, force: bool) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let lib_gen = images::begin_scope(Scope::Library);
    let ctx = ctx.clone();
    let views_key = format!("{}|home:views", sess.cache_scope());

    // 1. 全库数量统计
    if force {
        load_counts_only_force(&ctx);
    } else {
        load_counts_only(&ctx);
    }

    // 2. 拉取全量媒体库(含已屏蔽标记) + 16:9 封面图（命中缓存秒开 + 预填已缓存封面）
    std::thread::spawn(move || {
        let blocked_ids: std::collections::HashSet<String> = ctx
            .core
            .emby_blocked_list(json!({}))
            .ok()
            .and_then(|v| {
                v.as_array().map(|arr| {
                    arr.iter()
                        .map(|it| str_field(it, "id"))
                        .filter(|s| !s.is_empty())
                        .collect()
                })
            })
            .unwrap_or_default();

        if !force {
            if let Some(hit) = metacache::get(&views_key, LIB_VIEWS_FRESH) {
                if images::current_generation(Scope::Library) != lib_gen {
                    return;
                }
                apply_views_value(&ctx, &sess, &hit.value, &blocked_ids);
                if !hit.is_fresh {
                    let c_bg = ctx.clone();
                    let s_bg = sess.clone();
                    let vk = views_key.clone();
                    let old_v = hit.value;
                    let blocked_bg = blocked_ids;
                    metacache::schedule_bg_refresh(vk.clone(), Duration::from_millis(600), move || {
                        if let Ok(fresh) = c_bg
                            .core
                            .emby_views(s_bg.to_args_with(json!({ "include_blocked": true })))
                        {
                            metacache::put(&vk, fresh.clone());
                            if fresh != old_v
                                && images::current_generation(Scope::Library) == lib_gen
                            {
                                apply_views_value(&c_bg, &s_bg, &fresh, &blocked_bg);
                            }
                        }
                    });
                }
                return;
            }
        }

        let Ok(v) = ctx
            .core
            .emby_views(sess.to_args_with(json!({ "include_blocked": true })))
        else {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_library_loading(false);
                }
            });
            return;
        };
        metacache::put(&views_key, v.clone());
        if images::current_generation(Scope::Library) != lib_gen {
            return;
        }
        apply_views_value(&ctx, &sess, &v, &blocked_ids);
    });
}

pub fn open_overview(ctx: &AppCtx) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let already_has_views = ui.get_library_views().row_count() > 0;
            ui.set_library_active_view("".into());
            ui.set_library_active_name("".into());
            ui.set_library_local_dir("".into());
            ui.set_library_active_genre("".into());
            ui.set_library_active_year("".into());
            ui.set_library_active_tag("".into());
            ui.set_library_played_filter("all".into());
            ui.set_library_rating_min(0);
            // 已有媒体库视图时直接秒显，不再闪烁 Loading
            if !already_has_views {
                ui.set_library_loading(true);
            }
        }
    });
    load_views_only(ctx);
}

fn apply_filters_to_ui(ctx: &AppCtx, f: &Value) {
    let genres: Vec<SharedString> = f
        .get("genres")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .take(24)
                .map(SharedString::from)
                .collect()
        })
        .unwrap_or_default();
    let years: Vec<SharedString> = f
        .get("years")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|v| {
                    v.as_i64()
                        .map(|n| n.to_string())
                        .or_else(|| v.as_str().map(ToString::to_string))
                })
                .take(18)
                .map(SharedString::from)
                .collect()
        })
        .unwrap_or_default();
    let tags: Vec<SharedString> = f
        .get("tags")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .take(18)
                .map(SharedString::from)
                .collect()
        })
        .unwrap_or_default();
    let ui_w = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_w.upgrade() {
            ui.set_library_filter_error("".into());
            ui.set_library_genre_options(ModelRc::from(Rc::new(VecModel::from(genres))));
            ui.set_library_year_options(ModelRc::from(Rc::new(VecModel::from(years))));
            ui.set_library_tag_options(ModelRc::from(Rc::new(VecModel::from(tags))));
        }
    });
}

/// 进入某个媒体库(并发拉分面与首屏条目, 分面失败明示原因)。
pub fn open_view(ctx: &AppCtx, parent_id: String, sort_by: String) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let ui_weak = ctx.ui.clone();
    let pid_ui = parent_id.clone();
    let sort_ui = sort_by.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let mut found_name = String::new();
            let model = ui.get_library_views();
            for i in 0..model.row_count() {
                if let Some(v) = model.row_data(i) {
                    if v.id.as_str() == pid_ui {
                        found_name = v.name.to_string();
                        break;
                    }
                }
            }
            if !found_name.is_empty() {
                ui.set_library_active_name(found_name.into());
            }
            ui.set_library_local_dir("".into());
            ui.set_library_active_view(pid_ui.into());
            ui.set_library_sort_by(sort_ui.into());
            ui.set_library_scroll_y(0.0);
            ui.set_library_played_filter("all".into());
            ui.set_library_rating_min(0);
            ui.set_library_active_genre("".into());
            ui.set_library_active_year("".into());
            ui.set_library_active_tag("".into());
            ui.set_library_filter_error("".into());
            ui.set_library_genre_options(ModelRc::from(Rc::new(
                VecModel::<SharedString>::default(),
            )));
            ui.set_library_year_options(ModelRc::from(Rc::new(
                VecModel::<SharedString>::default(),
            )));
            ui.set_library_tag_options(ModelRc::from(Rc::new(
                VecModel::<SharedString>::default(),
            )));
        }
    });

    // 异步拉取该库可用分面(类型 / 年代 / 标签)：命中缓存秒开，过期后台慢拉复核
    {
        let ctx_f = ctx.clone();
        let sess_f = sess.clone();
        let pid_f = parent_id.clone();
        let filter_key = format!("{}|lib:filters:{}", sess.cache_scope(), pid_f);
        std::thread::spawn(move || {
            if let Some(hit) = metacache::get(&filter_key, LIB_FILTERS_FRESH) {
                apply_filters_to_ui(&ctx_f, &hit.value);
                if !hit.is_fresh {
                    let c_bg = ctx_f.clone();
                    let s_bg = sess_f.clone();
                    let fk = filter_key.clone();
                    let pid_bg = pid_f.clone();
                    let old_v = hit.value;
                    metacache::schedule_bg_refresh(fk.clone(), Duration::from_millis(700), move || {
                        if let Ok(fresh) = c_bg
                            .core
                            .emby_get_filters(s_bg.to_args_with(json!({ "parent_id": pid_bg })))
                        {
                            metacache::put(&fk, fresh.clone());
                            if fresh != old_v {
                                let same_view = c_bg
                                    .ui
                                    .upgrade()
                                    .map(|u| u.get_library_active_view().as_str() == pid_bg)
                                    .unwrap_or(false);
                                if same_view {
                                    apply_filters_to_ui(&c_bg, &fresh);
                                }
                            }
                        }
                    });
                }
                return;
            }
            match ctx_f
                .core
                .emby_get_filters(sess_f.to_args_with(json!({ "parent_id": pid_f })))
            {
                Ok(f) => {
                    metacache::put(&filter_key, f.clone());
                    apply_filters_to_ui(&ctx_f, &f);
                }
                Err(e) => {
                    let msg = format!("分面加载失败：{}", e.advice());
                    let ui_w = ctx_f.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w.upgrade() {
                            ui.set_library_filter_error(msg.into());
                        }
                    });
                }
            }
        });
    }

    query_page(
        ctx,
        parent_id,
        sort_by,
        "all".into(),
        0,
        String::new(),
        String::new(),
        String::new(),
        0,
        false,
    );
}

pub fn query_current(ctx: &AppCtx, start_index: usize, append: bool) {
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    let parent_id = ui.get_library_active_view().to_string();
    if parent_id.is_empty() {
        return;
    }
    let sort_by = ui.get_library_sort_by().to_string();
    let played_filter = ui.get_library_played_filter().to_string();
    let rating_min = ui.get_library_rating_min();
    let genre = ui.get_library_active_genre().to_string();
    let year = ui.get_library_active_year().to_string();
    let tag = ui.get_library_active_tag().to_string();
    query_page(
        ctx,
        parent_id,
        sort_by,
        played_filter,
        rating_min,
        genre,
        year,
        tag,
        start_index,
        append,
    );
}

#[allow(clippy::too_many_arguments)]
pub fn query_page(
    ctx: &AppCtx,
    parent_id: String,
    sort_by: String,
    played_filter: String,
    rating_min: i32,
    genre: String,
    year: String,
    tag: String,
    start_index: usize,
    append: bool,
) {
    let Some(sess) = ctx.current_session() else {
        if append {
            LIBRARY_PAGE_BUSY.store(false, std::sync::atomic::Ordering::Release);
        }
        return;
    };
    if parent_id.is_empty() {
        if append {
            LIBRARY_PAGE_BUSY.store(false, std::sync::atomic::Ordering::Release);
        }
        return;
    }
    // 切换库/筛选/排序时立刻作废上一批尚未开始的排队海报；翻页追加则保持同代
    let lib_gen = if !append {
        images::begin_scope(Scope::Library)
    } else {
        images::current_generation(Scope::Library)
    };
    let page0_key = if !append && start_index == 0 {
        Some(format!(
            "{}|lib:page0:{parent_id}|{sort_by}|{played_filter}|{rating_min}|{genre}|{year}|{tag}",
            sess.cache_scope()
        ))
    } else {
        None
    };
    let has_cached_page0 = page0_key
        .as_deref()
        .and_then(|k| metacache::get(k, LIB_PAGE0_FRESH))
        .is_some();
    let ui_weak_ld = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak_ld.upgrade() {
            if !has_cached_page0 {
                ui.set_library_loading(true);
            }
        }
    });

    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let (api_sort, sort_order) = match sort_by.as_str() {
            "SortName" | "SortNameAsc" => ("SortName", "Ascending"),
            "SortNameDesc" => ("SortName", "Descending"),
            "DateLastContentAdded" => ("DateLastContentAdded", "Descending"),
            "PremiereDate" => ("PremiereDate", "Descending"),
            "ProductionYear" => ("ProductionYear", "Descending"),
            "CommunityRating" => ("CommunityRating", "Descending"),
            _ => ("DateCreated", "Descending"),
        };

        let mut q = Map::new();
        q.insert("start_index".into(), json!(start_index));
        // 单页严格 <= 99（取 48，兼容 2/3/4/6 列整行排布且对限流服友好）
        q.insert("limit".into(), json!(48));
        q.insert("sort_by".into(), json!(api_sort));
        q.insert("sort_order".into(), json!(sort_order));
        if !genre.is_empty() {
            q.insert("genres".into(), json!([genre]));
        }
        if !tag.is_empty() {
            q.insert("tags".into(), json!([tag]));
        }
        if let Ok(y) = year.parse::<i32>() {
            q.insert("years".into(), json!([y]));
        }
        if rating_min > 0 {
            q.insert("rating_min".into(), json!(rating_min as f64));
        }
        if played_filter == "played" {
            q.insert("played".into(), json!(true));
        } else if played_filter == "unplayed" {
            q.insert("played".into(), json!(false));
        }

        let render_page0 = |c: &AppCtx, s: &crate::core::Session, v: &Value| {
            let total = v
                .get("total")
                .or_else(|| v.get("total_count"))
                .and_then(Value::as_i64)
                .unwrap_or(0) as i32;
            let (its, u) = json_array_to_media_items(v, &s.server, false);
            let loaded = its.len() as i32;
            let eff_total = if total > 0 { total } else { loaded };
            let (prefilled, missing_urls) = split_prefilled_posters(its, u, 330);
            let ui_weak = c.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_library_items(build_prefilled_model(prefilled));
                    ui.set_library_total_count(eff_total.max(loaded));
                    ui.set_library_can_load_more(loaded > 0 && loaded < eff_total);
                    ui.set_library_loading(false);
                }
            });
            if !missing_urls.is_empty() {
                patch_model_poster_scoped(
                    c.ui.clone(),
                    Scope::Library,
                    Priority::Primary,
                    missing_urls,
                    &c.core,
                    330,
                    |ui| ui.get_library_items(),
                );
            }
        };

        // 首屏查询：命中持久化缓存立刻秒开，过期则交后台慢拉队列静默复核（仅当变化且用户仍未翻页才原地更新）
        if let Some(ref pkey) = page0_key {
            if let Some(hit) = metacache::get(pkey, LIB_PAGE0_FRESH) {
                if images::current_generation(Scope::Library) != lib_gen {
                    return;
                }
                render_page0(&ctx, &sess, &hit.value);
                if !hit.is_fresh {
                    let c_bg = ctx.clone();
                    let s_bg = sess.clone();
                    let pk = pkey.clone();
                    let pid_bg = parent_id.clone();
                    let q_bg = q.clone();
                    let old_v = hit.value;
                    metacache::schedule_bg_refresh(pk.clone(), Duration::from_millis(550), move || {
                        if let Ok(fresh) = c_bg.core.emby_list_items_page(s_bg.to_args_with(json!({
                            "parent_id": pid_bg,
                            "query": Value::Object(q_bg),
                        }))) {
                            metacache::put(&pk, fresh.clone());
                            if fresh != old_v
                                && images::current_generation(Scope::Library) == lib_gen
                            {
                                // 仅当用户还未翻到第 2 页以上时平滑更新首屏，避免打断下翻滚动位置
                                let still_page0 = c_bg
                                    .ui
                                    .upgrade()
                                    .map(|u| u.get_library_items().row_count() <= 48)
                                    .unwrap_or(false);
                                if still_page0 {
                                    let total = fresh
                                        .get("total")
                                        .or_else(|| fresh.get("total_count"))
                                        .and_then(Value::as_i64)
                                        .unwrap_or(0) as i32;
                                    let (its, u) = json_array_to_media_items(&fresh, &s_bg.server, false);
                                    let loaded = its.len() as i32;
                                    let eff_total = if total > 0 { total } else { loaded };
                                    let (prefilled, missing_urls) =
                                        split_prefilled_posters(its, u, 330);
                                    let ui_weak = c_bg.ui.clone();
                                    let _ = slint::invoke_from_event_loop(move || {
                                        if let Some(ui) = ui_weak.upgrade() {
                                            ui.set_library_items(build_prefilled_model(prefilled));
                                            ui.set_library_total_count(eff_total.max(loaded));
                                            ui.set_library_can_load_more(loaded > 0 && loaded < eff_total);
                                        }
                                    });
                                    if !missing_urls.is_empty() {
                                        patch_model_poster_scoped(
                                            c_bg.ui.clone(),
                                            Scope::Library,
                                            Priority::Primary,
                                            missing_urls,
                                            &c_bg.core,
                                            330,
                                            |ui| ui.get_library_items(),
                                        );
                                    }
                                }
                            }
                        }
                    });
                }
                return;
            }
        }

        let res = ctx.core.emby_list_items_page(sess.to_args_with(json!({
            "parent_id": parent_id,
            "query": Value::Object(q),
        })));
        if images::current_generation(Scope::Library) != lib_gen {
            LIBRARY_PAGE_BUSY.store(false, std::sync::atomic::Ordering::Release);
            return;
        }

        let (prefilled, shifted_missing, total, failed) = match res {
            Ok(v) => {
                if let Some(ref pkey) = page0_key {
                    metacache::put(pkey, v.clone());
                }
                let total = v
                    .get("total")
                    .or_else(|| v.get("total_count"))
                    .and_then(Value::as_i64)
                    .unwrap_or(0) as i32;
                let (its, u) = json_array_to_media_items(&v, &sess.server, false);
                let eff_total = if total > 0 {
                    total
                } else {
                    (start_index + its.len()) as i32
                };
                let (pre, miss) = split_prefilled_posters(its, u, 330);
                let base_offset = if append { start_index } else { 0 };
                let shifted: Vec<(usize, String)> = miss
                    .into_iter()
                    .map(|(i, url)| (base_offset + i, url))
                    .collect();
                (pre, shifted, eff_total, false)
            }
            Err(e) => {
                // 失败（含 429 限流）设置 6 秒退避冷却，防止滚动触底无限循环重试
                if let Ok(mut until) = LIBRARY_BACKOFF_UNTIL.lock() {
                    *until = Some(std::time::Instant::now() + std::time::Duration::from_secs(6));
                }
                ctx.toast(e.advice(), true);
                (Vec::new(), Vec::new(), 0, true)
            }
        };

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                if append {
                    if !failed {
                        let cur = ui.get_library_items();
                        if let Some(vm) = cur.as_any().downcast_ref::<VecModel<MediaItemData>>() {
                            let added = prefilled.len();
                            for (dto, dec) in prefilled {
                                let mut row = dto.into_slint();
                                if let Some(d) = dec {
                                    row.poster = d.to_slint();
                                    row.has_poster = true;
                                }
                                vm.push(row);
                            }
                            let loaded = vm.row_count() as i32;
                            ui.set_library_total_count(total.max(loaded));
                            ui.set_library_can_load_more(added > 0 && loaded < total);
                        }
                    }
                } else if !failed {
                    let loaded = prefilled.len() as i32;
                    ui.set_library_items(build_prefilled_model(prefilled));
                    ui.set_library_total_count(total.max(loaded));
                    ui.set_library_can_load_more(loaded > 0 && loaded < total);
                }
                ui.set_library_loading(false);
            }
            LIBRARY_PAGE_BUSY.store(false, std::sync::atomic::Ordering::Release);
        });

        if !failed && !shifted_missing.is_empty() {
            patch_model_poster_scoped(
                ctx.ui.clone(),
                Scope::Library,
                if append { Priority::Normal } else { Priority::Primary },
                shifted_missing,
                &ctx.core,
                330,
                |ui| ui.get_library_items(),
            );
        }
    });
}

static LIBRARY_PAGE_BUSY: std::sync::atomic::AtomicBool =
    std::sync::atomic::AtomicBool::new(false);
static LIBRARY_LAST_LOAD_MORE: std::sync::LazyLock<std::sync::Mutex<Option<std::time::Instant>>> =
    std::sync::LazyLock::new(|| std::sync::Mutex::new(None));
static LIBRARY_BACKOFF_UNTIL: std::sync::LazyLock<std::sync::Mutex<Option<std::time::Instant>>> =
    std::sync::LazyLock::new(|| std::sync::Mutex::new(None));

pub fn load_more(ctx: &AppCtx) {
    let Some(ui) = ctx.ui.upgrade() else {
        return;
    };
    if !ui.get_library_can_load_more() || ui.get_library_loading() {
        return;
    }
    let now = std::time::Instant::now();
    if let Ok(guard) = LIBRARY_BACKOFF_UNTIL.lock() {
        if guard.is_some_and(|u| now < u) {
            return;
        }
    }
    if let Ok(mut last) = LIBRARY_LAST_LOAD_MORE.lock() {
        if last.is_some_and(|t| now.duration_since(t) < std::time::Duration::from_millis(550)) {
            return;
        }
        *last = Some(now);
    }
    if LIBRARY_PAGE_BUSY
        .compare_exchange(
            false,
            true,
            std::sync::atomic::Ordering::AcqRel,
            std::sync::atomic::Ordering::Relaxed,
        )
        .is_err()
    {
        return;
    }
    let current_len = ui.get_library_items().row_count();
    query_current(ctx, current_len, true);
}

/// 原生 Win32 文件夹选择框 + 本地视频文件夹浏览模式(UI_PC.md §7.7)。
pub fn pick_local_folder(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(dir) = win_chrome::pick_folder("选择本地视频文件夹") else {
            return;
        };
        open_local_dir(&ctx, dir);
    });
}

pub fn open_local_dir(ctx: &AppCtx, dir_path: String) {
    let path = PathBuf::from(&dir_path);
    if !path.is_dir() {
        ctx.toast("该目录不存在或无法访问", true);
        return;
    }
    ctx.navigate("library");
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let mut dirs: Vec<(String, String)> = Vec::new();
        let mut files: Vec<(String, String, u64)> = Vec::new();
        if let Ok(rd) = fs::read_dir(&path) {
            for ent in rd.flatten() {
                let p = ent.path();
                let name = ent.file_name().to_string_lossy().to_string();
                let full = p.to_string_lossy().to_string();
                if p.is_dir() {
                    dirs.push((full, name));
                } else if win_chrome::is_allowed_video_path(&full) {
                    let size = ent.metadata().map(|m| m.len()).unwrap_or(0);
                    files.push((full, name, size));
                }
            }
        }
        dirs.sort_by(|a, b| a.1.to_lowercase().cmp(&b.1.to_lowercase()));
        files.sort_by(|a, b| a.1.to_lowercase().cmp(&b.1.to_lowercase()));

        let mut rows = Vec::with_capacity(dirs.len() + files.len());
        for (full, name) in dirs {
            rows.push(LocalFileEntry {
                id: SharedString::from(full),
                name: SharedString::from(name),
                is_dir: true,
                size_text: SharedString::from("文件夹"),
                modified_text: SharedString::new(),
            });
        }
        for (full, name, size) in files {
            let size_text = if size >= 1_073_741_824 {
                format!("{:.2} GB", size as f64 / 1_073_741_824.0)
            } else if size >= 1_048_576 {
                format!("{:.1} MB", size as f64 / 1_048_576.0)
            } else {
                format!("{:.0} KB", (size as f64 / 1024.0).max(1.0))
            };
            let saved_secs = ctx.get_local_progress(&full);
            let prog_text = if saved_secs > 5.0 {
                let s = saved_secs as u64;
                let m = s / 60;
                let r = s % 60;
                format!("已看 {m:02}:{r:02}")
            } else {
                String::new()
            };
            rows.push(LocalFileEntry {
                id: SharedString::from(full),
                name: SharedString::from(name),
                is_dir: false,
                size_text: SharedString::from(size_text),
                modified_text: SharedString::from(prog_text),
            });
        }

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_active_view("".into());
                ui.set_library_local_dir(dir_path.into());
                ui.set_library_local_entries(ModelRc::from(Rc::new(VecModel::from(rows))));
                ui.set_library_loading(false);
            }
        });
    });
}

pub fn reset_local_progress(ctx: &AppCtx, file_path: String) {
    ctx.reset_local_progress(&file_path);
    ctx.toast("已重置该本地视频的播放进度", false);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let model = ui.get_library_local_entries();
            if let Some(vm) = model.as_any().downcast_ref::<VecModel<LocalFileEntry>>() {
                for i in 0..vm.row_count() {
                    if let Some(mut row) = vm.row_data(i) {
                        if row.id.as_str() == file_path {
                            row.modified_text = SharedString::new();
                            vm.set_row_data(i, row);
                            break;
                        }
                    }
                }
            }
        }
    });
}

pub fn local_dir_up(ctx: &AppCtx) {
    let cur = ctx
        .ui
        .upgrade()
        .map(|u| u.get_library_local_dir().to_string())
        .unwrap_or_default();
    if cur.is_empty() {
        return;
    }
    if let Some(parent) = Path::new(&cur).parent() {
        let ps = parent.to_string_lossy().to_string();
        if !ps.is_empty() && ps != cur {
            open_local_dir(ctx, ps);
            return;
        }
    }
    open_overview(ctx);
}
