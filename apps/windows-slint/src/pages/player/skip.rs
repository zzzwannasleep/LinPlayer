use std::sync::Arc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};

use crate::pages::{AppCtx, str_field};
use crate::{PlayerOverlayWindow, win_chrome};

use super::helpers::{apply_aspect_ratio, fmt_time};
use super::PlayerController;

impl PlayerController {
    pub(super) fn wire_media_and_skip_callbacks(
        self: &Arc<Self>,
        ctx: &AppCtx,
        overlay: &PlayerOverlayWindow,
    ) {
        let ctrl = self;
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
                crate::pages::settings::update_playback_bool(&ctx, "skip_auto".into(), auto_on);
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

    }

    pub(super) fn sync_skip_ui_to_overlay(&self, ov: &PlayerOverlayWindow) {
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

    pub(super) fn save_manual_skip_update(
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

    pub(super) fn execute_skip_now(self: &Arc<Self>, ctx: &AppCtx) {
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

    pub(super) fn perform_skip_action(self: &Arc<Self>, ctx: &AppCtx, action: SkipAction, is_auto: bool) {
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

}

#[derive(Debug, Clone, Copy, PartialEq)]
pub(super) enum SkipAction {
    SeekIntro(f64, f64),
    SeekOutroPreview(f64, f64),
    NextEpisodeOutro,
}

pub(super) fn decide_skip_action(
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

pub(super) fn skip_intro_window_max(dur: f64, intro_end: f64) -> f64 {
    if dur <= 1.0 {
        return 600.0_f64.max(intro_end + 60.0);
    }
    let base = (dur * 0.45).min(600.0).max(60.0_f64.min(dur));
    let needed = if intro_end > 0.0 { (intro_end + 60.0).min(dur) } else { 0.0 };
    base.max(needed).clamp(1.0, dur)
}

pub(super) fn skip_outro_window_min(dur: f64, outro_start: f64) -> f64 {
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

pub(super) fn format_intro_range_label(start: f64, end: f64) -> String {
    if end <= start + 0.5 {
        return "未设置".into();
    }
    if start >= 3.0 {
        format!("跳过 {} · 留开头 {}", fmt_time(end - start), fmt_time(start))
    } else {
        format!("跳过 {}", fmt_time(end - start))
    }
}

pub(super) fn format_outro_range_label(start: f64, end: f64, dur: f64) -> String {
    if end <= start + 0.5 {
        return "未设置".into();
    }
    if dur > 0.0 && end < dur - 5.0 {
        format!("跳过 {} · 留预告 {}", fmt_time(end - start), fmt_time(dur - end))
    } else {
        format!("跳过 {} · 切下一集", fmt_time(end - start))
    }
}

