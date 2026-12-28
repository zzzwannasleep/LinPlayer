use std::rc::Rc;
use std::sync::{LazyLock, Mutex};

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::pages::{AppCtx, poster_wall, servers, str_field};
use crate::{LocalFileEntry, ScrapeRootItem, win_chrome};

use super::scan::sync_active_source_state;

static LOCAL_ADD_SUBROOTS: LazyLock<Mutex<Vec<(String, String)>>> =
    LazyLock::new(|| Mutex::new(Vec::new()));

#[derive(Clone, Default)]
struct ScrapePickerState {
    server_id: String,
    stack: Vec<(String, String)>,    // (dir_id, dir_name)
    selected: Vec<(String, String)>, // (root_id, label)
}

static SCRAPE_PICKER: LazyLock<Mutex<ScrapePickerState>> =
    LazyLock::new(|| Mutex::new(ScrapePickerState::default()));

fn sync_local_add_subroots_ui(ctx: &AppCtx) {
    let rows: Vec<ScrapeRootItem> = LOCAL_ADD_SUBROOTS
        .lock()
        .ok()
        .map(|list| {
            list.iter()
                .map(|(id, label)| ScrapeRootItem {
                    id: SharedString::from(id.as_str()),
                    label: SharedString::from(label.as_str()),
                })
                .collect()
        })
        .unwrap_or_default();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_local_add_selected_roots(ModelRc::from(Rc::new(VecModel::from(rows))));
        }
    });
}

pub fn pick_local_source_folder(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(dir) = win_chrome::pick_folder("选择本地媒体库文件夹") else {
            return;
        };
        if let Ok(mut list) = LOCAL_ADD_SUBROOTS.lock() {
            list.clear();
        }
        sync_local_add_subroots_ui(&ctx);
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_local_add_folder_path(dir.into());
            }
        });
    });
}

pub fn pick_local_add_subroot(ctx: &AppCtx, root_folder: String) {
    let root_folder = root_folder.trim().to_string();
    if root_folder.is_empty() {
        ctx.toast("请先选择根文件夹路径", true);
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(picked) = win_chrome::pick_folder("选择要刮削的子目录") else {
            return;
        };
        let root_p = std::path::Path::new(&root_folder);
        let picked_p = std::path::Path::new(&picked);
        let rel = match picked_p.strip_prefix(root_p) {
            Ok(r) => r.to_string_lossy().replace('\\', "/"),
            Err(_) => {
                ctx.toast("所选子目录必须位于上面选择的根文件夹内", true);
                return;
            }
        };
        let rel = rel.trim_matches('/').to_string();
        if rel.is_empty() {
            ctx.toast("已选择整个根目录，无需额外添加子目录", false);
            return;
        }
        if let Ok(mut list) = LOCAL_ADD_SUBROOTS.lock() {
            if !list.iter().any(|(id, _)| id == &rel) {
                list.push((rel.clone(), rel));
            }
        }
        sync_local_add_subroots_ui(&ctx);
    });
}

pub fn remove_local_add_subroot(ctx: &AppCtx, id: String) {
    if let Ok(mut list) = LOCAL_ADD_SUBROOTS.lock() {
        list.retain(|(rid, _)| rid != &id);
    }
    sync_local_add_subroots_ui(ctx);
}

pub fn add_local_source(ctx: &AppCtx, folder_path: String, name: String, enable_scrape: bool) {
    let folder = folder_path.trim().to_string();
    if folder.is_empty() {
        ctx.toast("请先选择本地文件夹路径", true);
        return;
    }
    let selected_subroots: Vec<(String, String)> = LOCAL_ADD_SUBROOTS
        .lock()
        .ok()
        .map(|g| g.clone())
        .unwrap_or_default();
    let ctx = ctx.clone();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_servers_busy(true);
            ui.set_servers_status("正在注册本地文件夹源...".into());
        }
    });

    std::thread::spawn(move || {
        let display = if name.trim().is_empty() {
            std::path::Path::new(&folder)
                .file_name()
                .map(|s| s.to_string_lossy().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| folder.clone())
        } else {
            name.trim().to_string()
        };

        let res = ctx.core.source_login(json!({
            "kind": "local",
            "base_url": folder,
            "username": display,
        }));

        if let Err(e) = res {
            let msg = e.advice();
            let ui_weak = ctx.ui.clone();
            let msg2 = msg.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_servers_busy(false);
                    ui.set_servers_status(msg2.into());
                }
            });
            ctx.toast(msg, true);
            return;
        }

        let roots: Vec<String> = selected_subroots.iter().map(|(id, _)| id.clone()).collect();
        let mut root_names = serde_json::Map::new();
        for (id, lbl) in &selected_subroots {
            root_names.insert(id.clone(), json!(lbl));
        }
        let default_view = if enable_scrape { "library" } else { "folder" };
        let _ = ctx.core.localmedia_set_source_config(json!({
            "server_id": folder,
            "enabled": enable_scrape,
            "scan_roots": roots,
            "scan_root_names": root_names,
            "default_view": default_view,
        }));

        let _ = ctx
            .core
            .account_set_active_server(json!({ "server_id": folder }));

        if enable_scrape {
            let _ = ctx
                .core
                .localmedia_scan(json!({ "server_id": folder, "full": false }));
        }

        if let Ok(mut list) = LOCAL_ADD_SUBROOTS.lock() {
            list.clear();
        }
        sync_local_add_subroots_ui(&ctx);
        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_servers_busy(false);
                ui.set_servers_status("".into());
                ui.set_local_add_folder_path("".into());
            }
        });
        ctx.toast(
            if enable_scrape {
                "本地媒体库已添加并开始刮削扫描"
            } else {
                "本地文件夹源已添加"
            },
            false,
        );
        servers::refresh_accounts_sync(&ctx, false);
        ctx.navigate("poster_wall");
        poster_wall::load(&ctx);
    });
}

