use std::collections::HashMap;
use std::rc::Rc;
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, CachedMatch, Priority, Scope};
use crate::core::metacache;
use crate::{
    DownloadPickEpisodeData, EpisodeItemData, MediaInfoBlock, MediaInfoKv, MediaSpecBadge,
    PersonItemData, SeasonItemData, StreamChoiceData,
};

const DETAIL_ITEM_FRESH: Duration = Duration::from_secs(90);
const DETAIL_SEASONS_FRESH: Duration = Duration::from_secs(300);
const DETAIL_EPS_FRESH: Duration = Duration::from_secs(120);
const DETAIL_MEDIA_FRESH: Duration = Duration::from_secs(300);
const DETAIL_SIMILAR_FRESH: Duration = Duration::from_secs(900);
const DETAIL_COL_FRESH: Duration = Duration::from_secs(600);

#[derive(Clone, Default, serde::Serialize, serde::Deserialize)]
pub struct DetailEpisodeMeta {
    pub id: String,
    pub index_label: String,
    pub name: String,
    pub season_no: Option<i64>,
    pub episode_no: Option<i64>,
}

use super::{
    AppCtx, build_prefilled_model, json_array_to_media_items, patch_model_poster_scoped,
    split_prefilled_posters, str_field, to_slint_model,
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
    season_no: Option<i64>,
    episode_no: Option<i64>,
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

#[derive(Clone)]
struct SeasonDto {
    id: String,
    name: String,
    index: i32,
    index_no: Option<i64>,
    episode_count: i32,
    unplayed_count: i32,
}

impl SeasonDto {
    fn into_slint(self) -> SeasonItemData {
        SeasonItemData {
            id: SharedString::from(self.id),
            name: SharedString::from(self.name),
            index: self.index,
            episode_count: self.episode_count,
            unplayed_count: self.unplayed_count,
            poster: Image::default(),
            has_poster: false,
        }
    }
}

fn format_duration_text(runtime_secs: f64) -> String {
    if runtime_secs < 60.0 {
        return String::new();
    }
    let total_mins = (runtime_secs / 60.0).round() as i64;
    if total_mins >= 60 {
        let h = total_mins / 60;
        let m = total_mins % 60;
        if m > 0 {
            format!("{h} 小时 {m} 分钟")
        } else {
            format!("{h} 小时")
        }
    } else {
        format!("{total_mins} 分钟")
    }
}

fn format_status_label(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "continuing" | "returning series" | "in production" => "连载中".to_string(),
        "ended" => "已完结".to_string(),
        "canceled" | "cancelled" => "已取消".to_string(),
        "" => String::new(),
        other => other.to_string(),
    }
}

fn format_size(bytes: f64) -> String {
    if bytes <= 0.0 {
        return String::new();
    }
    if bytes >= 1_073_741_824.0 {
        format!("{:.2} GB", bytes / 1_073_741_824.0)
    } else {
        format!("{:.0} MB", bytes / 1_048_576.0)
    }
}

fn format_bitrate(bps: i64) -> String {
    if bps <= 0 {
        return String::new();
    }
    if bps >= 1_000_000 {
        format!("{:.1} Mbps", bps as f64 / 1_000_000.0)
    } else {
        format!("{} kbps", bps / 1000)
    }
}

fn format_episode_cta(index_label: &str, progress: f32, played: bool) -> String {
    if progress > 0.01 && !played {
        if !index_label.is_empty() {
            format!("继续播放 · {index_label}")
        } else {
            "继续播放".to_string()
        }
    } else if !index_label.is_empty() {
        format!("播放 · {index_label}")
    } else {
        "立即播放".to_string()
    }
}

/// 为剧集/多段列表挑选默认选中集（优先指定集，其次正在观看，其次首集未看，兜底第一集）并标亮 current。
fn pick_and_mark_episode(
    eps: &mut [EpisodeDto],
    prefer_id: Option<&str>,
) -> Option<(String, String)> {
    let idx = prefer_id
        .filter(|id| !id.is_empty())
        .and_then(|id| eps.iter().position(|e| e.id == id))
        .or_else(|| eps.iter().position(|e| e.progress > 0.01 && !e.played))
        .or_else(|| eps.iter().position(|e| !e.played))
        .or_else(|| if eps.is_empty() { None } else { Some(0) })?;
    for (i, ep) in eps.iter_mut().enumerate() {
        ep.current = i == idx;
    }
    let target = &eps[idx];
    let cta = format_episode_cta(&target.index_label, target.progress, target.played);
    Some((target.id.clone(), cta))
}

