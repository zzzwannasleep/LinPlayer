use std::collections::HashMap;
use std::path::Path;
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use linplayer_core::LinPlayerCommands;
use raw_window_handle::{HasWindowHandle, RawWindowHandle};
use serde_json::{Value, json};
use slint::{
    Color, ComponentHandle, Image, Model, ModelRc, PhysicalPosition, PhysicalSize, SharedString,
    VecModel,
};
use windows::Win32::Foundation::{HWND, POINT, RECT};
use windows::Win32::UI::WindowsAndMessaging::{
    GetClientRect, GetCursorPos, GetWindowRect, IsIconic, SW_HIDE, SW_SHOWNOACTIVATE,
    SWP_NOACTIVATE, SWP_NOZORDER, SetWindowPos, ShowWindow,
};

use crate::core::images;
use crate::player::{DanmakuLayout, VideoSurfaceHost};
use crate::{
    ChapterMarkData, DanmakuEpisodeHit, DanmakuLineData, DanmakuSearchHit, EpisodeItemData,
    InterpLevelData, PlayerHostWindow, PlayerOverlayWindow, ServerLineItem, ShaderLevelData,
    StreamChoiceData,
    TrackItemData, win_chrome,
};

use super::{AppCtx, str_field};
#[path = "player_online.rs"]
mod player_online;

const CLOCK_DEADBAND_SECS: f64 = 0.030;
const CLOCK_HARD_SNAP_SECS: f64 = 1.0;
const CLOCK_MAX_EXTRAPOLATE_SECS: f64 = 0.6;
const CLOCK_PLL_TAU_SECS: f64 = 0.25;

struct PlaybackClock {
    base_pos: f64,
    duration: f64,
    paused: bool,
    buffering: bool,
    muted: bool,
    speed: f64,
    pre_boost_speed: Option<f64>,
    drift_error: f64,
    audio_delay: f64,
    sub_delay: f64,
    updated_at: Instant,
    last_status_at: Instant,
    viewport_w: f64,
    viewport_h: f64,
    scale_factor: f64,
    danmaku_area: f64,
    parent_hwnd: isize,
    in_top_zone: bool,
    in_bottom_zone: bool,
    last_top_hover: Option<Instant>,
    last_bottom_hover: Option<Instant>,
    bottom_peek_until: Option<Instant>,
    seek_dragging: bool,
    drawer_open: bool,
    intro_range: Option<(f64, f64)>,
    outro_range: Option<(f64, f64)>,
    skip_auto: bool,
    skip_source: String,
    skip_has_manual: bool,
    intro_auto_skipped: bool,
    outro_auto_skipped: bool,
    chapters_loaded_dur: f64,
    chapters: Vec<(f64, String)>,
    skip_editing_open: bool,
    resume_prompt_until: Option<Instant>,
    eof_handled: bool,
}

impl PlaybackClock {
    fn effective_now(&self, now: Instant) -> Instant {
        let cap = self.last_status_at + Duration::from_secs_f64(CLOCK_MAX_EXTRAPOLATE_SECS);
        if now > cap { cap } else { now }
    }

    /// 将 `(eff - updated_at) * speed` 与本帧应吸收的软锁相环漂移误差折算回 `base_pos`。
    /// 暂停或缓冲中立即冻结；若长时间未收到 `player.status` 则受 `CLOCK_MAX_EXTRAPOLATE_SECS` 外推上限保护。
    fn commit_at(&mut self, now: Instant) -> f64 {
        let eff = self.effective_now(now);
        if !self.paused && !self.buffering {
            let dt = eff.saturating_duration_since(self.updated_at).as_secs_f64();
            let mut pos = self.base_pos + dt * self.speed;
            if self.drift_error.abs() > 1e-4 && dt > 0.0 {
                let alpha = (1.0 - (-dt / CLOCK_PLL_TAU_SECS).exp()).clamp(0.0, 1.0);
                let step = self.drift_error * alpha;
                // 小幅负漂移仅减速平滑收敛，不让弹幕肉眼倒退抽搐
                let clamped_step = if step < 0.0 && self.drift_error > -0.5 {
                    step.max(-(dt * self.speed * 0.8))
                } else {
                    step
                };
                pos += clamped_step;
                self.drift_error -= clamped_step;
            } else if self.drift_error.abs() <= 1e-4 {
                self.drift_error = 0.0;
            }
            self.base_pos = if self.duration > 0.0 {
                pos.clamp(0.0, self.duration)
            } else {
                pos.max(0.0)
            };
        }
        self.updated_at = eff;
        self.base_pos
    }

    /// 4Hz `player.status` 软锁相环同步：
    /// - 暂停/缓冲：立即冻结；
    /// - `|drift| > 1.0s`：硬对齐（Seek / 跳变）；
    /// - `|drift| <= 30ms`：死区保持连续不硬覆写；
    /// - 其余：记入 `drift_error` 由每帧指数平滑吸收，彻底消除 250ms 周期微跳。
    fn sync_from_status(&mut self, status_pos: f64, paused: bool, buffering: bool, now: Instant) {
        let predicted = self.commit_at(now);
        self.paused = paused;
        self.buffering = buffering;
        self.updated_at = now;
        self.last_status_at = now;

        let drift = status_pos - predicted;
        if paused || buffering {
            if drift.abs() > CLOCK_DEADBAND_SECS {
                self.base_pos = status_pos.max(0.0);
            }
            self.drift_error = 0.0;
            return;
        }

        if drift.abs() > CLOCK_HARD_SNAP_SECS {
            self.base_pos = status_pos.max(0.0);
            self.drift_error = 0.0;
        } else if drift.abs() <= CLOCK_DEADBAND_SECS {
            self.drift_error = 0.0;
        } else {
            self.drift_error = drift;
        }
    }

    fn toggle_pause(&mut self, now: Instant) -> (bool, f64, f64) {
        self.commit_at(now);
        self.paused = !self.paused;
        self.drift_error = 0.0;
        self.updated_at = now;
        self.last_status_at = now;
        (self.paused, self.base_pos, self.speed)
    }

    fn set_speed(&mut self, next_speed: f64, now: Instant) -> (f64, bool) {
        self.commit_at(now);
        self.speed = next_speed;
        self.updated_at = now;
        self.last_status_at = now;
        (self.base_pos, self.paused)
    }

    fn set_temp_boost(&mut self, active: bool, now: Instant) -> Option<f64> {
        self.commit_at(now);
        let next = if active {
            if self.pre_boost_speed.is_none() {
                self.pre_boost_speed = Some(self.speed);
            }
            let base = self.pre_boost_speed.unwrap_or(self.speed);
            let boosted = compute_temp_boost_speed(base);
            self.speed = boosted;
            boosted
        } else if let Some(orig) = self.pre_boost_speed.take() {
            self.speed = orig;
            orig
        } else {
            return None;
        };
        self.updated_at = now;
        self.last_status_at = now;
        Some(next)
    }

    fn seek_to(&mut self, target: f64, now: Instant) -> f64 {
        let clamped = if self.duration > 0.0 {
            target.clamp(0.0, self.duration)
        } else {
            target.max(0.0)
        };
        self.base_pos = clamped;
        self.drift_error = 0.0;
        self.updated_at = now;
        self.last_status_at = now;
        clamped
    }
}

#[derive(Clone, Default)]
struct ActivePlayItem {
    item_id: String,
    server: String,
    series_id: String,
    season_id: String,
    local_path: String,
    sibling_ids: Vec<String>,
}

impl ActivePlayItem {
    fn season_scope(&self) -> Option<String> {
        if self.server.is_empty() {
            return None;
        }
        if !self.season_id.is_empty() {
            Some(format!("{}|season:{}", self.server, self.season_id))
        } else if !self.series_id.is_empty() {
            Some(format!("{}|series:{}", self.server, self.series_id))
        } else {
            None
        }
    }
}

#[derive(Clone, Debug)]
struct TrackRecord {
    id: String,
    kind: String,
    title: String,
    lang: String,
}

#[derive(Clone, Debug)]
struct TrackSig {
    lang: String,
    title: String,
    disabled: bool,
}

#[derive(Clone, Default, Debug)]
struct SeasonTrackPref {
    audio: Option<TrackSig>,
    sub: Option<TrackSig>,
    secondary_sub: Option<TrackSig>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PlayTarget {
    Default,
    Internal,
    External,
}

#[derive(Clone, serde::Serialize, serde::Deserialize)]
pub struct PlayerLaunchSpec {
    pub mode: String, // "item" | "downloaded" | "local_file"
    pub item_id: String,
    pub resume_override: f64,
    pub download_id: String,
    pub local_path: String,
    pub session: Option<crate::core::Session>,
    pub selected_media_source_id: String,
    pub selected_tracks_for_item: String,
    pub selected_audio_index: Option<String>,
    pub selected_sub_index: Option<String>,
    pub detail_season_episodes: Vec<super::detail::DetailEpisodeMeta>,
}

impl PlayerLaunchSpec {
    fn from_ctx(ctx: &AppCtx, mode: &str) -> Self {
        Self {
            mode: mode.to_string(),
            item_id: String::new(),
            resume_override: 0.0,
            download_id: String::new(),
            local_path: String::new(),
            session: ctx.current_session(),
            selected_media_source_id: ctx
                .selected_media_source_id
                .read()
                .map(|s| s.clone())
                .unwrap_or_default(),
            selected_tracks_for_item: ctx
                .selected_tracks_for_item
                .read()
                .map(|s| s.clone())
                .unwrap_or_default(),
            selected_audio_index: ctx
                .selected_audio_index
                .read()
                .ok()
                .and_then(|g| g.clone()),
            selected_sub_index: ctx
                .selected_sub_index
                .read()
                .ok()
                .and_then(|g| g.clone()),
            detail_season_episodes: ctx
                .detail_season_episodes
                .read()
                .map(|v| v.clone())
                .unwrap_or_default(),
        }
    }
}

fn spawn_player_window(ctx: &AppCtx, spec: &PlayerLaunchSpec) -> anyhow::Result<()> {
    let exe = std::env::current_exe()?;
    let cache_dir = ctx.data_dir.join("cache");
    std::fs::create_dir_all(&cache_dir)?;
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let spec_path = cache_dir.join(format!("launch_{}_{}.json", std::process::id(), nanos));
    let raw = serde_json::to_vec(spec)?;
    std::fs::write(&spec_path, raw)?;
    std::process::Command::new(exe)
        .arg("--player-window")
        .arg(&spec_path)
        .spawn()?;
    Ok(())
}

pub struct PlayerController {
    host: Mutex<VideoSurfaceHost>,
    host_ui: Option<slint::Weak<PlayerHostWindow>>,
    overlay: slint::Weak<PlayerOverlayWindow>,
    danmaku: Arc<RwLock<DanmakuLayout>>,
    danmaku_rev: Arc<AtomicU64>,
    playing: Arc<Mutex<bool>>,
    danmaku_on: Arc<Mutex<bool>>,
    clock: Arc<Mutex<PlaybackClock>>,
    active_item: Arc<RwLock<ActivePlayItem>>,
    online: RwLock<Arc<player_online::Library>>,
    playback_gate: player_online::PlaybackGate,
    last_tracks: Arc<RwLock<Vec<TrackRecord>>>,
    season_tracks: Arc<RwLock<HashMap<String, SeasonTrackPref>>>,
    overlay_drop_installed: Mutex<bool>,
    /// 播放期真实元信息回填（每部影片加载后仅异步上报一次，绝不阻塞播放）
    media_info_reported: Arc<AtomicBool>,
    /// 退出软件前先在 UI 线程瞬时隐藏所有窗口并暂存待上报位置，由事件循环结束后的 stop_for_exit 同步落盘
    pending_exit_stop_pos: Mutex<Option<f64>>,
}

impl PlayerController {
    pub fn new(ctx: &AppCtx, overlay: &PlayerOverlayWindow) -> Arc<Self> {
        Self::new_inner(ctx, None, overlay)
    }

    pub fn new_standalone(
        ctx: &AppCtx,
        host_ui: &PlayerHostWindow,
        overlay: &PlayerOverlayWindow,
    ) -> Arc<Self> {
        Self::new_inner(ctx, Some(host_ui.as_weak()), overlay)
    }

    fn is_standalone(&self) -> bool {
        self.host_ui.is_some()
    }

    fn with_host_window<R>(
        &self,
        ctx: &AppCtx,
        f: impl FnOnce(&slint::Window) -> R,
    ) -> Option<R> {
        if let Some(ref hw) = self.host_ui {
            hw.upgrade().map(|w| f(w.window()))
        } else {
            ctx.ui.upgrade().map(|u| f(u.window()))
        }
    }

