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
    localmedia, player::PlayerController, plugins, search, servers, settings, uhd,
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

    // 订阅核心层全局下行事件(data.invalidate / download.progress / player.interpInstall)
    {
        let c = ctx.clone();
        let ctrl_ev = player_ctrl.clone();
        core.subscribe(move |ev| match ev.name.as_str() {
            "data.invalidate" => {
                let scope = ev.data.get("scope").and_then(Value::as_str).unwrap_or("all");
                c.clear_caches();
                match scope {
                    "accounts" => servers::refresh_accounts_silent(&c),
                    "library" => {
                        c.invalidate_home_views_cache();
                        library::load_views_only_force(&c);
                        home::load_force(&c);
                    }
                    "all" => {
                        c.invalidate_home_views_cache();
                        servers::refresh_accounts_silent(&c);
                        home::load_force(&c);
                    }
                    _ => {}
                }
            }
            "cloudsync.status" => {
                settings::apply_cloudsync_event(&c, &ev.data);
            }
            "localmedia.scanProgress" => {
                localmedia::handle_scan_progress_event(&c, &ev.data);
            }
            "localmedia.scanFinished" => {
                localmedia::handle_scan_finished_event(&c, &ev.data);
            }
            "download.progress" => {
                let ui_weak = c.ui.clone();
                let c2 = c.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        if ui.get_current_route().as_str() == "downloads" {
                            downloads::refresh(&c2);
                        }
                    }
                });
            }
            "uhd.speedTestProgress" => {
                uhd::handle_speed_progress_event(&c, &ev.data);
            }
            "prefs.asrDownloadProgress" => {
                settings::handle_asr_download_progress(&c, &ev.data);
            }
            "uhd.watchPartyState" => {
                uhd::apply_watch_party_snapshot(&c, Some(&ctrl_ev), &ev.data);
            }
            "uhd.watchPartyError" => {
                let msg = ev
                    .data
                    .get("message")
                    .and_then(Value::as_str)
                    .unwrap_or("同看同步异常");
                c.toast(format!("同看提示：{msg}"), true);
            }
            "player.interpInstall" => {
                let stage = ev.data.get("stage").and_then(Value::as_str).unwrap_or("");
                let msg = match stage {
                    "download" => {
                        let done = ev.data.get("done").and_then(Value::as_f64).unwrap_or(0.0);
                        let total = ev.data.get("total").and_then(Value::as_f64).unwrap_or(0.0);
                        if total > 0.0 {
                            let pct = (done / total * 100.0).clamp(0.0, 100.0);
                            format!(
                                "正在下载补帧组件：{pct:.0}%（{:.1} MB / {:.1} MB）",
                                done / 1_048_576.0,
                                total / 1_048_576.0
                            )
                        } else {
                            "正在下载补帧组件...".to_string()
                        }
                    }
                    "extract" => "下载完成，正在解压 N 卡加速包（约 1~2 分钟）...".to_string(),
                    "prepare" => {
                        let step = ev.data.get("step").and_then(Value::as_i64).unwrap_or(0);
                        let steps = ev.data.get("steps").and_then(Value::as_i64).unwrap_or(4);
                        let algo = ev.data.get("algo").and_then(Value::as_str).unwrap_or("");
                        let height = ev.data.get("height").and_then(Value::as_i64).unwrap_or(0);
                        if !algo.is_empty() && height > 0 {
                            format!("正在预建 TensorRT 引擎（{step}/{steps} · {algo} {height}p），请稍候...")
                        } else {
                            format!("正在预建 TensorRT 引擎（{step}/{steps}），请稍候...")
                        }
                    }
                    "done" | "error" => String::new(),
                    _ => String::new(),
                };
                let ui_weak = c.ui.clone();
                let is_done = stage == "done" || stage == "error";
                let is_preparing = stage == "prepare";
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_interp_progress(msg.into());
                        if is_preparing {
                            ui.set_pref_interp_trt_preparing(true);
                        } else if is_done {
                            ui.set_pref_interp_installing(false);
                            ui.set_pref_interp_trt_preparing(false);
                        }
                    }
                });
                if is_done {
                    settings::refresh_interp(&c);
                }
            }
            "player.arnetProgress" => {
                let stage = ev.data.get("stage").and_then(Value::as_str).unwrap_or("");
                let raw_msg = ev
                    .data
                    .get("message")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                let done = ev.data.get("done").and_then(Value::as_i64).unwrap_or(0);
                let total = ev.data.get("total").and_then(Value::as_i64).unwrap_or(0);
                let display_msg = if !raw_msg.is_empty() {
                    raw_msg.clone()
                } else {
                    match stage {
                        "downloading" => {
                            if total > 0 {
                                let pct = (done * 100 / total).clamp(0, 100);
                                format!("正在下载 {pct}%")
                            } else {
                                "正在下载 ARNet 模型…".to_string()
                            }
                        }
                        "compiling" => "正在编译着色器，请稍候…".to_string(),
                        _ => String::new(),
                    }
                };
                let is_terminal = stage == "ready" || stage == "failed";
                let ui_weak = c.ui.clone();
                let progress_ui = if is_terminal { String::new() } else { display_msg };
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ui) = ui_weak.upgrade() {
                        ui.set_pref_arnet_busy(!is_terminal);
                        ui.set_pref_arnet_progress(progress_ui.into());
                    }
                });
                match stage {
                    "compiling" => {
                        settings::refresh_arnet(&c);
                    }
                    "ready" => {
                        settings::refresh_arnet(&c);
                        settings::refresh_shaders(&c);
                        ctrl_ev.refresh_shader_level(&c);
                        c.toast("ARNet 档位下载并预编译完成，可立即启用", false);
                    }
                    "failed" => {
                        settings::refresh_arnet(&c);
                        settings::refresh_shaders(&c);
                        let err_toast = if raw_msg.is_empty() {
                            "ARNet 下载或编译失败".to_string()
                        } else {
                            format!("ARNet 准备失败：{raw_msg}")
                        };
                        c.toast(err_toast, true);
                    }
                    _ => {}
                }
            }
            _ => {}
        });
    }

    // 无边框窗口原生控制回调
    {
        let ui_weak = main_ui.as_weak();
        main_ui.on_window_drag(move || {
            if let Some(ui) = ui_weak.upgrade() {
                win_chrome::begin_drag(ui.window());
            }
        });
    }
    {
        let ui_weak = main_ui.as_weak();
        main_ui.on_window_minimize(move || {
            if let Some(ui) = ui_weak.upgrade() {
                win_chrome::minimize(ui.window());
            }
        });
    }
    {
        let ui_weak = main_ui.as_weak();
        main_ui.on_window_toggle_maximize(move || {
            if let Some(ui) = ui_weak.upgrade() {
                let maxed = win_chrome::toggle_maximize(ui.window());
                ui.set_is_maximized(maxed);
            }
        });
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(&player_ctrl);
        main_ui.on_window_close(move || {
            pc.shutdown_app(&c);
        });
    }
    // 统一接管主窗口与播放浮层的系统关闭请求（Alt+F4 / 任务栏右键关闭 / WM_CLOSE），
    // 确保任意入口关闭都同步清理播放浮层与视频层并干净退出，绝不留下孤立按钮或后台声音。
    {
        let c = ctx.clone();
        let pc = Arc::clone(&player_ctrl);
        main_ui.window().on_close_requested(move || {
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

    // 全局快捷键 & 右键菜单 & Ctrl+K 快捷搜索
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        let refresh_current_route = move |c: &AppCtx, ui_weak: &slint::Weak<MainWindow>| {
            let route = ui_weak
                .upgrade()
                .map(|u| u.get_current_route().to_string())
                .unwrap_or_else(|| "home".into());
            match route.as_str() {
                "home" => home::load_force(c),
                "library" => {
                    library::open_overview(c);
                    localmedia::sync_active_source_state(c);
                }
                "discover" => favorites::load_rankings(c, true),
                "favorites" => favorites::load_favorites(c),
                "calendar" => favorites::load_calendar(c),
                "aggregate" => favorites::load_aggregate(c),
                "downloads" => downloads::refresh(c),
                "plugins" => plugins::refresh(c),
                "servers" => {
                    servers::refresh_accounts(c);
                    localmedia::load_cloud_drivers(c);
                }
                "uhd" => uhd::load_account_panel(c),
                "settings" => settings::load(c, LP_VERSION),
                _ => {}
            }
            c.toast("已刷新当前页面", false);
        };
        let go_back_route = move |c: &AppCtx, ui_weak: &slint::Weak<MainWindow>| {
            let (route, in_person) = ui_weak
                .upgrade()
                .map(|u| (u.get_current_route().to_string(), u.get_search_person_mode()))
                .unwrap_or_default();
            if route == "detail" {
                detail::go_back(c);
            } else if route == "search" && in_person {
                search::clear_person_mode(c);
            } else {
                c.go_back();
            }
        };

        let c_gs = c.clone();
        let ui_gs = ui_weak.clone();
        main_ui.on_global_shortcut(move |combo| match combo.as_str() {
            "f5" => refresh_current_route(&c_gs, &ui_gs),
            "alt+left" => go_back_route(&c_gs, &ui_gs),
            _ => {}
        });

        // 统一键盘分发：
        // 1) 播放态若 Win32 焦点落在主窗（Alt+Tab / 任务栏点击 / 拖窗后），无缝转交播放快捷键
        // 2) 非播放态走 ShortcutRegistry 动态查表（含用户改键 + Ctrl 控制码 / 全角标点兼容）
        let c_dk = c.clone();
        let ui_dk = ui_weak.clone();
        let pc_dk = Arc::clone(&player_ctrl);
        main_ui.on_dispatch_key(move |text, ctrl_mod, alt_mod, shift_mod, meta_mod| {
            if pc_dk.is_playing() {
                return pc_dk.dispatch_shortcut_key(
                    &c_dk,
                    text.as_str(),
                    ctrl_mod,
                    alt_mod,
                    shift_mod,
                    meta_mod,
                );
            }
            let Some(combo) =
                shortcuts::combo_from_slint_key(text.as_str(), ctrl_mod, alt_mod, shift_mod, meta_mod)
            else {
                return false;
            };
            let cmd = c_dk
                .shortcuts
                .read()
                .ok()
                .and_then(|reg| reg.resolve_command("global", &combo));
            let Some(cmd) = cmd else {
                return false;
            };
            let Some(ui) = ui_dk.upgrade() else {
                return false;
            };
            match cmd {
                "global.search" => ui.set_quick_search_open(!ui.get_quick_search_open()),
                "global.refresh" => refresh_current_route(&c_dk, &ui_dk),
                "global.back" => go_back_route(&c_dk, &ui_dk),
                "global.theme" => {
                    let next = !ui.get_dark_theme();
                    settings::set_dark_theme(&c_dk, next);
                }
                "global.hints" => ui.set_key_hints_open(!ui.get_key_hints_open()),
                "global.help" => ui.set_shortcuts_help_open(!ui.get_shortcuts_help_open()),
                "nav.1" => ui.invoke_navigate("home".into()),
                "nav.2" => ui.invoke_navigate("library".into()),
                "nav.3" => ui.invoke_navigate("discover".into()),
                "nav.4" => ui.invoke_navigate("downloads".into()),
                "nav.5" => ui.invoke_navigate("plugins".into()),
                "nav.6" => ui.invoke_navigate("servers".into()),
                "nav.7" => ui.invoke_navigate("settings".into()),
                _ => return false,
            }
            true
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_open_context_menu(move |kind, id, title, x, y, blocked| {
            c.open_context_menu(&kind, id.into(), title.into(), x, y, blocked);
        });
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(&player_ctrl);
        main_ui.on_run_context_action(move |act| {
            let c2 = c.clone();
            let pc2 = Arc::clone(&pc);
            c.run_context_action(&act, move |item_id| pc2.play_item(&c2, item_id));
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_quick_search_edited(move |q| search::quick_search(&c, q.into()));
    }
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_quick_search_submit(move |q| {
            let q_str = q.to_string();
            if let Some(ui) = ui_weak.upgrade() {
                ui.set_search_query(q_str.clone().into());
            }
            c.navigate("search");
            search::run(&c, q_str, "all".into());
        });
    }

    // 导航路由：先切路由让顶栏滑块丝滑过渡，90ms 后再在后台拉取页面数据避免帧卡顿
    {
        let c = ctx.clone();
        let ui_weak = main_ui.as_weak();
        main_ui.on_navigate(move |route| {
            let r = route.to_string();
            let already_on = ui_weak
                .upgrade()
                .map(|u| u.get_current_route().as_str() == r.as_str())
                .unwrap_or(false);
            if already_on {
                return;
            }
            c.navigate(&r);
            // 切回首页 0ms 秒显：若当前服首页已加载则直接恢复视图，绝不重复加载整页与重新解码图片
            if r == "home" {
                home::ensure_loaded(&c);
                return;
            }
            let c_bg = c.clone();
            let ui_chk = ui_weak.clone();
            std::thread::spawn(move || {
                std::thread::sleep(std::time::Duration::from_millis(90));
                let c_run = c_bg.clone();
                let r_run = r.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    let still_on = ui_chk
                        .upgrade()
                        .map(|u| u.get_current_route().as_str() == r_run.as_str())
                        .unwrap_or(false);
                    if !still_on {
                        return;
                    }
                    match r_run.as_str() {
                        "home" => home::ensure_loaded(&c_run),
                        "library" => {
                            library::open_overview(&c_run);
                            localmedia::sync_active_source_state(&c_run);
                        }
                        "discover" => favorites::load_rankings(&c_run, false),
                        "favorites" => favorites::load_favorites(&c_run),
                        "calendar" => favorites::load_calendar(&c_run),
                        "aggregate" => favorites::load_aggregate(&c_run),
                        "search" => search::load_history(&c_run),
                        "downloads" => downloads::refresh(&c_run),
                        "plugins" => plugins::refresh(&c_run),
                        "uhd" => {
                            let tab = ui_chk
                                .upgrade()
                                .map(|u| u.get_uhd_active_tab())
                                .unwrap_or(0);
                            match tab {
                                0 => uhd::load_account_panel(&c_run),
                                1 => uhd::load_library_prefs(&c_run),
                                2 => uhd::load_speed_panel(&c_run),
                                _ => uhd::refresh_watch_party(&c_run),
                            }
                        }
                        "servers" => {
                            servers::refresh_accounts_silent(&c_run);
                            localmedia::load_cloud_drivers(&c_run);
                        }
                        "settings" => settings::load(&c_run, LP_VERSION),
                        _ => {}
                    }
                });
            });
        });
    }

    // 首页 Hero 轮播 & 跳转
    {
        let c = ctx.clone();
        main_ui.on_hero_prev(move || home::step_hero(&c, -1));
    }
    {
        let c = ctx.clone();
        main_ui.on_hero_next(move || home::step_hero(&c, 1));
    }
    {
        let c = ctx.clone();
        main_ui.on_hero_select(move |i| home::select_side_hero(&c, i));
    }
    {
        main_ui.on_home_scrolling_changed(move |scrolling| {
            core::images::set_scrolling(scrolling);
        });
    }
    {
        let c = ctx.clone();
        main_ui.on_refresh_home(move || home::load_force(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_open_library_from_home(move |id| {
            let pid: String = id.into();
            let sort = c.sort_for_view(&pid);
            c.navigate("library");
            library::open_view(&c, pid, sort);
        });
    }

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
            servers::save_edit_server(&c, sid.into(), n.into(), u.into(), p.into(), rm.into(), tls);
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

    // 本地刮削、网盘登录、多空间切换、未识别与 TMDB 重识别
    {
        let c = ctx.clone();
        main_ui.on_pick_local_source_folder(move || localmedia::pick_local_source_folder(&c));
    }
    {
        let c = ctx.clone();
        main_ui.on_add_local_source(move |p, n, sc, r| {
            localmedia::add_local_source(&c, p.into(), n.into(), sc, r.into());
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
        main_ui.on_save_scrape_config(move |sid, en, r, dv| {
            localmedia::save_source_scrape_config(&c, sid.into(), en, r.into(), dv.into());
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
        main_ui.on_play_source_entry(move |id, n| {
            localmedia::play_source_entry(&c, id.into(), n.into());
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
        let pc = Arc::clone(&player_ctrl);
        main_ui.on_play_local_file(move |p| pc.play_local_file(&c, p.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_reset_local_progress(move |p| library::reset_local_progress(&c, p.into()));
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
        let pc = Arc::clone(&player_ctrl);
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
        let pc = Arc::clone(&player_ctrl);
        main_ui.on_play_item(move |id| pc.play_item(&c, id.into()));
    }
    {
        let c = ctx.clone();
        let pc = Arc::clone(&player_ctrl);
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
        let c = ctx.clone();
        main_ui.on_open_person(move |id, name| search::open_person_works(&c, id.into(), name.into()));
    }
    {
        let c = ctx.clone();
        main_ui.on_search(move |q, t| search::run(&c, q.into(), t.into()));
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
        main_ui.on_refresh_diagnostics(move || settings::load(&c, LP_VERSION));
    }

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
                let target_route = if route == "rankings" { "discover" } else { route.as_str() };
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
