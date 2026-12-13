use std::collections::HashMap;
use std::rc::Rc;
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, Priority, Scope};
use crate::core::metacache;
use crate::win_chrome;
use crate::{
    AggregateOverviewCard, CalendarDayTabData, CalendarEntryData, CalendarTimelineGroup,
    FavoriteEpisodeRow, FavoriteSeriesGroup, MediaItemData, RankingCategoryData,
};

use super::{
    AppCtx, MediaCardDto, build_prefilled_model, json_array_to_media_items, media_item_from_json,
    patch_model_poster_scoped, servers, split_prefilled_posters, str_field, to_slint_model,
};

const FAV_LIST_FRESH: Duration = Duration::from_secs(120);

#[derive(Clone)]
pub struct CalendarDto {
    pub key: String,
    pub title: String,
    pub subtitle: String,
    pub weekday: i32, // 0=周一..6=周日 (已按本地时区归一化)
    pub air_time: String,
    pub sort_minutes: i32, // 0..1439 为已知时刻，9999 为未知
    pub air_date: String,
    pub source: String,
    pub rating: String,
    pub rating_num: f64,
    pub in_library: bool,
    pub library_item_id: String,
    pub poster_url: String,
}

impl CalendarDto {
    fn into_slint(&self) -> CalendarEntryData {
        let mut poster = Image::default();
        let mut has_poster = false;
        if !self.poster_url.is_empty() {
            if let Some(cached) = images::try_cached(&self.poster_url, 260) {
                poster = cached.to_slint();
                has_poster = true;
            }
        }
        CalendarEntryData {
            key: SharedString::from(self.key.as_str()),
            title: SharedString::from(self.title.as_str()),
            subtitle: SharedString::from(self.subtitle.as_str()),
            weekday: self.weekday,
            air_time: SharedString::from(self.air_time.as_str()),
            air_date: SharedString::from(self.air_date.as_str()),
            source: SharedString::from(self.source.as_str()),
            rating: SharedString::from(self.rating.as_str()),
            in_library: self.in_library,
            library_item_id: SharedString::from(self.library_item_id.as_str()),
            poster,
            has_poster,
        }
    }
}

const WEEK_LABELS: [&str; 7] = ["周一", "周二", "周三", "周四", "周五", "周六", "周日"];

/// 解析 ISO8601 UTC 时刻（如 `"2026-07-06T14:30:00.000Z"`）并换算为本地 `(weekday_shift, HH:MM, sort_minutes)`。
fn parse_utc_iso_to_local_time(iso: &str, tz_offset_mins: i32) -> Option<(i32, String, i32)> {
    let (_, time_part) = iso.split_once('T')?;
    let hh: i32 = time_part.get(0..2)?.parse().ok()?;
    let mm: i32 = time_part.get(3..5)?.parse().ok()?;
    if !(0..=23).contains(&hh) || !(0..=59).contains(&mm) {
        return None;
    }
    let total = hh * 60 + mm + tz_offset_mins;
    let day_shift = total.div_euclid(1440);
    let local_mins = total.rem_euclid(1440);
    let lh = local_mins / 60;
    let lm = local_mins % 60;
    Some((day_shift, format!("{lh:02}:{lm:02}"), local_mins))
}

fn build_week_day_tabs(
    entries: &[CalendarDto],
    only_in_library: bool,
) -> (Vec<CalendarDayTabData>, i32, i32) {
    let (y, m, d, today_wd, _) = win_chrome::local_calendar_clock();
    let today_days = win_chrome::civil_to_days(y as i64, m as i64, d as i64);
    let monday_days = today_days - (today_wd as i64);

    let mut counts = [0i32; 7];
    let mut total = 0i32;
    for e in entries {
        if only_in_library && !e.in_library {
            continue;
        }
        let wd = e.weekday.clamp(0, 6) as usize;
        counts[wd] += 1;
        total += 1;
    }

    let mut tabs = Vec::with_capacity(7);
    for wd in 0..7 {
        let (_, dm, dd) = win_chrome::days_to_civil(monday_days + wd as i64);
        tabs.push(CalendarDayTabData {
            weekday: wd as i32,
            week_label: SharedString::from(WEEK_LABELS[wd]),
            date_label: SharedString::from(format!("{dm:02}-{dd:02}")),
            is_today: wd as i32 == today_wd,
            count: counts[wd],
        });
    }
    (tabs, today_wd, total)
}

