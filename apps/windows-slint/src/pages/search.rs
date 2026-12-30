use std::rc::Rc;
use std::sync::atomic::{AtomicU64, Ordering};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, Priority, Scope};
use crate::{AggregateSearchGroup, MediaItemData};

use super::{
    AppCtx, build_prefilled_model, json_array_to_media_items, patch_model_poster_scoped, servers,
    split_prefilled_posters, str_field, to_slint_model,
};

static QUICK_SEQ: AtomicU64 = AtomicU64::new(0);
static SUGGEST_SEQ: AtomicU64 = AtomicU64::new(0);

fn fetch_suggestions(ctx: &AppCtx, q: &str, limit: usize) -> Vec<SharedString> {
    ctx.core
        .emby_search_suggest(json!({ "query": q, "limit": limit }))
        .ok()
        .and_then(|v| {
            v.as_array().map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(SharedString::from)
                    .collect()
            })
        })
        .unwrap_or_default()
}

/// 搜索页输入防抖 180ms 走爱奇艺首字母/关键词在线联想。
pub fn suggest(ctx: &AppCtx, query: String) {
    let q = query.trim().to_string();
    let ticket = SUGGEST_SEQ.fetch_add(1, Ordering::SeqCst) + 1;
    if q.is_empty() {
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_search_suggestions(ModelRc::from(Rc::new(VecModel::<SharedString>::default())));
            }
        });
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        std::thread::sleep(std::time::Duration::from_millis(180));
        if SUGGEST_SEQ.load(Ordering::SeqCst) != ticket {
            return;
        }
        let items = fetch_suggestions(&ctx, &q, 8);
        if SUGGEST_SEQ.load(Ordering::SeqCst) != ticket {
            return;
        }
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if SUGGEST_SEQ.load(Ordering::SeqCst) != ticket {
                return;
            }
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_search_suggestions(ModelRc::from(Rc::new(VecModel::from(items))));
            }
        });
    });
}

/// 加载搜索历史(最多 8 条, prefs.getPrefs.search_history)。
pub fn load_history(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let history: Vec<SharedString> = ctx
            .core
            .prefs_get_prefs(json!({}))
            .ok()
            .and_then(|v| {
                v.get("search_history").and_then(Value::as_array).map(|arr| {
                    arr.iter()
                        .filter_map(Value::as_str)
                        .take(8)
                        .map(SharedString::from)
                        .collect()
                })
            })
            .unwrap_or_default();
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_search_history(ModelRc::from(Rc::new(VecModel::from(history))));
            }
        });
    });
}

/// 仅在用户点击打开搜索结果时记录搜索词(UI_PC.md §7.4)。
pub fn record_history(ctx: &AppCtx, query: String) {
    let q = query.trim().to_string();
    if q.is_empty() {
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Ok(res) = ctx.core.prefs_push_search(json!({ "query": q })) {
            let items: Vec<SharedString> = res
                .get("items")
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .filter_map(Value::as_str)
                        .take(8)
                        .map(SharedString::from)
                        .collect()
                })
                .unwrap_or_default();
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_search_history(ModelRc::from(Rc::new(VecModel::from(items))));
                }
            });
        }
    });
}

pub fn clear_history(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx.core.prefs_set_prefs(json!({ "search_history": [] }));
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_search_history(ModelRc::from(Rc::new(VecModel::<SharedString>::default())));
            }
        });
    });
}

/// 进入库内搜索模式(互斥: 有范围时隐藏跨服聚合开关, UI_PC.md §7.4)。
pub fn open_library_search(ctx: &AppCtx, parent_id: String, parent_name: String) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_search_person_mode(false);
            ui.set_search_scope_id(parent_id.into());
            ui.set_search_scope_name(parent_name.into());
            ui.set_search_aggregate(false);
            ui.set_search_header_title("库内搜索".into());
            ui.set_search_results(to_slint_model(Vec::new()));
            ui.set_search_agg_groups(ModelRc::from(Rc::new(
                VecModel::<AggregateSearchGroup>::default(),
            )));
        }
    });
    load_history(ctx);
    ctx.navigate("search");
}