    fn new_inner(
        ctx: &AppCtx,
        host_ui: Option<slint::Weak<PlayerHostWindow>>,
        overlay: &PlayerOverlayWindow,
    ) -> Arc<Self> {
        let init_now = Instant::now();
        let ctrl = Arc::new(Self {
            host: Mutex::new(VideoSurfaceHost::new()),
            host_ui,
            overlay: overlay.as_weak(),
            danmaku: Arc::new(RwLock::new(DanmakuLayout::default())),
            danmaku_rev: Arc::new(AtomicU64::new(0)),
            playing: Arc::new(Mutex::new(false)),
            danmaku_on: Arc::new(Mutex::new(true)),
            clock: Arc::new(Mutex::new(PlaybackClock {
                base_pos: 0.0,
                duration: 0.0,
                paused: false,
                buffering: false,
                muted: false,
                speed: 1.0,
                pre_boost_speed: None,
                drift_error: 0.0,
                audio_delay: 0.0,
                sub_delay: 0.0,
                updated_at: init_now,
                last_status_at: init_now,
                viewport_w: 1280.0,
                viewport_h: 720.0,
                scale_factor: 1.0,
                danmaku_area: 0.5,
                parent_hwnd: 0,
                in_top_zone: false,
                in_bottom_zone: false,
                last_top_hover: None,
                last_bottom_hover: None,
                bottom_peek_until: None,
                seek_dragging: false,
                drawer_open: false,
                intro_range: None,
                outro_range: None,
                skip_auto: false,
                skip_source: String::new(),
                skip_has_manual: false,
                intro_auto_skipped: false,
                outro_auto_skipped: false,
                chapters_loaded_dur: 0.0,
                chapters: Vec::new(),
                skip_editing_open: false,
                resume_prompt_until: None,
                eof_handled: false,
            })),
            online: Default::default(),
            playback_gate: Default::default(),
            active_item: Arc::new(RwLock::new(ActivePlayItem::default())),
            last_tracks: Arc::new(RwLock::new(Vec::new())),
            season_tracks: Arc::new(RwLock::new(HashMap::new())),
            overlay_drop_installed: Mutex::new(false),
            media_info_reported: Arc::new(AtomicBool::new(false)),
            pending_exit_stop_pos: Mutex::new(None),
        });

        // 播放 / 暂停
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_toggle_pause(move || {
                let (next_paused, cur_pos, cur_speed) = {
                    let mut c = ctrl_c.clock.lock().unwrap_or_else(|e| e.into_inner());
                    c.toggle_pause(Instant::now())
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_paused(next_paused);
                }
                win_chrome::set_keep_awake(win_chrome::should_keep_awake(true, next_paused));
                super::uhd::on_host_control(&ctx, cur_pos, next_paused, cur_speed);
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_pause(json!({ "paused": next_paused }));
                });
            });
        }

        // 进度跳转(含 duration==0 防护, UI_PC.md §8.4)
        {
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_format_seek_preview(move |secs| {
                let target = (secs as f64).max(0.0);
                let time_str = fmt_time(target);
                let chapter_title = {
                    let ck = ctrl_c.clock.lock().unwrap();
                    ck.chapters
                        .iter()
                        .rev()
                        .find(|(s, _)| *s <= target + 0.5)
                        .map(|(_, title)| title.clone())
                        .filter(|t| !t.is_empty())
                };
                match chapter_title {
                    Some(title) => SharedString::from(format!("{time_str} · {title}")),
                    None => SharedString::from(time_str),
                }
            });
        }

        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_seek(move |sec| {
                let (clamped_pos, cur_paused, cur_speed) = {
                    let mut ck = ctrl_c.clock.lock().unwrap_or_else(|e| e.into_inner());
                    if ck.duration <= 0.0 {
                        return;
                    }
                    let pos = ck.seek_to(sec as f64, Instant::now());
                    (pos, ck.paused, ck.speed)
                };
                super::uhd::on_host_control(&ctx, clamped_pos, cur_paused, cur_speed);
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_seek(json!({ "pos": sec }));
                });
            });
        }

        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_seek_relative(move |delta| {
                let (target, cur_paused, cur_speed) = {
                    let mut ck = ctrl_c.clock.lock().unwrap_or_else(|e| e.into_inner());
                    if ck.duration <= 0.0 {
                        return;
                    }
                    let now = Instant::now();
                    let now_pos = ck.commit_at(now);
                    let next = ck.seek_to(now_pos + delta as f64, now);
                    ck.bottom_peek_until = Some(now + Duration::from_millis(1200));
                    (next, ck.paused, ck.speed)
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_position_secs(target as f32);
                    ov.set_bottom_bar_visible(true);
                }
                super::uhd::on_host_control(&ctx, target, cur_paused, cur_speed);
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_seek(json!({ "pos": target }));
                });
            });
        }

        // 音量 & 静音
        let vol_osd_seq = Arc::new(AtomicU64::new(0));
        let trigger_vol_osd = {
            let ctrl_c = Arc::clone(&ctrl);
            let seq_c = Arc::clone(&vol_osd_seq);
            move || {
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_volume_osd_visible(true);
                }
                let seq = seq_c.fetch_add(1, Ordering::SeqCst) + 1;
                let ov_weak = ctrl_c.overlay.clone();
                let seq_bg = Arc::clone(&seq_c);
                slint::Timer::single_shot(Duration::from_millis(1100), move || {
                    if seq_bg.load(Ordering::SeqCst) == seq {
                        if let Some(ov) = ov_weak.upgrade() {
                            ov.set_volume_osd_visible(false);
                        }
                    }
                });
            }
        };
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            let trigger = trigger_vol_osd.clone();
            overlay.on_set_volume(move |vol| {
                let clamped = vol.clamp(0.0, 130.0);
                let unmute = {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    if clamped > 0.0 && ck.muted {
                        ck.muted = false;
                        true
                    } else {
                        false
                    }
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_volume(clamped);
                    if unmute {
                        ov.set_muted(false);
                    }
                }
                trigger();
                let c = ctx.clone();
                std::thread::spawn(move || {
                    if unmute {
                        let _ = c.core.player_set_mute(json!({ "mute": false }));
                    }
                    let _ = c.core.player_set_volume(json!({ "volume": clamped }));
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            let trigger = trigger_vol_osd.clone();
            overlay.on_toggle_mute(move || {
                let next_muted = {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    ck.muted = !ck.muted;
                    ck.muted
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_muted(next_muted);
                }
                trigger();
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_mute(json!({ "mute": next_muted }));
                });
            });
        }

        // 倍速调节 & 鼠标右键长按临时 2.0x 快进(UI_PC.md §5.1 & §8.2)
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_speed(move |spd| {
                let clamped = (spd as f64).clamp(0.25, 4.0);
                let (cur_pos, cur_paused) = {
                    let mut ck = ctrl_c.clock.lock().unwrap_or_else(|e| e.into_inner());
                    ck.set_speed(clamped, Instant::now())
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_speed(clamped as f32);
                }
                super::uhd::on_host_control(&ctx, cur_pos, cur_paused, clamped);
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_speed(json!({ "speed": clamped }));
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_temp_boost(move |active| {
                let next_speed = {
                    let mut ck = ctrl_c.clock.lock().unwrap_or_else(|e| e.into_inner());
                    let Some(spd) = ck.set_temp_boost(active, Instant::now()) else {
                        return;
                    };
                    spd
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_boost_active(active);
                    ov.set_boost_speed_text(format!("{next_speed:.1}x").into());
                    ov.set_speed(next_speed as f32);
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_speed(json!({ "speed": next_speed }));
                });
            });
        }

        // 上一集 / 下一集 / 选集切换
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_step_episode(move |delta| {
                let target_id = {
                    let act = ctrl_c.active_item.read().unwrap();
                    if let Some(pos) = act.sibling_ids.iter().position(|id| id == &act.item_id) {
                        let next = pos as isize + delta as isize;
                        if next >= 0 && (next as usize) < act.sibling_ids.len() {
                            Some(act.sibling_ids[next as usize].clone())
                        } else {
                            None
                        }
                    } else {
                        None
                    }
                };
                if let Some(tid) = target_id {
                    ctrl_c.play_item(&ctx, tid);
                } else {
                    ctx.toast(if delta > 0 { "已经是最后一集了" } else { "已经是第一集了" }, false);
                }
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_play_episode_id(move |id| {
                ctrl_c.play_item(&ctx, id.into());
            });
        }

        // 切音轨 / 主字幕 / 副字幕 / 外挂字幕 / 延迟调节（同步写入按季轨道记忆）
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_select_track(move |kind, id| {
                let k = kind.to_string();
                let tid = id.to_string();
                ctrl_c.remember_manual_track(&k, &tid);
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let _ = c.core.player_set_track(json!({ "kind": k, "id": tid }));
                    ctrl_bg.refresh_tracks(&c);
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ov_weak = ctrl.overlay.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_select_secondary_sub(move |id| {
                let sid = id.to_string();
                ctrl_c.remember_manual_track("secondary_sub", &sid);
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_active_secondary_sub(sid.clone().into());
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_secondary_sub(json!({ "id": sid }));
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_restart_from_beginning(move || {
                {
                    let mut ck = ctrl_c.clock.lock().unwrap_or_else(|e| e.into_inner());
                    ck.seek_to(0.0, Instant::now());
                    ck.resume_prompt_until = None;
                }
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_resume_prompt_text("".into());
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_seek(json!({ "pos": 0.0 }));
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_add_external_sub(move || {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let Some(path) = win_chrome::pick_file(
                        "加载本地外挂字幕",
                        "字幕文件",
                        "*.srt;*.ass;*.ssa;*.vtt;*.sub;*.sup",
                    ) else {
                        return;
                    };
                    match c.core.player_add_subtitle(json!({ "url": path })) {
                        Ok(_) => {
                            c.toast("已挂载外挂字幕", false);
                            ctrl_bg.refresh_tracks(&c);
                        }
                        Err(e) => c.toast(e.advice(), true),
                    }
                });
            });
        }
        ctrl.bind_online(ctx, overlay);
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_start_ai_translate(move || {
                let media_title = ctrl_c
                    .overlay
                    .upgrade()
                    .map(|ov| ov.get_media_title().to_string())
                    .unwrap_or_default();
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    match c.core.player_translate_subtitle(json!({
                        "media_title": media_title,
                    })) {
                        Ok(st) => {
                            ctrl_bg.apply_ai_translate_status(&st);
                        }
                        Err(e) => {
                            let msg = e.advice();
                            ctrl_bg.apply_ai_translate_status(&json!({
                                "state": "error",
                                "message": msg,
                            }));
                            c.toast(msg, true);
                        }
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_cancel_ai_translate(move || {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    if let Ok(st) = c.core.player_cancel_translate(json!({})) {
                        ctrl_bg.apply_ai_translate_status(&st);
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_start_asr_translate(move |model, backend, lang| {
                let media_title = ctrl_c
                    .overlay
                    .upgrade()
                    .map(|ov| ov.get_media_title().to_string())
                    .unwrap_or_default();
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                let m = model.to_string();
                let b = backend.to_string();
                let l = lang.to_string();
                std::thread::spawn(move || {
                    match c.core.player_asr_translate(json!({
                        "model": m,
                        "backend": b,
                        "language": l,
                        "media_title": media_title,
                    })) {
                        Ok(st) => ctrl_bg.apply_asr_status(&st),
                        Err(e) => {
                            let msg = e.advice();
                            ctrl_bg.apply_asr_status(&json!({
                                "state": "error",
                                "message": msg,
                            }));
                            c.toast(msg, true);
                        }
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_cancel_asr_translate(move || {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    if let Ok(st) = c.core.player_cancel_asr_translate(json!({})) {
                        ctrl_bg.apply_asr_status(&st);
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_restyle_ai_sub(move |style_preset, layout_order, force_style| {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                let lo = layout_order.to_string();
                std::thread::spawn(move || {
                    match c.core.player_restyle_translated_sub(json!({
                        "style_preset": style_preset,
                        "layout_order": lo,
                        "force_style": force_style,
                    })) {
                        Ok(st) => {
                            ctrl_bg.apply_ai_translate_status(&st);
                        }
                        Err(e) => c.toast(e.advice(), true),
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            overlay.on_export_ai_sub(move |fmt| {
                let c = ctx.clone();
                let format = fmt.to_string();
                std::thread::spawn(move || {
                    let st = c.core.player_translate_status(json!({})).unwrap_or(Value::Null);
                    let mut def_name = str_field(&st, "suggested_name");
                    if def_name.is_empty() {
                        def_name = "subtitle.chs.ass".to_string();
                    }
                    if format == "srt" && def_name.to_lowercase().ends_with(".ass") {
                        def_name.truncate(def_name.len() - 4);
                        def_name.push_str(".srt");
                    }
                    let (filter_name, filter_spec) = if format == "srt" {
                        ("SRT 字幕文件", "*.srt")
                    } else {
                        ("ASS 字幕文件", "*.ass")
                    };
                    let Some(path) =
                        win_chrome::save_file("导出 AI 翻译字幕", &def_name, filter_name, filter_spec)
                    else {
                        return;
                    };
                    match c.core.player_export_translated_sub(json!({
                        "path": path,
                        "format": format,
                    })) {
                        Ok(v) => {
                            let fname = str_field(&v, "filename");
                            c.toast(format!("已导出字幕：{}", fname), false);
                        }
                        Err(e) => c.toast(e.advice(), true),
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            overlay.on_open_ai_sub_folder(move || {
                let c = ctx.clone();
                std::thread::spawn(move || {
                    if let Err(e) = c.core.player_open_translated_sub_folder(json!({})) {
                        c.toast(e.advice(), true);
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_adjust_audio_delay(move |delta| {
                let next = {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    ck.audio_delay = ((ck.audio_delay + delta as f64) * 10.0).round() / 10.0;
                    ck.audio_delay
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_audio_delay_text(format!("{next:+.1}s").into());
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_audio_delay(json!({ "secs": next }));
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_adjust_sub_delay(move |delta| {
                let next = {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    ck.sub_delay = ((ck.sub_delay + delta as f64) * 10.0).round() / 10.0;
                    ck.sub_delay
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_sub_delay_text(format!("{next:+.1}s").into());
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_sub_delay(json!({ "secs": next }));
                });
            });
        }
        // #56: 观看中实时调整 ASS/SRT 字幕缩放(sub-scale)与竖直位置(sub-pos 0~150)
        {
            let ctx = ctx.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_adjust_sub_scale(move |raw| {
                let scale = ((raw as f64 * 20.0).round() / 20.0).clamp(0.5, 2.0);
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_sub_scale(scale as f32);
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    ui.set_pref_sub_scale(scale as f32);
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_sub_style(json!({ "scale": scale }));
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_adjust_sub_pos(move |raw| {
                let pos = raw.clamp(0, 150);
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_sub_position(pos);
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    ui.set_pref_sub_position(pos as f32);
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_sub_style(json!({ "position": pos as f64 }));
                });
            });
        }
        // #63: 外壳未消费的键盘按键透传给 mpv keypress，让 userdata/mpv/effective/input.conf 生效
        {
            let ctx = ctx.clone();
            overlay.on_forward_key_to_mpv(move |text, ctrl, alt, shift| {
                let Some(mpv_key) = slint_key_to_mpv_name(text.as_str(), ctrl, alt, shift) else {
                    return;
                };
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c
                        .core
                        .player_mpv_command(json!({ "args": ["keypress", mpv_key] }));
                });
            });
        }

        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_dispatch_player_key(move |text, ctrl_mod, alt_mod, shift_mod, meta_mod| {
                ctrl_c.dispatch_shortcut_key(&ctx, text.as_str(), ctrl_mod, alt_mod, shift_mod, meta_mod)
            });
        }

        // 版本切换 / 线路测速与切换
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_select_version(move |ms_id| {
                if let Ok(mut g) = ctx.selected_media_source_id.write() {
                    *g = ms_id.to_string();
                }
                let item_id = ctrl_c.active_item.read().unwrap().item_id.clone();
                let cur_pos = ctrl_c.clock.lock().unwrap().base_pos;
                if !item_id.is_empty() {
                    ctrl_c.play_item_at(&ctx, item_id, cur_pos);
                }
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_select_line(move |idx| {
                let Some(sess) = ctx.current_session() else {
                    return;
                };
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                let item_id = ctrl_bg.active_item.read().unwrap().item_id.clone();
                let cur_pos = ctrl_bg.clock.lock().unwrap().base_pos;
                std::thread::spawn(move || {
                    let canon = sess.canonical_server().to_string();
                    if c.core
                        .account_set_active_line(json!({
                            "server_id": canon,
                            "index": idx,
                        }))
                        .is_ok()
                    {
                        if let Ok(list) = c.core.account_list_accounts(json!({})) {
                            if let Some(arr) = list.as_array() {
                                let canon_norm = canon.trim_end_matches('/');
                                if let Some(acc) = arr.iter().find(|a| {
                                    str_field(a, "server").trim_end_matches('/') == canon_norm
                                        || a.get("active").and_then(Value::as_bool).unwrap_or(false)
                                }) {
                                    if let Some(lines) = acc.get("lines").and_then(Value::as_array) {
                                        if let Some(l) = lines.get(idx as usize) {
                                            let u = str_field(l, "url");
                                            if !u.is_empty() {
                                                let mut next_sess = sess.clone();
                                                next_sess.server = u;
                                                c.set_session(Some(next_sess));
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        c.toast("已切换播放线路并续播", false);
                        if !item_id.is_empty() {
                            let c2 = c.clone();
                            let ctrl2 = Arc::clone(&ctrl_bg);
                            let _ = slint::invoke_from_event_loop(move || {
                                ctrl2.play_item_at(&c2, item_id, cur_pos);
                            });
                        }
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_probe_lines(move || {
                ctrl_c.probe_lines_now(&ctx);
            });
        }

        // 画质(比例 / 超分 / 补帧)
        {
            let ctx = ctx.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_select_aspect(move |ratio| {
                let r = ratio.to_string();
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_active_aspect(r.clone().into());
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = std::fs::write(c.data_dir.join("aspect_ratio.txt"), &r);
                    apply_aspect_ratio(&c, &r);
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            let ov_weak = ctrl.overlay.clone();
            overlay.on_select_shader(move |lvl| {
                let l = lvl.to_string();
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_active_shader(l.clone().into());
                }
                let c = ctx.clone();
                let ctrl_done = Arc::clone(&ctrl_c);
                let ov_w = ov_weak.clone();
                std::thread::spawn(move || {
                    match c.core.player_set_shader_level(json!({ "level": l })) {
                        Ok(v) => {
                            let reverted = v.get("reverted").and_then(Value::as_bool).unwrap_or(false);
                            let note = str_field(&v, "note");
                            if reverted {
                                let _ = slint::invoke_from_event_loop(move || {
                                    if let Some(ov) = ov_w.upgrade() {
                                        ov.set_active_shader("off".into());
                                    }
                                });
                                let msg = if note.is_empty() {
                                    "当前画质档位无法在本机生效，已自动退回关闭".to_string()
                                } else {
                                    note
                                };
                                c.toast(msg, true);
                            } else if l == "off" {
                                c.toast("已关闭画面增强", false);
                            } else if !l.starts_with("ak_") {
                                c.toast("已启用神经网络超分", false);
                            } else {
                                c.toast("已启用 Anime4K 画面增强", false);
                            }
                            ctrl_done.refresh_shader_level(&c);
                        }
                        Err(e) => {
                            let _ = slint::invoke_from_event_loop(move || {
                                if let Some(ov) = ov_w.upgrade() {
                                    ov.set_active_shader("off".into());
                                }
                            });
                            c.toast(e.advice(), true);
                            ctrl_done.refresh_shader_level(&c);
                        }
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_select_interp(move |lvl| {
                let l = lvl.to_string();
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || match c.core.player_set_interp_level(json!({ "level": l })) {
                    Ok(v) => {
                        let reverted = v.get("reverted").and_then(Value::as_bool).unwrap_or(false);
                        let note = str_field(&v, "note");
                        if reverted {
                            let msg = if note.is_empty() {
                                "补帧档位未能生效，已自动退回关闭".to_string()
                            } else if note.contains("没下载") {
                                format!("{note}（请到 设置 → 播放与画质 中下载组件，或改选免下载的「原生平滑补帧」）")
                            } else {
                                note
                            };
                            c.toast(msg, true);
                        } else if l == "off" {
                            c.toast("已关闭补帧", false);
                        } else if l == "mpv_smooth" {
                            c.toast("已开启原生 GPU 时域平滑补帧", false);
                        } else {
                            c.toast("AI 补帧已挂载，正在启动管线...", false);
                        }
                        ctrl_bg.refresh_interp_levels(&c);
                    }
                    Err(e) => {
                        c.toast(e.advice(), true);
                        ctrl_bg.refresh_interp_levels(&c);
                    }
                });
            });
        }

        // 截图 / 复制时间 / 手动片头片尾 / 跳过片头片尾
        {
            let ctx = ctx.clone();
            overlay.on_take_screenshot(move || {
                let c = ctx.clone();
                std::thread::spawn(move || match c.core.player_screenshot(json!({})) {
                    Ok(v) => {
                        let p = v.as_str().unwrap_or("");
                        c.toast(if p.is_empty() { "已保存视频截图".into() } else { format!("截图已保存：{p}") }, false);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_copy_current_time(move || {
                let pos = ctrl_c.clock.lock().unwrap().base_pos;
                let t = fmt_time(pos);
                win_chrome::copy_to_clipboard(&t);
                ctx.toast(format!("已复制当前播放时间 {t}"), false);
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_skip_auto_mode(move |auto_on| {
                {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    ck.skip_auto = auto_on;
                }
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_skip_auto_mode(auto_on);
                }
                super::settings::update_playback_bool(&ctx, "skip_auto".into(), auto_on);
                ctx.toast(
                    if auto_on {
                        "跳过行为已切换为：自动跳过"
                    } else {
                        "跳过行为已切换为：手动确认跳过（按 Enter 确认）"
                    },
                    false,
                );
            });
        }
        {
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_preview_skip_range(move |kind, start_s, end_s| {
                let dur = ctrl_c.clock.lock().unwrap().duration;
                let s = (start_s as f64).max(0.0);
                let e = (end_s as f64).max(s);
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    if kind.as_str() == "intro" {
                        ov.set_intro_start_text(fmt_time(s).into());
                        ov.set_intro_end_text(fmt_time(e).into());
                        ov.set_intro_range_text(format_intro_range_label(s, e).into());
                    } else {
                        ov.set_outro_start_text(fmt_time(s).into());
                        ov.set_outro_end_text(fmt_time(e).into());
                        ov.set_outro_range_text(format_outro_range_label(s, e, dur).into());
                    }
                }
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_commit_skip_range(move |kind, start_s, end_s| {
                let s = (start_s as f64).max(0.0);
                let e = (end_s as f64).max(s);
                let range_opt = if e > s + 0.5 { Some((s, e)) } else { None };
                ctrl_c.save_manual_skip_update(&ctx, kind.as_str(), range_opt);
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_mark_skip_point(move |kind| {
                let k = kind.to_string();
                if k == "clear" {
                    let item_id = ctrl_c.active_item.read().unwrap().item_id.clone();
                    let dur = ctrl_c.clock.lock().unwrap().duration;
                    if item_id.is_empty() {
                        return;
                    }
                    let c = ctx.clone();
                    let ctrl_bg = Arc::clone(&ctrl_c);
                    std::thread::spawn(move || {
                        let payload = json!({
                            "item_id": item_id,
                            "intro_start": 0.0, "intro_end": 0.0,
                            "outro_start": 0.0, "outro_end": 0.0,
                            "outro_len": 0.0, "outro_tail": 0.0,
                        });
                        if c.core.player_set_skip_range(payload).is_ok() {
                            c.toast("已清除本剧手动片头片尾，恢复自动识别", false);
                            ctrl_bg.load_chapters(&c, &item_id, dur);
                        }
                    });
                    return;
                }
                let (pos, dur, cur_intro, cur_outro) = {
                    let ck = ctrl_c.clock.lock().unwrap();
                    (ck.base_pos, ck.duration, ck.intro_range, ck.outro_range)
                };
                match k.as_str() {
                    "intro_start" => {
                        let s = pos.floor();
                        let prev_e = cur_intro.map(|(_, e)| e).unwrap_or(0.0);
                        let e = if prev_e > s + 2.0 {
                            prev_e
                        } else if dur > s + 5.0 {
                            (s + 90.0).min(dur)
                        } else {
                            s + 90.0
                        };
                        ctrl_c.save_manual_skip_update(&ctx, "intro", Some((s, e)));
                    }
                    "intro_end" | "intro" => {
                        let e = pos.floor();
                        let prev_s = cur_intro.map(|(s, _)| s).unwrap_or(0.0);
                        let s = if prev_s < e - 1.0 { prev_s } else { 0.0 };
                        if e > s + 0.5 {
                            ctrl_c.save_manual_skip_update(&ctx, "intro", Some((s, e)));
                        } else {
                            ctx.toast("请先播放到片头结束位置后再点击", true);
                        }
                    }
                    "intro_clear" => {
                        ctrl_c.save_manual_skip_update(&ctx, "intro", None);
                    }
                    "outro_start" | "outro" => {
                        let s = pos.floor();
                        let prev_e = cur_outro.map(|(_, e)| e).unwrap_or(dur);
                        let e = if prev_e > s + 2.0 && (dur <= 0.0 || prev_e <= dur) {
                            prev_e
                        } else {
                            dur
                        };
                        if e > s + 0.5 {
                            ctrl_c.save_manual_skip_update(&ctx, "outro", Some((s, e)));
                        } else {
                            ctx.toast("当前已接近本集结尾，无法设置片尾起点", true);
                        }
                    }
                    "outro_end" => {
                        let e = pos.floor();
                        let prev_s = cur_outro.map(|(s, _)| s).unwrap_or(0.0);
                        let s = if prev_s > 0.0 && prev_s < e - 1.0 {
                            prev_s
                        } else {
                            (e - 90.0).max(0.0)
                        };
                        if e > s + 0.5 {
                            ctrl_c.save_manual_skip_update(&ctx, "outro", Some((s, e)));
                        } else {
                            ctx.toast("请先播放到片尾结束位置后再点击", true);
                        }
                    }
                    "outro_clear" => {
                        ctrl_c.save_manual_skip_update(&ctx, "outro", None);
                    }
                    _ => {}
                }
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_trigger_skip_prompt(move || {
                ctrl_c.execute_skip_now(&ctx);
            });
        }

        // 弹幕开关 / 排版显示同步 / 搜索 / 选集加载 / 本地弹幕
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_toggle_danmaku(move || {
                let next = {
                    let mut g = ctrl_c.danmaku_on.lock().unwrap_or_else(|e| e.into_inner());
                    *g = !*g;
                    *g
                };
                ctrl_c.danmaku_rev.fetch_add(1, Ordering::AcqRel);
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_danmaku_enabled(next);
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    ui.set_pref_danmaku_enabled(next);
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_danmaku_enabled(json!({ "enabled": next }));
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_danmaku_float(move |key, val| {
                let k = key.to_string();
                let clamped = match k.as_str() {
                    "opacity" | "area" => val.clamp(0.1, 1.0),
                    "scale" | "speed" => val.clamp(0.2, 4.0),
                    _ => val,
                };
                if k == "area" {
                    ctrl_c.clock.lock().unwrap_or_else(|e| e.into_inner()).danmaku_area =
                        clamped as f64;
                    ctrl_c.danmaku_rev.fetch_add(1, Ordering::AcqRel);
                }
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    match k.as_str() {
                        "opacity" => ov.set_danmaku_opacity(clamped),
                        "area" => ov.set_danmaku_area(clamped),
                        "scale" => {
                            ov.set_danmaku_scale(clamped);
                            ov.set_danmaku_font_ratio(
                                ((40.0 * clamped as f64) / 1080.0).clamp(0.01, 0.25) as f32,
                            );
                        }
                        "speed" => ov.set_danmaku_speed(clamped),
                        _ => {}
                    }
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    match k.as_str() {
                        "opacity" => ui.set_pref_danmaku_opacity((clamped * 100.0).round()),
                        "area" => ui.set_pref_danmaku_area(clamped),
                        "scale" => ui.set_pref_danmaku_scale(clamped),
                        "speed" => ui.set_pref_danmaku_speed(clamped),
                        _ => {}
                    }
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let mut obj = serde_json::Map::new();
                    obj.insert(k, json!(clamped));
                    let _ = c.core.player_set_danmaku_style(Value::Object(obj));
                    ctrl_bg.relayout_danmaku(&c);
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_danmaku_int(move |key, val| {
                let k = key.to_string();
                let clamped = val.clamp(0, 999);
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    match k.as_str() {
                        "top_lines" => ov.set_danmaku_top_lines(clamped),
                        "bottom_lines" => ov.set_danmaku_bottom_lines(clamped),
                        _ => {}
                    }
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    match k.as_str() {
                        "top_lines" => ui.set_pref_danmaku_top_lines(clamped),
                        "bottom_lines" => ui.set_pref_danmaku_bottom_lines(clamped),
                        _ => {}
                    }
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let mut obj = serde_json::Map::new();
                    obj.insert(k, json!(clamped));
                    let _ = c.core.player_set_danmaku_style(Value::Object(obj));
                    ctrl_bg.relayout_danmaku(&c);
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_danmaku_bool(move |key, val| {
                let k = key.to_string();
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    match k.as_str() {
                        "merge" => ov.set_danmaku_merge(val),
                        "bold" => ov.set_danmaku_bold(val),
                        "heatmap" => ov.set_danmaku_heatmap(val),
                        _ => {}
                    }
                }
                if let Some(ui) = ctx.ui.upgrade() {
                    match k.as_str() {
                        "merge" => ui.set_pref_danmaku_merge(val),
                        "bold" => ui.set_pref_danmaku_bold(val),
                        "heatmap" => ui.set_pref_danmaku_heatmap(val),
                        _ => {}
                    }
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let mut obj = serde_json::Map::new();
                    obj.insert(k, json!(val));
                    let _ = c.core.player_set_danmaku_style(Value::Object(obj));
                    ctrl_bg.relayout_danmaku(&c);
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_search_danmaku(move |kw| {
                let q = kw.trim().to_string();
                if q.is_empty() {
                    return;
                }
                let c = ctx.clone();
                let ov_w = ov_weak.clone();
                std::thread::spawn(move || match c.core.danmaku_search(json!({ "keyword": q })) {
                    Ok(v) => {
                        let mut hits = Vec::new();
                        if let Some(groups) = v.as_array() {
                            for grp in groups {
                                let sid = str_field(grp, "source_id");
                                let sname = str_field(grp, "source_name");
                                if let Some(animes) = grp.get("animes").and_then(Value::as_array) {
                                    for a in animes.iter().take(8) {
                                        hits.push(DanmakuSearchHit {
                                            source_id: SharedString::from(sid.as_str()),
                                            anime_id: SharedString::from(str_field(a, "anime_id")),
                                            title: SharedString::from(str_field(a, "anime_title")),
                                            source_name: SharedString::from(sname.as_str()),
                                        });
                                    }
                                }
                            }
                        }
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ov) = ov_w.upgrade() {
                                ov.set_dm_search_hits(ModelRc::from(Rc::new(VecModel::from(hits))));
                                ov.set_dm_episode_hits(ModelRc::from(Rc::new(
                                    VecModel::<DanmakuEpisodeHit>::default(),
                                )));
                            }
                        });
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_select_danmaku_anime(move |sid, aid, title| {
                let c = ctx.clone();
                let ov_w = ov_weak.clone();
                let (sid_s, aid_s, t_s) = (sid.to_string(), aid.to_string(), title.to_string());
                std::thread::spawn(move || match c.core.danmaku_episodes(json!({
                    "source_id": sid_s,
                    "anime_id": aid_s,
                    "anime_title": t_s,
                })) {
                    Ok(v) => {
                        let mut eps = Vec::new();
                        if let Some(arr) = v.as_array() {
                            for ep in arr.iter().take(40) {
                                eps.push(DanmakuEpisodeHit {
                                    episode_id: SharedString::from(str_field(ep, "episode_id")),
                                    source_id: SharedString::from(sid_s.as_str()),
                                    title: SharedString::from(str_field(ep, "episode_title")),
                                });
                            }
                        }
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ov) = ov_w.upgrade() {
                                ov.set_dm_episode_hits(ModelRc::from(Rc::new(VecModel::from(eps))));
                            }
                        });
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_load_danmaku_episode(move |sid, eid| {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                let (sid_s, eid_s) = (sid.to_string(), eid.to_string());
                std::thread::spawn(move || match c.core.danmaku_load(json!({
                    "episode_id": eid_s,
                    "source_id": sid_s,
                })) {
                    Ok(items) => {
                        ctrl_bg.apply_danmaku_items(&c, items);
                        c.toast("已载入所选弹幕", false);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_load_local_danmaku(move || {
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let Some(path) = win_chrome::pick_file("加载本地弹幕文件", "弹幕文件", "*.xml;*.ass") else {
                        return;
                    };
                    match c.core.danmaku_load_local(json!({ "path": path })) {
                        Ok(items) => {
                            ctrl_bg.apply_danmaku_items(&c, items);
                            c.toast("已载入本地弹幕文件", false);
                        }
                        Err(e) => c.toast(e.advice(), true),
                    }
                });
            });
        }

        // 面板打开(线路面板打开时自动触发逐条测速, UI_PC.md §8.2)
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_open_drawer(move |tab| {
                let t = tab.to_string();
                let (want_top, want_bottom) = {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    ck.drawer_open = !t.is_empty();
                    ck.skip_editing_open = t == "more";
                    compute_osd_visibility(&ck, Instant::now())
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_drawer_tab(tab);
                    if t == "more" {
                        ctrl_c.sync_skip_ui_to_overlay(&ov);
                    }
                    ov.set_top_bar_visible(want_top);
                    ov.set_bottom_bar_visible(want_bottom);
                    if t.is_empty() {
                        ov.invoke_focus_player();
                    }
                }
                if t == "lines" {
                    ctrl_c.refresh_lines_list(&ctx);
                } else if t == "quality" {
                    ctrl_c.refresh_shader_level(&ctx);
                    ctrl_c.refresh_interp_levels(&ctx);
                } else if t == "audio" || t == "subtitle" {
                    let c = ctx.clone();
                    let ctrl_bg = Arc::clone(&ctrl_c);
                    let is_sub = t == "subtitle";
                    std::thread::spawn(move || {
                        ctrl_bg.refresh_tracks(&c);
                        if is_sub {
                            ctrl_bg.refresh_ai_translate_status(&c);
                        }
                    });
                }
            });
        }

        // 全屏(走统一单出口契约 win_chrome::set_fullscreen_safe, UI_PC.md §3.3)
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_toggle_fullscreen(move || {
                ctrl_c.with_host_window(&ctx, |win| {
                    let want = !win.is_fullscreen();
                    let fs = win_chrome::set_fullscreen_safe(win, want);
                    if let Some(ov) = ctrl_c.overlay.upgrade() {
                        ov.set_is_fullscreen(fs);
                        ov.set_is_maximized(win_chrome::is_maximized(win));
                        win_chrome::focus_window(ov.window());
                        ov.invoke_focus_player();
                    }
                });
            });
        }

        // 播放页窗口拖拽与最小化 / 最大化 / 关闭（代理到宿主窗口，覆盖窗通过 WM_WINDOWPOSCHANGED 锁步跟随）
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_window_drag(move || {
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ctrl_c.with_host_window(&ctx, |win| {
                        if !win.is_fullscreen() {
                            win_chrome::begin_drag_from_overlay(win, ov.window());
                        }
                    });
                }
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_window_minimize(move || {
                ctrl_c.with_host_window(&ctx, |win| {
                    win_chrome::minimize(win);
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_window_toggle_maximize(move || {
                ctrl_c.with_host_window(&ctx, |win| {
                    if win.is_fullscreen() {
                        let fs = win_chrome::set_fullscreen_safe(win, false);
                        if let Some(ov) = ctrl_c.overlay.upgrade() {
                            ov.set_is_fullscreen(fs);
                            ov.set_is_maximized(win_chrome::is_maximized(win));
                        }
                        return;
                    }
                    let maxed = win_chrome::toggle_maximize(win);
                    if let Some(ui) = ctx.ui.upgrade() {
                        ui.set_is_maximized(maxed);
                    }
                    if let Some(ov) = ctrl_c.overlay.upgrade() {
                        ov.set_is_maximized(maxed);
                    }
                });
            });
        }
        // 播放页右上角退出键：仅退出播放回到主界面（独立播放窗则关闭该播放窗）
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_window_close(move || {
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_drawer_tab("".into());
                }
                ctrl_c.stop(&ctx);
            });
        }

        // 左上角返回箭头：退出播放（独立播放窗则关闭该播放窗）
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_exit_player(move || {
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_drawer_tab("".into());
                }
                ctrl_c.stop(&ctx);
            });
        }

        // Esc 分级返回(面板 -> 全屏 -> 退出播放)
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_close_player(move || {
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    if !ov.get_drawer_tab().is_empty() {
                        ov.set_drawer_tab("".into());
                        return;
                    }
                }
                let exited_fs = ctrl_c
                    .with_host_window(&ctx, |win| {
                        if win.is_fullscreen() {
                            let fs = win_chrome::set_fullscreen_safe(win, false);
                            if let Some(ov) = ctrl_c.overlay.upgrade() {
                                ov.set_is_fullscreen(fs);
                            }
                            true
                        } else {
                            false
                        }
                    })
                    .unwrap_or(false);
                if exited_fs {
                    return;
                }
                ctrl_c.stop(&ctx);
            });
        }

        {
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_pointer_activity(move || {
                let (want_top, want_bottom) = ctrl_c.refresh_cursor_hover_zones();
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    if ov.get_top_bar_visible() != want_top {
                        ov.set_top_bar_visible(want_top);
                    }
                    if ov.get_bottom_bar_visible() != want_bottom {
                        ov.set_bottom_bar_visible(want_bottom);
                    }
                }
            });
        }
        {
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_seek_dragging(move |dragging| {
                let (want_top, want_bottom) = {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    ck.seek_dragging = dragging;
                    if dragging {
                        ck.last_bottom_hover = Some(Instant::now());
                    }
                    compute_osd_visibility(&ck, Instant::now())
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_top_bar_visible(want_top);
                    ov.set_bottom_bar_visible(want_bottom);
                }
            });
        }

        // 订阅 4Hz player.status(含缓冲速度 & 播完自动上报总时长与连播) 以及 player.interpReverted
        {
            let ctrl_c = Arc::clone(&ctrl);
            let ctx_sub = ctx.clone();
            ctx.core.subscribe(move |ev| {
                if ev.name == "player.interpReverted" {
                    let note = str_field(&ev.data, "note");
                    if !note.is_empty() {
                        ctx_sub.toast(note, true);
                    }
                    ctrl_c.refresh_interp_levels(&ctx_sub);
                    return;
                }
                if ev.name == "player.translateProgress" {
                    ctrl_c.apply_ai_translate_status(&ev.data);
                    let state = str_field(&ev.data, "state");
                    let sub_id = ev.data.get("sub_id").and_then(Value::as_i64).unwrap_or(0);
                    if sub_id > 0 || state == "done" {
                        let c2 = ctx_sub.clone();
                        let ctrl2 = Arc::clone(&ctrl_c);
                        std::thread::spawn(move || ctrl2.refresh_tracks(&c2));
                    }
                    return;
                }
                if ev.name == "player.asrProgress" {
                    ctrl_c.apply_asr_status(&ev.data);
                    let state = str_field(&ev.data, "state");
                    let sub_id = ev.data.get("sub_id").and_then(Value::as_i64).unwrap_or(0);
                    if sub_id > 0 || state == "done" {
                        let c2 = ctx_sub.clone();
                        let ctrl2 = Arc::clone(&ctrl_c);
                        std::thread::spawn(move || ctrl2.refresh_tracks(&c2));
                    }
                    return;
                }
                if ev.name != "player.status" {
                    return;
                }
                if !*ctrl_c.playing.lock().unwrap() {
                    return;
                }
                let pos = ev.data.get("position").and_then(Value::as_f64).unwrap_or(0.0);
                let dur_raw = ev.data.get("duration").and_then(Value::as_f64).unwrap_or(0.0);
                let paused = ev.data.get("paused").and_then(Value::as_bool).unwrap_or(false);
                let buffering = ev.data.get("buffering").and_then(Value::as_bool).unwrap_or(false);
                let eof = ev.data.get("eof").and_then(Value::as_bool).unwrap_or(false);
                let raw_buffered = ev.data.get("buffered").and_then(Value::as_f64).unwrap_or(0.0);
                let cached_kind = ev.data.get("cached_kind").and_then(Value::as_str).unwrap_or("");
                let cached_spans: Vec<(f64, f64)> = ev
                    .data
                    .get("cached")
                    .and_then(Value::as_array)
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|item| {
                                let pair = item.as_array()?;
                                let s = pair.first()?.as_f64()?;
                                let e = pair.get(1)?.as_f64()?;
                                Some((s, e))
                            })
                            .collect()
                    })
                    .unwrap_or_default();
                let vol_opt = ev.data.get("volume").and_then(Value::as_f64).filter(|v| *v >= 0.0);
                let speed_bps = ev
                    .data
                    .get("cache_speed")
                    .or_else(|| ev.data.get("net_speed"))
                    .and_then(Value::as_f64)
                    .unwrap_or(0.0);

                let has_next_ep = {
                    let act = ctrl_c.active_item.read().unwrap();
                    act.sibling_ids
                        .iter()
                        .position(|id| id == &act.item_id)
                        .and_then(|p| act.sibling_ids.get(p + 1))
                        .is_some()
                };
                let cur_item_id = ctrl_c.active_item.read().unwrap().item_id.clone();

                let (dur, skip_label, auto_action, need_reload_chapters, dur_unlocked, should_finish, cur_speed) = {
                    let mut ck = ctrl_c.clock.lock().unwrap_or_else(|e| e.into_inner());
                    let prev_dur = ck.duration;
                    // UI_PC.md §8.4: 不许用 0 盖掉已知时长
                    if dur_raw > 0.0 {
                        ck.duration = dur_raw;
                    }
                    let eff_dur = ck.duration;
                    let unlocked = prev_dur <= 1.0 && eff_dur > 1.0;
                    ck.sync_from_status(pos, paused, buffering, Instant::now());

                    // 若起播时 Emby/UHD 未返回片长，mpv 探出真实片长后补拉一次章节以准确换算相对片尾
                    let reload_ch = eff_dur > 10.0 && ck.chapters_loaded_dur <= 1.0 && !cur_item_id.is_empty();
                    if reload_ch {
                        ck.chapters_loaded_dur = eff_dur;
                    }

                    let (action, mut skip) = decide_skip_action(pos, eff_dur, ck.intro_range, ck.outro_range, has_next_ep);
                    let mut fire_auto: Option<SkipAction> = None;

                    if ck.skip_auto && !paused && !ck.skip_editing_open {
                        match action {
                            Some(SkipAction::SeekIntro(s, e)) if !ck.intro_auto_skipped && pos < e - 1.0 => {
                                ck.intro_auto_skipped = true;
                                fire_auto = Some(SkipAction::SeekIntro(s, e));
                                skip.clear();
                            }
                            Some(SkipAction::SeekOutroPreview(s, e)) if !ck.outro_auto_skipped && pos < e - 1.0 => {
                                ck.outro_auto_skipped = true;
                                fire_auto = Some(SkipAction::SeekOutroPreview(s, e));
                                skip.clear();
                            }
                            Some(SkipAction::NextEpisodeOutro) if !ck.outro_auto_skipped => {
                                ck.outro_auto_skipped = true;
                                fire_auto = Some(SkipAction::NextEpisodeOutro);
                                skip.clear();
                            }
                            _ => {}
                        }
                    }

                    let fire_eof = eof && !ck.eof_handled && eff_dur > 10.0;
                    if fire_eof {
                        ck.eof_handled = true;
                    }
                    (eff_dur, skip, fire_auto, reload_ch, unlocked, fire_eof, ck.speed)
                };

                if need_reload_chapters {
                    let c_ch = ctx_sub.clone();
                    let ctrl_ch = Arc::clone(&ctrl_c);
                    let id_ch = cur_item_id.clone();
                    std::thread::spawn(move || {
                        ctrl_ch.load_chapters(&c_ch, &id_ch, dur);
                    });
                }

                // SPEC §7 / §10.1: 播放期真实元信息回填（仅 local / 网盘刮削库，每片起播异步上报一次）
                if dur > 1.0
                    && !cur_item_id.is_empty()
                    && !ctrl_c.media_info_reported.swap(true, Ordering::AcqRel)
                {
                    if let Some(sess_rep) = ctx_sub.current_session() {
                        if sess_rep.is_scrapable() {
                            let c_rep = ctx_sub.clone();
                            let sid_rep = sess_rep.canonical_server().to_string();
                            let iid_rep = cur_item_id.clone();
                            let file_id_rep = c_rep
                                .selected_media_source_id
                                .read()
                                .map(|s| s.clone())
                                .unwrap_or_default();
                            let dur_rep = dur;
                            std::thread::spawn(move || {
                                report_mpv_media_info_async(
                                    &c_rep,
                                    &sid_rep,
                                    &iid_rep,
                                    &file_id_rep,
                                    dur_rep,
                                );
                            });
                        }
                    }
                }

                if let Some(act) = auto_action {
                    ctrl_c.perform_skip_action(&ctx_sub, act, true);
                }

                if super::uhd::is_watch_party_active() {
                    super::uhd::on_player_status(&ctx_sub, pos, paused, cur_speed, should_finish);
                }

                let (eff_buffered, buffer_complete) =
                    compute_effective_buffer(pos, dur, raw_buffered, cached_kind, &cached_spans);
                // UI_PC.md §8.2: 缓冲速度 0 或已缓冲完毕 -> 什么都不画
                let net_text = if buffer_complete {
                    String::new()
                } else if speed_bps >= 1_048_576.0 {
                    format!("{:.1} MB/s", speed_bps / 1_048_576.0)
                } else if speed_bps >= 1024.0 {
                    format!("{:.0} KB/s", speed_bps / 1024.0)
                } else {
                    String::new()
                };

                let time_text = format!("{} / {}", fmt_time(pos), fmt_time(dur));
                // #67: 实时同步防待机状态（播放中防息屏，暂停即恢复系统电源策略）
                win_chrome::set_keep_awake(win_chrome::should_keep_awake(true, paused));
                let ov_weak = ctrl_c.overlay.clone();
                let ctrl_sync = Arc::clone(&ctrl_c);
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ov) = ov_weak.upgrade() {
                        ov.set_position_secs(pos as f32);
                        ov.set_buffered_secs(eff_buffered as f32);
                        ov.set_buffer_complete(buffer_complete);
                        ov.set_buffering(buffering);
                        ov.set_duration_secs(dur as f32);
                        ov.set_paused(paused);
                        if let Some(vol) = vol_opt {
                            ov.set_volume(vol as f32);
                        }
                        ov.set_time_text(time_text.into());
                        ov.set_net_speed_text(net_text.into());
                        ov.set_skip_prompt_text(skip_label.into());
                        if dur_unlocked {
                            ctrl_sync.sync_skip_ui_to_overlay(&ov);
                        }
                    }
                });

                // UI_PC.md §8.4: 播完收尾传总时长(不是差零点几秒的当前位置) + 自动连播下一集
                if should_finish {
                    let c_eof = ctx_sub.clone();
                    let ctrl_eof = Arc::clone(&ctrl_c);
                    std::thread::spawn(move || {
                        let _ = c_eof.core.emby_report_progress(json!({
                            "pos": dur,
                            "paused": true,
                        }));
                        let next_id = {
                            let act = ctrl_eof.active_item.read().unwrap();
                            act.sibling_ids
                                .iter()
                                .position(|id| id == &act.item_id)
                                .and_then(|p| act.sibling_ids.get(p + 1).cloned())
                        };
                        if let Some(nid) = next_id {
                            let c2 = c_eof.clone();
                            let ctrl2 = Arc::clone(&ctrl_eof);
                            let _ = slint::invoke_from_event_loop(move || {
                                ctrl2.play_item(&c2, nid);
                            });
                        }
                    });
                }
            });
        }

        ctrl
    }

    pub fn is_playing(&self) -> bool {
        *self.playing.lock().unwrap()
    }

    /// 播放态统一快捷键分发（支持用户自定义改键 + 主窗/浮层双窗口兜底 + 中文输入法全角标点）。
    pub fn dispatch_shortcut_key(
        &self,
        ctx: &AppCtx,
        text: &str,
        ctrl: bool,
        alt: bool,
        shift: bool,
        meta: bool,
    ) -> bool {
        let Some(combo) = crate::shortcuts::combo_from_slint_key(text, ctrl, alt, shift, meta) else {
            return false;
        };
        let Some(ov) = self.overlay.upgrade() else {
            return false;
        };

        if combo == "escape" {
            ov.invoke_close_player();
            return true;
        }

        let cmd = ctx
            .shortcuts
            .read()
            .ok()
            .and_then(|reg| reg.resolve_command("player", &combo));

        let Some(cmd) = cmd else {
            return false;
        };

        let toggle_drawer = |tab: &str| {
            let next = if ov.get_drawer_tab().as_str() == tab {
                ""
            } else {
                tab
            };
            ov.invoke_open_drawer(next.into());
        };

        match cmd {
            "player.pause" | "player.pause_alt" => ov.invoke_toggle_pause(),
            "player.seek_back" => ov.invoke_seek_relative(-10.0),
            "player.seek_fwd" => ov.invoke_seek_relative(10.0),
            "player.seek_back_long" => ov.invoke_seek_relative(-60.0),
            "player.seek_fwd_long" => ov.invoke_seek_relative(60.0),
            "player.vol_up" => ov.invoke_set_volume(ov.get_volume() + 5.0),
            "player.vol_down" => ov.invoke_set_volume(ov.get_volume() - 5.0),
            "player.mute" => ov.invoke_toggle_mute(),
            "player.fullscreen" => ov.invoke_toggle_fullscreen(),
            "player.prev_ep" => ov.invoke_step_episode(-1),
            "player.next_ep" => ov.invoke_step_episode(1),
            "player.skip_segment" => ov.invoke_trigger_skip_prompt(),
            "player.speed_down" => ov.invoke_set_speed((ov.get_speed() - 0.25).max(0.25)),
            "player.speed_up" => ov.invoke_set_speed((ov.get_speed() + 0.25).min(4.0)),
            "player.speed_reset" => ov.invoke_set_speed(1.0),
            "player.screenshot" => ov.invoke_take_screenshot(),
            "player.copy_time" => ov.invoke_copy_current_time(),
            "player.danmaku" => ov.invoke_toggle_danmaku(),
            "panel.episodes" => toggle_drawer("episodes"),
            "panel.audio" => toggle_drawer("audio"),
            "panel.sub" => toggle_drawer("subtitle"),
            "panel.danmaku" => toggle_drawer("danmaku"),
            "panel.quality" => toggle_drawer("quality"),
            "panel.lines" => toggle_drawer("lines"),
            "panel.versions" => toggle_drawer("versions"),
            "panel.speed" => toggle_drawer("speed"),
            "panel.more" => toggle_drawer("more"),
            _ => return false,
        }
        true
    }

    pub fn play_item(self: &Arc<Self>, ctx: &AppCtx, item_id: String) {
        self.play_item_with_target(ctx, item_id, 0.0, PlayTarget::Default);
    }

    pub fn play_item_with_mode(self: &Arc<Self>, ctx: &AppCtx, item_id: String, use_external: bool) {
        self.play_item_with_target(
            ctx,
            item_id,
            0.0,
            if use_external {
                PlayTarget::External
            } else {
                PlayTarget::Internal
            },
        );
    }

    pub fn play_item_at(self: &Arc<Self>, ctx: &AppCtx, item_id: String, resume_override: f64) {
        self.play_item_with_target(ctx, item_id, resume_override, PlayTarget::Default);
    }

    pub fn play_item_internal_at(self: &Arc<Self>, ctx: &AppCtx, item_id: String, resume_override: f64) {
        self.play_item_with_target(ctx, item_id, resume_override, PlayTarget::Internal);
    }

    fn play_item_with_target(
        self: &Arc<Self>,
        ctx: &AppCtx,
        item_id: String,
        resume_override: f64,
        target: PlayTarget,
    ) {
        let Some(sess) = ctx.current_session() else {
            ctx.toast("请先连接媒体服务器", true);
            return;
        };
        let ms_id = ctx
            .selected_media_source_id
            .read()
            .map(|s| s.clone())
            .unwrap_or_default();

        // UI_PC.md §8.4: 外部播放器必须在调 player.play 之前判断(杜绝双播放器同时出声!)
        // 默认以设置里的 external_player_default 为准（默认 false = 内置播放器）；
        // 详情页播放键右侧下拉可显式覆盖为 Internal / External。
        if target != PlayTarget::Internal {
            if let Ok(pb) = ctx.core.player_get_playback_prefs(json!({})) {
                let ext = str_field(&pb, "external_player");
                let ext_default = pb
                    .get("external_player_default")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let want_ext = match target {
                    PlayTarget::External => true,
                    PlayTarget::Default => ext_default && !ext.trim().is_empty(),
                    PlayTarget::Internal => false,
                };
                if want_ext {
                    if ext.trim().is_empty() {
                        ctx.toast("尚未配置外部播放器，请先在「设置 → 播放」指定程序路径", true);
                        return;
                    }
                    let c = ctx.clone();
                    let sess_c = sess.clone();
                    let iid = item_id.clone();
                    let ms = ms_id.clone();
                    std::thread::spawn(move || {
                        let mut payload = json!({
                            "item_id": iid,
                            "resume_secs": resume_override,
                            "engine": ext,
                        });
                        if !ms.is_empty() {
                            payload["media_source_id"] = json!(ms);
                        }
                        match c.core.player_play_external(sess_c.to_args_with(payload)) {
                            Ok(_) => c.toast("已调用外部播放器打开影片", false),
                            Err(e) => c.toast(e.advice(), true),
                        }
                    });
                    return;
                }
            }
        }

        if !self.is_standalone() {
            let mut spec = PlayerLaunchSpec::from_ctx(ctx, "item");
            spec.item_id = item_id;
            spec.resume_override = resume_override;
            if let Err(e) = spawn_player_window(ctx, &spec) {
                ctx.toast(format!("打开独立播放窗口失败: {e}"), true);
            }
            return;
        }

        let Some(parent_hwnd) = self.prepare_surface(ctx) else {
            return;
        };
        // 仅当详情页预选轨道与当前播放 item_id 匹配时消费并立刻清空，绝不串台污染下一部片
        let matches_detail_item = ctx
            .selected_tracks_for_item
            .read()
            .map(|id| *id == item_id)
            .unwrap_or(false);
        let pre_audio = if matches_detail_item {
            ctx.selected_audio_index.write().ok().and_then(|mut g| g.take())
        } else {
            None
        };
        let pre_sub = if matches_detail_item {
            ctx.selected_sub_index.write().ok().and_then(|mut g| g.take())
        } else {
            None
        };
        let ctx_bg = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        let metadata_library = self.online.read().unwrap().clone();
        self.media_info_reported.store(false, Ordering::Release);

        std::thread::spawn(move || {
            {
                let current = ctrl_bg.online.read().unwrap();
                if !Arc::ptr_eq(&current, &metadata_library) {
                    return;
                }
                let mut act = ctrl_bg.active_item.write().unwrap();
                act.item_id = item_id.clone();
                act.server = sess.server.clone();
                act.series_id.clear();
                act.local_path.clear();
            }

            // 1) 并行拉取元数据（标题/剧集/章节/选集/弹幕），绝不阻塞 player_play 首帧起播！
            {
                let metadata_library = metadata_library.clone();
                let ctx_meta = ctx_bg.clone();
                let ctrl_meta = Arc::clone(&ctrl_bg);
                let sess_meta = sess.clone();
                let item_id_meta = item_id.clone();
                std::thread::spawn(move || {
                    let Ok(detail) = ctx_meta
                        .core
                        .emby_item_detail(sess_meta.to_args_with(json!({ "item_id": item_id_meta })))
                    else {
                        return;
                    };
                    let mut dm_alt_titles: Vec<String> = Vec::new();
                    let mut dm_season_no: Option<i64> = None;
                    let mut dm_episode_no: Option<i64> = None;
                    let mut dm_genres: Vec<String> = Vec::new();
                    let mut movie_parts: Vec<Value> = Vec::new();

                    if let Some(parts) = detail
                        .get("additional_parts")
                        .and_then(Value::as_array)
                        .filter(|a| a.len() > 1)
                    {
                        movie_parts = parts.clone();
                    }
                    let name = str_field(&detail, "name");
                    let series = str_field(&detail, "series_name");
                    let raw_type = str_field(&detail, "type_");
                    let orig_title = str_field(&detail, "original_title");
                    let dm_file_name = str_field(&detail, "file_name");
                    let series_id = str_field(&detail, "series_id");
                    let season_id = str_field(&detail, "season_id");
                    let runtime_secs = detail
                        .get("runtime_secs")
                        .and_then(Value::as_f64)
                        .unwrap_or(0.0);
                    if raw_type == "Episode" {
                        dm_season_no = detail.get("season_no").and_then(Value::as_i64);
                        dm_episode_no = detail.get("episode_no").and_then(Value::as_i64);
                    }
                    let dm_bgm_id = detail
                        .get("bgm_id")
                        .and_then(Value::as_i64)
                        .filter(|n| *n > 0);
                    if let Some(gs) = detail.get("genres").and_then(Value::as_array) {
                        dm_genres.extend(gs.iter().filter_map(Value::as_str).map(String::from));
                    }
                    if let Some(ts) = detail.get("tags").and_then(Value::as_array) {
                        dm_genres.extend(ts.iter().filter_map(Value::as_str).map(String::from));
                    }
                    if !orig_title.is_empty() && orig_title != name && orig_title != series {
                        dm_alt_titles.push(orig_title);
                    }
                    let (title, sub) = if series.is_empty() {
                        (name.clone(), String::new())
                    } else {
                        (series.clone(), name.clone())
                    };
                    let dm_title = if series.is_empty() {
                        name
                    } else {
                        if !name.is_empty() && name != series {
                            dm_alt_titles.push(name);
                        }
                        series
                    };

                    {
                        let mut act = ctrl_meta.active_item.write().unwrap();
                        if act.item_id == item_id_meta {
                            act.series_id = series_id.clone();
                            act.season_id = season_id.clone();
                        }
                    }

                    let ov_weak = ctrl_meta.overlay.clone();
                    let host_weak = ctrl_meta.host_ui.clone();
                    let dm_query_default = dm_title.clone();
                    let movie = raw_type == "Movie";
                    let movie_title = detail["original_title"].as_str().unwrap_or("");
                    let aliases = if movie {
                        crate::online_sub::providers::movie_aliases(movie_title, &dm_file_name)
                    } else {
                        crate::online_sub::providers::aliases("", &dm_file_name)
                    };
                    let online_owner = ctrl_meta.clone();
                    let online_file = dm_file_name.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if !Arc::ptr_eq(&online_owner.online.read().unwrap(), &metadata_library) {
                            return;
                        }
                        if let Some(hw) = host_weak.as_ref().and_then(|w| w.upgrade()) {
                            let win_t = if sub.is_empty() {
                                title.clone()
                            } else {
                                format!("{title} · {sub}")
                            };
                            hw.set_window_title(win_t.into());
                        }
                        if let Some(ov) = ov_weak.upgrade() {
                            let query = match dm_episode_no {
                                Some(ep) if dm_season_no.unwrap_or(1) != 1 => {
                                    format!("{title} S{:02}E{ep:02}", dm_season_no.unwrap_or(1))
                                }
                                Some(ep) => format!("{title} {ep:02}"),
                                None => title.clone(),
                            };
                            ov.set_online_movie(movie);
                            ov.set_online_file(online_file.into());
                            ov.set_online_aliases(aliases.into());
                            ov.set_online_default(query.clone().into());
                            ov.set_online_query(title.clone().into());
                            ov.set_online_language(0);
                            ov.set_online_results(Default::default());
                            ov.set_online_message("".into());
                            ov.set_media_title(title.into());
                            ov.set_media_subtitle(sub.into());
                            if !dm_query_default.is_empty() {
                                ov.set_dm_search_input(dm_query_default.into());
                            }
                        }
                    });

                    // 并行补齐：章节 / 剧集列表或分段 / 弹幕自动匹配
                    {
                        let c_ch = ctx_meta.clone();
                        let ctrl_ch = Arc::clone(&ctrl_meta);
                        let id_ch = item_id_meta.clone();
                        std::thread::spawn(move || {
                            ctrl_ch.load_chapters(&c_ch, &id_ch, runtime_secs);
                        });
                    }
                    {
                        let c_ep = ctx_meta.clone();
                        let ctrl_ep = Arc::clone(&ctrl_meta);
                        let sess_ep = sess_meta.clone();
                        let id_ep = item_id_meta.clone();
                        std::thread::spawn(move || {
                            if !season_id.is_empty() || !series_id.is_empty() {
                                let target_parent = if !season_id.is_empty() {
                                    season_id
                                } else {
                                    series_id
                                };
                                ctrl_ep.load_episode_drawer(&c_ep, &sess_ep, &target_parent, &id_ep);
                            } else if movie_parts.len() > 1 {
                                ctrl_ep.load_parts_drawer(&c_ep, &sess_ep, &movie_parts, &id_ep);
                            }
                        });
                    }
                    if !dm_title.is_empty() {
                        let mut input = json!({ "title": dm_title });
                        if !dm_alt_titles.is_empty() {
                            input["alt_titles"] = json!(dm_alt_titles);
                        }
                        if !dm_file_name.is_empty() {
                            input["file_name"] = json!(dm_file_name);
                        }
                        if let Some(sn) = dm_season_no {
                            input["season_no"] = json!(sn);
                        }
                        if let Some(en) = dm_episode_no {
                            input["episode_no"] = json!(en);
                        }
                        if runtime_secs > 1.0 {
                            input["duration_secs"] = json!(runtime_secs);
                        }
                        if !dm_genres.is_empty() {
                            input["genres"] = json!(dm_genres);
                        }
                        if let Some(bgm) = dm_bgm_id {
                            input["bgm_id"] = json!(bgm);
                        }
                        if let Ok(items) = ctx_meta
                            .core
                            .danmaku_auto_load(json!({ "input": input }))
                        {
                            ctrl_meta.apply_danmaku_items(&ctx_meta, items);
                        }
                    }
                });
            }

            // 2) 零延迟直接起播，砍掉 emby_item_detail 串行 RTT
            let mut play_args = json!({
                "item_id": item_id,
                "resume_secs": resume_override,
            });
            if !ms_id.is_empty() {
                play_args["media_source_id"] = json!(ms_id);
            }
            let Some(result) = ctrl_bg.playback_gate.start(&metadata_library, || {
                ctx_bg.core.player_play(sess.to_args_with(play_args))
            }) else {
                return;
            };
            let play_res = match result {
                Ok(v) => v,
                Err(e) => {
                    ctx_bg.toast(e.advice(), true);
                    let ctx_exit = ctx_bg.clone();
                    let ctrl_exit = Arc::clone(&ctrl_bg);
                    let _ = slint::invoke_from_event_loop(move || {
                        ctrl_exit.stop(&ctx_exit);
                    });
                    return;
                }
            };

            // 若本次起播恢复了 >15s 的历史进度，在左下角弹出轻盈微胶囊并提供一键「从头播放」
            let actual_resume = play_res
                .get("resume_secs")
                .and_then(Value::as_f64)
                .unwrap_or(0.0);
            if actual_resume > 15.0 {
                ctrl_bg.show_resume_prompt(actual_resume);
            }

            let persisted_aspect = load_persisted_aspect(&ctx_bg.data_dir);
            if persisted_aspect != "auto" {
                apply_aspect_ratio(&ctx_bg, &persisted_aspect);
            }

            // 并行加载版本列表，不阻塞音轨/字幕恢复
            {
                let c_v = ctx_bg.clone();
                let ctrl_v = Arc::clone(&ctrl_bg);
                let sess_v = sess.clone();
                let id_v = item_id.clone();
                let ms_v = ms_id.clone();
                std::thread::spawn(move || {
                    ctrl_v.load_versions(&c_v, &sess_v, &id_v, &ms_v);
                });
            }

            std::thread::sleep(Duration::from_millis(180));
            ctrl_bg.refresh_tracks(&ctx_bg);
            if let Some(aid) = pre_audio {
                let _ = ctx_bg.core.player_set_track(json!({ "kind": "audio", "id": aid }));
                ctrl_bg.refresh_tracks(&ctx_bg);
            }
            if let Some(sid) = pre_sub {
                let _ = ctx_bg.core.player_set_track(json!({ "kind": "sub", "id": sid }));
                ctrl_bg.refresh_tracks(&ctx_bg);
            } else {
                // 若未在详情页显式覆写，则自动还原该季/剧记住的手动音轨/主字幕/第二字幕选择
                ctrl_bg.apply_remembered_season_tracks(&ctx_bg);
            }
            let _ = parent_hwnd;
        });
    }

    /// 播放已下载离线条目(UI_PC.md §7.9: 走核心层 player.playLocal, 进度同步服务器与本地)。
    pub fn play_downloaded(self: &Arc<Self>, ctx: &AppCtx, download_id: String) {
        if !self.is_standalone() {
            let mut spec = PlayerLaunchSpec::from_ctx(ctx, "downloaded");
            spec.download_id = download_id;
            if let Err(e) = spawn_player_window(ctx, &spec) {
                ctx.toast(format!("打开独立播放窗口失败: {e}"), true);
            }
            return;
        }
        let Some(_) = self.prepare_surface(ctx) else {
            return;
        };
        let ctx_bg = ctx.clone();
        let library = self.online.read().unwrap().clone();
        let ctrl_bg = Arc::clone(self);
        self.media_info_reported.store(false, Ordering::Release);
        std::thread::spawn(move || {
            let Some(result) = ctrl_bg.playback_gate.start(&library, || {
                ctx_bg.core.player_play_local(json!({
                    "id": download_id,
                    "resume_secs": 0,
                }))
            }) else {
                return;
            };
            if let Err(e) = result {
                ctx_bg.toast(e.advice(), true);
                let c2 = ctx_bg.clone();
                let ctrl2 = Arc::clone(&ctrl_bg);
                let _ = slint::invoke_from_event_loop(move || ctrl2.stop(&c2));
                return;
            }
            std::thread::sleep(Duration::from_millis(400));
            ctrl_bg.refresh_tracks(&ctx_bg);
        });
    }

    /// 统一处理拖入主窗口或播放浮层的文件（视频立即播 / 字幕即时挂载 / XML 本地弹幕即时加载）。
    pub fn handle_dropped_file(
        self: &Arc<Self>,
        ctx: &AppCtx,
        dropped: win_chrome::DroppedFile,
    ) {
        match dropped {
            win_chrome::DroppedFile::Video(path) => self.play_local_file(ctx, path),
            win_chrome::DroppedFile::Subtitle(path) => {
                if !*self.playing.lock().unwrap() {
                    ctx.toast("请先播放视频后再拖入外挂字幕文件", true);
                    return;
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(self);
                let name = Path::new(&path)
                    .file_name()
                    .and_then(|s| s.to_str())
                    .unwrap_or("外挂字幕")
                    .to_string();
                std::thread::spawn(move || match c.core.player_add_subtitle(json!({ "url": path })) {
                    Ok(_) => {
                        c.toast(format!("已拖入挂载字幕：{name}"), false);
                        ctrl_bg.refresh_tracks(&c);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            }
            win_chrome::DroppedFile::Danmaku(path) => {
                if !*self.playing.lock().unwrap() {
                    ctx.toast("请先播放视频后再拖入本地弹幕文件", true);
                    return;
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(self);
                let name = Path::new(&path)
                    .file_name()
                    .and_then(|s| s.to_str())
                    .unwrap_or("本地弹幕")
                    .to_string();
                std::thread::spawn(move || match c.core.danmaku_load_local(json!({ "path": path })) {
                    Ok(items) => {
                        ctrl_bg.apply_danmaku_items(&c, items);
                        c.toast(format!("已拖入载入弹幕：{name}"), false);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            }
        }
    }

    /// 播放本机任意视频文件(来自本地文件夹浏览或拖入窗口, UI_PC.md §5.6 & §7.7)。
    pub fn play_local_file(self: &Arc<Self>, ctx: &AppCtx, path: String) {
        if !win_chrome::is_allowed_video_path(&path) {
            ctx.toast("不支持的视频文件格式", true);
            return;
        }
        if !self.is_standalone() {
            let mut spec = PlayerLaunchSpec::from_ctx(ctx, "local_file");
            spec.local_path = path;
            if let Err(e) = spawn_player_window(ctx, &spec) {
                ctx.toast(format!("打开独立播放窗口失败: {e}"), true);
            }
            return;
        }
        let Some(_) = self.prepare_surface(ctx) else {
            return;
        };
        let file_name = Path::new(&path)
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("本地视频")
            .to_string();
        let stem = Path::new(&path)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or(&file_name)
            .to_string();
        let saved_resume = ctx.get_local_progress(&path);
        {
            let mut act = self.active_item.write().unwrap();
            act.item_id.clear();
            act.server.clear();
            act.series_id.clear();
            act.season_id.clear();
            act.sibling_ids.clear();
            act.local_path = path.clone();
        }
        let ov_weak = self.overlay.clone();
        let host_weak = self.host_ui.clone();
        let title_ui = file_name.clone();
        let dm_query_default = stem.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(hw) = host_weak.as_ref().and_then(|w| w.upgrade()) {
                hw.set_window_title(title_ui.clone().into());
            }
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_online_file(title_ui.clone().into());
                ov.set_online_aliases("".into());
                ov.set_online_default(dm_query_default.clone().into());
                ov.set_online_query(dm_query_default.clone().into());
                ov.set_online_language(0);
                ov.set_online_results(Default::default());
                ov.set_online_message("".into());
                ov.set_media_title(title_ui.into());
                ov.set_media_subtitle("本地文件播放".into());
                if !dm_query_default.is_empty() {
                    ov.set_dm_search_input(dm_query_default.into());
                }
            }
        });
        let ctx_bg = ctx.clone();
        let library = self.online.read().unwrap().clone();
        let ctrl_bg = Arc::clone(self);
        self.media_info_reported.store(false, Ordering::Release);
        std::thread::spawn(move || {
            let Some(result) = ctrl_bg.playback_gate.start(&library, || {
                ctx_bg.core.player_play_url(json!({
                    "url": path,
                    "title": file_name,
                    "start_secs": saved_resume,
                }))
            }) else {
                return;
            };
            if let Err(e) = result {
                ctx_bg.toast(e.advice(), true);
                let c2 = ctx_bg.clone();
                let ctrl2 = Arc::clone(&ctrl_bg);
                let _ = slint::invoke_from_event_loop(move || ctrl2.stop(&c2));
                return;
            }
            if saved_resume > 15.0 {
                ctrl_bg.show_resume_prompt(saved_resume);
            }
            std::thread::sleep(Duration::from_millis(400));
            ctrl_bg.refresh_tracks(&ctx_bg);
            // 本地视频也自动按文件名 + 文件大小尝试匹配弹幕
            let mut dm_in = json!({ "title": stem, "file_name": file_name });
            if let Ok(meta) = std::fs::metadata(&path) {
                dm_in["file_size"] = json!(meta.len() as i64);
            }
            if let Ok(items) = ctx_bg.core.danmaku_auto_load(json!({ "input": dm_in })) {
                ctrl_bg.apply_danmaku_items(&ctx_bg, items);
            }
        });
    }

    fn prepare_surface(self: &Arc<Self>, ctx: &AppCtx) -> Option<isize> {
        self.reset_online();
        let parent_hwnd = self.with_host_window(ctx, |win| hwnd_from_slint_window(win)).flatten();
        let Some(parent_hwnd) = parent_hwnd else {
            ctx.toast("无法获取 Win32 窗口句柄", true);
            return None;
        };

        let (
            init_dm_on,
            init_dm_op,
            init_dm_area,
            init_dm_scale,
            init_dm_speed,
            init_dm_top,
            init_dm_bot,
            init_dm_merge,
            init_dm_bold,
            init_dm_heat,
            init_skip_auto,
            init_sub_scale,
            init_sub_pos,
            init_speed,
        ) = if let Some(ui) = ctx.ui.upgrade() {
            (
                ui.get_pref_danmaku_enabled(),
                (ui.get_pref_danmaku_opacity() / 100.0).clamp(0.1, 1.0),
                ui.get_pref_danmaku_area().clamp(0.1, 1.0),
                ui.get_pref_danmaku_scale().clamp(0.2, 4.0),
                ui.get_pref_danmaku_speed().clamp(0.2, 4.0),
                ui.get_pref_danmaku_top_lines().clamp(0, 999),
                ui.get_pref_danmaku_bottom_lines().clamp(0, 999),
                ui.get_pref_danmaku_merge(),
                ui.get_pref_danmaku_bold(),
                ui.get_pref_danmaku_heatmap(),
                ui.get_pref_skip_auto(),
                ui.get_pref_sub_scale().clamp(0.5, 2.0),
                (ui.get_pref_sub_position().round() as i32).clamp(0, 150),
                ui.get_pref_default_speed()
                    .as_str()
                    .trim()
                    .trim_end_matches('x')
                    .parse::<f64>()
                    .unwrap_or(1.0)
                    .clamp(0.25, 4.0),
            )
        } else {
            let prefs = ctx.core.prefs_get_prefs(json!({})).unwrap_or(Value::Null);
            let pb = ctx.core.player_get_playback_prefs(json!({})).unwrap_or(Value::Null);
            let dm = ctx.core.player_get_danmaku_style(json!({})).unwrap_or(Value::Null);
            let sub = ctx.core.player_get_sub_style(json!({})).unwrap_or(Value::Null);
            let dm_on = prefs.get("danmaku_enabled").and_then(Value::as_bool).unwrap_or(false);
            let dm_op = dm.get("opacity").and_then(Value::as_f64).unwrap_or(0.85).clamp(0.1, 1.0) as f32;
            let dm_area = dm.get("area").and_then(Value::as_f64).unwrap_or(0.5).clamp(0.1, 1.0) as f32;
            let dm_scale = dm.get("scale").and_then(Value::as_f64).unwrap_or(1.0).clamp(0.2, 4.0) as f32;
            let dm_speed = dm.get("speed").and_then(Value::as_f64).unwrap_or(1.0).clamp(0.2, 4.0) as f32;
            let dm_top = dm.get("top_lines").and_then(Value::as_i64).unwrap_or(0).clamp(0, 999) as i32;
            let dm_bot = dm.get("bottom_lines").and_then(Value::as_i64).unwrap_or(0).clamp(0, 999) as i32;
            let dm_merge = dm.get("merge").and_then(Value::as_bool).unwrap_or(true);
            let dm_bold = dm.get("bold").and_then(Value::as_bool).unwrap_or(true);
            let dm_heat = dm.get("heatmap").and_then(Value::as_bool).unwrap_or(false);
            let skip_auto = pb.get("skip_auto").and_then(Value::as_bool).unwrap_or(false);
            let sub_scale = sub.get("scale").and_then(Value::as_f64).unwrap_or(1.0).clamp(0.5, 2.0) as f32;
            let sub_pos = sub.get("position").and_then(Value::as_f64).unwrap_or(100.0).round().clamp(0.0, 150.0) as i32;
            let def_speed = pb.get("default_speed").and_then(Value::as_f64).unwrap_or(1.0).clamp(0.25, 4.0);
            (
                dm_on, dm_op, dm_area, dm_scale, dm_speed, dm_top, dm_bot, dm_merge, dm_bold,
                dm_heat, skip_auto, sub_scale, sub_pos, def_speed,
            )
        };
        let skip_key_label = ctx
            .shortcuts
            .read()
            .ok()
            .and_then(|reg| {
                crate::shortcuts::SHORTCUT_DEFS
                    .iter()
                    .find(|d| d.id == "player.skip_segment")
                    .map(|d| format_shortcut_badge(&reg.effective_combo(d)))
            })
            .unwrap_or_else(|| "Enter".into());
        let init_aspect = load_persisted_aspect(&ctx.data_dir);
        *self.danmaku_on.lock().unwrap() = init_dm_on;
        win_chrome::set_keep_awake_on_current_thread(true);

        if let Some(ui) = ctx.ui.upgrade() {
            ui.set_playing_active(true);
        }
        let (w, h) = client_size(parent_hwnd);
        {
            let mut host = self.host.lock().unwrap();
            host.attach(parent_hwnd, &ctx.core, w, h);
        }
        {
            let now = Instant::now();
            let mut ck = self.clock.lock().unwrap_or_else(|e| e.into_inner());
            ck.base_pos = 0.0;
            ck.duration = 0.0;
            ck.paused = false;
            ck.buffering = false;
            ck.speed = init_speed;
            ck.pre_boost_speed = None;
            ck.drift_error = 0.0;
            ck.audio_delay = 0.0;
            ck.sub_delay = 0.0;
            ck.intro_range = None;
            ck.outro_range = None;
            ck.skip_auto = init_skip_auto;
            ck.skip_source.clear();
            ck.skip_has_manual = false;
            ck.intro_auto_skipped = false;
            ck.outro_auto_skipped = false;
            ck.chapters_loaded_dur = 0.0;
            ck.chapters.clear();
            ck.skip_editing_open = false;
            ck.resume_prompt_until = None;
            ck.eof_handled = false;
            ck.updated_at = now;
            ck.last_status_at = now;
            ck.parent_hwnd = parent_hwnd;
            ck.in_top_zone = false;
            ck.in_bottom_zone = false;
            ck.last_top_hover = None;
            ck.last_bottom_hover = None;
            ck.bottom_peek_until = None;
            ck.seek_dragging = false;
            ck.drawer_open = false;
            ck.viewport_w = w as f64;
            ck.viewport_h = h as f64;
            ck.danmaku_area = init_dm_area as f64;
        }
        self.danmaku_rev.fetch_add(1, Ordering::AcqRel);
        let already_looping = {
            let mut pl = self.playing.lock().unwrap();
            let prev = *pl;
            *pl = true;
            prev
        };

        let host_is_max = self
            .with_host_window(ctx, |win| win_chrome::is_maximized(win))
            .unwrap_or(false);
        if let Some(ov) = self.overlay.upgrade() {
            ov.set_media_title("正在缓冲...".into());
            ov.set_media_subtitle("".into());
            ov.set_position_secs(0.0);
            ov.set_buffered_secs(0.0);
            ov.set_buffer_complete(false);
            ov.set_buffering(false);
            ov.set_net_speed_text("".into());
            ov.set_top_bar_visible(false);
            ov.set_bottom_bar_visible(false);
            ov.set_drawer_tab("".into());
            ov.set_is_maximized(host_is_max);
            ov.set_skip_prompt_text("".into());
            ov.set_skip_prompt_key(skip_key_label.into());
            ov.set_skip_auto_mode(init_skip_auto);
            ov.set_skip_source_text("".into());
            ov.set_skip_has_manual(false);
            ov.set_intro_start_secs(0.0);
            ov.set_intro_end_secs(0.0);
            ov.set_intro_window_max(600.0);
            ov.set_intro_range_text("未设置".into());
            ov.set_intro_start_text("00:00".into());
            ov.set_intro_end_text("00:00".into());
            ov.set_outro_start_secs(0.0);
            ov.set_outro_end_secs(0.0);
            ov.set_outro_window_min(0.0);
            ov.set_outro_range_text("未设置".into());
            ov.set_outro_start_text("00:00".into());
            ov.set_outro_end_text("00:00".into());
            ov.set_resume_prompt_text("".into());
            ov.set_boost_active(false);
            ov.set_speed(init_speed as f32);
            ov.set_audio_delay_text("+0.0s".into());
            ov.set_sub_delay_text("+0.0s".into());
            ov.set_sub_scale(init_sub_scale);
            ov.set_sub_position(init_sub_pos);
            ov.set_danmaku_enabled(init_dm_on);
            ov.set_danmaku_opacity(init_dm_op);
            ov.set_danmaku_area(init_dm_area);
            ov.set_danmaku_scale(init_dm_scale);
            ov.set_danmaku_speed(init_dm_speed);
            ov.set_danmaku_top_lines(init_dm_top);
            ov.set_danmaku_bottom_lines(init_dm_bot);
            ov.set_danmaku_merge(init_dm_merge);
            ov.set_danmaku_bold(init_dm_bold);
            ov.set_danmaku_heatmap(init_dm_heat);
            ov.set_danmaku_font_ratio(((40.0 * init_dm_scale as f64) / 1080.0).clamp(0.01, 0.25) as f32);
            ov.set_danmaku_count_text("".into());
            ov.set_danmaku_lines(ModelRc::from(Rc::new(VecModel::<DanmakuLineData>::default())));
            ov.set_active_aspect(init_aspect.clone().into());
            ov.set_chapters(ModelRc::from(Rc::new(VecModel::<ChapterMarkData>::default())));
            let _ = ov.show();
            let vid_hwnd = self.host.lock().unwrap().video_hwnd();
            self.with_host_window(ctx, |win| {
                win_chrome::attach_player_overlay(win, ov.window(), vid_hwnd);
            });
            self.sync_overlay_geometry(parent_hwnd, &ov);
            // 起播后把 Win32 键盘焦点与 Slint FocusScope 同步交到覆盖窗，确保所有播放快捷键即刻生效
            win_chrome::focus_window(ov.window());
            ov.invoke_focus_player();
            self.refresh_shader_level(ctx);
            self.refresh_interp_levels(ctx);
            let mut drop_reg = self.overlay_drop_installed.lock().unwrap();
            if !*drop_reg {
                *drop_reg = true;
                let c_drop = ctx.clone();
                let ctrl_drop = Arc::clone(self);
                win_chrome::install_drop_target(ov.window(), move |dropped| {
                    let c2 = c_drop.clone();
                    let pc2 = Arc::clone(&ctrl_drop);
                    let _ = slint::invoke_from_event_loop(move || {
                        pc2.handle_dropped_file(&c2, dropped);
                    });
                });
            }
        }

        if !already_looping {
            // 按窗口所在显示器的真实刷新率(60/120/144/165/240Hz)自适应帧循环:
            // - 独立 `in_flight` 背压，上一帧 UI 提交未消化前绝不重复洪水塞队列；
            // - 弹幕关闭 / 无活跃弹幕 / 暂停且画面未变时自动降频至 20Hz(50ms) 仅做几何与热区校验；
            // - 复用已有 `VecModel` 原地更新，消除每帧整表销毁重建。
            let ctrl_tick = Arc::clone(self);
            std::thread::spawn(move || {
                let in_flight = Arc::new(AtomicBool::new(false));
                let mut frame_idx: u32 = 0;
                let mut display_hz = win_chrome::monitor_refresh_hz(parent_hwnd);
                let mut last_geo_sync = Instant::now() - Duration::from_millis(100);
                let mut last_dm_was_empty = true;
                let mut last_rendered_pos = f64::NAN;
                let mut last_rendered_rev = u64::MAX;
                let mut last_rendered_vw = 0.0_f64;
                let mut last_rendered_vh = 0.0_f64;
                let mut last_top = false;
                let mut last_bottom = false;

                while *ctrl_tick.playing.lock().unwrap_or_else(|e| e.into_inner()) {
                    let tick_start = Instant::now();
                    frame_idx = frame_idx.wrapping_add(1);
                    if frame_idx % 120 == 0 {
                        display_hz = win_chrome::monitor_refresh_hz(parent_hwnd);
                    }
                    let sync_geo = tick_start.saturating_duration_since(last_geo_sync)
                        >= Duration::from_millis(50);

                    // 20Hz 校验光标是否在顶部/底部热区（即使光标移出窗口也能即时收起顶栏/进度条）
                    let (want_top, want_bottom) = if sync_geo {
                        last_geo_sync = tick_start;
                        ctrl_tick.refresh_cursor_hover_zones()
                    } else {
                        let ck = ctrl_tick.clock.lock().unwrap_or_else(|e| e.into_inner());
                        compute_osd_visibility(&ck, tick_start)
                    };

                    let (now_pos, vw, vh, dm_area, frozen, expire_resume_pill) = {
                        let mut ck = ctrl_tick.clock.lock().unwrap_or_else(|e| e.into_inner());
                        let pos = ck.commit_at(tick_start);
                        let expired = ck
                            .resume_prompt_until
                            .map(|t| tick_start >= t)
                            .unwrap_or(false);
                        if expired {
                            ck.resume_prompt_until = None;
                        }
                        (
                            pos,
                            ck.viewport_w.max(1.0),
                            ck.viewport_h.max(1.0),
                            ck.danmaku_area.clamp(0.1, 1.0),
                            ck.paused || ck.buffering,
                            expired,
                        )
                    };

                    let dm_enabled = *ctrl_tick.danmaku_on.lock().unwrap_or_else(|e| e.into_inner());
                    let cur_rev = ctrl_tick.danmaku_rev.load(Ordering::Acquire);
                    let state_unchanged = frozen
                        && (now_pos - last_rendered_pos).abs() < 1e-4
                        && cur_rev == last_rendered_rev
                        && (vw - last_rendered_vw).abs() < 0.5
                        && (vh - last_rendered_vh).abs() < 0.5;

                    let (dm_update, dm_active_motion, next_dm_empty): (
                        Option<Vec<DanmakuLineData>>,
                        bool,
                        bool,
                    ) = if !dm_enabled {
                        if last_dm_was_empty {
                            (None, false, true)
                        } else {
                            (Some(Vec::new()), false, true)
                        }
                    } else if state_unchanged {
                        (None, false, last_dm_was_empty)
                    } else {
                        let layout = ctrl_tick.danmaku.read().unwrap_or_else(|e| e.into_inner());
                        if layout.items.is_empty() {
                            if last_dm_was_empty {
                                (None, false, true)
                            } else {
                                (Some(Vec::new()), false, true)
                            }
                        } else {
                            let sy = vh / layout.res_y.max(1.0);
                            let lane_px = layout.lane_height * sy;
                            let roll_y_limit = vh * dm_area + 1.0;
                            let lines: Vec<DanmakuLineData> = layout
                                .active_at(now_pos, vw, vh)
                                .into_iter()
                                .filter(|(_, y, it)| it.mode != 1 || *y + lane_px <= roll_y_limit)
                                .take(90)
                                .map(|(x, y, it)| DanmakuLineData {
                                    text: SharedString::from(it.text.as_str()),
                                    x_frac: (x / vw) as f32,
                                    row: ((y / vh).clamp(0.0, 1.0) * 10000.0).round() as i32,
                                    color: Color::from_rgb_u8(
                                        ((it.color >> 16) & 0xFF) as u8,
                                        ((it.color >> 8) & 0xFF) as u8,
                                        (it.color & 0xFF) as u8,
                                    ),
                                })
                                .collect();
                            if lines.is_empty() {
                                if last_dm_was_empty {
                                    (None, false, true)
                                } else {
                                    (Some(Vec::new()), false, true)
                                }
                            } else {
                                (Some(lines), !frozen, false)
                            }
                        }
                    };

                    let osd_changed = want_top != last_top || want_bottom != last_bottom;
                    let need_ui_dispatch =
                        sync_geo || osd_changed || expire_resume_pill || dm_update.is_some();

                    if need_ui_dispatch
                        && in_flight
                            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
                            .is_ok()
                    {
                        let dispatched_dm = dm_update.is_some();
                        let ov_weak = ctrl_tick.overlay.clone();
                        let ctrl_inner = Arc::clone(&ctrl_tick);
                        let in_flight_done = Arc::clone(&in_flight);
                        let queued = slint::invoke_from_event_loop(move || {
                            struct FlagGuard(Arc<AtomicBool>);
                            impl Drop for FlagGuard {
                                fn drop(&mut self) {
                                    self.0.store(false, Ordering::Release);
                                }
                            }
                            let _guard = FlagGuard(in_flight_done);

                            if let Some(ov) = ov_weak.upgrade() {
                                if sync_geo {
                                    ctrl_inner.sync_overlay_geometry(parent_hwnd, &ov);
                                }
                                if ov.get_top_bar_visible() != want_top {
                                    ov.set_top_bar_visible(want_top);
                                }
                                if ov.get_bottom_bar_visible() != want_bottom {
                                    ov.set_bottom_bar_visible(want_bottom);
                                }
                                if expire_resume_pill {
                                    ov.set_resume_prompt_text("".into());
                                }
                                if let Some(lines) = dm_update {
                                    let model = ov.get_danmaku_lines();
                                    if let Some(vm) =
                                        model.as_any().downcast_ref::<VecModel<DanmakuLineData>>()
                                    {
                                        let old_len = vm.row_count();
                                        let new_len = lines.len();
                                        let common = old_len.min(new_len);
                                        for (i, item) in lines.into_iter().enumerate() {
                                            if i < common {
                                                vm.set_row_data(i, item);
                                            } else {
                                                vm.push(item);
                                            }
                                        }
                                        while vm.row_count() > new_len {
                                            vm.remove(vm.row_count() - 1);
                                        }
                                    } else {
                                        ov.set_danmaku_lines(ModelRc::from(Rc::new(
                                            VecModel::from(lines),
                                        )));
                                    }
                                }
                            }
                        });
                        if queued.is_err() {
                            in_flight.store(false, Ordering::Release);
                        } else {
                            last_top = want_top;
                            last_bottom = want_bottom;
                            if dispatched_dm || next_dm_empty {
                                last_dm_was_empty = next_dm_empty;
                                last_rendered_pos = now_pos;
                                last_rendered_rev = cur_rev;
                                last_rendered_vw = vw;
                                last_rendered_vh = vh;
                            }
                        }
                    } else if !need_ui_dispatch && next_dm_empty {
                        last_dm_was_empty = true;
                        last_rendered_pos = now_pos;
                        last_rendered_rev = cur_rev;
                        last_rendered_vw = vw;
                        last_rendered_vh = vh;
                    }

                    let target_interval = if dm_active_motion {
                        Duration::from_micros(
                            (1_000_000.0 / display_hz.clamp(30.0, 240.0)).round() as u64,
                        )
                    } else {
                        Duration::from_millis(50)
                    };
                    let elapsed = tick_start.elapsed();
                    if target_interval > elapsed {
                        std::thread::sleep(target_interval - elapsed);
                    }
                }
            });
        }

        Some(parent_hwnd)
    }

    fn relayout_danmaku(&self, ctx: &AppCtx) {
        if let Ok(layout_json) = ctx.core.player_danmaku_layout(json!({})) {
            if let Some(parsed) = DanmakuLayout::from_json(&layout_json) {
                let font_ratio = parsed.font_ratio();
                let bold = parsed.bold;
                let opacity = parsed.opacity.clamp(0.1, 1.0) as f32;
                *self.danmaku.write().unwrap_or_else(|e| e.into_inner()) = parsed;
                self.danmaku_rev.fetch_add(1, Ordering::AcqRel);
                let ov_weak = self.overlay.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ov) = ov_weak.upgrade() {
                        ov.set_danmaku_font_ratio(font_ratio);
                        ov.set_danmaku_bold(bold);
                        ov.set_danmaku_opacity(opacity);
                    }
                });
            }
        }
    }

    fn apply_danmaku_items(&self, ctx: &AppCtx, items: Value) {
        let count = items.as_array().map(|a| a.len()).unwrap_or(0);
        let _ = ctx.core.player_danmaku_set(json!({ "items": items }));
        self.relayout_danmaku(ctx);
        let ov_weak = self.overlay.clone();
        let msg = if count > 0 {
            format!("当前已载入 {count} 条弹幕")
        } else {
            String::new()
        };
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_danmaku_count_text(msg.into());
            }
        });
    }

    fn sync_skip_ui_to_overlay(&self, ov: &PlayerOverlayWindow) {
        let (dur, intro, outro, skip_auto, source, has_manual) = {
            let ck = self.clock.lock().unwrap();
            (
                ck.duration,
                ck.intro_range,
                ck.outro_range,
                ck.skip_auto,
                ck.skip_source.clone(),
                ck.skip_has_manual,
            )
        };
        let (is, ie) = intro.unwrap_or((0.0, 0.0));
        let intro_wmax = skip_intro_window_max(dur, ie);
        let (os, oe) = outro.unwrap_or_else(|| if dur > 0.0 { (dur, dur) } else { (0.0, 0.0) });
        let outro_wmin = skip_outro_window_min(dur, if outro.is_some() { os } else { 0.0 });

        ov.set_skip_auto_mode(skip_auto);
        ov.set_skip_source_text(source.into());
        ov.set_skip_has_manual(has_manual);
        ov.set_intro_window_max(intro_wmax as f32);
        ov.set_intro_start_secs(is.clamp(0.0, intro_wmax) as f32);
        ov.set_intro_end_secs(ie.clamp(0.0, intro_wmax) as f32);
        ov.set_intro_start_text(fmt_time(is).into());
        ov.set_intro_end_text(fmt_time(ie).into());
        ov.set_intro_range_text(format_intro_range_label(is, ie).into());

        ov.set_outro_window_min(outro_wmin as f32);
        let max_o = if dur > 0.0 { dur } else { outro_wmin + 1.0 };
        ov.set_outro_start_secs(os.clamp(outro_wmin, max_o) as f32);
        ov.set_outro_end_secs(oe.clamp(outro_wmin, max_o) as f32);
        ov.set_outro_start_text(fmt_time(os).into());
        ov.set_outro_end_text(fmt_time(oe).into());
        ov.set_outro_range_text(format_outro_range_label(os, oe, dur).into());
    }

    fn save_manual_skip_update(
        self: &Arc<Self>,
        ctx: &AppCtx,
        kind: &str,
        updated: Option<(f64, f64)>,
    ) {
        let item_id = self.active_item.read().unwrap().item_id.clone();
        if item_id.is_empty() {
            return;
        }
        let (dur, next_intro, next_outro) = {
            let mut ck = self.clock.lock().unwrap();
            if kind == "intro" {
                ck.intro_range = updated;
            } else {
                ck.outro_range = updated;
            }
            let has_any = ck.intro_range.is_some() || ck.outro_range.is_some();
            ck.skip_has_manual = has_any;
            ck.skip_source = if has_any { "手动设定".into() } else { String::new() };
            (ck.duration, ck.intro_range, ck.outro_range)
        };
        if let Some(ov) = self.overlay.upgrade() {
            self.sync_skip_ui_to_overlay(&ov);
        }

        let (is, ie) = next_intro.unwrap_or((0.0, 0.0));
        let (os, oe) = next_outro.unwrap_or((0.0, 0.0));
        // 片尾同时以「距本集结尾的起止偏移(outro_len / outro_tail)」保存，保证同剧集不同时长自动对齐且保留结尾预告
        let (outro_len, outro_tail) = if oe > os + 0.5 && dur > os {
            ((dur - os).max(0.0), (dur - oe).max(0.0))
        } else {
            (0.0, 0.0)
        };

        let c = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        let kind_owned = kind.to_string();
        std::thread::spawn(move || {
            let payload = json!({
                "item_id": item_id,
                "intro_start": is,
                "intro_end": ie,
                "outro_start": os,
                "outro_end": oe,
                "outro_len": outro_len,
                "outro_tail": outro_tail,
            });
            match c.core.player_set_skip_range(payload) {
                Ok(_) => {
                    let msg = match (kind_owned.as_str(), updated) {
                        ("intro", Some((s, e))) if s >= 3.0 => format!(
                            "已保存片头 {} ~ {}（保留开头 {}）",
                            fmt_time(s),
                            fmt_time(e),
                            fmt_time(s)
                        ),
                        ("intro", Some((s, e))) => {
                            format!("已保存片头 {} ~ {}", fmt_time(s), fmt_time(e))
                        }
                        ("intro", None) => "已清除片头区间".into(),
                        ("outro", Some((s, e))) if dur > 0.0 && e < dur - 5.0 => format!(
                            "已保存片尾 {} ~ {}（保留预告 {}）",
                            fmt_time(s),
                            fmt_time(e),
                            fmt_time(dur - e)
                        ),
                        ("outro", Some((s, e))) => {
                            format!("已保存片尾 {} ~ {}（播至片尾切下一集）", fmt_time(s), fmt_time(e))
                        }
                        ("outro", None) => "已清除片尾区间".into(),
                        _ => "已更新片头片尾区间".into(),
                    };
                    c.toast(msg, false);
                    if next_intro.is_none() && next_outro.is_none() {
                        ctrl_bg.load_chapters(&c, &item_id, dur);
                    }
                }
                Err(e) => {
                    c.toast(e.advice(), true);
                }
            }
        });
    }

    fn execute_skip_now(self: &Arc<Self>, ctx: &AppCtx) {
        let has_next_ep = {
            let act = self.active_item.read().unwrap();
            act.sibling_ids
                .iter()
                .position(|id| id == &act.item_id)
                .and_then(|p| act.sibling_ids.get(p + 1))
                .is_some()
        };
        let action = {
            let mut ck = self.clock.lock().unwrap();
            let (act, _) = decide_skip_action(
                ck.base_pos,
                ck.duration,
                ck.intro_range,
                ck.outro_range,
                has_next_ep,
            );
            match act {
                Some(SkipAction::SeekIntro(_, _)) => ck.intro_auto_skipped = true,
                Some(SkipAction::SeekOutroPreview(_, _) | SkipAction::NextEpisodeOutro) => {
                    ck.outro_auto_skipped = true;
                }
                None => {}
            }
            act
        };
        if let Some(act) = action {
            self.perform_skip_action(ctx, act, false);
        }
    }

    fn perform_skip_action(self: &Arc<Self>, ctx: &AppCtx, action: SkipAction, is_auto: bool) {
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_skip_prompt_text("".into());
            }
        });
        match action {
            SkipAction::SeekIntro(s, e) => {
                let c = ctx.clone();
                let msg = if is_auto {
                    format!("已自动跳过片头（{} → {}）", fmt_time(s), fmt_time(e))
                } else {
                    format!("已跳过片头（→ {}）", fmt_time(e))
                };
                c.toast(msg, false);
                std::thread::spawn(move || {
                    let _ = c.core.player_seek(json!({ "pos": e }));
                });
            }
            SkipAction::SeekOutroPreview(_s, e) => {
                let c = ctx.clone();
                let dur = self.clock.lock().unwrap().duration;
                let has_preview = dur > 0.0 && e < dur - 5.0;
                let msg = match (is_auto, has_preview) {
                    (true, true) => format!("已自动跳过片尾，保留结尾预告（→ {}）", fmt_time(e)),
                    (false, true) => format!("已跳过片尾，继续播放结尾预告（→ {}）", fmt_time(e)),
                    (true, false) => "已自动跳过片尾".into(),
                    (false, false) => "已跳过片尾".into(),
                };
                c.toast(msg, false);
                std::thread::spawn(move || {
                    let _ = c.core.player_seek(json!({ "pos": e }));
                });
            }
            SkipAction::NextEpisodeOutro => {
                let next_id = {
                    let act = self.active_item.read().unwrap();
                    act.sibling_ids
                        .iter()
                        .position(|id| id == &act.item_id)
                        .and_then(|p| act.sibling_ids.get(p + 1).cloned())
                };
                if let Some(nid) = next_id {
                    ctx.toast(
                        if is_auto {
                            "已自动跳过片尾，切换下一集"
                        } else {
                            "已跳过片尾，正在播放下一集"
                        },
                        false,
                    );
                    let c2 = ctx.clone();
                    let ctrl2 = Arc::clone(self);
                    let _ = slint::invoke_from_event_loop(move || {
                        ctrl2.play_item(&c2, nid);
                    });
                }
            }
        }
    }

    fn load_chapters(self: &Arc<Self>, ctx: &AppCtx, item_id: &str, runtime_secs: f64) {
        let Ok(ch) = ctx.core.player_chapter_info(json!({
            "item_id": item_id,
            "runtime_secs": runtime_secs,
        })) else {
            return;
        };
        // 防串集：网络查在线片头库期间若用户已切集，丢弃旧结果
        if self.active_item.read().unwrap().item_id != item_id {
            return;
        }
        let intro = ch.get("intro").and_then(|o| {
            let s = o.get("start").and_then(Value::as_f64)?;
            let e = o.get("end").and_then(Value::as_f64)?;
            if e > s { Some((s, e)) } else { None }
        });
        let outro = ch.get("outro").and_then(|o| {
            let s = o.get("start").and_then(Value::as_f64)?;
            let e = o.get("end").and_then(Value::as_f64)?;
            if e > s { Some((s, e)) } else { None }
        });
        let skip_auto = ch.get("skip_auto").and_then(Value::as_bool);
        let skip_source = str_field(&ch, "skip_source");
        let has_manual = ch.get("has_manual_skip").and_then(Value::as_bool).unwrap_or(false);
        {
            let mut ck = self.clock.lock().unwrap();
            ck.intro_range = intro;
            ck.outro_range = outro;
            if let Some(auto) = skip_auto {
                ck.skip_auto = auto;
            }
            ck.skip_source = skip_source;
            ck.skip_has_manual = has_manual;
            if runtime_secs > 1.0 {
                if ck.duration <= 1.0 {
                    ck.duration = runtime_secs;
                }
                ck.chapters_loaded_dur = runtime_secs;
            }
        }
        let mut marks = Vec::new();
        let mut chapter_index: Vec<(f64, String)> = Vec::new();
        if runtime_secs > 0.0 {
            if let Some(arr) = ch.get("chapters").and_then(Value::as_array) {
                for c in arr {
                    let start = c.get("start_secs").and_then(Value::as_f64).unwrap_or(0.0);
                    let title = str_field(c, "name");
                    if !title.is_empty() && start >= 0.0 && start < runtime_secs {
                        chapter_index.push((start, title.clone()));
                    }
                    if start > 1.0 && start < runtime_secs {
                        marks.push(ChapterMarkData {
                            title: SharedString::from(title),
                            start_frac: (start / runtime_secs).clamp(0.0, 1.0) as f32,
                            start_secs: start as f32,
                        });
                    }
                }
            }
        }
        chapter_index.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(std::cmp::Ordering::Equal));
        {
            let mut ck = self.clock.lock().unwrap();
            ck.chapters = chapter_index;
        }
        let ov_weak = self.overlay.clone();
        let ctrl_sync = Arc::clone(self);
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_chapters(ModelRc::from(Rc::new(VecModel::from(marks))));
                ctrl_sync.sync_skip_ui_to_overlay(&ov);
            }
        });
    }

    fn load_versions(
        &self,
        ctx: &AppCtx,
        sess: &crate::core::Session,
        item_id: &str,
        selected_ms: &str,
    ) {
        let Ok(v) = ctx
            .core
            .emby_item_media(sess.to_args_with(json!({ "item_id": item_id })))
        else {
            return;
        };
        let Some(arr) = v
            .as_array()
            .or_else(|| v.get("sources").and_then(Value::as_array))
        else {
            return;
        };
        let mut items: Vec<(i64, StreamChoiceData)> = arr
            .iter()
            .map(|s| {
                let id = str_field(s, "id");
                let name = str_field(s, "name");
                let pref = s.get("preferred").and_then(Value::as_bool).unwrap_or(false);
                let active = if !selected_ms.is_empty() {
                    id == selected_ms
                } else {
                    pref
                };
                let container = str_field(s, "container").to_lowercase();
                let bitrate = s.get("bitrate").and_then(Value::as_i64).unwrap_or(0);
                let size_bytes = s.get("size_bytes").and_then(Value::as_f64).unwrap_or(0.0);
                let sublabel = format_version_sublabel(&container, bitrate, size_bytes);
                (
                    bitrate,
                    StreamChoiceData {
                        id: SharedString::from(id),
                        label: SharedString::from(name),
                        sublabel: SharedString::from(sublabel),
                        active,
                    },
                )
            })
            .collect();
        // 按码率降序排列（画质优先），同码率保持后端返回顺序；重复线路保留并列不合并（R-0012）
        items.sort_by(|a, b| b.0.cmp(&a.0));
        let rows: Vec<StreamChoiceData> = items.into_iter().map(|(_, row)| row).collect();
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_version_choices(ModelRc::from(Rc::new(VecModel::from(rows))));
            }
        });
    }

    fn load_episode_drawer(
        &self,
        ctx: &AppCtx,
        sess: &crate::core::Session,
        parent_id: &str,
        current_id: &str,
    ) {
        // 分页拉满全季分集（最多 2000 集），彻底解决超长剧集 40 集截断和自动连播中断问题
        let arr = super::fetch_all_season_episodes(ctx, sess, parent_id);
        if arr.is_empty() {
            return;
        }
        let mut ids = Vec::with_capacity(arr.len());
        let mut dtos: Vec<(String, String, String, String, bool, bool)> = Vec::with_capacity(arr.len());
        let mut urls = Vec::new();
        let mut cur_idx: usize = 0;
        for (i, ep) in arr.iter().enumerate() {
            let id = str_field(ep, "id");
            ids.push(id.clone());
            let s_no = ep.get("season_no").and_then(Value::as_i64);
            let e_no = ep.get("episode_no").and_then(Value::as_i64);
            let idx_label = match (s_no, e_no) {
                (Some(s), Some(e)) => format!("S{s}E{e}"),
                (None, Some(e)) => format!("E{e:02}"),
                _ => format!("EP{}", i + 1),
            };
            let runtime = ep.get("runtime_secs").and_then(Value::as_f64).unwrap_or(0.0);
            let mins = (runtime / 60.0).round() as i64;
            let dur = if mins > 0 { format!("{mins} 分钟") } else { String::new() };
            let played = ep.get("played").and_then(Value::as_bool).unwrap_or(false);
            let cur = id == current_id;
            if cur {
                cur_idx = i;
            }
            let direct_ep_poster = str_field(ep, "poster_url");
            if !direct_ep_poster.is_empty() {
                urls.push((i, direct_ep_poster));
            } else if ep.get("has_primary").and_then(Value::as_bool).unwrap_or(true) {
                urls.push((i, images::emby_image_url(&sess.server, &id, "Primary")));
            }
            dtos.push((id, idx_label, str_field(ep, "name"), dur, played, cur));
        }
        // 长剧集优先按距离当前集由近及远加载封面缩略图，兼顾秒开与带宽
        urls.sort_by_key(|(idx, _)| idx.abs_diff(cur_idx));
        urls.truncate(80);
        {
            let mut act = self.active_item.write().unwrap();
            act.sibling_ids = ids;
        }
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                let rows: Vec<EpisodeItemData> = dtos
                    .into_iter()
                    .map(|(id, idx_label, name, dur, played, current)| EpisodeItemData {
                        id: SharedString::from(id),
                        index_label: SharedString::from(idx_label),
                        name: SharedString::from(name),
                        overview: SharedString::new(),
                        duration: SharedString::from(dur),
                        progress: 0.0,
                        played,
                        current,
                        thumb: Image::default(),
                        has_thumb: false,
                    })
                    .collect();
                ov.set_drawer_episodes(ModelRc::from(Rc::new(VecModel::from(rows))));
            }
        });
        let ov_w = self.overlay.clone();
        images::batch_load_for_indices_scoped(
            &ctx.core,
            images::Scope::Global,
            images::Priority::Normal,
            urls,
            180,
            move |idx, dec| {
            let ov_w = ov_w.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_w.upgrade() {
                    let model = ov.get_drawer_episodes();
                    if let Some(vm) = model.as_any().downcast_ref::<VecModel<EpisodeItemData>>() {
                        if let Some(mut row) = vm.row_data(idx) {
                            row.thumb = dec.to_slint();
                            row.has_thumb = true;
                            vm.set_row_data(idx, row);
                        }
                    }
                }
            });
        });
    }

    /// #68: 多 CD / 多分段电影装入播放器的选集/分段抽屉与连播队列。
    fn load_parts_drawer(
        &self,
        ctx: &AppCtx,
        sess: &crate::core::Session,
        parts: &[Value],
        current_id: &str,
    ) {
        let mut ids = Vec::with_capacity(parts.len());
        let mut dtos: Vec<(String, String, String, String, bool, bool)> =
            Vec::with_capacity(parts.len());
        let mut urls = Vec::new();
        for (i, part) in parts.iter().enumerate() {
            let id = str_field(part, "id");
            ids.push(id.clone());
            let p_no = part
                .get("episode_no")
                .and_then(Value::as_i64)
                .unwrap_or((i + 1) as i64);
            let idx_label = format!("CD {p_no}");
            let name = {
                let raw = str_field(part, "name");
                if raw.is_empty() { idx_label.clone() } else { raw }
            };
            let runtime = part.get("runtime_secs").and_then(Value::as_f64).unwrap_or(0.0);
            let mins = (runtime / 60.0).round() as i64;
            let dur = if mins > 0 { format!("{mins} 分钟") } else { String::new() };
            let played = part.get("played").and_then(Value::as_bool).unwrap_or(false);
            let cur = id == current_id;
            if part.get("has_primary").and_then(Value::as_bool).unwrap_or(true) {
                urls.push((i, images::emby_image_url(&sess.server, &id, "Primary")));
            }
            dtos.push((id, idx_label, name, dur, played, cur));
        }
        {
            let mut act = self.active_item.write().unwrap();
            act.sibling_ids = ids;
        }
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                let rows: Vec<EpisodeItemData> = dtos
                    .into_iter()
                    .map(|(id, idx_label, name, dur, played, current)| EpisodeItemData {
                        id: SharedString::from(id),
                        index_label: SharedString::from(idx_label),
                        name: SharedString::from(name),
                        overview: SharedString::new(),
                        duration: SharedString::from(dur),
                        progress: 0.0,
                        played,
                        current,
                        thumb: Image::default(),
                        has_thumb: false,
                    })
                    .collect();
                ov.set_drawer_episodes(ModelRc::from(Rc::new(VecModel::from(rows))));
            }
        });
        let ov_w = self.overlay.clone();
        images::batch_load_for_indices_scoped(
            &ctx.core,
            images::Scope::Global,
            images::Priority::Normal,
            urls,
            180,
            move |idx, dec| {
                let ov_w = ov_w.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ov) = ov_w.upgrade() {
                        let model = ov.get_drawer_episodes();
                        if let Some(vm) = model.as_any().downcast_ref::<VecModel<EpisodeItemData>>() {
                            if let Some(mut row) = vm.row_data(idx) {
                                row.thumb = dec.to_slint();
                                row.has_thumb = true;
                                vm.set_row_data(idx, row);
                            }
                        }
                    }
                });
            },
        );
    }

    /// 仅加载当前服务器线路列表（不自动测速；复用已有测速结果，否则显示「未测速」）。
    fn refresh_lines_list(&self, ctx: &AppCtx) {
        self.load_lines_internal(ctx, false);
    }

    /// 手动点击「测试延迟」按钮时并发探测当前服务器所有线路延迟。
    fn probe_lines_now(&self, ctx: &AppCtx) {
        self.load_lines_internal(ctx, true);
    }

    fn load_lines_internal(&self, ctx: &AppCtx, run_probe: bool) {
        let Some(sess) = ctx.current_session() else {
            return;
        };
        let c = ctx.clone();
        let ov_weak = self.overlay.clone();
        std::thread::spawn(move || {
            let Ok(list) = c.core.account_list_accounts(json!({})) else {
                return;
            };
            let mut items = Vec::new();
            let mut matched_server_id = sess.canonical_server().to_string();
            if let Some(arr) = list.as_array() {
                let canon_norm = sess.canonical_server().trim_end_matches('/');
                let srv_norm = sess.server.trim_end_matches('/');
                let matched_acc = arr
                    .iter()
                    .find(|acc| {
                        let a_srv = str_field(acc, "server");
                        let a_norm = a_srv.trim_end_matches('/');
                        if a_norm == canon_norm || a_norm == srv_norm {
                            return true;
                        }
                        acc.get("lines")
                            .and_then(Value::as_array)
                            .map(|ls| {
                                ls.iter().any(|l| {
                                    str_field(l, "url").trim_end_matches('/') == srv_norm
                                })
                            })
                            .unwrap_or(false)
                    })
                    .or_else(|| {
                        arr.iter()
                            .find(|acc| acc.get("active").and_then(Value::as_bool).unwrap_or(false))
                    });

                let (init_txt, init_tier) = if run_probe {
                    ("测速中...", "pending")
                } else {
                    ("未测速", "idle")
                };

                if let Some(acc) = matched_acc {
                    let a_srv = str_field(acc, "server");
                    if !a_srv.is_empty() {
                        matched_server_id = a_srv;
                    }
                    let act = acc.get("active_line").and_then(Value::as_i64).unwrap_or(0) as usize;
                    if let Some(lines) = acc.get("lines").and_then(Value::as_array) {
                        for (idx, l) in lines.iter().enumerate() {
                            let n = str_field(l, "name");
                            items.push(ServerLineItem {
                                index: idx as i32,
                                name: SharedString::from(if n.is_empty() {
                                    format!("线路 {}", idx + 1)
                                } else {
                                    n
                                }),
                                url: SharedString::new(),
                                latency_text: SharedString::from(init_txt),
                                latency_tier: SharedString::from(init_tier),
                                active: idx == act,
                            });
                        }
                    }
                    if items.is_empty() {
                        items.push(ServerLineItem {
                            index: 0,
                            name: SharedString::from("主线路"),
                            url: SharedString::new(),
                            latency_text: SharedString::from(init_txt),
                            latency_tier: SharedString::from(init_tier),
                            active: true,
                        });
                    }
                }
            }
            let cnt = items.len();
            let ov_w = ov_weak.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_w.upgrade() {
                    if !run_probe {
                        // 非测速模式下，若之前已经测过且线路数一致，保留已测出的延迟结果
                        let prev = ov.get_drawer_lines();
                        if prev.row_count() == items.len() {
                            for (i, it) in items.iter_mut().enumerate() {
                                if let Some(old) = prev.row_data(i) {
                                    if old.name == it.name
                                        && old.latency_tier.as_str() != "idle"
                                        && old.latency_tier.as_str() != "pending"
                                    {
                                        it.latency_text = old.latency_text;
                                        it.latency_tier = old.latency_tier;
                                    }
                                }
                            }
                        }
                    }
                    ov.set_drawer_lines(ModelRc::from(Rc::new(VecModel::from(items))));
                }
            });
            if !run_probe {
                return;
            }
            for idx in 0..cnt {
                let c2 = c.clone();
                let srv = matched_server_id.clone();
                let ov_w2 = ov_weak.clone();
                std::thread::spawn(move || {
                    let (txt, tier) = match c2.core.account_probe_line(json!({
                        "server_id": srv,
                        "index": idx,
                    })) {
                        Ok(v) => match v.get("ms").and_then(Value::as_i64) {
                            Some(ms) => {
                                let t = if ms < 150 { "good" } else if ms < 400 { "mid" } else { "slow" };
                                (format!("{ms} ms"), t.to_string())
                            }
                            None => ("—".into(), "dead".into()),
                        },
                        Err(_) => ("—".into(), "dead".into()),
                    };
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ov) = ov_w2.upgrade() {
                            let model = ov.get_drawer_lines();
                            if let Some(vm) = model.as_any().downcast_ref::<VecModel<ServerLineItem>>() {
                                if let Some(mut r) = vm.row_data(idx) {
                                    r.latency_text = SharedString::from(txt);
                                    r.latency_tier = SharedString::from(tier);
                                    vm.set_row_data(idx, r);
                                }
                            }
                        }
                    });
                });
            }
        });
    }

    pub fn refresh_shader_level(&self, ctx: &AppCtx) {
        let c = ctx.clone();
        let ov_weak = self.overlay.clone();
        std::thread::spawn(move || {
            let Ok(v) = c.core.player_shader_levels(json!({})) else {
                return;
            };
            let mut active = "off".to_string();
            let mut arnet_rows = Vec::new();
            if let Some(arr) = v.as_array() {
                for it in arr {
                    let id = str_field(it, "id");
                    let name = str_field(it, "name");
                    let group = str_field(it, "group");
                    let selected = it.get("selected").and_then(Value::as_bool).unwrap_or(false);
                    if selected && !id.is_empty() {
                        active = id.clone();
                    }
                    if id != "off" && group != "Anime4K" && !id.starts_with("ak_") {
                        let subtitle = super::settings::shader_subtitle_for(&id).to_string();
                        arnet_rows.push(ShaderLevelData {
                            id: SharedString::from(id),
                            name: SharedString::from(name),
                            subtitle: SharedString::from(subtitle),
                            group: SharedString::from(group),
                            selected,
                        });
                    }
                }
            }
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_active_shader(active.into());
                    ov.set_drawer_arnet_levels(ModelRc::from(Rc::new(VecModel::from(arnet_rows))));
                }
            });
        });
    }

    pub fn refresh_interp_levels(&self, ctx: &AppCtx) {
        let c = ctx.clone();
        let ov_weak = self.overlay.clone();
        std::thread::spawn(move || {
            let Ok(st) = c.core.player_interp_levels(json!({})) else {
                return;
            };
            let mut rows = Vec::new();
            if let Some(arr) = st.get("levels").and_then(Value::as_array) {
                for lv in arr {
                    let id = str_field(lv, "id");
                    let requires_runtime = id != "off" && id != "mpv_smooth";
                    rows.push(InterpLevelData {
                        id: SharedString::from(id),
                        name: SharedString::from(str_field(lv, "name")),
                        group: SharedString::from(str_field(lv, "group")),
                        note: SharedString::from(str_field(lv, "note")),
                        selected: lv.get("selected").and_then(Value::as_bool).unwrap_or(false),
                        requires_runtime,
                    });
                }
            }
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_drawer_interp_levels(ModelRc::from(Rc::new(VecModel::from(rows))));
                }
            });
        });
    }

    fn show_resume_prompt(&self, secs: f64) {
        let label = format!("已从 {} 续播", fmt_time(secs));
        {
            let mut ck = self.clock.lock().unwrap();
            ck.resume_prompt_until = Some(Instant::now() + Duration::from_secs(7));
        }
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_resume_prompt_text(label.into());
            }
        });
    }

    fn remember_manual_track(&self, kind: &str, track_id: &str) {
        let Some(scope) = self.active_item.read().ok().and_then(|a| a.season_scope()) else {
            return;
        };
        let sig = if track_id.is_empty() || track_id == "no" {
            TrackSig {
                lang: String::new(),
                title: String::new(),
                disabled: true,
            }
        } else {
            let match_kind = if kind == "secondary_sub" { "sub" } else { kind };
            let rec = self.last_tracks.read().ok().and_then(|list| {
                list.iter()
                    .find(|t| t.kind == match_kind && t.id == track_id)
                    .cloned()
            });
            let Some(r) = rec else {
                return;
            };
            TrackSig {
                lang: r.lang,
                title: r.title,
                disabled: false,
            }
        };
        if let Ok(mut map) = self.season_tracks.write() {
            let entry = map.entry(scope).or_default();
            match kind {
                "audio" => entry.audio = Some(sig),
                "sub" => entry.sub = Some(sig),
                "secondary_sub" => entry.secondary_sub = Some(sig),
                _ => {}
            }
        }
    }

    fn apply_remembered_season_tracks(&self, ctx: &AppCtx) {
        let Some(scope) = self.active_item.read().ok().and_then(|a| a.season_scope()) else {
            return;
        };
        let pref = self
            .season_tracks
            .read()
            .ok()
            .and_then(|m| m.get(&scope).cloned());
        let Some(pref) = pref else {
            return;
        };
        let tracks = self
            .last_tracks
            .read()
            .ok()
            .map(|v| v.clone())
            .unwrap_or_default();
        let find_match = |kind: &str, sig: &TrackSig| -> Option<String> {
            if sig.disabled {
                return Some("no".to_string());
            }
            // 优先语言+标题全匹配，再退到标题匹配，最后语言匹配
            if !sig.lang.is_empty() && !sig.title.is_empty() {
                if let Some(t) = tracks
                    .iter()
                    .find(|t| t.kind == kind && t.lang == sig.lang && t.title == sig.title)
                {
                    return Some(t.id.clone());
                }
            }
            if !sig.title.is_empty() {
                if let Some(t) = tracks.iter().find(|t| t.kind == kind && t.title == sig.title) {
                    return Some(t.id.clone());
                }
            }
            if !sig.lang.is_empty() {
                if let Some(t) = tracks.iter().find(|t| t.kind == kind && t.lang == sig.lang) {
                    return Some(t.id.clone());
                }
            }
            None
        };

        let mut changed = false;
        if let Some(ref sig) = pref.audio {
            if let Some(id) = find_match("audio", sig) {
                let _ = ctx.core.player_set_track(json!({ "kind": "audio", "id": id }));
                changed = true;
            }
        }
        if let Some(ref sig) = pref.sub {
            if let Some(id) = find_match("sub", sig) {
                let _ = ctx.core.player_set_track(json!({ "kind": "sub", "id": id }));
                changed = true;
            }
        }
        if let Some(ref sig) = pref.secondary_sub {
            if let Some(id) = find_match("sub", sig) {
                let _ = ctx.core.player_set_secondary_sub(json!({ "id": id }));
                let ov_weak = self.overlay.clone();
                let id_ui = id.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ov) = ov_weak.upgrade() {
                        ov.set_active_secondary_sub(id_ui.into());
                    }
                });
            }
        }
        if changed {
            self.refresh_tracks(ctx);
        }
    }

    fn apply_ai_translate_status(&self, st: &Value) {
        let state = str_field(st, "state");
        let pct = st.get("percent").and_then(Value::as_f64).unwrap_or(0.0) as f32;
        let msg = str_field(st, "message");
        let style = st.get("style_preset").and_then(Value::as_i64).unwrap_or(0) as i32;
        let layout = str_field(st, "layout_order");
        let force = st.get("force_style").and_then(Value::as_bool);
        let can_export = st.get("can_export").and_then(Value::as_bool).unwrap_or(false);

        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                if !state.is_empty() {
                    ov.set_ai_sub_state(state.into());
                }
                ov.set_ai_sub_percent(pct);
                ov.set_ai_sub_message(msg.into());
                if (1..=5).contains(&style) {
                    ov.set_ai_sub_style(style);
                }
                if !layout.is_empty() {
                    ov.set_ai_sub_layout(layout.into());
                }
                if let Some(f) = force {
                    ov.set_ai_sub_force_style(f);
                }
                ov.set_ai_sub_can_export(can_export);
            }
        });
    }

    pub fn refresh_ai_translate_status(&self, ctx: &AppCtx) {
        if let Ok(cfg) = ctx.core.prefs_get_ai_translate(json!({})) {
            let style = cfg.get("style_preset").and_then(Value::as_i64).unwrap_or(1) as i32;
            let layout = str_field(&cfg, "layout_order");
            let force = cfg.get("force_style").and_then(Value::as_bool).unwrap_or(false);
            let ov_weak = self.overlay.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_ai_sub_style(style);
                    if !layout.is_empty() {
                        ov.set_ai_sub_layout(layout.into());
                    }
                    ov.set_ai_sub_force_style(force);
                }
            });
        }
        if let Ok(st) = ctx.core.player_translate_status(json!({})) {
            self.apply_ai_translate_status(&st);
        }
        if let Ok(cfg) = ctx.core.prefs_get_asr(json!({})) {
            let model = str_field(&cfg, "default_model");
            let backend = str_field(&cfg, "backend");
            let lang = str_field(&cfg, "language");
            let ov_weak = self.overlay.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_weak.upgrade() {
                    if !model.is_empty() {
                        ov.set_asr_model(model.into());
                    }
                    if !backend.is_empty() {
                        ov.set_asr_backend(backend.into());
                    }
                    if !lang.is_empty() {
                        ov.set_asr_language(lang.into());
                    }
                }
            });
        }
        if let Ok(st) = ctx.core.player_asr_translate_status(json!({})) {
            self.apply_asr_status(&st);
        }
    }

    pub fn apply_asr_status(&self, st: &Value) {
        let state = str_field(st, "state");
        let msg = str_field(st, "message");
        let model = str_field(st, "model");
        let backend = str_field(st, "backend");
        let lang = str_field(st, "language");
        let has_text_subs = st.get("has_text_subs").and_then(Value::as_bool).unwrap_or(true);
        let can_export = st.get("can_export").and_then(Value::as_bool).unwrap_or(false);
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                if !state.is_empty() {
                    ov.set_asr_state(state.into());
                }
                ov.set_asr_message(msg.into());
                if !model.is_empty() {
                    ov.set_asr_model(model.into());
                }
                if !backend.is_empty() {
                    ov.set_asr_backend(backend.into());
                }
                if !lang.is_empty() {
                    ov.set_asr_language(lang.into());
                }
                ov.set_asr_has_text_subs(has_text_subs);
                if can_export {
                    ov.set_ai_sub_can_export(true);
                }
            }
        });
    }

    pub fn refresh_tracks(&self, ctx: &AppCtx) {
        let library = self.online.read().unwrap().clone();
        let Ok(val) = ctx.core.player_tracks(json!({})) else {
            return;
        };
        let Some(arr) = val.as_array() else {
            return;
        };
        let mut audio = Vec::new();
        let mut sub = Vec::new();
        let mut records = Vec::new();
        for t in arr {
            let id = str_field(t, "id");
            let kind = str_field(t, "kind");
            let title = {
                let tt = str_field(t, "title");
                if tt.is_empty() { format!("轨道 {id}") } else { tt }
            };
            let lang = str_field(t, "lang");
            let selected = t.get("selected").and_then(Value::as_bool).unwrap_or(false);
            records.push(TrackRecord {
                id: id.clone(),
                kind: kind.clone(),
                title: title.clone(),
                lang: lang.clone(),
            });
            let item = TrackItemData {
                online_owned: kind == "sub" && t["external"] == true && library.owns(&id, &title),
                id: SharedString::from(id),
                kind: SharedString::from(kind.as_str()),
                title: SharedString::from(title),
                lang: SharedString::from(lang),
                selected,
            };
            if kind == "audio" {
                audio.push(item);
            } else if kind == "sub" {
                sub.push(item);
            }
        }
        if !Arc::ptr_eq(&self.online.read().unwrap(), &library) {
            return;
        }
        if let Ok(mut g) = self.last_tracks.write() {
            *g = records;
        }
        let ov_weak = self.overlay.clone();
        let current = Arc::downgrade(&library);
        let _ = slint::invoke_from_event_loop(move || {
            if current.upgrade().is_none_or(|it| it.expired.load(Ordering::Acquire)) { return; }
            if let Some(ov) = ov_weak.upgrade() {
                // Opening the drawer also requests tracks. Keep unchanged repeaters intact.
                let changed = |model: ModelRc<TrackItemData>, rows: &[TrackItemData]| {
                    model.row_count() != rows.len() || !model.iter().eq(rows.iter().cloned())
                };
                if changed(ov.get_audio_tracks(), &audio) {
                    ov.set_audio_tracks(ModelRc::from(Rc::new(VecModel::from(audio))));
                }
                if changed(ov.get_subtitle_tracks(), &sub) {
                    ov.set_subtitle_tracks(ModelRc::from(Rc::new(VecModel::from(sub))));
                    ov.invoke_refresh_online_actions();
                }
            }
        });
    }

    pub fn stop(&self, ctx: &AppCtx) {
        super::uhd::on_player_stopped();
        if self.is_standalone() {
            self.shutdown_app(ctx);
            return;
        }
        self.stop_inner(ctx, false);
    }

    /// 进程退出路径：同步等待停播上报落盘（避免还没报完进度进程就退了）。
    pub fn stop_for_exit(&self, ctx: &AppCtx) {
        let pending_pos = self.pending_exit_stop_pos.lock().unwrap().take();
        if let Some(pos) = pending_pos {
            let _ = ctx.core.player_stop_playback(json!({ "pos": pos }));
            return;
        }
        self.stop_inner(ctx, true);
    }

    /// 统一整机关闭出口（右上角 × / 任务栏关闭 / Alt+F4，无论焦点在主窗还是播放浮层）：
    /// 0ms 同步隐藏播放浮层 + 拆掉视频层 + 停掉后台几何同步循环 + 隐藏主窗口并退出事件循环，
    /// 彻底杜绝「主窗关了但播放按钮还浮在屏幕上、再点退出才关软件」的残留幽灵窗口。
    pub fn shutdown_app(&self, ctx: &AppCtx) {
        self.reset_online();
        let was_playing = {
            let mut g = self.playing.lock().unwrap();
            let w = *g;
            *g = false;
            w
        };
        win_chrome::set_keep_awake_on_current_thread(false);

        if was_playing {
            let (final_pos, final_dur) = {
                let ck = self.clock.lock().unwrap();
                (ck.base_pos, ck.duration)
            };
            let local_path = self
                .active_item
                .read()
                .ok()
                .map(|a| a.local_path.clone())
                .unwrap_or_default();
            if !local_path.is_empty() {
                let save_pos = if final_dur > 30.0 && final_pos / final_dur >= 0.92 {
                    0.0
                } else {
                    final_pos
                };
                ctx.save_local_progress(&local_path, save_pos);
            }
            *self.pending_exit_stop_pos.lock().unwrap() = Some(final_pos);
        }

        self.with_host_window(ctx, |win| {
            win_chrome::detach_player_overlay(win);
        });
        if let Some(ov) = self.overlay.upgrade() {
            ov.set_drawer_tab("".into());
            let _ = ov.hide();
        }
        {
            let mut host = self.host.lock().unwrap();
            host.hide();
            host.detach(&ctx.core);
        }
        if let Some(hw) = self.host_ui.as_ref().and_then(|w| w.upgrade()) {
            let _ = hw.hide();
        }
        if let Some(ui) = ctx.ui.upgrade() {
            if let Some((w, h, maxed)) = win_chrome::read_window_memory(ui.window()) {
                let _ = ctx.core.prefs_set_prefs(json!({
                    "window_w": w,
                    "window_h": h,
                    "window_max": maxed,
                }));
            }
            ui.set_playing_active(false);
            let _ = ui.hide();
        }
        let _ = slint::quit_event_loop();
    }

    fn stop_inner(&self, ctx: &AppCtx, wait_report: bool) {
        self.reset_online();
        let was_playing = {
            let mut g = self.playing.lock().unwrap();
            let w = *g;
            *g = false;
            w
        };
        // #67: 停播立即释放防待机状态，恢复系统电源休眠策略
        win_chrome::set_keep_awake_on_current_thread(false);

        let (final_pos, final_dur) = {
            let ck = self.clock.lock().unwrap();
            (ck.base_pos, ck.duration)
        };
        let (local_path, played_item_id) = self
            .active_item
            .read()
            .ok()
            .map(|a| (a.local_path.clone(), a.item_id.clone()))
            .unwrap_or_default();
        if was_playing && !local_path.is_empty() {
            // 本地视频停播落盘进度；已看超 92% 自动归零方便下次重看
            let save_pos = if final_dur > 30.0 && final_pos / final_dur >= 0.92 {
                0.0
            } else {
                final_pos
            };
            ctx.save_local_progress(&local_path, save_pos);
        }
        self.with_host_window(ctx, |win| {
            win_chrome::detach_player_overlay(win);
        });
        if let Some(ov) = self.overlay.upgrade() {
            let _ = ov.hide();
        }
        {
            let mut host = self.host.lock().unwrap();
            host.hide();
            host.detach(&ctx.core);
        }
        if let Some(ui) = ctx.ui.upgrade() {
            ui.set_playing_active(false);
            if ui.window().is_fullscreen() {
                let _ = win_chrome::set_fullscreen_safe(ui.window(), false);
            }
            // 退播后把键盘焦点交回主窗 FocusScope，全局快捷键立即恢复响应
            win_chrome::focus_window(ui.window());
            ui.invoke_focus_root();
        }
        if was_playing {
            let c = ctx.clone();
            let has_emby = local_path.is_empty() && !played_item_id.is_empty();
            let h = std::thread::spawn(move || {
                let _ = c.core.player_stop_playback(json!({ "pos": final_pos }));
                // #3: 退播落盘后仅静默更新当前详情页与首页「继续观看」行，绝不重刷整个首页媒体库书架
                if !wait_report && has_emby {
                    crate::pages::detail::refresh_current_if_open(&c);
                    crate::pages::home::refresh_resume_only(&c);
                }
            });
            if wait_report {
                let _ = h.join();
            }
        }
    }

    fn refresh_cursor_hover_zones(&self) -> (bool, bool) {
        let (parent_hwnd, scale) = {
            let ck = self.clock.lock().unwrap();
            (ck.parent_hwnd, ck.scale_factor.max(1.0))
        };
        let (in_top, in_bottom) = sample_cursor_osd_zones(parent_hwnd, scale);
        let now = Instant::now();
        let mut ck = self.clock.lock().unwrap();
        ck.in_top_zone = in_top;
        ck.in_bottom_zone = in_bottom;
        if in_top {
            ck.last_top_hover = Some(now);
        }
        if in_bottom {
            ck.last_bottom_hover = Some(now);
        }
        compute_osd_visibility(&ck, now)
    }

    fn sync_overlay_geometry(&self, parent_hwnd: isize, ov: &PlayerOverlayWindow) {
        if !*self.playing.lock().unwrap() {
            return;
        }
        let hwnd = HWND(parent_hwnd as *mut std::ffi::c_void);
        unsafe {
            if IsIconic(hwnd).as_bool() {
                if let Some(ov_hwnd) = hwnd_from_slint_window(ov.window()) {
                    let _ = ShowWindow(HWND(ov_hwnd as *mut std::ffi::c_void), SW_HIDE);
                }
                return;
            }
        }
        let mut rc = RECT::default();
        unsafe {
            if GetClientRect(hwnd, &mut rc).is_err() {
                return;
            }
        }
        let w = (rc.right - rc.left).max(1);
        let h = (rc.bottom - rc.top).max(1);
        {
            let mut ck = self.clock.lock().unwrap();
            ck.viewport_w = w as f64;
            ck.viewport_h = h as f64;
            ck.scale_factor = ov.window().scale_factor().max(1.0) as f64;
            ck.parent_hwnd = parent_hwnd;
        }

        let screen_rect = {
            let host = self.host.lock().unwrap();
            host.sync_bounds(0, 0, w, h);
            host.screen_rect(rc)
        };

        if let Some(sr) = screen_rect {
            let sw = (sr.right - sr.left).max(1);
            let sh = (sr.bottom - sr.top).max(1);
            let mut need_sync = true;
            if let Some(ov_hwnd) = hwnd_from_slint_window(ov.window()) {
                let mut cur = RECT::default();
                if unsafe { GetWindowRect(HWND(ov_hwnd as *mut std::ffi::c_void), &mut cur).is_ok() }
                    && cur.left == sr.left
                    && cur.top == sr.top
                    && (cur.right - cur.left) == sw
                    && (cur.bottom - cur.top) == sh
                {
                    need_sync = false;
                }
            }
            if need_sync {
                ov.window()
                    .set_position(PhysicalPosition::new(sr.left, sr.top));
                ov.window()
                    .set_size(PhysicalSize::new(sw as u32, sh as u32));
                if let Some(ov_hwnd) = hwnd_from_slint_window(ov.window()) {
                    // 严禁传 HWND_TOP + TOPMOST，否则会把进度条盖过任务栏和其他软件；
                    // 覆盖窗已设为 MainWindow 的 Owned Popup，SWP_NOZORDER 即天然位于视频上方且尊重 Z 序。
                    unsafe {
                        let oh = HWND(ov_hwnd as *mut std::ffi::c_void);
                        let _ = SetWindowPos(
                            oh,
                            None,
                            sr.left,
                            sr.top,
                            sw,
                            sh,
                            SWP_NOZORDER | SWP_NOACTIVATE,
                        );
                        let _ = ShowWindow(oh, SW_SHOWNOACTIVATE);
                    }
                }
            }
        }
    }
}

fn hwnd_from_slint_window(w: &slint::Window) -> Option<isize> {
    let wh = w.window_handle();
    let handle = wh.window_handle().ok()?;
    match handle.as_raw() {
        RawWindowHandle::Win32(h) => Some(h.hwnd.get()),
        _ => None,
    }
}

fn client_size(parent_hwnd: isize) -> (i32, i32) {
    let mut rc = RECT::default();
    unsafe {
        if GetClientRect(HWND(parent_hwnd as *mut std::ffi::c_void), &mut rc).is_ok() {
            return ((rc.right - rc.left).max(1), (rc.bottom - rc.top).max(1));
        }
    }
    (1280, 720)
}

fn fmt_time(secs: f64) -> String {
    let s = secs.max(0.0) as u64;
    let h = s / 3600;
    let m = (s % 3600) / 60;
    let sec = s % 60;
    if h > 0 {
        format!("{h:02}:{m:02}:{sec:02}")
    } else {
        format!("{m:02}:{sec:02}")
    }
}

/// #55: 计算长按右键的临时快进倍速：当当前/默认倍速本身已 ≥2.0x 时自动递增至更高档，
/// 杜绝「默认 2.0x 时长按快进还是 2.0x 等于没加速」。
pub fn compute_temp_boost_speed(base: f64) -> f64 {
    let b = base.clamp(0.25, 4.0);
    if b < 1.5 {
        2.0
    } else if b < 2.0 {
        3.0
    } else {
        ((b * 1.5) * 10.0).round() / 10.0
    }
    .min(4.0)
}

/// #63: 将 Slint `KeyEvent` 文本与修饰键转换为 mpv `keypress` 认识的键名，
/// 使 `userdata/mpv/effective/input.conf` 中的自定义快捷键正常生效。
pub fn slint_key_to_mpv_name(text: &str, ctrl: bool, alt: bool, shift: bool) -> Option<String> {
    if text.is_empty() {
        return None;
    }
    let ch = text.chars().next()?;
    let special = match ch {
        '\u{0008}' => Some("BS"),
        '\u{0009}' => Some("TAB"),
        '\u{000a}' | '\u{000d}' => Some("ENTER"),
        '\u{001b}' => Some("ESC"),
        '\u{007f}' => Some("DEL"),
        ' ' => Some("SPACE"),
        '\u{f700}' => Some("UP"),
        '\u{f701}' => Some("DOWN"),
        '\u{f702}' => Some("LEFT"),
        '\u{f703}' => Some("RIGHT"),
        '\u{f704}' => Some("F1"),
        '\u{f705}' => Some("F2"),
        '\u{f706}' => Some("F3"),
        '\u{f707}' => Some("F4"),
        '\u{f708}' => Some("F5"),
        '\u{f709}' => Some("F6"),
        '\u{f70a}' => Some("F7"),
        '\u{f70b}' => Some("F8"),
        '\u{f70c}' => Some("F9"),
        '\u{f70d}' => Some("F10"),
        '\u{f70e}' => Some("F11"),
        '\u{f70f}' => Some("F12"),
        '\u{f727}' => Some("INS"),
        '\u{f728}' => Some("DEL"),
        '\u{f729}' => Some("HOME"),
        '\u{f72b}' => Some("END"),
        '\u{f72c}' => Some("PGUP"),
        '\u{f72d}' => Some("PGDWN"),
        _ => None,
    };

    let (base, include_shift) = if let Some(sp) = special {
        (sp.to_string(), shift)
    } else if ch.is_control() || ('\u{e000}'..='\u{f8ff}').contains(&ch) {
        // 忽略独立修饰键或未知私有区码位
        return None;
    } else {
        // 可打印字符：Shift+字母在 mpv 里直接表示大写字母（如 G），仅对非字母或特殊键显式加 Shift+
        (text.to_string(), shift && !ch.is_ascii_alphabetic() && !ch.is_ascii_punctuation())
    };

    let mut out = String::new();
    if ctrl {
        out.push_str("Ctrl+");
    }
    if alt {
        out.push_str("Alt+");
    }
    if include_shift {
        out.push_str("Shift+");
    }
    out.push_str(&base);
    Some(out)
}

const OSD_TOP_HOT_ZONE_LOGICAL: f64 = 78.0;
const OSD_BOTTOM_HOT_ZONE_LOGICAL: f64 = 118.0;
const OSD_LEAVE_GRACE_MS: u64 = 180;

/// 纯逻辑判定光标坐标（相对窗口顶部的逻辑像素）落入顶部热区还是底部热区。
fn classify_osd_hover_zone(rel_y_logical: f64, win_h_logical: f64) -> (bool, bool) {
    if win_h_logical <= 1.0 || rel_y_logical < 0.0 || rel_y_logical > win_h_logical {
        return (false, false);
    }
    let in_top = rel_y_logical <= OSD_TOP_HOT_ZONE_LOGICAL;
    let in_bottom = rel_y_logical >= (win_h_logical - OSD_BOTTOM_HOT_ZONE_LOGICAL).max(0.0);
    (in_top, in_bottom)
}

fn sample_cursor_osd_zones(parent_hwnd: isize, scale_factor: f64) -> (bool, bool) {
    if parent_hwnd == 0 || !win_chrome::is_player_window_foreground(parent_hwnd) {
        return (false, false);
    }
    let mut pt = POINT::default();
    let mut wrc = RECT::default();
    let ok = unsafe {
        GetCursorPos(&mut pt).is_ok()
            && GetWindowRect(HWND(parent_hwnd as *mut std::ffi::c_void), &mut wrc).is_ok()
    };
    if !ok {
        return (false, false);
    }
    if pt.x < wrc.left || pt.x > wrc.right || pt.y < wrc.top || pt.y > wrc.bottom {
        return (false, false);
    }
    let sf = scale_factor.max(1.0);
    let rel_y = (pt.y - wrc.top) as f64 / sf;
    let win_h = (wrc.bottom - wrc.top) as f64 / sf;
    classify_osd_hover_zone(rel_y, win_h)
}

/// 顶栏与底部进度条独立显隐规则：
/// - 鼠标在顶部热区（或右侧抽屉打开）→ 显示上栏；移开约 180ms 后隐藏
/// - 鼠标在底部进度条热区（或正在拖动进度条 / 抽屉打开 / 键盘快进短暂预览）→ 显示底部控制栏；移开约 180ms 后隐藏
/// - 鼠标在画面中间移动或移出窗口 → 两者均隐藏，绝不遮挡画面与字幕
fn compute_osd_visibility(ck: &PlaybackClock, now: Instant) -> (bool, bool) {
    let grace = Duration::from_millis(OSD_LEAVE_GRACE_MS);
    let top_grace = ck
        .last_top_hover
        .map(|t| now.saturating_duration_since(t) < grace)
        .unwrap_or(false);
    let bottom_grace = ck
        .last_bottom_hover
        .map(|t| now.saturating_duration_since(t) < grace)
        .unwrap_or(false);
    let bottom_peek = ck.bottom_peek_until.map(|t| now < t).unwrap_or(false);

    let top = ck.drawer_open || ck.in_top_zone || top_grace;
    let bottom = ck.drawer_open || ck.seek_dragging || ck.in_bottom_zone || bottom_grace || bottom_peek;
    (top, bottom)
}

#[derive(Debug, Clone, Copy, PartialEq)]
enum SkipAction {
    SeekIntro(f64, f64),
    SeekOutroPreview(f64, f64),
    NextEpisodeOutro,
}

fn decide_skip_action(
    pos: f64,
    dur: f64,
    intro: Option<(f64, f64)>,
    outro: Option<(f64, f64)>,
    has_next_ep: bool,
) -> (Option<SkipAction>, String) {
    if let Some((s, e)) = intro {
        if e > s + 0.5 && pos >= (s - 0.5).max(0.0) && pos < e - 0.3 {
            return (Some(SkipAction::SeekIntro(s, e)), "跳过片头".into());
        }
    }
    if let Some((s, e)) = outro {
        if e > s + 0.5 && pos >= (s - 0.5).max(0.0) && pos < e - 0.3 {
            // 若片尾结束点距离本集结尾超过 5 秒，说明后面有结尾预告/彩蛋，跳过片尾后精准落到预告起点
            if dur > 0.0 && e < dur - 5.0 {
                return (Some(SkipAction::SeekOutroPreview(s, e)), "跳过片尾 · 看预告".into());
            }
            if has_next_ep {
                return (Some(SkipAction::NextEpisodeOutro), "跳过片尾 · 下一集".into());
            }
            return (Some(SkipAction::SeekOutroPreview(s, e)), "跳过片尾".into());
        }
    }
    (None, String::new())
}

fn skip_intro_window_max(dur: f64, intro_end: f64) -> f64 {
    if dur <= 1.0 {
        return 600.0_f64.max(intro_end + 60.0);
    }
    let base = (dur * 0.45).min(600.0).max(60.0_f64.min(dur));
    let needed = if intro_end > 0.0 { (intro_end + 60.0).min(dur) } else { 0.0 };
    base.max(needed).clamp(1.0, dur)
}

fn skip_outro_window_min(dur: f64, outro_start: f64) -> f64 {
    if dur <= 1.0 {
        return 0.0;
    }
    let base_span = (dur * 0.45).min(600.0).max(60.0_f64.min(dur));
    let needed_span = if outro_start > 0.0 && outro_start < dur {
        (dur - outro_start + 60.0).min(dur)
    } else {
        0.0
    };
    (dur - base_span.max(needed_span)).max(0.0)
}

fn format_intro_range_label(start: f64, end: f64) -> String {
    if end <= start + 0.5 {
        return "未设置".into();
    }
    if start >= 3.0 {
        format!("跳过 {} · 留开头 {}", fmt_time(end - start), fmt_time(start))
    } else {
        format!("跳过 {}", fmt_time(end - start))
    }
}

fn format_outro_range_label(start: f64, end: f64, dur: f64) -> String {
    if end <= start + 0.5 {
        return "未设置".into();
    }
    if dur > 0.0 && end < dur - 5.0 {
        format!("跳过 {} · 留预告 {}", fmt_time(end - start), fmt_time(dur - end))
    } else {
        format!("跳过 {} · 切下一集", fmt_time(end - start))
    }
}

fn format_shortcut_badge(combo: &str) -> String {
    combo
        .split('+')
        .map(|part| match part {
            "enter" => "Enter".to_string(),
            "space" => "Space".to_string(),
            "escape" => "Esc".to_string(),
            "tab" => "Tab".to_string(),
            "ctrl" => "Ctrl".to_string(),
            "alt" => "Alt".to_string(),
            "shift" => "Shift".to_string(),
            other => {
                let mut chs = other.chars();
                match chs.next() {
                    Some(c) => format!("{}{}", c.to_ascii_uppercase(), chs.as_str()),
                    None => String::new(),
                }
            }
        })
        .collect::<Vec<_>>()
        .join("+")
}

fn load_persisted_aspect(data_dir: &std::path::Path) -> String {
    let raw = std::fs::read_to_string(data_dir.join("aspect_ratio.txt")).unwrap_or_default();
    let trimmed = raw.trim();
    match trimmed {
        "auto" | "cover" | "autocrop" | "stretch" | "4:3" | "16:9" | "16:10" | "2.35:1"
        | "21:9" | "mirror" => trimmed.to_string(),
        _ => "auto".to_string(),
    }
}

fn apply_aspect_ratio(ctx: &AppCtx, mode: &str) {
    let _ = ctx
        .core
        .player_mpv_command(json!({ "args": ["vf", "remove", "@autocrop"] }));
    let _ = ctx
        .core
        .player_mpv_command(json!({ "args": ["vf", "remove", "@mirror"] }));
    match mode {
        "auto" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "-1" }));
        }
        "cover" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "cover" }));
        }
        "stretch" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "-2" }));
        }
        "autocrop" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "-1" }));
            let _ = ctx
                .core
                .player_mpv_command(json!({ "args": ["vf", "add", "@autocrop:cropdetect=24:2:0"] }));
        }
        "mirror" => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": "-1" }));
            let _ = ctx.core.player_mpv_command(json!({
                "args": [
                    "vf",
                    "add",
                    "@mirror:lavfi=[split[a][b];[a]scale=iw*16/9:ih,boxblur=20:5[bg];[b]scale=iw:ih[fg];[bg][fg]overlay=(W-w)/2:(H-h)/2]"
                ]
            }));
        }
        other => {
            let _ = ctx.core.player_set_aspect_ratio(json!({ "ratio": other }));
        }
    }
}