fn rebuild_calendar_view(ctx: &AppCtx, selected_day: i32, only_in_library: bool) {
    let entries = ctx
        .calendar_cache
        .read()
        .map(|g| g.clone())
        .unwrap_or_default();
    let (day_tabs, today_wd, total_count) = build_week_day_tabs(&entries, only_in_library);

    // 组结构：(time_label, sub_label, is_today, has_exact_time, Vec<CalendarDto>)
    let mut raw_groups: Vec<(String, String, bool, bool, Vec<CalendarDto>)> = Vec::new();

    if selected_day == -1 {
        // 「全部一周」视图：从今天开始按一周 7 天顺序排列，便于先看今天与明天
        for offset in 0..7 {
            let wd = (today_wd + offset) % 7;
            let mut day_items: Vec<CalendarDto> = entries
                .iter()
                .filter(|e| e.weekday == wd && (!only_in_library || e.in_library))
                .cloned()
                .collect();
            if day_items.is_empty() {
                continue;
            }
            day_items.sort_by(|a, b| {
                a.sort_minutes
                    .cmp(&b.sort_minutes)
                    .then_with(|| {
                        b.rating_num
                            .partial_cmp(&a.rating_num)
                            .unwrap_or(std::cmp::Ordering::Equal)
                    })
                    .then_with(|| a.title.cmp(&b.title))
            });
            let tab = &day_tabs[wd as usize];
            let label = if tab.is_today {
                "今天".to_string()
            } else {
                tab.week_label.to_string()
            };
            let sub = format!("{} · {} 部", tab.date_label, day_items.len());
            raw_groups.push((label, sub, tab.is_today, true, day_items));
        }
    } else {
        // 单日时间轴视图（仿 Bilibili 新番时间表）：按本地精确放送时刻 HH:MM 纵向分组
        let wd = selected_day.clamp(0, 6);
        let mut day_items: Vec<CalendarDto> = entries
            .iter()
            .filter(|e| e.weekday == wd && (!only_in_library || e.in_library))
            .cloned()
            .collect();
        day_items.sort_by(|a, b| {
            a.sort_minutes
                .cmp(&b.sort_minutes)
                .then_with(|| {
                    b.rating_num
                        .partial_cmp(&a.rating_num)
                        .unwrap_or(std::cmp::Ordering::Equal)
                })
                .then_with(|| a.title.cmp(&b.title))
        });

        let is_today = wd == today_wd;
        let mut cur_key: Option<String> = None;
        for item in day_items {
            let slot_key = if item.air_time.is_empty() {
                "全天放送".to_string()
            } else {
                item.air_time.clone()
            };
            let has_exact = !item.air_time.is_empty();
            if cur_key.as_deref() == Some(slot_key.as_str()) {
                if let Some(last) = raw_groups.last_mut() {
                    last.4.push(item);
                }
            } else {
                cur_key = Some(slot_key.clone());
                raw_groups.push((slot_key, String::new(), is_today && has_exact, has_exact, vec![item]));
            }
        }
        for grp in &mut raw_groups {
            let n = grp.4.len();
            grp.1 = if grp.3 {
                format!("{n} 部更新")
            } else {
                format!("{n} 部 · 时刻待定")
            };
        }
    }

    // 收集需要异步加载的海报（优先按当前可见组顺序）
    let mut pending_posters: Vec<(usize, usize, String)> = Vec::new();
    for (g_idx, (_, _, _, _, items)) in raw_groups.iter().enumerate() {
        for (i_idx, item) in items.iter().enumerate() {
            if !item.poster_url.is_empty() && images::try_cached(&item.poster_url, 260).is_none() {
                pending_posters.push((g_idx, i_idx, item.poster_url.clone()));
            }
        }
    }

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let slint_groups: Vec<CalendarTimelineGroup> = raw_groups
                .into_iter()
                .map(|(tl, sl, is_t, exact, items)| {
                    let rows: Vec<CalendarEntryData> = items.iter().map(CalendarDto::into_slint).collect();
                    CalendarTimelineGroup {
                        time_label: SharedString::from(tl),
                        sub_label: SharedString::from(sl),
                        is_today: is_t,
                        has_exact_time: exact,
                        items: ModelRc::from(Rc::new(VecModel::from(rows))),
                    }
                })
                .collect();
            ui.set_calendar_days(ModelRc::from(Rc::new(VecModel::from(day_tabs))));
            ui.set_calendar_timeline_groups(ModelRc::from(Rc::new(VecModel::from(slint_groups))));
            ui.set_calendar_selected_day(selected_day);
            ui.set_calendar_total_count(total_count);
            ui.set_calendar_only_in_library(only_in_library);
        }
    });

    if !pending_posters.is_empty() {
        let urls: Vec<(usize, String)> = pending_posters
            .iter()
            .enumerate()
            .map(|(k, (_, _, u))| (k, u.clone()))
            .collect();
        let coord_map: Vec<(usize, usize)> = pending_posters
            .into_iter()
            .map(|(g, i, _)| (g, i))
            .collect();
        let ui_w = ctx.ui.clone();
        images::batch_load_for_indices_scoped(
            &ctx.core,
            Scope::Favorites,
            Priority::Primary,
            urls,
            260,
            move |k, dec| {
                let Some(&(g_idx, i_idx)) = coord_map.get(k) else {
                    return;
                };
                let ui_w = ui_w.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        let groups = ui.get_calendar_timeline_groups();
                        if let Some(grp) = groups.row_data(g_idx) {
                            if let Some(vm) =
                                grp.items.as_any().downcast_ref::<VecModel<CalendarEntryData>>()
                            {
                                if let Some(mut row) = vm.row_data(i_idx) {
                                    row.poster = dec.to_slint();
                                    row.has_poster = true;
                                    vm.set_row_data(i_idx, row);
                                }
                            }
                        }
                    }
                });
            },
        );
    }
}

pub fn select_calendar_day(ctx: &AppCtx, day: i32) {
    if let Ok(mut init) = ctx.calendar_day_initialized.write() {
        *init = true;
    }
    let only_lib = ctx
        .ui
        .upgrade()
        .map(|u| {
            u.set_calendar_scroll_y(0.0);
            u.get_calendar_only_in_library()
        })
        .unwrap_or(false);
    let cal_gen = images::begin_scope(Scope::Favorites);
    rebuild_calendar_view(ctx, day, only_lib);
    match_calendar_day_async(ctx, day, cal_gen);
}

pub fn toggle_calendar_only_in_library(ctx: &AppCtx, only_lib: bool) {
    let day = ctx
        .ui
        .upgrade()
        .map(|u| u.get_calendar_selected_day())
        .unwrap_or(0);
    let cal_gen = images::begin_scope(Scope::Favorites);
    rebuild_calendar_view(ctx, day, only_lib);
    match_calendar_day_async(ctx, day, cal_gen);
}

pub fn change_favorites_sort(ctx: &AppCtx, sort: String) {
    let ui_weak = ctx.ui.clone();
    let s_ui = sort.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_favorites_sort(s_ui.into());
        }
    });
    load_favorites(ctx);
}

struct FavEpDto {
    id: String,
    season_no: i64,
    episode_no: i64,
    code: String,
    title: String,
    subtitle: String,
}

struct FavSeriesDto {
    series_id: String,
    title: String,
    subtitle: String,
    rating: String,
    poster_url: String,
    is_series_favorited: bool,
    episodes: Vec<FavEpDto>,
}

fn emby_primary_url(server: &str, item_id: &str) -> String {
    let base = server.trim_end_matches('/');
    if base.is_empty() || item_id.is_empty() {
        String::new()
    } else {
        format!("{base}/emby/Items/{item_id}/Images/Primary?maxWidth=400&quality=90")
    }
}

