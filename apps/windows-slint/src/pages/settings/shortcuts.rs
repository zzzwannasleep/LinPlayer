use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::ShortcutRowData;
use crate::pages::AppCtx;

// ── 3. 快捷键管理(含同范围冲突标红, UI_PC.md §5.1) ─────────────────────
pub fn sync_shortcuts_to_ui(ctx: &AppCtx) {
    let rows: Vec<ShortcutRowData> = ctx
        .shortcuts
        .read()
        .map(|reg| {
            reg.rows()
                .into_iter()
                .map(|r| ShortcutRowData {
                    id: SharedString::from(r.id),
                    scope: SharedString::from(r.scope),
                    label: SharedString::from(r.label),
                    combo: SharedString::from(r.combo),
                    editable: r.editable,
                    conflict: r.conflict,
                    conflict_with: SharedString::from(r.conflict_with),
                })
                .collect()
        })
        .unwrap_or_default();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_shortcuts_rows(ModelRc::from(Rc::new(VecModel::from(rows))));
        }
    });
}

pub fn update_shortcut(ctx: &AppCtx, id: String, combo: String) {
    let (res, map_val) = {
        let Ok(mut reg) = ctx.shortcuts.write() else {
            return;
        };
        let r = reg.set_binding(&id, &combo);
        let m = reg.to_json_map();
        (r, m)
    };
    match res {
        Ok(Some(conflict_label)) => {
            ctx.toast(format!("警告：该快捷键与「{conflict_label}」冲突（已标红）"), true);
        }
        Ok(None) => ctx.toast("快捷键已更新", false),
        Err(msg) => {
            ctx.toast(msg, true);
            return;
        }
    }
    sync_shortcuts_to_ui(ctx);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.invoke_focus_root();
        }
    });
    let c = ctx.clone();
    std::thread::spawn(move || {
        let _ = c
            .core
            .player_set_playback_prefs(json!({ "settings": { "shortcuts": Value::Object(map_val) } }));
    });
}

pub fn reset_shortcuts(ctx: &AppCtx) {
    if let Ok(mut reg) = ctx.shortcuts.write() {
        reg.reset_all();
    }
    sync_shortcuts_to_ui(ctx);
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.invoke_focus_root();
        }
    });
    let c = ctx.clone();
    std::thread::spawn(move || {
        let _ = c
            .core
            .player_set_playback_prefs(json!({ "settings": { "shortcuts": {} } }));
        c.toast("已恢复全部默认快捷键", false);
    });
}