fn sync_scrape_picker_selected_ui(ctx: &AppCtx) {
    let rows: Vec<ScrapeRootItem> = SCRAPE_PICKER
        .lock()
        .ok()
        .map(|st| {
            st.selected
                .iter()
                .map(|(id, label)| ScrapeRootItem {
                    id: SharedString::from(id.as_str()),
                    label: SharedString::from(label.as_str()),
                })
                .collect()
        })
        .unwrap_or_default();
    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_scrape_cfg_selected_roots(ModelRc::from(Rc::new(VecModel::from(rows))));
        }
    });
}

fn load_scrape_picker_dir(ctx: &AppCtx, server_id: String, dir_id: String) {
    let (breadcrumb, can_up) = SCRAPE_PICKER
        .lock()
        .ok()
        .map(|st| {
            if st.stack.is_empty() {
                ("根目录".to_string(), false)
            } else {
                (
                    format!(
                        "根目录 / {}",
                        st.stack
                            .iter()
                            .map(|(_, n)| n.as_str())
                            .collect::<Vec<_>>()
                            .join(" / ")
                    ),
                    true,
                )
            }
        })
        .unwrap_or_else(|| ("根目录".to_string(), false));

    let ui_weak = ctx.ui.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(ui) = ui_weak.upgrade() {
            ui.set_scrape_picker_path(breadcrumb.into());
            ui.set_scrape_picker_can_up(can_up);
            ui.set_scrape_picker_loading(true);
        }
    });

    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.source_list_dir(json!({
        "server_id": server_id,
        "dir_id": dir_id,
    })) {
        Ok(v) => {
            let mut rows = Vec::new();
            let arr = v
                .as_array()
                .or_else(|| v.get("entries").and_then(Value::as_array))
                .or_else(|| v.get("items").and_then(Value::as_array));
            if let Some(list) = arr {
                for ent in list {
                    let is_dir = ent.get("is_dir").and_then(Value::as_bool).unwrap_or(false);
                    if !is_dir {
                        continue;
                    }
                    let id = str_field(ent, "id");
                    let name = str_field(ent, "name");
                    rows.push(LocalFileEntry {
                        id: SharedString::from(id),
                        name: SharedString::from(name),
                        is_dir: true,
                        size_text: SharedString::from("文件夹"),
                        modified_text: SharedString::new(),
                    });
                }
            }
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_scrape_picker_entries(ModelRc::from(Rc::new(VecModel::from(rows))));
                    ui.set_scrape_picker_loading(false);
                }
            });
        }
        Err(e) => {
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_scrape_picker_entries(ModelRc::from(Rc::new(VecModel::from(Vec::new()))));
                    ui.set_scrape_picker_loading(false);
                }
            });
            ctx.toast(e.advice(), true);
        }
    });
}

pub fn open_active_scrape_modal(ctx: &AppCtx) {
    let Some(sess) = ctx.current_session() else {
        ctx.toast("当前没有活跃的媒体源", true);
        return;
    };
    open_source_scrape_modal(
        ctx,
        sess.canonical_server().to_string(),
        sess.server_name.clone(),
    );
}