fn parse_favorites_grouped(
    v: &Value,
    server: &str,
) -> (
    Vec<MediaCardDto>,
    Vec<String>,
    Vec<FavSeriesDto>,
    Vec<String>,
) {
    let Some(arr) = v.as_array() else {
        return (Vec::new(), Vec::new(), Vec::new(), Vec::new());
    };
    let mut movies: Vec<MediaCardDto> = Vec::new();
    let mut movie_urls: Vec<String> = Vec::new();
    let mut series_order: Vec<String> = Vec::new();
    let mut series_map: HashMap<String, FavSeriesDto> = HashMap::new();

    for raw in arr {
        let item_type = str_field(raw, "type_");
        let item_id = str_field(raw, "id");
        if item_id.is_empty() {
            continue;
        }
        if item_type.eq_ignore_ascii_case("Episode") {
            let sid = str_field(raw, "series_id");
            let group_key = if sid.is_empty() { item_id.clone() } else { sid };
            let sname = str_field(raw, "series_name");
            let ep_name = str_field(raw, "name");
            let s_no = raw.get("season_no").and_then(|x| x.as_i64()).unwrap_or(0);
            let e_no = raw.get("episode_no").and_then(|x| x.as_i64()).unwrap_or(0);
            let code = if s_no > 0 || e_no > 0 {
                format!("S{s_no:02}E{e_no:02}")
            } else {
                String::new()
            };
            let year = raw
                .get("year")
                .and_then(|x| x.as_i64())
                .filter(|&y| y > 0)
                .map(|y| y.to_string())
                .unwrap_or_default();
            let rating = raw
                .get("rating")
                .and_then(|x| x.as_f64())
                .filter(|&r| r > 0.0)
                .map(|r| format!("{r:.1}"))
                .unwrap_or_default();
            let ep_sub = match (year.is_empty(), rating.is_empty()) {
                (false, false) => format!("{year} · ★ {rating}"),
                (false, true) => year.clone(),
                (true, false) => format!("★ {rating}"),
                (true, true) => String::new(),
            };
            let entry = series_map.entry(group_key.clone()).or_insert_with(|| {
                series_order.push(group_key.clone());
                FavSeriesDto {
                    series_id: group_key.clone(),
                    title: if !sname.is_empty() {
                        sname.clone()
                    } else {
                        ep_name.clone()
                    },
                    subtitle: year.clone(),
                    rating: rating.clone(),
                    poster_url: emby_primary_url(server, &group_key),
                    is_series_favorited: false,
                    episodes: Vec::new(),
                }
            });
            if entry.title.is_empty() && !sname.is_empty() {
                entry.title = sname;
            }
            if !entry.episodes.iter().any(|e| e.id == item_id) {
                entry.episodes.push(FavEpDto {
                    id: item_id,
                    season_no: s_no,
                    episode_no: e_no,
                    code,
                    title: ep_name,
                    subtitle: ep_sub,
                });
            }
        } else if item_type.eq_ignore_ascii_case("Series") {
            let (card, poster_url) = media_item_from_json(raw, server, false);
            let entry = series_map.entry(item_id.clone()).or_insert_with(|| {
                series_order.push(item_id.clone());
                FavSeriesDto {
                    series_id: item_id.clone(),
                    title: card.title.clone(),
                    subtitle: card.subtitle.clone(),
                    rating: card.rating.clone(),
                    poster_url: if !poster_url.is_empty() {
                        poster_url.clone()
                    } else {
                        emby_primary_url(server, &item_id)
                    },
                    is_series_favorited: true,
                    episodes: Vec::new(),
                }
            });
            entry.is_series_favorited = true;
            if !card.title.is_empty() {
                entry.title = card.title;
            }
            if !card.subtitle.is_empty() {
                entry.subtitle = card.subtitle;
            }
            if !card.rating.is_empty() {
                entry.rating = card.rating;
            }
            if !poster_url.is_empty() {
                entry.poster_url = poster_url;
            }
        } else {
            let (card, poster_url) = media_item_from_json(raw, server, false);
            movies.push(card);
            movie_urls.push(poster_url);
        }
    }

    let mut series_list: Vec<FavSeriesDto> = Vec::with_capacity(series_order.len());
    let mut series_urls: Vec<String> = Vec::with_capacity(series_order.len());
    for key in series_order {
        if let Some(mut grp) = series_map.remove(&key) {
            grp.episodes
                .sort_by_key(|e| (e.season_no, e.episode_no, e.title.clone()));
            series_urls.push(grp.poster_url.clone());
            series_list.push(grp);
        }
    }

    (movies, movie_urls, series_list, series_urls)
}

fn render_favorites_grouped_to_ui(c: &AppCtx, server: &str, v: &Value) {
    let (items, urls) = json_array_to_media_items(v, server, false);
    let (all_prefilled, _) = split_prefilled_posters(items, urls, 330);

    let (movies, movie_urls, series_list, series_urls) = parse_favorites_grouped(v, server);
    let movie_url_pairs: Vec<(usize, String)> = movie_urls
        .into_iter()
        .enumerate()
        .filter(|(_, u)| !u.is_empty())
        .collect();
    let (movies_prefilled, movies_missing) = split_prefilled_posters(movies, movie_url_pairs, 330);

    let mut series_prefilled: Vec<(FavSeriesDto, Option<images::DecodedImage>)> =
        Vec::with_capacity(series_list.len());
    let mut series_missing: Vec<(usize, String)> = Vec::new();
    for (idx, (grp, url)) in series_list.into_iter().zip(series_urls.into_iter()).enumerate() {
        let cached = images::try_cached_best(&url, 330);
        let exact = cached.as_ref().is_some_and(images::CachedMatch::is_exact);
        if !exact && !url.is_empty() {
            series_missing.push((idx, url));
        }
        series_prefilled.push((grp, cached.map(images::CachedMatch::into_image)));
    }

    let ui_weak = c.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_favorites_items(build_prefilled_model(all_prefilled));
            ui.set_favorites_movies(build_prefilled_model(movies_prefilled));
            let s_rows: Vec<FavoriteSeriesGroup> = series_prefilled
                .into_iter()
                .map(|(grp, dec)| {
                    let eps: Vec<FavoriteEpisodeRow> = grp
                        .episodes
                        .into_iter()
                        .map(|e| FavoriteEpisodeRow {
                            id: SharedString::from(e.id),
                            code: SharedString::from(e.code),
                            title: SharedString::from(e.title),
                            subtitle: SharedString::from(e.subtitle),
                        })
                        .collect();
                    let ep_cnt = eps.len() as i32;
                    let (poster, has_poster) = match dec {
                        Some(d) => (d.to_slint(), true),
                        None => (Image::default(), false),
                    };
                    FavoriteSeriesGroup {
                        series_id: SharedString::from(grp.series_id),
                        title: SharedString::from(grp.title),
                        subtitle: SharedString::from(grp.subtitle),
                        rating: SharedString::from(grp.rating),
                        poster,
                        has_poster,
                        is_series_favorited: grp.is_series_favorited,
                        episode_count: ep_cnt,
                        episodes: ModelRc::from(Rc::new(VecModel::from(eps))),
                    }
                })
                .collect();
            ui.set_favorites_series(ModelRc::from(Rc::new(VecModel::from(s_rows))));
            ui.set_favorites_loading(false);
        }
    });

    if !movies_missing.is_empty() {
        patch_model_poster_scoped(
            c.ui.clone(),
            Scope::Favorites,
            Priority::Primary,
            movies_missing,
            &c.core,
            330,
            |ui| ui.get_favorites_movies(),
        );
    }

    if !series_missing.is_empty() {
        let ui_w = c.ui.clone();
        images::batch_load_for_indices_scoped(
            &c.core,
            Scope::Favorites,
            Priority::Primary,
            series_missing,
            330,
            move |idx, decoded| {
                let ui_w2 = ui_w.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    let Some(ui) = ui_w2.upgrade() else {
                        return;
                    };
                    if let Some(vm) = ui
                        .get_favorites_series()
                        .as_any()
                        .downcast_ref::<VecModel<FavoriteSeriesGroup>>()
                    {
                        if let Some(mut row) = vm.row_data(idx) {
                            row.poster = decoded.to_slint();
                            row.has_poster = true;
                            vm.set_row_data(idx, row);
                        }
                    }
                });
            },
        );
    }
}

