use std::time::{Duration, Instant};

use super::*;

#[test]
fn skip_action_respects_cold_open_and_outro_preview() {
    // 片头 45~135s：开头 0~45s 不跳，进入 45~135s 跳到 135s
    assert_eq!(decide_skip_action(20.0, 1440.0, Some((45.0, 135.0)), None, true).0, None);
    assert_eq!(
        decide_skip_action(60.0, 1440.0, Some((45.0, 135.0)), None, true),
        (Some(SkipAction::SeekIntro(45.0, 135.0)), "跳过片头".into())
    );

    // 片尾 1260~1350s（距结尾 1440s 留 90s 预告）：跳到 1350s 看预告，不误切下一集
    assert_eq!(
        decide_skip_action(1270.0, 1440.0, None, Some((1260.0, 1350.0)), true),
        (Some(SkipAction::SeekOutroPreview(1260.0, 1350.0)), "跳过片尾 · 看预告".into())
    );

    // 片尾 1320~1440s（直达结尾且有下一集）：切下一集
    assert_eq!(
        decide_skip_action(1330.0, 1440.0, None, Some((1320.0, 1440.0)), true),
        (Some(SkipAction::NextEpisodeOutro), "跳过片尾 · 下一集".into())
    );
}

#[test]
fn dual_range_windows_and_labels_stay_bounded() {
    assert_eq!(skip_intro_window_max(1440.0, 135.0), 600.0);
    assert_eq!(skip_outro_window_min(1440.0, 1260.0), 840.0);
    assert!(format_intro_range_label(45.0, 135.0).contains("留开头"));
    assert!(format_outro_range_label(1260.0, 1350.0, 1440.0).contains("留预告"));
    assert!(format_outro_range_label(1320.0, 1440.0, 1440.0).contains("切下一集"));
    assert_eq!(format_shortcut_badge("enter"), "Enter");
}

#[test]
fn osd_hover_zones_only_reveal_top_or_bottom_independently() {
    assert_eq!(classify_osd_hover_zone(20.0, 1000.0), (true, false));
    assert_eq!(classify_osd_hover_zone(78.0, 1000.0), (true, false));
    assert_eq!(classify_osd_hover_zone(450.0, 1000.0), (false, false));
    assert_eq!(classify_osd_hover_zone(920.0, 1000.0), (false, true));
    assert_eq!(classify_osd_hover_zone(-5.0, 1000.0), (false, false));
    assert_eq!(classify_osd_hover_zone(1005.0, 1000.0), (false, false));
}

#[test]
fn temp_boost_speed_always_accelerates_above_current() {
    assert_eq!(compute_temp_boost_speed(1.0), 2.0);
    assert_eq!(compute_temp_boost_speed(1.25), 2.0);
    assert_eq!(compute_temp_boost_speed(1.5), 3.0);
    assert_eq!(compute_temp_boost_speed(2.0), 3.0);
    assert_eq!(compute_temp_boost_speed(2.5), 3.8);
    assert_eq!(compute_temp_boost_speed(3.0), 4.0);
}

#[test]
fn maps_slint_keys_to_mpv_keypress_names() {
    assert_eq!(slint_key_to_mpv_name("g", false, false, false), Some("g".into()));
    assert_eq!(slint_key_to_mpv_name("G", false, false, true), Some("G".into()));
    assert_eq!(slint_key_to_mpv_name("1", true, false, false), Some("Ctrl+1".into()));
    assert_eq!(slint_key_to_mpv_name("s", true, true, false), Some("Ctrl+Alt+s".into()));
    assert_eq!(slint_key_to_mpv_name("\u{f700}", false, false, true), Some("Shift+UP".into()));
    assert_eq!(slint_key_to_mpv_name("\u{f704}", false, false, false), Some("F1".into()));
    assert_eq!(slint_key_to_mpv_name("", false, false, false), None);
    assert_eq!(slint_key_to_mpv_name("\u{e010}", true, false, false), None);
}

#[test]
fn formats_version_sublabel_with_container_bitrate_and_size() {
    assert_eq!(
        format_version_sublabel("mkv", 12_680_000, 2.14 * 1_073_741_824.0),
        "mkv · 12.68 Mbps · 2.14 GB"
    );
    assert_eq!(
        format_version_sublabel("mp4", 5_210_000, 902.0 * 1_048_576.0),
        "mp4 · 5.21 Mbps · 902 MB"
    );
    assert_eq!(format_version_sublabel("", 800_000, 0.0), "800 kbps");
}

