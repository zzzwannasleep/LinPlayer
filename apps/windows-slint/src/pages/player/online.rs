use std::collections::HashMap;
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Model, ModelRc, SharedString, VecModel};
use tempfile::NamedTempFile;

use super::events::mpv_get_str;
use super::{ActivePlayItem, AppCtx, PlayerController};
use crate::online_sub::{self, Hit};
use crate::pages::str_field;
use crate::{PlayerOverlayWindow, TrackItemData, win_chrome};

#[derive(Default)]
pub(super) struct Library {
    pub(super) expired: AtomicBool,
    tracks: Mutex<Vec<Entry>>,
    original: Mutex<Option<String>>,
    results: Mutex<Results>,
}

// Only background workers take this lock. A new load must wait for any
// in-flight subtitle command, and stale workers must not change the new file.
#[derive(Default)]
pub(super) struct PlaybackGate(Mutex<std::sync::Weak<Library>>);

impl PlaybackGate {
    pub(super) fn start<T, E>(
        &self,
        library: &Arc<Library>,
        play: impl FnOnce() -> Result<T, E>,
    ) -> Option<Result<T, E>> {
        let mut active = self.0.lock().unwrap();
        if library.expired.load(Ordering::Acquire) {
            return None;
        }
        let result = play();
        if library.expired.load(Ordering::Acquire) {
            return None;
        }
        if result.is_ok() {
            *active = Arc::downgrade(library);
        }
        Some(result)
    }

    fn subtitle(
        &self,
        library: &Arc<Library>,
    ) -> Result<std::sync::MutexGuard<'_, std::sync::Weak<Library>>, &'static str> {
        let active = self.0.lock().unwrap();
        if library.expired.load(Ordering::Acquire) || !active.ptr_eq(&Arc::downgrade(library)) {
            return Err("播放项目已切换或尚未就绪");
        }
        Ok(active)
    }
}

struct Candidate {
    hit: Hit,
    heading: String,
    details: String,
    languages: [bool; 8],
}

// A filter changes only the visible indices. Clone a hit only when the user acts on it.
#[derive(Default)]
struct Results {
    all: Vec<Candidate>,
    visible: Vec<usize>,
}

impl Results {
    fn filter(&mut self, language: usize) {
        self.visible.clear();
        self.visible.extend(
            self.all
                .iter()
                .enumerate()
                .filter_map(|(i, row)| row.languages[language].then_some(i)),
        );
    }

    fn hit(&self, index: i32) -> Option<&Hit> {
        let row = *self.visible.get(usize::try_from(index).ok()?)?;
        Some(&self.all[row].hit)
    }

    fn rows(&self) -> impl Iterator<Item = &Candidate> {
        self.visible.iter().map(|&i| &self.all[i])
    }
}

// Only subtitle search terms and local matching metadata, never the playback URL or credentials.
struct Search {
    source: i32,
    query: String,
    extra: String,
    file: String,
    default: String,
    local: bool,
    runtime: f32,
    movie: bool,
}

impl Search {
    // Local names have no metadata. local_query normalizes recognized episodes
    // to SxxExx; a bare number left in the original stem belongs to the title.
    fn literal_default(&self) -> bool {
        let tail = self.default.split_whitespace().next_back().unwrap_or("");
        self.movie || (self.local && !tail.is_empty() && tail.bytes().all(|c| c.is_ascii_digit()))
    }

    fn literal_query(&self) -> bool {
        self.movie
            || (self.literal_default()
                && self.query.split('|').next().unwrap_or("").trim() == self.default)
    }

    // The release-name heuristic cuts "Station.19.02" down to "Station".
    // Do not search or match that shorter alias when the local title is known.
    fn numeric_local_title(&self) -> bool {
        let title = online_sub::providers::parse_query(&self.default, self.literal_default()).0;
        self.local
            && title
                .split_whitespace()
                .next_back()
                .is_some_and(|word| word.bytes().all(|c| c.is_ascii_digit()))
    }

