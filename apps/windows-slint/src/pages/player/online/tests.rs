use super::*;

mod panel {
    use slint::platform::{Platform, WindowAdapter, software_renderer::MinimalSoftwareWindow};

    use slint::ComponentHandle;

    struct Headless(std::rc::Rc<MinimalSoftwareWindow>);
    impl Platform for Headless {
        fn create_window_adapter(
            &self,
        ) -> Result<std::rc::Rc<dyn WindowAdapter>, slint::PlatformError> {
            Ok(self.0.clone())
        }
    }

    slint::slint! {
        #[edition = "1.19"]
        import { PlayerSubtitlePanel } from "../../../../ui/pages/player/subtitle_panel.slint";
        export component SingleTrackPanel inherits Window {
            in property <string> secondary: "no";
            out property <length> panel-height: panel.preferred-height;
            panel := PlayerSubtitlePanel {
                width: 400px;
                subtitle-tracks: [{ id: "1", kind: "sub", title: "test", lang: "en",
                                    selected: false, online-owned: false }];
                active-secondary-sub: root.secondary;
            }
        }
    }

    #[test]
    fn single_secondary_keeps_its_controls_until_disabled() {
        let window = MinimalSoftwareWindow::new(Default::default());
        slint::platform::set_platform(Box::new(Headless(window.clone()))).unwrap();
        let ui = SingleTrackPanel::new().unwrap();
        ui.show().unwrap();
        window.set_size(slint::PhysicalSize::new(400, 680));
        let height = || {
            slint::platform::update_timers_and_animations();
            window.draw_if_needed(|renderer| {
                let mut pixels = vec![slint::Rgb8Pixel::default(); 400 * 680];
                renderer.render(&mut pixels, 400);
            });
            ui.get_panel_height()
        };
        // Compare both states instead of assuming a particular DPI or row height.
        let primary_only = height();
        ui.set_secondary("1".into());
        assert!(height() > primary_only);
        ui.set_secondary("no".into());
        assert_eq!(height(), primary_only);
    }
}

#[test]
fn subtitle_command_serializes_with_the_next_playback() {
    let gate = PlaybackGate::default();
    let old = Arc::new(Library::default());
    let next = Arc::new(Library::default());
    assert!(gate.subtitle(&old).is_err());
    assert_eq!(gate.start(&old, || Ok::<_, ()>(())), Some(Ok(())));

    let command = gate.subtitle(&old).unwrap();
    old.expired.store(true, Ordering::Release);
    let (tx, rx) = std::sync::mpsc::sync_channel(0);
    std::thread::scope(|scope| {
        let start = scope.spawn(|| {
            tx.send(gate.0.try_lock().is_err()).unwrap();
            gate.start(&next, || Ok::<_, ()>(()))
        });
        assert!(rx.recv().unwrap());
        drop(command);
        assert_eq!(start.join().unwrap(), Some(Ok(())));
    });
    assert!(gate.subtitle(&old).is_err());
    assert!(gate.subtitle(&next).is_ok());
    assert_eq!(
        gate.start(&old, || -> Result<(), ()> { panic!("stale start") }),
        None
    );
}

#[test]
fn failed_or_superseded_start_cannot_own_subtitles() {
    let gate = PlaybackGate::default();
    let library = Arc::new(Library::default());
    assert_eq!(
        gate.start(&library, || Err::<(), _>("failed")),
        Some(Err("failed"))
    );
    assert!(gate.subtitle(&library).is_err());
    assert_eq!(
        gate.start(&library, || {
            library.expired.store(true, Ordering::Release);
            Ok::<_, ()>(())
        }),
        None
    );
    assert!(gate.subtitle(&library).is_err());
}

#[test]
fn filtered_indices_always_refer_to_the_visible_hit() {
    let mut results = Results::default();
    for lang in ["en", "ja", "en"] {
        let hit = Hit {
            lang: lang.into(),
            url: results.all.len().to_string(),
            ..Default::default()
        };
        let (details, languages) = hit.summary("", false);
        results.all.push(Candidate {
            hit,
            details,
            languages,
            heading: String::new(),
        });
    }
    results.filter(5);
    assert_eq!(results.hit(1).unwrap().url, "2");
    results.filter(4);
    assert_eq!(results.hit(0).unwrap().url, "1");
    assert!(results.hit(1).is_none() && results.hit(-1).is_none());
    results.filter(6);
    assert!(results.hit(0).is_none());
    results.filter(0);
    assert_eq!(results.rows().count(), 3);
}