fn format_version_sublabel(container: &str, bitrate: i64, size_bytes: f64) -> String {
    let mut parts: Vec<String> = Vec::with_capacity(3);
    if !container.trim().is_empty() {
        parts.push(container.trim().to_string());
    }
    if bitrate > 0 {
        if bitrate >= 1_000_000 {
            parts.push(format!("{:.2} Mbps", bitrate as f64 / 1_000_000.0));
        } else {
            parts.push(format!("{} kbps", bitrate / 1000));
        }
    }
    if size_bytes > 0.0 {
        if size_bytes >= 1_073_741_824.0 {
            parts.push(format!("{:.2} GB", size_bytes / 1_073_741_824.0));
        } else {
            parts.push(format!("{:.0} MB", size_bytes / 1_048_576.0));
        }
    }
    parts.join(" · ")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn skip_action_respects_cold_open_and_outro_preview() {
        // 片头 45~135s：开头 0~45s 不跳，进入 45~135s 跳到 135s
        assert_eq!(decide_skip_action(20.0, 1440.0, Some((45.0, 135.0)), None, true).0, None);
        assert_eq!(
            decide_skip_action(60.0, 1440.0, Some((45.0, 135.0)), None, true),
            (Some(SkipAction::SeekIntro(45.0, 135.0)), "跳过片头".into())
        );

        // 片尾 1260~1350s（距结尾 1440s 留 90s 预告）：跳到 1350s 看预告，不误切下一集
        assert_eq!(
            decide_skip_action(1270.0, 1440.0, None, Some((1260.0, 1350.0)), true),
            (Some(SkipAction::SeekOutroPreview(1260.0, 1350.0)), "跳过片尾 · 看预告".into())
        );

        // 片尾 1320~1440s（直达结尾且有下一集）：切下一集
        assert_eq!(
            decide_skip_action(1330.0, 1440.0, None, Some((1320.0, 1440.0)), true),
            (Some(SkipAction::NextEpisodeOutro), "跳过片尾 · 下一集".into())
        );
    }

    #[test]
    fn dual_range_windows_and_labels_stay_bounded() {
        assert_eq!(skip_intro_window_max(1440.0, 135.0), 600.0);
        assert_eq!(skip_outro_window_min(1440.0, 1260.0), 840.0);
        assert!(format_intro_range_label(45.0, 135.0).contains("留开头"));
        assert!(format_outro_range_label(1260.0, 1350.0, 1440.0).contains("留预告"));
        assert!(format_outro_range_label(1320.0, 1440.0, 1440.0).contains("切下一集"));
        assert_eq!(format_shortcut_badge("enter"), "Enter");
    }

    #[test]
    fn osd_hover_zones_only_reveal_top_or_bottom_independently() {
        assert_eq!(classify_osd_hover_zone(20.0, 1000.0), (true, false));
        assert_eq!(classify_osd_hover_zone(78.0, 1000.0), (true, false));
        assert_eq!(classify_osd_hover_zone(450.0, 1000.0), (false, false));
        assert_eq!(classify_osd_hover_zone(920.0, 1000.0), (false, true));
        assert_eq!(classify_osd_hover_zone(-5.0, 1000.0), (false, false));
        assert_eq!(classify_osd_hover_zone(1005.0, 1000.0), (false, false));
    }

    #[test]
    fn temp_boost_speed_always_accelerates_above_current() {
        assert_eq!(compute_temp_boost_speed(1.0), 2.0);
        assert_eq!(compute_temp_boost_speed(1.25), 2.0);
        assert_eq!(compute_temp_boost_speed(1.5), 3.0);
        assert_eq!(compute_temp_boost_speed(2.0), 3.0);
        assert_eq!(compute_temp_boost_speed(2.5), 3.8);
        assert_eq!(compute_temp_boost_speed(3.0), 4.0);
    }

    #[test]
    fn maps_slint_keys_to_mpv_keypress_names() {
        assert_eq!(slint_key_to_mpv_name("g", false, false, false), Some("g".into()));
        assert_eq!(slint_key_to_mpv_name("G", false, false, true), Some("G".into()));
        assert_eq!(slint_key_to_mpv_name("1", true, false, false), Some("Ctrl+1".into()));
        assert_eq!(slint_key_to_mpv_name("s", true, true, false), Some("Ctrl+Alt+s".into()));
        assert_eq!(slint_key_to_mpv_name("\u{f700}", false, false, true), Some("Shift+UP".into()));
        assert_eq!(slint_key_to_mpv_name("\u{f704}", false, false, false), Some("F1".into()));
        assert_eq!(slint_key_to_mpv_name("", false, false, false), None);
        assert_eq!(slint_key_to_mpv_name("\u{e010}", true, false, false), None);
    }

    #[test]
    fn formats_version_sublabel_with_container_bitrate_and_size() {
        assert_eq!(
            format_version_sublabel("mkv", 12_680_000, 2.14 * 1_073_741_824.0),
            "mkv · 12.68 Mbps · 2.14 GB"
        );
        assert_eq!(
            format_version_sublabel("mp4", 5_210_000, 902.0 * 1_048_576.0),
            "mp4 · 5.21 Mbps · 902 MB"
        );
        assert_eq!(format_version_sublabel("", 800_000, 0.0), "800 kbps");
    }

    #[test]
    fn computes_effective_buffer_and_completion_for_stream_proxy_and_local() {
        // 网络流正常缓冲中
        let (buf, done) = compute_effective_buffer(60.0, 1440.0, 240.0, "none", &[]);
        assert_eq!(buf, 240.0);
        assert!(!done);

        // 多线程预取代理缓存段覆盖当前播放位置并延伸更远
        let (buf, done) =
            compute_effective_buffer(100.0, 1000.0, 180.0, "proxy", &[(0.0, 0.45), (0.8, 0.9)]);
        assert!((buf - 450.0).abs() < 0.01);
        assert!(!done);

        // 缓冲前沿到达片尾附近 -> 视为缓冲完毕并满轨
        let (buf, done) = compute_effective_buffer(300.0, 1440.0, 1439.2, "none", &[]);
        assert_eq!(buf, 1440.0);
        assert!(done);

        // 本地文件 -> 直接满轨已缓冲
        let (buf, done) = compute_effective_buffer(10.0, 1200.0, 0.0, "file", &[]);
        assert_eq!(buf, 1200.0);
        assert!(done);
    }

    fn test_clock(now: Instant) -> PlaybackClock {
        PlaybackClock {
            base_pos: 10.0,
            duration: 1000.0,
            paused: false,
            buffering: false,
            muted: false,
            speed: 1.0,
            pre_boost_speed: None,
            drift_error: 0.0,
            audio_delay: 0.0,
            sub_delay: 0.0,
            updated_at: now,
            last_status_at: now,
            viewport_w: 1920.0,
            viewport_h: 1080.0,
            scale_factor: 1.0,
            danmaku_area: 0.5,
            parent_hwnd: 0,
            in_top_zone: false,
            in_bottom_zone: false,
            last_top_hover: None,
            last_bottom_hover: None,
            bottom_peek_until: None,
            seek_dragging: false,
            drawer_open: false,
            intro_range: None,
            outro_range: None,
            skip_auto: false,
            skip_source: String::new(),
            skip_has_manual: false,
            intro_auto_skipped: false,
            outro_auto_skipped: false,
            chapters_loaded_dur: 0.0,
            chapters: Vec::new(),
            skip_editing_open: false,
            resume_prompt_until: None,
            eof_handled: false,
        }
    }

    #[test]
    fn playback_clock_soft_pll_deadband_smooth_converge_and_hard_snap() {
        let t0 = Instant::now();
        let mut ck = test_clock(t0);

        // 1. ±30ms 死区内不跳变、不产生漂移修正
        let t1 = t0 + Duration::from_millis(250);
        ck.sync_from_status(10.265, false, false, t1); // drift = +15ms
        assert!((ck.base_pos - 10.250).abs() < 1e-6);
        assert_eq!(ck.drift_error, 0.0);

        // 2. 中等漂移(200ms)：同步瞬间不硬跳，由后续帧平滑吸收
        let t2 = t1 + Duration::from_millis(250);
        ck.sync_from_status(10.700, false, false, t2); // predicted = 10.500, drift = +0.200
        assert!((ck.base_pos - 10.500).abs() < 1e-6);
        assert!((ck.drift_error - 0.200).abs() < 1e-6);
        let t3 = t2 + Duration::from_millis(250);
        let p3 = ck.commit_at(t3);
        assert!(p3 > 10.80 && p3 < 10.95, "should smoothly absorb drift, got {p3}");
        assert!(ck.drift_error.abs() < 0.10);

        // 3. > 1.0s 跳变（Seek）：立即硬对齐
        let t4 = t3 + Duration::from_millis(100);
        ck.sync_from_status(50.0, false, false, t4);
        assert!((ck.base_pos - 50.0).abs() < 1e-6);
        assert_eq!(ck.drift_error, 0.0);
    }

    #[test]
    fn playback_clock_freezes_on_buffering_and_caps_extrapolation() {
        let t0 = Instant::now();
        let mut ck = test_clock(t0);

        // 状态丢失 5 秒，最多外推 CLOCK_MAX_EXTRAPOLATE_SECS (0.6s)
        let p_cap = ck.commit_at(t0 + Duration::from_secs(5));
        assert!((p_cap - (10.0 + CLOCK_MAX_EXTRAPOLATE_SECS)).abs() < 1e-6);

        // buffering=true 立即冻结
        let t1 = t0 + Duration::from_secs(5);
        ck.sync_from_status(10.6, false, true, t1);
        let p_buf = ck.commit_at(t1 + Duration::from_millis(300));
        assert!((p_buf - 10.6).abs() < 1e-6);
    }

    #[test]
    fn playback_clock_no_teleport_on_pause_speed_and_temp_boost() {
        let t0 = Instant::now();
        let mut ck = test_clock(t0);

        // 播了 200ms 后改倍速 1.0x -> 2.0x：必须先折算 0.2s 到 base_pos
        let t1 = t0 + Duration::from_millis(200);
        let (pos1, _) = ck.set_speed(2.0, t1);
        assert!((pos1 - 10.2).abs() < 1e-6);

        // 再播 200ms (2.0x = +0.4s -> 10.6s) 后触发长按临时加速 -> 3.0x
        let t2 = t1 + Duration::from_millis(200);
        let boosted = ck.set_temp_boost(true, t2).unwrap();
        assert_eq!(boosted, 3.0);
        assert!((ck.base_pos - 10.6).abs() < 1e-6);

        // 再播 100ms (3.0x = +0.3s -> 10.9s) 后松开临时加速 -> 恢复 2.0x
        let t3 = t2 + Duration::from_millis(100);
        let restored = ck.set_temp_boost(false, t3).unwrap();
        assert_eq!(restored, 2.0);
        assert!((ck.base_pos - 10.9).abs() < 1e-6);

        // 再播 150ms (2.0x = +0.3s -> 11.2s) 后暂停：不能回退到 10.9s
        let t4 = t3 + Duration::from_millis(150);
        let (paused, pos4, _) = ck.toggle_pause(t4);
        assert!(paused);
        assert!((pos4 - 11.2).abs() < 1e-6);
    }
}

