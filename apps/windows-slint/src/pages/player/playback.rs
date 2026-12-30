use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};

use crate::pages::{AppCtx, str_field};
use crate::win_chrome;

use super::helpers::{apply_aspect_ratio, load_persisted_aspect};
use super::online_sub::build_default_search_query;
use super::state::{PlayTarget, PlayerLaunchSpec, spawn_player_window};
use super::PlayerController;

impl PlayerController {
    pub fn play_item(self: &Arc<Self>, ctx: &AppCtx, item_id: String) {
        self.play_item_with_target(ctx, item_id, 0.0, PlayTarget::Default);
    }

    pub fn play_item_with_mode(self: &Arc<Self>, ctx: &AppCtx, item_id: String, use_external: bool) {
        self.play_item_with_target(
            ctx,
            item_id,
            0.0,
            if use_external {
                PlayTarget::External
            } else {
                PlayTarget::Internal
            },
        );
    }

    pub fn play_item_at(self: &Arc<Self>, ctx: &AppCtx, item_id: String, resume_override: f64) {
        self.play_item_with_target(ctx, item_id, resume_override, PlayTarget::Default);
    }

    pub fn play_item_internal_at(self: &Arc<Self>, ctx: &AppCtx, item_id: String, resume_override: f64) {
        self.play_item_with_target(ctx, item_id, resume_override, PlayTarget::Internal);
    }