#[test]
fn movie_episode_in_release_or_alias_is_not_a_tv_tag() {
    let title = "Star Wars: Episode I - The Phantom Menace";
    let release = "Star.Wars.Episode.1.The.Phantom.Menace";
    let dated = "Star.Wars.1977.Episode.1.The.Phantom.Menace";
    for (stem, file, alias) in [
        (release, format!("{release}.mkv"), ""),
        (dated, format!("{dated}.mkv"), ""),
        (
            release,
            String::new(),
            "Star Wars Episode 1 The Phantom Menace",
        ),
    ] {
        let search = Search {
            source: 0,
            query: title.into(),
            default: title.into(),
            local: false,
            file,
            extra: alias.into(),
            runtime: 0.,
            movie: true,
        };
        let matching = format!("{stem}.ass");
        let mut hits: Vec<_> = [
            matching.as_str(),
            &format!("{stem}.S01E02.ass"),
            &format!("{stem}.Trailer.srt"),
            "Other.Episode.1.ass",
            "Other [1000].ass",
            "Movie [2024].ass",
        ]
        .into_iter()
        .map(|name| Hit {
            name: name.into(),
            ..Default::default()
        })
        .collect();
        search.filter(&mut hits, &search.titles());
        assert_eq!(
            hits.iter().map(|h| h.name.as_str()).collect::<Vec<_>>(),
            [matching.as_str(), "Movie [2024].ass"]
        );
    }
}

#[test]
fn local_release_filters_wrong_seasons_and_episodes() {
    use online_sub::episode_match::local_query;
    let query = local_query("Show.S01E02.1080p");
    assert_eq!(query, "Show S01E02");
    assert_eq!(
        local_query("[Group] Station.19.S02E03.1080p"),
        "Station 19 S02E03"
    );
    assert_eq!(local_query("Show_2x1000_WEB"), "Show S02E1000");
    assert_eq!(local_query("Film.2024.1080p"), "Film.2024.1080p");
    assert_eq!(local_query("Show 1920x1080"), "Show 1920x1080");
    let mut search = Search {
        source: 0,
        query: query.clone(),
        default: query,
        local: true,
        file: "Show.S01E02.1080p.mkv".into(),
        extra: String::new(),
        runtime: 0.,
        movie: false,
    };
    for (q, wanted) in [
        ("Show S01E02", "Show.S01E02.ass"),
        ("Show", "Show.S01E02.ass"),
        ("Show S02E02", "Show.S02E02.ass"),
    ] {
        search.query = q.into();
        search.resolve_episode();
        let mut hits: Vec<_> = ["Show.S01E02.ass", "Show.S01E03.ass", "Show.S02E02.ass"]
            .into_iter()
            .map(|name| Hit {
                name: name.into(),
                ..Default::default()
            })
            .collect();
        search.filter(&mut hits, &search.titles());
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].name, wanted);
    }
}

#[test]
fn explicit_episode_overrides_the_playing_episode() {
    let mut search = Search {
        source: 0,
        query: "Example".into(),
        extra: String::new(),
        file: String::new(),
        default: "Example S02E03".into(),
        local: false,
        runtime: 1400.,
        movie: false,
    };
    let rows = ["Example S02E03", "Example S02E04"].map(|name| Hit {
        name: name.into(),
        ..Default::default()
    });
    let mut hits = rows.to_vec();
    search.resolve_episode();
    search.filter(&mut hits, "Example");
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].name, rows[0].name);
    search.query = "Example S02E04".into();
    let mut hits = rows.to_vec();
    search.resolve_episode();
    search.filter(&mut hits, "Example");
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].name, rows[1].name);
}