pub fn clear_scope(ctx: &AppCtx) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_search_scope_id("".into());
            ui.set_search_scope_name("".into());
            ui.set_search_header_title("搜索".into());
        }
    });
}

/// Ctrl+K 快捷搜索浮层防抖 250ms 实时查询。
pub fn quick_search(ctx: &AppCtx, query: String) {
    let q = query.trim().to_string();
    let ticket = QUICK_SEQ.fetch_add(1, Ordering::SeqCst) + 1;
    if q.is_empty() {
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_quick_search_suggestions(ModelRc::from(Rc::new(
                    VecModel::<SharedString>::default(),
                )));
                ui.set_quick_search_results(to_slint_model(Vec::new()));
            }
        });
        return;
    }
    // 1) 在线首字母/关键词联想（不依赖 Emby 登录会话，180ms 防抖）
    {
        let c_sug = ctx.clone();
        let q_sug = q.clone();
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(180));
            if QUICK_SEQ.load(Ordering::SeqCst) != ticket {
                return;
            }
            let items = fetch_suggestions(&c_sug, &q_sug, 5);
            if QUICK_SEQ.load(Ordering::SeqCst) != ticket {
                return;
            }
            let ui_weak = c_sug.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if QUICK_SEQ.load(Ordering::SeqCst) != ticket {
                    return;
                }
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_quick_search_suggestions(ModelRc::from(Rc::new(VecModel::from(items))));
                }
            });
        });
    }
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        std::thread::sleep(std::time::Duration::from_millis(250));
        if QUICK_SEQ.load(Ordering::SeqCst) != ticket {
            return;
        }
        let args = sess.to_args_with(json!({
            "query": q,
            "types": ["Movie", "Series"],
            "limit": 8,
        }));
        let (items, urls) = ctx
            .core
            .emby_search(args)
            .map(|v| json_array_to_media_items(&v, &sess.server, false))
            .unwrap_or_default();
        if QUICK_SEQ.load(Ordering::SeqCst) != ticket {
            return;
        }
        let (prefilled, missing) = split_prefilled_posters(items, urls, 160);
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if QUICK_SEQ.load(Ordering::SeqCst) != ticket {
                return;
            }
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_quick_search_results(build_prefilled_model(prefilled));
            }
        });
        if !missing.is_empty() {
            patch_model_poster_scoped(
                ctx.ui.clone(),
                Scope::Global,
                Priority::Hero,
                missing,
                &ctx.core,
                160,
                |ui| ui.get_quick_search_results(),
            );
        }
    });
}

