use std::rc::Rc;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ModelRc, SharedString, VecModel};

use crate::{
    PluginItemData, PluginMarketItem, PluginRepoItem, PluginSettingField, PluginSurfaceNode,
    PluginTakeoverSlot, win_chrome,
};

use super::{AppCtx, str_field};

pub fn refresh(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        // 1) 已安装插件 + 安全模式状态 + 待更新列表
        let list_val = ctx
            .core
            .plugin_list(json!({ "with_updates": true }))
            .unwrap_or(Value::Null);
        let safe_banner = str_field(&list_val, "safe_banner");
        let disabled_all = list_val
            .get("disabled_all")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let arr_opt = list_val
            .get("plugins")
            .and_then(Value::as_array)
            .or_else(|| list_val.as_array());
        let mut installed = Vec::new();
        if let Some(arr) = arr_opt {
            for p in arr {
                let latest = str_field(p, "latest_version");
                let ver = str_field(p, "version");
                installed.push(PluginItemData {
                    id: SharedString::from(str_field(p, "id")),
                    name: SharedString::from(str_field(p, "name")),
                    version: SharedString::from(ver.as_str()),
                    description: SharedString::from(str_field(p, "description")),
                    enabled: p.get("enabled").and_then(Value::as_bool).unwrap_or(false),
                    has_update: !latest.is_empty() && latest != ver,
                    latest_version: SharedString::from(latest),
                    locked: p.get("locked").and_then(Value::as_bool).unwrap_or(false),
                    pending_uninstall: p
                        .get("pending_uninstall")
                        .and_then(Value::as_bool)
                        .unwrap_or(false),
                    error_text: SharedString::from(str_field(p, "error")),
                });
            }
        }

        // 2) 仓库与自动更新设置
        let repo_val = ctx.core.plugin_repos(json!({})).unwrap_or(Value::Null);
        let gh_prefix = str_field(&repo_val, "github_prefix");
        let auto_upd = repo_val
            .get("auto_update")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let mut repos = Vec::new();
        if let Some(arr) = repo_val.get("repos").and_then(Value::as_array) {
            for r in arr {
                repos.push(PluginRepoItem {
                    url: SharedString::from(str_field(r, "url")),
                    name: SharedString::from({
                        let n = str_field(r, "name");
                        if n.is_empty() { str_field(r, "url") } else { n }
                    }),
                    count: r.get("count").and_then(Value::as_i64).unwrap_or(0) as i32,
                });
            }
        }

        // 3) 接管位分配
        let mut takeovers = Vec::new();
        if let Ok(tv) = ctx.core.plugin_takeovers(json!({})) {
            if let Some(arr) = tv.as_array() {
                for s in arr {
                    takeovers.push(PluginTakeoverSlot {
                        slot: SharedString::from(str_field(s, "slot")),
                        label: SharedString::from({
                            let l = str_field(s, "label");
                            if l.is_empty() { str_field(s, "slot") } else { l }
                        }),
                        plugin_id: SharedString::from(str_field(s, "plugin_id")),
                        plugin_name: SharedString::from({
                            let n = str_field(s, "plugin_name");
                            if n.is_empty() { "官方默认".into() } else { n }
                        }),
                    });
                }
            }
        }

        // 4) 开发模式已挂目录
        let mut dev_items = Vec::new();
        if let Ok(dv) = ctx.core.plugin_dev_list(json!({})) {
            if let Some(map) = dv.as_object() {
                for (id, dir) in map {
                    dev_items.push(PluginRepoItem {
                        url: SharedString::from(dir.as_str().unwrap_or("")),
                        name: SharedString::from(id.as_str()),
                        count: 0,
                    });
                }
            }
        }

        let ui_weak = ctx.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_plugins_list(ModelRc::from(Rc::new(VecModel::from(installed))));
                ui.set_plugins_safe_banner(safe_banner.into());
                ui.set_plugins_disabled_all(disabled_all);
                ui.set_plugins_repos(ModelRc::from(Rc::new(VecModel::from(repos))));
                ui.set_plugins_github_prefix(gh_prefix.into());
                ui.set_plugins_auto_update(auto_upd);
                ui.set_plugins_takeovers(ModelRc::from(Rc::new(VecModel::from(takeovers))));
                ui.set_plugins_dev_list(ModelRc::from(Rc::new(VecModel::from(dev_items))));
            }
        });
    });
}

