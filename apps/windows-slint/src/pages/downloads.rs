use std::collections::HashMap;
use std::rc::Rc;
use std::sync::{Mutex, OnceLock, RwLock};
use std::time::Instant;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, Model, ModelRc, SharedString, VecModel};

use crate::core::images::{self, Priority, Scope};
use crate::{DownloadGroupData, DownloadItemData};

use super::{AppCtx, str_field};

/// 实时网速采样表（Go 核心层按设计不推送速度，由前端在轮询间基于 received_bytes 增量平滑估算）。
fn speed_tracker() -> &'static Mutex<HashMap<String, (u64, Instant, f64)>> {
    static TRACKER: OnceLock<Mutex<HashMap<String, (u64, Instant, f64)>>> = OnceLock::new();
    TRACKER.get_or_init(|| Mutex::new(HashMap::new()))
}

/// 缓存最近一次分组结果，点海报卡片秒开弹窗无需等待额外 RPC。
fn group_cache() -> &'static RwLock<Vec<DownloadGroupDto>> {
    static CACHE: OnceLock<RwLock<Vec<DownloadGroupDto>>> = OnceLock::new();
    CACHE.get_or_init(|| RwLock::new(Vec::new()))
}

#[derive(Clone)]
struct DownloadTaskDto {
    id: String,
    item_id: String,
    episode_label: String,
    title: String,
    status: String,
    status_label: String,
    progress: f32,
    speed: String,
    size_text: String,
    completed: bool,
    season_no: i64,
    episode_no: i64,
    added_at: i64,
    total_bytes: f64,
}

impl DownloadTaskDto {
    fn into_slint(&self) -> DownloadItemData {
        DownloadItemData {
            id: SharedString::from(self.id.as_str()),
            item_id: SharedString::from(self.item_id.as_str()),
            episode_label: SharedString::from(self.episode_label.as_str()),
            title: SharedString::from(self.title.as_str()),
            status: SharedString::from(self.status.as_str()),
            status_label: SharedString::from(self.status_label.as_str()),
            progress: self.progress,
            speed: SharedString::from(self.speed.as_str()),
            size_text: SharedString::from(self.size_text.as_str()),
            completed: self.completed,
        }
    }
}

#[derive(Clone)]
struct DownloadGroupDto {
    group_key: String,
    title: String,
    subtitle: String,
    badge_text: String,
    total_count: i32,
    completed_count: i32,
    active_downloading: bool,
    overall_progress: f32,
    poster_url: String,
    latest_added_at: i64,
    tasks: Vec<DownloadTaskDto>,
}

fn format_bytes(bytes: f64) -> String {
    if bytes >= 1_073_741_824.0 {
        format!("{:.2} GB", bytes / 1_073_741_824.0)
    } else if bytes >= 1_048_576.0 {
        format!("{:.1} MB", bytes / 1_048_576.0)
    } else if bytes >= 1024.0 {
        format!("{:.0} KB", bytes / 1024.0)
    } else if bytes > 0.0 {
        format!("{:.0} B", bytes)
    } else {
        String::new()
    }
}

fn format_speed(bps: f64) -> String {
    if bps >= 1_048_576.0 {
        format!("{:.1} MB/s", bps / 1_048_576.0)
    } else if bps >= 1024.0 {
        format!("{:.0} KB/s", bps / 1024.0)
    } else {
        String::new()
    }
}

fn estimate_speed(task_id: &str, received_bytes: u64, is_downloading: bool) -> f64 {
    let Ok(mut map) = speed_tracker().lock() else {
        return 0.0;
    };
    if !is_downloading {
        map.remove(task_id);
        return 0.0;
    }
    let now = Instant::now();
    if let Some((prev_bytes, prev_time, prev_bps)) = map.get_mut(task_id) {
        let dt = now.duration_since(*prev_time).as_secs_f64();
        if dt >= 0.25 {
            let inst = if received_bytes >= *prev_bytes {
                (received_bytes - *prev_bytes) as f64 / dt
            } else {
                0.0
            };
            let smoothed = if *prev_bps > 0.0 {
                *prev_bps * 0.35 + inst * 0.65
            } else {
                inst
            };
            *prev_bytes = received_bytes;
            *prev_time = now;
            *prev_bps = smoothed;
            smoothed
        } else {
            *prev_bps
        }
    } else {
        map.insert(task_id.to_string(), (received_bytes, now, 0.0));
        0.0
    }
}