pub fn load_favorites(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let sort = ctx
        .ui
        .upgrade()
        .map(|u| u.get_favorites_sort().to_string())
        .unwrap_or_else(|| "默认".into());

    let fav_gen = images::begin_scope(Scope::Favorites);
    let fav_key = format!("{}|fav:{sort}", sess.cache_scope());
    let has_cached = metacache::get(&fav_key, FAV_LIST_FRESH).is_some();
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            if !has_cached {
                ui.set_favorites_loading(true);
            }
            ui.set_favorites_error("".into());
        }
    });

    std::thread::spawn(move || {
        if let Some(hit) = metacache::get(&fav_key, FAV_LIST_FRESH) {
            if images::current_generation(Scope::Favorites) != fav_gen {
                return;
            }
            render_favorites_grouped_to_ui(&ctx, &sess.server, &hit.value);
            if !hit.is_fresh {
                let c_bg = ctx.clone();
                let s_bg = sess.clone();
                let fk = fav_key.clone();
                let sort_bg = sort.clone();
                let old_v = hit.value;
                metacache::schedule_bg_refresh(fk.clone(), Duration::from_millis(500), move || {
                    if let Ok(fresh) = c_bg
                        .core
                        .emby_list_favorites(s_bg.to_args_with(json!({ "sort": sort_bg })))
                    {
                        metacache::put(&fk, fresh.clone());
                        if fresh != old_v
                            && images::current_generation(Scope::Favorites) == fav_gen
                        {
                            render_favorites_grouped_to_ui(&c_bg, &s_bg.server, &fresh);
                        }
                    }
                });
            }
            return;
        }

        match ctx
            .core
            .emby_list_favorites(sess.to_args_with(json!({ "sort": sort })))
        {
            Ok(v) => {
                metacache::put(&fav_key, v.clone());
                if images::current_generation(Scope::Favorites) != fav_gen {
                    return;
                }
                render_favorites_grouped_to_ui(&ctx, &sess.server, &v);
            }
            Err(e) => {
                let msg = e.advice();
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_favorites_error(msg.into());
                        ui.set_favorites_loading(false);
                    }
                });
            }
        }
    });
}

/// 排行榜: 先拉取 emby.rankingCategories 可用分类, 再按 category_id 调 emby.rankingFetch。
/// 失败原样显示, 不吞成空表(UI_PC.md §7.13)。
pub fn load_rankings(ctx: &AppCtx, force_refresh: bool) {
    images::begin_scope(Scope::Favorites);
    let ctx = ctx.clone();
    let cur_cat = ctx
        .ui
        .upgrade()
        .map(|u| u.get_ranking_active_cat().to_string())
        .unwrap_or_default();

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_favorites_loading(true);
            ui.set_ranking_error("".into());
        }
    });

    std::thread::spawn(move || {
        let mut cats: Vec<(String, String, String, String)> = Vec::new();
        let is_uhd = ctx
            .current_session()
            .map(|s| s.is_uhd())
            .unwrap_or(false);
        if is_uhd {
            cats.push((
                "uhd_hot_all".into(),
                "UHD 30 日热播".into(),
                "UHD".into(),
                "uhd".into(),
            ));
            cats.push((
                "uhd_hot_movie".into(),
                "UHD 热门电影".into(),
                "UHD".into(),
                "uhd".into(),
            ));
            cats.push((
                "uhd_hot_tv".into(),
                "UHD 热门剧集".into(),
                "UHD".into(),
                "uhd".into(),
            ));
        }
        if let Ok(val) = ctx.core.emby_ranking_categories(json!({})) {
            if let Some(arr) = val.as_array() {
                for c in arr {
                    let id = str_field(c, "id");
                    let name = {
                        let lbl = str_field(c, "label");
                        if !lbl.is_empty() {
                            lbl
                        } else {
                            str_field(c, "name")
                        }
                    };
                    let group = str_field(c, "group");
                    let source = str_field(c, "source");
                    if !id.is_empty() {
                        cats.push((
                            id,
                            if name.is_empty() { "榜单".into() } else { name },
                            group,
                            source,
                        ));
                    }
                }
            }
        }

        let target_cat = if !cur_cat.is_empty() && cats.iter().any(|(id, _, _, _)| id == &cur_cat) {
            cur_cat
        } else if is_uhd {
            "uhd_hot_all".to_string()
        } else {
            // 优先默认展示 TMDB 电影本周趋势，其次任意首榜
            cats.iter()
                .find(|(id, _, _, _)| id == "movie_trending_week")
                .or_else(|| cats.first())
                .map(|(id, _, _, _)| id.clone())
                .unwrap_or_default()
        };

        let cat_rows: Vec<RankingCategoryData> = cats
            .iter()
            .map(|(id, name, group, source)| RankingCategoryData {
                id: SharedString::from(id.as_str()),
                name: SharedString::from(name.as_str()),
                group: SharedString::from(group.as_str()),
                source: SharedString::from(source.as_str()),
            })
            .collect();
        let target_ui = target_cat.clone();
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_ranking_categories(ModelRc::from(Rc::new(VecModel::from(cat_rows))));
                ui.set_ranking_active_cat(target_ui.into());
            }
        });

        if target_cat.is_empty() {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_ranking_error("当前构建未配置排行榜上游凭据，暂无可用分类".into());
                    ui.set_favorites_loading(false);
                }
            });
            return;
        }

        fetch_ranking_category(&ctx, target_cat, force_refresh);
    });
}

pub fn select_ranking_category(ctx: &AppCtx, category_id: String, force_refresh: bool) {
    images::begin_scope(Scope::Favorites);
    let ui_weak = ctx.ui.clone();
    let cid_ui = category_id.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_ranking_active_cat(cid_ui.into());
            ui.set_favorites_loading(true);
            ui.set_ranking_error("".into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        fetch_ranking_category(&ctx, category_id, force_refresh);
    });
}