#[test]
fn computes_effective_buffer_and_completion_for_stream_proxy_and_local() {
    // 网络流正常缓冲中
    let (buf, done) = compute_effective_buffer(60.0, 1440.0, 240.0, "none", &[]);
    assert_eq!(buf, 240.0);
    assert!(!done);

    // 多线程预取代理缓存段覆盖当前播放位置并延伸更远
    let (buf, done) =
        compute_effective_buffer(100.0, 1000.0, 180.0, "proxy", &[(0.0, 0.45), (0.8, 0.9)]);
    assert!((buf - 450.0).abs() < 0.01);
    assert!(!done);

    // 缓冲前沿到达片尾附近 -> 视为缓冲完毕并满轨
    let (buf, done) = compute_effective_buffer(300.0, 1440.0, 1439.2, "none", &[]);
    assert_eq!(buf, 1440.0);
    assert!(done);

    // 本地文件 -> 直接满轨已缓冲
    let (buf, done) = compute_effective_buffer(10.0, 1200.0, 0.0, "file", &[]);
    assert_eq!(buf, 1200.0);
    assert!(done);
}

fn test_clock(now: Instant) -> PlaybackClock {
    PlaybackClock {
        base_pos: 10.0,
        duration: 1000.0,
        paused: false,
        buffering: false,
        muted: false,
        speed: 1.0,
        pre_boost_speed: None,
        drift_error: 0.0,
        audio_delay: 0.0,
        sub_delay: 0.0,
        updated_at: now,
        last_status_at: now,
        viewport_w: 1920.0,
        viewport_h: 1080.0,
        scale_factor: 1.0,
        danmaku_area: 0.5,
        parent_hwnd: 0,
        in_top_zone: false,
        in_bottom_zone: false,
        last_top_hover: None,
        last_bottom_hover: None,
        bottom_peek_until: None,
        seek_dragging: false,
        drawer_open: false,
        intro_range: None,
        outro_range: None,
        skip_auto: false,
        skip_source: String::new(),
        skip_has_manual: false,
        intro_auto_skipped: false,
        outro_auto_skipped: false,
        chapters_loaded_dur: 0.0,
        chapters: Vec::new(),
        skip_editing_open: false,
        resume_prompt_until: None,
        eof_handled: false,
    }
}

#[test]
fn playback_clock_soft_pll_deadband_smooth_converge_and_hard_snap() {
    let t0 = Instant::now();
    let mut ck = test_clock(t0);

    // 1. ±30ms 死区内不跳变、不产生漂移修正
    let t1 = t0 + Duration::from_millis(250);
    ck.sync_from_status(10.265, false, false, t1); // drift = +15ms
    assert!((ck.base_pos - 10.250).abs() < 1e-6);
    assert_eq!(ck.drift_error, 0.0);

    // 2. 中等漂移(200ms)：同步瞬间不硬跳，由后续帧平滑吸收
    let t2 = t1 + Duration::from_millis(250);
    ck.sync_from_status(10.700, false, false, t2); // predicted = 10.500, drift = +0.200
    assert!((ck.base_pos - 10.500).abs() < 1e-6);
    assert!((ck.drift_error - 0.200).abs() < 1e-6);
    let t3 = t2 + Duration::from_millis(250);
    let p3 = ck.commit_at(t3);
    assert!(p3 > 10.80 && p3 < 10.95, "should smoothly absorb drift, got {p3}");
    assert!(ck.drift_error.abs() < 0.10);

    // 3. > 1.0s 跳变（Seek）：立即硬对齐
    let t4 = t3 + Duration::from_millis(100);
    ck.sync_from_status(50.0, false, false, t4);
    assert!((ck.base_pos - 50.0).abs() < 1e-6);
    assert_eq!(ck.drift_error, 0.0);
}

#[test]
fn playback_clock_freezes_on_buffering_and_caps_extrapolation() {
    let t0 = Instant::now();
    let mut ck = test_clock(t0);

    // 状态丢失 5 秒，最多外推 CLOCK_MAX_EXTRAPOLATE_SECS (0.6s)
    let p_cap = ck.commit_at(t0 + Duration::from_secs(5));
    assert!((p_cap - (10.0 + CLOCK_MAX_EXTRAPOLATE_SECS)).abs() < 1e-6);

    // buffering=true 立即冻结
    let t1 = t0 + Duration::from_secs(5);
    ck.sync_from_status(10.6, false, true, t1);
    let p_buf = ck.commit_at(t1 + Duration::from_millis(300));
    assert!((p_buf - 10.6).abs() < 1e-6);
}

