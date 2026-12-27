use serde_json::{Value, json};

use super::arnet::parse_arnet_state;
use super::storage::{format_stripped_secrets, parse_backup_preview};
use super::sync::{
    is_non_lan_http_url, parse_cross_server_resume, parse_restore_report, parse_sync_account,
    parse_watch_history_list, parse_webdav_config, parse_writeback_settings,
    parse_writeback_status,
};
use super::update::{
    format_found_update_status, format_progress_status, parse_check_result, parse_update_progress,
    parse_update_settings,
};
use super::*;

#[test]
fn settings_nav_search_matches_chinese_and_english_keywords() {
    assert!(tab_matches(0, ""));
    assert!(tab_matches(0, "深色"));
    assert!(!tab_matches(0, "mpv.conf"));
    assert!(tab_matches(1, "mpv.conf"));
    assert!(tab_matches(1, "字幕 黑边"));
    assert!(tab_matches(8, "AI 翻译 DeepSeek"));
    assert!(tab_matches(8, "听译 SenseVoice GPU"));
    assert!(tab_matches(2, "Anime4K"));
    assert!(tab_matches(2, "ARNet"));
    assert!(!tab_matches(2, "ArtCNN"));
    assert!(!tab_matches(2, "CuNNy"));
    assert!(!tab_matches(2, "ACNet"));
    assert!(tab_matches(2, "补帧"));
    assert!(tab_matches(3, "弹幕"));
    assert!(tab_matches(4, "SOCKS5"));
    assert!(tab_matches(4, "优选"));
    assert!(tab_matches(5, "Trakt"));
    assert!(tab_matches(6, "快捷键"));
    assert!(tab_matches(7, "备份"));
}

#[test]
fn shader_subtitles_cover_all_official_anime4k_and_arnet_levels() {
    for id in [
        "off",
        "ak_a",
        "ak_b",
        "ak_c",
        "ak_aa",
        "ak_bb",
        "ak_ca",
        "arnet_b8",
        "arnet_b16",
        "arnet_b32",
        "arnet_b64",
        "arnet_b8_box",
        "arnet_b16_box",
        "arnet_b32_box",
        "arnet_b64_box",
    ] {
        let sub = shader_subtitle_for(id);
        assert!(!sub.is_empty(), "empty subtitle for {id}");
        assert_ne!(sub, "实时神经网络超分", "unexpected fallback subtitle for {id}");
    }
    for removed in ["artcnn_c4f16_ds", "cunny_4x16_ds", "acnet_gan"] {
        assert_eq!(shader_subtitle_for(removed), "实时神经网络超分");
    }
}

#[test]
fn parse_arnet_state_splits_default_and_advanced_and_formats_size() {
    let parsed = parse_arnet_state(&json!({
        "gpu": "NVIDIA GeForce RTX 4060",
        "busy": false,
        "active_level": "arnet_b16",
        "levels": [
            {
                "id": "arnet_b8",
                "name": "ARNet Lite · 轻量超分",
                "subtitle": "",
                "category": "default",
                "bytes": 171068,
                "status": "ready",
                "selected": false,
                "error": ""
            },
            {
                "id": "arnet_b16",
                "name": "ARNet Standard · 均衡超分",
                "subtitle": "19.3K 参数 · 2× 算力 · 主流核显/入门独显",
                "category": "default",
                "bytes": 333285,
                "status": "ready",
                "selected": true,
                "error": ""
            },
            {
                "id": "arnet_b8_box",
                "name": "老番线条修复 · 轻量",
                "subtitle": "",
                "category": "advanced",
                "bytes": 171021,
                "status": "failed",
                "selected": false,
                "error": "network timeout"
            }
        ]
    }));
    assert_eq!(parsed.gpu, "NVIDIA GeForce RTX 4060");
    assert!(!parsed.busy);
    assert_eq!(parsed.active_level, "arnet_b16");
    assert_eq!(parsed.active_label, "ARNet Standard · 均衡超分");
    assert_eq!(parsed.default_levels.len(), 2);
    assert_eq!(parsed.advanced_levels.len(), 1);
    assert_eq!(
        parsed.default_levels[0].subtitle,
        shader_subtitle_for("arnet_b8")
    );
    assert!(!parsed.default_levels[0].size_text.is_empty());
    assert_eq!(parsed.advanced_levels[0].status, "failed");
    assert_eq!(parsed.advanced_levels[0].error, "network timeout");
}