fn fetch_ranking_category(ctx: &AppCtx, category_id: String, force_refresh: bool) {
    if category_id.starts_with("uhd_hot_") {
        let media_type = match category_id.as_str() {
            "uhd_hot_movie" => "movie",
            "uhd_hot_tv" => "tv",
            _ => "",
        };
        let mut args = json!({ "limit": 50 });
        if !media_type.is_empty() {
            args["type"] = json!(media_type);
        }
        match ctx.core.uhd_hot(args) {
            Ok(v) => {
                let server = ctx
                    .current_session()
                    .map(|s| s.server)
                    .unwrap_or_default();
                let (items, urls) = json_array_to_media_items(&v, &server, false);
                let (prefilled, missing) = split_prefilled_posters(items, urls, 330);
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_rankings_items(build_prefilled_model(prefilled));
                        ui.set_favorites_loading(false);
                    }
                });
                if !missing.is_empty() {
                    patch_model_poster_scoped(
                        ctx.ui.clone(),
                        Scope::Favorites,
                        Priority::Primary,
                        missing,
                        &ctx.core,
                        330,
                        |ui| ui.get_rankings_items(),
                    );
                }
            }
            Err(e) => {
                let msg = e.advice();
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_rankings_items(to_slint_model(Vec::new()));
                        ui.set_ranking_error(msg.into());
                        ui.set_favorites_loading(false);
                    }
                });
            }
        }
        return;
    }

    match ctx.core.emby_ranking_fetch(json!({
        "category_id": category_id,
        "force_refresh": force_refresh,
    })) {
        Ok(v) => {
            let mut items = Vec::new();
            let mut urls = Vec::new();
            if let Some(arr) = v.as_array() {
                for (idx, it) in arr.iter().enumerate() {
                    let title = {
                        let t = str_field(it, "title");
                        if t.is_empty() { str_field(it, "name") } else { t }
                    };
                    let orig = {
                        let s = str_field(it, "subtitle");
                        if !s.is_empty() {
                            s
                        } else {
                            str_field(it, "original_title")
                        }
                    };
                    let year = it
                        .get("year")
                        .and_then(Value::as_i64)
                        .map(|y| y.to_string())
                        .unwrap_or_default();
                    let rating = it
                        .get("rating")
                        .or_else(|| it.get("score"))
                        .and_then(Value::as_f64)
                        .filter(|r| *r > 0.0)
                        .map(|r| format!("{r:.1}"))
                        .unwrap_or_default();
                    let poster = {
                        let img = str_field(it, "image_url");
                        if !img.is_empty() {
                            img
                        } else {
                            let p = str_field(it, "poster_url");
                            if p.is_empty() { str_field(it, "poster") } else { p }
                        }
                    };
                    if !poster.is_empty() {
                        urls.push((idx, poster));
                    }
                    // 榜单条目的 id 设为 "rank:<title>" 以便点击直接在本服搜索定位影片
                    items.push(super::MediaCardDto {
                        id: format!("rank:{title}"),
                        title,
                        subtitle: if !orig.is_empty() { orig } else { year.clone() },
                        year,
                        rating,
                        ..Default::default()
                    });
                }
            }
            let (prefilled, missing) = split_prefilled_posters(items, urls, 330);
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_rankings_items(build_prefilled_model(prefilled));
                    ui.set_favorites_loading(false);
                }
            });
            if !missing.is_empty() {
                patch_model_poster_scoped(
                    ctx.ui.clone(),
                    Scope::Favorites,
                    Priority::Primary,
                    missing,
                    &ctx.core,
                    330,
                    |ui| ui.get_rankings_items(),
                );
            }
        }
        Err(e) => {
            let msg = e.advice();
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_rankings_items(to_slint_model(Vec::new()));
                    ui.set_ranking_error(msg.into());
                    ui.set_favorites_loading(false);
                }
            });
        }
    }
}

/// 强制刷新追剧日历（清除缓存重拉）。
pub fn refresh_calendar(ctx: &AppCtx) {
    if let Ok(mut st) = CALENDAR_LOAD_STATE.lock() {
        st.loaded_key.clear();
        st.matched_days.clear();
        st.meta_by_key.clear();
    }
    load_calendar(ctx);
}

#[derive(Default)]
struct CalendarLoadState {
    loaded_key: String,
    loaded_at: Option<std::time::Instant>,
    matched_days: std::collections::HashSet<i32>,
    meta_by_key: std::collections::HashMap<String, (Option<i64>, Option<i64>, Option<i64>)>,
}

static CALENDAR_LOAD_STATE: std::sync::LazyLock<std::sync::Mutex<CalendarLoadState>> =
    std::sync::LazyLock::new(|| std::sync::Mutex::new(CalendarLoadState::default()));

/// 仅对当前选中的那一天（~15-25部）按需核对 Emby 入库状态，避免整周 150+ 部一次性轰炸搜索接口触发 429。
fn match_calendar_day_async(ctx: &AppCtx, day: i32, cal_gen: u64) {
    let day_entries: Vec<(String, String, Option<i64>, Option<i64>, Option<i64>)> = {
        let Ok(mut st) = CALENDAR_LOAD_STATE.lock() else {
            return;
        };
        if st.matched_days.contains(&day) {
            return;
        }
        let cache = ctx
            .calendar_cache
            .read()
            .map(|g| g.clone())
            .unwrap_or_default();
        let filtered: Vec<_> = cache
            .iter()
            .filter(|e| e.weekday == day && !e.in_library)
            .map(|e| {
                let (tmdb, s, ep) = st
                    .meta_by_key
                    .get(&e.key)
                    .copied()
                    .unwrap_or((None, None, None));
                (e.key.clone(), e.title.clone(), tmdb, s, ep)
            })
            .collect();
        if filtered.is_empty() {
            st.matched_days.insert(day);
            return;
        }
        st.matched_days.insert(day);
        filtered
    };

    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if images::current_generation(Scope::Favorites) != cal_gen {
            return;
        }
        let req: Vec<Value> = day_entries
            .iter()
            .map(|(key, title, tmdb, s, e)| {
                let mut obj = json!({
                    "key": key,
                    "title": title,
                });
                if let Some(t) = tmdb {
                    obj["tmdb_id"] = json!(t);
                }
                if let Some(sn) = s {
                    obj["season"] = json!(sn);
                }
                if let Some(en) = e {
                    obj["episode"] = json!(en);
                }
                obj
            })
            .collect();
        let Ok(hits) = ctx.core.sync_calendar_library(json!({ "entries": req })) else {
            // 失败（例如 429）时撤销该天的已匹配标记，等下次切回再试
            if let Ok(mut st) = CALENDAR_LOAD_STATE.lock() {
                st.matched_days.remove(&day);
            }
            return;
        };
        if images::current_generation(Scope::Favorites) != cal_gen {
            return;
        }
        let mut matched_any = false;
        if let Some(map) = hits.as_object() {
            if let Ok(mut cache) = ctx.calendar_cache.write() {
                for dto in cache.iter_mut() {
                    if let Some(hit) = map.get(&dto.key) {
                        let item_id = str_field(hit, "item_id");
                        if !item_id.is_empty() && !dto.in_library {
                            dto.in_library = true;
                            dto.library_item_id = item_id;
                            matched_any = true;
                        }
                    }
                }
            }
        }
        if matched_any {
            let (cur_sel, cur_only_lib) = ctx
                .ui
                .upgrade()
                .map(|u| (u.get_calendar_selected_day(), u.get_calendar_only_in_library()))
                .unwrap_or((day, false));
            rebuild_calendar_view(&ctx, cur_sel, cur_only_lib);
        }
    });
}

