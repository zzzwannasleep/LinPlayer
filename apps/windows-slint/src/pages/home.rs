use std::collections::{HashMap, HashSet, VecDeque};
use std::rc::Rc;
use std::sync::{
    Arc, Condvar, Mutex, OnceLock,
    atomic::{AtomicBool, Ordering},
};
use std::time::{Duration, Instant};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Color, Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, CachedMatch, HeroCardFold, Priority, Scope};
use crate::core::{Session, metacache};
use crate::{HeroSlideData, HomeShelfData, LibraryViewData, MediaItemData};

use super::{
    AppCtx, MediaCardDto, build_prefilled_model, json_array_to_media_items, library,
    patch_model_landscape_scoped, patch_model_poster_scoped, split_prefilled_landscape,
    split_prefilled_posters, str_field, to_slint_model,
};

const HOME_RESUME_FRESH: Duration = Duration::from_secs(45);
const HOME_VIEWS_FRESH: Duration = Duration::from_secs(300);
const HOME_SHELF_FRESH: Duration = Duration::from_secs(300);
const HOME_HERO_FRESH: Duration = Duration::from_secs(600);
const HOME_COLLECTIONS_FRESH: Duration = Duration::from_secs(600);
const HERO_AUTO_ADVANCE_INTERVAL: Duration = Duration::from_secs(6);

/// 可随时重置的首页 Banner 自动轮播倒计时器：
/// 每次用户点击左右切换、侧翼或指示点时立即重置完整间隔，彻底杜绝自动轮播与手动切页打架。
struct HeroAutoClock {
    deadline: Mutex<Instant>,
    cvar: Condvar,
}

impl HeroAutoClock {
    fn new(interval: Duration) -> Self {
        Self {
            deadline: Mutex::new(Instant::now() + interval),
            cvar: Condvar::new(),
        }
    }

    fn reset_with(&self, interval: Duration) {
        if let Ok(mut d) = self.deadline.lock() {
            *d = Instant::now() + interval;
            self.cvar.notify_all();
        }
    }

    fn is_due(&self) -> bool {
        self.deadline
            .lock()
            .map(|d| Instant::now() >= *d)
            .unwrap_or(false)
    }

    fn defer_if_due(&self, grace: Duration) {
        if let Ok(mut d) = self.deadline.lock() {
            let now = Instant::now();
            if now >= *d {
                *d = now + grace;
                self.cvar.notify_all();
            }
        }
    }

    fn wait_until_due(&self) {
        let Ok(mut guard) = self.deadline.lock() else {
            return;
        };
        loop {
            let now = Instant::now();
            if now >= *guard {
                return;
            }
            let wait = *guard - now;
            match self.cvar.wait_timeout(guard, wait) {
                Ok((g, _)) => guard = g,
                Err(poisoned) => guard = poisoned.into_inner().0,
            }
        }
    }
}

fn hero_auto_clock() -> &'static HeroAutoClock {
    static CLOCK: OnceLock<HeroAutoClock> = OnceLock::new();
    CLOCK.get_or_init(|| HeroAutoClock::new(HERO_AUTO_ADVANCE_INTERVAL))
}

/// 重置首页 Banner 自动轮播倒计时（任意手动切页或重载 Hero 后重新开始完整 6 秒计时）。
pub fn reset_hero_auto_timer() {
    hero_auto_clock().reset_with(HERO_AUTO_ADVANCE_INTERVAL);
}