pub fn refresh(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        // 读取当前核心层并发线程数(不传 threads = 只读, UI_PC.md §7.9)
        let threads = ctx
            .core
            .download_set_threads(json!({}))
            .ok()
            .and_then(|v| v.get("threads").and_then(Value::as_i64))
            .unwrap_or(2) as i32;

        let list = ctx.core.download_list(json!({})).unwrap_or(Value::Null);
        let server_url = ctx
            .current_session()
            .map(|s| s.server)
            .unwrap_or_default();

        // 按剧集名 / 影片分组（同一部剧无论单集勾选还是整季/全集入队，都收敛到同一张海报卡片）
        struct GroupAcc {
            group_key: String,
            title: String,
            poster_url: String,
            fallback_series_id: String,
            fallback_item_id: String,
            latest_added_at: i64,
            tasks: Vec<DownloadTaskDto>,
        }

        let mut groups_map: HashMap<String, GroupAcc> = HashMap::new();
        let mut flat_rows: Vec<DownloadTaskDto> = Vec::new();

        if let Some(arr) = list.as_array() {
            for d in arr {
                let id = str_field(d, "id");
                let item_id = str_field(d, "item_id");
                let raw_title = str_field(d, "title");
                let series_id = str_field(d, "series_id");
                let series_name = str_field(d, "series_name");
                let s_no = d.get("season_number").and_then(Value::as_i64);
                let e_no = d.get("episode_number").and_then(Value::as_i64);
                let added_at = d.get("added_at").and_then(Value::as_i64).unwrap_or(0);
                let poster_url = str_field(d, "poster_url");

                let status = str_field(d, "status");
                let completed = status == "completed" || status == "done";
                let is_downloading = status == "downloading";

                // 兼容 Go 核心层真实字段名 received_bytes / progress（旧代码误读 done_bytes 导致进度永远 0）
                let received = d
                    .get("received_bytes")
                    .or_else(|| d.get("done_bytes"))
                    .and_then(Value::as_f64)
                    .unwrap_or(0.0);
                let total = d.get("total_bytes").and_then(Value::as_f64).unwrap_or(0.0);
                let core_progress = d.get("progress").and_then(Value::as_f64);

                let pct: f32 = if completed {
                    1.0
                } else if let Some(p) = core_progress.filter(|v| *v > 0.0) {
                    p.clamp(0.0, 1.0) as f32
                } else if total > 0.0 {
                    (received / total).clamp(0.0, 1.0) as f32
                } else {
                    0.0
                };

                let core_speed = d.get("speed_bps").and_then(Value::as_f64).unwrap_or(0.0);
                let speed_bps = if core_speed > 0.0 {
                    core_speed
                } else {
                    estimate_speed(&id, received.max(0.0) as u64, is_downloading)
                };
                let speed = if is_downloading {
                    format_speed(speed_bps)
                } else {
                    String::new()
                };

                let err_msg = str_field(d, "error");
                let pct_int = (pct * 100.0).round() as i32;
                let status_label = if completed {
                    "已完成".to_string()
                } else {
                    match status.as_str() {
                        "downloading" => {
                            if total > 0.0 || pct_int > 0 {
                                format!("下载中 {pct_int}%")
                            } else if received > 0.0 {
                                format!("下载中 {}", format_bytes(received))
                            } else {
                                "连接中...".to_string()
                            }
                        }
                        "queued" => "排队中".to_string(),
                        "paused" => {
                            if pct_int > 0 {
                                format!("已暂停 {pct_int}%")
                            } else {
                                "已暂停".to_string()
                            }
                        }
                        "failed" => {
                            if !err_msg.is_empty() {
                                format!("失败 · {err_msg}")
                            } else {
                                "下载失败".to_string()
                            }
                        }
                        other => other.to_string(),
                    }
                };

                let size_text = if completed && total > 0.0 {
                    format_bytes(total)
                } else if total > 0.0 {
                    format!("{} / {}", format_bytes(received), format_bytes(total))
                } else if received > 0.0 {
                    format_bytes(received)
                } else if !err_msg.is_empty() {
                    err_msg
                } else {
                    String::new()
                };

                let episode_label = match (s_no, e_no) {
                    (Some(s), Some(e)) => format!("S{s}E{e}"),
                    (None, Some(e)) => format!("E{e}"),
                    _ => {
                        if !series_name.is_empty() {
                            "分集".to_string()
                        } else {
                            "正片".to_string()
                        }
                    }
                };

                let display_title = if !raw_title.is_empty() {
                    raw_title.clone()
                } else if !series_name.is_empty() {
                    episode_label.clone()
                } else {
                    "未命名媒体".to_string()
                };

                let task_dto = DownloadTaskDto {
                    id,
                    item_id: item_id.clone(),
                    episode_label,
                    title: display_title,
                    status,
                    status_label,
                    progress: pct,
                    speed,
                    size_text,
                    completed,
                    season_no: s_no.unwrap_or(1),
                    episode_no: e_no.unwrap_or(0),
                    added_at,
                    total_bytes: total,
                };
                flat_rows.push(task_dto.clone());

                let (group_key, group_title) = if !series_name.is_empty() {
                    (format!("series:{series_name}"), series_name.clone())
                } else if !series_id.is_empty() {
                    (format!("series_id:{series_id}"), raw_title.clone())
                } else {
                    (format!("item:{item_id}"), raw_title.clone())
                };

                let acc = groups_map.entry(group_key.clone()).or_insert_with(|| GroupAcc {
                    group_key,
                    title: if group_title.is_empty() {
                        "未命名媒体".to_string()
                    } else {
                        group_title
                    },
                    poster_url: String::new(),
                    fallback_series_id: String::new(),
                    fallback_item_id: String::new(),
                    latest_added_at: added_at,
                    tasks: Vec::new(),
                });
                if added_at > acc.latest_added_at {
                    acc.latest_added_at = added_at;
                }
                if acc.poster_url.is_empty() && !poster_url.is_empty() {
                    acc.poster_url = poster_url;
                }
                if acc.fallback_series_id.is_empty() && !series_id.is_empty() {
                    acc.fallback_series_id = series_id;
                }
                if acc.fallback_item_id.is_empty() && !item_id.is_empty() {
                    acc.fallback_item_id = item_id;
                }
                acc.tasks.push(task_dto);
            }
        }

        let mut groups: Vec<DownloadGroupDto> = groups_map
            .into_values()
            .map(|mut acc| {
                // 弹窗内分集按季号 -> 集号正序排列，符合追剧直觉
                acc.tasks.sort_by(|a, b| {
                    a.season_no
                        .cmp(&b.season_no)
                        .then_with(|| a.episode_no.cmp(&b.episode_no))
                        .then_with(|| a.added_at.cmp(&b.added_at))
                });
                let total_count = acc.tasks.len() as i32;
                let completed_count = acc.tasks.iter().filter(|t| t.completed).count() as i32;
                let active_task = acc.tasks.iter().find(|t| t.status == "downloading");
                let active_downloading = active_task.is_some();
                let progress_sum: f32 = acc.tasks.iter().map(|t| t.progress).sum();
                let overall_progress = if total_count > 0 {
                    (progress_sum / total_count as f32).clamp(0.0, 1.0)
                } else {
                    0.0
                };

                let badge_text = if total_count > 1 {
                    if completed_count == total_count {
                        format!("✓ {total_count} 集")
                    } else {
                        format!("{completed_count}/{total_count}")
                    }
                } else if completed_count == 1 {
                    "已完成".to_string()
                } else if let Some(act) = active_task {
                    format!("{}%", (act.progress * 100.0).round() as i32)
                } else if let Some(first) = acc.tasks.first() {
                    first.status_label.clone()
                } else {
                    String::new()
                };

                let subtitle = if let Some(act) = active_task {
                    let pct_i = (act.progress * 100.0).round() as i32;
                    if !act.speed.is_empty() {
                        if total_count > 1 {
                            format!("{} {}% · {}", act.episode_label, pct_i, act.speed)
                        } else {
                            format!("下载中 {pct_i}% · {}", act.speed)
                        }
                    } else if total_count > 1 {
                        format!("正在下载 {} · {pct_i}%", act.episode_label)
                    } else {
                        format!("下载中 {pct_i}%")
                    }
                } else if completed_count == total_count && total_count > 0 {
                    if total_count > 1 {
                        format!("共 {total_count} 集 · 已全部下载")
                    } else {
                        let sz = acc
                            .tasks
                            .first()
                            .map(|t| format_bytes(t.total_bytes))
                            .unwrap_or_default();
                        if !sz.is_empty() {
                            format!("已完成 · {sz}")
                        } else {
                            "已完成".to_string()
                        }
                    }
                } else if total_count > 1 {
                    format!("已完成 {completed_count}/{total_count} 集")
                } else {
                    acc.tasks
                        .first()
                        .map(|t| t.status_label.clone())
                        .unwrap_or_default()
                };

                let resolved_poster = if !acc.poster_url.is_empty() {
                    acc.poster_url
                } else if !server_url.is_empty() && !acc.fallback_series_id.is_empty() {
                    images::emby_image_url(&server_url, &acc.fallback_series_id, "Primary")
                } else if !server_url.is_empty() && !acc.fallback_item_id.is_empty() {
                    images::emby_image_url(&server_url, &acc.fallback_item_id, "Primary")
                } else {
                    String::new()
                };

                DownloadGroupDto {
                    group_key: acc.group_key,
                    title: acc.title,
                    subtitle,
                    badge_text,
                    total_count,
                    completed_count,
                    active_downloading,
                    overall_progress,
                    poster_url: resolved_poster,
                    latest_added_at: acc.latest_added_at,
                    tasks: acc.tasks,
                }
            })
            .collect();

        // 正在下载的剧优先排最前，其余按最新添加时间倒序
        groups.sort_by(|a, b| {
            b.active_downloading
                .cmp(&a.active_downloading)
                .then_with(|| b.latest_added_at.cmp(&a.latest_added_at))
        });

        if let Ok(mut g) = group_cache().write() {
            *g = groups.clone();
        }

        // 预命中内存海报缓存，保证 800ms 实时轮询时海报 0 闪烁
        let mut prefilled_groups: Vec<(DownloadGroupDto, Option<images::DecodedImage>)> =
            Vec::with_capacity(groups.len());
        let mut missing_poster_urls: Vec<(usize, String)> = Vec::new();
        for (idx, grp) in groups.into_iter().enumerate() {
            let cached = if !grp.poster_url.is_empty() {
                if let Some(dec) = images::try_cached(&grp.poster_url, 360) {
                    Some(dec)
                } else {
                    missing_poster_urls.push((idx, grp.poster_url.clone()));
                    None
                }
            } else {
                None
            };
            prefilled_groups.push((grp, cached));
        }

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            let Some(ui) = ui_weak.upgrade() else {
                return;
            };
            ui.set_downloads_threads(threads);

            let flat_slint: Vec<DownloadItemData> =
                flat_rows.iter().map(DownloadTaskDto::into_slint).collect();
            ui.set_downloads_tasks(ModelRc::from(Rc::new(VecModel::from(flat_slint))));

            let open_key = ui.get_downloads_modal_group_key().to_string();
            let modal_is_open = ui.get_downloads_modal_open() && !open_key.is_empty();
            let mut matched_modal: Option<(String, String, Vec<DownloadItemData>)> = None;

            let group_slint: Vec<DownloadGroupData> = prefilled_groups
                .into_iter()
                .map(|(g, dec)| {
                    if modal_is_open && g.group_key == open_key {
                        let tasks_ui: Vec<DownloadItemData> =
                            g.tasks.iter().map(DownloadTaskDto::into_slint).collect();
                        matched_modal = Some((g.title.clone(), g.subtitle.clone(), tasks_ui));
                    }
                    let (poster, has_poster) = match dec {
                        Some(d) => (d.to_slint(), true),
                        None => (Image::default(), false),
                    };
                    DownloadGroupData {
                        group_key: SharedString::from(g.group_key),
                        title: SharedString::from(g.title),
                        subtitle: SharedString::from(g.subtitle),
                        badge_text: SharedString::from(g.badge_text),
                        total_count: g.total_count,
                        completed_count: g.completed_count,
                        active_downloading: g.active_downloading,
                        overall_progress: g.overall_progress,
                        poster,
                        has_poster,
                    }
                })
                .collect();

            ui.set_downloads_groups(ModelRc::from(Rc::new(VecModel::from(group_slint))));

            if modal_is_open {
                if let Some((title, sub, tasks_ui)) = matched_modal {
                    ui.set_downloads_modal_title(title.into());
                    ui.set_downloads_modal_subtitle(sub.into());
                    ui.set_downloads_modal_tasks(ModelRc::from(Rc::new(VecModel::from(tasks_ui))));
                } else {
                    ui.set_downloads_modal_open(false);
                    ui.set_downloads_modal_group_key("".into());
                }
            }
        });

        if !missing_poster_urls.is_empty() {
            let ui_weak = ctx.ui.clone();
            images::batch_load_for_indices_scoped(
                &ctx.core,
                Scope::Global,
                Priority::Primary,
                missing_poster_urls,
                360,
                move |idx, decoded| {
                    let ui_weak = ui_weak.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        let Some(ui) = ui_weak.upgrade() else {
                            return;
                        };
                        let model = ui.get_downloads_groups();
                        let Some(vec_model) =
                            model.as_any().downcast_ref::<VecModel<DownloadGroupData>>()
                        else {
                            return;
                        };
                        if let Some(mut row) = vec_model.row_data(idx) {
                            row.poster = decoded.to_slint();
                            row.has_poster = true;
                            vec_model.set_row_data(idx, row);
                        }
                    });
                },
            );
        }
    });
}

