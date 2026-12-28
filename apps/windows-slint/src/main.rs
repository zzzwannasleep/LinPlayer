#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

// 双显卡笔记本首帧即请求独显渲染（NVIDIA Optimus / AMD PowerXpress），
// 避免首次启动时 Slint OpenGL 与 mpv D3D11 落在核显上导致 180Hz 浏览掉帧或超分卡顿。
#[unsafe(no_mangle)]
pub static NvOptimusEnablement: u32 = 1;
#[unsafe(no_mangle)]
pub static AmdPowerXpressRequestHighPerformance: u32 = 1;

mod core;
mod online_sub;
mod pages;
mod perf_bench;
mod player;
mod shortcuts;
mod telemetry;
mod win_chrome;
mod wire;

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, RwLock};

use anyhow::{Context, Result};
use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{ComponentHandle, LogicalSize};

use crate::core::CoreClient;
use crate::pages::{
    AppCtx, ContextTarget, UpdateRuntimeState, detail, downloads, favorites, home, library,
    player::PlayerController, plugins, search, servers, settings, uhd,
};
use crate::shortcuts::ShortcutRegistry;

slint::include_modules!();

const LP_VERSION: &str = env!("LP_VERSION");

fn find_core_dll() -> Result<PathBuf> {
    let exe_dir = std::env::current_exe()?
        .parent()
        .context("无法解析可执行文件目录")?
        .to_path_buf();

    let candidates = [
        exe_dir.join("lpcore.dll"),
        PathBuf::from("build/core/lpcore.dll"),
        PathBuf::from("../../build/core/lpcore.dll"),
    ];
    for p in candidates {
        if p.exists() {
            return Ok(p);
        }
    }
    anyhow::bail!("找不到 lpcore.dll,请先运行 bash scripts/build-core.sh")
}

fn resolve_data_dir() -> Result<PathBuf> {
    let exe_dir = std::env::current_exe()?
        .parent()
        .context("无法解析可执行文件目录")?
        .to_path_buf();
    Ok(exe_dir.join("userdata"))
}

fn parse_player_window_arg() -> Option<PathBuf> {
    let mut args = std::env::args_os().skip(1);
    while let Some(arg) = args.next() {
        if arg == "--player-window" {
            return args.next().map(PathBuf::from);
        }
    }
    None
}