/// 启动可重置的首页 Banner 自动轮播线程（每 6 秒切换一次；任意手动切换立即重新计时，UI 线程内二次复核杜绝竞态）。
pub fn start_hero_auto_advance(ctx: AppCtx) {
    reset_hero_auto_timer();
    std::thread::spawn(move || loop {
        let clock = hero_auto_clock();
        clock.wait_until_due();
        let ui_weak = ctx.ui.clone();
        let c2 = ctx.clone();
        let (tx, rx) = std::sync::mpsc::sync_channel::<bool>(1);
        let sent = slint::invoke_from_event_loop(move || {
            let mut advanced = false;
            if hero_auto_clock().is_due() {
                if let Some(ui) = ui_weak.upgrade() {
                    if ui.get_current_route().as_str() == "home"
                        && !ui.get_playing_active()
                        && ui.get_home_hero_count() > 1
                        && !ui.get_home_hero_hovered()
                        && ui.get_home_scroll_y() > -280.0
                    {
                        step_hero(&c2, 1);
                        advanced = true;
                    }
                }
            }
            let _ = tx.send(advanced);
        });
        if sent.is_err() {
            break;
        }
        match rx.recv() {
            Ok(true) => {}
            Ok(false) => {
                clock.defer_if_due(Duration::from_millis(1200));
            }
            Err(_) => break,
        }
    });
}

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
    #[allow(dead_code)]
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
            frosted_bg: Image::default(),
            has_frosted_bg: false,
            frosted_is_dark: true,
            folded: Image::default(),
            has_folded: false,
            folded_left: Image::default(),
            has_folded_left: false,
            folded_right: Image::default(),
            has_folded_right: false,
            ambient_dark: Color::from_rgb_u8(18, 20, 26),
            ambient_light: Color::from_rgb_u8(234, 236, 240),
            has_ambient: false,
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
    for it in ordered.into_iter().take(7) {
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
    let (prefilled, missing_urls) = split_prefilled_landscape(merged_items, merged_urls, 360);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_home_resume(build_prefilled_model(prefilled));
        }
    });
    if !missing_urls.is_empty() {
        patch_model_landscape_scoped(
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
                Some(CachedMatch::Exact(dec)) => (Some(dec.to_rounded_landscape_card()), false),
                Some(CachedMatch::Preview(dec)) => (Some(dec.to_rounded_landscape_card()), true),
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
        let cover_map: Arc<Vec<(usize, Option<usize>)>> = Arc::new(
            cover_targets
                .into_iter()
                .map(|(a, v, _)| (a, v))
                .collect(),
        );
        let pending_views: Arc<Mutex<(Vec<(usize, Option<usize>, images::DecodedImage)>, bool)>> =
            Arc::new(Mutex::new((Vec::new(), false)));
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
                let rounded = decoded.to_rounded_landscape_card();
                let need_schedule = {
                    let Ok(mut g) = pending_views.lock() else {
                        return;
                    };
                    g.0.push((all_idx, vis_idx, rounded));
                    if !g.1 {
                        g.1 = true;
                        true
                    } else {
                        false
                    }
                };
                if !need_schedule {
                    return;
                }
                let ui_w = ui_weak_cov.clone();
                let pv = Arc::clone(&pending_views);
                let _ = slint::invoke_from_event_loop(move || {
                    let batch = {
                        let Ok(mut g) = pv.lock() else {
                            return;
                        };
                        g.1 = false;
                        std::mem::take(&mut g.0)
                    };
                    if batch.is_empty() {
                        return;
                    }
                    let Some(ui) = ui_w.upgrade() else {
                        return;
                    };
                    let all_views = ui.get_library_views();
                    let home_libs = ui.get_home_libraries();
                    let all_vm = all_views.as_any().downcast_ref::<VecModel<LibraryViewData>>();
                    let vis_vm = home_libs.as_any().downcast_ref::<VecModel<LibraryViewData>>();
                    for (all_idx, vis_idx, dec) in batch {
                        let img = dec.to_slint();
                        if let Some(vm) = all_vm {
                            if let Some(mut row) = vm.row_data(all_idx) {
                                row.cover = img.clone();
                                row.has_cover = true;
                                vm.set_row_data(all_idx, row);
                            }
                        }
                        if let Some(vi) = vis_idx {
                            if let Some(vm) = vis_vm {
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
                            schedule_home_glyph_warmup(&ui);
                            return;
                        }
                    }
                }
                vm.push(new_row);
                schedule_home_glyph_warmup(&ui);
            }
        }
    });

    if !missing_urls.is_empty() {
        patch_home_shelf_posters(ctx.ui.clone(), &ctx.core, sid_match, prio, missing_urls);
    }
}

