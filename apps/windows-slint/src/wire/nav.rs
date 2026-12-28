use std::sync::Arc;

use slint::ComponentHandle;

use crate::core;
use crate::pages::{
    AppCtx, detail, downloads, favorites, home, library, localmedia, player::PlayerController,
    plugins, poster_wall, search, servers, settings, uhd,
};
use crate::{MainWindow, PlayerOverlayWindow, shortcuts, win_chrome};

pub(super) fn bind(
    main_ui: &MainWindow,
    overlay_ui: &PlayerOverlayWindow,
    ctx: &AppCtx,
    player_ctrl: &Arc<PlayerController>,
    app_version: &'static str,
) {
    // 无边框窗口原生控制回调
    {
        let ui_weak = main_ui.as_weak();
        main_ui.on_window_drag(move || {
            if let Some(ui) = ui_weak.upgrade() {
                win_chrome::begin_drag(ui.window());
            }
        });
    }
    {
        let ui_weak = main_ui.as_weak();
        main_ui.on_window_minimize(move || {
            if let Some(ui) = ui_weak.upgrade() {
                win_chrome::minimize(ui.window());
            }
        });
    }
    {
        let ui_weak = main_ui.as_weak();
        main_ui.on_window_toggle_maximize(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let maxed = win_chrome::toggle_maximize(ui.window());
                ui.set_is_maximized(maxed);
            }
        });
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(player_ctrl);
        main_ui.on_window_close(move || {
            pc.shutdown_app(&c);
        });
    }
    // 统一接管主窗口与播放浮层的系统关闭请求（Alt+F4 / 任务栏右键关闭 / WM_CLOSE），
    // 确保任意入口关闭都同步清理播放浮层与视频层并干净退出，绝不留下孤立按钮或后台声音。
    {
        let c = ctx.clone();
        let pc = Arc::clone(player_ctrl);
        main_ui.window().on_close_requested(move || {
            pc.shutdown_app(&c);
            slint::CloseRequestResponse::HideWindow
        });
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(player_ctrl);
        overlay_ui.window().on_close_requested(move || {
            pc.shutdown_app(&c);
            slint::CloseRequestResponse::HideWindow
        });
    }

    // 全局快捷键 & 右键菜单 & Ctrl+K 快捷搜索
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        let refresh_current_route = move |c: &AppCtx, ui_weak: &slint::Weak<MainWindow>| {
            let route = ui_weak
                .upgrade()
                .map(|u| u.get_current_route().to_string())
                .unwrap_or_else(|| "home".into());
            match route.as_str() {
                "poster_wall" => poster_wall::refresh_live(c),
                "unmatched" => localmedia::load_unmatched_page(c),
                "home" => {
                    if c.current_session().map(|s| s.is_scrapable()).unwrap_or(false) {
                        poster_wall::refresh_live(c);
                    } else {
                        home::load_force(c);
                    }
                }
                "library" => {
                    if c.current_session().map(|s| s.is_scrapable()).unwrap_or(false) {
                        poster_wall::refresh_live(c);
                    } else {
                        library::open_overview(c);
                        localmedia::sync_active_source_state(c);
                    }
                }
                "discover" => favorites::load_rankings(c, true),
                "favorites" => favorites::load_favorites(c),
                "calendar" => favorites::load_calendar(c),
                "aggregate" => favorites::load_aggregate(c),
                "downloads" => downloads::refresh(c),
                "plugins" => plugins::refresh(c),
                "servers" => {
                    servers::refresh_accounts(c);
                    localmedia::load_cloud_drivers(c);
                }
                "uhd" => uhd::load_account_panel(c),
                "settings" => settings::load(c, app_version),
                _ => {}
            }
            c.toast("已刷新当前页面", false);
        };
        let go_back_route = move |c: &AppCtx, ui_weak: &slint::Weak<MainWindow>| {
            let (route, in_person) = ui_weak
                .upgrade()
                .map(|u| {
                    (
                        u.get_current_route().to_string(),
                        u.get_search_person_mode(),
                    )
                })
                .unwrap_or_default();
            if route == "detail" {
                detail::go_back(c);
            } else if route == "search" && in_person {
                search::clear_person_mode(c);
            } else {
                c.go_back();
            }
        };

        let c_gs = c.clone();
        let ui_gs = ui_weak.clone();
        main_ui.on_global_shortcut(move |combo| match combo.as_str() {
            "f5" => refresh_current_route(&c_gs, &ui_gs),
            "alt+left" => go_back_route(&c_gs, &ui_gs),
            _ => {}
        });

        // 统一键盘分发：
        // 1) 播放态若 Win32 焦点落在主窗（Alt+Tab / 任务栏点击 / 拖窗后），无缝转交播放快捷键
        // 2) 非播放态走 ShortcutRegistry 动态查表（含用户改键 + Ctrl 控制码 / 全角标点兼容）
        let c_dk = c.clone();
        let ui_dk = ui_weak.clone();
        let pc_dk = Arc::clone(player_ctrl);
        main_ui.on_dispatch_key(move |text, ctrl_mod, alt_mod, shift_mod, meta_mod| {
            if pc_dk.is_playing() {
                return pc_dk.dispatch_shortcut_key(
                    &c_dk,
                    text.as_str(),
                    ctrl_mod,
                    alt_mod,
                    shift_mod,
                    meta_mod,
                );
            }
            let Some(combo) = shortcuts::combo_from_slint_key(
                text.as_str(),
                ctrl_mod,
                alt_mod,
                shift_mod,
                meta_mod,
            ) else {
                return false;
            };
            let cmd = c_dk
                .shortcuts
                .read()
                .ok()
                .and_then(|reg| reg.resolve_command("global", &combo));
            let Some(cmd) = cmd else {
                return false;
            };
            let Some(ui) = ui_dk.upgrade() else {
                return false;
            };
            match cmd {
                "global.search" => ui.set_quick_search_open(!ui.get_quick_search_open()),
                "global.refresh" => refresh_current_route(&c_dk, &ui_dk),
                "global.back" => go_back_route(&c_dk, &ui_dk),
                "global.theme" => {
                    let next = !ui.get_dark_theme();
                    settings::set_dark_theme(&c_dk, next);
                }
                "global.hints" => ui.set_key_hints_open(!ui.get_key_hints_open()),
                "global.help" => ui.set_shortcuts_help_open(!ui.get_shortcuts_help_open()),
                "nav.1" => ui.invoke_navigate("home".into()),
                "nav.2" => ui.invoke_navigate("library".into()),
                "nav.3" => ui.invoke_navigate("discover".into()),
                "nav.4" => ui.invoke_navigate("downloads".into()),
                "nav.5" => ui.invoke_navigate("plugins".into()),
                "nav.6" => ui.invoke_navigate("servers".into()),
                "nav.7" => ui.invoke_navigate("settings".into()),
                _ => return false,
            }
            true
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_context_menu(move |kind, id, title, x, y, blocked| {
            c.open_context_menu(&kind, id.into(), title.into(), x, y, blocked);
        });
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(player_ctrl);
        main_ui.on_run_context_action(move |act| {
            let c2 = c.clone();
            let pc2 = Arc::clone(&pc);
            c.run_context_action(&act, move |item_id| pc2.play_item(&c2, item_id));
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_quick_search_edited(move |q| search::quick_search(&c, q.into()));
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_quick_search_submit(move |q| {
            let q_str = q.to_string();
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_search_query(q_str.clone().into());
            }
            c.navigate("search");
            search::run(&c, q_str, "all".into());
        });
    }

    // 导航路由：先切路由让顶栏滑块丝滑过渡，90ms 后再在后台拉取页面数据避免帧卡顿
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_navigate(move |route| {
            let is_scrapable = c
                .current_session()
                .map(|s| s.is_scrapable())
                .unwrap_or(false);
            let r = if is_scrapable && route.as_str() == "home" {
                "poster_wall".to_string()
            } else if is_scrapable && route.as_str() == "library" {
                "unmatched".to_string()
            } else {
                route.to_string()
            };
            let already_on = ui_weak
                .upgrade()
                .map(|u| u.get_current_route().as_str() == r.as_str())
                .unwrap_or(false);
            if already_on {
                return;
            }
            c.navigate(&r);
            if r == "poster_wall" {
                poster_wall::load(&c);
                return;
            }
            if r == "unmatched" {
                localmedia::load_unmatched_page(&c);
                return;
            }
            // 切回首页 0ms 秒显：若当前服首页已加载则直接恢复视图，绝不重复加载整页与重新解码图片
            if r == "home" {
                home::ensure_loaded(&c);
                return;
            }
            let c_bg = c.clone();
            let ui_chk = ui_weak.clone();
            std::thread::spawn(move || {
                std::thread::sleep(std::time::Duration::from_millis(90));
                let c_run = c_bg.clone();
                let r_run = r.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    let still_on = ui_chk
                        .upgrade()
                        .map(|u| u.get_current_route().as_str() == r_run.as_str())
                        .unwrap_or(false);
                    if !still_on {
                        return;
                    }
                    match r_run.as_str() {
                        "home" => home::ensure_loaded(&c_run),
                        "library" => {
                            library::open_overview(&c_run);
                            localmedia::sync_active_source_state(&c_run);
                        }
                        "discover" => favorites::load_rankings(&c_run, false),
                        "favorites" => favorites::load_favorites(&c_run),
                        "calendar" => favorites::load_calendar(&c_run),
                        "aggregate" => favorites::load_aggregate(&c_run),
                        "search" => search::load_history(&c_run),
                        "downloads" => downloads::refresh(&c_run),
                        "plugins" => plugins::refresh(&c_run),
                        "uhd" => {
                            let tab = ui_chk
                                .upgrade()
                                .map(|u| u.get_uhd_active_tab())
                                .unwrap_or(0);
                            match tab {
                                0 => uhd::load_account_panel(&c_run),
                                1 => uhd::load_library_prefs(&c_run),
                                2 => uhd::load_speed_panel(&c_run),
                                _ => uhd::refresh_watch_party(&c_run),
                            }
                        }
                        "servers" => {
                            servers::refresh_accounts_silent(&c_run);
                            localmedia::load_cloud_drivers(&c_run);
                        }
                        "settings" => settings::load(&c_run, app_version),
                        _ => {}
                    }
                });
            });
        });
    }

    // 首页 Hero 轮播 & 跳转
    {
        let c = ctx.clone();
        main_ui.on_hero_prev(move || home::step_hero(&c, -1));
    }
    {
        let c = ctx.clone();
        main_ui.on_hero_next(move || home::step_hero(&c, 1));
    }
    {
        let c = ctx.clone();
        main_ui.on_hero_select(move |i| home::select_side_hero(&c, i));
    }
    {
        main_ui.on_home_scrolling_changed(move |scrolling| {
            core::images::set_scrolling(scrolling);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_home(move || home::load_force(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_library_from_home(move |id| {
            let pid: String = id.into();
            let sort = c.sort_for_view(&pid);
            c.navigate("library");
            library::open_view(&c, pid, sort);
        });
    }
}
