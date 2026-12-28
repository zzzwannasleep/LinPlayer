use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};

use crate::pages::{AppCtx, str_field};
use crate::win_chrome;

use super::helpers::fmt_time;
use super::skip::{SkipAction, decide_skip_action};
use super::PlayerController;

impl PlayerController {
    pub(super) fn start_status_event_pump(self: &Arc<Self>, ctx: &AppCtx) {
        let ctrl = self;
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

                if crate::pages::uhd::is_watch_party_active() {
                    crate::pages::uhd::on_player_status(&ctx_sub, pos, paused, cur_speed, should_finish);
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

    }
}

/// 合并 mpv 解复用缓存前沿与多线程预取本地环形缓存区间，返回 `(有效已缓冲秒数, 是否已全部缓冲完毕)`。
pub(super) fn compute_effective_buffer(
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

pub(super) fn mpv_get_str(ctx: &AppCtx, prop: &str) -> String {
    let Some(v) = mpv_get_val(ctx, prop) else {
        return String::new();
    };
    v.as_str().map(str::trim).unwrap_or("").to_string()
}

/// 异步从 libmpv 读取真实分辨率/编码/HDR/码率/容器/轨道并调用 `localmedia.reportMediaInfo` 回填。
pub(super) fn report_mpv_media_info_async(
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