    // Apply the same episode to provider requests, headings and result filtering.
    fn resolve_episode(&mut self) {
        use online_sub::providers::parse_query;
        if self.numeric_local_title() {
            self.extra.clear();
        }
        let (title, season, ep) = parse_query(&self.default, self.literal_default());
        if title == self.default {
            return;
        }
        let (first, rest) = self.query.split_once('|').unwrap_or((&self.query, ""));
        let first = first.trim();
        if first.is_empty() || first == self.default {
            return;
        }
        if parse_query(first, false).0 != first
            && !title.eq_ignore_ascii_case(first)
            && !online_sub::providers::aliases("", &self.file)
                .split('|')
                .any(|alias| alias.trim().eq_ignore_ascii_case(first))
        {
            return;
        }
        let mut query = format!("{first} S{season:02}E{ep:02}");
        if !rest.is_empty() {
            query.push('|');
            query.push_str(rest);
        }
        self.query = query;
    }

    fn titles(&self) -> String {
        use online_sub::{episode_match, providers};
        let (first, manual) = self.query.split_once('|').unwrap_or((&self.query, ""));
        let title = providers::parse_query(first.trim(), self.literal_query()).0;
        let default_title = providers::parse_query(&self.default, self.literal_default()).0;
        let mut titles = format!("{title}|{manual}|{}|{default_title}|", self.extra);
        if self.movie {
            titles.push_str(&episode_match::movie_file_title(&self.file));
            // The search alias can stop at a year before "Episode N". Keep the
            // complete release stem for local matching only.
            if let Some((stem, _)) = self.file.rsplit_once('.') {
                titles.push('|');
                titles.push_str(stem);
            }
        } else if !self.numeric_local_title() {
            titles.push_str(&episode_match::file_title(&self.file));
        }
        titles
    }

    fn run(mut self, parent: Option<&Hit>) -> anyhow::Result<Vec<Candidate>> {
        use online_sub::{episode_match, providers};
        self.resolve_episode();
        let literal = self.literal_query();
        let first = self.query.split('|').next().unwrap_or("").trim();
        let (title, season, ep) = providers::parse_query(first, literal);
        let heading = if title == first {
            title.to_owned()
        } else {
            format!("{title} S{season:02}E{ep:02}")
        };
        let titles = self.titles();
        let hits = if let Some(hit) = parent {
            let mut hits = providers::expand(hit)?;
            episode_match::filter_kind(&mut hits, self.movie, title != first, title, &titles);
            hits
        } else {
            if self.source == 3 && literal && !self.movie {
                anyhow::bail!("请指定季集");
            }
            let mut hits = providers::multi(self.source, &self.query, &self.extra, literal)?;
            self.filter(&mut hits, &titles);
            hits
        };
        Ok(hits
            .into_iter()
            .map(|mut hit| {
                if hit.lang.is_empty() && hit.action() == "加载" {
                    hit.lang = match self.source {
                        3 => "英语",
                        4 => "日语",
                        _ => "",
                    }
                    .into();
                }
                let (details, languages) = hit.summary(&self.file, self.movie);
                Candidate {
                    heading: if literal {
                        heading.clone()
                    } else {
                        hit.heading(&heading, &titles)
                    },
                    details,
                    languages,
                    hit,
                }
            })
            .collect())
    }

    fn filter(&self, hits: &mut Vec<Hit>, titles: &str) {
        use online_sub::{episode_match, providers::parse_query};
        let first = self.query.split('|').next().unwrap_or("").trim();
        let (title, season, ep) = parse_query(first, self.literal_query());
        let episode = first != title;
        episode_match::filter_kind(hits, self.movie, episode, title, titles);
        if self.source == 0 {
            episode_match::prefer_complete(hits, self.runtime);
            if episode {
                episode_match::filter(hits, season, ep, titles, &self.file);
            }
        } else if self.source == 2 && episode {
            episode_match::filter_cat(hits, season, ep, titles);
        }
    }
}

enum Action {
    Load(Hit),
    Remove(String),
}

struct Entry {
    id: String,
    title: String,
    urls: Vec<String>,
    file: NamedTempFile,
}