#[test]
fn local_numeric_names_are_not_automatically_episodes() {
    for stem in [
        "Blade Runner 2049",
        "Station 19",
        "Movie 2024",
        "Station.19.02",
        "Station_19_02",
        "Station 19 02",
        "86 - 02",
        "Show 02",
    ] {
        let query = online_sub::episode_match::local_query(stem);
        let mut search = Search {
            source: 0,
            query: query.clone(),
            default: query,
            local: true,
            file: format!("{stem}.mkv"),
            extra: String::new(),
            runtime: 0.,
            movie: false,
        };
        search.resolve_episode();
        let (name, season, ep) =
            online_sub::providers::parse_query(&search.query, search.literal_query());
        let expected = match stem {
            "Station.19.02" | "Station_19_02" | "Station 19 02" => "Station 19",
            "86 - 02" => "86",
            "Show 02" => "Show",
            _ => stem,
        };
        assert_eq!(name, expected, "{stem}");
        if stem == expected {
            assert!(search.literal_query());
            let mut hits = vec![Hit {
                name: format!("{}.2017.1080p.srt", stem.replace(' ', ".")),
                ..Default::default()
            }];
            search.filter(&mut hits, &search.titles());
            assert_eq!(hits.len(), 1, "{stem}");
        } else {
            assert_eq!((season, ep), (1, 2));
            let mut hits = ["02", "03"]
                .map(|e| Hit {
                    name: format!("{}.{e}.ass", expected.replace(' ', ".")),
                    ..Default::default()
                })
                .to_vec();
            search.filter(&mut hits, &search.titles());
            assert_eq!(hits.len(), 1, "{stem}");
            assert!(hits[0].name.ends_with(".02.ass"));
        }
    }
}

#[test]
fn local_numeric_titles_do_not_search_or_match_truncated_aliases() {
    for (stem, short) in [
        ("Station 19", "Station"),
        ("Blade Runner 2049", "Blade Runner"),
        ("Station.19.02", "Station"),
        ("Station.19.S02E05", "Station"),
    ] {
        let file = format!("{stem}.mkv");
        let query = online_sub::episode_match::local_query(stem);
        let mut search = Search {
            source: 0,
            default: query.clone(),
            query,
            extra: online_sub::providers::aliases("", &file),
            file,
            local: true,
            runtime: 0.,
            movie: false,
        };
        search.resolve_episode();
        assert!(search.extra.is_empty(), "{stem}");
        assert!(
            !search.titles().split('|').any(|name| name == short),
            "{stem}"
        );
        if stem == "Station.19.02" {
            let mut hits = ["Station.02.ass", "Station.19.02.ass", "Station.19.03.ass"]
                .map(|name| Hit {
                    name: name.into(),
                    ..Default::default()
                })
                .to_vec();
            search.filter(&mut hits, &search.titles());
            assert_eq!(hits.len(), 1);
            assert_eq!(hits[0].name, "Station.19.02.ass");
        }
    }
}

#[test]
fn subvault_keeps_playing_episode_when_only_title_changes() {
    for (query, expected) in [
        ("English Show", "English Show S02E05"),
        (
            "English Show|Other Title",
            "English Show S02E05|Other Title",
        ),
        ("Station 19", "Station 19 S02E05"),
        ("English Show S03E07", "English Show S03E07"),
        ("English Show 1000", "English Show 1000"),
    ] {
        let mut search = Search {
            source: 3,
            query: query.into(),
            default: "剧名 S02E05".into(),
            local: false,
            file: "Station.19.S02E05.mkv".into(),
            extra: String::new(),
            runtime: 0.,
            movie: false,
        };
        search.resolve_episode();
        assert_eq!(search.query, expected);
        let first = search.query.split('|').next().unwrap();
        let (_, season, ep) = online_sub::providers::parse_query(first, search.literal_query());
        assert_eq!(
            (season, ep),
            match query {
                "English Show S03E07" => (3, 7),
                "English Show 1000" => (1, 1000),
                _ => (2, 5),
            }
        );
    }
}

#[test]
fn subtitle_cat_skips_wrong_seasons_and_episodes_but_keeps_unmarked_pages() {
    let mut search = Search {
        source: 2,
        query: "Station 19".into(),
        default: "Station 19 S02E05".into(),
        local: false,
        file: String::new(),
        extra: String::new(),
        runtime: 0.,
        movie: false,
    };
    search.resolve_episode();
    let mut hits = [
        "Station.19.S02E05",
        "Station.19.S01E05",
        "Station_19_S02E06",
        "Station 19 2x06",
        "Station 19 [06]",
        "Station 19 WEB-DL",
    ]
    .map(|name| Hit {
        name: name.into(),
        ext: "cat".into(),
        ..Default::default()
    })
    .to_vec();
    hits.push(Hit {
        name: "网页搜索".into(),
        ext: "web".into(),
        ..Default::default()
    });
    search.filter(&mut hits, &search.titles());
    assert_eq!(
        hits.iter().map(|h| h.name.as_str()).collect::<Vec<_>>(),
        ["Station.19.S02E05", "Station 19 WEB-DL", "网页搜索"]
    );
}

