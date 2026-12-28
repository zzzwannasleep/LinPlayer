use std::rc::Rc;
use std::sync::Arc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images;
use crate::pages::{AppCtx, str_field};
use crate::{ChapterMarkData, EpisodeItemData, ServerLineItem, StreamChoiceData};

use super::helpers::format_version_sublabel;
use super::PlayerController;

impl PlayerController {
    pub(super) fn load_chapters(self: &Arc<Self>, ctx: &AppCtx, item_id: &str, runtime_secs: f64) {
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

    pub(super) fn load_versions(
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

    pub(super) fn load_episode_drawer(
        &self,
        ctx: &AppCtx,
        sess: &crate::core::Session,
        parent_id: &str,
        current_id: &str,
    ) {
        // 分页拉满全季分集（最多 2000 集），彻底解决超长剧集 40 集截断和自动连播中断问题
        let arr = crate::pages::fetch_all_season_episodes(ctx, sess, parent_id);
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
    pub(super) fn load_parts_drawer(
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
    pub(super) fn refresh_lines_list(&self, ctx: &AppCtx) {
        self.load_lines_internal(ctx, false);
    }

    /// 手动点击「测试延迟」按钮时并发探测当前服务器所有线路延迟。
    pub(super) fn probe_lines_now(&self, ctx: &AppCtx) {
        self.load_lines_internal(ctx, true);
    }

    pub(super) fn load_lines_internal(&self, ctx: &AppCtx, run_probe: bool) {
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

}
