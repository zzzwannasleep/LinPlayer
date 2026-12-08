use std::collections::HashMap;
use std::path::Path;
use std::rc::Rc;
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
    InterpLevelData, PlayerOverlayWindow, ServerLineItem, StreamChoiceData, TrackItemData,
    win_chrome,
};

use super::{AppCtx, str_field};

struct PlaybackClock {
    base_pos: f64,
    duration: f64,
    paused: bool,
    muted: bool,
    speed: f64,
    pre_boost_speed: Option<f64>,
    audio_delay: f64,
    sub_delay: f64,
    updated_at: Instant,
    viewport_w: f64,
    viewport_h: f64,
    last_pointer_move: Instant,
    intro_range: Option<(f64, f64)>,
    outro_range: Option<(f64, f64)>,
    resume_prompt_until: Option<Instant>,
    eof_handled: bool,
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

pub struct PlayerController {
    host: Mutex<VideoSurfaceHost>,
    overlay: slint::Weak<PlayerOverlayWindow>,
    danmaku: Arc<RwLock<DanmakuLayout>>,
    playing: Arc<Mutex<bool>>,
    danmaku_on: Arc<Mutex<bool>>,
    clock: Arc<Mutex<PlaybackClock>>,
    active_item: Arc<RwLock<ActivePlayItem>>,
    last_tracks: Arc<RwLock<Vec<TrackRecord>>>,
    season_tracks: Arc<RwLock<HashMap<String, SeasonTrackPref>>>,
    overlay_drop_installed: Mutex<bool>,
    /// 退出软件前先在 UI 线程瞬时隐藏所有窗口并暂存待上报位置，由事件循环结束后的 stop_for_exit 同步落盘
    pending_exit_stop_pos: Mutex<Option<f64>>,
}

impl PlayerController {
    pub fn new(ctx: &AppCtx, overlay: &PlayerOverlayWindow) -> Arc<Self> {
        let ctrl = Arc::new(Self {
            host: Mutex::new(VideoSurfaceHost::new()),
            overlay: overlay.as_weak(),
            danmaku: Arc::new(RwLock::new(DanmakuLayout::default())),
            playing: Arc::new(Mutex::new(false)),
            danmaku_on: Arc::new(Mutex::new(true)),
            clock: Arc::new(Mutex::new(PlaybackClock {
                base_pos: 0.0,
                duration: 0.0,
                paused: false,
                muted: false,
                speed: 1.0,
                pre_boost_speed: None,
                audio_delay: 0.0,
                sub_delay: 0.0,
                updated_at: Instant::now(),
                viewport_w: 1280.0,
                viewport_h: 720.0,
                last_pointer_move: Instant::now(),
                intro_range: None,
                outro_range: None,
                resume_prompt_until: None,
                eof_handled: false,
            })),
            active_item: Arc::new(RwLock::new(ActivePlayItem::default())),
            last_tracks: Arc::new(RwLock::new(Vec::new())),
            season_tracks: Arc::new(RwLock::new(HashMap::new())),
            overlay_drop_installed: Mutex::new(false),
            pending_exit_stop_pos: Mutex::new(None),
        });

        // 播放 / 暂停
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_toggle_pause(move || {
                let (next_paused, cur_pos, cur_speed) = {
                    let mut c = ctrl_c.clock.lock().unwrap();
                    c.paused = !c.paused;
                    c.updated_at = Instant::now();
                    (c.paused, c.base_pos, c.speed)
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_paused(next_paused);
                    if next_paused {
                        ov.set_osd_visible(true);
                    }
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
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_seek(move |sec| {
                let (clamped_pos, cur_paused, cur_speed) = {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    if ck.duration <= 0.0 {
                        return;
                    }
                    ck.base_pos = (sec as f64).clamp(0.0, ck.duration);
                    ck.updated_at = Instant::now();
                    (ck.base_pos, ck.paused, ck.speed)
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
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    if ck.duration <= 0.0 {
                        return;
                    }
                    let now_pos = if ck.paused {
                        ck.base_pos
                    } else {
                        ck.base_pos + ck.updated_at.elapsed().as_secs_f64() * ck.speed
                    };
                    let next = (now_pos + delta as f64).clamp(0.0, ck.duration);
                    ck.base_pos = next;
                    ck.updated_at = Instant::now();
                    (next, ck.paused, ck.speed)
                };
                super::uhd::on_host_control(&ctx, target, cur_paused, cur_speed);
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_seek(json!({ "pos": target }));
                });
            });
        }

        // 音量 & 静音
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_set_volume(move |vol| {
                let clamped = vol.clamp(0.0, 130.0);
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_volume(clamped);
                    if clamped > 0.0 {
                        ov.set_muted(false);
                    }
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_volume(json!({ "volume": clamped }));
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_toggle_mute(move || {
                let next_muted = {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    ck.muted = !ck.muted;
                    ck.muted
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_muted(next_muted);
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_mute(json!({ "muted": next_muted }));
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
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    ck.speed = clamped;
                    (ck.base_pos, ck.paused)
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
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    if active {
                        if ck.pre_boost_speed.is_none() {
                            ck.pre_boost_speed = Some(ck.speed);
                        }
                        let base = ck.pre_boost_speed.unwrap_or(ck.speed);
                        let boosted = compute_temp_boost_speed(base);
                        ck.speed = boosted;
                        boosted
                    } else if let Some(orig) = ck.pre_boost_speed.take() {
                        ck.speed = orig;
                        orig
                    } else {
                        return;
                    }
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
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    ck.base_pos = 0.0;
                    ck.updated_at = Instant::now();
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
                    if c.core
                        .account_set_active_line(json!({
                            "server_id": sess.server,
                            "index": idx,
                        }))
                        .is_ok()
                    {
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
                    let _ = c.core.player_set_aspect_ratio(json!({ "ratio": r }));
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_select_shader(move |lvl| {
                let l = lvl.to_string();
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_active_shader(l.clone().into());
                }
                let c = ctx.clone();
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
                                c.toast("已关闭 Anime4K 画面增强", false);
                            } else {
                                c.toast("已启用 Anime4K 画面增强", false);
                            }
                        }
                        Err(e) => {
                            let _ = slint::invoke_from_event_loop(move || {
                                if let Some(ov) = ov_w.upgrade() {
                                    ov.set_active_shader("off".into());
                                }
                            });
                            c.toast(e.advice(), true);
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
            overlay.on_mark_skip_point(move |kind| {
                let item_id = ctrl_c.active_item.read().unwrap().item_id.clone();
                let (pos, dur) = {
                    let ck = ctrl_c.clock.lock().unwrap();
                    (ck.base_pos, ck.duration)
                };
                if item_id.is_empty() {
                    return;
                }
                let k = kind.to_string();
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let payload = match k.as_str() {
                        "intro" => json!({ "item_id": item_id, "intro_start": 0.0, "intro_end": pos, "outro_start": 0.0, "outro_end": 0.0, "outro_len": 0.0 }),
                        "outro" => json!({ "item_id": item_id, "intro_start": 0.0, "intro_end": 0.0, "outro_start": pos, "outro_end": dur, "outro_len": (dur - pos).max(0.0) }),
                        _ => json!({ "item_id": item_id, "intro_start": 0.0, "intro_end": 0.0, "outro_start": 0.0, "outro_end": 0.0, "outro_len": 0.0 }),
                    };
                    if c.core.player_set_skip_range(payload).is_ok() {
                        let msg = match k.as_str() {
                            "intro" => format!("已设片头结束于 {}", fmt_time(pos)),
                            "outro" => format!("已设片尾开始于 {}", fmt_time(pos)),
                            _ => "已清除手动片头片尾".into(),
                        };
                        c.toast(msg, false);
                        ctrl_bg.load_chapters(&c, &item_id, dur);
                    }
                });
            });
        }
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_trigger_skip_prompt(move || {
                let target = {
                    let ck = ctrl_c.clock.lock().unwrap();
                    if let Some((s, e)) = ck.intro_range {
                        if ck.base_pos >= s && ck.base_pos < e {
                            Some(e)
                        } else {
                            None
                        }
                    } else {
                        None
                    }
                };
                if let Some(pos) = target {
                    let c = ctx.clone();
                    std::thread::spawn(move || {
                        let _ = c.core.player_seek(json!({ "pos": pos }));
                    });
                } else {
                    // 片尾则跳下一集
                    let next_id = {
                        let act = ctrl_c.active_item.read().unwrap();
                        act.sibling_ids
                            .iter()
                            .position(|id| id == &act.item_id)
                            .and_then(|p| act.sibling_ids.get(p + 1).cloned())
                    };
                    if let Some(nid) = next_id {
                        ctrl_c.play_item(&ctx, nid);
                    }
                }
            });
        }

        // 弹幕开关 / 搜索 / 选集加载 / 本地弹幕
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_toggle_danmaku(move || {
                let next = {
                    let mut g = ctrl_c.danmaku_on.lock().unwrap();
                    *g = !*g;
                    *g
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_danmaku_enabled(next);
                }
                let c = ctx.clone();
                std::thread::spawn(move || {
                    let _ = c.core.player_set_danmaku_enabled(json!({ "enabled": next }));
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
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_drawer_tab(tab);
                    if !t.is_empty() {
                        ov.set_osd_visible(true);
                    } else {
                        ov.invoke_focus_player();
                    }
                }
                if t == "lines" {
                    ctrl_c.refresh_and_probe_lines(&ctx);
                } else if t == "quality" {
                    ctrl_c.refresh_shader_level(&ctx);
                    ctrl_c.refresh_interp_levels(&ctx);
                } else if t == "audio" || t == "subtitle" {
                    let c = ctx.clone();
                    let ctrl_bg = Arc::clone(&ctrl_c);
                    std::thread::spawn(move || ctrl_bg.refresh_tracks(&c));
                }
            });
        }

        // 全屏(走统一单出口契约 win_chrome::set_fullscreen_safe, UI_PC.md §3.3)
        {
            let ui_weak = ctx.ui.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_toggle_fullscreen(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    let want = !ui.window().is_fullscreen();
                    let fs = win_chrome::set_fullscreen_safe(ui.window(), want);
                    if let Some(ov) = ov_weak.upgrade() {
                        ov.set_is_fullscreen(fs);
                        ov.set_is_maximized(win_chrome::is_maximized(ui.window()));
                        win_chrome::focus_window(ov.window());
                        ov.invoke_focus_player();
                    }
                }
            });
        }

        // 播放页窗口拖拽与最小化 / 最大化 / 关闭（代理到主窗口，覆盖窗通过 WM_WINDOWPOSCHANGED 锁步跟随）
        {
            let ui_weak = ctx.ui.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_window_drag(move || {
                if let (Some(ui), Some(ov)) = (ui_weak.upgrade(), ov_weak.upgrade()) {
                    if !ui.window().is_fullscreen() {
                        win_chrome::begin_drag_from_overlay(ui.window(), ov.window());
                    }
                }
            });
        }
        {
            let ui_weak = ctx.ui.clone();
            overlay.on_window_minimize(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    win_chrome::minimize(ui.window());
                }
            });
        }
        {
            let ui_weak = ctx.ui.clone();
            let ov_weak = ctrl.overlay.clone();
            overlay.on_window_toggle_maximize(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    if ui.window().is_fullscreen() {
                        let fs = win_chrome::set_fullscreen_safe(ui.window(), false);
                        if let Some(ov) = ov_weak.upgrade() {
                            ov.set_is_fullscreen(fs);
                            ov.set_is_maximized(win_chrome::is_maximized(ui.window()));
                        }
                        return;
                    }
                    let maxed = win_chrome::toggle_maximize(ui.window());
                    ui.set_is_maximized(maxed);
                    if let Some(ov) = ov_weak.upgrade() {
                        ov.set_is_maximized(maxed);
                    }
                }
            });
        }
        // 播放页右上角退出键：仅退出播放回到主界面，绝不直接关闭整个软件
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

        // 左上角返回箭头：一步到位退出播放并回到软件主界面（绝不退出整个软件）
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
                if let Some(ui) = ctx.ui.upgrade() {
                    if ui.window().is_fullscreen() {
                        let fs = win_chrome::set_fullscreen_safe(ui.window(), false);
                        if let Some(ov) = ctrl_c.overlay.upgrade() {
                            ov.set_is_fullscreen(fs);
                        }
                        return;
                    }
                }
                ctrl_c.stop(&ctx);
            });
        }

        {
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_pointer_activity(move || {
                ctrl_c.clock.lock().unwrap().last_pointer_move = Instant::now();
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_osd_visible(true);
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
                if ev.name != "player.status" {
                    return;
                }
                if !*ctrl_c.playing.lock().unwrap() {
                    return;
                }
                let pos = ev.data.get("position").and_then(Value::as_f64).unwrap_or(0.0);
                let dur_raw = ev.data.get("duration").and_then(Value::as_f64).unwrap_or(0.0);
                let paused = ev.data.get("paused").and_then(Value::as_bool).unwrap_or(false);
                let eof = ev.data.get("eof").and_then(Value::as_bool).unwrap_or(false);
                let buffered = ev.data.get("buffered").and_then(Value::as_f64).unwrap_or(0.0);
                let vol = ev.data.get("volume").and_then(Value::as_f64).unwrap_or(100.0);
                let speed_bps = ev
                    .data
                    .get("cache_speed")
                    .or_else(|| ev.data.get("net_speed"))
                    .and_then(Value::as_f64)
                    .unwrap_or(0.0);
                // UI_PC.md §8.2: 缓冲速度 0 或负数 -> 什么都不画
                let net_text = if speed_bps >= 1_048_576.0 {
                    format!("{:.1} MB/s", speed_bps / 1_048_576.0)
                } else if speed_bps >= 1024.0 {
                    format!("{:.0} KB/s", speed_bps / 1024.0)
                } else {
                    String::new()
                };

                let (dur, skip_label, should_finish, cur_speed) = {
                    let mut ck = ctrl_c.clock.lock().unwrap();
                    // UI_PC.md §8.4: 不许用 0 盖掉已知时长
                    if dur_raw > 0.0 {
                        ck.duration = dur_raw;
                    }
                    let eff_dur = ck.duration;
                    ck.base_pos = pos;
                    ck.paused = paused;
                    ck.updated_at = Instant::now();

                    let mut skip = String::new();
                    if let Some((s, e)) = ck.intro_range {
                        if pos >= s && pos < e {
                            skip = "跳过片头".into();
                        }
                    }
                    if skip.is_empty() {
                        if let Some((s, e)) = ck.outro_range {
                            if pos >= s && pos < e {
                                skip = "跳过片尾 · 下一集".into();
                            }
                        }
                    }
                    let fire_eof = eof && !ck.eof_handled && eff_dur > 10.0;
                    if fire_eof {
                        ck.eof_handled = true;
                    }
                    (eff_dur, skip, fire_eof, ck.speed)
                };

                if super::uhd::is_watch_party_active() {
                    super::uhd::on_player_status(&ctx_sub, pos, paused, cur_speed, should_finish);
                }

                let time_text = format!("{} / {}", fmt_time(pos), fmt_time(dur));
                // #67: 实时同步防待机状态（播放中防息屏，暂停即恢复系统电源策略）
                win_chrome::set_keep_awake(win_chrome::should_keep_awake(true, paused));
                let ov_weak = ctrl_c.overlay.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ov) = ov_weak.upgrade() {
                        ov.set_position_secs(pos as f32);
                        ov.set_buffered_secs(buffered as f32);
                        ov.set_duration_secs(dur as f32);
                        ov.set_paused(paused);
                        ov.set_volume(vol as f32);
                        ov.set_time_text(time_text.into());
                        ov.set_net_speed_text(net_text.into());
                        ov.set_skip_prompt_text(skip_label.into());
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
        ov.invoke_pointer_activity();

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

        std::thread::spawn(move || {
            let mut dm_title = String::new();
            let mut dm_alt_titles: Vec<String> = Vec::new();
            let mut dm_file_name = String::new();
            let mut dm_season_no: Option<i64> = None;
            let mut dm_episode_no: Option<i64> = None;
            let mut dm_genres: Vec<String> = Vec::new();
            let mut dm_bgm_id: Option<i64> = None;
            let mut series_id = String::new();
            let mut season_id = String::new();
            let mut runtime_secs = 0.0f64;
            let mut movie_parts: Vec<Value> = Vec::new();

            if let Ok(detail) = ctx_bg
                .core
                .emby_item_detail(sess.to_args_with(json!({ "item_id": item_id })))
            {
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
                dm_file_name = str_field(&detail, "file_name");
                series_id = str_field(&detail, "series_id");
                season_id = str_field(&detail, "season_id");
                runtime_secs = detail
                    .get("runtime_secs")
                    .and_then(Value::as_f64)
                    .unwrap_or(0.0);
                // 仅 Episode 传 season_no / episode_no，电影明确不传避免误匹配为 E1 (同 Rodel #484)
                if raw_type == "Episode" {
                    dm_season_no = detail.get("season_no").and_then(Value::as_i64);
                    dm_episode_no = detail.get("episode_no").and_then(Value::as_i64);
                }
                dm_bgm_id = detail.get("bgm_id").and_then(Value::as_i64).filter(|n| *n > 0);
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
                dm_title = if series.is_empty() {
                    name
                } else {
                    if !name.is_empty() && name != series {
                        dm_alt_titles.push(name);
                    }
                    series
                };
                let ov_weak = ctrl_bg.overlay.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ov) = ov_weak.upgrade() {
                        ov.set_media_title(title.into());
                        ov.set_media_subtitle(sub.into());
                    }
                });
            }

            {
                let mut act = ctrl_bg.active_item.write().unwrap();
                act.item_id = item_id.clone();
                act.server = sess.server.clone();
                act.series_id = series_id.clone();
                act.season_id = season_id.clone();
                act.local_path.clear();
            }

            let mut play_args = json!({
                "item_id": item_id,
                "resume_secs": resume_override,
            });
            if !ms_id.is_empty() {
                play_args["media_source_id"] = json!(ms_id);
            }
            let play_res = match ctx_bg.core.player_play(sess.to_args_with(play_args)) {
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

            // 并发补齐: 轨道 / 章节与片头片尾 / 版本列表 / 全量分页选集 / 完整弹幕匹配
            ctrl_bg.load_chapters(&ctx_bg, &item_id, runtime_secs);
            ctrl_bg.load_versions(&ctx_bg, &sess, &item_id, &ms_id);
            if !season_id.is_empty() || !series_id.is_empty() {
                let target_parent = if !season_id.is_empty() {
                    season_id
                } else {
                    series_id
                };
                ctrl_bg.load_episode_drawer(&ctx_bg, &sess, &target_parent, &item_id);
            } else if movie_parts.len() > 1 {
                // #68: 多 CD 电影装入分段队列，支持选段播放与 CD1 播完自动连播 CD2
                ctrl_bg.load_parts_drawer(&ctx_bg, &sess, &movie_parts, &item_id);
            }

            std::thread::sleep(Duration::from_millis(450));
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
                if let Ok(items) = ctx_bg
                    .core
                    .danmaku_auto_load(json!({ "input": input }))
                {
                    ctrl_bg.apply_danmaku_items(&ctx_bg, items);
                }
            }
            let _ = parent_hwnd;
        });
    }

    /// 播放已下载离线条目(UI_PC.md §7.9: 走核心层 player.playLocal, 进度同步服务器与本地)。
    pub fn play_downloaded(self: &Arc<Self>, ctx: &AppCtx, download_id: String) {
        let Some(_) = self.prepare_surface(ctx) else {
            return;
        };
        let ctx_bg = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        std::thread::spawn(move || {
            if let Err(e) = ctx_bg.core.player_play_local(json!({
                "id": download_id,
                "resume_secs": 0,
            })) {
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
        let title_ui = file_name.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_media_title(title_ui.into());
                ov.set_media_subtitle("本地文件播放".into());
            }
        });
        let ctx_bg = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        std::thread::spawn(move || {
            if let Err(e) = ctx_bg.core.player_play_url(json!({
                "url": path,
                "title": file_name,
                "start_secs": saved_resume,
            })) {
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
        let ui = ctx.ui.upgrade()?;
        let Some(parent_hwnd) = hwnd_from_slint_window(ui.window()) else {
            ctx.toast("无法获取 Win32 窗口句柄", true);
            return None;
        };

        let init_dm_on = ui.get_pref_danmaku_enabled();
        let init_dm_op = (ui.get_pref_danmaku_opacity() / 100.0).clamp(0.2, 1.0);
        let init_sub_scale = ui.get_pref_sub_scale().clamp(0.5, 2.0);
        let init_sub_pos = (ui.get_pref_sub_position().round() as i32).clamp(0, 150);
        let init_speed = ui
            .get_pref_default_speed()
            .as_str()
            .trim()
            .trim_end_matches('x')
            .parse::<f64>()
            .unwrap_or(1.0)
            .clamp(0.25, 4.0);
        *self.danmaku_on.lock().unwrap() = init_dm_on;
        win_chrome::set_keep_awake_on_current_thread(true);

        ui.set_playing_active(true);
        let (w, h) = client_size(parent_hwnd);
        {
            let mut host = self.host.lock().unwrap();
            host.attach(parent_hwnd, &ctx.core, w, h);
        }
        {
            let mut ck = self.clock.lock().unwrap();
            ck.base_pos = 0.0;
            ck.duration = 0.0;
            ck.paused = false;
            ck.speed = init_speed;
            ck.pre_boost_speed = None;
            ck.audio_delay = 0.0;
            ck.sub_delay = 0.0;
            ck.intro_range = None;
            ck.outro_range = None;
            ck.resume_prompt_until = None;
            ck.eof_handled = false;
            ck.updated_at = Instant::now();
            ck.last_pointer_move = Instant::now();
            ck.viewport_w = w as f64;
            ck.viewport_h = h as f64;
        }
        let already_looping = {
            let mut pl = self.playing.lock().unwrap();
            let prev = *pl;
            *pl = true;
            prev
        };

        if let Some(ov) = self.overlay.upgrade() {
            ov.set_media_title("正在缓冲...".into());
            ov.set_media_subtitle("".into());
            ov.set_osd_visible(true);
            ov.set_drawer_tab("".into());
            ov.set_is_maximized(win_chrome::is_maximized(ui.window()));
            ov.set_skip_prompt_text("".into());
            ov.set_resume_prompt_text("".into());
            ov.set_boost_active(false);
            ov.set_speed(init_speed as f32);
            ov.set_audio_delay_text("+0.0s".into());
            ov.set_sub_delay_text("+0.0s".into());
            ov.set_sub_scale(init_sub_scale);
            ov.set_sub_position(init_sub_pos);
            ov.set_danmaku_enabled(init_dm_on);
            ov.set_danmaku_opacity(init_dm_op);
            ov.set_chapters(ModelRc::from(Rc::new(VecModel::<ChapterMarkData>::default())));
            let _ = ov.show();
            let vid_hwnd = self.host.lock().unwrap().video_hwnd();
            win_chrome::attach_player_overlay(ui.window(), ov.window(), vid_hwnd);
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
            // 几何同步 + 弹幕渲染(含倍速插值) + 悬浮鼠标唤醒/3.2秒空闲渐隐
            let ctrl_tick = Arc::clone(self);
            std::thread::spawn(move || {
                let mut frame_idx: u32 = 0;
                let mut display_hz = win_chrome::monitor_refresh_hz(parent_hwnd);
                let mut last_cursor: Option<(i32, i32)> = None;
                while *ctrl_tick.playing.lock().unwrap() {
                    let tick_start = Instant::now();
                    frame_idx = frame_idx.wrapping_add(1);
                    if frame_idx % 120 == 0 {
                        display_hz = win_chrome::monitor_refresh_hz(parent_hwnd);
                    }
                    let sync_every = (display_hz / 20.0).round().max(2.0) as u32;
                    let sync_geo = frame_idx % sync_every == 0;

                    // 仅当本播放窗在前台且未最小化时才由鼠标移动唤醒 OSD，绝不在切换到别的软件时弹出压过屏幕
                    let mut wake_osd = false;
                    if sync_geo {
                        let is_fg = win_chrome::is_player_window_foreground(parent_hwnd);
                        if !is_fg {
                            last_cursor = None;
                        } else {
                            let mut pt = POINT::default();
                            let mut wrc = RECT::default();
                            let ok = unsafe {
                                GetCursorPos(&mut pt).is_ok()
                                    && GetWindowRect(HWND(parent_hwnd as *mut std::ffi::c_void), &mut wrc)
                                        .is_ok()
                            };
                            if ok {
                                let inside = pt.x >= wrc.left
                                    && pt.x <= wrc.right
                                    && pt.y >= wrc.top
                                    && pt.y <= wrc.bottom;
                                if inside {
                                    let moved = match last_cursor {
                                        Some((lx, ly)) => (pt.x - lx).abs() >= 2 || (pt.y - ly).abs() >= 2,
                                        None => false,
                                    };
                                    last_cursor = Some((pt.x, pt.y));
                                    if moved {
                                        ctrl_tick.clock.lock().unwrap().last_pointer_move = Instant::now();
                                        wake_osd = true;
                                    }
                                } else {
                                    last_cursor = None;
                                }
                            }
                        }
                    }

                    let (now_pos, vw, vh, idle_hide, expire_resume_pill) = {
                        let mut ck = ctrl_tick.clock.lock().unwrap();
                        let pos = if ck.paused {
                            ck.base_pos
                        } else {
                            ck.base_pos + ck.updated_at.elapsed().as_secs_f64() * ck.speed
                        };
                        let expired = ck
                            .resume_prompt_until
                            .map(|t| Instant::now() >= t)
                            .unwrap_or(false);
                        if expired {
                            ck.resume_prompt_until = None;
                        }
                        (
                            pos,
                            ck.viewport_w.max(1.0),
                            ck.viewport_h.max(1.0),
                            !ck.paused && ck.last_pointer_move.elapsed() > Duration::from_millis(3200),
                            expired,
                        )
                    };

                    let dm_lines: Vec<DanmakuLineData> = if *ctrl_tick.danmaku_on.lock().unwrap() {
                        let layout = ctrl_tick.danmaku.read().unwrap();
                        layout
                            .active_at(now_pos, vw, vh)
                            .into_iter()
                            .take(90)
                            .map(|(x, y, it)| DanmakuLineData {
                                text: SharedString::from(it.text.as_str()),
                                x_frac: (x / vw) as f32,
                                row: ((y / 32.0).max(0.0) as i32).min(14),
                                color: Color::from_rgb_u8(
                                    ((it.color >> 16) & 0xFF) as u8,
                                    ((it.color >> 8) & 0xFF) as u8,
                                    (it.color & 0xFF) as u8,
                                ),
                            })
                            .collect()
                    } else {
                        Vec::new()
                    };

                    let ov_weak = ctrl_tick.overlay.clone();
                    let ctrl_inner = Arc::clone(&ctrl_tick);
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ov) = ov_weak.upgrade() {
                            if sync_geo {
                                ctrl_inner.sync_overlay_geometry(parent_hwnd, &ov);
                            }
                            if wake_osd && !ov.get_osd_visible() {
                                ov.set_osd_visible(true);
                            } else if idle_hide && ov.get_drawer_tab().is_empty() && ov.get_osd_visible() {
                                ov.set_osd_visible(false);
                            }
                            if expire_resume_pill {
                                ov.set_resume_prompt_text("".into());
                            }
                            ov.set_danmaku_lines(ModelRc::from(Rc::new(VecModel::from(dm_lines))));
                        }
                    });
                    let target_interval = Duration::from_micros(
                        (1_000_000.0 / display_hz.clamp(30.0, 240.0)).round() as u64,
                    );
                    let elapsed = tick_start.elapsed();
                    if target_interval > elapsed {
                        std::thread::sleep(target_interval - elapsed);
                    }
                }
            });
        }

        Some(parent_hwnd)
    }

    fn apply_danmaku_items(&self, ctx: &AppCtx, items: Value) {
        let _ = ctx.core.player_danmaku_set(json!({ "items": items }));
        if let Ok(layout_json) = ctx.core.player_danmaku_layout(json!({})) {
            if let Some(parsed) = DanmakuLayout::from_json(&layout_json) {
                *self.danmaku.write().unwrap() = parsed;
            }
        }
    }

    fn load_chapters(&self, ctx: &AppCtx, item_id: &str, runtime_secs: f64) {
        let Ok(ch) = ctx.core.player_chapter_info(json!({
            "item_id": item_id,
            "runtime_secs": runtime_secs,
        })) else {
            return;
        };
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
        {
            let mut ck = self.clock.lock().unwrap();
            ck.intro_range = intro;
            ck.outro_range = outro;
        }
        let mut marks = Vec::new();
        if runtime_secs > 0.0 {
            if let Some(arr) = ch.get("chapters").and_then(Value::as_array) {
                for c in arr {
                    let start = c.get("start_secs").and_then(Value::as_f64).unwrap_or(0.0);
                    let title = str_field(c, "name");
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
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_chapters(ModelRc::from(Rc::new(VecModel::from(marks))));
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
        let rows: Vec<StreamChoiceData> = arr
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
                StreamChoiceData {
                    id: SharedString::from(id),
                    label: SharedString::from(name),
                    sublabel: SharedString::new(),
                    active,
                }
            })
            .collect();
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

    fn refresh_and_probe_lines(&self, ctx: &AppCtx) {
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
            if let Some(arr) = list.as_array() {
                for acc in arr {
                    if str_field(acc, "server") != sess.server {
                        continue;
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
                                latency_text: SharedString::from("测速中..."),
                                latency_tier: SharedString::from("pending"),
                                active: idx == act,
                            });
                        }
                    }
                    if items.is_empty() {
                        items.push(ServerLineItem {
                            index: 0,
                            name: SharedString::from("主线路"),
                            url: SharedString::new(),
                            latency_text: SharedString::from("测速中..."),
                            latency_tier: SharedString::from("pending"),
                            active: true,
                        });
                    }
                    break;
                }
            }
            let cnt = items.len();
            let ov_w = ov_weak.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_w.upgrade() {
                    ov.set_drawer_lines(ModelRc::from(Rc::new(VecModel::from(items))));
                }
            });
            for idx in 0..cnt {
                let c2 = c.clone();
                let srv = sess.server.clone();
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

    fn refresh_shader_level(&self, ctx: &AppCtx) {
        let c = ctx.clone();
        let ov_weak = self.overlay.clone();
        std::thread::spawn(move || {
            let Ok(v) = c.core.player_shader_levels(json!({})) else {
                return;
            };
            let active = v
                .as_array()
                .and_then(|arr| {
                    arr.iter()
                        .find(|it| it.get("selected").and_then(Value::as_bool).unwrap_or(false))
                        .map(|it| str_field(it, "id"))
                })
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "off".to_string());
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_active_shader(active.into());
                }
            });
        });
    }

    fn refresh_interp_levels(&self, ctx: &AppCtx) {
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

    pub fn refresh_tracks(&self, ctx: &AppCtx) {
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
        if let Ok(mut g) = self.last_tracks.write() {
            *g = records;
        }
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_audio_tracks(ModelRc::from(Rc::new(VecModel::from(audio))));
                ov.set_subtitle_tracks(ModelRc::from(Rc::new(VecModel::from(sub))));
            }
        });
    }

    pub fn stop(&self, ctx: &AppCtx) {
        super::uhd::on_player_stopped();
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

        if let Some(ui) = ctx.ui.upgrade() {
            win_chrome::detach_player_overlay(ui.window());
        }
        if let Some(ov) = self.overlay.upgrade() {
            ov.set_drawer_tab("".into());
            let _ = ov.hide();
        }
        {
            let mut host = self.host.lock().unwrap();
            host.hide();
            host.detach(&ctx.core);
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
        if let Some(ui) = ctx.ui.upgrade() {
            win_chrome::detach_player_overlay(ui.window());
        }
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

#[cfg(test)]
mod tests {
    use super::*;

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
}