pub fn load_market(ctx: &AppCtx, force: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_market(json!({ "refresh": force })) {
        Ok(v) => {
            let arr_opt = v
                .get("items")
                .and_then(Value::as_array)
                .or_else(|| v.get("plugins").and_then(Value::as_array))
                .or_else(|| v.as_array());
            let mut rows = Vec::new();
            if let Some(arr) = arr_opt {
                for it in arr {
                    rows.push(PluginMarketItem {
                        id: SharedString::from(str_field(it, "id")),
                        repo: SharedString::from(str_field(it, "repo")),
                        name: SharedString::from(str_field(it, "name")),
                        version: SharedString::from(str_field(it, "version")),
                        author: SharedString::from(str_field(it, "author")),
                        description: SharedString::from(str_field(it, "description")),
                        installed: it.get("installed").and_then(Value::as_bool).unwrap_or(false),
                    });
                }
            }
            let ui_weak = ctx.ui.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_plugins_market(ModelRc::from(Rc::new(VecModel::from(rows))));
                }
            });
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn install_from_repo(ctx: &AppCtx, repo: String, id: String) {
    let ctx = ctx.clone();
    ctx.toast("正在从仓库下载安装插件...", false);
    std::thread::spawn(move || match ctx.core.plugin_install_from_repo(json!({
        "repo": repo,
        "id": id,
    })) {
        Ok(_) => {
            ctx.toast("插件安装成功", false);
            refresh(&ctx);
            load_market(&ctx, false);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn install_local_file(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(path) = win_chrome::pick_file("选择插件包 (.lpplugin)", "LinPlayer 插件包", "*.lpplugin;*.zip") else {
            return;
        };
        match ctx.core.plugin_install_file(json!({ "path": path })) {
            Ok(v) => {
                let name = str_field(&v, "name");
                ctx.toast(format!("已安装本地插件 {name}"), false);
                refresh(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn set_enabled(ctx: &AppCtx, id: String, enabled: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_set_enabled(json!({
        "id": id,
        "enabled": enabled,
    })) {
        Ok(_) => {
            ctx.toast(if enabled { "插件已启用" } else { "插件已停用" }, false);
            refresh(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn toggle_disable_all(ctx: &AppCtx, disable: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = if disable {
            ctx.core.plugin_disable_all(json!({}))
        } else {
            ctx.core.plugin_restore_all(json!({}))
        };
        match res {
            Ok(_) => {
                ctx.toast(if disable { "已一键停用全部插件" } else { "已恢复插件启用状态" }, false);
                refresh(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn uninstall(ctx: &AppCtx, id: String, delete_data: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_uninstall(json!({
        "id": id,
        "delete_data": delete_data,
    })) {
        Ok(_) => {
            ctx.toast("已提交插件卸载", false);
            refresh(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn rollback(ctx: &AppCtx, id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_rollback(json!({ "id": id })) {
        Ok(_) => {
            ctx.toast("已回退到上一版本", false);
            refresh(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn update_all(ctx: &AppCtx) {
    let ctx = ctx.clone();
    ctx.toast("正在检查并更新全部插件...", false);
    std::thread::spawn(move || match ctx.core.plugin_update_all(json!({})) {
        Ok(v) => {
            let ok = v.get("ok").and_then(Value::as_array).map(|a| a.len()).unwrap_or(0);
            ctx.toast(format!("插件批量更新完成（成功 {ok} 个）"), false);
            refresh(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn open_plugin_settings(ctx: &AppCtx, id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_detail(json!({ "id": id })) {
        Ok(d) => {
            let title = d
                .get("info")
                .map(|i| str_field(i, "name"))
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| id.clone());
            let values = d.get("values").and_then(Value::as_object);
            let mut fields = Vec::new();
            if let Some(arr) = d.get("settings").and_then(Value::as_array) {
                for s in arr {
                    let key = str_field(s, "key");
                    let label = {
                        let l = str_field(s, "label");
                        if l.is_empty() { key.clone() } else { l }
                    };
                    let kind = str_field(s, "type");
                    let cur = values.and_then(|m| m.get(&key));
                    let v_bool = cur.and_then(Value::as_bool).unwrap_or(false);
                    let v_text = cur
                        .map(|v| {
                            v.as_str()
                                .map(ToString::to_string)
                                .unwrap_or_else(|| v.to_string())
                        })
                        .unwrap_or_default();
                    fields.push(PluginSettingField {
                        key: SharedString::from(key),
                        label: SharedString::from(label),
                        kind: SharedString::from(if kind == "boolean" || kind == "bool" {
                            "bool"
                        } else {
                            "text"
                        }),
                        value_text: SharedString::from(v_text),
                        value_bool: v_bool,
                    });
                }
            }
            let ui_weak = ctx.ui.clone();
            let id_ui = id.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_plugin_settings_id(id_ui.into());
                    ui.set_plugin_settings_title(title.into());
                    ui.set_plugin_settings_fields(ModelRc::from(Rc::new(VecModel::from(fields))));
                }
            });
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn save_plugin_setting_text(ctx: &AppCtx, id: String, key: String, val: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_set_setting(json!({
        "id": id,
        "key": key,
        "value": val,
    })) {
        Ok(_) => ctx.toast("插件设置已生效", false),
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn save_plugin_setting_bool(ctx: &AppCtx, id: String, key: String, val: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_set_setting(json!({
        "id": id,
        "key": key,
        "value": val,
    })) {
        Ok(_) => {
            open_plugin_settings(&ctx, id);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn add_repo(ctx: &AppCtx, url: String) {
    let u = url.trim().to_string();
    if u.is_empty() {
        return;
    }
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_add_repo(json!({ "url": u })) {
        Ok(_) => {
            ctx.toast("已添加插件仓库", false);
            refresh(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn remove_repo(ctx: &AppCtx, url: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_remove_repo(json!({ "url": url })) {
        Ok(_) => {
            ctx.toast("已移除插件仓库", false);
            refresh(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn set_github_prefix(ctx: &AppCtx, prefix: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx
        .core
        .plugin_set_github_prefix(json!({ "prefix": prefix.trim() }))
    {
        Ok(_) => {
            ctx.toast("插件仓库镜像前缀已保存", false);
            refresh(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn set_auto_update(ctx: &AppCtx, on: bool) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx.core.plugin_set_auto_update(json!({ "on": on }));
        refresh(&ctx);
    });
}

pub fn dev_load_dir(ctx: &AppCtx) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let Some(dir) = win_chrome::pick_folder("选择开发中的插件目录") else {
            return;
        };
        match ctx.core.plugin_dev_load(json!({ "dir": dir })) {
            Ok(v) => {
                ctx.toast(format!("已挂载开发插件 {}", str_field(&v, "name")), false);
                refresh(&ctx);
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn dev_unload(ctx: &AppCtx, id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || match ctx.core.plugin_dev_unload(json!({ "id": id })) {
        Ok(_) => {
            ctx.toast("已卸载开发插件", false);
            refresh(&ctx);
        }
        Err(e) => ctx.toast(e.advice(), true),
    });
}

pub fn open_surface(ctx: &AppCtx, plugin_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let res = ctx.core.plugin_ui_mount(json!({
            "plugin": plugin_id,
            "target": "main",
            "kind": "page",
        }));
        match res {
            Ok(doc) => {
                let mut rows = Vec::new();
                collect_nodes(&doc, &mut rows);
                if rows.is_empty() {
                    rows.push(PluginSurfaceNode {
                        kind: "text".into(),
                        title: "该插件未提供独立的扩展页面视图".into(),
                        subtitle: SharedString::new(),
                        action: SharedString::new(),
                    });
                }
                let ui_weak = ctx.ui.clone();
                let title = format!("插件扩展页 · {plugin_id}");
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_plugin_surface_title(title.into());
                        ui.set_plugin_surface_nodes(ModelRc::from(Rc::new(VecModel::from(rows))));
                    }
                });
            }
            Err(e) => ctx.toast(e.advice(), true),
        }
    });
}

pub fn trigger_action(ctx: &AppCtx, action_id: String) {
    let ctx = ctx.clone();
    std::thread::spawn(move || {
        let _ = ctx.core.plugin_ui_event(json!({
            "surface": "main",
            "fn": action_id,
        }));
    });
}

fn collect_nodes(node: &Value, out: &mut Vec<PluginSurfaceNode>) {
    if let Some(obj) = node.as_object() {
        let typ = obj.get("type").and_then(Value::as_str).unwrap_or("");
        if let Some(text) = obj
            .get("props")
            .and_then(|p| {
                p.get("text")
                    .or_else(|| p.get("label"))
                    .or_else(|| p.get("title"))
            })
            .and_then(Value::as_str)
        {
            let kind = if typ.eq_ignore_ascii_case("Button") {
                "button"
            } else if typ.eq_ignore_ascii_case("Heading") {
                "heading"
            } else {
                "text"
            };
            let sub = obj
                .get("props")
                .and_then(|p| p.get("subtitle").or_else(|| p.get("description")))
                .and_then(Value::as_str)
                .unwrap_or("");
            let action = obj
                .get("props")
                .and_then(|p| p.get("onClick"))
                .and_then(Value::as_str)
                .unwrap_or("");
            out.push(PluginSurfaceNode {
                kind: SharedString::from(kind),
                title: SharedString::from(text),
                subtitle: SharedString::from(sub),
                action: SharedString::from(action),
            });
        }
        if let Some(children) = obj.get("children").and_then(Value::as_array) {
            for c in children {
                collect_nodes(c, out);
            }
        }
        if let Some(ops) = obj.get("ops").and_then(Value::as_array) {
            for op in ops {
                collect_nodes(op, out);
            }
        }
    } else if let Some(arr) = node.as_array() {
        for item in arr {
            collect_nodes(item, out);
        }
    }
}
