use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::ArnetLevelData;
use crate::pages::{AppCtx, str_field};

use super::fmt_bytes;

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct ArnetLevelDto {
    pub(super) id: String,
    pub(super) name: String,
    pub(super) subtitle: String,
    pub(super) category: String,
    pub(super) size_text: String,
    pub(super) status: String,
    pub(super) selected: bool,
    pub(super) error: String,
}

impl ArnetLevelDto {
    fn into_slint(self) -> ArnetLevelData {
        ArnetLevelData {
            id: SharedString::from(self.id),
            name: SharedString::from(self.name),
            subtitle: SharedString::from(self.subtitle),
            category: SharedString::from(self.category),
            size_text: SharedString::from(self.size_text),
            status: SharedString::from(self.status),
            selected: self.selected,
            error: SharedString::from(self.error),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct ParsedArnetState {
    pub(super) gpu: String,
    pub(super) busy: bool,
    pub(super) active_level: String,
    pub(super) active_label: String,
    pub(super) default_levels: Vec<ArnetLevelDto>,
    pub(super) advanced_levels: Vec<ArnetLevelDto>,
}

pub(super) fn parse_arnet_state(st: &Value) -> ParsedArnetState {
    let gpu = str_field(st, "gpu");
    let busy = st.get("busy").and_then(Value::as_bool).unwrap_or(false);
    let active_level = {
        let s = str_field(st, "active_level");
        if s.is_empty() { "off".to_string() } else { s }
    };
    let mut default_levels = Vec::new();
    let mut advanced_levels = Vec::new();
    let mut matched_active_name = String::new();

    if let Some(arr) = st.get("levels").and_then(Value::as_array) {
        for lv in arr {
            let id = str_field(lv, "id");
            let name = str_field(lv, "name");
            let subtitle_raw = str_field(lv, "subtitle");
            let subtitle = if subtitle_raw.is_empty() {
                shader_subtitle_for(&id).to_string()
            } else {
                subtitle_raw
            };
            let category = str_field(lv, "category");
            let size_text = lv
                .get("bytes")
                .and_then(Value::as_u64)
                .filter(|b| *b > 0)
                .map(fmt_bytes)
                .unwrap_or_default();
            let status = {
                let s = str_field(lv, "status");
                if s.is_empty() {
                    "not_installed".to_string()
                } else {
                    s
                }
            };
            let selected = lv.get("selected").and_then(Value::as_bool).unwrap_or(false);
            let error = str_field(lv, "error");
            if id == active_level && !name.is_empty() {
                matched_active_name = name.clone();
            }
            let dto = ArnetLevelDto {
                id,
                name,
                subtitle,
                category: category.clone(),
                size_text,
                status,
                selected,
                error,
            };
            if category == "advanced" {
                advanced_levels.push(dto);
            } else {
                default_levels.push(dto);
            }
        }
    }

    let active_label = if active_level == "off" {
        "未启用".to_string()
    } else if !matched_active_name.is_empty() {
        matched_active_name
    } else if active_level.starts_with("ak_") {
        "Anime4K (播放器)".to_string()
    } else {
        active_level.clone()
    };

    ParsedArnetState {
        gpu,
        busy,
        active_level,
        active_label,
        default_levels,
        advanced_levels,
    }
}

pub(crate) fn shader_subtitle_for(id: &str) -> &'static str {
    match id {
        "off" => "原画直出 · 最低 GPU 负载",
        "ak_a" => "标准线条恢复 + 2× 超分 · 全分辨率适用",
        "ak_b" => "柔和去噪 + 2× 超分 · 全分辨率适用",
        "ak_c" => "强力降噪与轮廓锐化 · 全分辨率适用",
        "ak_aa" => "双重 Restore · 精细纹理超采样",
        "ak_bb" => "双重柔和修复 · 推荐独显全分辨率",
        "ak_ca" => "深度去噪 + 二次细节重建 · 全分辨率",
        "arnet_b8" => "9.8K 参数 · 1× 算力 · 手机/TV/核显适用",
        "arnet_b16" => "19.3K 参数 · 2× 算力 · 主流核显/入门独显",
        "arnet_b32" => "38.1K 参数 · 4× 算力 · 主流独显推荐",
        "arnet_b64" => "75.7K 参数 · 8× 算力 · 中高端独显",
        "arnet_b8_box" => "Box 退化线条还原 + 轻降噪 · 1× 算力",
        "arnet_b16_box" => "Box 退化线条还原 + 轻降噪 · 2× 算力",
        "arnet_b32_box" => "Box 退化线条还原 + 轻降噪 · 4× 算力",
        "arnet_b64_box" => "Box 退化线条还原 + 轻降噪 · 8× 算力",
        _ => "实时神经网络超分",
    }
}

/// 从核心层实时拉取当前激活的画面增强档位（Anime4K 内置于播放器，设置页聚焦 ARNet）
pub fn refresh_shaders(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(raw) = ctx.core.player_shader_levels(json!({})) else {
            return;
        };
        let mut selected_id = "off".to_string();
        if let Some(arr) = raw.as_array() {
            for it in arr {
                let selected = it.get("selected").and_then(Value::as_bool).unwrap_or(false);
                if selected {
                    let id = str_field(it, "id");
                    if !id.is_empty() {
                        selected_id = id;
                    }
                    break;
                }
            }
        }
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_shader_level(selected_id.into());
            }
        });
    });
}

