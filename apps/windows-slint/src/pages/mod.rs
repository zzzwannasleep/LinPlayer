pub mod detail;
pub mod downloads;
pub mod favorites;
pub mod home;
pub mod library;
pub mod localmedia;
pub mod player;
pub mod plugins;
pub mod poster_wall;
pub mod search;
pub mod servers;
pub mod settings;
pub mod uhd;

use std::collections::HashMap;
use std::rc::Rc;
use std::sync::{Arc, RwLock};
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::{CoreClient, Session, images, metacache};
use crate::shortcuts::ShortcutRegistry;
use crate::{ContextMenuAction, MainWindow, MediaItemData};

#[derive(Clone, Default)]
pub struct ContextTarget {
    #[allow(dead_code)]
    pub kind: String, // "media" | "resume" | "library"
    pub id: String,
    pub title: String,
    #[allow(dead_code)]
    pub blocked: bool,
}

#[derive(Clone, Default, Debug)]
#[allow(dead_code)]
pub struct UpdateInfoCache {
    pub tag: String,
    pub version: String,
    pub name: String,
    pub notes: String,
    pub html_url: String,
    pub asset_name: String,
    pub asset_url: String,
    pub asset_size: i64,
    pub published_at: String,
    pub prerelease: bool,
    pub can_self_update: bool,
    pub ignored: bool,
    pub current: String,
    pub last_update_error: String,
}

#[derive(Clone, Default, Debug)]
pub struct UpdateRuntimeState {
    pub latest: Option<UpdateInfoCache>,
    pub pending_offer: Option<UpdateInfoCache>,
    pub last_error_prompted: bool,
    pub downloading: bool,
    pub checking: bool,
}

#[derive(Clone)]
pub struct AppCtx {
    pub core: CoreClient,
    pub session: Arc<RwLock<Option<Session>>>,
    pub ui: slint::Weak<MainWindow>,
    pub nav_stack: Arc<RwLock<Vec<String>>>,
    pub selected_media_source_id: Arc<RwLock<String>>,
    pub selected_tracks_for_item: Arc<RwLock<String>>,
    pub selected_audio_index: Arc<RwLock<Option<String>>>,
    pub selected_sub_index: Arc<RwLock<Option<String>>>,
    pub local_progress: Arc<RwLock<HashMap<String, f64>>>,
    pub data_dir: std::path::PathBuf,
    pub detail_item_type: Arc<RwLock<String>>,
    pub detail_media_sources: Arc<RwLock<Vec<Value>>>,
    pub detail_file_name: Arc<RwLock<String>>,
    pub detail_season_episodes: Arc<RwLock<Vec<detail::DetailEpisodeMeta>>>,
    pub hero_slides: Arc<RwLock<Vec<home::HeroSlideDto>>>,
    pub hero_index: Arc<RwLock<usize>>,
    pub home_loaded_server: Arc<RwLock<String>>,
    pub calendar_cache: Arc<RwLock<Vec<favorites::CalendarDto>>>,
    pub calendar_day_initialized: Arc<RwLock<bool>>,
    pub shortcuts: Arc<RwLock<ShortcutRegistry>>,
    pub library_sort_default: Arc<RwLock<String>>,
    pub library_sort_by_view: Arc<RwLock<HashMap<String, String>>>,
    pub is_admin: Arc<RwLock<bool>>,
    pub can_download: Arc<RwLock<bool>>,
    pub context_target: Arc<RwLock<ContextTarget>>,
    pub update_state: Arc<RwLock<UpdateRuntimeState>>,
    pub app_version: String,
}

impl AppCtx {
    pub fn current_session(&self) -> Option<Session> {
        self.session.read().ok().and_then(|g| g.clone())
    }