#[test]
fn update_settings_defaults_auto_check_to_false() {
    let parsed = parse_update_settings(&Value::Null, "2.0.0-dev");
    assert!(!parsed.auto_check);
    assert_eq!(parsed.channel, "stable");
    assert_eq!(parsed.current_version, "2.0.0-dev");
    assert!(parsed.can_self_update);

    let full = parse_update_settings(
        &json!({
            "channel": "prerelease",
            "auto_check": true,
            "proxy": "https://gh-proxy.com",
            "proxies": ["https://gh-proxy.com", "https://ghproxy.net"],
            "current_version": "2.0.0-build91",
            "can_self_update": false,
            "ignored_version": "v2.0.0-build92-pre",
            "last_update_error": "robocopy exit 16",
        }),
        "2.0.0",
    );
    assert!(full.auto_check);
    assert_eq!(full.channel, "prerelease");
    assert_eq!(full.proxies.len(), 2);
    assert_eq!(full.current_version, "2.0.0-build91");
    assert!(!full.can_self_update);
    assert_eq!(full.ignored_version, "v2.0.0-build92-pre");
    assert_eq!(full.last_update_error, "robocopy exit 16");
}

#[test]
fn parse_check_result_matches_core_json_contract() {
    let payload = json!({
        "has_update": true,
        "current": "2.0.0-build91",
        "can_self_update": true,
        "ignored": false,
        "last_update_error": "",
        "proxy_used": "https://gh-proxy.com",
        "update": {
            "tag": "v2.0.0-build95",
            "version": "2.0.0-build95",
            "name": "LinPlayer 2.0.0-build95",
            "notes": "• 修复更新契约\n• 增加进度条",
            "html_url": "https://github.com/zzzwannasleep/LinPlayer/releases/tag/v2.0.0-build95",
            "asset_name": "LinPlayer-Windows-Native-v2.0.0-build95.zip",
            "asset_size": 44040192,
            "asset_url": "https://github.com/.../LinPlayer-Windows-Native-v2.0.0-build95.zip",
            "published_at": "2026-12-19T00:00:00Z",
            "prerelease": false
        }
    });
    let res = parse_check_result(&payload, "2.0.0");
    assert!(res.has_update);
    assert_eq!(res.current, "2.0.0-build91");
    assert!(res.can_self_update);
    assert!(!res.ignored);
    assert_eq!(res.proxy_used, "https://gh-proxy.com");
    let info = res.info.expect("update info should be parsed");
    assert_eq!(info.tag, "v2.0.0-build95");
    assert_eq!(info.version, "2.0.0-build95");
    assert_eq!(info.asset_size, 44_040_192);
    assert_eq!(info.published_at, "2026-12-19T00:00:00Z");
    assert!(!info.prerelease);
    assert!(format_found_update_status(&info, &res.proxy_used).contains("gh-proxy.com"));

    let none = parse_check_result(&json!({ "has_update": false, "update": null }), "2.0.0");
    assert!(!none.has_update);
    assert!(none.info.is_none());
}

#[test]
fn parse_update_progress_handles_all_phases() {
    let dl = parse_update_progress(&json!({
        "phase": "downloading",
        "downloaded": 10_485_760,
        "total": 20_971_520,
        "percent": 50,
        "error": "",
        "error_code": "",
        "proxy_used": "https://ghproxy.net"
    }));
    assert_eq!(dl.phase, "downloading");
    assert_eq!(dl.percent, 50);
    let msg = format_progress_status(&dl);
    assert!(msg.contains("10.0 MB"));
    assert!(msg.contains("20.0 MB"));
    assert!(msg.contains("50%"));
    assert!(msg.contains("ghproxy.net"));

    let unknown = parse_update_progress(&json!({
        "phase": "downloading",
        "downloaded": 5_242_880,
        "total": 0,
        "percent": -1
    }));
    assert_eq!(unknown.percent, -1);
    assert!(format_progress_status(&unknown).contains("5.0 MB"));

    let ver = parse_update_progress(&json!({ "phase": "verifying" }));
    assert!(format_progress_status(&ver).contains("SHA-256"));

    let stg = parse_update_progress(&json!({ "phase": "staging" }));
    assert!(format_progress_status(&stg).contains("解压"));

    let fail = parse_update_progress(&json!({
        "phase": "failed",
        "error": "",
        "error_code": "checksum_mismatch"
    }));
    assert!(format_progress_status(&fail).contains("校验失败"));
}

