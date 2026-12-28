use std::collections::HashMap;
use std::rc::Rc;

use serde_json::Value;
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, CachedMatch, Priority, Scope};
use crate::pages::{AppCtx, str_field};
use crate::{EpisodeItemData, PersonItemData, SeasonItemData};

#[derive(Clone, Default, serde::Serialize, serde::Deserialize)]
pub struct DetailEpisodeMeta {
    pub id: String,
    pub index_label: String,
    pub name: String,
    pub season_no: Option<i64>,
    pub episode_no: Option<i64>,
}

#[derive(Clone)]
pub(super) struct EpisodeDto {
    pub(super) id: String,
    pub(super) index_label: String,
    pub(super) name: String,
    pub(super) overview: String,
    pub(super) duration: String,
    pub(super) progress: f32,
    pub(super) played: bool,
    pub(super) current: bool,
    pub(super) season_no: Option<i64>,
    pub(super) episode_no: Option<i64>,
}

impl EpisodeDto {
    pub(super) fn into_slint(self) -> EpisodeItemData {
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
pub(super) struct PersonDto {
    pub(super) id: String,
    pub(super) name: String,
    pub(super) role: String,
    pub(super) initial: String,
}

impl PersonDto {
    pub(super) fn into_slint(self) -> PersonItemData {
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
pub(super) struct SeasonDto {
    pub(super) id: String,
    pub(super) name: String,
    pub(super) index: i32,
    pub(super) index_no: Option<i64>,
    pub(super) episode_count: i32,
    pub(super) unplayed_count: i32,
}

impl SeasonDto {
    pub(super) fn into_slint(self) -> SeasonItemData {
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

pub(super) fn format_duration_text(runtime_secs: f64) -> String {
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

pub(super) fn format_status_label(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "continuing" | "returning series" | "in production" => "连载中".to_string(),
        "ended" => "已完结".to_string(),
        "canceled" | "cancelled" => "已取消".to_string(),
        "" => String::new(),
        other => other.to_string(),
    }
}

pub(super) fn format_size(bytes: f64) -> String {
    if bytes <= 0.0 {
        return String::new();
    }
    if bytes >= 1_073_741_824.0 {
        format!("{:.2} GB", bytes / 1_073_741_824.0)
    } else {
        format!("{:.0} MB", bytes / 1_048_576.0)
    }
}

pub(super) fn format_bitrate(bps: i64) -> String {
    if bps <= 0 {
        return String::new();
    }
    if bps >= 1_000_000 {
        format!("{:.1} Mbps", bps as f64 / 1_000_000.0)
    } else {
        format!("{} kbps", bps / 1000)
    }
}

pub(super) fn format_episode_cta(index_label: &str, progress: f32, played: bool) -> String {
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
pub(super) fn pick_and_mark_episode(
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

pub(super) fn store_episode_meta(ctx: &AppCtx, eps: &[EpisodeDto]) {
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

pub(super) fn prefill_episodes(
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

pub(super) fn build_prefilled_episodes(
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

pub(super) fn prefill_people(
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

pub(super) fn build_prefilled_people(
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

pub(super) fn prefill_seasons(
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

pub(super) fn build_prefilled_seasons(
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

pub(super) fn parse_episodes(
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
pub(super) fn parse_movie_parts(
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

pub(super) fn parse_people(val: Option<&Value>, server: &str) -> (Vec<PersonDto>, Vec<(usize, String)>) {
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

pub(super) fn patch_season_posters(ctx: &AppCtx, urls: Vec<(usize, String)>) {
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

pub(super) fn patch_episode_thumbs(ctx: &AppCtx, mut urls: Vec<(usize, String)>) {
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

pub(super) fn patch_people_avatars(ctx: &AppCtx, urls: Vec<(usize, String)>) {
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
