use std::sync::Arc;

use slint::ComponentHandle;

use crate::MainWindow;
use crate::pages::{AppCtx, localmedia, player::PlayerController, poster_wall};

pub(super) fn bind(main_ui: &MainWindow, ctx: &AppCtx, player_ctrl: &Arc<PlayerController>) {
    // 本地刮削、网盘登录、多空间切换、未识别与 TMDB 重识别
    {
        let c = ctx.clone();
        main_ui.on_pick_local_source_folder(move || localmedia::pick_local_source_folder(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_pick_local_add_subroot(move |p| {
            localmedia::pick_local_add_subroot(&c, p.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_remove_local_add_subroot(move |id| {
            localmedia::remove_local_add_subroot(&c, id.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_add_local_source(move |p, n, sc| {
            localmedia::add_local_source(&c, p.into(), n.into(), sc);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_scrape_config(move |sid, sn| {
            localmedia::open_source_scrape_modal(&c, sid.into(), sn.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_active_scrape_config(move || {
            localmedia::open_active_scrape_modal(&c);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_scrape_config(move |sid, en, dv| {
            localmedia::save_source_scrape_config(&c, sid.into(), en, dv.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_scrape_picker_enter(move |id, name| {
            localmedia::scrape_picker_enter(&c, id.into(), name.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_scrape_picker_up(move || localmedia::scrape_picker_up(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_scrape_picker_select_current(move || {
            localmedia::scrape_picker_select_current(&c);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_scrape_picker_add_root(move |id, name| {
            localmedia::scrape_picker_add_root(&c, id.into(), name.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_scrape_picker_remove_root(move |id| {
            localmedia::scrape_picker_remove_root(&c, id.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_start_cloud_qr(move |k, cli| {
            localmedia::start_cloud_qr(&c, k.into(), cli.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_cancel_cloud_qr(move || localmedia::cancel_cloud_qr(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_login_cloud_password(move |k, bu, u, p| {
            localmedia::login_cloud_password(&c, k.into(), bu.into(), u.into(), p.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_send_cloud_sms(move |k, ph| {
            localmedia::send_cloud_sms(&c, k.into(), ph.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_login_cloud_sms(move |k, sid, ph, code| {
            localmedia::login_cloud_sms(&c, k.into(), sid.into(), ph.into(), code.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_login_cloud_cookie(move |k, ck, n| {
            localmedia::login_cloud_cookie(&c, k.into(), ck.into(), n.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_cloud_web_login(move |k| localmedia::open_cloud_web_login(&c, k.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_paste_cloud_cookie(move || localmedia::paste_clipboard_to_cookie(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_login_cloud_token(move |k, rt, ap, n| {
            localmedia::login_cloud_token(&c, k.into(), rt.into(), ap.into(), n.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_cloud_spaces(move |sid, sn| {
            localmedia::open_spaces_modal(&c, sid.into(), sn.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_set_cloud_space(move |sid, sp| {
            localmedia::set_cloud_space(&c, sid.into(), sp.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_set_library_view_mode(move |m| localmedia::set_library_view_mode(&c, m.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_start_localmedia_scan(move || localmedia::start_scan(&c, false));
    }
    {
        let c = ctx.clone();
        main_ui.on_cancel_localmedia_scan(move || localmedia::cancel_scan(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_unmatched_panel(move || localmedia::open_unmatched_panel(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_source_dir(move |id, n| {
            localmedia::load_source_dir(&c, id.into(), n.into(), false);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_source_dir_up(move || localmedia::source_dir_up(&c));
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(player_ctrl);
        main_ui.on_play_source_entry(move |id, n| {
            pc.play_source_entry(&c, id.into(), n.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_rematch_for_unmatched(move |fid, fname| {
            localmedia::open_rematch_modal(&c, String::new(), fid.into(), fname.into());
        });
    }
    {
        let c = ctx.clone();
        let ui_w = main_ui.as_weak();
        main_ui.on_open_rematch_for_detail(move || {
            if let Some(ui) = ui_w.upgrade() {
                let id = ui.get_detail_item_id().to_string();
                let title = ui.get_detail_title().to_string();
                if !id.is_empty() {
                    localmedia::open_rematch_modal(&c, id, String::new(), title);
                }
            }
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_search_tmdb_match(move |q, mt, y| {
            localmedia::search_tmdb_match(&c, q.into(), mt.into(), y.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_apply_tmdb_match(move |tid, mt, s, ep| {
            localmedia::apply_tmdb_match(&c, tid, mt.into(), s.into(), ep.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_scraper_settings(move |th, am, mo, ru| {
            localmedia::save_scraper_settings(&c, th, am.into(), mo.into(), ru.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_scraper_rules(move || localmedia::refresh_scraper_rules(&c));
    }

    // 本地/网盘海报墙多维筛选与 AI 识别回调
    {
        let c = ctx.clone();
        main_ui.on_pw_set_filter_type(move |t| poster_wall::set_filter_type(&c, t.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_pw_set_filter_year(move |y| poster_wall::set_filter_year(&c, y.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_pw_set_filter_genre(move |g| poster_wall::set_filter_genre(&c, g.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_pw_set_sort(move |s| poster_wall::set_sort(&c, s.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_pw_reset_filters(move || poster_wall::reset_filters(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_pw_refresh_source_dir(move || localmedia::refresh_current_source_dir(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_ai_recognize_unmatched(move || localmedia::ai_recognize_unmatched(&c));
    }
}