fn external_sub_id(track: &Value, path: &std::path::Path) -> Option<u64> {
    if track["type"] != "sub"
        || track["external"] != true
        || std::path::Path::new(track["external-filename"].as_str()?) != path
    {
        return None;
    }
    track["id"].as_u64().filter(|id| *id > 0)
}

impl Entry {
    fn matches(&self, track: &Value) -> bool {
        external_sub_id(track, self.file.path()).is_some_and(|id| id.to_string() == self.id)
    }
    fn same_bytes(&self, bytes: &[u8]) -> bool {
        self.file
            .as_file()
            .metadata()
            .is_ok_and(|m| m.len() == bytes.len() as u64)
            && std::fs::read(self.file.path()).is_ok_and(|old| old == bytes)
    }
}

fn tracks(ctx: &AppCtx) -> Result<Vec<Value>, &'static str> {
    let raw = ctx
        .core
        .player_mpv_get(json!({"name":"track-list"}))
        .map_err(|_| "读取字幕轨失败")?;
    serde_json::from_str(raw["value"].as_str().ok_or("未能确认字幕轨")?)
        .map_err(|_| "未能确认字幕轨")
}

impl Library {
    fn actions<'a>(
        &self,
        hits: impl Iterator<Item = &'a Hit>,
        tracks: &ModelRc<TrackItemData>,
        secondary: &str,
    ) -> Vec<SharedString> {
        // Never wait on file IO or mpv from the UI. Completion refreshes the labels again.
        let entries = self.tracks.try_lock().ok();
        let mut by_url = HashMap::new();
        if let Some(entries) = &entries {
            let owned: HashMap<_, _> = entries
                .iter()
                .map(|entry| ((entry.id.as_str(), entry.title.as_str()), &entry.urls))
                .collect();
            for track in tracks.iter().filter(|t| t.online_owned) {
                let Some(urls) = owned.get(&(track.id.as_str(), track.title.as_str())) else {
                    continue;
                };
                let label = if track.id.as_str() == secondary {
                    "副字幕"
                } else if track.selected {
                    "主字幕"
                } else {
                    "已加载"
                };
                for url in urls.iter() {
                    by_url.insert(url.as_str(), label);
                }
            }
        }
        hits.map(|h| {
            by_url
                .get(h.url.as_str())
                .copied()
                .unwrap_or_else(|| h.action())
                .into()
        })
        .collect()
    }

    pub(super) fn owns(&self, id: &str, title: &str) -> bool {
        self.tracks
            .lock()
            .unwrap()
            .iter()
            .any(|t| t.id == id && t.title == title)
    }
    fn original(&self, ctx: &AppCtx, item: &ActivePlayItem) -> String {
        if item.series_id.is_empty() || item.server.is_empty() || !item.local_path.is_empty() {
            return String::new();
        }
        if let Some(name) = self.original.lock().unwrap().clone() {
            return name;
        }
        let Some(session) = ctx.current_session().filter(|s| s.server == item.server) else {
            return String::new();
        };
        let Ok(v) = ctx
            .core
            .emby_item_detail(session.to_args_with(json!({"item_id":item.series_id})))
        else {
            return String::new();
        };
        let name = str_field(&v, "original_title");
        *self.original.lock().unwrap() = Some(name.clone());
        name
    }
}
pub(super) fn sync_subtitle_selection<'a>(
    tracks: &mut [TrackItemData],
    primary: &str,
    secondary: &'a str,
) -> &'a str {
    // mpv marks both subtitles as selected. The primary list must only highlight sid.
    let mut active = "no";
    for track in tracks {
        track.selected = track.id.as_str() == primary;
        if !track.selected && track.id.as_str() == secondary {
            active = secondary;
        }
    }
    active
}