struct ShelfPosterPump {
    queue: Mutex<VecDeque<(String, usize, images::DecodedImage)>>,
    scheduled: AtomicBool,
}

fn shelf_poster_pump() -> &'static ShelfPosterPump {
    static PUMP: OnceLock<ShelfPosterPump> = OnceLock::new();
    PUMP.get_or_init(|| ShelfPosterPump {
        queue: Mutex::new(VecDeque::new()),
        scheduled: AtomicBool::new(false),
    })
}

fn schedule_shelf_poster_flush(ui_weak: slint::Weak<crate::MainWindow>) {
    let pump = shelf_poster_pump();
    if pump
        .scheduled
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        return;
    }
    let _ = slint::invoke_from_event_loop(move || {
        flush_shelf_poster_frame(ui_weak);
    });
}

fn flush_shelf_poster_frame(ui_weak: slint::Weak<crate::MainWindow>) {
    let pump = shelf_poster_pump();
    // 滚动期间暂缓向 GPU 提交大尺寸原图纹理，避免抢占滚屏动画帧；32ms 后复检
    if images::is_scrolling() {
        let has_more = pump.queue.lock().map(|q| !q.is_empty()).unwrap_or(false);
        if has_more {
            let ui_next = ui_weak.clone();
            slint::Timer::single_shot(Duration::from_millis(32), move || {
                flush_shelf_poster_frame(ui_next);
            });
        } else {
            pump.scheduled.store(false, Ordering::Release);
        }
        return;
    }

    // 每帧最多提交 3 张预圆角海报到 VecModel，防止一帧内批量 GPU 上传卡顿主线程
    const MAX_UPLOADS_PER_FRAME: usize = 3;
    let mut batch: Vec<(String, usize, images::DecodedImage)> =
        Vec::with_capacity(MAX_UPLOADS_PER_FRAME);
    let has_more = {
        let Ok(mut q) = pump.queue.lock() else {
            pump.scheduled.store(false, Ordering::Release);
            return;
        };
        for _ in 0..MAX_UPLOADS_PER_FRAME {
            if let Some(item) = q.pop_front() {
                batch.push(item);
            } else {
                break;
            }
        }
        !q.is_empty()
    };

    if !batch.is_empty() {
        if let Some(ui) = ui_weak.upgrade() {
            let shelves_model = ui.get_home_library_shelves();
            let row_count = shelves_model.row_count();
            for (sid_c, idx, dec) in batch {
                for s_idx in 0..row_count {
                    if let Some(shelf) = shelves_model.row_data(s_idx) {
                        if shelf.id.as_str() == sid_c {
                            if let Some(vec_model) = shelf
                                .items
                                .as_any()
                                .downcast_ref::<VecModel<MediaItemData>>()
                            {
                                if let Some(mut row) = vec_model.row_data(idx) {
                                    row.poster = dec.to_slint();
                                    row.has_poster = true;
                                    vec_model.set_row_data(idx, row);
                                }
                            }
                            break;
                        }
                    }
                }
            }
        }
    }

    if has_more {
        let ui_next = ui_weak.clone();
        slint::Timer::single_shot(Duration::from_millis(16), move || {
            flush_shelf_poster_frame(ui_next);
        });
    } else {
        pump.scheduled.store(false, Ordering::Release);
    }
}

