use std::sync::Arc;

use crate::MainWindow;
use crate::pages::{AppCtx, player::PlayerController, servers, uhd};

pub(super) fn bind(main_ui: &MainWindow, ctx: &AppCtx, player_ctrl: &Arc<PlayerController>) {
    // 服务器、线路、编辑与批量添加
    {
        let c = ctx.clone();
        main_ui.on_add_server(move |name, url, path, user, pass| {
            servers::add_server(
                &c,
                name.into(),
                url.into(),
                path.into(),
                user.into(),
                pass.into(),
            );
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_add_uhd_server(move |name, url, user, pass| {
            servers::add_uhd_server(&c, name.into(), url.into(), user.into(), pass.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_add_uhd_code(move |name, url, code| {
            servers::add_uhd_code(&c, name.into(), url.into(), code.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_uhd_authorize(move |url| {
            servers::open_uhd_authorize(&c, url.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_detail_start_watch_party(move || {
            uhd::create_watch_party_for_current_detail(&c);
        });
    }
    // ── UHD 专属中心全部回调 ─────────────────────────────────────────
    {
        let c = ctx.clone();
        main_ui.on_uhd_refresh_account(move || uhd::load_account_panel(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_sync_lines(move || uhd::sync_lines(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_sync_danmu(move || uhd::sync_danmu_source(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_copy_text(move |t, l| uhd::copy_text(&c, t.into(), l.as_str()));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_open_portal(move |p| uhd::open_portal(&c, p.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_load_library_prefs(move || uhd::load_library_prefs(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_switch_library_mode(move |m| uhd::switch_library_mode(&c, m.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_toggle_library_item(move |i| uhd::toggle_library_item(&c, i));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_enable_all_library(move || uhd::enable_all_library_items(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_move_library_item(move |f, t| uhd::move_library_item(&c, f, t));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_save_library_prefs(move || uhd::save_library_prefs(&c, false));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_reset_library_prefs(move || uhd::save_library_prefs(&c, true));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_load_speed_panel(move || uhd::load_speed_panel(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_run_speed_test(move |id, nm, sz| {
            uhd::run_speed_test(&c, id.into(), nm.into(), sz);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_select_speed_line(move |id| uhd::select_speed_line(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_wp_join(move |code| uhd::wp_join(&c, code.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_wp_toggle_lock(move |v| uhd::wp_toggle_lock(&c, v));
    }
    {
        let c = ctx.clone();
        let ctrl = player_ctrl.clone();
        main_ui.on_uhd_wp_play_sync(move || uhd::wp_play_sync(&c, &ctrl));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_wp_leave(move || uhd::wp_leave(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_wp_close(move || uhd::wp_close(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_wp_kick(move |u| uhd::wp_kick(&c, u.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_wp_transfer_host(move |u| uhd::wp_transfer_host(&c, u.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_uhd_wp_refresh(move || uhd::refresh_watch_party(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_test_connection(move |url, path, user, pass| {
            servers::test_connection(&c, url.into(), path.into(), user.into(), pass.into());
        });
    }
    {
        main_ui.on_compose_server_url(|url, path| {
            servers::compose_server_url(url.as_str(), path.as_str()).into()
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_select_server(move |id| servers::select_server(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_remove_server(move |id| servers::remove_server(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_move_server(move |from, delta| servers::move_server(&c, from, delta));
    }
    {
        let c = ctx.clone();
        main_ui.on_probe_accounts(move || servers::probe_all_accounts(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_save_edit_server(move |sid, n, u, p, rm, tls| {
            servers::save_edit_server(
                &c,
                sid.into(),
                n.into(),
                u.into(),
                p.into(),
                rm.into(),
                tls,
            );
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_pick_server_icon(move |sid| servers::pick_server_icon(&c, sid.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_server_icon(move |sid| servers::clear_server_icon(&c, sid.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_server_lines(move |sid| servers::open_lines_modal(&c, sid.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_probe_server_lines(move |sid| servers::probe_server_lines(&c, sid.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_sync_server_lines(move |sid| servers::sync_server_lines(&c, sid.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_active_server_line(move |sid, idx| {
            servers::set_active_line(&c, sid.into(), idx);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_add_server_line(move |sid, n, u| {
            servers::add_server_line(&c, sid.into(), n.into(), u.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_remove_server_line(move |sid, idx| {
            servers::remove_server_line(&c, sid.into(), idx);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_parse_batch_servers(move |t| servers::parse_batch_text(&c, t.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_commit_batch_servers(move |t, u, p| {
            servers::commit_batch_add(&c, t.into(), u.into(), p.into());
        });
    }
}