pub fn open_source_scrape_modal(ctx: &AppCtx, server_id: String, server_name: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let cfg = ctx
            .core
            .localmedia_get_source_config(json!({ "server_id": server_id }))
            .unwrap_or_else(|_| json!({}));
        let enabled = cfg.get("enabled").and_then(Value::as_bool).unwrap_or(false);
        let default_view = {
            let s = str_field(&cfg, "default_view");
            if s.is_empty() {
                "library".to_string()
            } else {
                s
            }
        };
        let names_map = cfg.get("scan_root_names").and_then(Value::as_object);
        let mut selected = Vec::new();
        if let Some(arr) = cfg.get("scan_roots").and_then(Value::as_array) {
            for r in arr {
                if let Some(id) = r.as_str() {
                    if id.trim().is_empty() {
                        continue;
                    }
                    let label = names_map
                        .and_then(|m| m.get(id))
                        .and_then(Value::as_str)
                        .filter(|s| !s.trim().is_empty())
                        .unwrap_or(id)
                        .to_string();
                    selected.push((id.to_string(), label));
                }
            }
        }
        if let Ok(mut st) = SCRAPE_PICKER.lock() {
            *st = ScrapePickerState {
                server_id: server_id.clone(),
                stack: Vec::new(),
                selected,
            };
        }
        sync_scrape_picker_selected_ui(&ctx);

        let ui_weak = ctx.ui.clone();
        let sid_ui = server_id.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_scrape_cfg_server_id(sid_ui.into());
                ui.set_scrape_cfg_server_name(server_name.into());
                ui.set_scrape_cfg_enabled(enabled);
                ui.set_scrape_cfg_default_view(default_view.into());
                ui.set_scrape_cfg_modal_open(true);
            }
        });
        load_scrape_picker_dir(&ctx, server_id, String::new());
    });
}

pub fn scrape_picker_enter(ctx: &AppCtx, dir_id: String, dir_name: String) {
    let server_id = {
        let Ok(mut st) = SCRAPE_PICKER.lock() else {
            return;
        };
        st.stack.push((dir_id.clone(), dir_name));
        st.server_id.clone()
    };
    load_scrape_picker_dir(ctx, server_id, dir_id);
}

pub fn scrape_picker_up(ctx: &AppCtx) {
    let (server_id, parent_id) = {
        let Ok(mut st) = SCRAPE_PICKER.lock() else {
            return;
        };
        st.stack.pop();
        let pid = st.stack.last().map(|(id, _)| id.clone()).unwrap_or_default();
        (st.server_id.clone(), pid)
    };
    load_scrape_picker_dir(ctx, server_id, parent_id);
}

pub fn scrape_picker_select_current(ctx: &AppCtx) {
    let added = {
        let Ok(mut st) = SCRAPE_PICKER.lock() else {
            return;
        };
        let Some((cur_id, _)) = st.stack.last().cloned() else {
            return;
        };
        let label = st
            .stack
            .iter()
            .map(|(_, n)| n.as_str())
            .collect::<Vec<_>>()
            .join(" / ");
        if st.selected.iter().any(|(id, _)| id == &cur_id) {
            false
        } else {
            st.selected.push((cur_id, label));
            true
        }
    };
    sync_scrape_picker_selected_ui(ctx);
    if added {
        ctx.toast("已添加到刮削目录", false);
    } else {
        ctx.toast("该目录已在刮削列表中", false);
    }
}

pub fn scrape_picker_add_root(ctx: &AppCtx, dir_id: String, dir_name: String) {
    let added = {
        let Ok(mut st) = SCRAPE_PICKER.lock() else {
            return;
        };
        let label = if st.stack.is_empty() {
            dir_name
        } else {
            format!(
                "{} / {}",
                st.stack
                    .iter()
                    .map(|(_, n)| n.as_str())
                    .collect::<Vec<_>>()
                    .join(" / "),
                dir_name
            )
        };
        if st.selected.iter().any(|(id, _)| id == &dir_id) {
            false
        } else {
            st.selected.push((dir_id, label));
            true
        }
    };
    sync_scrape_picker_selected_ui(ctx);
    if added {
        ctx.toast("已添加到刮削目录", false);
    } else {
        ctx.toast("该目录已在刮削列表中", false);
    }
}

pub fn scrape_picker_remove_root(ctx: &AppCtx, dir_id: String) {
    if let Ok(mut st) = SCRAPE_PICKER.lock() {
        st.selected.retain(|(id, _)| id != &dir_id);
    }
    sync_scrape_picker_selected_ui(ctx);
}

pub fn save_source_scrape_config(
    ctx: &AppCtx,
    server_id: String,
    enabled: bool,
    default_view: String,
) {
    let selected: Vec<(String, String)> = SCRAPE_PICKER
        .lock()
        .ok()
        .map(|st| st.selected.clone())
        .unwrap_or_default();
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let roots: Vec<String> = selected.iter().map(|(id, _)| id.clone()).collect();
        let mut root_names = serde_json::Map::new();
        for (id, label) in &selected {
            root_names.insert(id.clone(), json!(label));
        }
        let dv = if default_view == "folder" {
            "folder"
        } else {
            "library"
        };
        match ctx.core.localmedia_set_source_config(json!({
            "server_id": server_id,
            "enabled": enabled,
            "scan_roots": roots,
            "scan_root_names": root_names,
            "default_view": dv,
        })) {
            Ok(_) => {
                ctx.toast("已保存源刮削配置", false);
                if enabled {
                    let _ = ctx
                        .core
                        .localmedia_scan(json!({ "server_id": server_id, "full": false }));
                }
                let ui_weak = ctx.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_scrape_cfg_modal_open(false);
                    }
                });
                sync_active_source_state(&ctx);
                poster_wall::refresh_live(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}