/// 分帧限流合批写入首页分库书架封面：滚动中暂停纹理上屏、静止时每帧限额提交，兼顾无损画质与丝滑帧率。
fn patch_home_shelf_posters(
    ui_weak: slint::Weak<crate::MainWindow>,
    core: &crate::core::CoreClient,
    shelf_id: String,
    prio: Priority,
    missing_urls: Vec<(usize, String)>,
) {
    images::batch_load_for_indices_scoped(
        core,
        Scope::Home,
        prio,
        missing_urls,
        330,
        move |item_idx, decoded| {
            let rounded = decoded.to_rounded_poster_card();
            if let Ok(mut q) = shelf_poster_pump().queue.lock() {
                q.push_back((shelf_id.clone(), item_idx, rounded));
            }
            schedule_shelf_poster_flush(ui_weak.clone());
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
    let server_changed = if let Ok(mut g) = ctx.home_loaded_server.write() {
        let changed = !g.is_empty() && *g != scope_id;
        *g = scope_id.clone();
        changed
    } else {
        false
    };
    let home_gen = images::begin_scope(Scope::Home);
    if server_changed {
        if let Ok(mut q) = shelf_poster_pump().queue.lock() {
            q.clear();
        }
        if let Ok(mut g) = ctx.hero_slides.write() {
            g.clear();
        }
    }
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
            if server_changed {
                ui.set_home_hero(HeroSlideData::default());
                ui.set_home_prev_hero(HeroSlideData::default());
                ui.set_home_hero_slides(ModelRc::from(Rc::new(VecModel::<HeroSlideData>::default())));
                ui.set_home_hero_items(ModelRc::from(Rc::new(VecModel::<HeroSlideData>::default())));
                ui.set_home_hero_step(0);
                ui.set_home_hero_count(0);
                ui.set_home_hero_index(0);
                ui.set_home_resume(to_slint_model(Vec::new()));
                ui.set_home_libraries(ModelRc::from(Rc::new(VecModel::<LibraryViewData>::default())));
                ui.set_home_library_shelves(ModelRc::from(Rc::new(VecModel::<HomeShelfData>::default())));
                ui.set_home_latest(to_slint_model(Vec::new()));
                ui.set_home_collections(to_slint_model(Vec::new()));
                ui.set_home_scroll_y(0.0);
            }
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
                    init_hero_carousel(&ctx);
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
                init_hero_carousel(&ctx);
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
                        schedule_home_glyph_warmup(&ui);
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

/// 将原始解码剧照一次性衍生为首页 Banner 全套零 FBO 纹理：
/// - 居中 16:9 抗锯齿圆角卡（960x540）
/// - 纯毛玻璃高斯模糊背景（320x180）及感知明暗标记
/// - 左右 ±62° 透视折翼侧卡
struct PreparedHeroTextures {
    center: images::DecodedImage,
    frosted: images::DecodedImage,
    frosted_is_dark: bool,
    folded_left: images::DecodedImage,
    folded_right: images::DecodedImage,
    ambient_dark: [u8; 3],
    ambient_light: [u8; 3],
}

fn prepare_hero_textures(key: &str, raw: &images::DecodedImage) -> PreparedHeroTextures {
    let center = images::hero_center_cached(key, raw);
    let (frosted, frosted_is_dark) = images::hero_frosted_cached(key, raw);
    let folded_left = images::hero_folded_cached(key, HeroCardFold::LeftSide, raw);
    let folded_right = images::hero_folded_cached(key, HeroCardFold::RightSide, raw);
    let (ambient_dark, ambient_light) = raw.extract_ambient_colors();
    PreparedHeroTextures {
        center,
        frosted,
        frosted_is_dark,
        folded_left,
        folded_right,
        ambient_dark,
        ambient_light,
    }
}

fn apply_prepared_textures(row: &mut HeroSlideData, tex: &PreparedHeroTextures) {
    row.backdrop = tex.center.to_slint();
    row.has_backdrop = true;
    row.frosted_bg = tex.frosted.to_slint();
    row.has_frosted_bg = true;
    row.frosted_is_dark = tex.frosted_is_dark;
    row.folded_left = tex.folded_left.to_slint();
    row.has_folded_left = true;
    row.folded_right = tex.folded_right.to_slint();
    row.has_folded_right = true;
    row.folded = row.folded_left.clone();
    row.has_folded = true;
    row.ambient_dark = Color::from_rgb_u8(
        tex.ambient_dark[0],
        tex.ambient_dark[1],
        tex.ambient_dark[2],
    );
    row.ambient_light = Color::from_rgb_u8(
        tex.ambient_light[0],
        tex.ambient_light[1],
        tex.ambient_light[2],
    );
    row.has_ambient = true;
}

/// 初始化整组 Hero 连续轮播模型（最多 7 项常驻 `home-hero-items`，切换时零模型重建、零纹理重复上传）。
pub fn init_hero_carousel(ctx: &AppCtx) {
    let slides: Vec<HeroSlideDto> = {
        let g = ctx.hero_slides.read().unwrap();
        if g.is_empty() {
            return;
        }
        g.clone()
    };
    let count = slides.len();
    reset_hero_auto_timer();
    if let Ok(mut ix) = ctx.hero_index.write() {
        *ix = 0;
    }

    // 后台线程预查所有已缓存剧照，首帧即呈毛玻璃与 3D 侧翼，零黑闪
    let mut prefilled: Vec<(HeroSlideDto, Option<PreparedHeroTextures>, bool)> =
        Vec::with_capacity(count);
    for s in &slides {
        let cached = images::try_cached_best(&s.backdrop_url, 1280)
            .or_else(|| images::try_cached_best(&s.fallback_url, 800));
        let exact = cached.as_ref().is_some_and(CachedMatch::is_exact);
        let tex = cached
            .map(CachedMatch::into_image)
            .map(|dec| prepare_hero_textures(&s.backdrop_url, &dec));
        prefilled.push((s.clone(), tex, exact));
    }

    let init_rows: Vec<(HeroSlideDto, Option<PreparedHeroTextures>)> = prefilled
        .iter()
        .map(|(s, tex, _)| {
            (
                s.clone(),
                tex.as_ref().map(|t| PreparedHeroTextures {
                    center: t.center.clone(),
                    frosted: t.frosted.clone(),
                    frosted_is_dark: t.frosted_is_dark,
                    folded_left: t.folded_left.clone(),
                    folded_right: t.folded_right.clone(),
                    ambient_dark: t.ambient_dark,
                    ambient_light: t.ambient_light,
                }),
            )
        })
        .collect();

    let ui_weak = ctx.ui.clone();
    let cnt_i32 = count as i32;
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let rows: Vec<HeroSlideData> = init_rows
                .into_iter()
                .map(|(dto, tex)| {
                    let mut row = dto.into_slint();
                    if let Some(t) = tex {
                        apply_prepared_textures(&mut row, &t);
                    }
                    row
                })
                .collect();
            let first = rows.first().cloned().unwrap_or_default();
            ui.set_home_hero_items(ModelRc::from(Rc::new(VecModel::from(rows))));
            ui.set_home_prev_hero(first.clone());
            ui.set_home_hero(first);
            ui.set_home_hero_step(0);
            ui.set_home_hero_index(0);
            ui.set_home_hero_count(cnt_i32);
        }
    });

    // 按视觉重心顺序（中央 0 → 近邻 +1/-1 → 外翼 +2/-2 → 其余）并发异步补全高清剧照与毛玻璃/折翼纹理
    let mut load_order: Vec<usize> = Vec::with_capacity(count);
    load_order.push(0);
    for dist in 1..count {
        let right = dist % count;
        if !load_order.contains(&right) {
            load_order.push(right);
        }
        let left = (count - (dist % count)) % count;
        if !load_order.contains(&left) {
            load_order.push(left);
        }
    }

    for slide_idx in load_order {
        let (s, _, exact) = &prefilled[slide_idx];
        if *exact {
            continue;
        }
        let ui_w = ctx.ui.clone();
        let want_id = s.id.clone();
        let tex_key = s.backdrop_url.clone();
        let bg_url = s.backdrop_url.clone();
        let fb_url = s.fallback_url.clone();
        let prio = if slide_idx == 0 {
            Priority::Hero
        } else {
            Priority::Primary
        };
        images::load_with_fallback(
            &ctx.core,
            Scope::Home,
            prio,
            bg_url,
            1280,
            fb_url,
            800,
            move |decoded| {
                let prepared = prepare_hero_textures(&tex_key, &decoded);
                let _ = slint::invoke_from_event_loop(move || {
                    let Some(ui) = ui_w.upgrade() else {
                        return;
                    };
                    if let Some(vm) = ui
                        .get_home_hero_items()
                        .as_any()
                        .downcast_ref::<VecModel<HeroSlideData>>()
                    {
                        if let Some(mut row) = vm.row_data(slide_idx) {
                            if row.id.as_str() == want_id {
                                apply_prepared_textures(&mut row, &prepared);
                                vm.set_row_data(slide_idx, row.clone());
                                if ui.get_home_hero().id.as_str() == want_id {
                                    ui.set_home_hero(row.clone());
                                }
                                if ui.get_home_prev_hero().id.as_str() == want_id
                                    && !ui.get_home_prev_hero().has_frosted_bg
                                {
                                    ui.set_home_prev_hero(row);
                                }
                            }
                        }
                    }
                });
            },
        );
    }
}

