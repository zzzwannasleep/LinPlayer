use std::collections::{HashMap, HashSet};
use std::rc::Rc;
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, CachedMatch, Priority, Scope};
use crate::core::{Session, metacache};
use crate::{HeroSlideData, HomeShelfData, LibraryViewData, MediaItemData};

use super::{
    AppCtx, MediaCardDto, build_prefilled_model, json_array_to_media_items, library,
    patch_model_poster_scoped, split_prefilled_posters, str_field, to_slint_model,
};

const HOME_RESUME_FRESH: Duration = Duration::from_secs(45);
const HOME_VIEWS_FRESH: Duration = Duration::from_secs(300);
const HOME_SHELF_FRESH: Duration = Duration::from_secs(300);
const HOME_HERO_FRESH: Duration = Duration::from_secs(600);
const HOME_COLLECTIONS_FRESH: Duration = Duration::from_secs(600);

#[derive(Clone, Default)]
pub struct HeroSlideDto {
    pub id: String,
    pub title: String,
    pub overview: String,
    pub year: String,
    pub rating: String,
    pub genres: String,
    pub runtime: String,
    pub backdrop_url: String,
    pub fallback_url: String,
    pub logo_url: String,
}

impl HeroSlideDto {
    fn into_slint(&self) -> HeroSlideData {
        HeroSlideData {
            id: SharedString::from(self.id.as_str()),
            title: SharedString::from(self.title.as_str()),
            overview: SharedString::from(self.overview.as_str()),
            year: SharedString::from(self.year.as_str()),
            rating: SharedString::from(self.rating.as_str()),
            genres: SharedString::from(self.genres.as_str()),
            runtime: SharedString::from(self.runtime.as_str()),
            backdrop: Image::default(),
            has_backdrop: false,
            logo: Image::default(),
            has_logo: false,
        }
    }
}

fn parse_hero_slides(raw: &Value, sess: &Session) -> Vec<HeroSlideDto> {
    let mut slides = Vec::new();
    let Some(arr) = raw.as_array() else {
        return slides;
    };
    // 优先排有 Backdrop 的条目(UI_PC.md §7.1)
    let mut ordered: Vec<&Value> = arr.iter().collect();
    ordered.sort_by_key(|it| {
        let has_bg = it.get("has_backdrop").and_then(Value::as_bool).unwrap_or(false);
        if has_bg { 0 } else { 1 }
    });
    for it in ordered.into_iter().take(5) {
        let id = str_field(it, "id");
        if id.is_empty() {
            continue;
        }
        let title = str_field(it, "name");
        let year = it
            .get("year")
            .and_then(Value::as_i64)
            .map(|y| y.to_string())
            .unwrap_or_default();
        let rating = it
            .get("rating")
            .and_then(Value::as_f64)
            .filter(|r| *r > 0.0)
            .map(|r| format!("{r:.1}"))
            .unwrap_or_default();
        let runtime_secs = it.get("runtime_secs").and_then(Value::as_f64).unwrap_or(0.0);
        let runtime = if runtime_secs >= 60.0 {
            format!("{} 分钟", (runtime_secs / 60.0).round() as i64)
        } else {
            String::new()
        };
        let genres = it
            .get("genres")
            .and_then(Value::as_array)
            .map(|g| {
                g.iter()
                    .filter_map(Value::as_str)
                    .take(3)
                    .collect::<Vec<_>>()
                    .join(" · ")
            })
            .unwrap_or_default();
        let overview = str_field(it, "overview");
        let direct_bg = str_field(it, "backdrop_url");
        let direct_poster = str_field(it, "poster_url");
        let direct_logo = str_field(it, "logo_url");
        let backdrop_url = if !direct_bg.is_empty() {
            direct_bg
        } else if !direct_poster.is_empty() {
            direct_poster.clone()
        } else {
            images::emby_image_url(&sess.server, &id, "Backdrop")
        };
        let fallback_url = if !direct_poster.is_empty() {
            direct_poster
        } else {
            images::emby_image_url(&sess.server, &id, "Primary")
        };
        let logo_url = if !direct_logo.is_empty() {
            direct_logo
        } else if sess.is_uhd() {
            String::new()
        } else {
            images::emby_image_url(&sess.server, &id, "Logo")
        };
        slides.push(HeroSlideDto {
            backdrop_url,
            fallback_url,
            logo_url,
            id,
            title,
            overview,
            year,
            rating,
            genres,
            runtime,
        });
    }
    slides
}

fn render_resume_value(ctx: &AppCtx, sess: &Session, combined: &Value) {
    let resume_res = combined.get("resume").unwrap_or(&Value::Null);
    let next_res = combined.get("next_up").unwrap_or(&Value::Null);
    let (merged_items, merged_urls) = merge_resume_and_next(resume_res, next_res, &sess.server);
    let (prefilled, missing_urls) = split_prefilled_posters(merged_items, merged_urls, 360);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_home_resume(build_prefilled_model(prefilled));
        }
    });
    if !missing_urls.is_empty() {
        patch_model_poster_scoped(
            ctx.ui.clone(),
            Scope::Home,
            Priority::Primary,
            missing_urls,
            &ctx.core,
            360,
            |ui| ui.get_home_resume(),
        );
    }
}

