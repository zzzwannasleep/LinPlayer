use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{LazyLock, Mutex};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};

use crate::core::images::{Priority, Scope};

use super::{
    AppCtx, MediaCardDto, build_prefilled_model, localmedia, patch_model_poster_scoped,
    split_prefilled_posters, str_field,
};

static WALL_GEN: AtomicU64 = AtomicU64::new(0);
static FILTER_GEN: AtomicU64 = AtomicU64::new(0);

#[derive(Clone)]
struct PwRawItem {
    card: MediaCardDto,
    poster_url: String,
    item_type: String,
    year: i32,
    rating: f64,
    title_lower: String,
    genres: Vec<String>,
    date_order: usize,
}

#[derive(Default)]
struct PwCache {
    server_id: String,
    items: Vec<PwRawItem>,
}

static ALL_ITEMS: LazyLock<Mutex<PwCache>> = LazyLock::new(|| Mutex::new(PwCache::default()));

fn parse_pw_raw_item(v: &Value, date_order: usize) -> PwRawItem {
    let id = str_field(v, "id");
    let title = {
        let n = str_field(v, "name");
        if n.is_empty() {
            str_field(v, "title")
        } else {
            n
        }
    };
    let item_type = str_field(v, "type_");
    let year_num = v
        .get("year")
        .and_then(Value::as_i64)
        .filter(|y| *y > 0)
        .unwrap_or(0) as i32;
    let year_str = if year_num > 0 {
        year_num.to_string()
    } else {
        String::new()
    };
    let rating_num = v
        .get("rating")
        .and_then(Value::as_f64)
        .filter(|r| *r > 0.0)
        .unwrap_or(0.0);
    let rating_str = if rating_num > 0.0 {
        format!("{rating_num:.1}")
    } else {
        String::new()
    };
    let played = v.get("played").and_then(Value::as_bool).unwrap_or(false);
    let unplayed_count = v
        .get("unplayed_item_count")
        .and_then(Value::as_i64)
        .unwrap_or(0) as i32;
    let runtime = v.get("runtime_secs").and_then(Value::as_f64).unwrap_or(0.0);
    let resume = v.get("resume_secs").and_then(Value::as_f64).unwrap_or(0.0);
    let progress = if runtime > 0.0 && resume > 0.0 {
        (resume / runtime).clamp(0.0, 1.0) as f32
    } else {
        0.0
    };

    let genres: Vec<String> = v
        .get("genres")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .collect()
        })
        .unwrap_or_default();

    let poster_url = str_field(v, "poster_url");
    let title_lower = title.to_lowercase();

    let card = MediaCardDto {
        id,
        title,
        subtitle: String::new(),
        year: year_str,
        rating: rating_str,
        badge: String::new(),
        remaining: String::new(),
        progress,
        played,
        unplayed_count,
    };

    PwRawItem {
        card,
        poster_url,
        item_type,
        year: year_num,
        rating: rating_num,
        title_lower,
        genres,
        date_order,
    }
}

fn matches_anime_genre(g: &str) -> bool {
    let low = g.to_ascii_lowercase();
    g.contains("动画") || g.contains("动漫") || low.contains("animation") || low.contains("anime")
}

fn matches_genre_filter(genres: &[String], filter_genre: &str) -> bool {
    if filter_genre.is_empty() || filter_genre == "all" {
        return true;
    }
    let aliases: &[&str] = match filter_genre {
        "剧情" => &["剧情", "drama"],
        "科幻" => &["科幻", "sci-fi", "science fiction"],
        "动作" => &["动作", "action"],
        "喜剧" => &["喜剧", "comedy"],
        "悬疑" => &["悬疑", "mystery"],
        "动画" => &["动画", "动漫", "animation", "anime"],
        "奇幻" => &["奇幻", "fantasy"],
        "冒险" => &["冒险", "adventure"],
        "犯罪" => &["犯罪", "crime"],
        "爱情" => &["爱情", "romance"],
        "惊悚" => &["惊悚", "thriller"],
        other => &[other],
    };
    genres.iter().any(|g| {
        let low = g.to_ascii_lowercase();
        aliases
            .iter()
            .any(|a| g.contains(a) || low.contains(&a.to_ascii_lowercase()))
    })
}

fn matches_year_filter(year: i32, filter_year: &str) -> bool {
    match filter_year {
        "" | "all" => true,
        "2019-2015" => (2015..=2019).contains(&year),
        "earlier" | "更早" => year > 0 && year < 2015,
        other => other.parse::<i32>().map(|y| year == y).unwrap_or(true),
    }
}

fn matches_type_filter(item: &PwRawItem, filter_type: &str) -> bool {
    match filter_type {
        "" | "all" => true,
        "movie" => item.item_type == "Movie",
        "series" => item.item_type == "Series",
        "anime" => item.genres.iter().any(|g| matches_anime_genre(g)),
        _ => true,
    }
}

