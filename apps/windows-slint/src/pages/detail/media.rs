use std::rc::Rc;
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Model, ModelRc, SharedString, VecModel};

use crate::core::metacache;
use crate::pages::{AppCtx, servers, str_field};
use crate::{MediaInfoBlock, MediaInfoKv, MediaSpecBadge, StreamChoiceData};

use super::models::{format_bitrate, format_duration_text, format_size};

const DETAIL_MEDIA_FRESH: Duration = Duration::from_secs(300);

/// 读取当前详情页真正将要起播的目标条目 ID（剧页为当前选中分集 ID，电影页为影片 ID）。
fn current_playable_target_id(ctx: &AppCtx) -> String {
    let Some(ui) = ctx.ui.upgrade() else {
        return String::new();
    };
    let target = ui.get_detail_play_target_id().to_string();
    if !target.is_empty() {
        target
    } else {
        ui.get_detail_item_id().to_string()
    }
}

pub fn select_version(ctx: &AppCtx, version_id: String) {
    if let Ok(mut ms) = ctx.selected_media_source_id.write() {
        *ms = version_id.clone();
    }
    if let Ok(mut a) = ctx.selected_audio_index.write() {
        *a = None;
    }
    if let Ok(mut s) = ctx.selected_sub_index.write() {
        *s = None;
    }

    let target_id = current_playable_target_id(ctx);
    if !target_id.is_empty() {
        if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
            *tid = target_id.clone();
        }
        let c_pre = ctx.clone();
        let vid = version_id.clone();
        let tid_pre = target_id.clone();
        std::thread::spawn(move || {
            let _ = c_pre.core.prefs_preload_cancel(json!({}));
            let _ = c_pre.core.prefs_preload_item(json!({
                "item_id": tid_pre,
                "media_source_id": vid,
            }));
        });
    }

    let cached_sources = ctx
        .detail_media_sources
        .read()
        .map(|g| g.clone())
        .unwrap_or_default();
    if let Some((active_idx, _)) = cached_sources
        .iter()
        .enumerate()
        .find(|(_, s)| str_field(s, "id") == version_id)
    {
        let file_name = ctx
            .detail_file_name
            .read()
            .map(|g| g.clone())
            .unwrap_or_default();
        apply_media_sources_to_ui(ctx, &cached_sources, active_idx, &file_name, &target_id);
        return;
    }

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        let Some(ui) = ui_weak.upgrade() else {
            return;
        };
        let model = ui.get_detail_media_versions();
        if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<StreamChoiceData>>() {
            for i in 0..vec_model.row_count() {
                if let Some(mut v) = vec_model.row_data(i) {
                    v.active = v.id.as_str() == version_id;
                    if v.active {
                        ui.set_detail_active_version_label(v.label.clone());
                    }
                    vec_model.set_row_data(i, v);
                }
            }
        }
    });
}

pub fn select_line(ctx: &AppCtx, index_str: String) {
    let Some(sess) = ctx.current_session() else {
        return;
    };
    let Ok(idx) = index_str.parse::<usize>() else {
        return;
    };
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.account_set_active_line(json!({
        "server_id": sess.canonical_server(),
        "index": idx,
    })) {
        Ok(_) => {
            // 切线无需清空封面与元数据缓存，仅同步最新会话线路地址
            servers::refresh_accounts_silent(&ctx);
            ctx.toast("已切换服务器线路", false);
            load_detail_lines(&ctx, sess.canonical_server());
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub(super) fn load_detail_lines(ctx: &AppCtx, server_id: &str) {
    let ctx = ctx.clone();
    let srv = server_id.to_string();
    std::thread::spawn(move || match ctx.core.account_list_accounts(json!({})) {
        Ok(list) => {
            let mut choices = Vec::new();
            let mut active_label = String::new();
            if let Some(arr) = list.as_array() {
                for acc in arr {
                    if str_field(acc, "server") != srv {
                        continue;
                    }
                    let active_line =
                        acc.get("active_line").and_then(Value::as_i64).unwrap_or(0) as usize;
                    if let Some(lines) = acc.get("lines").and_then(Value::as_array) {
                        for (idx, l) in lines.iter().enumerate() {
                            let label = {
                                let n = str_field(l, "name");
                                if n.is_empty() {
                                    format!("线路 {}", idx + 1)
                                } else {
                                    n
                                }
                            };
                            if idx == active_line {
                                active_label = label.clone();
                            }
                            choices.push(StreamChoiceData {
                                id: SharedString::from(idx.to_string()),
                                label: SharedString::from(label),
                                sublabel: SharedString::new(),
                                active: idx == active_line,
                            });
                        }
                    }
                    break;
                }
            }
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_detail_lines(ModelRc::from(Rc::new(VecModel::from(choices))));
                    ui.set_detail_active_line_label(active_label.into());
                    ui.set_detail_lines_error("".into());
                }
            });
        }
        Err(e) => {
            let msg = format!("线路清单获取失败：{}", e.advice());
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_detail_lines_error(msg.into());
                }
            });
        }
    });
}

