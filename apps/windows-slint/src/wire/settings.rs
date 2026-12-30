use crate::MainWindow;
use crate::pages::{AppCtx, settings};

pub(super) fn bind(main_ui: &MainWindow, ctx: &AppCtx, app_version: &'static str) {
    // 主题 & 设置页全量回调
    {
        main_ui.on_settings_tab_matches(move |tab_id, q| settings::tab_matches(tab_id, q.as_str()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_dark_theme(move |dark| settings::set_dark_theme(&c, dark));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_detail_blur(move |v| settings::set_detail_blur(&c, v));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_theme_font(move |f| settings::set_theme_font(&c, f.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_theme_accent(move |h| settings::set_theme_accent(&c, h.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_theme_bg(move |h| settings::set_theme_bg(&c, h.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_theme_surface(move |h| settings::set_theme_surface(&c, h.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_theme_detail_scrim(move |v| settings::set_theme_detail_scrim(&c, v));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_theme_radius_scale(move |v| settings::set_theme_radius_scale(&c, v));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_theme_surface_alpha(move |v| settings::set_theme_surface_alpha(&c, v));
    }
    {
        let c = ctx.clone();
        main_ui.on_reset_theme_custom(move || settings::reset_theme_custom(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_calendar_notify(move |v| settings::set_calendar_notify(&c, v));
    }
    {
        let c = ctx.clone();
        main_ui.on_toggle_home_collections(move |s, v| {
            settings::toggle_home_server_collections(&c, s.into(), v);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_toggle_danmaku_pref(move |v| settings::set_danmaku_enabled(&c, v));
    }
    {
        let c = ctx.clone();
        main_ui.on_update_danmaku_num(move |k, v| settings::update_danmaku_num(&c, k.into(), v));
    }
    {
        let c = ctx.clone();
        main_ui.on_update_danmaku_int(move |k, v| settings::update_danmaku_int(&c, k.into(), v));
    }
    {
        let c = ctx.clone();
        main_ui.on_update_danmaku_bool(move |k, v| settings::update_danmaku_bool(&c, k.into(), v));
    }
    {
        let c = ctx.clone();
        main_ui.on_add_danmaku_source(move |n, u| settings::add_danmaku_source(&c, n.into(), u.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_remove_danmaku_source(move |id| settings::remove_danmaku_source(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_save_danmaku_blockwords(move |w| settings::save_danmaku_blockwords(&c, w.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_import_danmaku_blocklist(move || settings::import_danmaku_blocklist(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_select_shader_pref(move |p| settings::set_shader_level(&c, p.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_prepare_arnet(move |lv| settings::prepare_arnet(&c, lv.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_remove_arnet(move |lv| settings::remove_arnet(&c, lv.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_arnet(move || settings::refresh_arnet(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_select_hwdec_pref(move |m| settings::set_hwdec(&c, m.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_select_default_speed_pref(move |s| settings::set_default_speed(&c, s.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_watched_threshold(move |v| settings::set_watched_threshold(&c, v));
    }
    {
        let c = ctx.clone();
        main_ui.on_update_playback_bool(move |k, v| settings::update_playback_bool(&c, k.into(), v));
    }
    {
        let c = ctx.clone();
        main_ui.on_save_lang_prefs(move |en, al, sl| {
            settings::save_lang_prefs(&c, en, al.into(), sl.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_update_sub_style(move |sc, pos, bdr, bld, sbw, bg| {
            settings::update_sub_style(&c, sc, pos, bdr, bld, sbw, bg);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_select_ai_provider(move |p| {
            settings::select_ai_provider(&c, p.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_ai_translate(move |p, u, k, m, tl, sp, lo, fs, bm, conc, g| {
            settings::save_ai_translate(
                &c,
                p.into(),
                u.into(),
                k.into(),
                m.into(),
                tl.into(),
                sp,
                lo.into(),
                fs,
                bm.into(),
                conc,
                g.into(),
            );
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_ai_custom_style(move |of, tf, os, ts, gap, oc, oo, tc, to| {
            settings::save_ai_custom_style(
                &c,
                of.into(),
                tf.into(),
                os,
                ts,
                gap,
                oc.into(),
                oo.into(),
                tc.into(),
                to.into(),
            );
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_preview_ai_custom_colors(move |oc, oo, tc, to| {
            settings::preview_ai_custom_colors(&c, oc.into(), oo.into(), tc.into(), to.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_test_ai_translate(move |p, u, k, m| {
            settings::test_ai_translate(&c, p.into(), u.into(), k.into(), m.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_asr_prefs(move |en, m, b, l, at, mb| {
            settings::save_asr_prefs(&c, en, m.into(), b.into(), l.into(), at, mb.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_download_asr_engine(move |mode| {
            settings::download_asr_engine(&c, mode.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_download_asr_model(move |m, mb| {
            settings::download_asr_model(&c, m.into(), mb.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_delete_asr_model(move |m| {
            settings::delete_asr_model(&c, m.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_purge_legacy_asr_models(move || {
            settings::purge_legacy_asr_models(&c);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_asr(move || {
            settings::refresh_asr(&c);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_track_regexes(move |v, a, s| {
            settings::save_track_regexes(&c, v.into(), a.into(), s.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_pick_screenshot_dir(move || settings::pick_screenshot_dir(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_pick_external_player(move || settings::pick_external_player(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_external_player(move |p| settings::set_external_player(&c, p.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_set_external_player_default(move |v| settings::set_external_player_default(&c, v));
    }
    {
        let c = ctx.clone();
        main_ui.on_save_mpv_conf(move |t| settings::save_mpv_conf(&c, t.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_toggle_online_sub_source(move |src, en| {
            settings::toggle_online_sub_source(&c, src.into(), en);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_set_online_sub_auto_suggest(move |en| {
            settings::set_online_sub_auto_suggest(&c, en);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_begin_online_sub_verify(move |src| {
            settings::begin_online_sub_verify(&c, src.into(), false);
        });
    }
    {
        main_ui.on_open_external_url(move |u| {
            settings::open_external_url(u.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_online_sub_config(move |at, ok, ou, op, zm, sm| {
            settings::save_online_sub_config(
                &c,
                at.into(),
                ok.into(),
                ou.into(),
                op.into(),
                zm.into(),
                sm.into(),
            );
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_settings_sub_challenge_submit(move |cid, code| {
            settings::submit_online_sub_challenge(&c, cid.into(), code.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_settings_sub_challenge_refresh(move |src| {
            settings::begin_online_sub_verify(&c, src.into(), true);
        });
    }
    {
        main_ui.on_settings_sub_challenge_open_fallback(move |u| {
            settings::open_external_url(u.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_settings_sub_challenge_close(move || {
            settings::close_online_sub_challenge(&c);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_toggle_cross_server_resume_pref(move |v| {
            settings::set_cross_server_resume(&c, v);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_select_interp_level(move |id| settings::select_interp_level(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_install_interp(move |pack| settings::install_interp(&c, pack.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_interp(move || settings::refresh_interp(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_update_shortcut(move |id, combo| {
            settings::update_shortcut(&c, id.into(), combo.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_reset_shortcuts(move || settings::reset_shortcuts(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_danmaku_cache(move || settings::clear_danmaku_cache(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_run_cf_test(move |line| settings::run_cf_speed_test(&c, line.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_enable_cf_ip(move |line, ip| settings::enable_cf_ip(&c, line.into(), ip.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_disable_cf_proxy(move |line| settings::disable_cf_proxy(&c, line.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_save_prefetch(move |t, mb| settings::save_prefetch(&c, t, mb));
    }
    {
        let c = ctx.clone();
        main_ui.on_toggle_prefetch_line(move |line, en| {
            settings::toggle_prefetch_line(&c, line.into(), en);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_preload(move |en, mb| settings::save_preload(&c, en, mb));
    }
    {
        let c = ctx.clone();
        main_ui.on_save_proxy(move |t, h, p, u, pw| {
            settings::save_proxy(&c, t.into(), h.into(), p.into(), u.into(), pw.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_save_writeback(move |en, r, p| settings::save_writeback(&c, en, r.into(), p));
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_writeback_status(move || settings::refresh_writeback_status(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_retry_writeback(move |id| settings::retry_writeback(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_finished_writeback(move || settings::clear_finished_writeback(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_start_trakt_auth(move || settings::start_trakt_auth(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_cancel_trakt_auth(move || settings::cancel_trakt_auth(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_logout_trakt(move || settings::logout_trakt(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_start_ducklog_auth(move || settings::start_ducklog_auth(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_cancel_ducklog_auth(move || settings::cancel_ducklog_auth(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_copy_ducklog_code(move || settings::copy_ducklog_code(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_ducklog_auth_url(move || settings::open_ducklog_auth_url(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_logout_ducklog(move || settings::logout_ducklog(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_migrate_trakt_to_ducklog(move |h, w, f| {
            settings::migrate_trakt_to_ducklog(&c, h, w, f)
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_login_bangumi_token(move |t| settings::login_bangumi_token(&c, t.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_logout_bangumi(move || settings::logout_bangumi(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_delete_watch_history(move |id| settings::delete_watch_history(&c, id.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_watch_history(move || settings::clear_watch_history(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_scan_restore_history(move || settings::scan_restore_watch_history(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_scan_restore_next(move |off| settings::scan_restore_watch_history_page(&c, off));
    }
    {
        let c = ctx.clone();
        main_ui.on_restore_candidate(move |idx| settings::restore_candidate(&c, idx));
    }
    {
        let c = ctx.clone();
        main_ui.on_dismiss_restore_report(move || settings::dismiss_restore_report(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_webdav_save_config(move |ep, u, pw, pp, sa, sp, sh, sf, shr, sc| {
            settings::webdav_save_config(
                &c,
                ep.into(),
                u.into(),
                pw.into(),
                pp.into(),
                sa,
                sp,
                sh,
                sf,
                shr,
                sc,
            );
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_webdav_test_connection(move |ep, u, pw| {
            settings::webdav_test_connection(&c, ep.into(), u.into(), pw.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_webdav_sync_now(move || settings::webdav_sync_now(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_webdav_disable(move || settings::webdav_disable(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_webdav_resolve_initial(move |m| settings::webdav_resolve_initial(&c, m.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_webdav_dismiss_initial(move || settings::webdav_dismiss_initial(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_unblock_item(move |id, n| settings::unblock_item(&c, id.into(), n.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_system_cache(move || settings::clear_system_cache(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_data_dir(move || settings::open_data_dir(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_fix_desktop_shortcut(move || settings::fix_desktop_shortcut(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_save_update_settings(move |ch, auto, px| {
            settings::save_update_settings(&c, ch.into(), auto, px.into());
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_check_update(move || settings::check_update(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_download_install_update(move || settings::download_and_install_update(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_cancel_update_download(move || settings::cancel_update_download(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_ignore_update_version(move || settings::ignore_update_version(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_restore_ignored_version(move || settings::restore_ignored_version(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_clear_last_update_error(move || settings::clear_last_update_error(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_update_release_page(move || settings::open_update_release_page(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_export_backup(move || settings::export_backup_file(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_export_backup_opts(move |a, s| settings::export_backup_file_opts(&c, a, s));
    }
    {
        let c = ctx.clone();
        main_ui.on_import_backup(move || settings::import_backup_file(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_confirm_backup_import(move |a, p, d, px, sy, co, th| {
            settings::confirm_backup_import(&c, a, p, d, px, sy, co, th);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_cancel_backup_import(move || settings::cancel_backup_import(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_export_qr_payload(move || settings::export_qr_payload(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_import_qr_payload(move |p| settings::import_qr_payload(&c, p.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_copy_diagnostics(move || settings::copy_diagnostics(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_send_feedback(move |t| settings::send_feedback(&c, t.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_diagnostics(move || settings::load(&c, app_version));
    }
}