/// 执行搜索(支持: 显式 types + 包括集 + 库内范围 + 跨服聚合分组 + 单台失败明示)。
pub fn run(ctx: &AppCtx, query: String, filter_type: String) {
    let q = query.trim().to_string();
    if q.is_empty() {
        return;
    }
    // 正式提交搜索时立即作废进行中的联想请求并收起联想列表（防止刚选完又被防抖回填）
    SUGGEST_SEQ.fetch_add(1, Ordering::SeqCst);
    QUICK_SEQ.fetch_add(1, Ordering::SeqCst);
    if let Some(ui) = ctx.ui.upgrade() {
        ui.set_search_suggestions(ModelRc::from(Rc::new(VecModel::<SharedString>::default())));
        ui.set_quick_search_suggestions(ModelRc::from(Rc::new(VecModel::<SharedString>::default())));
    }
    let Some(sess) = ctx.current_session() else {
        ctx.toast("请先连接 Emby 服务器", true);
        return;
    };

    let (include_eps, aggregate, scope_id) = ctx
        .ui
        .upgrade()
        .map(|u| {
            (
                u.get_search_include_episodes(),
                u.get_search_aggregate(),
                u.get_search_scope_id().to_string(),
            )
        })
        .unwrap_or((false, false, String::new()));

    let use_aggregate = aggregate && scope_id.is_empty();
    let search_gen = images::begin_scope(Scope::Search);
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let ft_ui = filter_type.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_search_person_mode(false);
            ui.set_search_filter_type(ft_ui.into());
            ui.set_search_suggestions(ModelRc::from(Rc::new(VecModel::<SharedString>::default())));
            ui.set_search_loading(true);
            ui.set_search_error("".into());
        }
    });

    std::thread::spawn(move || {
        if use_aggregate {
            match ctx.core.emby_aggregate_search(json!({
                "query": q,
                "include_episodes": include_eps,
            })) {
                Ok(val) => {
                    let mut groups = Vec::new();
                    let mut all_urls: Vec<(usize, Vec<(usize, String)>)> = Vec::new();
                    if let Some(arr) = val.as_array() {
                        for (g_idx, grp) in arr.iter().enumerate() {
                            let server_id = str_field(grp, "server_id");
                            let server_name = str_field(grp, "server_name");
                            let err_text = grp
                                .get("error")
                                .and_then(Value::as_str)
                                .unwrap_or("")
                                .to_string();
                            let raw_items = grp.get("items").cloned().unwrap_or(Value::Null);
                            let (items, urls) =
                                json_array_to_media_items(&raw_items, &server_id, false);
                            if !items.is_empty() || !err_text.is_empty() {
                                let (prefilled, missing) = split_prefilled_posters(items, urls, 320);
                                let idx_out = groups.len();
                                if !missing.is_empty() {
                                    all_urls.push((idx_out, missing));
                                }
                                groups.push((server_id, server_name, err_text, prefilled));
                            }
                            let _ = g_idx;
                        }
                    }
                    let ui_weak = ctx.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_weak.upgrade() {
                            let slint_groups: Vec<AggregateSearchGroup> = groups
                                .into_iter()
                                .map(|(sid, sname, err, prefilled)| AggregateSearchGroup {
                                    server_id: SharedString::from(sid),
                                    server_name: SharedString::from(sname),
                                    error_text: SharedString::from(err),
                                    items: build_prefilled_model(prefilled),
                                })
                                .collect();
                            ui.set_search_agg_groups(ModelRc::from(Rc::new(VecModel::from(
                                slint_groups,
                            ))));
                            ui.set_search_results(to_slint_model(Vec::new()));
                            ui.set_search_loading(false);
                        }
                    });
                    if images::current_generation(Scope::Search) != search_gen {
                        return;
                    }
                    for (g_idx, urls) in all_urls {
                        let prio = if g_idx == 0 {
                            Priority::Primary
                        } else {
                            Priority::Normal
                        };
                        let ui_w = ctx.ui.clone();
                        images::batch_load_for_indices_scoped(
                            &ctx.core,
                            Scope::Search,
                            prio,
                            urls,
                            320,
                            move |i_idx, dec| {
                            let rounded = dec.to_rounded_poster_card();
                            let ui_w = ui_w.clone();
                            let _ = slint::invoke_from_event_loop(move || {
                                if let Some(ui) = ui_w.upgrade() {
                                    let g_model = ui.get_search_agg_groups();
                                    if let Some(grp) = g_model.row_data(g_idx) {
                                        if let Some(vm) =
                                            grp.items.as_any().downcast_ref::<VecModel<MediaItemData>>()
                                        {
                                            if let Some(mut row) = vm.row_data(i_idx) {
                                                row.poster = rounded.to_slint();
                                                row.has_poster = true;
                                                vm.set_row_data(i_idx, row);
                                            }
                                        }
                                    }
                                }
                            });
                        });
                    }
                }
                Err(e) => {
                    let msg = e.advice();
                    let ui_weak = ctx.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_weak.upgrade() {
                            ui.set_search_error(msg.into());
                            ui.set_search_loading(false);
                        }
                    });
                }
            }
            return;
        }

        // 单服 / 库内搜索: 显式传 types(UI_PC.md §7.4: 不传默认包含分集)
        let types: Vec<&str> = match filter_type.as_str() {
            "Movie" => vec!["Movie"],
            "Series" => vec!["Series"],
            _ => {
                if include_eps {
                    vec!["Movie", "Series", "Episode"]
                } else {
                    vec!["Movie", "Series"]
                }
            }
        };
        let mut payload = json!({
            "query": q,
            "types": types,
            "limit": 60,
        });
        if !scope_id.is_empty() {
            payload["parent_id"] = json!(scope_id);
        }

        match ctx.core.emby_search(sess.to_args_with(payload)) {
            Ok(v) => {
                if images::current_generation(Scope::Search) != search_gen {
                    return;
                }
                let (items, urls) = json_array_to_media_items(&v, &sess.server, false);
                let (prefilled, missing) = split_prefilled_posters(items, urls, 330);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_search_agg_groups(ModelRc::from(Rc::new(
                            VecModel::<AggregateSearchGroup>::default(),
                        )));
                        ui.set_search_results(build_prefilled_model(prefilled));
                        ui.set_search_loading(false);
                    }
                });
                if !missing.is_empty() {
                    patch_model_poster_scoped(
                        ctx.ui.clone(),
                        Scope::Search,
                        Priority::Primary,
                        missing,
                        &ctx.core,
                        330,
                        |ui| ui.get_search_results(),
                    );
                }
            }
            Err(e) => {
                let msg = e.advice();
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_search_error(msg.into());
                        ui.set_search_loading(false);
                    }
                });
            }
        }
    });
}