pub fn select_audio(ctx: &AppCtx, id: String) {
    let target_id = current_playable_target_id(ctx);
    if !target_id.is_empty() {
        if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
            *tid = target_id;
        }
    }
    if let Ok(mut g) = ctx.selected_audio_index.write() {
        *g = if id == "auto" { None } else { Some(id.clone()) };
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        let Some(ui) = ui_weak.upgrade() else {
            return;
        };
        let model = ui.get_detail_audio_choices();
        if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<StreamChoiceData>>() {
            for i in 0..vec_model.row_count() {
                if let Some(mut v) = vec_model.row_data(i) {
                    v.active = v.id.as_str() == id;
                    if v.active {
                        ui.set_detail_active_audio_label(v.label.clone());
                    }
                    vec_model.set_row_data(i, v);
                }
            }
        }
    });
}

pub fn select_subtitle(ctx: &AppCtx, id: String) {
    let target_id = current_playable_target_id(ctx);
    if !target_id.is_empty() {
        if let Ok(mut tid) = ctx.selected_tracks_for_item.write() {
            *tid = target_id;
        }
    }
    if let Ok(mut g) = ctx.selected_sub_index.write() {
        *g = if id == "auto" { None } else { Some(id.clone()) };
    }
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        let Some(ui) = ui_weak.upgrade() else {
            return;
        };
        let model = ui.get_detail_subtitle_choices();
        if let Some(vec_model) = model.as_any().downcast_ref::<VecModel<StreamChoiceData>>() {
            for i in 0..vec_model.row_count() {
                if let Some(mut v) = vec_model.row_data(i) {
                    v.active = v.id.as_str() == id;
                    if v.active {
                        ui.set_detail_active_sub_label(v.label.clone());
                    }
                    vec_model.set_row_data(i, v);
                }
            }
        }
    });
}

pub(super) fn load_media_specs_and_streams(
    ctx: &AppCtx,
    sess: &crate::core::Session,
    target_item_id: &str,
) {
    let media_key = format!("{}|media:{target_item_id}", sess.cache_scope());
    let v = if let Some(hit) = metacache::get(&media_key, DETAIL_MEDIA_FRESH) {
        if !hit.is_fresh {
            let c_bg = ctx.clone();
            let s_bg = sess.clone();
            let tid_bg = target_item_id.to_string();
            let mk = media_key.clone();
            metacache::schedule_bg_refresh(mk.clone(), Duration::from_millis(750), move || {
                if let Ok(fresh) = c_bg
                    .core
                    .emby_item_media(s_bg.to_args_with(json!({ "item_id": tid_bg })))
                {
                    metacache::put(&mk, fresh);
                }
            });
        }
        hit.value
    } else {
        let Ok(fresh) = ctx
            .core
            .emby_item_media(sess.to_args_with(json!({ "item_id": target_item_id })))
        else {
            return;
        };
        metacache::put(&media_key, fresh.clone());
        fresh
    };
    let arr = v
        .as_array()
        .or_else(|| v.get("sources").and_then(Value::as_array));
    let Some(list) = arr else {
        return;
    };
    if list.is_empty() {
        return;
    }

    // 防止快速连点不同分集时慢请求覆写最新选中的目标集状态
    let still_current = ctx
        .selected_tracks_for_item
        .read()
        .map(|id| id.is_empty() || id.as_str() == target_item_id)
        .unwrap_or(true);
    if !still_current {
        return;
    }

    if let Ok(mut g) = ctx.detail_media_sources.write() {
        *g = list.clone();
    }

    // UI_PC.md §7.3: 未手动选择版本时保持空(null), 让核心层的版本筛选正则真正生效!
    let active_idx = list
        .iter()
        .position(|s| s.get("preferred").and_then(Value::as_bool).unwrap_or(false))
        .unwrap_or(0);

    let file_name = ctx
        .detail_file_name
        .read()
        .map(|g| g.clone())
        .unwrap_or_default();
    apply_media_sources_to_ui(ctx, list, active_idx, &file_name, target_item_id);
}