fn fetch_resume_combined(ctx: &AppCtx, sess: &Session) -> Value {
    let resume_res = ctx
        .core
        .emby_list_resume(sess.to_args_with(json!({ "limit": 12 })))
        .unwrap_or(Value::Null);
    let next_res = ctx
        .core
        .emby_list_next_up(sess.to_args_with(json!({ "limit": 16 })))
        .unwrap_or(Value::Null);
    json!({
        "resume": resume_res,
        "next_up": next_res,
    })
}

/// 切回首页时调用：若当前账号首页数据已在内存中，0ms 直接复现（不清空书架、不重拉接口、不重解码图片）；
/// 仅在继续观看缓存已过期时走后台慢拉静默刷新。
pub fn ensure_loaded(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let scope_id = sess.cache_scope();
    let already_loaded_for_server = ctx
        .home_loaded_server
        .read()
        .map(|s| *s == scope_id)
        .unwrap_or(false);
    let has_ui_content = ctx
        .ui
        .upgrade()
        .map(|ui| ui.get_home_hero_count() > 0 || ui.get_home_libraries().row_count() > 0)
        .unwrap_or(false);
    if already_loaded_for_server && has_ui_content {
        images::set_active_route("home");
        // 若继续观看已超过 45 秒未更新，安排低优后台慢刷一次
        let resume_key = format!("{scope_id}|home:resume");
        if let Some(hit) = metacache::get(&resume_key, HOME_RESUME_FRESH) {
            if !hit.is_fresh {
                let ctx_bg = ctx.clone();
                let sess_bg = sess.clone();
                let old_val = hit.value;
                metacache::schedule_bg_refresh(resume_key.clone(), Duration::from_millis(350), move || {
                    let fresh = fetch_resume_combined(&ctx_bg, &sess_bg);
                    metacache::put(&resume_key, fresh.clone());
                    if fresh != old_val {
                        render_resume_value(&ctx_bg, &sess_bg, &fresh);
                    }
                });
            }
        }
        return;
    }
    load(ctx);
}

/// 退出播放后仅静默刷新「继续观看」行（保留 Hero、媒体库与各分库书架原位不动，且复用已缓存封面零闪烁）。
pub fn refresh_resume_only(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let combined = fetch_resume_combined(&ctx, &sess);
        let resume_key = format!("{}|home:resume", sess.cache_scope());
        metacache::put(&resume_key, combined.clone());
        render_resume_value(&ctx, &sess, &combined);
    });
}

fn merge_resume_and_next(
    resume_res: &Value,
    next_res: &Value,
    server: &str,
) -> (Vec<MediaCardDto>, Vec<(usize, String)>) {
    let (resume_items, resume_urls) = json_array_to_media_items(resume_res, server, true);
    let (next_items, next_urls) = json_array_to_media_items(next_res, server, true);

    let mut merged_items = Vec::with_capacity(resume_items.len() + next_items.len());
    let mut merged_urls: Vec<(usize, String)> = Vec::new();
    let mut seen_ids: HashSet<String> = HashSet::new();

    let resume_url_map: HashMap<usize, String> = resume_urls.into_iter().collect();
    for (orig_idx, item) in resume_items.into_iter().enumerate() {
        if !item.id.is_empty() && seen_ids.insert(item.id.clone()) {
            let dst_idx = merged_items.len();
            if let Some(u) = resume_url_map.get(&orig_idx) {
                merged_urls.push((dst_idx, u.clone()));
            }
            merged_items.push(item);
        }
    }

    let next_url_map: HashMap<usize, String> = next_urls.into_iter().collect();
    for (orig_idx, mut item) in next_items.into_iter().enumerate() {
        if !item.id.is_empty() && seen_ids.insert(item.id.clone()) {
            if item.remaining.is_empty() {
                item.remaining = "下一集".to_string();
            }
            let dst_idx = merged_items.len();
            if let Some(u) = next_url_map.get(&orig_idx) {
                merged_urls.push((dst_idx, u.clone()));
            }
            merged_items.push(item);
        }
    }
    (merged_items, merged_urls)
}