/// 合并 mpv 解复用缓存前沿与多线程预取本地环形缓存区间，返回 `(有效已缓冲秒数, 是否已全部缓冲完毕)`。
fn compute_effective_buffer(
    pos: f64,
    dur: f64,
    raw_buffered: f64,
    cached_kind: &str,
    cached_spans: &[(f64, f64)],
) -> (f64, bool) {
    if dur <= 1.0 {
        return (raw_buffered.max(0.0), false);
    }
    if cached_kind == "file" {
        return (dur, true);
    }
    let mut best = raw_buffered.clamp(0.0, dur);
    let pos_frac = (pos / dur).clamp(0.0, 1.0);
    for &(s, e) in cached_spans {
        if e <= s {
            continue;
        }
        // 找到覆盖当前播放位置（允许微小容差）的连续缓存段末端
        if s <= pos_frac + 0.01 && e >= pos_frac {
            let span_end = (e.clamp(0.0, 1.0)) * dur;
            if span_end > best {
                best = span_end;
            }
        }
    }
    let complete = best >= (dur - 1.2).max(dur * 0.992);
    if complete {
        (dur, true)
    } else {
        (best.max(pos.clamp(0.0, dur)), false)
    }
}

fn mpv_get_val(ctx: &AppCtx, prop: &str) -> Option<Value> {
    let v = ctx.core.player_mpv_get(json!({ "name": prop })).ok()?;
    v.get("value").cloned().or(Some(v))
}