#[test]
fn remaining_secondary_can_be_closed_then_selected_as_primary() {
    let mut tracks = [TrackItemData {
        id: "1".into(),
        selected: true,
        ..Default::default()
    }];
    assert_eq!(sync_subtitle_selection(&mut tracks, "no", "1"), "1");
    assert!(!tracks[0].selected);
    assert_eq!(sync_subtitle_selection(&mut tracks, "no", "no"), "no");
    assert_eq!(sync_subtitle_selection(&mut tracks, "1", "no"), "no");
    assert!(tracks[0].selected);
}

#[test]
fn only_primary_is_highlighted_and_stale_secondary_is_cleared() {
    let mut tracks = ["1", "2"].map(|id| TrackItemData {
        id: id.into(),
        selected: true,
        ..Default::default()
    });
    assert_eq!(sync_subtitle_selection(&mut tracks, "2", "1"), "1");
    assert!(!tracks[0].selected && tracks[1].selected);
    assert_eq!(sync_subtitle_selection(&mut tracks, "1", "no"), "no");
    assert!(tracks[0].selected && !tracks[1].selected);
    assert_eq!(sync_subtitle_selection(&mut tracks, "no", "3"), "no");
    assert!(tracks.iter().all(|t| !t.selected));
}

#[test]
fn actions_follow_track_selection_aliases_and_removal() {
    let library = Library::default();
    let hits = ["first", "alias", "new"].map(|url| Hit {
        url: url.into(),
        ext: "srt".into(),
        ..Default::default()
    });
    library.tracks.lock().unwrap().push(Entry {
        id: "3".into(),
        title: "sample".into(),
        urls: vec!["first".into(), "alias".into()],
        file: online_sub::save(b"test", "srt").unwrap(),
    });
    let labels = |selected: bool, secondary: &str, owned: bool| {
        let tracks = ModelRc::from(Rc::new(VecModel::from(vec![TrackItemData {
            id: "3".into(),
            title: "sample".into(),
            selected,
            online_owned: owned,
            ..Default::default()
        }])));
        library
            .actions(hits.iter(), &tracks, secondary)
            .into_iter()
            .map(|v| v.to_string())
            .collect::<Vec<_>>()
    };
    assert_eq!(labels(true, "no", true), ["主字幕", "主字幕", "加载"]);
    assert_eq!(labels(true, "3", true), ["副字幕", "副字幕", "加载"]);
    assert_eq!(labels(false, "no", true), ["已加载", "已加载", "加载"]);
    assert_eq!(labels(true, "no", false), ["加载"; 3]);
    library.tracks.lock().unwrap().clear();
    assert_eq!(labels(true, "no", true), ["加载"; 3]);
}
#[test]
fn attached_track_is_identified_by_file_even_after_switching() {
    let path = std::path::Path::new("online.srt");
    let list = [
        json!({"type":"sub","id":1,"external":true,"external-filename":"old.srt","selected":true}),
        json!({"type":"audio","id":3,"external":true,"external-filename":path}),
        json!({"type":"sub","id":4,"external":false,"external-filename":path}),
        json!({"type":"sub","id":0,"external":true,"external-filename":path}),
        json!({"type":"sub","id":2,"external":true,"external-filename":path,"selected":false}),
    ];
    assert_eq!(list.iter().find_map(|t| external_sub_id(t, path)), Some(2));
    assert!(list[..4].iter().all(|t| external_sub_id(t, path).is_none()));
}

#[test]
fn online_only_and_cleanup() {
    let file = online_sub::save(b"test", "srt").unwrap();
    let path = file.path().to_owned();
    let entry = Entry {
        id: "2".into(),
        title: "example".into(),
        urls: vec![],
        file,
    };
    let mut row = json!({"type":"sub","id":2,"external":true,"external-filename":path});
    assert!(entry.matches(&row));
    row["id"] = json!(3);
    assert!(!entry.matches(&row));
    row["id"] = json!(2);
    row["external"] = json!(false);
    assert!(!entry.matches(&row));
    row["external"] = json!(true);
    row["external-filename"] = json!("local.srt");
    assert!(!entry.matches(&row));
    assert!(entry.same_bytes(b"test"));
    assert!(!entry.same_bytes(b"text"));
    let library = Library::default();
    library.tracks.lock().unwrap().push(entry);
    assert!(library.owns("2", "example"));
    drop(library);
    assert!(!path.exists());
}