    pub fn set_session(&self, s: Option<Session>) {
        let has = s.is_some();
        let is_uhd = s.as_ref().map(|x| x.is_uhd()).unwrap_or(false);
        let is_scrapable = s.as_ref().map(|x| x.is_scrapable()).unwrap_or(false);
        let is_cloud = s.as_ref().map(|x| x.is_cloud_drive()).unwrap_or(false);
        let name = s
            .as_ref()
            .map(|x| x.server_name.clone())
            .unwrap_or_default();
        let prev_scope = self
            .session
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(Session::cache_scope));
        let next_scope = s.as_ref().map(Session::cache_scope);
        if let Some(ref sess) = s {
            // 登记当前线路 → 账号主 origin 别名，切线时 100% 复用内存中已解码封面
            images::set_origin_alias(&sess.server, sess.canonical_server());
        }
        if let Ok(mut g) = self.session.write() {
            *g = s.clone();
        }
        // 仅在切换不同账号/退出登录时重置首页已加载标记；同账号切线继续复用持久化与内存缓存
        if prev_scope != next_scope {
            self.clear_caches();
        }
        let ui_weak = self.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_has_server(has);
                ui.set_is_uhd_server(is_uhd);
                ui.set_is_scrapable_source(is_scrapable);
                ui.set_is_cloud_drive(is_cloud);
                ui.set_server_name(name.into());
            }
        });

        // 异步探测当前用户权限(emby.permissions: is_admin / can_download)
        if let Some(sess) = s {
            let c = self.clone();
            std::thread::spawn(move || {
                if let Ok(perm) = c.core.emby_permissions(sess.to_args()) {
                    let admin = perm.get("is_admin").and_then(Value::as_bool).unwrap_or(false);
                    let dl = perm.get("can_download").and_then(Value::as_bool).unwrap_or(true);
                    if let Ok(mut g) = c.is_admin.write() {
                        *g = admin;
                    }
                    if let Ok(mut g) = c.can_download.write() {
                        *g = dl;
                    }
                }
            });
        }
    }

    pub fn clear_caches(&self) {
        if let Ok(mut g) = self.home_loaded_server.write() {
            g.clear();
        }
    }

    /// 精准失效单个条目的详情/剧集缓存（以及关联的继续观看缓存），不波及整库其他缓存。
    pub fn invalidate_detail_cache(&self, _server: &str, item_id: &str) {
        if let Some(sess) = self.current_session() {
            let scope = sess.cache_scope();
            metacache::invalidate(&format!("{scope}|detail:{item_id}"));
            metacache::invalidate(&format!("{scope}|seasons:{item_id}"));
            metacache::invalidate(&format!("{scope}|eps:{item_id}"));
            metacache::invalidate(&format!("{scope}|home:resume"));
        }
    }

    /// 精准失效当前账号的首页视图与书架缓存（用于屏蔽库/改馆/改序等结构变更）。
    pub fn invalidate_home_views_cache(&self) {
        if let Some(sess) = self.current_session() {
            let scope = sess.cache_scope();
            metacache::invalidate(&format!("{scope}|home:views"));
            metacache::invalidate(&format!("{scope}|home:counts"));
            metacache::invalidate(&format!("{scope}|home:hero"));
            metacache::invalidate_prefix(&format!("{scope}|home:shelf:"));
        }
    }

    pub fn invalidate_favorites_cache(&self) {
        if let Some(sess) = self.current_session() {
            metacache::invalidate_prefix(&format!("{}|fav:", sess.cache_scope()));
        }
    }

    pub fn load_library_sort_prefs(&self, prefs: &Value) {
        if let Some(s) = prefs.get("library_sort").and_then(Value::as_str) {
            if !s.is_empty() {
                if let Ok(mut g) = self.library_sort_default.write() {
                    *g = s.to_string();
                }
            }
        }
        if let Some(obj) = prefs.get("library_sort_by_view").and_then(Value::as_object) {
            if let Ok(mut g) = self.library_sort_by_view.write() {
                g.clear();
                for (k, v) in obj {
                    if let Some(sv) = v.as_str() {
                        if !sv.is_empty() {
                            g.insert(k.clone(), sv.to_string());
                        }
                    }
                }
            }
        }
    }

    pub fn sort_for_view(&self, view_id: &str) -> String {
        if !view_id.is_empty() {
            if let Ok(g) = self.library_sort_by_view.read() {
                if let Some(s) = g.get(view_id) {
                    if !s.is_empty() {
                        return s.clone();
                    }
                }
            }
        }
        self.library_sort_default
            .read()
            .ok()
            .filter(|s| !s.is_empty())
            .map(|s| s.clone())
            .unwrap_or_else(|| "DateCreated".into())
    }

    pub fn remember_sort_for_view(&self, view_id: &str, sort: &str) {
        if sort.is_empty() {
            return;
        }
        if let Ok(mut g) = self.library_sort_default.write() {
            *g = sort.to_string();
        }
        let by_view_snapshot = if !view_id.is_empty() {
            if let Ok(mut g) = self.library_sort_by_view.write() {
                g.insert(view_id.to_string(), sort.to_string());
                Some(g.clone())
            } else {
                None
            }
        } else {
            None
        };
        let core = self.core.clone();
        let sort_owned = sort.to_string();
        std::thread::spawn(move || {
            let mut payload = json!({ "library_sort": sort_owned });
            if let Some(map) = by_view_snapshot {
                payload["library_sort_by_view"] = json!(map);
            }
            let _ = core.prefs_set_prefs(payload);
        });
    }

    pub fn load_local_progress_from_disk(&self) {
        let p = self.data_dir.join("local_progress.json");
        if let Ok(raw) = std::fs::read_to_string(&p) {
            if let Ok(map) = serde_json::from_str::<HashMap<String, f64>>(&raw) {
                if let Ok(mut g) = self.local_progress.write() {
                    *g = map;
                }
            }
        }
    }

    pub fn get_local_progress(&self, path: &str) -> f64 {
        self.local_progress
            .read()
            .ok()
            .and_then(|g| g.get(path).copied())
            .unwrap_or(0.0)
    }

    pub fn save_local_progress(&self, path: &str, secs: f64) {
        if path.is_empty() {
            return;
        }
        let snapshot = {
            let Ok(mut g) = self.local_progress.write() else {
                return;
            };
            if secs <= 5.0 {
                g.remove(path);
            } else {
                g.insert(path.to_string(), secs);
            }
            g.clone()
        };
        let p = self.data_dir.join("local_progress.json");
        if let Ok(s) = serde_json::to_string(&snapshot) {
            let _ = std::fs::write(p, s);
        }
    }

    pub fn reset_local_progress(&self, path: &str) {
        self.save_local_progress(path, 0.0);
    }

    pub fn toast(&self, msg: impl Into<String>, is_error: bool) {
        let msg = msg.into();
        let wait_ms = if is_error { 4600 } else { 2800 };
        let ui_weak = self.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_toast_message(msg.clone().into());
                let ui_weak2 = ui_weak.clone();
                slint::Timer::single_shot(Duration::from_millis(wait_ms), move || {
                    if let Some(ui2) = ui_weak2.upgrade() {
                        if ui2.get_toast_message().as_str() == msg {
                            ui2.set_toast_message("".into());
                        }
                    }
                });
            }
        });
    }

    pub fn navigate(&self, route: &str) {
        images::set_active_route(route);
        let route = route.to_string();
        let ui_weak = self.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                if ui.get_current_route().as_str() != route {
                    ui.set_current_route(route.into());
                    // 切页后主动归位主 FocusScope，防止卸载旧页面输入框导致快捷键失焦
                    ui.invoke_focus_root();
                    // 轻微淡入（0.55 -> 1.0），不闪白/黑，配合顶栏药丸滑块丝滑过渡
                    ui.set_page_opacity(0.55);
                    let ui_weak2 = ui_weak.clone();
                    slint::Timer::single_shot(Duration::from_millis(18), move || {
                        if let Some(ui2) = ui_weak2.upgrade() {
                            ui2.set_page_opacity(1.0);
                        }
                    });
                }
            }
        });
    }

    pub fn push_nav(&self, from_route: &str) {
        if let Ok(mut stack) = self.nav_stack.write() {
            if stack.last().map(String::as_str) != Some(from_route) {
                stack.push(from_route.to_string());
            }
        }
    }

    pub fn go_back(&self) {
        let prev = self
            .nav_stack
            .write()
            .ok()
            .and_then(|mut s| s.pop())
            .unwrap_or_else(|| "home".to_string());
        self.navigate(&prev);
    }

    /// 唤起全局统一右键菜单(UI_PC.md §5.3: 条目卡与库卡分开两套菜单; 屏蔽所有人可用, 管理员项按权限追加)。
    pub fn open_context_menu(
        &self,
        kind: &str,
        id: String,
        title: String,
        x: f32,
        y: f32,
        blocked: bool,
    ) {
        let admin = self.is_admin.read().map(|g| *g).unwrap_or(false);
        let can_dl = self.can_download.read().map(|g| *g).unwrap_or(true);
        if let Ok(mut t) = self.context_target.write() {
            *t = ContextTarget {
                kind: kind.to_string(),
                id,
                title: title.clone(),
                blocked,
            };
        }

        let mut acts: Vec<ContextMenuAction> = Vec::new();
        let push = |acts: &mut Vec<ContextMenuAction>, id: &str, label: &str, danger: bool, sep: bool| {
            acts.push(ContextMenuAction {
                id: SharedString::from(id),
                label: SharedString::from(label),
                danger,
                separator_before: sep,
            });
        };

        if kind == "library" {
            push(&mut acts, "lib.open", "打开此媒体库", false, false);
            if blocked {
                push(&mut acts, "lib.unblock", "解除屏蔽此媒体库", false, true);
            } else {
                push(&mut acts, "lib.block", "屏蔽此媒体库", true, true);
            }
            if admin {
                push(&mut acts, "lib.scan", "扫描媒体库 (管理员)", false, true);
            }
        } else {
            push(&mut acts, "item.play", "立即播放", false, false);
            push(&mut acts, "item.detail", "查看详情", false, false);
            push(&mut acts, "item.fav", "收藏 / 取消收藏", false, true);
            push(&mut acts, "item.played", "标记为已看", false, false);
            push(&mut acts, "item.unplayed", "标记为未看", false, false);
            if can_dl {
                push(&mut acts, "item.download", "加入离线下载", false, true);
            }
            if kind == "resume" {
                push(&mut acts, "item.hide_resume", "从继续观看移除", false, true);
            }
            if self
                .current_session()
                .map(|s| s.is_scrapable())
                .unwrap_or(false)
            {
                push(&mut acts, "item.rematch", "重新识别 (TMDB)", false, true);
            }
            if admin {
                push(&mut acts, "item.refresh", "刷新元数据 (管理员)", false, true);
            }
            push(&mut acts, "item.block", "屏蔽此条目", true, true);
        }

        let ui_weak = self.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_ctx_menu_title(title.into());
                ui.set_ctx_menu_x(x);
                ui.set_ctx_menu_y(y);
                ui.set_ctx_menu_actions(ModelRc::from(Rc::new(VecModel::from(acts))));
                ui.set_ctx_menu_open(true);
            }
        });
    }

    pub fn close_context_menu(&self) {
        let ui_weak = self.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_ctx_menu_open(false);
            }
        });
    }

    pub fn run_context_action(
        &self,
        action_id: &str,
        play_fn: impl FnOnce(String) + 'static,
    ) {
        self.close_context_menu();
        let target = self
            .context_target
            .read()
            .map(|g| g.clone())
            .unwrap_or_default();
        if target.id.is_empty() {
            return;
        }
        let Some(sess) = self.current_session() else {
            return;
        };

        match action_id {
            "lib.open" => {
                self.navigate("library");
                library::open_view(self, target.id, "DateCreated".into());
            }
            "lib.block" | "lib.unblock" => {
                let block = action_id == "lib.block";
                let c = self.clone();
                std::thread::spawn(move || {
                    let res = c.core.emby_set_blocked(json!({
                        "item_id": target.id,
                        "name": target.title,
                        "blocked": block,
                    }));
                    match res {
                        Ok(_) => {
                            c.invalidate_home_views_cache();
                            c.toast(if block { "已屏蔽该媒体库" } else { "已解除屏蔽" }, false);
                            home::load_force(&c);
                            library::load_views_only_force(&c);
                        }
                        Err(e) => c.toast(e.advice(), true),
                    }
                });
            }
            "lib.scan" => {
                let c = self.clone();
                std::thread::spawn(move || match c.core.emby_scan_libraries(sess.to_args()) {
                    Ok(_) => c.toast("已触发服务器媒体库扫描", false),
                    Err(e) => c.toast(e.advice(), true),
                });
            }
            "item.play" => play_fn(target.id),
            "item.detail" => {
                let from = self
                    .ui
                    .upgrade()
                    .map(|u| u.get_current_route().to_string())
                    .unwrap_or_else(|| "home".into());
                detail::open(self, target.id, &from);
            }
            "item.fav" => {
                let c = self.clone();
                std::thread::spawn(move || {
                    let cur = c
                        .core
                        .emby_item_detail(sess.to_args_with(json!({
                            "item_id": target.id,
                            "with_children": false,
                        })))
                        .ok()
                        .and_then(|d| d.get("is_favorite").and_then(Value::as_bool))
                        .unwrap_or(false);
                    match c.core.emby_set_favorite(sess.to_args_with(json!({
                        "item_id": target.id,
                        "fav": !cur,
                    }))) {
                        Ok(_) => {
                            c.invalidate_detail_cache(&sess.server, &target.id);
                            c.invalidate_favorites_cache();
                            c.toast(if !cur { "已加入收藏" } else { "已取消收藏" }, false);
                        }
                        Err(e) => c.toast(e.advice(), true),
                    }
                });
            }
            "item.played" | "item.unplayed" => {
                let played = action_id == "item.played";
                let c = self.clone();
                std::thread::spawn(move || match c.core.emby_set_played(sess.to_args_with(json!({
                    "item_id": target.id,
                    "played": played,
                }))) {
                    Ok(_) => {
                        c.invalidate_detail_cache(&sess.server, &target.id);
                        c.toast(if played { "已标记为已看" } else { "已标记为未看" }, false);
                        home::refresh_resume_only(&c);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            }
            "item.hide_resume" => {
                let c = self.clone();
                std::thread::spawn(move || match c.core.emby_hide_resume(sess.to_args_with(json!({
                    "item_id": target.id,
                    "hide": true,
                }))) {
                    Ok(_) => {
                        c.invalidate_detail_cache(&sess.server, &target.id);
                        c.toast("已从继续观看中移除", false);
                        home::refresh_resume_only(&c);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            }
            "item.download" => {
                let c = self.clone();
                let poster_url = images::emby_image_url(&sess.server, &target.id, "Primary");
                std::thread::spawn(move || match c.core.download_enqueue(json!({
                    "item_id": target.id,
                    "type_": "Movie",
                    "title": target.title,
                    "container": "mkv",
                    "poster_url": poster_url,
                })) {
                    Ok(_) => c.toast("已加入离线下载队列", false),
                    Err(e) => c.toast(e.advice(), true),
                });
            }
            "item.rematch" => {
                localmedia::open_rematch_modal(self, target.id, String::new(), target.title);
            }
            "item.refresh" => {
                let c = self.clone();
                std::thread::spawn(move || match c.core.emby_refresh_item(sess.to_args_with(json!({
                    "item_id": target.id,
                    "full": true,
                }))) {
                    Ok(_) => c.toast("已提交元数据刷新任务", false),
                    Err(e) => c.toast(e.advice(), true),
                });
            }
            "item.block" => {
                let c = self.clone();
                std::thread::spawn(move || match c.core.emby_set_blocked(json!({
                    "item_id": target.id,
                    "name": target.title,
                    "blocked": true,
                })) {
                    Ok(_) => {
                        c.invalidate_home_views_cache();
                        c.invalidate_detail_cache(&sess.server, &target.id);
                        c.toast("已屏蔽该条目，可在「设置 → 已屏蔽的内容」解除", false);
                        home::load_force(&c);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            }
            _ => {}
        }
    }
}

/// 线程安全的卡片传输结构(`slint::Image` 不可跨线程发送,只能在 UI 线程转换)。
#[derive(Clone, Default)]
pub struct MediaCardDto {
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub year: String,
    pub rating: String,
    pub badge: String,
    pub remaining: String,
    pub progress: f32,
    pub played: bool,
    pub unplayed_count: i32,
}

impl MediaCardDto {
    pub fn into_slint(self) -> MediaItemData {
        MediaItemData {
            id: SharedString::from(self.id),
            title: SharedString::from(self.title),
            subtitle: SharedString::from(self.subtitle),
            year: SharedString::from(self.year),
            rating: SharedString::from(self.rating),
            badge: SharedString::from(self.badge),
            remaining: SharedString::from(self.remaining),
            progress: self.progress,
            played: self.played,
            unplayed_count: self.unplayed_count,
            poster: Image::default(),
            has_poster: false,
        }
    }
}

pub fn str_field(v: &Value, k: &str) -> String {
    v.get(k)
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string()
}

pub fn media_item_from_json(v: &Value, server: &str, landscape: bool) -> (MediaCardDto, String) {
    let id = str_field(v, "id");
    let raw_name = {
        let n = str_field(v, "name");
        if n.is_empty() {
            str_field(v, "title")
        } else {
            n
        }
    };
    let series = str_field(v, "series_name");
    let year = v
        .get("year")
        .and_then(Value::as_i64)
        .map(|y| y.to_string())
        .unwrap_or_default();
    let season_no = v.get("season_no").and_then(Value::as_i64);
    let ep_no = v.get("episode_no").and_then(Value::as_i64);
    let badge = match (season_no, ep_no) {
        (Some(s), Some(e)) => format!("S{s}E{e}"),
        (None, Some(e)) => format!("E{e}"),
        _ => String::new(),
    };

    let (title, subtitle) = if !series.is_empty() && !badge.is_empty() {
        (format!("{series} · {badge}"), raw_name)
    } else if !series.is_empty() {
        (series, raw_name)
    } else {
        (raw_name, year.clone())
    };

    let item_type = str_field(v, "type_");
    let rating = v
        .get("rating")
        .and_then(Value::as_f64)
        .filter(|r| *r > 0.0)
        .map(|r| format!("{r:.1}"))
        .unwrap_or_default();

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
    let remaining = if runtime > resume && resume > 5.0 {
        let left_min = ((runtime - resume) / 60.0).ceil() as i64;
        if left_min > 0 {
            format!("剩 {left_min} 分钟")
        } else {
            String::new()
        }
    } else {
        String::new()
    };

    let direct_poster = str_field(v, "poster_url");
    let has_primary = v
        .get("has_primary")
        .and_then(Value::as_bool)
        .unwrap_or(true);
    let img_url = if !direct_poster.is_empty() {
        direct_poster
    } else if landscape && item_type != "Episode" {
        images::emby_image_url(server, &id, "Backdrop")
    } else if has_primary && !server.is_empty() && !id.is_empty() {
        images::emby_image_url(server, &id, "Primary")
    } else {
        String::new()
    };

    let dto = MediaCardDto {
        id,
        title,
        subtitle,
        year,
        rating,
        badge,
        remaining,
        progress,
        played,
        unplayed_count,
    };
    (dto, img_url)
}

pub fn json_array_to_media_items(
    v: &Value,
    server: &str,
    landscape: bool,
) -> (Vec<MediaCardDto>, Vec<(usize, String)>) {
    let arr = v
        .as_array()
        .or_else(|| v.get("items").and_then(Value::as_array));
    let Some(list) = arr else {
        return (Vec::new(), Vec::new());
    };
    let mut items = Vec::with_capacity(list.len());
    let mut urls = Vec::with_capacity(list.len());
    for (idx, raw) in list.iter().enumerate() {
        let (dto, url) = media_item_from_json(raw, server, landscape);
        items.push(dto);
        if !url.is_empty() {
            urls.push((idx, url));
        }
    }
    (items, urls)
}

/// 分页拉满某季/某剧的全部剧集(解决超过 40/100 集的长番/长综艺被截断的问题)。
pub fn fetch_all_season_episodes(ctx: &AppCtx, sess: &Session, parent_id: &str) -> Vec<Value> {
    const PAGE_SIZE: usize = 80;
    const MAX_EPS: usize = 2000;
    let mut all: Vec<Value> = Vec::new();
    let mut start: usize = 0;

    while all.len() < MAX_EPS {
        let Ok(v) = ctx.core.emby_season_episodes(sess.to_args_with(json!({
            "parent_id": parent_id,
            "start_index": start,
            "limit": PAGE_SIZE,
        }))) else {
            break;
        };
        let total = v.get("total").and_then(Value::as_u64).unwrap_or(0) as usize;
        let items = v
            .as_array()
            .or_else(|| v.get("items").and_then(Value::as_array));
        let Some(arr) = items else {
            break;
        };
        if arr.is_empty() {
            break;
        }
        let fetched = arr.len();
        all.extend(arr.iter().cloned());
        start += fetched;
        if (total > 0 && all.len() >= total) || fetched < PAGE_SIZE {
            break;
        }
    }
    all
}

pub fn to_slint_model(dtos: Vec<MediaCardDto>) -> ModelRc<MediaItemData> {
    let items: Vec<MediaItemData> = dtos.into_iter().map(MediaCardDto::into_slint).collect();
    ModelRc::from(Rc::new(VecModel::from(items)))
}

/// 在后台线程中按 URL 预查内存已解码缓存并生成零 FBO 抗锯齿圆角海报纹理（支持精确/高档位复用与低档位预览）：
/// 返回 `(可直接首帧渲染的行数据, 仍需入队拉取/升级清晰度的 URL 列表)`。
pub fn split_prefilled_posters(
    items: Vec<MediaCardDto>,
    urls: Vec<(usize, String)>,
    max_height: u32,
) -> (Vec<(MediaCardDto, Option<images::DecodedImage>)>, Vec<(usize, String)>) {
    split_prefilled_cards(items, urls, max_height, false)
}

/// 16:9 横卡（继续观看）后台预查缓存并生成抗锯齿圆角纹理。
pub fn split_prefilled_landscape(
    items: Vec<MediaCardDto>,
    urls: Vec<(usize, String)>,
    max_height: u32,
) -> (Vec<(MediaCardDto, Option<images::DecodedImage>)>, Vec<(usize, String)>) {
    split_prefilled_cards(items, urls, max_height, true)
}

fn split_prefilled_cards(
    items: Vec<MediaCardDto>,
    urls: Vec<(usize, String)>,
    max_height: u32,
    landscape: bool,
) -> (Vec<(MediaCardDto, Option<images::DecodedImage>)>, Vec<(usize, String)>) {
    let url_map: HashMap<usize, String> = urls.into_iter().collect();
    let mut rows = Vec::with_capacity(items.len());
    let mut missing = Vec::new();
    for (idx, dto) in items.into_iter().enumerate() {
        let cached = if let Some(u) = url_map.get(&idx) {
            let round = |dec: images::DecodedImage| {
                if landscape {
                    dec.to_rounded_landscape_card()
                } else {
                    dec.to_rounded_poster_card()
                }
            };
            match images::try_cached_best(u, max_height) {
                Some(images::CachedMatch::Exact(dec)) => Some(round(dec)),
                Some(images::CachedMatch::Preview(dec)) => {
                    // 先用已有小图零闪烁上屏，再后台升级目标分辨率
                    missing.push((idx, u.clone()));
                    Some(round(dec))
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

/// 在 UI 主线程将预填数据直接装配为 `ModelRc<MediaItemData>`（命中缓存的卡片首帧即有图，零闪烁）。
pub fn build_prefilled_model(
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

pub fn patch_model_poster_scoped<F>(
    ui_weak: slint::Weak<MainWindow>,
    scope: images::Scope,
    priority: images::Priority,
    urls: Vec<(usize, String)>,
    core: &CoreClient,
    max_height: u32,
    get_model: F,
) where
    F: Fn(&MainWindow) -> ModelRc<MediaItemData> + Send + Sync + 'static,
{
    patch_model_card_scoped(ui_weak, scope, priority, urls, core, max_height, false, get_model);
}

pub fn patch_model_landscape_scoped<F>(
    ui_weak: slint::Weak<MainWindow>,
    scope: images::Scope,
    priority: images::Priority,
    urls: Vec<(usize, String)>,
    core: &CoreClient,
    max_height: u32,
    get_model: F,
) where
    F: Fn(&MainWindow) -> ModelRc<MediaItemData> + Send + Sync + 'static,
{
    patch_model_card_scoped(ui_weak, scope, priority, urls, core, max_height, true, get_model);
}

fn patch_model_card_scoped<F>(
    ui_weak: slint::Weak<MainWindow>,
    scope: images::Scope,
    priority: images::Priority,
    urls: Vec<(usize, String)>,
    core: &CoreClient,
    max_height: u32,
    landscape: bool,
    get_model: F,
) where
    F: Fn(&MainWindow) -> ModelRc<MediaItemData> + Send + Sync + 'static,
{
    let getter = Arc::new(get_model);
    // 滚动避让 + 每帧限额合批队列：快通道并发命中磁盘缓存时，滚动中暂停写入、静止时每帧最多提交 4 张，
    // 防止滚轮拖动或切页瞬间同帧涌入几十张新纹理打断高刷帧节奏。
    let pending: Arc<std::sync::Mutex<(std::collections::VecDeque<(usize, images::DecodedImage)>, bool)>> =
        Arc::new(std::sync::Mutex::new((std::collections::VecDeque::new(), false)));
    fn flush_card_patch_frame<F>(
        ui_weak: slint::Weak<MainWindow>,
        getter: Arc<F>,
        pending: Arc<std::sync::Mutex<(std::collections::VecDeque<(usize, images::DecodedImage)>, bool)>>,
    ) where
        F: Fn(&MainWindow) -> ModelRc<MediaItemData> + Send + Sync + 'static,
    {
        if images::is_scrolling() {
            let has_more = pending
                .lock()
                .map(|g| !g.0.is_empty())
                .unwrap_or(false);
            if has_more {
                slint::Timer::single_shot(Duration::from_millis(32), move || {
                    flush_card_patch_frame(ui_weak, getter, pending);
                });
            } else if let Ok(mut g) = pending.lock() {
                g.1 = false;
            }
            return;
        }
        const MAX_PER_FRAME: usize = 4;
        let (batch, has_more) = {
            let Ok(mut guard) = pending.lock() else {
                return;
            };
            let mut out = Vec::with_capacity(MAX_PER_FRAME);
            for _ in 0..MAX_PER_FRAME {
                if let Some(v) = guard.0.pop_front() {
                    out.push(v);
                } else {
                    break;
                }
            }
            let more = !guard.0.is_empty();
            if !more {
                guard.1 = false;
            }
            (out, more)
        };
        if !batch.is_empty() {
            if let Some(ui) = ui_weak.upgrade() {
                let model = getter(&ui);
                if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<MediaItemData>>() {
                    for (row_idx, dec) in batch {
                        if let Some(mut row) = vec_model.row_data(row_idx) {
                            row.poster = dec.to_slint();
                            row.has_poster = true;
                            vec_model.set_row_data(row_idx, row);
                        }
                    }
                }
            }
        }
        if has_more {
            slint::Timer::single_shot(Duration::from_millis(16), move || {
                flush_card_patch_frame(ui_weak, getter, pending);
            });
        }
    }

    images::batch_load_for_indices_scoped(
        core,
        scope,
        priority,
        urls,
        max_height,
        move |idx, decoded| {
            let rounded = if landscape {
                decoded.to_rounded_landscape_card()
            } else {
                decoded.to_rounded_poster_card()
            };
            let need_schedule = {
                let Ok(mut guard) = pending.lock() else {
                    return;
                };
                guard.0.push_back((idx, rounded));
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
            let ui_weak = ui_weak.clone();
            let getter = Arc::clone(&getter);
            let pending_flush = Arc::clone(&pending);
            let _ = slint::invoke_from_event_loop(move || {
                flush_card_patch_frame(ui_weak, getter, pending_flush);
            });
        },
    );
}

#[allow(dead_code)]
pub fn patch_model_poster<F>(
    ui_weak: slint::Weak<MainWindow>,
    urls: Vec<(usize, String)>,
    core: &CoreClient,
    max_height: u32,
    get_model: F,
) where
    F: Fn(&MainWindow) -> ModelRc<MediaItemData> + Send + Sync + 'static,
{
    patch_model_poster_scoped(
        ui_weak,
        images::Scope::Global,
        images::Priority::Primary,
        urls,
        core,
        max_height,
        get_model,
    );
}
