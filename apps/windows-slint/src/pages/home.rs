use std::collections::HashSet;
use std::rc::Rc;
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, Priority, Scope};
use crate::{HeroSlideData, HomeShelfData, LibraryViewData, MediaItemData};

use super::{
    AppCtx, MediaCardDto, json_array_to_media_items, library, patch_model_poster_scoped,
    str_field, to_slint_model,
};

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

/// 在后台线程中按 URL 预查内存已解码缓存，分离出「可直接零延迟显示」与「仍需入队拉取」两批数据（全程 Send）。
fn split_prefilled_posters(
    items: Vec<MediaCardDto>,
    urls: Vec<(usize, String)>,
    max_height: u32,
) -> (Vec<(MediaCardDto, Option<images::DecodedImage>)>, Vec<(usize, String)>) {
    let url_map: std::collections::HashMap<usize, String> = urls.into_iter().collect();
    let mut rows = Vec::with_capacity(items.len());
    let mut missing = Vec::new();
    for (idx, dto) in items.into_iter().enumerate() {
        let cached = if let Some(u) = url_map.get(&idx) {
            if let Some(dec) = images::try_cached(u, max_height) {
                Some(dec)
            } else {
                missing.push((idx, u.clone()));
                None
            }
        } else {
            None
        };
        rows.push((dto, cached));
    }
    (rows, missing)
}

/// 在 UI 主线程把预填数据直接装配为 `ModelRc<MediaItemData>`（命中缓存的卡片首帧即有图）。
fn build_prefilled_model(
    rows: Vec<(MediaCardDto, Option<images::DecodedImage>)>,
) -> ModelRc<MediaItemData> {
    let slint_rows: Vec<MediaItemData> = rows
        .into_iter()
        .map(|(dto, dec)| {
            let mut row = dto.into_slint();
            if let Some(d) = dec {
                row.poster = d.to_slint();
                row.has_poster = true;
            }
            row
        })
        .collect();
    ModelRc::from(Rc::new(VecModel::from(slint_rows)))
}

