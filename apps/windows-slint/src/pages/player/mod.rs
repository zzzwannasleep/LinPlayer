mod ai_sub;
mod controls;
mod danmaku;
mod drawers;
mod events;
mod helpers;
pub(crate) mod online_sub;
mod playback;
mod skip;
mod state;
mod surface;
mod tracks;
#[cfg(test)]
mod tests;

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Instant;

use slint::ComponentHandle;

use crate::player::{DanmakuLayout, VideoSurfaceHost};
use crate::{PlayerHostWindow, PlayerOverlayWindow};

use super::AppCtx;

#[allow(unused_imports)]
pub use helpers::{compute_temp_boost_speed, slint_key_to_mpv_name};
#[allow(unused_imports)]
pub use state::{PlayTarget, PlayerLaunchSpec};

use state::{ActivePlayItem, PlaybackClock, SeasonTrackPref, TrackRecord};

#[cfg(test)]
use events::compute_effective_buffer;
#[cfg(test)]
use helpers::{classify_osd_hover_zone, format_shortcut_badge, format_version_sublabel};
#[cfg(test)]
use skip::{
    SkipAction, decide_skip_action, format_intro_range_label, format_outro_range_label,
    skip_intro_window_max, skip_outro_window_min,
};
#[cfg(test)]
use state::CLOCK_MAX_EXTRAPOLATE_SECS;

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
    last_tracks: Arc<RwLock<Vec<TrackRecord>>>,
    season_tracks: Arc<RwLock<HashMap<String, SeasonTrackPref>>>,
    overlay_drop_installed: Mutex<bool>,
    /// 播放期真实元信息回填（每部影片加载后仅异步上报一次，绝不阻塞播放）
    media_info_reported: Arc<AtomicBool>,
    /// 退出软件前先在 UI 线程瞬时隐藏所有窗口并暂存待上报位置，由事件循环结束后的 stop_for_exit 同步落盘
    pending_exit_stop_pos: Mutex<Option<f64>>,
    /// 播放会话代数（每次起播/换集/停播递增，用于隔离异步在线字幕回调与防串集）
    playback_gen: Arc<AtomicU64>,
    /// mpv 字幕挂载/切换/移除串行锁（网络下载不持此锁，防止阻塞轨道操作）
    mpv_sub_lock: Arc<Mutex<()>>,
    /// 在线字幕会话状态（缓存结果、语种筛选、本次挂载的在线轨道表、自动提示）
    online_sub: Arc<Mutex<online_sub::OnlineSubState>>,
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
            active_item: Arc::new(RwLock::new(ActivePlayItem::default())),
            last_tracks: Arc::new(RwLock::new(Vec::new())),
            season_tracks: Arc::new(RwLock::new(HashMap::new())),
            overlay_drop_installed: Mutex::new(false),
            media_info_reported: Arc::new(AtomicBool::new(false)),
            pending_exit_stop_pos: Mutex::new(None),
            playback_gen: Arc::new(AtomicU64::new(0)),
            mpv_sub_lock: Arc::new(Mutex::new(())),
            online_sub: Arc::new(Mutex::new(online_sub::OnlineSubState::default())),
        });

        ctrl.wire_playback_callbacks(ctx, overlay);
        ctrl.wire_track_and_subtitle_callbacks(ctx, overlay);
        ctrl.wire_online_sub_callbacks(ctx, overlay);
        ctrl.wire_ai_sub_callbacks(ctx, overlay);
        ctrl.wire_media_and_skip_callbacks(ctx, overlay);
        ctrl.wire_danmaku_callbacks(ctx, overlay);
        ctrl.wire_window_and_panel_callbacks(ctx, overlay);
        ctrl.start_status_event_pump(ctx);

        ctrl
    }

    pub fn is_playing(&self) -> bool {
        *self.playing.lock().unwrap()
    }
}