/// 连续方向步进切换首页 Banner（delta < 0 向左切上一张，delta > 0 向右切下一张）：
/// 零 VecModel 重建、零纹理重复解码，直接平滑推进 `home-hero-step` 驱动 5 槽位 3D 弧形滑移与毛玻璃柔溶。
pub fn step_hero(ctx: &AppCtx, delta: isize) {
    if delta == 0 {
        return;
    }
    reset_hero_auto_timer();
    let count = ctx.hero_slides.read().map(|g| g.len()).unwrap_or(0);
    if count <= 1 {
        return;
    }
    let next_idx = {
        let mut cur = ctx.hero_index.write().unwrap();
        let next = ((*cur as isize + delta).rem_euclid(count as isize)) as usize;
        *cur = next;
        next
    };

    let ui_weak = ctx.ui.clone();
    let delta_i32 = delta as i32;
    let dir_i32 = if delta < 0 { -1 } else { 1 };
    let next_i32 = next_idx as i32;
    let _ = slint::invoke_from_event_loop(move || {
        let Some(ui) = ui_weak.upgrade() else {
            return;
        };
        let items = ui.get_home_hero_items();
        let Some(next_row) = items.row_data(next_idx) else {
            return;
        };
        let old_hero = ui.get_home_hero();
        ui.set_home_prev_hero(old_hero);
        ui.set_home_hero(next_row);
        ui.set_home_hero_dir(dir_i32);
        ui.set_home_hero_index(next_i32);
        ui.set_home_hero_step(ui.get_home_hero_step().saturating_add(delta_i32));
        ui.set_home_hero_flip(!ui.get_home_hero_flip());
    });
}