fn mpv_get_i64(ctx: &AppCtx, prop: &str) -> i64 {
    let Some(v) = mpv_get_val(ctx, prop) else {
        return 0;
    };
    v.as_i64()
        .or_else(|| v.as_f64().map(|f| f.round() as i64))
        .or_else(|| v.as_str().and_then(|s| s.trim().parse::<f64>().ok()).map(|f| f.round() as i64))
        .unwrap_or(0)
}

fn mpv_get_str(ctx: &AppCtx, prop: &str) -> String {
    let Some(v) = mpv_get_val(ctx, prop) else {
        return String::new();
    };
    v.as_str().map(str::trim).unwrap_or("").to_string()
}

/// 异步从 libmpv 读取真实分辨率/编码/HDR/码率/容器/轨道并调用 `localmedia.reportMediaInfo` 回填。
fn report_mpv_media_info_async(
    ctx: &AppCtx,
    server_id: &str,
    item_id: &str,
    file_id: &str,
    duration_secs: f64,
) {
    // 等待 mpv 首帧解码和轨道列表稳定，不阻塞播放器主线程
    std::thread::sleep(Duration::from_millis(450));

    let video_width = mpv_get_i64(ctx, "video-params/w");
    let video_height = mpv_get_i64(ctx, "video-params/h");
    let video_codec = mpv_get_str(ctx, "video-codec");
    let gamma = mpv_get_str(ctx, "video-params/gamma").to_ascii_lowercase();
    let colormatrix = mpv_get_str(ctx, "video-params/colormatrix").to_ascii_lowercase();
    let primaries = mpv_get_str(ctx, "video-params/primaries").to_ascii_lowercase();
    let video_range = if colormatrix.contains("dolbyvision") || gamma.contains("dolby") {
        "DV"
    } else if gamma.contains("hlg") || gamma.contains("arib-std-b67") {
        "HLG"
    } else if gamma.contains("pq") || gamma.contains("smpte2084") || primaries.contains("bt.2020") {
        "HDR10"
    } else {
        "SDR"
    };
    let bitrate = mpv_get_i64(ctx, "video-bitrate");
    let container = mpv_get_str(ctx, "file-format");

    let mut audio_tracks = Vec::new();
    let mut sub_tracks = Vec::new();
    if let Ok(tr) = ctx.core.player_tracks(json!({})) {
        if let Some(arr) = tr
            .as_array()
            .or_else(|| tr.get("tracks").and_then(Value::as_array))
        {
            for t in arr {
                let kind = str_field(t, "type");
                let idx = t.get("id").and_then(Value::as_i64).unwrap_or(0);
                let codec = str_field(t, "codec");
                let lang = str_field(t, "lang");
                let title = str_field(t, "title");
                let channels = t.get("demux-channel-count").and_then(Value::as_i64).unwrap_or(0);
                if kind == "audio" {
                    audio_tracks.push(json!({
                        "index": idx,
                        "codec": codec,
                        "language": lang,
                        "title": title,
                        "channels": channels,
                    }));
                } else if kind == "sub" {
                    sub_tracks.push(json!({
                        "index": idx,
                        "codec": codec,
                        "language": lang,
                        "title": title,
                    }));
                }
            }
        }
    }

    let _ = ctx.core.localmedia_report_media_info(json!({
        "server_id": server_id,
        "item_id": item_id,
        "file_id": file_id,
        "duration_secs": duration_secs,
        "video_width": video_width,
        "video_height": video_height,
        "video_codec": video_codec,
        "video_range": video_range,
        "bitrate": bitrate,
        "container": container,
        "audio_tracks": audio_tracks,
        "sub_tracks": sub_tracks,
    }));
}