/// 解析视图列表并同步预填已缓存媒体库封面（返回待加载封面列表与书架列表）。
#[allow(clippy::type_complexity)]
fn apply_views_to_ui(
    ctx: &AppCtx,
    sess: &Session,
    arr: &[Value],
    blocked_ids: &HashSet<String>,
    reset_shelves: bool,
) -> Vec<(String, String)> {
    let mut all_views: Vec<(String, String, String, bool, Option<images::DecodedImage>)> = Vec::new();
    let mut visible_views: Vec<(String, String, String, bool, Option<images::DecodedImage>)> =
        Vec::new();
    let mut cover_targets: Vec<(usize, Option<usize>, String)> = Vec::new();
    let mut shelf_views: Vec<(String, String)> = Vec::new();

    for view in arr {
        let vid = str_field(view, "id");
        let vname = str_field(view, "name");
        if vid.is_empty() || vname.is_empty() {
            continue;
        }
        let ctype = str_field(view, "collection_type");
        let blocked = view.get("blocked").and_then(Value::as_bool).unwrap_or(false)
            || blocked_ids.contains(&vid);
        let direct_cover = str_field(view, "poster_url");
        let cover_url = if !direct_cover.is_empty() {
            direct_cover
        } else if sess.is_uhd() {
            String::new()
        } else {
            images::emby_image_url(&sess.server, &vid, "Primary")
        };

        let (cached_cover, need_fetch) = if cover_url.is_empty() {
            (None, false)
        } else {
            match images::try_cached_best(&cover_url, 360) {
                Some(CachedMatch::Exact(dec)) => (Some(dec), false),
                Some(CachedMatch::Preview(dec)) => (Some(dec), true),
                None => (None, true),
            }
        };

        let all_idx = all_views.len();
        let vis_idx = if !blocked {
            let vi = visible_views.len();
            visible_views.push((
                vid.clone(),
                vname.clone(),
                ctype.clone(),
                blocked,
                cached_cover.clone(),
            ));
            shelf_views.push((vid.clone(), vname.clone()));
            Some(vi)
        } else {
            None
        };
        all_views.push((vid, vname, ctype, blocked, cached_cover));
        if need_fetch {
            cover_targets.push((all_idx, vis_idx, cover_url));
        }
    }

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let to_view = |(id, name, ctype, blocked, cov): (
                String,
                String,
                String,
                bool,
                Option<images::DecodedImage>,
            )| {
                let (cover, has_cover) = match cov {
                    Some(d) => (d.to_slint(), true),
                    None => (Image::default(), false),
                };
                LibraryViewData {
                    id: SharedString::from(id),
                    name: SharedString::from(name),
                    collection_type: SharedString::from(ctype),
                    blocked,
                    cover,
                    has_cover,
                }
            };
            let list_all: Vec<LibraryViewData> = all_views.into_iter().map(to_view).collect();
            let list_vis: Vec<LibraryViewData> = visible_views.into_iter().map(to_view).collect();
            ui.set_library_views(ModelRc::from(Rc::new(VecModel::from(list_all))));
            ui.set_home_libraries(ModelRc::from(Rc::new(VecModel::from(list_vis))));
            if reset_shelves {
                ui.set_home_library_shelves(ModelRc::from(Rc::new(
                    VecModel::<HomeShelfData>::default(),
                )));
            }
            ui.set_library_loading(false);
            ui.set_home_loading(false);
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
            Scope::Home,
            Priority::Primary,
            cover_urls,
            360,
            move |k, decoded| {
                let Some(&(all_idx, vis_idx)) = cover_map.get(k) else {
                    return;
                };
                let ui_w = ui_weak_cov.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    let Some(ui) = ui_w.upgrade() else {
                        return;
                    };
                    if let Some(vm) = ui
                        .get_library_views()
                        .as_any()
                        .downcast_ref::<VecModel<LibraryViewData>>()
                    {
                        if let Some(mut row) = vm.row_data(all_idx) {
                            row.cover = decoded.to_slint();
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
                                row.cover = decoded.to_slint();
                                row.has_cover = true;
                                vm.set_row_data(vi, row);
                            }
                        }
                    }
                });
            },
        );
    }

    shelf_views
}

/// 按书架 ID 原地更新某一行书架（存在则原地替换且预填已缓存封面零闪烁，不存在则追加），返回该书架在 UI 中的索引。
fn upsert_home_shelf(
    ctx: &AppCtx,
    shelf_id: String,
    shelf_title: String,
    items: Vec<MediaCardDto>,
    urls: Vec<(usize, String)>,
    prio: Priority,
) {
    let (prefilled, missing_urls) = split_prefilled_posters(items, urls, 330);
    let sid_match = shelf_id.clone();
    let ui_w_push = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_w_push.upgrade() {
            let model = ui.get_home_library_shelves();
            if let Some(vm) = model.as_any().downcast_ref::<VecModel<HomeShelfData>>() {
                let new_row = HomeShelfData {
                    id: SharedString::from(shelf_id.as_str()),
                    title: SharedString::from(shelf_title.as_str()),
                    items: build_prefilled_model(prefilled),
                };
                for idx in 0..vm.row_count() {
                    if let Some(existing) = vm.row_data(idx) {
                        if existing.id.as_str() == shelf_id {
                            vm.set_row_data(idx, new_row);
                            return;
                        }
                    }
                }
                vm.push(new_row);
            }
        }
    });

    if !missing_urls.is_empty() {
        patch_home_shelf_posters(ctx.ui.clone(), &ctx.core, sid_match, prio, missing_urls);
    }
}

/// 同帧合批写入首页分库书架封面：高并发拉图或本地缓存批量命中时，合并 UI 线程唤醒以保持 180Hz 顺滑。
fn patch_home_shelf_posters(
    ui_weak: slint::Weak<crate::MainWindow>,
    core: &crate::core::CoreClient,
    shelf_id: String,
    prio: Priority,
    missing_urls: Vec<(usize, String)>,
) {
    let pending: std::sync::Arc<std::sync::Mutex<(Vec<(usize, images::DecodedImage)>, bool)>> =
        std::sync::Arc::new(std::sync::Mutex::new((Vec::new(), false)));
    images::batch_load_for_indices_scoped(
        core,
        Scope::Home,
        prio,
        missing_urls,
        330,
        move |item_idx, decoded| {
            let need_schedule = {
                let Ok(mut guard) = pending.lock() else {
                    return;
                };
                guard.0.push((item_idx, decoded));
                if !guard.1 {
                    guard.1 = true;
                    true
                } else {
                    false
                }
            };
            if !need_schedule {
                return;
            }
            let ui_w = ui_weak.clone();
            let sid_c = shelf_id.clone();
            let pending_flush = std::sync::Arc::clone(&pending);
            let _ = slint::invoke_from_event_loop(move || {
                let batch = {
                    let Ok(mut guard) = pending_flush.lock() else {
                        return;
                    };
                    guard.1 = false;
                    std::mem::take(&mut guard.0)
                };
                if batch.is_empty() {
                    return;
                }
                let Some(ui) = ui_w.upgrade() else {
                    return;
                };
                let shelves_model = ui.get_home_library_shelves();
                for s_idx in 0..shelves_model.row_count() {
                    if let Some(shelf) = shelves_model.row_data(s_idx) {
                        if shelf.id.as_str() == sid_c {
                            if let Some(vec_model) = shelf
                                .items
                                .as_any()
                                .downcast_ref::<VecModel<MediaItemData>>()
                            {
                                for (idx, dec) in batch {
                                    if let Some(mut row) = vec_model.row_data(idx) {
                                        row.poster = dec.to_slint();
                                        row.has_poster = true;
                                        vec_model.set_row_data(idx, row);
                                    }
                                }
                            }
                            break;
                        }
                    }
                }
            });
        },
    );
}