struct GlyphWarmupPump {
    queue: Mutex<VecDeque<String>>,
    seen: Mutex<HashSet<char>>,
    scheduled: AtomicBool,
}

fn glyph_warmup_pump() -> &'static GlyphWarmupPump {
    static PUMP: OnceLock<GlyphWarmupPump> = OnceLock::new();
    PUMP.get_or_init(|| GlyphWarmupPump {
        queue: Mutex::new(VecDeque::new()),
        seen: Mutex::new(HashSet::new()),
        scheduled: AtomicBool::new(false),
    })
}

/// 在 UI 空闲帧中分批预热首页所有书架、片名与副标题的去重字符进入 FemtoVG 全局字形图集：
/// 每帧仅光栅化 ~24 个新字（< 1.5ms，滚动时自动让路），彻底消除用户初次下拉整页时的中文字形光栅化大卡顿。
pub fn schedule_home_glyph_warmup(ui: &crate::MainWindow) {
    use slint::ComponentHandle;

    let mut fresh: Vec<char> = Vec::new();
    let collect_str = |s: &str, seen: &mut HashSet<char>, out: &mut Vec<char>| {
        for ch in s.chars() {
            if !ch.is_control() && !ch.is_whitespace() && seen.insert(ch) {
                out.push(ch);
            }
        }
    };

    if let Ok(mut seen) = glyph_warmup_pump().seen.lock() {
        let shelves = ui.get_home_library_shelves();
        for s_idx in 0..shelves.row_count() {
            if let Some(shelf) = shelves.row_data(s_idx) {
                collect_str(shelf.title.as_str(), &mut seen, &mut fresh);
                for i in 0..shelf.items.row_count() {
                    if let Some(it) = shelf.items.row_data(i) {
                        collect_str(it.title.as_str(), &mut seen, &mut fresh);
                        collect_str(it.subtitle.as_str(), &mut seen, &mut fresh);
                    }
                }
            }
        }
        let resume = ui.get_home_resume();
        for i in 0..resume.row_count() {
            if let Some(it) = resume.row_data(i) {
                collect_str(it.title.as_str(), &mut seen, &mut fresh);
                collect_str(it.subtitle.as_str(), &mut seen, &mut fresh);
            }
        }
        let libs = ui.get_home_libraries();
        for i in 0..libs.row_count() {
            if let Some(v) = libs.row_data(i) {
                collect_str(v.name.as_str(), &mut seen, &mut fresh);
            }
        }
    }

    if fresh.is_empty() {
        return;
    }

    if let Ok(mut q) = glyph_warmup_pump().queue.lock() {
        for chunk in fresh.chunks(24) {
            let s: String = chunk.iter().collect();
            q.push_back(s);
        }
    }

    let pump = glyph_warmup_pump();
    if pump
        .scheduled
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        return;
    }
    let ui_weak = ui.as_weak();
    slint::Timer::single_shot(Duration::from_millis(16), move || {
        pump_home_glyph_warmup_frame(ui_weak);
    });
}