#[test]
fn sync_defaults_align_with_spec() {
    assert!(!parse_cross_server_resume(&Value::Null));
    assert!(!parse_cross_server_resume(&json!({})));
    assert!(parse_cross_server_resume(&json!({ "enabled": true })));

    let (en, range, prog) = parse_writeback_settings(&Value::Null);
    assert!(!en);
    assert_eq!(range, "all");
    assert!(prog);

    let (en2, range2, prog2) = parse_writeback_settings(&json!({
        "enabled": true,
        "range": "latest",
        "include_progress": false
    }));
    assert!(en2);
    assert_eq!(range2, "latest");
    assert!(!prog2);

    assert!(tab_matches(5, "WebDAV"));
    assert!(tab_matches(5, "云同步"));
}

#[test]
fn watch_history_list_matches_core_contract() {
    let payload = json!([
        {
            "record_id": "https://emby.example:u1:episode:series:tmdb:123:s01:e02",
            "scope_key": "https://emby.example:u1",
            "server_name": "主力 Emby",
            "media_kind": "episode",
            "title": "第 2 集",
            "series_title": "某剧",
            "season_number": 1,
            "episode_number": 2,
            "last_emby_item_id": "456",
            "last_position_ticks": 12_000_000_000_i64,
            "run_time_ticks": 24_000_000_000_i64,
            "played": false,
            "last_played_at": 1_760_000_000_000_i64
        },
        {
            "record_id": "https://old.example:u2:movie:movie:tmdb:99",
            "scope_key": "https://old.example:u2",
            "server_name": "",
            "removed": true,
            "media_kind": "movie",
            "title": "沙丘",
            "last_emby_item_id": "789",
            "last_position_ticks": 0,
            "run_time_ticks": 90_000_000_000_i64,
            "played": true,
            "last_played_at": 1_760_000_100_000_i64
        }
    ]);
    let rows = parse_watch_history_list(&payload);
    assert_eq!(rows.len(), 2);
    assert_eq!(
        rows[0].id.as_str(),
        "https://emby.example:u1:episode:series:tmdb:123:s01:e02"
    );
    assert_eq!(rows[0].item_id.as_str(), "456");
    assert_eq!(rows[0].title.as_str(), "某剧 · 第 2 集");
    assert_eq!(rows[0].subtitle.as_str(), "剧集 S01E02");
    assert_eq!(rows[0].server_name.as_str(), "主力 Emby");
    assert_eq!(rows[0].progress_text.as_str(), "50%");
    assert!(!rows[0].watched_at.is_empty());

    assert_eq!(rows[1].server_name.as_str(), "已移除服务器");
    assert_eq!(rows[1].subtitle.as_str(), "电影");
    assert_eq!(rows[1].progress_text.as_str(), "已看完");
}

#[test]
fn restore_report_matches_core_contract() {
    let payload = json!({
        "scanned": 15,
        "total_records": 82,
        "offset": 0,
        "next_offset": 15,
        "truncated": true,
        "auto_restored": 4,
        "updated_records": 7,
        "errors": ["搜索「某剧」失败: timeout"],
        "prompt_candidates": [
            {
                "record": {
                    "record_id": "r1",
                    "title": "第 3 集",
                    "series_title": "某剧",
                    "last_position_ticks": 6_000_000_000_i64,
                    "run_time_ticks": 24_000_000_000_i64,
                    "played": false
                },
                "matched_item": {
                    "id": "m1",
                    "name": "第 3 集",
                    "series_name": "某剧（重制版）"
                },
                "confidence": "possible",
                "reason": "剧名 + 季集号匹配"
            }
        ]
    });
    let r = parse_restore_report(&payload);
    assert_eq!(r.scanned, 15);
    assert_eq!(r.total_records, 82);
    assert_eq!(r.next_offset, 15);
    assert!(r.truncated);
    assert_eq!(r.auto_restored, 4);
    assert_eq!(r.updated_records, 7);
    assert_eq!(r.errors.len(), 1);
    assert_eq!(r.prompt_candidates.len(), 1);
    let c = &r.prompt_candidates[0];
    assert_eq!(c.source_title, "某剧 · 第 3 集");
    assert_eq!(c.matched_title, "某剧（重制版） · 第 3 集");
    assert_eq!(c.confidence_label, "可能匹配");
    assert_eq!(c.progress_text, "25%");
}