/// 缓存优先 + 后台慢拉更新（启动 / 切服默认路径：持久化元数据秒开，过期数据错峰后台静默更新）。
pub fn load(ctx: &AppCtx) {
    load_with_mode(ctx, false);
}

/// 显式强制刷新（手动点击刷新 / F5 / 屏蔽或改库后）：保留现有画面不闪白，强制回源拉新并更新缓存。
pub fn load_force(ctx: &AppCtx) {
    load_with_mode(ctx, true);
}

fn load_with_mode(ctx: &AppCtx, force_refresh: bool) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let scope_id = sess.cache_scope();
    if let Ok(mut g) = ctx.home_loaded_server.write() {
        *g = scope_id.clone();
    }
    let home_gen = images::begin_scope(Scope::Home);
    let on_home = ctx
        .ui
        .upgrade()
        .map(|u| u.get_current_route().as_str() == "home")
        .unwrap_or(true);
    if on_home {
        images::set_active_route("home");
    }

    let views_key = format!("{scope_id}|home:views");
    let has_cached_views = !force_refresh && metacache::get(&views_key, HOME_VIEWS_FRESH).is_some();

    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            // 有本地持久化缓存时零白屏秒开，不展示 Loading 遮罩
            if !has_cached_views {
                ui.set_home_loading(true);
            }
            ui.set_home_error("".into());
        }
    });

    // 1. Hero 轮播(缓存秒开，过期则后台慢拉更新供下次展示，绝不打断当前预览)
    {
        let ctx = ctx.clone();
        let sess = sess.clone();
        let hero_key = format!("{scope_id}|home:hero");
        std::thread::spawn(move || {
            if images::current_generation(Scope::Home) != home_gen {
                return;
            }
            let cached_hero = if force_refresh {
                None
            } else {
                metacache::get(&hero_key, HOME_HERO_FRESH)
            };
            if let Some(hit) = cached_hero {
                let slides = parse_hero_slides(&hit.value, &sess);
                if !slides.is_empty() {
                    if let Ok(mut g) = ctx.hero_slides.write() {
                        *g = slides;
                    }
                    show_hero_with_slot(&ctx, 0, 0, 1, false);
                }
                if !hit.is_fresh {
                    let c_bg = ctx.clone();
                    let s_bg = sess.clone();
                    let hk = hero_key.clone();
                    metacache::schedule_bg_refresh(hk.clone(), Duration::from_millis(1400), move || {
                        let raw = c_bg
                            .core
                            .emby_list_random(s_bg.to_args_with(json!({ "limit": 8 })))
                            .or_else(|_| {
                                c_bg.core
                                    .emby_list_latest(s_bg.to_args_with(json!({ "limit": 5 })))
                            });
                        if let Ok(v) = raw {
                            if v.as_array().is_some_and(|a| !a.is_empty()) {
                                metacache::put(&hk, v);
                            }
                        }
                    });
                }
                return;
            }

            let raw = ctx
                .core
                .emby_list_random(sess.to_args_with(json!({ "limit": 8 })))
                .or_else(|_| {
                    ctx.core
                        .emby_list_latest(sess.to_args_with(json!({ "limit": 5 })))
                })
                .unwrap_or(Value::Null);
            if images::current_generation(Scope::Home) != home_gen {
                return;
            }
            if raw.as_array().is_some_and(|a| !a.is_empty()) {
                metacache::put(&hero_key, raw.clone());
            }
            let slides = parse_hero_slides(&raw, &sess);
            if !slides.is_empty() {
                if let Ok(mut g) = ctx.hero_slides.write() {
                    *g = slides;
                }
                show_hero_with_slot(&ctx, 0, 0, 1, false);
            }
        });
    }

    // 2. 合并「继续观看」与「接下来看」(缓存秒开 + 过期 450ms 后后台慢拉，仅变更时原地更新)
    {
        let ctx = ctx.clone();
        let sess = sess.clone();
        let resume_key = format!("{scope_id}|home:resume");
        std::thread::spawn(move || {
            let cached = if force_refresh {
                None
            } else {
                metacache::get(&resume_key, HOME_RESUME_FRESH)
            };
            if let Some(hit) = cached {
                render_resume_value(&ctx, &sess, &hit.value);
                if !hit.is_fresh {
                    let c_bg = ctx.clone();
                    let s_bg = sess.clone();
                    let rk = resume_key.clone();
                    let old_val = hit.value;
                    metacache::schedule_bg_refresh(rk.clone(), Duration::from_millis(450), move || {
                        let fresh = fetch_resume_combined(&c_bg, &s_bg);
                        metacache::put(&rk, fresh.clone());
                        if fresh != old_val && images::current_generation(Scope::Home) == home_gen {
                            render_resume_value(&c_bg, &s_bg, &fresh);
                        }
                    });
                }
                return;
            }

            let combined = fetch_resume_combined(&ctx, &sess);
            if images::current_generation(Scope::Home) != home_gen {
                return;
            }
            metacache::put(&resume_key, combined.clone());
            render_resume_value(&ctx, &sess, &combined);
        });
    }

    // 3. 媒体库统计 + 视图列表 + 分库最新入库书架（全部支持持久化秒开 + 后台慢拉更新）
    if force_refresh {
        library::load_counts_only_force(&ctx);
    } else {
        library::load_counts_only(&ctx);
    }
    {
        let ctx = ctx.clone();
        let sess = sess.clone();
        let scope_c = scope_id.clone();
        std::thread::spawn(move || {
            let blocked_ids: HashSet<String> = ctx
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

            let cached_views = if force_refresh {
                None
            } else {
                metacache::get(&views_key, HOME_VIEWS_FRESH)
            };

            let (views_val, from_cache, views_fresh) = if let Some(hit) = cached_views {
                (hit.value, true, hit.is_fresh)
            } else {
                match ctx
                    .core
                    .emby_views(sess.to_args_with(json!({ "include_blocked": true })))
                {
                    Ok(v) => {
                        metacache::put(&views_key, v.clone());
                        (v, false, true)
                    }
                    Err(e) => {
                        let msg = e.advice();
                        let ui_weak = ctx.ui.clone();
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ui) = ui_weak.upgrade() {
                                ui.set_home_error(msg.into());
                                ui.set_home_loading(false);
                            }
                        });
                        return;
                    }
                }
            };

            if images::current_generation(Scope::Home) != home_gen {
                return;
            }
            let Some(arr) = views_val.as_array() else {
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_home_loading(false);
                    }
                });
                return;
            };

            let shelf_views = apply_views_to_ui(&ctx, &sess, arr, &blocked_ids, !from_cache);

            // 若视图本身来自缓存且已过期，安排后台慢拉复核（仅当媒体库结构确实变化时才更新视图）
            if from_cache && !views_fresh {
                let c_bg = ctx.clone();
                let s_bg = sess.clone();
                let vk = views_key.clone();
                let old_views = views_val.clone();
                let blocked_bg = blocked_ids.clone();
                metacache::schedule_bg_refresh(vk.clone(), Duration::from_millis(850), move || {
                    if let Ok(fresh) = c_bg
                        .core
                        .emby_views(s_bg.to_args_with(json!({ "include_blocked": true })))
                    {
                        metacache::put(&vk, fresh.clone());
                        if fresh != old_views && images::current_generation(Scope::Home) == home_gen
                        {
                            if let Some(new_arr) = fresh.as_array() {
                                let _ = apply_views_to_ui(&c_bg, &s_bg, new_arr, &blocked_bg, false);
                            }
                        }
                    }
                });
            }

            // 先一次性装配所有命中本地持久化缓存的分库书架，实现 0ms 全屏铺开！
            let mut missing_shelves: Vec<(usize, String, String)> = Vec::new();
            let mut cached_shelf_rows: Vec<(String, String, Vec<(MediaCardDto, Option<images::DecodedImage>)>)> =
                Vec::new();
            let mut cached_shelf_posters: Vec<(usize, String, Vec<(usize, String)>)> = Vec::new();
            let mut stale_shelves: Vec<(usize, String, String, String, Value)> = Vec::new();

            if !force_refresh {
                for (order_idx, (vid, vname)) in shelf_views.iter().enumerate() {
                    let skey = format!("{scope_c}|home:shelf:{vid}");
                    if let Some(hit) = metacache::get(&skey, HOME_SHELF_FRESH) {
                        let (items, urls) = json_array_to_media_items(&hit.value, &sess.server, false);
                        if !items.is_empty() {
                            let (prefilled, missing_urls) =
                                split_prefilled_posters(items, urls, 330);
                            if !missing_urls.is_empty() {
                                cached_shelf_posters.push((order_idx, vid.clone(), missing_urls));
                            }
                            cached_shelf_rows.push((vid.clone(), vname.clone(), prefilled));
                        }
                        if !hit.is_fresh {
                            stale_shelves.push((
                                order_idx,
                                skey,
                                vid.clone(),
                                vname.clone(),
                                hit.value,
                            ));
                        }
                    } else {
                        missing_shelves.push((order_idx, vid.clone(), vname.clone()));
                    }
                }
            } else {
                for (order_idx, (vid, vname)) in shelf_views.iter().enumerate() {
                    missing_shelves.push((order_idx, vid.clone(), vname.clone()));
                }
            }

            let mut rendered_shelf_count = cached_shelf_rows.len();
            if !cached_shelf_rows.is_empty() {
                let ui_w_init = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w_init.upgrade() {
                        let rows: Vec<HomeShelfData> = cached_shelf_rows
                            .into_iter()
                            .map(|(id, title, prefilled)| HomeShelfData {
                                id: SharedString::from(id),
                                title: SharedString::from(title),
                                items: build_prefilled_model(prefilled),
                            })
                            .collect();
                        ui.set_home_library_shelves(ModelRc::from(Rc::new(VecModel::from(rows))));
                        ui.set_home_latest(to_slint_model(Vec::new()));
                    }
                });
                for (order_idx, sid, missing_urls) in cached_shelf_posters {
                    let prio = if order_idx < 2 {
                        Priority::Normal
                    } else {
                        Priority::Low
                    };
                    patch_home_shelf_posters(ctx.ui.clone(), &ctx.core, sid, prio, missing_urls);
                }
            }

            // 对已缓存但过期的书架，交给后台慢拉队列错峰逐个更新（绝不瞬时并发打爆服务端）
            for (i, (order_idx, skey, vid, vname, old_val)) in stale_shelves.into_iter().enumerate() {
                let c_bg = ctx.clone();
                let s_bg = sess.clone();
                let delay = Duration::from_millis(1100 + (i as u64) * 180);
                metacache::schedule_bg_refresh(skey.clone(), delay, move || {
                    if let Ok(res) = c_bg.core.emby_list_latest(s_bg.to_args_with(json!({
                        "parent_id": vid,
                        "limit": 16,
                    }))) {
                        metacache::put(&skey, res.clone());
                        if res != old_val && images::current_generation(Scope::Home) == home_gen {
                            let (items, urls) =
                                json_array_to_media_items(&res, &s_bg.server, false);
                            if !items.is_empty() {
                                let prio = if order_idx < 2 {
                                    Priority::Normal
                                } else {
                                    Priority::Low
                                };
                                upsert_home_shelf(&c_bg, vid, vname, items, urls, prio);
                            }
                        }
                    }
                });
            }

            // 仅对从未缓存（或强制刷新）的分库书架执行分批拉取（每批最多 4 并发，批间 25ms）
            type ShelfTuple = (usize, String, String, Vec<MediaCardDto>, Vec<(usize, String)>);
            for (batch_no, chunk) in missing_shelves.chunks(4).enumerate() {
                if images::current_generation(Scope::Home) != home_gen {
                    return;
                }
                if batch_no > 0 {
                    std::thread::sleep(Duration::from_millis(25));
                    if images::current_generation(Scope::Home) != home_gen {
                        return;
                    }
                }

                let slots: std::sync::Arc<std::sync::Mutex<Vec<Option<ShelfTuple>>>> =
                    std::sync::Arc::new(std::sync::Mutex::new(vec![None; chunk.len()]));
                let mut handles = Vec::with_capacity(chunk.len());
                for (i, (order_idx, vid, vname)) in chunk.iter().cloned().enumerate() {
                    let c = ctx.clone();
                    let s = sess.clone();
                    let skey = format!("{scope_c}|home:shelf:{vid}");
                    let slots_c = std::sync::Arc::clone(&slots);
                    handles.push(std::thread::spawn(move || {
                        if let Ok(res) = c.core.emby_list_latest(s.to_args_with(json!({
                            "parent_id": vid,
                            "limit": 16,
                        }))) {
                            metacache::put(&skey, res.clone());
                            let (items, urls) = json_array_to_media_items(&res, &s.server, false);
                            if !items.is_empty() {
                                if let Ok(mut g) = slots_c.lock() {
                                    g[i] = Some((order_idx, vid, vname, items, urls));
                                }
                            }
                        }
                    }));
                }
                for h in handles {
                    let _ = h.join();
                }

                if images::current_generation(Scope::Home) != home_gen {
                    return;
                }

                let arrived: Vec<ShelfTuple> = slots
                    .lock()
                    .map(|mut g| g.drain(..).flatten().collect())
                    .unwrap_or_default();
                for (order_idx, id, title, items, urls) in arrived {
                    rendered_shelf_count += 1;
                    let prio = if order_idx < 2 {
                        Priority::Normal
                    } else {
                        Priority::Low
                    };
                    upsert_home_shelf(&ctx, id, title, items, urls, prio);
                }
            }

            // 5. 兜底最新入库：仅在分库书架全部为空时才请求，避免隐藏状态下白白拉取 20 张海报
            if rendered_shelf_count == 0 && images::current_generation(Scope::Home) == home_gen {
                let (latest, urls) = ctx
                    .core
                    .emby_list_latest(sess.to_args_with(json!({ "limit": 20 })))
                    .map(|v| json_array_to_media_items(&v, &sess.server, false))
                    .unwrap_or_default();
                let (prefilled, missing_urls) = split_prefilled_posters(latest, urls, 330);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_home_latest(build_prefilled_model(prefilled));
                    }
                });
                if !missing_urls.is_empty() {
                    patch_model_poster_scoped(
                        ctx.ui.clone(),
                        Scope::Home,
                        Priority::Normal,
                        missing_urls,
                        &ctx.core,
                        330,
                        |ui| ui.get_home_latest(),
                    );
                }
            } else {
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_home_latest(to_slint_model(Vec::new()));
                    }
                });
            }
        });
    }

    // 4. 精选合集(缓存秒开 + 后台慢拉更新)
    {
        let ctx = ctx.clone();
        let sess = sess.clone();
        let col_key = format!("{scope_id}|home:collections");
        std::thread::spawn(move || {
            let show_collections = ctx
                .core
                .prefs_get_home_settings(json!({}))
                .ok()
                .and_then(|v| v.get("collections_enabled").and_then(Value::as_bool))
                .unwrap_or(true);
            if !show_collections {
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_home_collections(to_slint_model(Vec::new()));
                    }
                });
                return;
            }
            if images::current_generation(Scope::Home) != home_gen {
                return;
            }
            let render_cols = |c: &AppCtx, s: &Session, res: &Value| {
                let (items, urls) = json_array_to_media_items(res, &s.server, false);
                let (prefilled, missing_urls) = split_prefilled_posters(items, urls, 330);
                let ui_weak = c.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_home_collections(build_prefilled_model(prefilled));
                    }
                });
                if !missing_urls.is_empty() {
                    patch_model_poster_scoped(
                        c.ui.clone(),
                        Scope::Home,
                        Priority::Low,
                        missing_urls,
                        &c.core,
                        330,
                        |ui| ui.get_home_collections(),
                    );
                }
            };

            if !force_refresh {
                if let Some(hit) = metacache::get(&col_key, HOME_COLLECTIONS_FRESH) {
                    render_cols(&ctx, &sess, &hit.value);
                    if !hit.is_fresh {
                        let c_bg = ctx.clone();
                        let s_bg = sess.clone();
                        let ck = col_key.clone();
                        let old_val = hit.value;
                        metacache::schedule_bg_refresh(ck.clone(), Duration::from_millis(2000), move || {
                            if let Ok(fresh) = c_bg.core.emby_list_collections(s_bg.to_args()) {
                                metacache::put(&ck, fresh.clone());
                                if fresh != old_val
                                    && images::current_generation(Scope::Home) == home_gen
                                {
                                    let (items, urls) =
                                        json_array_to_media_items(&fresh, &s_bg.server, false);
                                    let (prefilled, missing_urls) =
                                        split_prefilled_posters(items, urls, 330);
                                    let ui_weak = c_bg.ui.clone();
                                    let _ = slint::invoke_from_event_loop(move || {
                                        if let Some(ui) = ui_weak.upgrade() {
                                            ui.set_home_collections(build_prefilled_model(prefilled));
                                        }
                                    });
                                    if !missing_urls.is_empty() {
                                        patch_model_poster_scoped(
                                            c_bg.ui.clone(),
                                            Scope::Home,
                                            Priority::Low,
                                            missing_urls,
                                            &c_bg.core,
                                            330,
                                            |ui| ui.get_home_collections(),
                                        );
                                    }
                                }
                            }
                        });
                    }
                    return;
                }
            }

            if let Ok(res) = ctx.core.emby_list_collections(sess.to_args()) {
                if images::current_generation(Scope::Home) != home_gen {
                    return;
                }
                metacache::put(&col_key, res.clone());
                render_cols(&ctx, &sess, &res);
            }
        });
    }
}