pub fn open_group(ctx: &AppCtx, group_key: String) {
    let found = group_cache()
        .read()
        .ok()
        .and_then(|g| g.iter().find(|x| x.group_key == group_key).cloned());
    let Some(grp) = found else {
        return;
    };
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            let tasks_ui: Vec<DownloadItemData> =
                grp.tasks.iter().map(DownloadTaskDto::into_slint).collect();
            ui.set_downloads_modal_group_key(grp.group_key.into());
            ui.set_downloads_modal_title(grp.title.into());
            ui.set_downloads_modal_subtitle(grp.subtitle.into());
            ui.set_downloads_modal_tasks(ModelRc::from(Rc::new(VecModel::from(tasks_ui))));
            ui.set_downloads_modal_open(true);
        }
    });
}

pub fn close_group(ctx: &AppCtx) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_downloads_modal_open(false);
            ui.set_downloads_modal_group_key("".into());
        }
    });
}

pub fn set_threads(ctx: &AppCtx, threads: i32) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .download_set_threads(json!({ "threads": threads }))
    {
        Ok(v) => {
            let eff = v
                .get("threads")
                .and_then(Value::as_i64)
                .unwrap_or(threads as i64) as i32;
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_downloads_threads(eff);
                }
            });
            ctx.toast(format!("下载并发分段数已设为 {eff}"), false);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn pause(ctx: &AppCtx, id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx.core.download_pause(json!({ "id": id }));
        refresh(&ctx);
    });
}

pub fn resume(ctx: &AppCtx, id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx.core.download_resume(json!({ "id": id }));
        refresh(&ctx);
    });
}

pub fn remove(ctx: &AppCtx, id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx.core.download_remove(json!({ "id": id }));
        refresh(&ctx);
    });
}

pub fn clear_completed(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx.core.download_clear_completed(json!({}));
        ctx.toast("已清除已完成记录（已下载文件保留）", false);
        refresh(&ctx);
    });
}