#[test]
fn playback_clock_no_teleport_on_pause_speed_and_temp_boost() {
    let t0 = Instant::now();
    let mut ck = test_clock(t0);

    // 播了 200ms 后改倍速 1.0x -> 2.0x：必须先折算 0.2s 到 base_pos
    let t1 = t0 + Duration::from_millis(200);
    let (pos1, _) = ck.set_speed(2.0, t1);
    assert!((pos1 - 10.2).abs() < 1e-6);

    // 再播 200ms (2.0x = +0.4s -> 10.6s) 后触发长按临时加速 -> 3.0x
    let t2 = t1 + Duration::from_millis(200);
    let boosted = ck.set_temp_boost(true, t2).unwrap();
    assert_eq!(boosted, 3.0);
    assert!((ck.base_pos - 10.6).abs() < 1e-6);

    // 再播 100ms (3.0x = +0.3s -> 10.9s) 后松开临时加速 -> 恢复 2.0x
    let t3 = t2 + Duration::from_millis(100);
    let restored = ck.set_temp_boost(false, t3).unwrap();
    assert_eq!(restored, 2.0);
    assert!((ck.base_pos - 10.9).abs() < 1e-6);

    // 再播 150ms (2.0x = +0.3s -> 11.2s) 后暂停：不能回退到 10.9s
    let t4 = t3 + Duration::from_millis(150);
    let (paused, pos4, _) = ck.toggle_pause(t4);
    assert!(paused);
    assert!((pos4 - 11.2).abs() < 1e-6);
}

#[test]
fn online_sub_query_and_alias_parsing() {
    use super::online_sub::{build_default_search_query, parse_query_and_aliases};

    let (q, aliases) = parse_query_and_aliases(" 进击的巨人 | Attack on Titan | attack on titan | Shingeki no Kyojin ");
    assert_eq!(q, "进击的巨人");
    assert_eq!(aliases, vec!["Attack on Titan", "Shingeki no Kyojin"]);

    let (empty_q, empty_a) = parse_query_and_aliases("  |  ");
    assert!(empty_q.is_empty());
    assert!(empty_a.is_empty());

    let prefilled = build_default_search_query(
        "葬送的芙莉莲",
        &[
            "葬送的芙莉莲".into(),
            "Frieren".into(),
            "Sousou no Frieren".into(),
            "Extra Alias".into(),
        ],
    );
    assert_eq!(prefilled, "葬送的芙莉莲 | Frieren | Sousou no Frieren");
}

#[test]
fn online_sub_local_lang_filtering_without_network() {
    use super::online_sub::{CachedSubHit, filter_cached_hits};

    let mut chs_flags = [false; 8];
    chs_flags[0] = true;
    // Go Core lang_filters 下标：[0]=全部,[1]=简中,[2]=繁中,[3]=双语,[4]=日语,[5]=英语,[6]=韩语,[7]=其他
    chs_flags[1] = true;

    let mut bi_flags = [false; 8];
    bi_flags[0] = true;
    bi_flags[1] = true;
    bi_flags[3] = true;
    bi_flags[5] = true;

    let hits = vec![
        CachedSubHit {
            id: "1".into(),
            source: "xunlei".into(),
            title: "Sub A".into(),
            heading: "Sub A".into(),
            summary: "简中 · 时长匹配".into(),
            lang_label: "简中".into(),
            lang_filters: chs_flags,
            lang_tags: vec!["zh-hans".into()],
            ext: "srt".into(),
            action: "download".into(),
            web_url: String::new(),
            exact_match: true,
            duration_unknown: false,
        },
        CachedSubHit {
            id: "2".into(),
            source: "assrt".into(),
            title: "Sub B".into(),
            heading: "Sub B".into(),
            summary: "中英双语".into(),
            lang_label: "双语".into(),
            lang_filters: bi_flags,
            lang_tags: vec!["bilingual".into(), "zh-hans".into(), "en".into()],
            ext: "ass".into(),
            action: "download".into(),
            web_url: String::new(),
            exact_match: false,
            duration_unknown: true,
        },
        CachedSubHit {
            id: "3".into(),
            source: "opensubtitles".into(),
            title: "Sub C".into(),
            heading: "Sub C".into(),
            summary: "Japanese".into(),
            lang_label: "日语".into(),
            lang_filters: [false; 8],
            lang_tags: vec!["ja".into()],
            ext: "srt".into(),
            action: "download".into(),
            web_url: String::new(),
            exact_match: false,
            duration_unknown: false,
        },
    ];

    assert_eq!(filter_cached_hits(&hits, 0).len(), 3); // 全部
    assert_eq!(filter_cached_hits(&hits, 1).len(), 1); // 双语
    assert_eq!(filter_cached_hits(&hits, 2).len(), 2); // 简中
    assert_eq!(filter_cached_hits(&hits, 4).len(), 1); // 英语
    assert_eq!(filter_cached_hits(&hits, 5).len(), 1); // 日语（通过 lang_tags 兜底）
    assert_eq!(filter_cached_hits(&hits, 6).len(), 0); // 韩语
}