fn run_player_window_mode(core: CoreClient, data_dir: PathBuf, spec_path: PathBuf) -> Result<()> {
    let raw = std::fs::read(&spec_path)
        .with_context(|| format!("读取播放启动参数失败: {}", spec_path.display()))?;
    let _ = std::fs::remove_file(&spec_path);
    let spec: pages::player::PlayerLaunchSpec =
        serde_json::from_slice(&raw).context("解析播放启动参数失败")?;

    let host_ui = PlayerHostWindow::new()?;
    let overlay_ui = PlayerOverlayWindow::new()?;

    let ctx = AppCtx {
        core: core.clone(),
        session: Arc::new(RwLock::new(spec.session.clone())),
        ui: slint::Weak::default(),
        nav_stack: Arc::new(RwLock::new(Vec::new())),
        selected_media_source_id: Arc::new(RwLock::new(spec.selected_media_source_id.clone())),
        selected_tracks_for_item: Arc::new(RwLock::new(spec.selected_tracks_for_item.clone())),
        selected_audio_index: Arc::new(RwLock::new(spec.selected_audio_index.clone())),
        selected_sub_index: Arc::new(RwLock::new(spec.selected_sub_index.clone())),
        local_progress: Arc::new(RwLock::new(HashMap::new())),
        data_dir: data_dir.clone(),
        detail_item_type: Arc::new(RwLock::new(String::new())),
        detail_media_sources: Arc::new(RwLock::new(Vec::new())),
        detail_file_name: Arc::new(RwLock::new(String::new())),
        detail_season_episodes: Arc::new(RwLock::new(spec.detail_season_episodes.clone())),
        hero_slides: Arc::new(RwLock::new(Vec::new())),
        hero_index: Arc::new(RwLock::new(0)),
        home_loaded_server: Arc::new(RwLock::new(String::new())),
        calendar_cache: Arc::new(RwLock::new(Vec::new())),
        calendar_day_initialized: Arc::new(RwLock::new(false)),
        shortcuts: Arc::new(RwLock::new(ShortcutRegistry::default())),
        library_sort_default: Arc::new(RwLock::new("DateCreated".into())),
        library_sort_by_view: Arc::new(RwLock::new(HashMap::new())),
        is_admin: Arc::new(RwLock::new(false)),
        can_download: Arc::new(RwLock::new(true)),
        context_target: Arc::new(RwLock::new(ContextTarget::default())),
        update_state: Arc::new(RwLock::new(UpdateRuntimeState::default())),
        app_version: LP_VERSION.to_string(),
    };
    ctx.load_local_progress_from_disk();
    if let Ok(pb) = core.player_get_playback_prefs(json!({})) {
        if let Some(sc_map) = pb.get("shortcuts").and_then(Value::as_object) {
            if let Ok(mut reg) = ctx.shortcuts.write() {
                reg.load_overrides(sc_map);
            }
        }
    }

    let player_ctrl = PlayerController::new_standalone(&ctx, &host_ui, &overlay_ui);
    {
        let c = ctx.clone();
        let ctrl_ev = player_ctrl.clone();
        core.subscribe(move |ev| match ev.name.as_str() {
            "uhd.watchPartyState" => {
                uhd::apply_watch_party_snapshot(&c, Some(&ctrl_ev), &ev.data);
            }
            "player.interpInstall" => {
                let stage = ev.data.get("stage").and_then(Value::as_str).unwrap_or("");
                if stage == "done" {
                    ctrl_ev.refresh_interp_levels(&c);
                }
            }
            "player.arnetProgress" => {
                let stage = ev.data.get("stage").and_then(Value::as_str).unwrap_or("");
                if stage == "ready" {
                    ctrl_ev.refresh_shader_level(&c);
                }
            }
            _ => {}
        });
    }

    {
        let c = ctx.clone();
        let pc = Arc::clone(&player_ctrl);
        host_ui.window().on_close_requested(move || {
            pc.shutdown_app(&c);
            slint::CloseRequestResponse::HideWindow
        });
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(&player_ctrl);
        overlay_ui.window().on_close_requested(move || {
            pc.shutdown_app(&c);
            slint::CloseRequestResponse::HideWindow
        });
    }

    host_ui.show()?;

    let launch_spec = spec.clone();
    let launch_playback = {
        let c = ctx.clone();
        let pc = Arc::clone(&player_ctrl);
        let launched = Arc::new(std::sync::atomic::AtomicBool::new(false));
        move || {
            if launched.swap(true, std::sync::atomic::Ordering::SeqCst) {
                return;
            }
            match launch_spec.mode.as_str() {
                "item" => pc.play_item_internal_at(
                    &c,
                    launch_spec.item_id.clone(),
                    launch_spec.resume_override,
                ),
                "downloaded" => pc.play_downloaded(&c, launch_spec.download_id.clone()),
                "local_file" => pc.play_local_file(&c, launch_spec.local_path.clone()),
                "source_entry" => pc.play_source_entry(
                    &c,
                    launch_spec.entry_id.clone(),
                    launch_spec.entry_name.clone(),
                ),
                _ => {}
            }
        }
    };

    let install_on_host = |hw: &PlayerHostWindow,
                           ov_weak: slint::Weak<PlayerOverlayWindow>,
                           c_drop: AppCtx,
                           pc_drop: Arc<PlayerController>| {
        win_chrome::install_frameless_chrome(
            hw.window(),
            move |zoomed| {
                let ov_w = ov_weak.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ov) = ov_w.upgrade() {
                        ov.set_is_maximized(zoomed);
                    }
                });
            },
            move |dropped| {
                let c2 = c_drop.clone();
                let pc2 = Arc::clone(&pc_drop);
                let _ = slint::invoke_from_event_loop(move || {
                    pc2.handle_dropped_file(&c2, dropped);
                });
            },
        )
    };

    if install_on_host(
        &host_ui,
        overlay_ui.as_weak(),
        ctx.clone(),
        Arc::clone(&player_ctrl),
    ) {
        launch_playback();
    } else {
        let hw_weak = host_ui.as_weak();
        let ov_weak = overlay_ui.as_weak();
        let c_drop = ctx.clone();
        let pc_drop = Arc::clone(&player_ctrl);
        std::thread::spawn(move || {
            for _ in 0..40 {
                let (tx, rx) = std::sync::mpsc::channel();
                let hw_w = hw_weak.clone();
                let ov_w = ov_weak.clone();
                let cd = c_drop.clone();
                let pd = Arc::clone(&pc_drop);
                let lp = launch_playback.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    let done = if let Some(hw) = hw_w.upgrade() {
                        let ok = win_chrome::install_frameless_chrome(
                            hw.window(),
                            move |zoomed| {
                                let ov_w2 = ov_w.clone();
                                let _ = slint::invoke_from_event_loop(move || {
                                    if let Some(ov) = ov_w2.upgrade() {
                                        ov.set_is_maximized(zoomed);
                                    }
                                });
                            },
                            move |dropped| {
                                let c2 = cd.clone();
                                let pc2 = Arc::clone(&pd);
                                let _ = slint::invoke_from_event_loop(move || {
                                    pc2.handle_dropped_file(&c2, dropped);
                                });
                            },
                        );
                        if ok {
                            lp();
                        }
                        ok
                    } else {
                        true
                    };
                    let _ = tx.send(done);
                });
                if rx.recv().unwrap_or(true) {
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(10));
            }
        });
    }

    slint::run_event_loop()?;
    win_chrome::set_keep_awake_on_current_thread(false);
    player_ctrl.stop_for_exit(&ctx);
    core.shutdown();
    Ok(())
}