/// 打开跨服聚合搜索里的条目: 若属于非当前服务器, 先自动切服再进详情。
pub fn open_aggregate_item(ctx: &AppCtx, server_id: String, item_id: String) {
    let cur_srv = ctx
        .current_session()
        .map(|s| s.server)
        .unwrap_or_default();
    if cur_srv == server_id || server_id.is_empty() {
        super::detail::open(ctx, item_id, "search");
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if let Ok(_) = ctx
            .core
            .account_set_active_server(json!({ "server_id": server_id }))
        {
            servers::refresh_accounts_silent(&ctx);
            super::detail::open(&ctx, item_id, "search");
        } else {
            ctx.toast("无法切换到目标服务器", true);
        }
    });
}

/// 独立人物详情页(UI_PC.md §7.16): emby.personDetail 与 emby.personItems 并发拉取。
pub fn open_person_works(ctx: &AppCtx, person_id: String, person_name: String) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    ctx.push_nav("detail");
    let ctx = ctx.clone();
    let pname_ui = person_name.clone();
    let pid_lookup = person_id.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            // 优先复用详情页演职员卡里已解码的人像与角色，秒出图且避免接口缺图时变空白
            let mut seed_photo: Option<slint::Image> = None;
            let mut seed_role = String::new();
            let cast = ui.get_detail_cast();
            for i in 0..cast.row_count() {
                if let Some(row) = cast.row_data(i) {
                    if row.id.as_str() == pid_lookup.as_str() {
                        if row.has_photo {
                            seed_photo = Some(row.photo);
                        }
                        if !row.role.is_empty() {
                            seed_role = row.role.to_string();
                        }
                        break;
                    }
                }
            }
            ui.set_search_person_mode(true);
            ui.set_person_name(pname_ui.into());
            ui.set_person_role(seed_role.into());
            ui.set_person_meta("".into());
            ui.set_person_bio("".into());
            ui.set_person_detail_loading(true);
            if let Some(img) = seed_photo {
                ui.set_person_photo(img);
                ui.set_person_has_photo(true);
            } else {
                ui.set_person_has_photo(false);
            }
            ui.set_search_results(to_slint_model(Vec::new()));
            ui.set_search_loading(true);
        }
    });
    images::begin_scope(Scope::Search);
    ctx.navigate("search");

    // 1) 人物头像（Emby 直接取 Primary；UHD 与 TMDB 兜底从 person_detail 的 image_url 补载/升级）
    if !sess.is_uhd() {
        let photo_url = images::emby_image_url(&sess.server, &person_id, "Primary");
        let ui_w_img = ctx.ui.clone();
        images::load_with_priority(
            &ctx.core,
            Scope::Search,
            Priority::Hero,
            photo_url,
            360,
            move |dec| {
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w_img.upgrade() {
                        ui.set_person_photo(dec.to_slint());
                        ui.set_person_has_photo(true);
                    }
                });
            },
        );
    }

    // 2) 并发拉取人物详情(简介/出生地/生卒/职业 + TMDB 补齐)
    {
        let c = ctx.clone();
        let s = sess.clone();
        let pid = person_id.clone();
        let pname_req = person_name.clone();
        std::thread::spawn(move || {
            let res = c.core.emby_person_detail(s.to_args_with(json!({
                "person_id": pid,
                "person_name": pname_req,
            })));
            match res {
                Ok(d) => {
                    let name = {
                        let n = str_field(&d, "name");
                        if n.is_empty() { person_name } else { n }
                    };
                    let bio = str_field(&d, "overview").trim().to_string();
                    let birth = str_field(&d, "birthday");
                    let birth_short = birth.split('T').next().unwrap_or("").trim().to_string();
                    let death = str_field(&d, "death_day");
                    let death_short = death.split('T').next().unwrap_or("").trim().to_string();
                    let birth_place = str_field(&d, "birth_place").trim().to_string();
                    let known_for = str_field(&d, "known_for").trim().to_string();

                    let mut meta_parts = Vec::new();
                    if !birth_short.is_empty() {
                        meta_parts.push(format!("生于 {birth_short}"));
                    }
                    if !death_short.is_empty() {
                        meta_parts.push(format!("卒于 {death_short}"));
                    }
                    if !birth_place.is_empty() {
                        meta_parts.push(birth_place);
                    }
                    let meta = meta_parts.join("  ·  ");

                    let direct_img = str_field(&d, "image_url");
                    if !direct_img.is_empty() {
                        let ui_w_img = c.ui.clone();
                        images::load_with_priority(
                            &c.core,
                            Scope::Search,
                            Priority::Hero,
                            direct_img,
                            360,
                            move |dec| {
                                let _ = slint::invoke_from_event_loop(move || {
                                    if let Some(ui) = ui_w_img.upgrade() {
                                        ui.set_person_photo(dec.to_slint());
                                        ui.set_person_has_photo(true);
                                    }
                                });
                            },
                        );
                    }
                    let ui_w = c.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w.upgrade() {
                            ui.set_person_name(name.into());
                            if !known_for.is_empty() && ui.get_person_role().is_empty() {
                                ui.set_person_role(known_for.into());
                            }
                            ui.set_person_meta(meta.into());
                            ui.set_person_bio(bio.into());
                            ui.set_person_detail_loading(false);
                        }
                    });
                }
                Err(_) => {
                    let ui_w = c.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w.upgrade() {
                            ui.set_person_detail_loading(false);
                        }
                    });
                }
            }
        });
    }

    // 3) 并发拉取参演作品
    std::thread::spawn(move || {
        let (items, urls) = ctx
            .core
            .emby_person_items(sess.to_args_with(json!({
                "person_id": person_id,
                "limit": 80,
            })))
            .map(|v| json_array_to_media_items(&v, &sess.server, false))
            .unwrap_or_default();

        let (prefilled, missing) = split_prefilled_posters(items, urls, 330);
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_search_results(build_prefilled_model(prefilled));
                ui.set_search_loading(false);
            }
        });

        if !missing.is_empty() {
            patch_model_poster_scoped(
                ctx.ui.clone(),
                Scope::Search,
                Priority::Primary,
                missing,
                &ctx.core,
                330,
                |ui| ui.get_search_results(),
            );
        }
    });
}

pub fn clear_person_mode(ctx: &AppCtx) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_search_person_mode(false);
            ui.set_search_header_title("搜索".into());
            ui.set_search_results(to_slint_model(Vec::new()));
        }
    });
    // 从详情页点击演职员进入人物页时压入了 "detail"，返回时必须弹栈回到原详情页，而不是停留在搜索页
    ctx.go_back();
}