/// 追剧日历（新番时间表）: Bangumi + Trakt 并发拉取 + 按当前选中星期懒核对本服入库状态，带缓存避免切回重复轰炸。
pub fn load_calendar(ctx: &AppCtx) {
    let (only_mine, only_in_lib, cur_day) = ctx
        .ui
        .upgrade()
        .map(|u| {
            (
                u.get_calendar_only_mine(),
                u.get_calendar_only_in_library(),
                u.get_calendar_selected_day(),
            )
        })
        .unwrap_or((false, false, 0));
    let (_, _, _, today_wd, tz_offset_mins) = win_chrome::local_calendar_clock();
    let target_day = {
        let mut init = ctx.calendar_day_initialized.write().unwrap();
        if !*init {
            *init = true;
            today_wd
        } else {
            cur_day
        }
    };

    let srv_key = ctx
        .session
        .read()
        .ok()
        .and_then(|s| s.as_ref().map(|x| x.server.clone()))
        .unwrap_or_default();
    let load_key = format!("{srv_key}|{only_mine}");
    // 10 分钟内同服同过滤切回日历页直接复用缓存，不重发 Bangumi/Trakt 与 Emby Search 风暴
    let cache_fresh = CALENDAR_LOAD_STATE
        .lock()
        .ok()
        .map(|st| {
            st.loaded_key == load_key
                && st
                    .loaded_at
                    .is_some_and(|t| t.elapsed() < std::time::Duration::from_secs(600))
        })
        .unwrap_or(false)
        && ctx
            .calendar_cache
            .read()
            .map(|c| !c.is_empty())
            .unwrap_or(false);
    if cache_fresh {
        let cal_gen = images::begin_scope(Scope::Favorites);
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_favorites_loading(false);
                ui.set_calendar_selected_day(target_day);
            }
        });
        rebuild_calendar_view(ctx, target_day, only_in_lib);
        match_calendar_day_async(ctx, target_day, cal_gen);
        return;
    }

    let cal_gen = images::begin_scope(Scope::Favorites);
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_favorites_loading(true);
            ui.set_calendar_error("".into());
            ui.set_calendar_selected_day(target_day);
        }
    });

    std::thread::spawn(move || {
        // UHD 原生模式：直接拉取 UHD 7 日放送日历（/api/v1/stream/library/calendar/days & items）
        if ctx.current_session().map(|s| s.is_uhd()).unwrap_or(false) {
            let mut dtos: Vec<CalendarDto> = Vec::new();
            let mut err_msg = String::new();
            for wd in 1..=7 {
                match ctx.core.uhd_calendar_items(json!({ "weekday": wd })) {
                    Ok(v) => {
                        if let Some(arr) = v.as_array() {
                            for it in arr {
                                let id = str_field(it, "id");
                                let title = str_field(it, "title");
                                if id.is_empty() || title.is_empty() {
                                    continue;
                                }
                                let air_date = it
                                    .get("schedule")
                                    .and_then(|s| s.get("air_date"))
                                    .and_then(Value::as_str)
                                    .unwrap_or("")
                                    .to_string();
                                let estimated = it
                                    .get("schedule")
                                    .and_then(|s| s.get("estimated"))
                                    .and_then(Value::as_bool)
                                    .unwrap_or(false);
                                let rating_raw =
                                    it.get("rating").and_then(Value::as_i64).unwrap_or(0);
                                let rating_num = (rating_raw as f64) / 10.0;
                                let rating = if rating_raw > 0 {
                                    format!("{rating_num:.1}")
                                } else {
                                    String::new()
                                };
                                let subtitle = if estimated {
                                    format!("{air_date} · 预计更新")
                                } else if !air_date.is_empty() {
                                    format!("{air_date} · 放送")
                                } else {
                                    "连载中".to_string()
                                };
                                let poster_url = str_field(it, "poster_url");
                                dtos.push(CalendarDto {
                                    key: format!("uhd:{wd}:{id}"),
                                    title,
                                    subtitle,
                                    weekday: wd - 1, // 1=周一 -> 0=周一
                                    air_time: String::new(),
                                    sort_minutes: 9999,
                                    air_date,
                                    source: if estimated {
                                        "UHD 预计".to_string()
                                    } else {
                                        "UHD 日历".to_string()
                                    },
                                    rating,
                                    rating_num,
                                    in_library: true,
                                    library_item_id: id,
                                    poster_url,
                                });
                            }
                        }
                    }
                    Err(e) => {
                        if err_msg.is_empty() {
                            err_msg = e.advice();
                        }
                    }
                }
            }
            if let Ok(mut cache) = ctx.calendar_cache.write() {
                *cache = dtos;
            }
            if let Ok(mut st) = CALENDAR_LOAD_STATE.lock() {
                st.loaded_key = load_key;
                st.loaded_at = Some(std::time::Instant::now());
                st.matched_days.clear();
                for d in 0..7 {
                    st.matched_days.insert(d);
                }
            }
            let ui_weak = ctx.ui.clone();
            let err_ui = err_msg;
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_calendar_error(err_ui.into());
                    ui.set_favorites_loading(false);
                }
            });
            rebuild_calendar_view(&ctx, target_day, only_in_lib);
            return;
        }

        let mut entries: Vec<(CalendarDto, Option<i64>, Option<i64>, Option<i64>)> = Vec::new();
        let mut err_msgs = Vec::new();

        match ctx
            .core
            .sync_bangumi_calendar(json!({ "only_mine": only_mine }))
        {
            Ok(v) => collect_calendar_entries(&v, "bangumi", tz_offset_mins, &mut entries),
            Err(e) => {
                if e.code != "E_AUTH" || only_mine {
                    err_msgs.push(format!("Bangumi: {}", e.advice()));
                }
            }
        }

        if let Ok(v) = ctx
            .core
            .sync_trakt_calendar(json!({ "only_mine": only_mine }))
        {
            collect_calendar_entries(&v, "trakt", tz_offset_mins, &mut entries);
        }

        if images::current_generation(Scope::Favorites) != cal_gen {
            return;
        }

        // 先立刻渲染时间表与封面（~300ms 首屏可见），再仅对当前选中的那一天按需核对本服入库状态
        let initial_dtos: Vec<CalendarDto> = entries.iter().map(|(d, _, _, _)| d.clone()).collect();
        if let Ok(mut cache) = ctx.calendar_cache.write() {
            *cache = initial_dtos;
        }
        if let Ok(mut st) = CALENDAR_LOAD_STATE.lock() {
            st.loaded_key = load_key;
            st.loaded_at = Some(std::time::Instant::now());
            st.matched_days.clear();
            st.meta_by_key.clear();
            for (dto, tmdb, s, e) in &entries {
                st.meta_by_key.insert(dto.key.clone(), (*tmdb, *s, *e));
            }
        }
        let err_str = err_msgs.join(" · ");
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_calendar_error(err_str.into());
                ui.set_favorites_loading(false);
            }
        });
        rebuild_calendar_view(&ctx, target_day, only_in_lib);

        if !entries.is_empty() {
            match_calendar_day_async(&ctx, target_day, cal_gen);
        }
    });
}

