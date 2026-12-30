use std::rc::Rc;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Color, ComponentHandle, Model, ModelRc, PhysicalPosition, PhysicalSize, SharedString, VecModel};
use windows::Win32::Foundation::{HWND, RECT};
use windows::Win32::UI::WindowsAndMessaging::{
    GetClientRect, GetWindowRect, IsIconic, SW_HIDE, SW_SHOWNOACTIVATE, SWP_NOACTIVATE,
    SWP_NOZORDER, SetWindowPos, ShowWindow,
};

use crate::pages::AppCtx;
use crate::{ChapterMarkData, DanmakuLineData, PlayerOverlayWindow, win_chrome};

use super::helpers::{
    client_size, compute_osd_visibility, fmt_time, format_shortcut_badge, hwnd_from_slint_window,
    load_persisted_aspect, sample_cursor_osd_zones,
};
use super::PlayerController;

impl PlayerController {
    pub(super) fn prepare_surface(self: &Arc<Self>, ctx: &AppCtx) -> Option<isize> {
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


    pub(super) fn show_resume_prompt(&self, secs: f64) {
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


    pub fn stop(&self, ctx: &AppCtx) {
        crate::pages::uhd::on_player_stopped();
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
        let was_playing = {
            let mut g = self.playing.lock().unwrap();
            let w = *g;
            *g = false;
            w
        };
        win_chrome::set_keep_awake_on_current_thread(false);
        self.reset_online_sub_session(ctx, false);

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

    pub(super) fn stop_inner(&self, ctx: &AppCtx, wait_report: bool) {
        let was_playing = {
            let mut g = self.playing.lock().unwrap();
            let w = *g;
            *g = false;
            w
        };
        // #67: 停播立即释放防待机状态，恢复系统电源休眠策略
        win_chrome::set_keep_awake_on_current_thread(false);
        self.reset_online_sub_session(ctx, false);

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

    pub(super) fn refresh_cursor_hover_zones(&self) -> (bool, bool) {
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

    pub(super) fn sync_overlay_geometry(&self, parent_hwnd: isize, ov: &PlayerOverlayWindow) {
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
