use std::sync::Arc;

use serde_json::Value;

use crate::core::CoreClient;
use crate::pages::{
    AppCtx, downloads, home, library, localmedia, player::PlayerController, poster_wall, servers,
    settings, uhd,
};

pub(super) fn subscribe_core_events(
    core: &CoreClient,
    ctx: &AppCtx,
    player_ctrl: &Arc<PlayerController>,
) {
    let c = ctx.clone();
    let ctrl_ev = player_ctrl.clone();
    core.subscribe(move |ev| match ev.name.as_str() {
        "data.invalidate" => {
            let scope = ev.data.get("scope").and_then(Value::as_str).unwrap_or("all");
            c.clear_caches();
            match scope {
                "accounts" => servers::refresh_accounts_silent(&c),
                "library" => {
                    c.invalidate_home_views_cache();
                    if c.current_session().map(|s| s.is_scrapable()).unwrap_or(false) {
                        poster_wall::refresh_live(&c);
                    } else {
                        library::load_views_only_force(&c);
                        home::load_force(&c);
                    }
                }
                "all" => {
                    c.invalidate_home_views_cache();
                    servers::refresh_accounts_silent(&c);
                    if c.current_session().map(|s| s.is_scrapable()).unwrap_or(false) {
                        poster_wall::refresh_live(&c);
                    } else {
                        home::load_force(&c);
                    }
                }
                _ => {}
            }
        }
        "cloudsync.status" => {
            settings::apply_cloudsync_event(&c, &ev.data);
        }
        "localmedia.scanProgress" => {
            localmedia::handle_scan_progress_event(&c, &ev.data);
        }
        "localmedia.scanFinished" => {
            localmedia::handle_scan_finished_event(&c, &ev.data);
        }
        "download.progress" => {
            let ui_weak = c.ui.clone();
            let c2 = c.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    if ui.get_current_route().as_str() == "downloads" {
                        downloads::refresh(&c2);
                    }
                }
            });
        }
        "uhd.speedTestProgress" => {
            uhd::handle_speed_progress_event(&c, &ev.data);
        }
        "prefs.asrDownloadProgress" => {
            settings::handle_asr_download_progress(&c, &ev.data);
        }
        "uhd.watchPartyState" => {
            uhd::apply_watch_party_snapshot(&c, Some(&ctrl_ev), &ev.data);
        }
        "uhd.watchPartyError" => {
            let msg = ev
                .data
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("同看同步异常");
            c.toast(format!("同看提示：{msg}"), true);
        }
        "player.interpInstall" => {
            let stage = ev.data.get("stage").and_then(Value::as_str).unwrap_or("");
            let msg = match stage {
                "download" => {
                    let done = ev.data.get("done").and_then(Value::as_f64).unwrap_or(0.0);
                    let total = ev.data.get("total").and_then(Value::as_f64).unwrap_or(0.0);
                    if total > 0.0 {
                        let pct = (done / total * 100.0).clamp(0.0, 100.0);
                        format!(
                            "正在下载补帧组件：{pct:.0}%（{:.1} MB / {:.1} MB）",
                            done / 1_048_576.0,
                            total / 1_048_576.0
                        )
                    } else {
                        "正在下载补帧组件...".to_string()
                    }
                }
                "extract" => "下载完成，正在解压 N 卡加速包（约 1~2 分钟）...".to_string(),
                "prepare" => {
                    let step = ev.data.get("step").and_then(Value::as_i64).unwrap_or(0);
                    let steps = ev.data.get("steps").and_then(Value::as_i64).unwrap_or(4);
                    let algo = ev.data.get("algo").and_then(Value::as_str).unwrap_or("");
                    let height = ev.data.get("height").and_then(Value::as_i64).unwrap_or(0);
                    if !algo.is_empty() && height > 0 {
                        format!(
                            "正在预建 TensorRT 引擎（{step}/{steps} · {algo} {height}p），请稍候..."
                        )
                    } else {
                        format!("正在预建 TensorRT 引擎（{step}/{steps}），请稍候...")
                    }
                }
                "done" | "error" => String::new(),
                _ => String::new(),
            };
            let ui_weak = c.ui.clone();
            let is_done = stage == "done" || stage == "error";
            let is_preparing = stage == "prepare";
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_interp_progress(msg.into());
                    if is_preparing {
                        ui.set_pref_interp_trt_preparing(true);
                    } else if is_done {
                        ui.set_pref_interp_installing(false);
                        ui.set_pref_interp_trt_preparing(false);
                    }
                }
            });
            if is_done {
                settings::refresh_interp(&c);
            }
        }
        "player.arnetProgress" => {
            let stage = ev.data.get("stage").and_then(Value::as_str).unwrap_or("");
            let raw_msg = ev
                .data
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string();
            let done = ev.data.get("done").and_then(Value::as_i64).unwrap_or(0);
            let total = ev.data.get("total").and_then(Value::as_i64).unwrap_or(0);
            let display_msg = if !raw_msg.is_empty() {
                raw_msg.clone()
            } else {
                match stage {
                    "downloading" => {
                        if total > 0 {
                            let pct = (done * 100 / total).clamp(0, 100);
                            format!("正在下载 {pct}%")
                        } else {
                            "正在下载 ARNet 模型…".to_string()
                        }
                    }
                    "compiling" => "正在编译着色器，请稍候…".to_string(),
                    _ => String::new(),
                }
            };
            let is_terminal = stage == "ready" || stage == "failed";
            let ui_weak = c.ui.clone();
            let progress_ui = if is_terminal { String::new() } else { display_msg };
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_pref_arnet_busy(!is_terminal);
                    ui.set_pref_arnet_progress(progress_ui.into());
                }
            });
            match stage {
                "compiling" => {
                    settings::refresh_arnet(&c);
                }
                "ready" => {
                    settings::refresh_arnet(&c);
                    settings::refresh_shaders(&c);
                    ctrl_ev.refresh_shader_level(&c);
                    c.toast("ARNet 档位下载并预编译完成，可立即启用", false);
                }
                "failed" => {
                    settings::refresh_arnet(&c);
                    settings::refresh_shaders(&c);
                    let err_toast = if raw_msg.is_empty() {
                        "ARNet 下载或编译失败".to_string()
                    } else {
                        format!("ARNet 准备失败：{raw_msg}")
                    };
                    c.toast(err_toast, true);
                }
                _ => {}
            }
        }
        _ => {}
    });
}