fn collect_calendar_entries(
    v: &Value,
    source: &str,
    tz_offset_mins: i32,
    out: &mut Vec<(CalendarDto, Option<i64>, Option<i64>, Option<i64>)>,
) {
    let Some(arr) = v.as_array() else {
        return;
    };
    for (idx, it) in arr.iter().enumerate() {
        let title = {
            let cn = str_field(it, "title_cn");
            if !cn.is_empty() {
                cn
            } else {
                let t = str_field(it, "title");
                if !t.is_empty() { t } else { str_field(it, "name") }
            }
        };
        if title.is_empty() {
            continue;
        }
        let key = {
            let k = str_field(it, "key");
            if !k.is_empty() { k } else { format!("{source}:{idx}:{title}") }
        };
        let raw_sub = str_field(it, "subtitle");
        let ep_title = str_field(it, "episode_title");
        let season = it.get("season").and_then(Value::as_i64);
        let episode = it.get("episode").and_then(Value::as_i64);
        let subtitle = match (season, episode) {
            (Some(s), Some(e)) if !ep_title.is_empty() => format!("S{s}E{e} · {ep_title}"),
            (Some(s), Some(e)) if !raw_sub.is_empty() => format!("S{s}E{e} · {raw_sub}"),
            (Some(s), Some(e)) => format!("S{s}E{e}"),
            (None, Some(e)) => format!("第 {e} 集"),
            _ => {
                if !ep_title.is_empty() {
                    ep_title
                } else if !raw_sub.is_empty() {
                    raw_sub
                } else {
                    str_field(it, "original_title")
                }
            }
        };
        let air_date = str_field(it, "air_date");
        let broadcast_at = str_field(it, "broadcast_at");
        let weekday_raw = it.get("weekday").and_then(Value::as_i64).unwrap_or(1);
        // 统一归一化到 0=周一..6=周日
        let mut weekday = if (1..=7).contains(&weekday_raw) {
            (weekday_raw - 1) as i32
        } else {
            (weekday_raw.rem_euclid(7)) as i32
        };

        // 优先用 broadcast_at（Bangumi）或 air_date（Trakt）换算本地 HH:MM 与跨日星期修正
        let time_src = if !broadcast_at.is_empty() {
            broadcast_at.as_str()
        } else {
            air_date.as_str()
        };
        let (air_time, sort_minutes) = if let Some((shift, hhmm, mins)) =
            parse_utc_iso_to_local_time(time_src, tz_offset_mins)
        {
            if !air_date.is_empty() && broadcast_at.is_empty() {
                // Trakt air_date 含精确日期，按本地日期算星期
                if let Some((y, m, d)) = parse_iso_date_prefix(&air_date) {
                    let days = win_chrome::civil_to_days(y, m, d) + shift as i64;
                    // 1970-01-01 为周四 (wd_mon0 = 3)
                    weekday = (days + 3).rem_euclid(7) as i32;
                }
            }
            (hhmm, mins)
        } else {
            (String::new(), 9999)
        };

        let rating_num = it
            .get("rating")
            .or_else(|| it.get("score"))
            .and_then(Value::as_f64)
            .filter(|r| *r > 0.0)
            .unwrap_or(0.0);
        let rating = if rating_num > 0.0 {
            format!("{rating_num:.1}")
        } else {
            String::new()
        };
        // ★ 核心层 CalendarEntry 返回字段名为 `image_url`，兼容旧字段 `poster_url` / `poster`
        let poster_url = {
            let img = str_field(it, "image_url");
            if !img.is_empty() {
                img
            } else {
                let p = str_field(it, "poster_url");
                if p.is_empty() { str_field(it, "poster") } else { p }
            }
        };
        let entry_source = {
            let s = str_field(it, "source");
            if s.is_empty() { source.to_string() } else { s }
        };
        let tmdb = it.get("tmdb_id").and_then(Value::as_i64);
        out.push((
            CalendarDto {
                key,
                title,
                subtitle,
                weekday,
                air_time,
                sort_minutes,
                air_date,
                source: entry_source,
                rating,
                rating_num,
                in_library: false,
                library_item_id: String::new(),
                poster_url,
            },
            tmdb,
            season,
            episode,
        ));
    }
}

fn parse_iso_date_prefix(s: &str) -> Option<(i64, i64, i64)> {
    let date_part = s.split(['T', ' ']).next()?;
    let mut parts = date_part.split('-');
    let y: i64 = parts.next()?.parse().ok()?;
    let m: i64 = parts.next()?.parse().ok()?;
    let d: i64 = parts.next()?.parse().ok()?;
    if (1..=12).contains(&m) && (1..=31).contains(&d) {
        Some((y, m, d))
    } else {
        None
    }
}

pub fn toggle_calendar_only_mine(ctx: &AppCtx, only_mine: bool) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_calendar_only_mine(only_mine);
        }
    });
    load_calendar(ctx);
}