#[test]
fn writeback_status_and_sync_account_parse_correctly() {
    let wb = parse_writeback_status(&json!({
        "enabled": true,
        "pending": 1,
        "running": 0,
        "succeeded_recent": 3,
        "failed_recent": 1,
        "last_error": "HTTP 404",
        "items": [{
            "task_id": "wb-1",
            "title": "沙丘",
            "target_server": "https://b.example",
            "state": "failed",
            "played": true,
            "position_ticks": 0,
            "attempts": 5,
            "last_error": "目标条目不存在(HTTP 404)"
        }]
    }));
    assert!(wb.enabled);
    assert_eq!(wb.pending, 1);
    assert_eq!(wb.failed_recent, 1);
    assert_eq!(wb.items[0].state_label, "失败");
    assert_eq!(wb.items[0].progress_text, "已看完");

    // connected 布尔为 true 时即使 username 为空也必须视为已连接
    let (conn, name, reauth) = parse_sync_account(&json!({
        "service": "trakt",
        "connected": true,
        "username": "",
        "user_id": "12345",
        "needs_reauth": true
    }));
    assert!(conn);
    assert_eq!(name, "12345");
    assert!(reauth);

    let (conn2, _, _) = parse_sync_account(&json!({
        "service": "bangumi",
        "connected": false,
        "username": "stale_name"
    }));
    assert!(!conn2);
}

#[test]
fn backup_preview_and_webdav_config_parse_correctly() {
    let p = parse_backup_preview(&json!({
        "from": "windows-slint",
        "export_time": 1_760_000_000,
        "accounts": 2,
        "has_accounts": true,
        "account_names": ["主力服", "备用服"],
        "has_prefs": true,
        "has_danmaku": false,
        "has_proxy": true,
        "has_sync_accounts": false,
        "has_companion": true,
        "has_theme": true,
        "warnings": ["检测到 1 条损坏条目"]
    }));
    assert_eq!(p.accounts, 2);
    assert_eq!(p.account_names, vec!["主力服", "备用服"]);
    assert!(p.has_prefs && !p.has_danmaku && p.has_proxy && p.has_companion);
    assert_eq!(p.warnings.len(), 1);
    assert_eq!(
        format_stripped_secrets(&["trakt_token".into(), "uhd_danmaku_token".into()]),
        "Trakt 令牌、UHD 弹幕源 Token"
    );

    let wd = parse_webdav_config(&json!({
        "enabled": true,
        "endpoint": "https://dav.example.com/lp/",
        "username": "alice",
        "has_password": true,
        "has_passphrase": true,
        "state": "needs_initial_choice",
        "etag_supported": false,
        "summary": { "accounts": 3, "history_count": 42, "devices": 2 }
    }));
    assert!(!wd.scope_accounts);
    assert!(!wd.scope_credentials);
    assert!(wd.scope_prefs && wd.scope_history && wd.scope_favorites && wd.scope_hidden_resume);
    assert!(!wd.etag_supported);
    assert!(wd.initial_summary.contains("账号 3 个"));
    assert!(wd.initial_summary.contains("历史 42 条"));

    assert!(is_non_lan_http_url("http://dav.example.com/"));
    assert!(!is_non_lan_http_url("http://192.168.1.10:5005/"));
    assert!(!is_non_lan_http_url("http://localhost:8080/"));
    assert!(!is_non_lan_http_url("https://dav.example.com/"));
}