fn pump_home_glyph_warmup_frame(ui_weak: slint::Weak<crate::MainWindow>) {
    let pump = glyph_warmup_pump();
    if images::is_scrolling() {
        let has_more = pump.queue.lock().map(|q| !q.is_empty()).unwrap_or(false);
        if has_more {
            slint::Timer::single_shot(Duration::from_millis(48), move || {
                pump_home_glyph_warmup_frame(ui_weak);
            });
        } else {
            pump.scheduled.store(false, Ordering::Release);
        }
        return;
    }

    let next_chunk = pump.queue.lock().ok().and_then(|mut q| q.pop_front());
    let Some(ui) = ui_weak.upgrade() else {
        pump.scheduled.store(false, Ordering::Release);
        return;
    };
    if let Some(chunk) = next_chunk {
        ui.set_home_warmup_text(chunk.into());
        slint::Timer::single_shot(Duration::from_millis(16), move || {
            pump_home_glyph_warmup_frame(ui_weak);
        });
    } else {
        ui.set_home_warmup_text("".into());
        pump.scheduled.store(false, Ordering::Release);
    }
}

pub fn select_side_hero(ctx: &AppCtx, slot_or_delta: i32) {
    let count = ctx.hero_slides.read().map(|g| g.len()).unwrap_or(0);
    if count <= 1 {
        return;
    }
    // 约定：点击 5 槽位左右侧翼直接传入相对偏移（-2, -1, 1, 2）；
    // 点击底部指示点传入 100 + target_idx，自动按最短环绕弧线步进。
    if slot_or_delta >= 100 {
        let target = ((slot_or_delta - 100) as usize) % count;
        let cur = *ctx.hero_index.read().unwrap();
        if target == cur {
            return;
        }
        let fwd = (target + count - cur) % count;
        let bwd = (cur + count - target) % count;
        let delta = if fwd <= bwd {
            fwd as isize
        } else {
            -(bwd as isize)
        };
        step_hero(ctx, delta);
    } else if slot_or_delta != 0 {
        step_hero(ctx, slot_or_delta as isize);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hero_auto_clock_resets_deadline_on_manual_switch() {
        let clock = HeroAutoClock::new(Duration::from_millis(40));
        assert!(!clock.is_due(), "fresh clock should not be due immediately");
        std::thread::sleep(Duration::from_millis(25));
        // 模拟中途点击左右切换：重新计时 120ms，原 40ms 时刻不应触发自动切页
        clock.reset_with(Duration::from_millis(120));
        std::thread::sleep(Duration::from_millis(30));
        assert!(
            !clock.is_due(),
            "manual switch reset must push back auto-advance deadline"
        );
        clock.wait_until_due();
        assert!(clock.is_due(), "clock should become due after full reset interval");
        clock.defer_if_due(Duration::from_millis(80));
        assert!(!clock.is_due(), "defer_if_due should grant grace period while paused");
    }
}
