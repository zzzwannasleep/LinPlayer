use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::pages::{AppCtx, str_field};
use crate::{InterpLevelData, win_chrome};

use super::fmt_bytes;

#[derive(Clone)]
struct InterpLevelDto {
    id: String,
    name: String,
    group: String,
    note: String,
    selected: bool,
    requires_runtime: bool,
}

impl InterpLevelDto {
    fn into_slint(self) -> InterpLevelData {
        InterpLevelData {
            id: SharedString::from(self.id),
            name: SharedString::from(self.name),
            group: SharedString::from(self.group),
            note: SharedString::from(self.note),
            selected: self.selected,
            requires_runtime: self.requires_runtime,
        }
    }
}

pub fn refresh_interp(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(st) = ctx.core.player_interp_levels(json!({})) else {
            return;
        };
        let supported = st.get("supported").and_then(Value::as_bool).unwrap_or(false);
        let installed = st.get("installed").and_then(Value::as_bool).unwrap_or(false);
        let installing = st.get("installing").and_then(Value::as_bool).unwrap_or(false);
        let gpu = str_field(&st, "gpu");
        let reason = str_field(&st, "reason");
        let backend = str_field(&st, "backend");
        let display_hz = st
            .get("display_hz")
            .and_then(Value::as_i64)
            .filter(|v| *v >= 30 && *v <= 500)
            .map(|v| v as i32)
            .unwrap_or_else(|| win_chrome::monitor_refresh_hz(0) as i32);
        let dl_size = st
            .get("download_bytes")
            .and_then(Value::as_u64)
            .filter(|b| *b > 0)
            .map(fmt_bytes)
            .unwrap_or_default();

        let trt = st.get("trt");
        let trt_available = trt
            .and_then(|t| t.get("available"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let trt_ready = trt
            .and_then(|t| t.get("ready"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let trt_preparing = trt
            .and_then(|t| t.get("preparing"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let trt_size = trt
            .and_then(|t| t.get("bytes"))
            .and_then(Value::as_u64)
            .filter(|b| *b > 0)
            .map(fmt_bytes)
            .unwrap_or_default();

        let mut levels = Vec::new();
        if let Some(arr) = st.get("levels").and_then(Value::as_array) {
            for lv in arr {
                let id = str_field(lv, "id");
                let name = str_field(lv, "name");
                let fps = str_field(lv, "fps");
                let note_raw = str_field(lv, "note");
                let group = str_field(lv, "group");
                let note = if !note_raw.is_empty() {
                    note_raw
                } else if !fps.is_empty() {
                    fps
                } else {
                    group.clone()
                };
                let selected = lv.get("selected").and_then(Value::as_bool).unwrap_or(false);
                let requires_runtime = id != "off" && id != "mpv_smooth";
                levels.push(InterpLevelDto {
                    id,
                    name,
                    group,
                    note,
                    selected,
                    requires_runtime,
                });
            }
        }

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_interp_supported(supported);
                ui.set_pref_interp_installed(installed);
                ui.set_pref_interp_installing(installing);
                ui.set_pref_interp_gpu(gpu.into());
                ui.set_pref_interp_reason(reason.into());
                ui.set_pref_interp_download_size(dl_size.into());
                ui.set_pref_interp_backend(backend.into());
                ui.set_pref_interp_display_hz(display_hz);
                ui.set_pref_interp_trt_available(trt_available);
                ui.set_pref_interp_trt_ready(trt_ready);
                ui.set_pref_interp_trt_preparing(trt_preparing);
                ui.set_pref_interp_trt_size(trt_size.into());
                if !installing && !trt_preparing {
                    ui.set_pref_interp_progress("".into());
                }
                let rows: Vec<InterpLevelData> =
                    levels.into_iter().map(InterpLevelDto::into_slint).collect();
                ui.set_pref_interp_levels(ModelRc::from(Rc::new(VecModel::from(rows))));
            }
        });
    });
}

pub fn select_interp_level(ctx: &AppCtx, level: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.player_set_interp_level(json!({ "level": level })) {
        Ok(_) => {
            ctx.toast("补帧档位已更新", false);
            refresh_interp(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_interp(&ctx);
        }
    });
}

pub fn install_interp(ctx: &AppCtx, pack: String) {
    let is_trt = pack.trim() == "trt";
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            if is_trt {
                ui.set_pref_interp_trt_preparing(true);
                ui.set_pref_interp_progress("正在准备 N 卡 TensorRT 加速包...".into());
            } else {
                ui.set_pref_interp_installing(true);
                ui.set_pref_interp_progress("正在准备 AI 补帧运行库...".into());
            }
        }
    });
    let ctx = ctx.clone();
    ctx.toast(
        if is_trt {
            "正在后台下载并预建 TensorRT 补帧引擎，请稍候..."
        } else {
            "开始后台下载 AI 补帧运行库，请稍候..."
        },
        false,
    );
    std::thread::spawn(move || {
        let args = if is_trt {
            json!({ "pack": "trt" })
        } else {
            json!({})
        };
        match ctx.core.player_interp_install(args) {
            Ok(_) => {
                ctx.toast(
                    if is_trt {
                        "TensorRT 补帧加速包已就绪"
                    } else {
                        "AI 补帧运行库安装完成"
                    },
                    false,
                );
                refresh_interp(&ctx);
            }
            Err(e) => {
                ctx.toast(e.advice(), true);
                refresh_interp(&ctx);
            }
        }
    });
}