/// 基于内存中的 `ALL_ITEMS` 毫秒级即时前端筛选与排序，零网络往返、零闪烁。
fn apply_filters_from_cache(ctx: &AppCtx) {
    let (filter_type, filter_year, filter_genre, sort_by) = ctx
        .ui
        .upgrade()
        .map(|u| {
            (
                u.get_pw_filter_type().to_string(),
                u.get_pw_filter_year().to_string(),
                u.get_pw_filter_genre().to_string(),
                u.get_pw_sort_by().to_string(),
            )
        })
        .unwrap_or_else(|| {
            (
                "all".into(),
                "all".into(),
                "all".into(),
                "DateCreated".into(),
            )
        });

    let snapshot: Vec<PwRawItem> = ALL_ITEMS
        .lock()
        .map(|g| g.items.clone())
        .unwrap_or_default();

    let mut filtered: Vec<PwRawItem> = snapshot
        .into_iter()
        .filter(|it| {
            matches_type_filter(it, &filter_type)
                && matches_year_filter(it.year, &filter_year)
                && matches_genre_filter(&it.genres, &filter_genre)
        })
        .collect();

    match sort_by.as_str() {
        "CommunityRating" => {
            filtered.sort_by(|a, b| {
                b.rating
                    .partial_cmp(&a.rating)
                    .unwrap_or(std::cmp::Ordering::Equal)
                    .then_with(|| b.year.cmp(&a.year))
                    .then_with(|| a.date_order.cmp(&b.date_order))
            });
        }
        "ProductionYear" => {
            filtered.sort_by(|a, b| {
                b.year
                    .cmp(&a.year)
                    .then_with(|| {
                        b.rating
                            .partial_cmp(&a.rating)
                            .unwrap_or(std::cmp::Ordering::Equal)
                    })
                    .then_with(|| a.date_order.cmp(&b.date_order))
            });
        }
        "SortName" => {
            filtered.sort_by(|a, b| {
                a.title_lower
                    .cmp(&b.title_lower)
                    .then_with(|| a.date_order.cmp(&b.date_order))
            });
        }
        _ => {
            filtered.sort_by_key(|it| it.date_order);
        }
    }

    let total_count = filtered.len() as i32;
    let mut cards = Vec::with_capacity(filtered.len());
    let mut poster_urls = Vec::with_capacity(filtered.len());
    for (idx, it) in filtered.into_iter().enumerate() {
        cards.push(it.card);
        if !it.poster_url.is_empty() {
            poster_urls.push((idx, it.poster_url));
        }
    }

    let fgen = FILTER_GEN.fetch_add(1, Ordering::SeqCst) + 1;
    let (prefilled_cards, missing_posters) = split_prefilled_posters(cards, poster_urls, 420);

    let ui_weak = ctx.ui.clone();
    let core = ctx.core.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if FILTER_GEN.load(Ordering::SeqCst) != fgen {
            return;
        }
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pw_items(build_prefilled_model(prefilled_cards));
            ui.set_pw_total_count(total_count);
            ui.set_pw_loading(false);
        }
    });

    if !missing_posters.is_empty() {
        patch_model_poster_scoped(
            ctx.ui.clone(),
            Scope::Library,
            Priority::Primary,
            missing_posters,
            &core,
            420,
            |ui| ui.get_pw_items(),
        );
    }
}

/// 完整加载当前本地/网盘源的海报墙（切源、登录成功、进入页面时调用）。
pub fn load(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    if !sess.is_scrapable() {
        return;
    }

    let sid = sess.canonical_server().to_string();
    let server_changed = ALL_ITEMS
        .lock()
        .map(|g| g.server_id != sid)
        .unwrap_or(true);

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            if server_changed {
                ui.set_pw_filter_type("all".into());
                ui.set_pw_filter_year("all".into());
                ui.set_pw_filter_genre("all".into());
                ui.set_pw_sort_by("DateCreated".into());
            }
            ui.set_pw_scroll_y(0.0);
        }
    });

    localmedia::sync_active_source_state(ctx);
    refresh_live(ctx);
}

