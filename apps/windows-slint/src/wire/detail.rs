use std::sync::Arc;

use slint::ComponentHandle;

use crate::pages::{AppCtx, detail, player::PlayerController, search};
use crate::{MainWindow, win_chrome};

pub(super) fn bind(main_ui: &MainWindow, ctx: &AppCtx, player_ctrl: &Arc<PlayerController>) {
    // 详情 / 播放 / 搜索 / 人物详情
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_open_item(move |id| {
            let id_str = id.to_string();
            // 榜单条目 id 为 "rank:<片名>", 点击直接在本服搜索定位
            if let Some(rank_title) = id_str.strip_prefix("rank:") {
                if let Some(ui) = ui_weak.upgrade() {
                    ui.set_search_query(rank_title.into());
                }
                c.navigate("search");
                search::run(&c, rank_title.to_string(), "all".into());
                return;
            }
            let from = ui_weak
                .upgrade()
                .map(|u| u.get_current_route().to_string())
                .unwrap_or_else(|| "home".into());
            // UI_PC.md §7.4: 只有真正点开搜索结果才记入搜索历史
            if from == "search" {
                if let Some(ui) = ui_weak.upgrade() {
                    search::record_history(&c, ui.get_search_query().to_string());
                }
            }
            detail::open(&c, id_str, &from);
        });
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(player_ctrl);
        main_ui.on_play_item(move |id| pc.play_item(&c, id.into()));
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(player_ctrl);
        main_ui.on_play_item_with_mode(move |id, ext| pc.play_item_with_mode(&c, id.into(), ext));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_back(move || detail::go_back(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_select_season(move |id| detail::load_season_episodes(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_select_episode(move |id| detail::select_episode(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_select_version(move |id| detail::select_version(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_select_line(move |id| detail::select_line(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_select_audio(move |id| detail::select_audio(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_select_subtitle(move |id| detail::select_subtitle(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_toggle_favorite(move || detail::toggle_favorite(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_toggle_played(move || detail::toggle_played(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_download(move || detail::enqueue_download(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_open_download_picker(move || detail::open_download_picker(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_dl_toggle_episode(move |id| detail::dl_toggle_episode(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_dl_select_all(move |v| detail::dl_select_all(&c, v));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_dl_confirm_selected(move || detail::dl_confirm_selected(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_dl_download_all(move || detail::dl_download_all(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_block_item(move || detail::block_current(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_refresh_metadata(move || detail::refresh_metadata(&c));
    }
    {
        main_ui.on_detail_open_trailer(move |url| {
            let u = url.to_string();
            if !u.is_empty() {
                win_chrome::open_external(&u);
            }
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_person(move |id, name| search::open_person_works(&c, id.into(), name.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_search(move |q, t| search::run(&c, q.into(), t.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_search_query_edited(move |q| search::suggest(&c, q.into()));
    }
    {
        // UI_PC.md §7.4: 「包括集」一拨就重搜
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_toggle_search_include_episodes(move |v| {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_search_include_episodes(v);
                let q = ui.get_search_query().to_string();
                let ft = ui.get_search_filter_type().to_string();
                if !q.trim().is_empty() {
                    search::run(&c, q, ft);
                }
            }
        });
    }
    {
        // UI_PC.md §7.4: 「聚合」一拨不重搜
        let ui_weak = main_ui.as_weak();
        main_ui.on_toggle_search_aggregate(move |v| {
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_search_aggregate(v);
            }
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_search_scope(move || search::clear_scope(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_search_history(move || search::clear_history(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_person_search(move || search::clear_person_mode(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_agg_item(move |sid, iid| {
            search::open_aggregate_item(&c, sid.into(), iid.into());
        });
    }
}
