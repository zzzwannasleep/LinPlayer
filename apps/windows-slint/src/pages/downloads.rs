use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::DownloadItemData;

use super::{AppCtx, str_field};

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
        let mut rows = Vec::new();
        if let Some(arr) = list.as_array() {
            for d in arr {
                let id = str_field(d, "id");
                let item_id = str_field(d, "item_id");
                let raw_title = str_field(d, "title");
                let series = str_field(d, "series_name");
                let s_no = d.get("season_number").and_then(Value::as_i64);
                let e_no = d.get("episode_number").and_then(Value::as_i64);
                // UI_PC.md §7.9: 剧集标题 = 剧名 · SxEy + 集名, 电影用整条标题
                let title = match (series.is_empty(), s_no, e_no) {
                    (false, Some(s), Some(e)) => format!("{series} · S{s}E{e} {raw_title}"),
                    (true, Some(s), Some(e)) => format!("S{s}E{e} · {raw_title}"),
                    _ => raw_title,
                };
                let status = str_field(d, "status");
                let completed = status == "completed" || status == "done";
                let done = d.get("done_bytes").and_then(Value::as_f64).unwrap_or(0.0);
                let total = d.get("total_bytes").and_then(Value::as_f64).unwrap_or(0.0);
                let speed_bps = d.get("speed_bps").and_then(Value::as_f64).unwrap_or(0.0);
                let pct = if completed {
                    1.0
                } else if total > 0.0 {
                    (done / total).clamp(0.0, 1.0) as f32
                } else {
                    0.0
                };
                let speed = if speed_bps >= 1_048_576.0 {
                    format!("{:.1} MB/s", speed_bps / 1_048_576.0)
                } else if speed_bps >= 1024.0 {
                    format!("{:.0} KB/s", speed_bps / 1024.0)
                } else {
                    String::new()
                };
                let size_text = if total > 0.0 {
                    format!("{:.1} MB / {:.1} MB", done / 1_048_576.0, total / 1_048_576.0)
                } else {
                    str_field(d, "error")
                };
                rows.push(DownloadItemData {
                    id: SharedString::from(id),
                    item_id: SharedString::from(item_id),
                    title: SharedString::from(title),
                    status: SharedString::from(status),
                    progress: pct,
                    speed: SharedString::from(speed),
                    size_text: SharedString::from(size_text),
                    completed,
                });
            }
        }
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_downloads_threads(threads);
                ui.set_downloads_tasks(ModelRc::from(Rc::new(VecModel::from(rows))));
            }
        });
    });
}

pub fn set_threads(ctx: &AppCtx, threads: i32) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .download_set_threads(json!({ "threads": threads }))
    {
        Ok(v) => {
            let eff = v.get("threads").and_then(Value::as_i64).unwrap_or(threads as i64) as i32;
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