fn set_subtitle(ctx: &AppCtx, id: &str, secondary: bool) -> Result<(), &'static str> {
    let (target, other) = if secondary {
        ("secondary-sid", "sid")
    } else {
        ("sid", "secondary-sid")
    };
    if id != "no" && mpv_get_str(ctx, other) == id {
        return Err("主副字幕不能使用同一轨道，请先切换或关闭另一条字幕");
    }
    if secondary {
        ctx.core.player_set_secondary_sub(json!({"id":id}))
    } else {
        ctx.core.player_set_track(json!({"kind":"sub","id":id}))
    }
    .map_err(|_| "切换字幕失败")?;
    if mpv_get_str(ctx, target) != id {
        return Err("未能切换到所选字幕");
    }
    Ok(())
}

impl PlayerController {
    pub(super) fn bind_online(self: &Arc<Self>, ctx: &AppCtx, overlay: &PlayerOverlayWindow) {
        let action_ctrl = self.clone();
        overlay.on_refresh_online_actions(move || {
            let Some(o) = action_ctrl.overlay.upgrade() else {
                return;
            };
            if o.get_online_results().row_count() == 0 {
                return;
            }
            let library = action_ctrl.online.read().unwrap().clone();
            let results = library.results.lock().unwrap();
            let tracks = o.get_subtitle_tracks();
            let secondary = o.get_active_secondary_sub();
            let actions = library.actions(results.rows().map(|r| &r.hit), &tracks, &secondary);
            drop(results);
            if !o.get_online_actions().iter().eq(actions.iter().cloned()) {
                o.set_online_actions(ModelRc::from(Rc::new(VecModel::from(actions))));
            }
        });
        let panel = self.clone();
        overlay.on_filter_online(move |language| {
            let Some(o) = panel.overlay.upgrade() else {
                return;
            };
            let Ok(index) = usize::try_from(language) else {
                return;
            };
            if index >= 8 {
                return;
            }
            let library = panel.online.read().unwrap().clone();
            let mut results = library.results.lock().unwrap();
            results.filter(index);
            let len = results.visible.len();
            let mut names = Vec::<SharedString>::with_capacity(len);
            let mut titles = Vec::<SharedString>::with_capacity(len);
            let mut details = Vec::<SharedString>::with_capacity(len);
            for row in results.rows() {
                names.push(row.hit.name.as_str().into());
                titles.push(row.heading.as_str().into());
                details.push(row.details.as_str().into());
            }
            drop(results);
            o.set_online_titles(ModelRc::from(Rc::new(VecModel::from(titles))));
            o.set_online_details(ModelRc::from(Rc::new(VecModel::from(details))));
            o.set_online_language(language);
            o.set_online_message(
                match (names.len(), language) {
                    (0, 0) => "未找到匹配字幕，试试其他片名或来源".to_owned(),
                    (0, _) => "没有匹配的语种，点击全部返回".to_owned(),
                    (n, _) => format!("{n} 条结果 · 语种按来源或文件名识别"),
                }
                .into(),
            );
            o.set_online_results(ModelRc::from(Rc::new(VecModel::from(names))));
            o.invoke_refresh_online_actions();
        });
        let weak = self.overlay.clone();
        let search_ctrl = self.clone();
        let search_ctx = ctx.clone();
        overlay.on_online_search(move |query, index| {
            let owner = search_ctrl.clone();
            let search_ctx = search_ctx.clone();
            let library = owner.online.read().unwrap().clone();
            let before = owner.active_item.read().unwrap().clone();
            let Some(ov) = weak.upgrade() else { return };
            ov.set_online_busy(true);
            ov.set_online_message("正在搜索…".into());
            ov.set_online_language(0);
            ov.set_online_results(Default::default());
            let source = ov.get_online_source();
            let movie = ov.get_online_movie();
            let parent = {
                let mut results = library.results.lock().unwrap();
                let parent = results.hit(index).cloned();
                *results = Results::default();
                parent
            };
            let runtime = ov.get_duration_secs();
            let handle = weak.clone();
            let title = ov.get_media_title().to_string();
            let episode = ov.get_media_subtitle().to_string();
            let default = ov.get_online_default().to_string();
            let query = if parent.is_some() {
                ov.get_online_search_query().to_string()
            } else {
                let input = if query == ov.get_media_title() && !default.is_empty() {
                    default.clone()
                } else {
                    query.to_string()
                };
                ov.set_online_search_query(input.clone().into());
                input
            };
            let auto = query == default;
            let extra = if auto {
                ov.get_online_aliases().to_string()
            } else {
                String::new()
            };
            let file = ov.get_online_file().to_string();
            std::thread::spawn(move || {
                let extra = if auto && parent.is_none() && !movie {
                    let original = library.original(&search_ctx, &before);
                    online_sub::providers::aliases(&original, &file)
                } else {
                    extra
                };
                if !owner.online_current(&library, &before) {
                    return;
                }
                let request = Search {
                    source,
                    query,
                    extra,
                    file,
                    default,
                    local: !before.local_path.is_empty(),
                    runtime,
                    movie,
                };
                let found = request.run(parent.as_ref());
                let _ = slint::invoke_from_event_loop(move || {
                    if !owner.online_current(&library, &before) {
                        return;
                    }
                    let Some(o) = handle.upgrade() else { return };
                    o.set_online_busy(false);
                    if o.get_media_title().as_str() != title
                        || o.get_media_subtitle().as_str() != episode
                    {
                        o.set_online_message("".into());
                        return;
                    }
                    match found {
                        Ok(hits) => {
                            library.results.lock().unwrap().all = hits;
                            o.invoke_filter_online(0);
                        }
                        Err(e) => o.set_online_message(online_sub::message(&e).into()),
                    }
                });
            });
        });
        let c = ctx.clone();
        let ctrl_load = self.clone();
        let removal = self.clone();
        let remove_ctx = ctx.clone();
        overlay.on_remove_online(move |id| {
            removal.run_online(remove_ctx.clone(), Action::Remove(id.to_string()))
        });
        overlay.on_online_load(move |idx| {
            let Some(ov) = ctrl_load.overlay.upgrade() else {
                return;
            };
            let library = ctrl_load.online.read().unwrap().clone();
            let Some(hit) = library.results.lock().unwrap().hit(idx).cloned() else {
                return;
            };
            if let Some(url) = hit.web() {
                win_chrome::open_external(url);
                ov.set_online_message("网页下载后请导入本地字幕".into());
                return;
            }
            if hit.action() == "展开" {
                ov.invoke_online_search(ov.get_online_query(), idx);
                return;
            }
            ctrl_load.run_online(c.clone(), Action::Load(hit));
        });
    }