/// 读取当前详情页真正将要起播的目标条目 ID（剧页为当前选中分集 ID，电影页为影片 ID）。
fn current_playable_target_id(ctx: &AppCtx) -> String {
    let Some(ui) = ctx.ui.upgrade() else {
        return String::new();
    };
    let target = ui.get_detail_play_target_id().to_string();
    if !target.is_empty() {
        target
    } else {
        ui.get_detail_item_id().to_string()
    }
}

fn prefill_episodes(
    dtos: Vec<EpisodeDto>,
    urls: Vec<(usize, String)>,
) -> (Vec<(EpisodeDto, Option<images::DecodedImage>)>, Vec<(usize, String)>) {
    let url_map: HashMap<usize, String> = urls.into_iter().collect();
    let mut rows = Vec::with_capacity(dtos.len());
    let mut missing = Vec::new();
    for (idx, dto) in dtos.into_iter().enumerate() {
        let cached = if let Some(u) = url_map.get(&idx) {
            match images::try_cached_best(u, 220) {
                Some(CachedMatch::Exact(d)) => Some(d.to_rounded_landscape_card()),
                Some(CachedMatch::Preview(d)) => {
                    missing.push((idx, u.clone()));
                    Some(d.to_rounded_landscape_card())
                }
                None => {
                    missing.push((idx, u.clone()));
                    None
                }
            }
        } else {
            None
        };
        rows.push((dto, cached));
    }
    (rows, missing)
}

fn build_prefilled_episodes(
    rows: Vec<(EpisodeDto, Option<images::DecodedImage>)>,
) -> ModelRc<EpisodeItemData> {
    let list: Vec<EpisodeItemData> = rows
        .into_iter()
        .map(|(dto, dec)| {
            let mut row = dto.into_slint();
            if let Some(d) = dec {
                row.thumb = d.to_slint();
                row.has_thumb = true;
            }
            row
        })
        .collect();
    ModelRc::from(Rc::new(VecModel::from(list)))
}

fn prefill_people(
    dtos: Vec<PersonDto>,
    urls: Vec<(usize, String)>,
) -> (Vec<(PersonDto, Option<images::DecodedImage>)>, Vec<(usize, String)>) {
    let url_map: HashMap<usize, String> = urls.into_iter().collect();
    let mut rows = Vec::with_capacity(dtos.len());
    let mut missing = Vec::new();
    for (idx, dto) in dtos.into_iter().enumerate() {
        let cached = if let Some(u) = url_map.get(&idx) {
            match images::try_cached_best(u, 200) {
                Some(CachedMatch::Exact(d)) => Some(d),
                Some(CachedMatch::Preview(d)) => {
                    missing.push((idx, u.clone()));
                    Some(d)
                }
                None => {
                    missing.push((idx, u.clone()));
                    None
                }
            }
        } else {
            None
        };
        rows.push((dto, cached));
    }
    (rows, missing)
}

fn build_prefilled_people(
    rows: Vec<(PersonDto, Option<images::DecodedImage>)>,
) -> ModelRc<PersonItemData> {
    let list: Vec<PersonItemData> = rows
        .into_iter()
        .map(|(dto, dec)| {
            let mut row = dto.into_slint();
            if let Some(d) = dec {
                row.photo = d.to_slint();
                row.has_photo = true;
            }
            row
        })
        .collect();
    ModelRc::from(Rc::new(VecModel::from(list)))
}

fn prefill_seasons(
    dtos: Vec<SeasonDto>,
    urls: Vec<(usize, String)>,
) -> (Vec<(SeasonDto, Option<images::DecodedImage>)>, Vec<(usize, String)>) {
    let url_map: HashMap<usize, String> = urls.into_iter().collect();
    let mut rows = Vec::with_capacity(dtos.len());
    let mut missing = Vec::new();
    for (idx, dto) in dtos.into_iter().enumerate() {
        let cached = if let Some(u) = url_map.get(&idx) {
            match images::try_cached_best(u, 330) {
                Some(CachedMatch::Exact(d)) => Some(d),
                Some(CachedMatch::Preview(d)) => {
                    missing.push((idx, u.clone()));
                    Some(d)
                }
                None => {
                    missing.push((idx, u.clone()));
                    None
                }
            }
        } else {
            None
        };
        rows.push((dto, cached));
    }
    (rows, missing)
}

