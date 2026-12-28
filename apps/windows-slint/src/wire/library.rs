use std::sync::Arc;

use slint::ComponentHandle;

use crate::MainWindow;
use crate::pages::{
    AppCtx, detail, downloads, favorites, library, player::PlayerController, plugins, search,
};

pub(super) fn bind(main_ui: &MainWindow, ctx: &AppCtx, player_ctrl: &Arc<PlayerController>) {
    // 媒体库(总览 / 7 档排序持久化记忆 / 全分面筛选 / 分页 / 本地目录浏览)
    {
        let c = ctx.clone();
        main_ui.on_select_library_view(move |id| {
            let pid: String = id.into();
            let sort = c.sort_for_view(&pid);
            library::open_view(&c, pid, sort);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_back_library_overview(move || library::open_overview(&c));
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_change_library_sort(move |sort| {
            if let Some(ui) = ui_weak.upgrade() {
                let view_id = ui.get_library_active_view().to_string();
                let sort_str = sort.to_string();
                c.remember_sort_for_view(&view_id, &sort_str);
                ui.set_library_sort_by(sort);
                ui.set_library_scroll_y(0.0);
                library::query_current(&c, 0, false);
            }
        });
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_change_library_played_filter(move |f| {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_played_filter(f);
                library::query_current(&c, 0, false);
            }
        });
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_change_library_rating_min(move |r| {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_rating_min(r);
                library::query_current(&c, 0, false);
            }
        });
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_change_library_genre(move |g| {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_active_genre(g);
                library::query_current(&c, 0, false);
            }
        });
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_change_library_year(move |y| {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_active_year(y);
                library::query_current(&c, 0, false);
            }
        });
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_change_library_tag(move |t| {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_active_tag(t);
                library::query_current(&c, 0, false);
            }
        });
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_reset_library_filters(move || {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_library_played_filter("all".into());
                ui.set_library_rating_min(0);
                ui.set_library_active_genre("".into());
                ui.set_library_active_year("".into());
                ui.set_library_active_tag("".into());
                library::query_current(&c, 0, false);
            }
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_load_more_library(move || library::load_more(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_local_folder(move || library::pick_local_folder(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_local_dir(move |d| library::open_local_dir(&c, d.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_local_dir_up(move || library::local_dir_up(&c));
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(player_ctrl);
        main_ui.on_play_local_file(move |p| pc.play_local_file(&c, p.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_reset_local_progress(move |p| library::reset_local_progress(&c, p.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_search_in_library(move |id, name| {
            search::open_library_search(&c, id.into(), name.into());
        });
    }

    // 探索榜单 / 收藏 / 日历 / 跨服聚合 4 个独立页面回调
    {
        let c = ctx.clone();
        main_ui.on_change_favorites_sort(move |s| favorites::change_favorites_sort(&c, s.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_select_ranking_cat(move |cid, force| {
            favorites::select_ranking_category(&c, cid.into(), force);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_select_calendar_day(move |d| favorites::select_calendar_day(&c, d));
    }
    {
        let c = ctx.clone();
        main_ui.on_toggle_calendar_only_in_library(move |v| {
            favorites::toggle_calendar_only_in_library(&c, v);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_toggle_calendar_only_mine(move |v| favorites::toggle_calendar_only_mine(&c, v));
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_open_calendar_item(move |iid, title| {
            if !iid.is_empty() {
                detail::open(&c, iid.into(), "calendar");
            } else {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_search_query(title.clone());
                }
                c.navigate("search");
                search::run(&c, title.into(), "all".into());
            }
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_agg_resume_item(move |sid, iid| {
            favorites::open_aggregate_resume_item(&c, sid.into(), iid.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_discover(move || favorites::load_rankings(&c, true));
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_favorites(move || favorites::load_favorites(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_calendar(move || favorites::refresh_calendar(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_aggregate(move || favorites::load_aggregate(&c));
    }

    // 下载管理
    {
        let c = ctx.clone();
        main_ui.on_refresh_downloads(move || downloads::refresh(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_download_threads(move |n| downloads::set_threads(&c, n));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_download_group(move |k| downloads::open_group(&c, k.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_close_download_group(move || downloads::close_group(&c));
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(player_ctrl);
        main_ui.on_play_downloaded(move |id| pc.play_downloaded(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_pause_download(move |id| downloads::pause(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_resume_download(move |id| downloads::resume(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_remove_download(move |id| downloads::remove(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_completed_downloads(move || downloads::clear_completed(&c));
    }

    // 插件中心
    {
        let c = ctx.clone();
        main_ui.on_refresh_plugins(move || plugins::refresh(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_load_plugin_market(move |f| plugins::load_market(&c, f));
    }
    {
        let c = ctx.clone();
        main_ui.on_install_plugin_file(move || plugins::install_local_file(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_install_plugin_repo(move |r, id| {
            plugins::install_from_repo(&c, r.into(), id.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_toggle_plugin(move |id, en| plugins::set_enabled(&c, id.into(), en));
    }
    {
        let c = ctx.clone();
        main_ui.on_toggle_plugins_disable_all(move |d| plugins::toggle_disable_all(&c, d));
    }
    {
        let c = ctx.clone();
        main_ui.on_uninstall_plugin(move |id| plugins::uninstall(&c, id.into(), false));
    }
    {
        let c = ctx.clone();
        main_ui.on_rollback_plugin(move |id| plugins::rollback(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_update_all_plugins(move || plugins::update_all(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_plugin_settings(move |id| plugins::open_plugin_settings(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_save_plugin_setting_text(move |id, k, v| {
            plugins::save_plugin_setting_text(&c, id.into(), k.into(), v.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_plugin_setting_bool(move |id, k, v| {
            plugins::save_plugin_setting_bool(&c, id.into(), k.into(), v);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_add_plugin_repo(move |u| plugins::add_repo(&c, u.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_remove_plugin_repo(move |u| plugins::remove_repo(&c, u.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_plugin_github_prefix(move |p| plugins::set_github_prefix(&c, p.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_plugin_auto_update(move |on| plugins::set_auto_update(&c, on));
    }
    {
        let c = ctx.clone();
        main_ui.on_dev_load_plugin_dir(move || plugins::dev_load_dir(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_dev_unload_plugin(move |id| plugins::dev_unload(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_plugin_surface(move |id| plugins::open_surface(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_trigger_plugin_action(move |act| plugins::trigger_action(&c, act.into()));
    }
}