fn apply_media_sources_to_ui(
    ctx: &AppCtx,
    list: &[Value],
    active_idx: usize,
    file_name: &str,
    expected_target_id: &str,
) {
    if list.is_empty() {
        return;
    }
    let idx = active_idx.min(list.len() - 1);
    let mut versions: Vec<(String, String, bool)> = Vec::with_capacity(list.len());
    let mut active_version_label = String::new();
    for (i, s) in list.iter().enumerate() {
        let id = str_field(s, "id");
        let name = str_field(s, "name");
        let display = if name.is_empty() {
            format!("版本 {}", i + 1)
        } else {
            name
        };
        let active = i == idx;
        if active {
            active_version_label = display.clone();
        }
        versions.push((id, display, active));
    }

    let active_src = &list[idx];
    let mut audio_list: Vec<(String, String)> = vec![("auto".into(), "自动 (按设置偏好)".into())];
    let mut sub_list: Vec<(String, String)> = vec![
        ("auto".into(), "自动 (按设置偏好)".into()),
        ("no".into(), "关闭字幕".into()),
    ];
    let mut video_blocks: Vec<Vec<(String, String)>> = Vec::new();
    let mut audio_blocks: Vec<Vec<(String, String)>> = Vec::new();
    let mut sub_blocks: Vec<Vec<(String, String)>> = Vec::new();
    let mut audio_cnt = 0usize;
    let mut sub_cnt = 0usize;

    if let Some(streams) = active_src.get("streams").and_then(Value::as_array) {
        for st in streams {
            let stype = str_field(st, "type_");
            let codec = str_field(st, "codec").to_uppercase();
            let profile = str_field(st, "profile");
            let dt = str_field(st, "display_title");
            let t = str_field(st, "title");
            let lang = str_field(st, "language");
            let is_def = st.get("is_default").and_then(Value::as_bool).unwrap_or(false);

            if stype == "Video" {
                let mut rows: Vec<(String, String)> = Vec::new();
                if !dt.is_empty() {
                    rows.push(("标题".into(), dt));
                } else if !t.is_empty() {
                    rows.push(("标题".into(), t));
                }
                if !codec.is_empty() {
                    let c_val = if !profile.is_empty() {
                        format!("{codec} ({profile})")
                    } else {
                        codec.clone()
                    };
                    rows.push(("编码".into(), c_val));
                }
                if let (Some(w), Some(h)) = (
                    st.get("width").and_then(Value::as_i64),
                    st.get("height").and_then(Value::as_i64),
                ) {
                    if w > 0 && h > 0 {
                        rows.push(("分辨率".into(), format!("{w}×{h}")));
                    }
                }
                let vr_type = str_field(st, "video_range_type");
                let vr_base = str_field(st, "video_range");
                let vr_lower = vr_type.to_ascii_lowercase();
                let dynamic_range = if vr_lower.contains("dovi") || vr_lower.contains("dolby") {
                    if vr_lower.contains("hdr10plus") {
                        "Dolby Vision / HDR10+"
                    } else if vr_lower.contains("hdr10") {
                        "Dolby Vision / HDR10"
                    } else if vr_lower.contains("hlg") {
                        "Dolby Vision / HLG"
                    } else {
                        "Dolby Vision"
                    }
                } else if vr_lower.contains("hdr10plus") {
                    "HDR10+"
                } else if vr_lower.contains("hdr10") {
                    "HDR10"
                } else if vr_lower.contains("hlg") {
                    "HLG"
                } else if !vr_type.is_empty() {
                    vr_type.as_str()
                } else if !vr_base.is_empty() {
                    vr_base.as_str()
                } else {
                    "SDR"
                };
                rows.push(("动态范围".into(), dynamic_range.to_string()));
                if let Some(fps) = st.get("frame_rate").and_then(Value::as_f64) {
                    if fps > 1.0 {
                        rows.push(("帧率".into(), format!("{fps:.3} fps")));
                    }
                }
                if let Some(br) = st.get("bitrate").and_then(Value::as_i64) {
                    let br_s = format_bitrate(br);
                    if !br_s.is_empty() {
                        rows.push(("码率".into(), br_s));
                    }
                }
                if !rows.is_empty() {
                    video_blocks.push(rows);
                }
            } else if stype == "Audio" {
                audio_cnt += 1;
                let layout = str_field(st, "channel_layout");
                let channels = st.get("channels").and_then(Value::as_i64).unwrap_or(0);
                let idx_str = st
                    .get("index")
                    .and_then(Value::as_i64)
                    .map(|n| n.to_string())
                    .unwrap_or_else(|| audio_cnt.to_string());
                let label = if !dt.is_empty() {
                    dt.clone()
                } else if !t.is_empty() {
                    t.clone()
                } else if !lang.is_empty() {
                    format!("{lang} · {codec}")
                } else {
                    format!("音轨 {audio_cnt}")
                };
                audio_list.push((idx_str, label));

                if audio_blocks.len() < 6 {
                    let mut rows: Vec<(String, String)> = Vec::new();
                    if !dt.is_empty() {
                        rows.push(("标题".into(), dt));
                    } else if !t.is_empty() {
                        rows.push(("标题".into(), t));
                    }
                    if !lang.is_empty() {
                        rows.push(("语言".into(), lang));
                    }
                    if !codec.is_empty() {
                        let c_val = if !profile.is_empty() {
                            format!("{codec} ({profile})")
                        } else {
                            codec.clone()
                        };
                        rows.push(("编码".into(), c_val));
                    }
                    if !layout.is_empty() {
                        rows.push(("声道".into(), layout));
                    } else if channels > 0 {
                        rows.push(("声道".into(), format!("{channels} ch")));
                    }
                    if let Some(br) = st.get("bitrate").and_then(Value::as_i64) {
                        let br_s = format_bitrate(br);
                        if !br_s.is_empty() {
                            rows.push(("码率".into(), br_s));
                        }
                    }
                    if is_def {
                        rows.push(("默认".into(), "是".into()));
                    }
                    if !rows.is_empty() {
                        audio_blocks.push(rows);
                    }
                }
            } else if stype == "Subtitle" {
                sub_cnt += 1;
                let idx_str = st
                    .get("index")
                    .and_then(Value::as_i64)
                    .map(|n| n.to_string())
                    .unwrap_or_else(|| sub_cnt.to_string());
                let is_ext = st
                    .get("is_external")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let label = {
                    let base = if !dt.is_empty() {
                        dt.clone()
                    } else if !t.is_empty() {
                        t.clone()
                    } else if !lang.is_empty() {
                        lang.clone()
                    } else {
                        format!("字幕 {sub_cnt}")
                    };
                    if is_ext && !base.contains("外挂") {
                        format!("{base} (外挂)")
                    } else {
                        base
                    }
                };
                sub_list.push((idx_str, label));

                if sub_blocks.len() < 8 {
                    let mut rows: Vec<(String, String)> = Vec::new();
                    if !dt.is_empty() {
                        rows.push(("标题".into(), dt));
                    } else if !t.is_empty() {
                        rows.push(("标题".into(), t));
                    }
                    if !lang.is_empty() {
                        rows.push(("语言".into(), lang));
                    }
                    if !codec.is_empty() {
                        rows.push(("格式".into(), codec));
                    }
                    rows.push((
                        "来源".into(),
                        if is_ext { "外挂".into() } else { "内封".into() },
                    ));
                    if is_def {
                        rows.push(("默认".into(), "是".into()));
                    }
                    if !rows.is_empty() {
                        sub_blocks.push(rows);
                    }
                }
            }
        }
    }

    let size_text = active_src
        .get("size_bytes")
        .and_then(Value::as_f64)
        .map(format_size)
        .unwrap_or_default();
    let container = str_field(active_src, "container").to_uppercase();
    let total_br = active_src
        .get("bitrate")
        .and_then(Value::as_i64)
        .map(format_bitrate)
        .unwrap_or_default();
    let src_runtime = active_src
        .get("runtime_secs")
        .and_then(Value::as_f64)
        .map(format_duration_text)
        .unwrap_or_default();

    // Emby 官方纯参数风格：文件 + 视频 + 音频 + 字幕（零废话解释）
    let mut raw_info_blocks: Vec<(String, Vec<(String, String)>)> = Vec::new();
    let mut file_rows: Vec<(String, String)> = Vec::new();
    let file_name_display = if !file_name.is_empty() {
        file_name.to_string()
    } else {
        active_version_label.clone()
    };
    if !file_name_display.is_empty() {
        file_rows.push(("文件名".into(), file_name_display));
    }
    if !container.is_empty() {
        file_rows.push(("容器".into(), container));
    }
    if !size_text.is_empty() {
        file_rows.push(("大小".into(), size_text));
    }
    if !total_br.is_empty() {
        file_rows.push(("总码率".into(), total_br));
    }
    if !src_runtime.is_empty() {
        file_rows.push(("时长".into(), src_runtime));
    }
    if !file_rows.is_empty() {
        raw_info_blocks.push(("文件".into(), file_rows));
    }

    let v_total = video_blocks.len();
    for (i, rows) in video_blocks.into_iter().enumerate() {
        let cat = if v_total > 1 {
            format!("视频 {}", i + 1)
        } else {
            "视频".into()
        };
        raw_info_blocks.push((cat, rows));
    }
    let a_total = audio_blocks.len();
    for (i, rows) in audio_blocks.into_iter().enumerate() {
        let cat = if a_total > 1 {
            format!("音频 {}", i + 1)
        } else {
            "音频".into()
        };
        raw_info_blocks.push((cat, rows));
    }
    let s_total = sub_blocks.len();
    for (i, rows) in sub_blocks.into_iter().enumerate() {
        let cat = if s_total > 1 {
            format!("字幕 {}", i + 1)
        } else {
            "字幕".into()
        };
        raw_info_blocks.push((cat, rows));
    }

    let ui_weak = ctx.ui.clone();
    let expected = expected_target_id.to_string();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            if !expected.is_empty() {
                let cur_target = ui.get_detail_play_target_id();
                let cur_item = ui.get_detail_item_id();
                let matches = if !cur_target.is_empty() {
                    cur_target.as_str() == expected
                } else {
                    cur_item.as_str() == expected
                };
                if !matches {
                    return;
                }
            }

            let info_blocks: Vec<MediaInfoBlock> = raw_info_blocks
                .into_iter()
                .map(|(cat, kvs)| {
                    let kv_rows: Vec<MediaInfoKv> = kvs
                        .into_iter()
                        .map(|(k, v)| MediaInfoKv {
                            key: SharedString::from(k),
                            value: SharedString::from(v),
                        })
                        .collect();
                    MediaInfoBlock {
                        category: SharedString::from(cat),
                        rows: ModelRc::from(Rc::new(VecModel::from(kv_rows))),
                    }
                })
                .collect();
            let v_rows: Vec<StreamChoiceData> = versions
                .into_iter()
                .map(|(id, label, active)| StreamChoiceData {
                    id: SharedString::from(id),
                    label: SharedString::from(label),
                    sublabel: SharedString::new(),
                    active,
                })
                .collect();
            let a_rows: Vec<StreamChoiceData> = audio_list
                .into_iter()
                .enumerate()
                .map(|(i, (id, label))| StreamChoiceData {
                    id: SharedString::from(id),
                    label: SharedString::from(label),
                    sublabel: SharedString::new(),
                    active: i == 0,
                })
                .collect();
            let s_rows: Vec<StreamChoiceData> = sub_list
                .into_iter()
                .enumerate()
                .map(|(i, (id, label))| StreamChoiceData {
                    id: SharedString::from(id),
                    label: SharedString::from(label),
                    sublabel: SharedString::new(),
                    active: i == 0,
                })
                .collect();

            ui.set_detail_spec_badges(ModelRc::from(Rc::new(
                VecModel::<MediaSpecBadge>::default(),
            )));
            ui.set_detail_media_info(ModelRc::from(Rc::new(VecModel::from(info_blocks))));
            ui.set_detail_tech_summary("".into());
            ui.set_detail_media_versions(ModelRc::from(Rc::new(VecModel::from(v_rows))));
            ui.set_detail_active_version_label(active_version_label.into());
            ui.set_detail_active_audio_label("自动 (按设置偏好)".into());
            ui.set_detail_active_sub_label("自动 (按设置偏好)".into());
            if a_rows.len() > 1 {
                ui.set_detail_audio_choices(ModelRc::from(Rc::new(VecModel::from(a_rows))));
            } else {
                ui.set_detail_audio_choices(ModelRc::from(Rc::new(
                    VecModel::<StreamChoiceData>::default(),
                )));
            }
            if s_rows.len() > 2 {
                ui.set_detail_subtitle_choices(ModelRc::from(Rc::new(VecModel::from(s_rows))));
            } else {
                ui.set_detail_subtitle_choices(ModelRc::from(Rc::new(
                    VecModel::<StreamChoiceData>::default(),
                )));
            }
        }
    });
}
