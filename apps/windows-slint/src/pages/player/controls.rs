use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use linplayer_core::LinPlayerCommands;
use serde_json::json;
use slint::{ComponentHandle, SharedString};

use crate::pages::AppCtx;
use crate::{PlayerOverlayWindow, win_chrome};

use super::helpers::{compute_osd_visibility, fmt_time};
use super::PlayerController;

impl PlayerController {
    pub(super) fn wire_playback_callbacks(
        self: &Arc<Self>,
        ctx: &AppCtx,
        overlay: &PlayerOverlayWindow,
    ) {
        let ctrl = self;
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
                crate::pages::uhd::on_host_control(&ctx, cur_pos, next_paused, cur_speed);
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
                crate::pages::uhd::on_host_control(&ctx, clamped_pos, cur_paused, cur_speed);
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
                crate::pages::uhd::on_host_control(&ctx, target, cur_paused, cur_speed);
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
                crate::pages::uhd::on_host_control(&ctx, cur_pos, cur_paused, clamped);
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

    }

    pub(super) fn wire_window_and_panel_callbacks(
        self: &Arc<Self>,
        ctx: &AppCtx,
        overlay: &PlayerOverlayWindow,
    ) {
        let ctrl = self;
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

    }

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

}