/// 切回首页时调用：若当前服务器首页数据已在内存中，0ms 直接复现（不清空书架、不重拉接口、不重解码图片）；
/// 仅在首次进入或切换服务器后触发完整加载。
pub fn ensure_loaded(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let already_loaded_for_server = ctx
        .home_loaded_server
        .read()
        .map(|s| *s == sess.server)
        .unwrap_or(false);
    let has_ui_content = ctx
        .ui
        .upgrade()
        .map(|ui| ui.get_home_hero_count() > 0 || ui.get_home_libraries().row_count() > 0)
        .unwrap_or(false);
    if already_loaded_for_server && has_ui_content {
        images::set_active_route("home");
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
        let resume_res = ctx
            .core
            .emby_list_resume(sess.to_args_with(json!({ "limit": 12 })))
            .unwrap_or(Value::Null);
        let next_res = ctx
            .core
            .emby_list_next_up(sess.to_args_with(json!({ "limit": 16 })))
            .unwrap_or(Value::Null);
        let (merged_items, merged_urls) = merge_resume_and_next(&resume_res, &next_res, &sess.server);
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

    let resume_url_map: std::collections::HashMap<usize, String> =
        resume_urls.into_iter().collect();
    for (orig_idx, item) in resume_items.into_iter().enumerate() {
        if !item.id.is_empty() && seen_ids.insert(item.id.clone()) {
            let dst_idx = merged_items.len();
            if let Some(u) = resume_url_map.get(&orig_idx) {
                merged_urls.push((dst_idx, u.clone()));
            }
            merged_items.push(item);
        }
    }

    let next_url_map: std::collections::HashMap<usize, String> =
        next_urls.into_iter().collect();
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

pub fn load(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    if let Ok(mut g) = ctx.home_loaded_server.write() {
        *g = sess.server.clone();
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

    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_home_loading(true);
            ui.set_home_error("".into());
        }
    });

    // 1. Hero 轮播(取前 5 条随机精选, 优先有剧照的条目, 支持艺术字 Logo 回落)
    {
        let ctx = ctx.clone();
        let sess = sess.clone();
        std::thread::spawn(move || {
            if images::current_generation(Scope::Home) != home_gen {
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

            let mut slides = Vec::new();
            if let Some(arr) = raw.as_array() {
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
            }

            if !slides.is_empty() {
                if let Ok(mut g) = ctx.hero_slides.write() {
                    *g = slides;
                }
                show_hero_with_slot(&ctx, 0, 0, 1, false);
            }
        });
    }

    // 2. 合并「继续观看」与「接下来看」到同一横栏（按 ID 去重：正在看在前，追更下一集紧随其后）
    {
        let ctx = ctx.clone();
        let sess = sess.clone();
        std::thread::spawn(move || {
            let resume_res = ctx
                .core
                .emby_list_resume(sess.to_args_with(json!({ "limit": 12 })))
                .unwrap_or(Value::Null);
            let next_res = ctx
                .core
                .emby_list_next_up(sess.to_args_with(json!({ "limit": 16 })))
                .unwrap_or(Value::Null);
            if images::current_generation(Scope::Home) != home_gen {
                return;
            }
            let (merged_items, merged_urls) =
                merge_resume_and_next(&resume_res, &next_res, &sess.server);
            let (prefilled, missing_urls) =
                split_prefilled_posters(merged_items, merged_urls, 360);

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
        });
    }

    // 3. 合并单次 emby_views(消灭重复请求) + 分批按顺序拉取每个未屏蔽媒体库的最新入库书架
    //    避免原先 14 个媒体库同时开 14 条线程并发打爆 Emby API 触发风控。
    library::load_counts_only(&ctx);
    {
        let ctx = ctx.clone();
        let sess = sess.clone();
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

            let v = match ctx
                .core
                .emby_views(sess.to_args_with(json!({ "include_blocked": true })))
            {
                Ok(v) => v,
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
            };
            if images::current_generation(Scope::Home) != home_gen {
                return;
            }
            let Some(arr) = v.as_array() else {
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_home_loading(false);
                    }
                });
                return;
            };

            let mut all_views: Vec<(String, String, String, bool)> = Vec::new();
            let mut visible_views: Vec<(String, String, String, bool)> = Vec::new();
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

                let dto = (vid.clone(), vname.clone(), ctype, blocked);
                let all_idx = all_views.len();
                let vis_idx = if !blocked {
                    let vi = visible_views.len();
                    visible_views.push(dto.clone());
                    shelf_views.push((vid, vname));
                    Some(vi)
                } else {
                    None
                };
                all_views.push(dto);
                if !cover_url.is_empty() {
                    cover_targets.push((all_idx, vis_idx, cover_url));
                }
            }

            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    let to_view = |(id, name, ctype, blocked): (String, String, String, bool)| {
                        LibraryViewData {
                            id: SharedString::from(id),
                            name: SharedString::from(name),
                            collection_type: SharedString::from(ctype),
                            blocked,
                            cover: Image::default(),
                            has_cover: false,
                        }
                    };
                    let list_all: Vec<LibraryViewData> = all_views.into_iter().map(to_view).collect();
                    let list_vis: Vec<LibraryViewData> =
                        visible_views.into_iter().map(to_view).collect();
                    ui.set_library_views(ModelRc::from(Rc::new(VecModel::from(list_all))));
                    ui.set_home_libraries(ModelRc::from(Rc::new(VecModel::from(list_vis))));
                    ui.set_home_library_shelves(ModelRc::from(Rc::new(
                        VecModel::<HomeShelfData>::default(),
                    )));
                    ui.set_library_loading(false);
                    ui.set_home_loading(false);
                }
            });

            // 媒体库封面墙：按顺序一次拉取并同时回填首页与媒体库页两个模型（避免重复请求）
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

            // 分批按顺序拉取每个库的最新入库书架（每批最多 2 个并发 API，批间停顿 90ms，防风控）
            // 且每到一批立刻增量推给 UI 并按从上到下、从左到右入队图片。
            type ShelfTuple = (String, String, Vec<MediaCardDto>, Vec<(usize, String)>);
            let mut next_shelf_idx: usize = 0;

            for (batch_no, chunk) in shelf_views.chunks(2).enumerate() {
                if images::current_generation(Scope::Home) != home_gen {
                    return;
                }
                if batch_no > 0 {
                    std::thread::sleep(Duration::from_millis(90));
                    if images::current_generation(Scope::Home) != home_gen {
                        return;
                    }
                }

                let slots: std::sync::Arc<std::sync::Mutex<Vec<Option<ShelfTuple>>>> =
                    std::sync::Arc::new(std::sync::Mutex::new(vec![None; chunk.len()]));
                let mut handles = Vec::with_capacity(chunk.len());
                for (i, (vid, vname)) in chunk.iter().cloned().enumerate() {
                    let c = ctx.clone();
                    let s = sess.clone();
                    let slots_c = std::sync::Arc::clone(&slots);
                    handles.push(std::thread::spawn(move || {
                        if let Ok(res) = c.core.emby_list_latest(s.to_args_with(json!({
                            "parent_id": vid,
                            "limit": 16,
                        }))) {
                            let (items, urls) = json_array_to_media_items(&res, &s.server, false);
                            if !items.is_empty() {
                                if let Ok(mut g) = slots_c.lock() {
                                    g[i] = Some((vid, vname, items, urls));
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
                if arrived.is_empty() {
                    continue;
                }

                let mut batch_urls: Vec<(usize, Vec<(usize, String)>)> =
                    Vec::with_capacity(arrived.len());
                let mut batch_rows: Vec<(
                    String,
                    String,
                    Vec<(MediaCardDto, Option<images::DecodedImage>)>,
                )> = Vec::with_capacity(arrived.len());
                for (id, title, items, urls) in arrived {
                    let s_idx = next_shelf_idx;
                    next_shelf_idx += 1;
                    let (prefilled, missing_urls) = split_prefilled_posters(items, urls, 330);
                    if !missing_urls.is_empty() {
                        batch_urls.push((s_idx, missing_urls));
                    }
                    batch_rows.push((id, title, prefilled));
                }

                let ui_w_push = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w_push.upgrade() {
                        let model = ui.get_home_library_shelves();
                        if let Some(vm) = model.as_any().downcast_ref::<VecModel<HomeShelfData>>() {
                            for (id, title, prefilled) in batch_rows {
                                vm.push(HomeShelfData {
                                    id: SharedString::from(id),
                                    title: SharedString::from(title),
                                    items: build_prefilled_model(prefilled),
                                });
                            }
                        }
                    }
                });

                for (shelf_idx, urls) in batch_urls {
                    let prio = if shelf_idx < 2 {
                        Priority::Normal
                    } else {
                        Priority::Low
                    };
                    let ui_w = ctx.ui.clone();
                    images::batch_load_for_indices_scoped(
                        &ctx.core,
                        Scope::Home,
                        prio,
                        urls,
                        330,
                        move |item_idx, decoded| {
                            let ui_w = ui_w.clone();
                            let _ = slint::invoke_from_event_loop(move || {
                                let Some(ui) = ui_w.upgrade() else {
                                    return;
                                };
                                let shelves_model = ui.get_home_library_shelves();
                                if let Some(shelf) = shelves_model.row_data(shelf_idx) {
                                    if let Some(vec_model) = shelf
                                        .items
                                        .as_any()
                                        .downcast_ref::<VecModel<MediaItemData>>()
                                    {
                                        if let Some(mut row) = vec_model.row_data(item_idx) {
                                            row.poster = decoded.to_slint();
                                            row.has_poster = true;
                                            vec_model.set_row_data(item_idx, row);
                                        }
                                    }
                                }
                            });
                        },
                    );
                }
            }

            // 5. 兜底最新入库：仅在分库书架全部为空时才请求，避免在隐藏状态下白白拉取 20 张不可见海报
            if next_shelf_idx == 0 && images::current_generation(Scope::Home) == home_gen {
                let (latest, urls) = ctx
                    .core
                    .emby_list_latest(sess.to_args_with(json!({ "limit": 20 })))
                    .map(|v| json_array_to_media_items(&v, &sess.server, false))
                    .unwrap_or_default();
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_home_latest(to_slint_model(latest));
                    }
                });
                patch_model_poster_scoped(
                    ctx.ui.clone(),
                    Scope::Home,
                    Priority::Normal,
                    urls,
                    &ctx.core,
                    330,
                    |ui| ui.get_home_latest(),
                );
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

    // 4. 精选合集(按 prefs.getHomeSettings 当前服开关控制，排在首页最底部，低优加载)
    {
        let ctx = ctx.clone();
        let sess = sess.clone();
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
            if let Ok(res) = ctx.core.emby_list_collections(sess.to_args()) {
                if images::current_generation(Scope::Home) != home_gen {
                    return;
                }
                let (items, urls) = json_array_to_media_items(&res, &sess.server, false);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_home_collections(to_slint_model(items));
                    }
                });
                patch_model_poster_scoped(
                    ctx.ui.clone(),
                    Scope::Home,
                    Priority::Low,
                    urls,
                    &ctx.core,
                    330,
                    |ui| ui.get_home_collections(),
                );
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

    let slint_slide = slide.clone();
    let side_for_ui = side_slides.clone();
    let ui_weak = ctx.ui.clone();
    let idx_i32 = idx_usize as i32;
    let cnt_i32 = count as i32;
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            // 收集旧 Hero 和旧右侧已解码好的图片，切换时立即复用零黑闪
            let mut cached_imgs: std::collections::HashMap<String, Image> =
                std::collections::HashMap::new();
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
            if let Some(img) = cached_imgs.get(next_hero.id.as_str()) {
                next_hero.backdrop = img.clone();
                next_hero.has_backdrop = true;
            }

            let side_rows: Vec<HeroSlideData> = side_for_ui
                .iter()
                .map(|s| {
                    let mut row = s.into_slint();
                    if let Some(img) = cached_imgs.get(row.id.as_str()) {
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

    // 最高优按顺序加载右侧 3 张 16:9 轮换大卡高清剧照 (640px)
    for (slot_idx, s) in side_slides.into_iter().enumerate() {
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

    if !slide.logo_url.is_empty() {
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