/// 从核心层拉取 ARNet 神经网络超分档位清单与就绪状态
pub fn refresh_arnet(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Ok(st) = ctx.core.player_arnet_state(json!({})) else {
            return;
        };
        let parsed = parse_arnet_state(&st);
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_pref_arnet_gpu(parsed.gpu.into());
                ui.set_pref_arnet_busy(parsed.busy);
                ui.set_pref_arnet_active_level(parsed.active_level.into());
                ui.set_pref_arnet_active_label(parsed.active_label.into());
                if !parsed.busy {
                    ui.set_pref_arnet_progress("".into());
                }
                let default_rows: Vec<ArnetLevelData> = parsed
                    .default_levels
                    .into_iter()
                    .map(ArnetLevelDto::into_slint)
                    .collect();
                let advanced_rows: Vec<ArnetLevelData> = parsed
                    .advanced_levels
                    .into_iter()
                    .map(ArnetLevelDto::into_slint)
                    .collect();
                ui.set_pref_arnet_default_levels(ModelRc::from(Rc::new(VecModel::from(
                    default_rows,
                ))));
                ui.set_pref_arnet_advanced_levels(ModelRc::from(Rc::new(VecModel::from(
                    advanced_rows,
                ))));
            }
        });
    });
}

/// 异步下载、校验并离屏预编译指定 ARNet 档位（进度通过 player.arnetProgress 推送）
pub fn prepare_arnet(ctx: &AppCtx, level: String) {
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_arnet_busy(true);
            ui.set_pref_arnet_progress("正在启动下载与预编译，请稍候…".into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.player_arnet_prepare(json!({ "level": level })) {
            Ok(res) => {
                let already = res
                    .get("already_ready")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                if already {
                    ctx.toast("该 ARNet 档位已就绪", false);
                    refresh_arnet(&ctx);
                    refresh_shaders(&ctx);
                } else {
                    refresh_arnet(&ctx);
                }
            }
            Err(e) => {
                ctx.toast(e.advice(), true);
                refresh_arnet(&ctx);
            }
        }
    });
}

/// 删除指定 ARNet 档位文件与就绪标记
pub fn remove_arnet(ctx: &AppCtx, level: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        match ctx.core.player_arnet_remove(json!({ "level": level })) {
            Ok(_) => {
                ctx.toast("已删除 ARNet 模型文件", false);
                refresh_arnet(&ctx);
                refresh_shaders(&ctx);
            }
            Err(e) => {
                ctx.toast(e.advice(), true);
                refresh_arnet(&ctx);
            }
        }
    });
}

/// 选中指定 ARNet 档位（或 off）设为默认画面增强档位
#[allow(dead_code)]
pub fn select_arnet_level(ctx: &AppCtx, level: String) {
    set_shader_level(ctx, level);
}

pub fn set_shader_level(ctx: &AppCtx, level: String) {
    let ui_weak = ctx.ui.clone();
    let lvl_ui = level.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_pref_shader_level(lvl_ui.into());
        }
    });
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.player_set_shader_level(json!({ "level": level })) {
        Ok(res) => {
            let reverted = res.get("reverted").and_then(Value::as_bool).unwrap_or(false);
            let note = str_field(&res, "note");
            if reverted {
                let msg = if note.is_empty() {
                    "当前显卡无法编译该着色器，已自动回退为关闭".to_string()
                } else {
                    note
                };
                ctx.toast(msg, true);
            } else {
                ctx.toast("画面增强档位已更新（已记住）", false);
            }
            refresh_shaders(&ctx);
            refresh_arnet(&ctx);
        }
        Err(e) => {
            ctx.toast(e.advice(), true);
            refresh_shaders(&ctx);
            refresh_arnet(&ctx);
        }
    });
}