pub fn step_hero(ctx: &AppCtx, delta: isize) {
    let count = ctx.hero_slides.read().map(|g| g.len()).unwrap_or(0);
    if count == 0 {
        return;
    }
    let cur = *ctx.hero_index.read().unwrap();
    let next = ((cur as isize + delta).rem_euclid(count as isize)) as usize;
    let (from_slot, dir) = if delta < 0 { (2, -1) } else { (0, 1) };
    show_hero_with_slot(ctx, next, from_slot, dir, true);
}

pub fn select_side_hero(ctx: &AppCtx, side_slot: usize) {
    let count = ctx.hero_slides.read().map(|g| g.len()).unwrap_or(0);
    if count <= 1 {
        return;
    }
    let cur = *ctx.hero_index.read().unwrap();
    let target = (cur + 1 + side_slot) % count;
    show_hero_with_slot(ctx, target, side_slot.min(2) as i32, 1, true);
}

pub fn show_hero_with_slot(
    ctx: &AppCtx,
    index: usize,
    from_slot: i32,
    dir: i32,
    animate: bool,
) {
    let (slide, side_slides, count, idx_usize) = {
        let g = ctx.hero_slides.read().unwrap();
        if g.is_empty() {
            return;
        }
        let n = g.len();
        let idx = index % n;
        // 右侧展示接下来 3 张待轮换卡片（不含当前主图，形成「左 1 主 + 右 3 待轮换」黄金结构）
        let side_cnt = (n.saturating_sub(1)).min(3);
        let mut sides = Vec::with_capacity(side_cnt);
        for offset in 1..=side_cnt {
            sides.push(g[(idx + offset) % n].clone());
        }
        (g[idx].clone(), sides, n, idx)
    };
    if let Ok(mut ix) = ctx.hero_index.write() {
        *ix = idx_usize;
    }

    // 预查内存缓存（支持精确/高档位与低档位预览），首帧即显零黑闪
    let pre_main_bg = images::try_cached_best(&slide.backdrop_url, 1280)
        .or_else(|| images::try_cached_best(&slide.fallback_url, 800));
    let main_bg_exact = pre_main_bg.as_ref().is_some_and(CachedMatch::is_exact);
    let pre_main_bg_img = pre_main_bg.map(CachedMatch::into_image);
    let pre_main_logo = images::try_cached_best(&slide.logo_url, 240);
    let main_logo_exact = pre_main_logo.as_ref().is_some_and(CachedMatch::is_exact);
    let pre_main_logo_img = pre_main_logo.map(CachedMatch::into_image);

    let pre_sides: Vec<(HeroSlideDto, Option<images::DecodedImage>, bool)> = side_slides
        .iter()
        .map(|s| {
            let m = images::try_cached_best(&s.backdrop_url, 640)
                .or_else(|| images::try_cached_best(&s.fallback_url, 420));
            let exact = m.as_ref().is_some_and(CachedMatch::is_exact);
            (s.clone(), m.map(CachedMatch::into_image), exact)
        })
        .collect();

    let slint_slide = slide.clone();
    let side_for_ui: Vec<(HeroSlideDto, Option<images::DecodedImage>)> = pre_sides
        .iter()
        .map(|(s, img, _)| (s.clone(), img.clone()))
        .collect();
    let ui_weak = ctx.ui.clone();
    let idx_i32 = idx_usize as i32;
    let cnt_i32 = count as i32;
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            // 收集旧 Hero 和旧右侧已解码好的图片，切换时立即复用零黑闪
            let mut cached_imgs: HashMap<String, Image> = HashMap::new();
            let old_hero = ui.get_home_hero();
            if old_hero.has_backdrop && !old_hero.id.is_empty() {
                cached_imgs.insert(old_hero.id.to_string(), old_hero.backdrop.clone());
            }
            let old_sides = ui.get_home_hero_slides();
            for i in 0..old_sides.row_count() {
                if let Some(r) = old_sides.row_data(i) {
                    if r.has_backdrop && !r.id.is_empty() {
                        cached_imgs.entry(r.id.to_string()).or_insert(r.backdrop);
                    }
                }
            }

            let mut next_hero = slint_slide.into_slint();
            if let Some(dec) = pre_main_bg_img {
                next_hero.backdrop = dec.to_slint();
                next_hero.has_backdrop = true;
            } else if let Some(img) = cached_imgs.get(next_hero.id.as_str()) {
                next_hero.backdrop = img.clone();
                next_hero.has_backdrop = true;
            }
            if let Some(dec) = pre_main_logo_img {
                next_hero.logo = dec.to_slint();
                next_hero.has_logo = true;
            }

            let side_rows: Vec<HeroSlideData> = side_for_ui
                .into_iter()
                .map(|(s, pre)| {
                    let mut row = s.into_slint();
                    if let Some(dec) = pre {
                        row.backdrop = dec.to_slint();
                        row.has_backdrop = true;
                    } else if let Some(img) = cached_imgs.get(row.id.as_str()) {
                        row.backdrop = img.clone();
                        row.has_backdrop = true;
                    }
                    row
                })
                .collect();

            let should_anim = animate
                && !old_hero.id.is_empty()
                && old_hero.id.as_str() != next_hero.id.as_str()
                && next_hero.has_backdrop;

            if should_anim {
                ui.set_home_prev_hero(old_hero);
                ui.set_home_hero_from_slot(from_slot.clamp(0, 2));
                ui.set_home_hero_dir(if dir < 0 { -1 } else { 1 });
                ui.set_home_hero(next_hero);
                ui.set_home_hero_slides(ModelRc::from(Rc::new(VecModel::from(side_rows))));
                ui.set_home_hero_index(idx_i32);
                ui.set_home_hero_count(cnt_i32);
                // 翻转状态位驱动 Slint 原生 920ms 右→中→满幅平滑过渡 + 右侧卡片顺滑上移补位
                ui.set_home_hero_flip(!ui.get_home_hero_flip());
            } else {
                ui.set_home_prev_hero(next_hero.clone());
                ui.set_home_hero(next_hero);
                ui.set_home_hero_slides(ModelRc::from(Rc::new(VecModel::from(side_rows))));
                ui.set_home_hero_index(idx_i32);
                ui.set_home_hero_count(cnt_i32);
            }
        }
    });

    // 最高优拉取主图高清 Backdrop (1280px)
    if !main_bg_exact {
        let want_id = slide.id.clone();
        let ui_weak = ctx.ui.clone();
        images::load_with_fallback(
            &ctx.core,
            Scope::Home,
            Priority::Hero,
            slide.backdrop_url,
            1280,
            slide.fallback_url,
            800,
            move |decoded| {
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        if ui.get_home_hero().id.as_str() == want_id {
                            let mut cur = ui.get_home_hero();
                            cur.backdrop = decoded.to_slint();
                            cur.has_backdrop = true;
                            ui.set_home_hero(cur);
                        }
                    }
                });
            },
        );
    }

    // 最高优按顺序加载右侧 3 张 16:9 轮换大卡高清剧照 (640px)
    for (slot_idx, (s, _, exact)) in pre_sides.into_iter().enumerate() {
        if exact {
            continue;
        }
        let ui_w_thumb = ctx.ui.clone();
        let slide_id = s.id.clone();
        images::load_with_fallback(
            &ctx.core,
            Scope::Home,
            Priority::Hero,
            s.backdrop_url,
            640,
            s.fallback_url,
            420,
            move |decoded| {
                let _ = slint::invoke_from_event_loop(move || {
                    let Some(ui) = ui_w_thumb.upgrade() else {
                        return;
                    };
                    if let Some(vm) = ui
                        .get_home_hero_slides()
                        .as_any()
                        .downcast_ref::<VecModel<HeroSlideData>>()
                    {
                        if let Some(mut row) = vm.row_data(slot_idx) {
                            if row.id.as_str() == slide_id {
                                row.backdrop = decoded.to_slint();
                                row.has_backdrop = true;
                                vm.set_row_data(slot_idx, row);
                            }
                        }
                    }
                });
            },
        );
    }

    if !slide.logo_url.is_empty() && !main_logo_exact {
        let want_logo = slide.id;
        let ui_weak_logo = ctx.ui.clone();
        images::load_with_priority(
            &ctx.core,
            Scope::Home,
            Priority::Hero,
            slide.logo_url,
            240,
            move |decoded| {
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak_logo.upgrade() {
                        if ui.get_home_hero().id.as_str() == want_logo {
                            let mut cur = ui.get_home_hero();
                            cur.logo = decoded.to_slint();
                            cur.has_logo = true;
                            ui.set_home_hero(cur);
                        }
                    }
                });
            },
        );
    }
}