fn build_prefilled_seasons(
    rows: Vec<(SeasonDto, Option<images::DecodedImage>)>,
) -> ModelRc<SeasonItemData> {
    let list: Vec<SeasonItemData> = rows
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
    ModelRc::from(Rc::new(VecModel::from(list)))
}

/// 持久化 + 后台慢拉更新获取条目详情：命中缓存 0ms 返回；过期则后台慢拉同步最新进度/收藏态。
fn fetch_detail_cached(ctx: &AppCtx, sess: &crate::core::Session, item_id: &str) -> Result<Value, String> {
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
                        let is_fav = fresh.get("is_favorite").and_then(Value::as_bool).unwrap_or(false);
                        let is_played = fresh.get("played").and_then(Value::as_bool).unwrap_or(false);
                        let runtime = fresh.get("runtime_secs").and_then(Value::as_f64).unwrap_or(0.0);
                        let resume = fresh.get("resume_secs").and_then(Value::as_f64).unwrap_or(0.0);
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

fn fetch_season_episodes_cached(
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
                let fresh_vec = super::fetch_all_season_episodes(&c_bg, &s_bg, &pid_bg);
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
    let all = super::fetch_all_season_episodes(ctx, sess, parent_id);
    let val = Value::Array(all);
    if val.as_array().is_some_and(|a| !a.is_empty()) {
        metacache::put(&eps_key, val.clone());
    }
    val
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
            } else if sess.is_uhd() {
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
        } else if sess.is_uhd() {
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
        } else if sess.is_uhd() {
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

        let (prefilled_parts, missing_parts_urls) = prefill_episodes(movie_parts_dtos, movie_parts_urls);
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
            let col_key = format!("{}|col:{effective_item_id}", sess.cache_scope());
            let col_val = if let Some(hit) = metacache::get(&col_key, DETAIL_COL_FRESH) {
                if !hit.is_fresh {
                    let c_bg = ctx.clone();
                    let s_bg = sess.clone();
                    let cid_bg = effective_item_id.clone();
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
        } else if item_type == "Series" {
            let mut seasons_dtos: Vec<SeasonDto> = Vec::new();
            let mut season_poster_urls: Vec<(usize, String)> = Vec::new();

            let seasons_key = format!("{}|seasons:{effective_item_id}", sess.cache_scope());
            let seasons_val_opt = if let Some(hit) = metacache::get(&seasons_key, DETAIL_SEASONS_FRESH) {
                if !hit.is_fresh {
                    let c_bg = ctx.clone();
                    let s_bg = sess.clone();
                    let sid_bg = effective_item_id.clone();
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
                        let child_count =
                            s.get("child_count").and_then(Value::as_i64).unwrap_or(0) as i32;
                        let unplayed =
                            s.get("unplayed").and_then(Value::as_i64).unwrap_or(0) as i32;
                        let s_has_primary = s
                            .get("has_primary")
                            .and_then(Value::as_bool)
                            .unwrap_or(false);
                        let s_poster_direct = str_field(s, "poster_url");
                        if !s_poster_direct.is_empty() {
                            season_poster_urls.push((idx, s_poster_direct));
                        } else if !direct_poster_url.is_empty() {
                            season_poster_urls.push((idx, direct_poster_url.clone()));
                        } else if !sess.is_uhd() {
                            if s_has_primary && !sid.is_empty() {
                                season_poster_urls
                                    .push((idx, images::emby_image_url(&sess.server, &sid, "Primary")));
                            } else if !effective_item_id.is_empty() {
                                season_poster_urls.push((
                                    idx,
                                    images::emby_image_url(&sess.server, &effective_item_id, "Primary"),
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
                .as_deref()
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
                patch_season_posters(&ctx, missing_season_posters);
            }

            // 拉取默认季（或无季单季剧）的全部分集（缓存秒开 + 过期后台慢拉更新）
            let parent_for_eps = if !active_season_id.is_empty() {
                active_season_id
            } else {
                effective_item_id.clone()
            };
            let ctx_bg_ep = ctx.clone();
            let sess_bg_ep = sess.clone();
            let want_series_bg = effective_item_id.clone();
            let parent_bg = parent_for_eps.clone();
            let eps_val = fetch_season_episodes_cached(
                &ctx,
                &sess,
                &parent_for_eps,
                Some(Box::new(move |fresh_eps| {
                    if images::current_generation(Scope::Detail) != detail_gen {
                        return;
                    }
                    let (mut ep_dtos, ep_urls) =
                        parse_episodes(Some(&fresh_eps), &sess_bg_ep.server, "");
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
                return;
            }
            let (mut ep_dtos, ep_urls) = parse_episodes(Some(&eps_val), &sess.server, "");
            store_episode_meta(&ctx, &ep_dtos);
            let play_target = pick_and_mark_episode(&mut ep_dtos, focus_episode_id.as_deref());
            let selected_ep_id = play_target.as_ref().map(|(id, _)| id.clone());
            let (prefilled_eps, missing_ep_urls) = prefill_episodes(ep_dtos, ep_urls);

            let ui_weak = ctx.ui.clone();
            let want_series = effective_item_id.clone();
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
                patch_episode_thumbs(&ctx, missing_ep_urls);
            }

            if let Some(target_ep_id) = selected_ep_id {
                bind_tracks_to_item(&ctx, &target_ep_id);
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

        // 更多类似内容（缓存秒开 + 预填已缓存海报 + 过期后台慢拉更新）
        let sim_key = format!("{}|similar:{effective_item_id}", sess.cache_scope());
        let sim_val_opt = if let Some(hit) = metacache::get(&sim_key, DETAIL_SIMILAR_FRESH) {
            if !hit.is_fresh {
                let c_bg = ctx.clone();
                let s_bg = sess.clone();
                let id_bg = effective_item_id.clone();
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
            let want_sim = effective_item_id.clone();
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
    });
}

fn bind_tracks_to_item(ctx: &AppCtx, target_item_id: &str) {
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

pub fn select_version(ctx: &AppCtx, version_id: String) {
    if let Ok(mut ms) = ctx.selected_media_source_id.write() {
        *ms = version_id.clone();
    }
    if let Ok(mut a) = ctx.selected_audio_index.write() {
        *a = None;
    }
    if let Ok(mut s) = ctx.selected_sub_index.write() {
        *s = None;
    }

    let target_id = current_playable_target_id(ctx);
    if !target_id.is_empty() {
        if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
            *tid = target_id.clone();
        }
        let c_pre = ctx.clone();
        let vid = version_id.clone();
        let tid_pre = target_id.clone();
        std::thread::spawn(move || {
            let _ = c_pre.core.prefs_preload_cancel(json!({}));
            let _ = c_pre.core.prefs_preload_item(json!({
                "item_id": tid_pre,
                "media_source_id": vid,
            }));
        });
    }

    let cached_sources = ctx
        .detail_media_sources
        .read()
        .map(|g| g.clone())
        .unwrap_or_default();
    if let Some((active_idx, _)) = cached_sources
        .iter()
        .enumerate()
        .find(|(_, s)| str_field(s, "id") == version_id)
    {
        let file_name = ctx
            .detail_file_name
            .read()
            .map(|g| g.clone())
            .unwrap_or_default();
        apply_media_sources_to_ui(ctx, &cached_sources, active_idx, &file_name, &target_id);
        return;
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
                    if v.active {
                        ui.set_detail_active_version_label(v.label.clone());
                    }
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
        "server_id": sess.canonical_server(),
        "index": idx,
    })) {
        Ok(_) => {
            // 切线无需清空封面与元数据缓存，仅同步最新会话线路地址
            super::servers::refresh_accounts_silent(&ctx);
            ctx.toast("已切换服务器线路", false);
            load_detail_lines(&ctx, sess.canonical_server());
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
            let mut active_label = String::new();
            if let Some(arr) = list.as_array() {
                for acc in arr {
                    if str_field(acc, "server") != srv {
                        continue;
                    }
                    let active_line =
                        acc.get("active_line").and_then(Value::as_i64).unwrap_or(0) as usize;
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
                            if idx == active_line {
                                active_label = label.clone();
                            }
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
                    ui.set_detail_active_line_label(active_label.into());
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
    let target_id = current_playable_target_id(ctx);
    if !target_id.is_empty() {
        if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
            *tid = target_id;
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
    let target_id = current_playable_target_id(ctx);
    if !target_id.is_empty() {
        if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
            *tid = target_id;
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
            super::home::refresh_resume_only(&ctx);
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
                super::downloads::refresh(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

fn store_episode_meta(ctx: &AppCtx, eps: &[EpisodeDto]) {
    if let Ok(mut g) = ctx.detail_season_episodes.write() {
        *g = eps
            .iter()
            .map(|e| DetailEpisodeMeta {
                id: e.id.clone(),
                index_label: e.index_label.clone(),
                name: e.name.clone(),
                season_no: e.season_no,
                episode_no: e.episode_no,
            })
            .collect();
    }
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
            super::downloads::refresh(&ctx_bg);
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
                super::downloads::refresh(&ctx_bg);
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
            super::home::load_force(&ctx);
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

fn load_media_specs_and_streams(ctx: &AppCtx, sess: &crate::core::Session, target_item_id: &str) {
    let media_key = format!("{}|media:{target_item_id}", sess.cache_scope());
    let v = if let Some(hit) = metacache::get(&media_key, DETAIL_MEDIA_FRESH) {
        if !hit.is_fresh {
            let c_bg = ctx.clone();
            let s_bg = sess.clone();
            let tid_bg = target_item_id.to_string();
            let mk = media_key.clone();
            metacache::schedule_bg_refresh(mk.clone(), Duration::from_millis(750), move || {
                if let Ok(fresh) = c_bg
                    .core
                    .emby_item_media(s_bg.to_args_with(json!({ "item_id": tid_bg })))
                {
                    metacache::put(&mk, fresh);
                }
            });
        }
        hit.value
    } else {
        let Ok(fresh) = ctx
            .core
            .emby_item_media(sess.to_args_with(json!({ "item_id": target_item_id })))
        else {
            return;
        };
        metacache::put(&media_key, fresh.clone());
        fresh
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

    // 防止快速连点不同分集时慢请求覆写最新选中的目标集状态
    let still_current = ctx
        .selected_tracks_for_item
        .read()
        .map(|id| id.is_empty() || id.as_str() == target_item_id)
        .unwrap_or(true);
    if !still_current {
        return;
    }

    if let Ok(mut g) = ctx.detail_media_sources.write() {
        *g = list.clone();
    }

    // UI_PC.md §7.3: 未手动选择版本时保持空(null), 让核心层的版本筛选正则真正生效!
    let active_idx = list
        .iter()
        .position(|s| s.get("preferred").and_then(Value::as_bool).unwrap_or(false))
        .unwrap_or(0);

    let file_name = ctx
        .detail_file_name
        .read()
        .map(|g| g.clone())
        .unwrap_or_default();
    apply_media_sources_to_ui(ctx, list, active_idx, &file_name, target_item_id);
}

fn apply_media_sources_to_ui(
    ctx: &AppCtx,
    list: &[Value],
    active_idx: usize,
    file_name: &str,
    expected_target_id: &str,
) {
    if list.is_empty() {
        return;
    }
    let idx = active_idx.min(list.len() - 1);
    let mut versions: Vec<(String, String, bool)> = Vec::with_capacity(list.len());
    let mut active_version_label = String::new();
    for (i, s) in list.iter().enumerate() {
        let id = str_field(s, "id");
        let name = str_field(s, "name");
        let display = if name.is_empty() {
            format!("版本 {}", i + 1)
        } else {
            name
        };
        let active = i == idx;
        if active {
            active_version_label = display.clone();
        }
        versions.push((id, display, active));
    }

    let active_src = &list[idx];
    let mut audio_list: Vec<(String, String)> = vec![("auto".into(), "自动 (按设置偏好)".into())];
    let mut sub_list: Vec<(String, String)> = vec![
        ("auto".into(), "自动 (按设置偏好)".into()),
        ("no".into(), "关闭字幕".into()),
    ];
    let mut video_blocks: Vec<Vec<(String, String)>> = Vec::new();
    let mut audio_blocks: Vec<Vec<(String, String)>> = Vec::new();
    let mut sub_blocks: Vec<Vec<(String, String)>> = Vec::new();
    let mut audio_cnt = 0usize;
    let mut sub_cnt = 0usize;

    if let Some(streams) = active_src.get("streams").and_then(Value::as_array) {
        for st in streams {
            let stype = str_field(st, "type_");
            let codec = str_field(st, "codec").to_uppercase();
            let profile = str_field(st, "profile");
            let dt = str_field(st, "display_title");
            let t = str_field(st, "title");
            let lang = str_field(st, "language");
            let is_def = st.get("is_default").and_then(Value::as_bool).unwrap_or(false);

            if stype == "Video" {
                let mut rows: Vec<(String, String)> = Vec::new();
                if !dt.is_empty() {
                    rows.push(("标题".into(), dt));
                } else if !t.is_empty() {
                    rows.push(("标题".into(), t));
                }
                if !codec.is_empty() {
                    let c_val = if !profile.is_empty() {
                        format!("{codec} ({profile})")
                    } else {
                        codec.clone()
                    };
                    rows.push(("编码".into(), c_val));
                }
                if let (Some(w), Some(h)) = (
                    st.get("width").and_then(Value::as_i64),
                    st.get("height").and_then(Value::as_i64),
                ) {
                    if w > 0 && h > 0 {
                        rows.push(("分辨率".into(), format!("{w}×{h}")));
                    }
                }
                let vr_type = str_field(st, "video_range_type");
                let vr_base = str_field(st, "video_range");
                let vr_lower = vr_type.to_ascii_lowercase();
                let dynamic_range = if vr_lower.contains("dovi") || vr_lower.contains("dolby") {
                    if vr_lower.contains("hdr10plus") {
                        "Dolby Vision / HDR10+"
                    } else if vr_lower.contains("hdr10") {
                        "Dolby Vision / HDR10"
                    } else if vr_lower.contains("hlg") {
                        "Dolby Vision / HLG"
                    } else {
                        "Dolby Vision"
                    }
                } else if vr_lower.contains("hdr10plus") {
                    "HDR10+"
                } else if vr_lower.contains("hdr10") {
                    "HDR10"
                } else if vr_lower.contains("hlg") {
                    "HLG"
                } else if !vr_type.is_empty() {
                    vr_type.as_str()
                } else if !vr_base.is_empty() {
                    vr_base.as_str()
                } else {
                    "SDR"
                };
                rows.push(("动态范围".into(), dynamic_range.to_string()));
                if let Some(fps) = st.get("frame_rate").and_then(Value::as_f64) {
                    if fps > 1.0 {
                        rows.push(("帧率".into(), format!("{fps:.3} fps")));
                    }
                }
                if let Some(br) = st.get("bitrate").and_then(Value::as_i64) {
                    let br_s = format_bitrate(br);
                    if !br_s.is_empty() {
                        rows.push(("码率".into(), br_s));
                    }
                }
                if !rows.is_empty() {
                    video_blocks.push(rows);
                }
            } else if stype == "Audio" {
                audio_cnt += 1;
                let layout = str_field(st, "channel_layout");
                let channels = st.get("channels").and_then(Value::as_i64).unwrap_or(0);
                let idx_str = st
                    .get("index")
                    .and_then(Value::as_i64)
                    .map(|n| n.to_string())
                    .unwrap_or_else(|| audio_cnt.to_string());
                let label = if !dt.is_empty() {
                    dt.clone()
                } else if !t.is_empty() {
                    t.clone()
                } else if !lang.is_empty() {
                    format!("{lang} · {codec}")
                } else {
                    format!("音轨 {audio_cnt}")
                };
                audio_list.push((idx_str, label));

                if audio_blocks.len() < 6 {
                    let mut rows: Vec<(String, String)> = Vec::new();
                    if !dt.is_empty() {
                        rows.push(("标题".into(), dt));
                    } else if !t.is_empty() {
                        rows.push(("标题".into(), t));
                    }
                    if !lang.is_empty() {
                        rows.push(("语言".into(), lang));
                    }
                    if !codec.is_empty() {
                        let c_val = if !profile.is_empty() {
                            format!("{codec} ({profile})")
                        } else {
                            codec.clone()
                        };
                        rows.push(("编码".into(), c_val));
                    }
                    if !layout.is_empty() {
                        rows.push(("声道".into(), layout));
                    } else if channels > 0 {
                        rows.push(("声道".into(), format!("{channels} ch")));
                    }
                    if let Some(br) = st.get("bitrate").and_then(Value::as_i64) {
                        let br_s = format_bitrate(br);
                        if !br_s.is_empty() {
                            rows.push(("码率".into(), br_s));
                        }
                    }
                    if is_def {
                        rows.push(("默认".into(), "是".into()));
                    }
                    if !rows.is_empty() {
                        audio_blocks.push(rows);
                    }
                }
            } else if stype == "Subtitle" {
                sub_cnt += 1;
                let idx_str = st
                    .get("index")
                    .and_then(Value::as_i64)
                    .map(|n| n.to_string())
                    .unwrap_or_else(|| sub_cnt.to_string());
                let is_ext = st
                    .get("is_external")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let label = {
                    let base = if !dt.is_empty() {
                        dt.clone()
                    } else if !t.is_empty() {
                        t.clone()
                    } else if !lang.is_empty() {
                        lang.clone()
                    } else {
                        format!("字幕 {sub_cnt}")
                    };
                    if is_ext && !base.contains("外挂") {
                        format!("{base} (外挂)")
                    } else {
                        base
                    }
                };
                sub_list.push((idx_str, label));

                if sub_blocks.len() < 8 {
                    let mut rows: Vec<(String, String)> = Vec::new();
                    if !dt.is_empty() {
                        rows.push(("标题".into(), dt));
                    } else if !t.is_empty() {
                        rows.push(("标题".into(), t));
                    }
                    if !lang.is_empty() {
                        rows.push(("语言".into(), lang));
                    }
                    if !codec.is_empty() {
                        rows.push(("格式".into(), codec));
                    }
                    rows.push(("来源".into(), if is_ext { "外挂".into() } else { "内封".into() }));
                    if is_def {
                        rows.push(("默认".into(), "是".into()));
                    }
                    if !rows.is_empty() {
                        sub_blocks.push(rows);
                    }
                }
            }
        }
    }

    let size_text = active_src
        .get("size_bytes")
        .and_then(Value::as_f64)
        .map(format_size)
        .unwrap_or_default();
    let container = str_field(active_src, "container").to_uppercase();
    let total_br = active_src
        .get("bitrate")
        .and_then(Value::as_i64)
        .map(format_bitrate)
        .unwrap_or_default();
    let src_runtime = active_src
        .get("runtime_secs")
        .and_then(Value::as_f64)
        .map(format_duration_text)
        .unwrap_or_default();

    // Emby 官方纯参数风格：文件 + 视频 + 音频 + 字幕（零废话解释）
    let mut raw_info_blocks: Vec<(String, Vec<(String, String)>)> = Vec::new();
    let mut file_rows: Vec<(String, String)> = Vec::new();
    let file_name_display = if !file_name.is_empty() {
        file_name.to_string()
    } else {
        active_version_label.clone()
    };
    if !file_name_display.is_empty() {
        file_rows.push(("文件名".into(), file_name_display));
    }
    if !container.is_empty() {
        file_rows.push(("容器".into(), container));
    }
    if !size_text.is_empty() {
        file_rows.push(("大小".into(), size_text));
    }
    if !total_br.is_empty() {
        file_rows.push(("总码率".into(), total_br));
    }
    if !src_runtime.is_empty() {
        file_rows.push(("时长".into(), src_runtime));
    }
    if !file_rows.is_empty() {
        raw_info_blocks.push(("文件".into(), file_rows));
    }

    let v_total = video_blocks.len();
    for (i, rows) in video_blocks.into_iter().enumerate() {
        let cat = if v_total > 1 {
            format!("视频 {}", i + 1)
        } else {
            "视频".into()
        };
        raw_info_blocks.push((cat, rows));
    }
    let a_total = audio_blocks.len();
    for (i, rows) in audio_blocks.into_iter().enumerate() {
        let cat = if a_total > 1 {
            format!("音频 {}", i + 1)
        } else {
            "音频".into()
        };
        raw_info_blocks.push((cat, rows));
    }
    let s_total = sub_blocks.len();
    for (i, rows) in sub_blocks.into_iter().enumerate() {
        let cat = if s_total > 1 {
            format!("字幕 {}", i + 1)
        } else {
            "字幕".into()
        };
        raw_info_blocks.push((cat, rows));
    }

    let ui_weak = ctx.ui.clone();
    let expected = expected_target_id.to_string();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            if !expected.is_empty() {
                let cur_target = ui.get_detail_play_target_id();
                let cur_item = ui.get_detail_item_id();
                let matches = if !cur_target.is_empty() {
                    cur_target.as_str() == expected
                } else {
                    cur_item.as_str() == expected
                };
                if !matches {
                    return;
                }
            }

            let info_blocks: Vec<MediaInfoBlock> = raw_info_blocks
                .into_iter()
                .map(|(cat, kvs)| {
                    let kv_rows: Vec<MediaInfoKv> = kvs
                        .into_iter()
                        .map(|(k, v)| MediaInfoKv {
                            key: SharedString::from(k),
                            value: SharedString::from(v),
                        })
                        .collect();
                    MediaInfoBlock {
                        category: SharedString::from(cat),
                        rows: ModelRc::from(Rc::new(VecModel::from(kv_rows))),
                    }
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

            ui.set_detail_spec_badges(ModelRc::from(Rc::new(
                VecModel::<MediaSpecBadge>::default(),
            )));
            ui.set_detail_media_info(ModelRc::from(Rc::new(VecModel::from(info_blocks))));
            ui.set_detail_tech_summary("".into());
            ui.set_detail_media_versions(ModelRc::from(Rc::new(VecModel::from(v_rows))));
            ui.set_detail_active_version_label(active_version_label.into());
            ui.set_detail_active_audio_label("自动 (按设置偏好)".into());
            ui.set_detail_active_sub_label("自动 (按设置偏好)".into());
            if a_rows.len() > 1 {
                ui.set_detail_audio_choices(ModelRc::from(Rc::new(VecModel::from(a_rows))));
            } else {
                ui.set_detail_audio_choices(ModelRc::from(Rc::new(
                    VecModel::<StreamChoiceData>::default(),
                )));
            }
            if s_rows.len() > 2 {
                ui.set_detail_subtitle_choices(ModelRc::from(Rc::new(VecModel::from(s_rows))));
            } else {
                ui.set_detail_subtitle_choices(ModelRc::from(Rc::new(
                    VecModel::<StreamChoiceData>::default(),
                )));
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
        let direct_ep_poster = str_field(ep, "poster_url");
        if !direct_ep_poster.is_empty() {
            urls.push((i, direct_ep_poster));
        } else if ep.get("has_primary").and_then(Value::as_bool).unwrap_or(true) {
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
            season_no: s_no,
            episode_no: e_no,
        });
    }
    (eps, urls)
}

/// #68: 将 Emby 多 CD / 多分段电影解析为详情页可点选的分段卡片(CD 1, CD 2...)。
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
            season_no: None,
            episode_no: Some(part_no),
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
        let raw_role = str_field(p, "role");
        let role = if !raw_role.is_empty() {
            raw_role
        } else {
            match str_field(p, "type_").as_str() {
                "Director" => "导演".to_string(),
                "Writer" => "编剧".to_string(),
                "Producer" => "制片".to_string(),
                "Actor" => "演员".to_string(),
                other => other.to_string(),
            }
        };
        let initial = name.chars().next().map(|c| c.to_string()).unwrap_or_default();
        let direct_img = str_field(p, "image_url");
        if !direct_img.is_empty() {
            urls.push((out.len(), direct_img));
        } else if p.get("has_primary").and_then(Value::as_bool).unwrap_or(false) {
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

fn patch_season_posters(ctx: &AppCtx, urls: Vec<(usize, String)>) {
    let ui_weak = ctx.ui.clone();
    images::batch_load_for_indices_scoped(
        &ctx.core,
        Scope::Detail,
        Priority::Primary,
        urls,
        240,
        move |idx, decoded| {
            let ui_weak = ui_weak.clone();
            let _ = slint::invoke_from_event_loop(move || {
                let Some(ui) = ui_weak.upgrade() else {
                    return;
                };
                let model = ui.get_detail_seasons();
                let Some(vec_model) = model.as_any().downcast_ref::<VecModel<SeasonItemData>>()
                else {
                    return;
                };
                if let Some(mut row) = vec_model.row_data(idx) {
                    row.poster = decoded.to_slint();
                    row.has_poster = true;
                    vec_model.set_row_data(idx, row);
                }
            });
        },
    );
}

fn patch_episode_thumbs(ctx: &AppCtx, mut urls: Vec<(usize, String)>) {
    urls.truncate(120);
    let ui_weak = ctx.ui.clone();
    images::batch_load_for_indices_scoped(
        &ctx.core,
        Scope::Detail,
        Priority::Primary,
        urls,
        360,
        move |idx, decoded| {
            let rounded = decoded.to_rounded_landscape_card();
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
                    row.thumb = rounded.to_slint();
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
        240,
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