    pub(super) fn play_item_with_target(
        self: &Arc<Self>,
        ctx: &AppCtx,
        item_id: String,
        resume_override: f64,
        target: PlayTarget,
    ) {
        let Some(sess) = ctx.current_session() else {
            ctx.toast("请先连接媒体服务器", true);
            return;
        };
        let ms_id = ctx
            .selected_media_source_id
            .read()
            .map(|s| s.clone())
            .unwrap_or_default();

        // UI_PC.md §8.4: 外部播放器必须在调 player.play 之前判断(杜绝双播放器同时出声!)
        // 默认以设置里的 external_player_default 为准（默认 false = 内置播放器）；
        // 详情页播放键右侧下拉可显式覆盖为 Internal / External。
        if target != PlayTarget::Internal {
            if let Ok(pb) = ctx.core.player_get_playback_prefs(json!({})) {
                let ext = str_field(&pb, "external_player");
                let ext_default = pb
                    .get("external_player_default")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let want_ext = match target {
                    PlayTarget::External => true,
                    PlayTarget::Default => ext_default && !ext.trim().is_empty(),
                    PlayTarget::Internal => false,
                };
                if want_ext {
                    if ext.trim().is_empty() {
                        ctx.toast("尚未配置外部播放器，请先在「设置 → 播放」指定程序路径", true);
                        return;
                    }
                    let c = ctx.clone();
                    let sess_c = sess.clone();
                    let iid = item_id.clone();
                    let ms = ms_id.clone();
                    std::thread::spawn(move || {
                        let mut payload = json!({
                            "item_id": iid,
                            "resume_secs": resume_override,
                            "engine": ext,
                        });
                        if !ms.is_empty() {
                            payload["media_source_id"] = json!(ms);
                        }
                        match c.core.player_play_external(sess_c.to_args_with(payload)) {
                            Ok(_) => c.toast("已调用外部播放器打开影片", false),
                            Err(e) => c.toast(e.advice(), true),
                        }
                    });
                    return;
                }
            }
        }

        if !self.is_standalone() {
            let mut spec = PlayerLaunchSpec::from_ctx(ctx, "item");
            spec.item_id = item_id;
            spec.resume_override = resume_override;
            if let Err(e) = spawn_player_window(ctx, &spec) {
                ctx.toast(format!("打开独立播放窗口失败: {e}"), true);
            }
            return;
        }

        let Some(parent_hwnd) = self.prepare_surface(ctx) else {
            return;
        };
        // 仅当详情页预选轨道与当前播放 item_id 匹配时消费并立刻清空，绝不串台污染下一部片
        let matches_detail_item = ctx
            .selected_tracks_for_item
            .read()
            .map(|id| *id == item_id)
            .unwrap_or(false);
        let pre_audio = if matches_detail_item {
            ctx.selected_audio_index.write().ok().and_then(|mut g| g.take())
        } else {
            None
        };
        let pre_sub = if matches_detail_item {
            ctx.selected_sub_index.write().ok().and_then(|mut g| g.take())
        } else {
            None
        };
        let ctx_bg = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        self.media_info_reported.store(false, Ordering::Release);
        let play_gen = self.reset_online_sub_session(ctx, false);

        std::thread::spawn(move || {
            {
                let mut act = ctrl_bg.active_item.write().unwrap();
                act.item_id = item_id.clone();
                act.server = sess.server.clone();
                act.local_path.clear();
                act.title.clear();
                act.aliases.clear();
                act.file_name.clear();
                act.tmdb_id.clear();
                act.imdb_id.clear();
                act.is_movie = false;
                act.season = 0;
                act.episode = 0;
                act.is_local_file = false;
                act.genres.clear();
                act.bgm_id = None;
            }

            // 1) 并行拉取元数据（标题/剧集/章节/选集/弹幕），绝不阻塞 player_play 首帧起播！
            {
                let ctx_meta = ctx_bg.clone();
                let ctrl_meta = Arc::clone(&ctrl_bg);
                let sess_meta = sess.clone();
                let item_id_meta = item_id.clone();
                std::thread::spawn(move || {
                    let Ok(detail) = ctx_meta
                        .core
                        .emby_item_detail(sess_meta.to_args_with(json!({ "item_id": item_id_meta })))
                    else {
                        return;
                    };
                    let mut dm_alt_titles: Vec<String> = Vec::new();
                    let mut dm_season_no: Option<i64> = None;
                    let mut dm_episode_no: Option<i64> = None;
                    let mut dm_genres: Vec<String> = Vec::new();
                    let mut movie_parts: Vec<Value> = Vec::new();

                    if let Some(parts) = detail
                        .get("additional_parts")
                        .and_then(Value::as_array)
                        .filter(|a| a.len() > 1)
                    {
                        movie_parts = parts.clone();
                    }
                    let name = str_field(&detail, "name");
                    let series = str_field(&detail, "series_name");
                    let raw_type = str_field(&detail, "type_");
                    let orig_title = str_field(&detail, "original_title");
                    let dm_file_name = str_field(&detail, "file_name");
                    let series_id = str_field(&detail, "series_id");
                    let season_id = str_field(&detail, "season_id");
                    let runtime_secs = detail
                        .get("runtime_secs")
                        .and_then(Value::as_f64)
                        .unwrap_or(0.0);
                    if raw_type == "Episode" {
                        dm_season_no = detail.get("season_no").and_then(Value::as_i64);
                        dm_episode_no = detail.get("episode_no").and_then(Value::as_i64);
                    }
                    let dm_bgm_id = detail
                        .get("bgm_id")
                        .and_then(Value::as_i64)
                        .filter(|n| *n > 0);
                    if let Some(gs) = detail.get("genres").and_then(Value::as_array) {
                        dm_genres.extend(gs.iter().filter_map(Value::as_str).map(String::from));
                    }
                    if let Some(ts) = detail.get("tags").and_then(Value::as_array) {
                        dm_genres.extend(ts.iter().filter_map(Value::as_str).map(String::from));
                    }
                    if !orig_title.is_empty() && orig_title != name && orig_title != series {
                        dm_alt_titles.push(orig_title);
                    }
                    let (title, sub) = if series.is_empty() {
                        (name.clone(), String::new())
                    } else {
                        (series.clone(), name.clone())
                    };
                    let dm_title = if series.is_empty() {
                        name
                    } else {
                        if !name.is_empty() && name != series {
                            dm_alt_titles.push(name);
                        }
                        series
                    };

                    let tmdb_id = detail
                        .get("tmdb_id")
                        .and_then(|v| {
                            v.as_str()
                                .map(String::from)
                                .or_else(|| v.as_i64().filter(|n| *n > 0).map(|n| n.to_string()))
                        })
                        .unwrap_or_default();
                    let imdb_id = str_field(&detail, "imdb_id");
                    let is_movie = raw_type == "Movie"
                        || (raw_type != "Episode" && series_id.is_empty() && sub.is_empty());

                    {
                        let mut act = ctrl_meta.active_item.write().unwrap();
                        if act.item_id == item_id_meta {
                            act.series_id = series_id.clone();
                            act.season_id = season_id.clone();
                            act.title = dm_title.clone();
                            act.aliases = dm_alt_titles.clone();
                            act.file_name = dm_file_name.clone();
                            act.tmdb_id = tmdb_id;
                            act.imdb_id = imdb_id;
                            act.is_movie = is_movie;
                            act.season = dm_season_no.unwrap_or(0) as i32;
                            act.episode = dm_episode_no.unwrap_or(0) as i32;
                            act.is_local_file = false;
                            act.genres = dm_genres.clone();
                            act.bgm_id = dm_bgm_id;
                        }
                    }

                    let sub_query_default = build_default_search_query(&dm_title, &dm_alt_titles);
                    ctrl_meta.prefill_online_sub_query(sub_query_default, false);

                    let ov_weak = ctrl_meta.overlay.clone();
                    let host_weak = ctrl_meta.host_ui.clone();
                    let dm_query_default = dm_title.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(hw) = host_weak.as_ref().and_then(|w| w.upgrade()) {
                            let win_t = if sub.is_empty() {
                                title.clone()
                            } else {
                                format!("{title} · {sub}")
                            };
                            hw.set_window_title(win_t.into());
                        }
                        if let Some(ov) = ov_weak.upgrade() {
                            ov.set_media_title(title.into());
                            ov.set_media_subtitle(sub.into());
                            if !dm_query_default.is_empty() {
                                ov.set_dm_search_input(dm_query_default.into());
                            }
                        }
                    });

                    // 并行补齐：章节 / 剧集列表或分段 / 弹幕自动匹配
                    {
                        let c_ch = ctx_meta.clone();
                        let ctrl_ch = Arc::clone(&ctrl_meta);
                        let id_ch = item_id_meta.clone();
                        std::thread::spawn(move || {
                            ctrl_ch.load_chapters(&c_ch, &id_ch, runtime_secs);
                        });
                    }
                    {
                        let c_ep = ctx_meta.clone();
                        let ctrl_ep = Arc::clone(&ctrl_meta);
                        let sess_ep = sess_meta.clone();
                        let id_ep = item_id_meta.clone();
                        std::thread::spawn(move || {
                            if !season_id.is_empty() || !series_id.is_empty() {
                                let target_parent = if !season_id.is_empty() {
                                    season_id
                                } else {
                                    series_id
                                };
                                ctrl_ep.load_episode_drawer(&c_ep, &sess_ep, &target_parent, &id_ep);
                            } else if movie_parts.len() > 1 {
                                ctrl_ep.load_parts_drawer(&c_ep, &sess_ep, &movie_parts, &id_ep);
                            }
                        });
                    }
                    if !dm_title.is_empty() {
                        let mut input = json!({ "title": dm_title });
                        if !dm_alt_titles.is_empty() {
                            input["alt_titles"] = json!(dm_alt_titles);
                        }
                        if !dm_file_name.is_empty() {
                            input["file_name"] = json!(dm_file_name);
                        }
                        if let Some(sn) = dm_season_no {
                            input["season_no"] = json!(sn);
                        }
                        if let Some(en) = dm_episode_no {
                            input["episode_no"] = json!(en);
                        }
                        if runtime_secs > 1.0 {
                            input["duration_secs"] = json!(runtime_secs);
                        }
                        if !dm_genres.is_empty() {
                            input["genres"] = json!(dm_genres);
                        }
                        if let Some(bgm) = dm_bgm_id {
                            input["bgm_id"] = json!(bgm);
                        }
                        if let Ok(items) = ctx_meta
                            .core
                            .danmaku_auto_load(json!({ "input": input }))
                        {
                            ctrl_meta.apply_danmaku_items(&ctx_meta, items);
                        }
                    }
                });
            }

            // 2) 零延迟直接起播，砍掉 emby_item_detail 串行 RTT
            let mut play_args = json!({
                "item_id": item_id,
                "resume_secs": resume_override,
            });
            if !ms_id.is_empty() {
                play_args["media_source_id"] = json!(ms_id);
            }
            let play_res = match ctx_bg.core.player_play(sess.to_args_with(play_args)) {
                Ok(v) => v,
                Err(e) => {
                    ctx_bg.toast(e.advice(), true);
                    let ctx_exit = ctx_bg.clone();
                    let ctrl_exit = Arc::clone(&ctrl_bg);
                    let _ = slint::invoke_from_event_loop(move || {
                        ctrl_exit.stop(&ctx_exit);
                    });
                    return;
                }
            };

            // 若本次起播恢复了 >15s 的历史进度，在左下角弹出轻盈微胶囊并提供一键「从头播放」
            let actual_resume = play_res
                .get("resume_secs")
                .and_then(Value::as_f64)
                .unwrap_or(0.0);
            if actual_resume > 15.0 {
                ctrl_bg.show_resume_prompt(actual_resume);
            }

            let persisted_aspect = load_persisted_aspect(&ctx_bg.data_dir);
            if persisted_aspect != "auto" {
                apply_aspect_ratio(&ctx_bg, &persisted_aspect);
            }

            // 并行加载版本列表，不阻塞音轨/字幕恢复
            {
                let c_v = ctx_bg.clone();
                let ctrl_v = Arc::clone(&ctrl_bg);
                let sess_v = sess.clone();
                let id_v = item_id.clone();
                let ms_v = ms_id.clone();
                std::thread::spawn(move || {
                    ctrl_v.load_versions(&c_v, &sess_v, &id_v, &ms_v);
                });
            }

            std::thread::sleep(Duration::from_millis(180));
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != play_gen {
                return;
            }
            ctrl_bg.refresh_tracks(&ctx_bg);
            if let Some(aid) = pre_audio {
                let _ = ctx_bg.core.player_set_track(json!({ "kind": "audio", "id": aid }));
                ctrl_bg.refresh_tracks(&ctx_bg);
            }
            if let Some(sid) = pre_sub {
                let _ = ctx_bg.core.player_set_track(json!({ "kind": "sub", "id": sid }));
                ctrl_bg.refresh_tracks(&ctx_bg);
            } else {
                // 若未在详情页显式覆写，则自动还原该季/剧记住的手动音轨/主字幕/第二字幕选择
                ctrl_bg.apply_remembered_season_tracks(&ctx_bg);
            }
            let current_tracks = ctrl_bg
                .last_tracks
                .read()
                .map(|v| v.clone())
                .unwrap_or_default();
            ctrl_bg.maybe_trigger_auto_suggest_zh(&ctx_bg, &current_tracks);
            let _ = parent_hwnd;
        });
    }

    /// 播放已下载离线条目(UI_PC.md §7.9: 走核心层 player.playLocal, 进度同步服务器与本地)。
    pub fn play_downloaded(self: &Arc<Self>, ctx: &AppCtx, download_id: String) {
        if !self.is_standalone() {
            let mut spec = PlayerLaunchSpec::from_ctx(ctx, "downloaded");
            spec.download_id = download_id;
            if let Err(e) = spawn_player_window(ctx, &spec) {
                ctx.toast(format!("打开独立播放窗口失败: {e}"), true);
            }
            return;
        }
        let Some(_) = self.prepare_surface(ctx) else {
            return;
        };
        let ctx_bg = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        self.media_info_reported.store(false, Ordering::Release);
        let play_gen = self.reset_online_sub_session(ctx, false);
        std::thread::spawn(move || {
            if let Err(e) = ctx_bg.core.player_play_local(json!({
                "id": download_id,
                "resume_secs": 0,
            })) {
                ctx_bg.toast(e.advice(), true);
                let c2 = ctx_bg.clone();
                let ctrl2 = Arc::clone(&ctrl_bg);
                let _ = slint::invoke_from_event_loop(move || ctrl2.stop(&c2));
                return;
            }
            std::thread::sleep(Duration::from_millis(400));
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != play_gen {
                return;
            }
            ctrl_bg.refresh_tracks(&ctx_bg);
        });
    }

    /// 统一处理拖入主窗口或播放浮层的文件（视频立即播 / 字幕即时挂载 / XML 本地弹幕即时加载）。
    pub fn handle_dropped_file(
        self: &Arc<Self>,
        ctx: &AppCtx,
        dropped: win_chrome::DroppedFile,
    ) {
        match dropped {
            win_chrome::DroppedFile::Video(path) => self.play_local_file(ctx, path),
            win_chrome::DroppedFile::Subtitle(path) => {
                if !*self.playing.lock().unwrap() {
                    ctx.toast("请先播放视频后再拖入外挂字幕文件", true);
                    return;
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(self);
                let name = Path::new(&path)
                    .file_name()
                    .and_then(|s| s.to_str())
                    .unwrap_or("外挂字幕")
                    .to_string();
                std::thread::spawn(move || match c.core.player_add_subtitle(json!({ "url": path })) {
                    Ok(_) => {
                        c.toast(format!("已拖入挂载字幕：{name}"), false);
                        ctrl_bg.refresh_tracks(&c);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            }
            win_chrome::DroppedFile::Danmaku(path) => {
                if !*self.playing.lock().unwrap() {
                    ctx.toast("请先播放视频后再拖入本地弹幕文件", true);
                    return;
                }
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(self);
                let name = Path::new(&path)
                    .file_name()
                    .and_then(|s| s.to_str())
                    .unwrap_or("本地弹幕")
                    .to_string();
                std::thread::spawn(move || match c.core.danmaku_load_local(json!({ "path": path })) {
                    Ok(items) => {
                        ctrl_bg.apply_danmaku_items(&c, items);
                        c.toast(format!("已拖入载入弹幕：{name}"), false);
                    }
                    Err(e) => c.toast(e.advice(), true),
                });
            }
        }
    }

    /// 播放网盘或本地源目录中的单个视频条目（走 source.play 解析直链与 Headers，并在独立窗口中起播）。
    pub fn play_source_entry(
        self: &Arc<Self>,
        ctx: &AppCtx,
        entry_id: String,
        entry_name: String,
    ) {
        if entry_id.trim().is_empty() {
            ctx.toast("缺少文件 ID，无法播放", true);
            return;
        }
        if !self.is_standalone() {
            let mut spec = PlayerLaunchSpec::from_ctx(ctx, "source_entry");
            spec.entry_id = entry_id;
            spec.entry_name = entry_name;
            if let Err(e) = spawn_player_window(ctx, &spec) {
                ctx.toast(format!("打开独立播放窗口失败: {e}"), true);
            }
            return;
        }
        let Some(_) = self.prepare_surface(ctx) else {
            return;
        };
        let display_name = if entry_name.trim().is_empty() {
            "网盘视频".to_string()
        } else {
            entry_name.clone()
        };
        let stem = Path::new(&display_name)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or(&display_name)
            .to_string();
        let server_id = ctx
            .current_session()
            .map(|s| s.canonical_server().to_string())
            .unwrap_or_default();
        let subtitle_label = ctx
            .current_session()
            .map(|s| s.server_name)
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "网盘直连播放".to_string());
        let play_gen = self.reset_online_sub_session(ctx, false);
        {
            let mut act = self.active_item.write().unwrap();
            act.item_id.clear();
            act.server = server_id.clone();
            act.series_id.clear();
            act.season_id.clear();
            act.sibling_ids.clear();
            act.local_path = entry_id.clone();
            act.title = stem.clone();
            act.aliases.clear();
            act.file_name = display_name.clone();
            act.tmdb_id.clear();
            act.imdb_id.clear();
            act.is_movie = false;
            act.season = 0;
            act.episode = 0;
            act.is_local_file = false;
            act.genres.clear();
            act.bgm_id = None;
        }
        self.prefill_online_sub_query(stem.clone(), false);
        let ov_weak = self.overlay.clone();
        let host_weak = self.host_ui.clone();
        let title_ui = display_name.clone();
        let dm_query_default = stem.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(hw) = host_weak.as_ref().and_then(|w| w.upgrade()) {
                hw.set_window_title(title_ui.clone().into());
            }
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_media_title(title_ui.into());
                ov.set_media_subtitle(subtitle_label.into());
                if !dm_query_default.is_empty() {
                    ov.set_dm_search_input(dm_query_default.into());
                }
            }
        });
        let ctx_bg = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        self.media_info_reported.store(false, Ordering::Release);
        std::thread::spawn(move || {
            let mut payload = json!({
                "entry_id": entry_id,
                "entry_name": display_name,
                "resume_secs": 0.0,
            });
            if !server_id.is_empty() {
                payload["server_id"] = json!(server_id);
            }
            let play_res = match ctx_bg.core.source_play(payload) {
                Ok(v) => v,
                Err(e) => {
                    ctx_bg.toast(e.advice(), true);
                    let c2 = ctx_bg.clone();
                    let ctrl2 = Arc::clone(&ctrl_bg);
                    let _ = slint::invoke_from_event_loop(move || ctrl2.stop(&c2));
                    return;
                }
            };
            // 若该网盘/本地文件已刮削，消费 source.play 附带的 danmaku_input 精准元数据
            let scraped_dm = play_res
                .get("danmaku_input")
                .filter(|v| v.is_object())
                .cloned();
            let dm_in = if let Some(mut meta) = scraped_dm {
                if let Some(obj) = meta.as_object_mut() {
                    if obj.get("file_name").and_then(Value::as_str).unwrap_or("").is_empty() {
                        obj.insert("file_name".into(), json!(display_name));
                    }
                    let scraped_title = obj
                        .get("title")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .to_string();
                    let scraped_alts: Vec<String> = obj
                        .get("alt_titles")
                        .and_then(Value::as_array)
                        .map(|a| a.iter().filter_map(Value::as_str).map(String::from).collect())
                        .unwrap_or_default();
                    let scraped_genres: Vec<String> = obj
                        .get("genres")
                        .and_then(Value::as_array)
                        .map(|a| a.iter().filter_map(Value::as_str).map(String::from).collect())
                        .unwrap_or_default();
                    let scraped_s = obj.get("season_no").and_then(Value::as_i64).unwrap_or(0) as i32;
                    let scraped_e = obj.get("episode_no").and_then(Value::as_i64).unwrap_or(0) as i32;
                    if !scraped_title.is_empty() {
                        if let Ok(mut act) = ctrl_bg.active_item.write() {
                            act.title = scraped_title.clone();
                            act.aliases = scraped_alts;
                            act.genres = scraped_genres;
                            act.season = scraped_s;
                            act.episode = scraped_e;
                        }
                        let ov_w = ctrl_bg.overlay.clone();
                        let q = scraped_title;
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ov) = ov_w.upgrade() {
                                ov.set_dm_search_input(q.into());
                            }
                        });
                    }
                }
                meta
            } else {
                json!({ "title": stem, "file_name": display_name })
            };
            // 并行自动匹配弹幕，不阻塞音轨/字幕刷新
            {
                let c_dm = ctx_bg.clone();
                let ctrl_dm = Arc::clone(&ctrl_bg);
                std::thread::spawn(move || {
                    if let Ok(items) = c_dm.core.danmaku_auto_load(json!({ "input": dm_in })) {
                        ctrl_dm.apply_danmaku_items(&c_dm, items);
                    }
                });
            }
            std::thread::sleep(Duration::from_millis(400));
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != play_gen {
                return;
            }
            ctrl_bg.refresh_tracks(&ctx_bg);
            let current_tracks = ctrl_bg
                .last_tracks
                .read()
                .map(|v| v.clone())
                .unwrap_or_default();
            ctrl_bg.maybe_trigger_auto_suggest_zh(&ctx_bg, &current_tracks);
        });
    }

    /// 播放本机任意视频文件(来自本地文件夹浏览或拖入窗口, UI_PC.md §5.6 & §7.7)。
    pub fn play_local_file(self: &Arc<Self>, ctx: &AppCtx, path: String) {
        if !win_chrome::is_allowed_video_path(&path) {
            ctx.toast("不支持的视频文件格式", true);
            return;
        }
        if !self.is_standalone() {
            let mut spec = PlayerLaunchSpec::from_ctx(ctx, "local_file");
            spec.local_path = path;
            if let Err(e) = spawn_player_window(ctx, &spec) {
                ctx.toast(format!("打开独立播放窗口失败: {e}"), true);
            }
            return;
        }
        let Some(_) = self.prepare_surface(ctx) else {
            return;
        };
        let file_name = Path::new(&path)
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("本地视频")
            .to_string();
        let stem = Path::new(&path)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or(&file_name)
            .to_string();
        let saved_resume = ctx.get_local_progress(&path);
        let play_gen = self.reset_online_sub_session(ctx, true);
        {
            let mut act = self.active_item.write().unwrap();
            act.item_id.clear();
            act.server.clear();
            act.series_id.clear();
            act.season_id.clear();
            act.sibling_ids.clear();
            act.local_path = path.clone();
            act.title = stem.clone();
            act.aliases.clear();
            act.file_name = file_name.clone();
            act.tmdb_id.clear();
            act.imdb_id.clear();
            act.is_movie = false;
            act.season = 0;
            act.episode = 0;
            act.is_local_file = true;
            act.genres.clear();
            act.bgm_id = None;
        }
        self.prefill_online_sub_query(stem.clone(), true);
        let ov_weak = self.overlay.clone();
        let host_weak = self.host_ui.clone();
        let title_ui = file_name.clone();
        let dm_query_default = stem.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(hw) = host_weak.as_ref().and_then(|w| w.upgrade()) {
                hw.set_window_title(title_ui.clone().into());
            }
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_media_title(title_ui.into());
                ov.set_media_subtitle("本地文件播放".into());
                if !dm_query_default.is_empty() {
                    ov.set_dm_search_input(dm_query_default.into());
                }
            }
        });
        let ctx_bg = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        self.media_info_reported.store(false, Ordering::Release);
        std::thread::spawn(move || {
            if let Err(e) = ctx_bg.core.player_play_url(json!({
                "url": path,
                "title": file_name,
                "start_secs": saved_resume,
            })) {
                ctx_bg.toast(e.advice(), true);
                let c2 = ctx_bg.clone();
                let ctrl2 = Arc::clone(&ctrl_bg);
                let _ = slint::invoke_from_event_loop(move || ctrl2.stop(&c2));
                return;
            }
            if saved_resume > 15.0 {
                ctrl_bg.show_resume_prompt(saved_resume);
            }
            std::thread::sleep(Duration::from_millis(400));
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != play_gen {
                return;
            }
            ctrl_bg.refresh_tracks(&ctx_bg);
            let current_tracks = ctrl_bg
                .last_tracks
                .read()
                .map(|v| v.clone())
                .unwrap_or_default();
            ctrl_bg.maybe_trigger_auto_suggest_zh(&ctx_bg, &current_tracks);
            // 本地视频也自动按文件名 + 文件大小尝试匹配弹幕
            let mut dm_in = json!({ "title": stem, "file_name": file_name });
            if let Ok(meta) = std::fs::metadata(&path) {
                dm_in["file_size"] = json!(meta.len() as i64);
            }
            if let Ok(items) = ctx_bg.core.danmaku_auto_load(json!({ "input": dm_in })) {
                ctrl_bg.apply_danmaku_items(&ctx_bg, items);
            }
        });
    }

}
