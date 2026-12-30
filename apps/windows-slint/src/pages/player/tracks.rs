use std::rc::Rc;
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::Instant;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::pages::{AppCtx, str_field};
use crate::{InterpLevelData, PlayerOverlayWindow, ShaderLevelData, TrackItemData, win_chrome};

use super::helpers::slint_key_to_mpv_name;
use super::state::{TrackRecord, TrackSig};
use super::PlayerController;

impl PlayerController {
    pub(super) fn wire_track_and_subtitle_callbacks(
        self: &Arc<Self>,
        ctx: &AppCtx,
        overlay: &PlayerOverlayWindow,
    ) {
        let ctrl = self;
        // 切音轨 / 主字幕 / 副字幕 / 外挂字幕 / 延迟调节（同步写入按季轨道记忆，持 mpv_sub_lock 串行保护）
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_select_track(move |kind, id| {
                let k = kind.to_string();
                let tid = id.to_string();
                let expected_gen = ctrl_c.playback_gen.load(Ordering::Acquire);
                ctrl_c.remember_manual_track(&k, &tid);
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let _guard = if k == "sub" {
                        Some(ctrl_bg.mpv_sub_lock.lock().unwrap_or_else(|e| e.into_inner()))
                    } else {
                        None
                    };
                    if ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                        return;
                    }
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
                let expected_gen = ctrl_c.playback_gen.load(Ordering::Acquire);
                ctrl_c.remember_manual_track("secondary_sub", &sid);
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_active_secondary_sub(sid.clone().into());
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    let _guard = ctrl_bg.mpv_sub_lock.lock().unwrap_or_else(|e| e.into_inner());
                    if ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                        return;
                    }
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
                        let subtitle = crate::pages::settings::shader_subtitle_for(&id).to_string();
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


    pub(super) fn remember_manual_track(&self, kind: &str, track_id: &str) {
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

    pub(super) fn apply_remembered_season_tracks(&self, ctx: &AppCtx) {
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
            let online_owned = kind == "sub" && self.is_online_owned_track(&id);
            let item = TrackItemData {
                id: SharedString::from(id),
                kind: SharedString::from(kind.as_str()),
                title: SharedString::from(title),
                lang: SharedString::from(lang),
                selected,
                online_owned,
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

}