fn main() -> Result<()> {
    let _sentry_guard = telemetry::init(LP_VERSION);
    if std::env::var("LP_PERF_BENCH").is_ok() {
        return perf_bench::run();
    }
    // 将 Windows 系统定时器精度提至 1ms，让 Slint 180Hz/144Hz/120Hz 高刷帧调度不被默认 15.6ms 节流卡成 ~30fps
    let _high_res_timer = win_chrome::enable_high_res_timer();
    let core_dll = find_core_dll()?;
    let data_dir = resolve_data_dir()?;
    crate::core::metacache::init(&data_dir);
    let core = CoreClient::start(&core_dll, &data_dir, LP_VERSION)?;

    if let Some(spec_path) = parse_player_window_arg() {
        return run_player_window_mode(core, data_dir, spec_path);
    }

    let main_ui = MainWindow::new()?;
    let overlay_ui = PlayerOverlayWindow::new()?;

    let ctx = AppCtx {
        core: core.clone(),
        session: Arc::new(RwLock::new(None)),
        ui: main_ui.as_weak(),
        nav_stack: Arc::new(RwLock::new(Vec::new())),
        selected_media_source_id: Arc::new(RwLock::new(String::new())),
        selected_tracks_for_item: Arc::new(RwLock::new(String::new())),
        selected_audio_index: Arc::new(RwLock::new(None)),
        selected_sub_index: Arc::new(RwLock::new(None)),
        local_progress: Arc::new(RwLock::new(HashMap::new())),
        data_dir: data_dir.clone(),
        detail_item_type: Arc::new(RwLock::new(String::new())),
        detail_media_sources: Arc::new(RwLock::new(Vec::new())),
        detail_file_name: Arc::new(RwLock::new(String::new())),
        detail_season_episodes: Arc::new(RwLock::new(Vec::new())),
        hero_slides: Arc::new(RwLock::new(Vec::new())),
        hero_index: Arc::new(RwLock::new(0)),
        home_loaded_server: Arc::new(RwLock::new(String::new())),
        calendar_cache: Arc::new(RwLock::new(Vec::new())),
        calendar_day_initialized: Arc::new(RwLock::new(false)),
        shortcuts: Arc::new(RwLock::new(ShortcutRegistry::default())),
        library_sort_default: Arc::new(RwLock::new("DateCreated".into())),
        library_sort_by_view: Arc::new(RwLock::new(HashMap::new())),
        is_admin: Arc::new(RwLock::new(false)),
        can_download: Arc::new(RwLock::new(true)),
        context_target: Arc::new(RwLock::new(ContextTarget::default())),
        update_state: Arc::new(RwLock::new(UpdateRuntimeState::default())),
        app_version: LP_VERSION.to_string(),
    };

    ctx.load_local_progress_from_disk();
    let player_ctrl = PlayerController::new(&ctx, &overlay_ui);

    // 订阅核心层全局下行事件 & 绑定全部 Slint UI 回调
    wire::subscribe_core_events(&core, &ctx, &player_ctrl);
    wire::bind_all(&main_ui, &overlay_ui, &ctx, &player_ctrl, LP_VERSION);

    // 恢复上次记住的媒体库排序与窗口尺寸/最大化态(#38/#61 + UI_PC.md §3.3)
    let mut want_max = false;
    if let Ok(p) = core.prefs_get_prefs(json!({})) {
        ctx.load_library_sort_prefs(&p);
        main_ui.set_library_sort_by(ctx.sort_for_view("").into());
        if std::env::var("LP_START_ROUTE").is_err() {
            let ww = p.get("window_w").and_then(Value::as_i64).unwrap_or(0);
            let wh = p.get("window_h").and_then(Value::as_i64).unwrap_or(0);
            want_max = p.get("window_max").and_then(Value::as_bool).unwrap_or(false);
            if ww >= 1024 && wh >= 640 && ww <= 4096 && wh <= 2560 {
                main_ui
                    .window()
                    .set_size(LogicalSize::new(ww as f32, wh as f32));
            }
        }
    }

    // 显示无边框窗口 + 注入 Win11 圆角 / rcWork 防溢出 / 8向缩放 / 最大化态回读 / 拖放本地视频 / 任务栏大图标
    main_ui.show()?;
    main_ui.invoke_focus_root();
    {
        let install_once = |ui: &MainWindow,
                            c_drop: AppCtx,
                            pc_drop: Arc<PlayerController>,
                            want_max: bool|
         -> bool {
            let ui_weak_max = ui.as_weak();
            let ok = win_chrome::install_frameless_chrome(
                ui.window(),
                move |zoomed| {
                    let ui_w = ui_weak_max.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w.upgrade() {
                            ui.set_is_maximized(zoomed);
                        }
                    });
                },
                move |dropped| {
                    let c2 = c_drop.clone();
                    let pc2 = Arc::clone(&pc_drop);
                    let _ = slint::invoke_from_event_loop(move || {
                        pc2.handle_dropped_file(&c2, dropped);
                    });
                },
            );
            if ok && want_max {
                win_chrome::set_maximized(ui.window(), true);
                ui.set_is_maximized(true);
            }
            ok
        };
        // Slint + winit 0.30 在 run_event_loop() 触发 resumed 时才创建真实 HWND,
        // 因此 show() 立即调用可能拿不到 HWND; 若失败则在事件循环首帧补装并兜底重试。
        if !install_once(&main_ui, ctx.clone(), Arc::clone(&player_ctrl), want_max) {
            let ui_weak = main_ui.as_weak();
            let c_drop = ctx.clone();
            let pc_drop = Arc::clone(&player_ctrl);
            std::thread::spawn(move || {
                for _ in 0..40 {
                    let (tx, rx) = std::sync::mpsc::channel();
                    let uw = ui_weak.clone();
                    let cd = c_drop.clone();
                    let pd = Arc::clone(&pc_drop);
                    let _ = slint::invoke_from_event_loop(move || {
                        let done = if let Some(ui) = uw.upgrade() {
                            let ui_weak_max = ui.as_weak();
                            let ok = win_chrome::install_frameless_chrome(
                                ui.window(),
                                move |zoomed| {
                                    let ui_w = ui_weak_max.clone();
                                    let _ = slint::invoke_from_event_loop(move || {
                                        if let Some(ui) = ui_w.upgrade() {
                                            ui.set_is_maximized(zoomed);
                                        }
                                    });
                                },
                                move |dropped| {
                                    let c2 = cd.clone();
                                    let pc2 = Arc::clone(&pd);
                                    let _ = slint::invoke_from_event_loop(move || {
                                        pc2.handle_dropped_file(&c2, dropped);
                                    });
                                },
                            );
                            if ok && want_max {
                                win_chrome::set_maximized(ui.window(), true);
                                ui.set_is_maximized(win_chrome::is_maximized(ui.window()));
                            }
                            ok
                        } else {
                            true
                        };
                        let _ = tx.send(done);
                    });
                    if rx.recv().unwrap_or(true) {
                        break;
                    }
                    std::thread::sleep(std::time::Duration::from_millis(50));
                }
            });
        }
    }

    let mut initial_theme = settings::load_persisted_theme_config(&data_dir);
    match std::env::var("LP_THEME").as_deref() {
        Ok("light") => initial_theme.dark = false,
        Ok("dark") => initial_theme.dark = true,
        _ => {}
    }
    settings::apply_theme_to_ui(&main_ui, &initial_theme);

    servers::refresh_accounts(&ctx);
    settings::load(&ctx, LP_VERSION);
    search::load_history(&ctx);

    // 离线下载实时进度轮询（Go 核心层按设计不主动推送 download.progress，前端在下载页停留时 800ms 轮询）
    {
        let c = ctx.clone();
        std::thread::spawn(move || loop {
            std::thread::sleep(std::time::Duration::from_millis(800));
            let ui_weak = c.ui.clone();
            let c2 = c.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ui) = ui_weak.upgrade() {
                    if !ui.get_playing_active() {
                        settings::flush_pending_update_offer(&c2);
                        if ui.get_current_route().as_str() == "downloads" {
                            downloads::refresh(&c2);
                        }
                    }
                }
            });
        });
    }

    // 自动轮播首页 Hero(每 6 秒切换一次；任意手动切页立即重新计时，仅在首页且未悬停/未播放时触发)
    home::start_hero_auto_advance(ctx.clone());

    // 启动延迟自动检查更新（遵循 prefs.getUpdateSettings.auto_check，默认 false，播放中延后提示）
    if std::env::var("LP_START_ROUTE").is_err() {
        settings::startup_auto_check(ctx.clone());
    }

    // 自检/截图模式支持直接跳转到任意路由并导出真实 GPU 渲染帧
    if let Ok(route) = std::env::var("LP_START_ROUTE") {
        let c = ctx.clone();
        let snap_out = std::env::var("LP_SNAP_OUT").ok();
        std::thread::spawn(move || {
            for _ in 0..30 {
                if c.current_session().is_some()
                    || route == "servers"
                    || route == "settings"
                    || route == "plugins"
                    || route == "downloads"
                {
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(100));
            }
            if let Some(item_id) = route.strip_prefix("detail:") {
                detail::open(&c, item_id.to_string(), "home");
            } else if let Some(lib_id) = route.strip_prefix("lib:") {
                c.navigate("library");
                library::load_views_only(&c);
                std::thread::sleep(std::time::Duration::from_millis(250));
                library::open_view(&c, lib_id.to_string(), "DateCreated".into());
            } else if let Some(tab_idx) = route.strip_prefix("settings:") {
                c.navigate("settings");
                settings::load(&c, LP_VERSION);
                if let Ok(idx) = tab_idx.parse::<i32>() {
                    let ui_w = c.ui.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ui) = ui_w.upgrade() {
                            ui.set_settings_active_tab(idx);
                        }
                    });
                }
            } else {
                let target_route = if route == "rankings" {
                    "discover"
                } else {
                    route.as_str()
                };
                c.navigate(target_route);
                match target_route {
                    "library" => library::open_overview(&c),
                    "discover" => favorites::load_rankings(&c, false),
                    "favorites" => favorites::load_favorites(&c),
                    "calendar" => favorites::load_calendar(&c),
                    "aggregate" => favorites::load_aggregate(&c),
                    "search" => search::load_history(&c),
                    "downloads" => downloads::refresh(&c),
                    "plugins" => plugins::refresh(&c),
                    "servers" => servers::refresh_accounts_silent(&c),
                    "settings" => settings::load(&c, LP_VERSION),
                    _ => home::load(&c),
                }
            }
            if let Some(out_path) = snap_out {
                std::thread::sleep(std::time::Duration::from_millis(2600));
                let ui_weak = c.ui.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        if let Ok(buf) = ui.window().take_snapshot() {
                            let _ = image::save_buffer(
                                &out_path,
                                buf.as_bytes(),
                                buf.width(),
                                buf.height(),
                                image::ColorType::Rgba8,
                            );
                        }
                    }
                    let _ = slint::quit_event_loop();
                });
            }
        });
    }

    slint::run_event_loop()?;

    // 退出前记忆窗口几何(滤掉 -32000 最小化哨兵) + 停播落盘进度 + 核心层安全落盘(UI_PC.md §3.5)
    if let Some((w, h, maxed)) = win_chrome::read_window_memory(main_ui.window()) {
        let _ = core.prefs_set_prefs(json!({
            "window_w": w,
            "window_h": h,
            "window_max": maxed,
        }));
    }
    win_chrome::set_keep_awake_on_current_thread(false);
    player_ctrl.stop_for_exit(&ctx);
    core.shutdown();
    Ok(())
}
