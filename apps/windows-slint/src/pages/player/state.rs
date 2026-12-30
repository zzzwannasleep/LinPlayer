use std::time::{Duration, Instant};

use crate::pages::AppCtx;

use super::helpers::compute_temp_boost_speed;

pub(super) const CLOCK_DEADBAND_SECS: f64 = 0.030;
pub(super) const CLOCK_HARD_SNAP_SECS: f64 = 1.0;
pub(super) const CLOCK_MAX_EXTRAPOLATE_SECS: f64 = 0.6;
pub(super) const CLOCK_PLL_TAU_SECS: f64 = 0.25;

pub(super) struct PlaybackClock {
    pub(super) base_pos: f64,
    pub(super) duration: f64,
    pub(super) paused: bool,
    pub(super) buffering: bool,
    pub(super) muted: bool,
    pub(super) speed: f64,
    pub(super) pre_boost_speed: Option<f64>,
    pub(super) drift_error: f64,
    pub(super) audio_delay: f64,
    pub(super) sub_delay: f64,
    pub(super) updated_at: Instant,
    pub(super) last_status_at: Instant,
    pub(super) viewport_w: f64,
    pub(super) viewport_h: f64,
    pub(super) scale_factor: f64,
    pub(super) danmaku_area: f64,
    pub(super) parent_hwnd: isize,
    pub(super) in_top_zone: bool,
    pub(super) in_bottom_zone: bool,
    pub(super) last_top_hover: Option<Instant>,
    pub(super) last_bottom_hover: Option<Instant>,
    pub(super) bottom_peek_until: Option<Instant>,
    pub(super) seek_dragging: bool,
    pub(super) drawer_open: bool,
    pub(super) intro_range: Option<(f64, f64)>,
    pub(super) outro_range: Option<(f64, f64)>,
    pub(super) skip_auto: bool,
    pub(super) skip_source: String,
    pub(super) skip_has_manual: bool,
    pub(super) intro_auto_skipped: bool,
    pub(super) outro_auto_skipped: bool,
    pub(super) chapters_loaded_dur: f64,
    pub(super) chapters: Vec<(f64, String)>,
    pub(super) skip_editing_open: bool,
    pub(super) resume_prompt_until: Option<Instant>,
    pub(super) eof_handled: bool,
}

impl PlaybackClock {
    pub(super) fn effective_now(&self, now: Instant) -> Instant {
        let cap = self.last_status_at + Duration::from_secs_f64(CLOCK_MAX_EXTRAPOLATE_SECS);
        if now > cap { cap } else { now }
    }

    /// 将 `(eff - updated_at) * speed` 与本帧应吸收的软锁相环漂移误差折算回 `base_pos`。
    /// 暂停或缓冲中立即冻结；若长时间未收到 `player.status` 则受 `CLOCK_MAX_EXTRAPOLATE_SECS` 外推上限保护。
    pub(super) fn commit_at(&mut self, now: Instant) -> f64 {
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
    pub(super) fn sync_from_status(&mut self, status_pos: f64, paused: bool, buffering: bool, now: Instant) {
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

    pub(super) fn toggle_pause(&mut self, now: Instant) -> (bool, f64, f64) {
        self.commit_at(now);
        self.paused = !self.paused;
        self.drift_error = 0.0;
        self.updated_at = now;
        self.last_status_at = now;
        (self.paused, self.base_pos, self.speed)
    }

    pub(super) fn set_speed(&mut self, next_speed: f64, now: Instant) -> (f64, bool) {
        self.commit_at(now);
        self.speed = next_speed;
        self.updated_at = now;
        self.last_status_at = now;
        (self.base_pos, self.paused)
    }

    pub(super) fn set_temp_boost(&mut self, active: bool, now: Instant) -> Option<f64> {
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

    pub(super) fn seek_to(&mut self, target: f64, now: Instant) -> f64 {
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
pub(super) struct ActivePlayItem {
    pub(super) item_id: String,
    pub(super) server: String,
    pub(super) series_id: String,
    pub(super) season_id: String,
    pub(super) local_path: String,
    pub(super) sibling_ids: Vec<String>,
    pub(super) title: String,
    pub(super) aliases: Vec<String>,
    pub(super) file_name: String,
    pub(super) tmdb_id: String,
    pub(super) imdb_id: String,
    pub(super) is_movie: bool,
    pub(super) season: i32,
    pub(super) episode: i32,
    pub(super) is_local_file: bool,
    pub(super) genres: Vec<String>,
    pub(super) bgm_id: Option<i64>,
}

impl ActivePlayItem {
    pub(super) fn season_scope(&self) -> Option<String> {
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
pub(super) struct TrackRecord {
    pub(super) id: String,
    pub(super) kind: String,
    pub(super) title: String,
    pub(super) lang: String,
}

#[derive(Clone, Debug)]
pub(super) struct TrackSig {
    pub(super) lang: String,
    pub(super) title: String,
    pub(super) disabled: bool,
}

#[derive(Clone, Default, Debug)]
pub(super) struct SeasonTrackPref {
    pub(super) audio: Option<TrackSig>,
    pub(super) sub: Option<TrackSig>,
    pub(super) secondary_sub: Option<TrackSig>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PlayTarget {
    Default,
    Internal,
    External,
}

#[derive(Clone, serde::Serialize, serde::Deserialize)]
pub struct PlayerLaunchSpec {
    pub mode: String, // "item" | "downloaded" | "local_file" | "source_entry"
    pub item_id: String,
    pub resume_override: f64,
    pub download_id: String,
    pub local_path: String,
    #[serde(default)]
    pub entry_id: String,
    #[serde(default)]
    pub entry_name: String,
    pub session: Option<crate::core::Session>,
    pub selected_media_source_id: String,
    pub selected_tracks_for_item: String,
    pub selected_audio_index: Option<String>,
    pub selected_sub_index: Option<String>,
    pub detail_season_episodes: Vec<crate::pages::detail::DetailEpisodeMeta>,
}

impl PlayerLaunchSpec {
    pub(super) fn from_ctx(ctx: &AppCtx, mode: &str) -> Self {
        Self {
            mode: mode.to_string(),
            item_id: String::new(),
            resume_override: 0.0,
            download_id: String::new(),
            local_path: String::new(),
            entry_id: String::new(),
            entry_name: String::new(),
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

pub(super) fn spawn_player_window(ctx: &AppCtx, spec: &PlayerLaunchSpec) -> anyhow::Result<()> {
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