/// 实时拉取全量已刮削影视并刷新当前海报墙（边扫边出图、扫描完成、TMDB 纠偏后调用，不重置滚动位置与筛选）。
pub fn refresh_live(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    if !sess.is_scrapable() {
        return;
    }

    let req_gen = WALL_GEN.fetch_add(1, Ordering::SeqCst) + 1;
    let ctx_c = ctx.clone();
    let has_cached = ALL_ITEMS
        .lock()
        .map(|g| g.server_id == sess.canonical_server() && !g.items.is_empty())
        .unwrap_or(false);

    if !has_cached {
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pw_loading(true);
            }
        });
    }

    std::thread::spawn(move || {
        let sid = sess.canonical_server().to_string();

        // 1. 检查刮削配置
        let cfg = ctx_c
            .core
            .localmedia_get_source_config(json!({ "server_id": sid }))
            .unwrap_or_else(|_| json!({}));
        let cfg_enabled = cfg.get("enabled").and_then(Value::as_bool).unwrap_or(false);

        // 2. 拉取未识别数量（同步顶栏「未识别 (N)」角标）
        let unmatched_total = ctx_c
            .core
            .localmedia_unmatched(json!({
                "server_id": sid,
                "start": 0,
                "limit": 1,
            }))
            .ok()
            .and_then(|v| v.get("total").and_then(Value::as_i64))
            .unwrap_or(0) as i32;

        // 3. 分页拉取全量已刮削影视，保证前端多维筛选精准无遗漏
        const PAGE_SIZE: usize = 200;
        const MAX_ITEMS: usize = 2400;
        let mut all_raw: Vec<PwRawItem> = Vec::new();
        let mut start: usize = 0;

        while all_raw.len() < MAX_ITEMS {
            let Ok(v) = ctx_c.core.emby_list_items_page(sess.to_args_with(json!({
                "parent_id": "localmedia:all",
                "query": {
                    "sort_by": "DateCreated",
                    "sort_order": "Descending",
                    "start_index": start,
                    "limit": PAGE_SIZE,
                },
            }))) else {
                break;
            };
            let total = v
                .get("total")
                .or_else(|| v.get("total_count"))
                .and_then(Value::as_u64)
                .unwrap_or(0) as usize;
            let Some(arr) = v.get("items").and_then(Value::as_array) else {
                break;
            };
            if arr.is_empty() {
                break;
            }
            let fetched = arr.len();
            for raw in arr {
                let order = all_raw.len();
                all_raw.push(parse_pw_raw_item(raw, order));
            }
            start += fetched;
            if (total > 0 && all_raw.len() >= total) || fetched < PAGE_SIZE {
                break;
            }
        }

        // 4. 顺带校准扫描状态，防止快速扫描结束时竞态导致进度条残留
        let scan_still_active = ctx_c
            .core
            .localmedia_scan_status(json!({ "server_id": sid }))
            .ok()
            .map(|st| str_field(&st, "state") == "scanning");

        if WALL_GEN.load(Ordering::SeqCst) != req_gen {
            return;
        }

        let scrape_configured = cfg_enabled || !all_raw.is_empty() || unmatched_total > 0;
        if let Ok(mut cache) = ALL_ITEMS.lock() {
            cache.server_id = sid;
            cache.items = all_raw;
        }

        let ui_weak = ctx_c.ui.clone();
        let c_apply = ctx_c.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if WALL_GEN.load(Ordering::SeqCst) != req_gen {
                return;
            }
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pw_scrape_configured(scrape_configured);
                ui.set_scan_unmatched_count(unmatched_total);
                if let Some(active) = scan_still_active {
                    ui.set_scan_active(active);
                }
            }
            apply_filters_from_cache(&c_apply);
        });
    });
}

pub fn set_filter_type(ctx: &AppCtx, filter_type: String) {
    if let Some(ui) = ctx.ui.upgrade() {
        ui.set_pw_filter_type(filter_type.into());
        ui.set_pw_scroll_y(0.0);
    }
    apply_filters_from_cache(ctx);
}

pub fn set_filter_year(ctx: &AppCtx, filter_year: String) {
    if let Some(ui) = ctx.ui.upgrade() {
        ui.set_pw_filter_year(filter_year.into());
        ui.set_pw_scroll_y(0.0);
    }
    apply_filters_from_cache(ctx);
}

pub fn set_filter_genre(ctx: &AppCtx, filter_genre: String) {
    if let Some(ui) = ctx.ui.upgrade() {
        ui.set_pw_filter_genre(filter_genre.into());
        ui.set_pw_scroll_y(0.0);
    }
    apply_filters_from_cache(ctx);
}

pub fn set_sort(ctx: &AppCtx, sort_by: String) {
    if let Some(ui) = ctx.ui.upgrade() {
        ui.set_pw_sort_by(sort_by.into());
        ui.set_pw_scroll_y(0.0);
    }
    apply_filters_from_cache(ctx);
}

pub fn reset_filters(ctx: &AppCtx) {
    if let Some(ui) = ctx.ui.upgrade() {
        ui.set_pw_filter_type("all".into());
        ui.set_pw_filter_year("all".into());
        ui.set_pw_filter_genre("all".into());
        ui.set_pw_scroll_y(0.0);
    }
    apply_filters_from_cache(ctx);
}