/// 跨服聚合视界(UI_PC.md §7.18): emby.aggregateOverview 逐台服务器统计 + 继续观看。
pub fn load_aggregate(ctx: &AppCtx) {
    images::begin_scope(Scope::Favorites);
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_favorites_loading(true);
        }
    });

    std::thread::spawn(move || {
        let mut cards = Vec::new();
        let mut all_urls: Vec<(usize, Vec<(usize, String)>)> = Vec::new();
        if let Ok(v) = ctx.core.emby_aggregate_overview(json!({})) {
            if let Some(arr) = v.as_array() {
                for ov in arr {
                    let server_id = str_field(ov, "server_id");
                    let server_name = str_field(ov, "server_name");
                    let active = ov.get("active").and_then(Value::as_bool).unwrap_or(false);
                    let error_text = ov
                        .get("error")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .to_string();
                    let counts = ov.get("counts");
                    let counts_text = resolve_aggregate_counts_text(
                        &server_id,
                        counts,
                        !error_text.is_empty(),
                    );
                    let resume_val = ov.get("resume").cloned().unwrap_or(Value::Null);
                    let (resume_items, urls) =
                        json_array_to_media_items(&resume_val, &server_id, true);
                    let (prefilled, missing) = split_prefilled_posters(resume_items, urls, 320);
                    let c_idx = cards.len();
                    if !missing.is_empty() {
                        all_urls.push((c_idx, missing));
                    }
                    cards.push((server_id, server_name, active, counts_text, error_text, prefilled));
                }
            }
        }

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let rows: Vec<AggregateOverviewCard> = cards
                    .into_iter()
                    .map(|(sid, sname, active, counts, err, prefilled)| AggregateOverviewCard {
                        server_id: SharedString::from(sid),
                        server_name: SharedString::from(sname),
                        active,
                        counts_text: SharedString::from(counts),
                        error_text: SharedString::from(err),
                        resume_items: build_prefilled_model(prefilled),
                    })
                    .collect();
                ui.set_aggregate_cards(ModelRc::from(Rc::new(VecModel::from(rows))));
                ui.set_favorites_loading(false);
            }
        });

        for (c_idx, urls) in all_urls {
            let prio = if c_idx == 0 {
                Priority::Primary
            } else {
                Priority::Normal
            };
            let ui_w = ctx.ui.clone();
            images::batch_load_for_indices_scoped(
                &ctx.core,
                Scope::Favorites,
                prio,
                urls,
                320,
                move |i_idx, dec| {
                let rounded = dec.to_rounded_landscape_card();
                let ui_w = ui_w.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_w.upgrade() {
                        let model = ui.get_aggregate_cards();
                        if let Some(card) = model.row_data(c_idx) {
                            if let Some(vm) = card
                                .resume_items
                                .as_any()
                                .downcast_ref::<VecModel<MediaItemData>>()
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
    });
}

pub fn open_aggregate_resume_item(ctx: &AppCtx, server_id: String, item_id: String) {
    let cur = ctx.current_session().map(|s| s.server).unwrap_or_default();
    if cur == server_id || server_id.is_empty() {
        super::detail::open(ctx, item_id, "aggregate");
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        if ctx
            .core
            .account_set_active_server(json!({ "server_id": server_id }))
            .is_ok()
        {
            servers::refresh_accounts_silent(&ctx);
            super::detail::open(&ctx, item_id, "aggregate");
        }
    });
}

fn resolve_aggregate_counts_text(
    server_id: &str,
    counts: Option<&Value>,
    has_error: bool,
) -> String {
    static CACHE: std::sync::OnceLock<
        std::sync::Mutex<std::collections::HashMap<String, String>>,
    > = std::sync::OnceLock::new();
    let cache = CACHE.get_or_init(|| std::sync::Mutex::new(std::collections::HashMap::new()));
    if !has_error {
        if let Some(c) = counts {
            let movies = c.get("movie").and_then(Value::as_u64).unwrap_or(0);
            let series = c.get("series").and_then(Value::as_u64).unwrap_or(0);
            let eps = c.get("episode").and_then(Value::as_u64).unwrap_or(0);
            let text = format!("{movies} 部电影 · {series} 部剧集 · {eps} 集");
            if let Ok(mut guard) = cache.lock() {
                guard.insert(server_id.to_string(), text.clone());
            }
            return text;
        }
    }
    if let Ok(guard) = cache.lock() {
        if let Some(prev) = guard.get(server_id) {
            return format!("{prev}（更新失败）");
        }
    }
    "统计暂不可用（更新失败）".to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn converts_utc_broadcast_iso_to_local_hhmm_with_rollover() {
        // UTC 14:30 + UTC+8(480m) => 当日 22:30 (shift=0)
        assert_eq!(
            parse_utc_iso_to_local_time("2026-07-06T14:30:00.000Z", 480),
            Some((0, "22:30".into(), 22 * 60 + 30))
        );
        // UTC 16:30 + UTC+8(480m) => 次日 00:30 (shift=+1)
        assert_eq!(
            parse_utc_iso_to_local_time("2026-07-06T16:30:00.000Z", 480),
            Some((1, "00:30".into(), 30))
        );
    }

    #[test]
    fn calendar_parser_reads_core_image_url_and_broadcast_at() {
        let payload = json!([
            {
                "title": "葬送的芙莉莲",
                "subtitle": "葬送のフリーレン",
                "weekday": 5,
                "broadcast_at": "2026-07-03T14:00:00.000Z",
                "image_url": "https://example.com/pic/cover/l/demo.jpg",
                "rating": 9.1,
                "source": "bangumi"
            }
        ]);
        let mut out = Vec::new();
        collect_calendar_entries(&payload, "bangumi", 480, &mut out);
        assert_eq!(out.len(), 1);
        let dto = &out[0].0;
        assert_eq!(dto.title, "葬送的芙莉莲");
        assert_eq!(dto.subtitle, "葬送のフリーレン");
        assert_eq!(dto.weekday, 4); // 5=周五 -> 0-based 4
        assert_eq!(dto.air_time, "22:00");
        assert_eq!(dto.poster_url, "https://example.com/pic/cover/l/demo.jpg");
        assert_eq!(dto.rating, "9.1");
    }

    #[test]
    fn aggregate_counts_preserves_last_success_on_error_and_never_zeros() {
        let sid = "test-srv-429";
        let ok_counts = json!({ "movie": 120, "series": 35, "episode": 420 });
        assert_eq!(
            resolve_aggregate_counts_text(sid, Some(&ok_counts), false),
            "120 部电影 · 35 部剧集 · 420 集"
        );
        // 发生 429 或其他错误时，保留上次成功值并标注更新失败，绝不写 0
        assert_eq!(
            resolve_aggregate_counts_text(sid, None, true),
            "120 部电影 · 35 部剧集 · 420 集（更新失败）"
        );
        // 首次即失败（无缓存）时也不显示 0 部电影 · 0 部剧集 · 0 集
        assert_eq!(
            resolve_aggregate_counts_text("test-srv-empty", None, true),
            "统计暂不可用（更新失败）"
        );
    }
}