    pub(super) fn reset_online(&self) {
        // Invalidate queued callbacks even if a request still holds the old library.
        let old = std::mem::take(&mut *self.online.write().unwrap());
        old.expired.store(true, Ordering::Release);
        if let Ok(mut tracks) = old.tracks.try_lock() {
            tracks.clear();
        }
        if let Some(o) = self.overlay.upgrade() {
            o.set_active_secondary_sub("no".into());
            o.set_online_busy(false);
            o.set_online_language(0);
            o.set_online_results(Default::default());
            o.set_online_default("".into());
            o.set_online_query("".into());
            o.set_online_aliases("".into());
            o.set_online_file("".into());
            o.set_online_movie(false);
            o.set_online_message("".into());
        }
    }

    pub(super) fn online_current(&self, library: &Arc<Library>, before: &ActivePlayItem) -> bool {
        if !Arc::ptr_eq(&self.online.read().unwrap(), library) {
            return false;
        }
        let now = self.active_item.read().unwrap();
        before.item_id == now.item_id
            && before.server == now.server
            && before.local_path == now.local_path
    }

    pub(super) fn select_subtitle(self: &Arc<Self>, ctx: AppCtx, id: String, secondary: bool) {
        let library = self.online.read().unwrap().clone();
        let ctrl = self.clone();
        std::thread::spawn(move || {
            {
                let Ok(_guard) = ctrl.playback_gate.subtitle(&library) else {
                    return;
                };
                match set_subtitle(&ctx, &id, secondary) {
                    Ok(()) => {
                        let kind = if secondary { "secondary_sub" } else { "sub" };
                        if !library.expired.load(Ordering::Acquire) {
                            ctrl.remember_manual_track(kind, &id);
                        }
                    }
                    Err(msg) => ctx.toast(msg, true),
                }
            }
            ctrl.refresh_tracks(&ctx);
        });
    }