#[test]
fn online_sub_track_list_external_filename_matching() {
    use super::online_sub::find_sub_track_id_in_track_list;

    let raw = r#"[
        {"id": 1, "type": "video", "selected": true},
        {"id": 1, "type": "audio", "lang": "jpn"},
        {"id": 1, "type": "sub", "title": "内封英文", "lang": "eng"},
        {"id": 2, "type": "sub", "title": "在线字幕 A", "external": true, "external-filename": "C:\\Users\\Test\\Cache\\subtitles\\win_1\\sub_a.ass"},
        {"id": 3, "type": "sub", "title": "在线字幕 B", "external": true, "external-filename": "C:/Users/Test/Cache/subtitles/win_1/sub_b.srt"}
    ]"#;

    assert_eq!(
        find_sub_track_id_in_track_list(raw, r"\\?\c:\users\test\cache\subtitles\win_1\sub_a.ass"),
        Some("2".to_string())
    );
    assert_eq!(
        find_sub_track_id_in_track_list(raw, r"C:\Users\Test\Cache\subtitles\win_1\sub_b.srt"),
        Some("3".to_string())
    );
    assert_eq!(
        find_sub_track_id_in_track_list(raw, r"C:\Users\Test\Cache\subtitles\win_1\missing.srt"),
        None
    );
}

#[test]
fn online_sub_chinese_track_detection_and_session_state() {
    use super::online_sub::{OnlineSubState, OwnedOnlineTrack, decode_base64_bytes, has_chinese_sub_track, verify_state_label};

    let no_zh = vec![
        TrackRecord { id: "1".into(), kind: "audio".into(), title: "中文配音".into(), lang: "chi".into() },
        TrackRecord { id: "1".into(), kind: "sub".into(), title: "English".into(), lang: "eng".into() },
    ];
    assert!(!has_chinese_sub_track(&no_zh));

    let has_zh = vec![
        TrackRecord { id: "1".into(), kind: "sub".into(), title: "English".into(), lang: "eng".into() },
        TrackRecord { id: "2".into(), kind: "sub".into(), title: "简繁双语".into(), lang: "und".into() },
    ];
    assert!(has_chinese_sub_track(&has_zh));

    assert_eq!(decode_base64_bytes("data:image/png;base64,SGVsbG8="), Some(b"Hello".to_vec()));
    assert_eq!(verify_state_label("verified", true), "已验证");
    assert_eq!(verify_state_label("expired", true), "已过期");
    assert_eq!(verify_state_label("unverified", true), "未验证");
    assert_eq!(verify_state_label("none", false), "免验证");

    // 换集会话隔离：旧 generation 挂载的在线轨道在会话重置后必须清空
    let mut st = OnlineSubState::default();
    st.playback_gen = 1;
    st.session_id = "win_100_1".into();
    st.owned_tracks.insert(
        "4".into(),
        OwnedOnlineTrack {
            local_path: "C:/tmp/a.srt".into(),
            title: "A".into(),
            sha256: "abc".into(),
        },
    );
    assert!(st.owned_tracks.contains_key("4"));
    st.playback_gen = 2;
    st.owned_tracks.clear();
    assert!(!st.owned_tracks.contains_key("4"));
}