    fn manage_online(
        &self,
        ctx: &AppCtx,
        library: &Arc<Library>,
        before: &ActivePlayItem,
        action: Action,
    ) -> Result<&'static str, &'static str> {
        let valid = || {
            if self.online_current(library, before) {
                Ok(())
            } else {
                Err("播放项目已切换")
            }
        };
        valid()?;
        let list = tracks(ctx)?;
        valid()?;
        let mut items = library.tracks.lock().unwrap();
        items.retain(|entry| list.iter().any(|track| entry.matches(track)));
        let hit = match action {
            Action::Remove(id) => {
                let index = items
                    .iter()
                    .position(|t| t.id == id)
                    .ok_or("找不到对应的在线字幕")?;
                let _guard = self.playback_gate.subtitle(library)?;
                valid()?;
                ctx.core
                    .player_mpv_command(json!({"args":["sub-remove",id]}))
                    .map_err(|_| "移除失败，请重试")?;
                items.remove(index);
                return Ok("已移除在线字幕");
            }
            Action::Load(hit) => hit,
        };
        let select = |id: &str| {
            let _guard = self.playback_gate.subtitle(library)?;
            valid()?;
            set_subtitle(ctx, id, false)?;
            Ok("已切换到已有字幕")
        };
        if let Some(t) = items.iter().find(|t| t.urls.contains(&hit.url)) {
            return select(&t.id);
        }
        drop(items);
        let bytes = online_sub::fetch(&hit).map_err(|e| online_sub::message(&e))?;
        valid()?;
        let mut items = library.tracks.lock().unwrap();
        if let Some(t) = items.iter_mut().find(|t| t.same_bytes(&bytes)) {
            t.urls.push(hit.url);
            return select(&t.id);
        }
        let file = online_sub::save(&bytes, &hit.ext).map_err(|_| "无法保存临时字幕")?;
        let title = format!("{} · {}", hit.label(), hit.name);
        let _guard = self.playback_gate.subtitle(library)?;
        valid()?;
        ctx.core
            .player_add_subtitle(json!({"url":file.path(),"title":title,"select":true}))
            .map_err(|_| "加载失败，请先播放视频")?;
        // The core returns the current sid, which may have changed since sub-add.
        valid()?;
        let list = tracks(ctx)?;
        valid()?;
        let id = list
            .iter()
            .find_map(|track| external_sub_id(track, file.path()))
            .ok_or("未能确认挂载的轨道")?
            .to_string();
        items.push(Entry {
            id,
            title,
            urls: vec![hit.url],
            file,
        });
        Ok("已加载在线字幕")
    }

    fn run_online(self: &Arc<Self>, ctx: AppCtx, action: Action) {
        let Some(ov) = self.overlay.upgrade() else {
            return;
        };
        if ov.get_online_busy() {
            return;
        }
        let removing = matches!(&action, Action::Remove(_));
        ov.set_online_busy(true);
        ov.set_online_message(
            if removing {
                "正在移除…"
            } else {
                "正在加载…"
            }
            .into(),
        );
        let ctrl = self.clone();
        let library = self.online.read().unwrap().clone();
        let before = self.active_item.read().unwrap().clone();
        std::thread::spawn(move || {
            let result = ctrl.manage_online(&ctx, &library, &before, action);
            if !ctrl.online_current(&library, &before) {
                return;
            }
            ctrl.refresh_tracks(&ctx);
            let _ = slint::invoke_from_event_loop(move || {
                if !ctrl.online_current(&library, &before) {
                    return;
                }
                if let Some(o) = ctrl.overlay.upgrade() {
                    o.invoke_refresh_online_actions();
                    o.set_online_message(result.unwrap_or_else(|msg| msg).into());
                    o.set_online_busy(false);
                }
            });
        });
    }
}

#[cfg(test)]
mod tests;
