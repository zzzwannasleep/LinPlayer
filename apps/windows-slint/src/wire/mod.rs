use std::sync::Arc;

use crate::core::CoreClient;
use crate::pages::{AppCtx, player::PlayerController};
use crate::{MainWindow, PlayerOverlayWindow};

mod detail;
mod events;
mod library;
mod localmedia;
mod nav;
mod servers;
mod settings;

pub fn subscribe_core_events(
    core: &CoreClient,
    ctx: &AppCtx,
    player_ctrl: &Arc<PlayerController>,
) {
    events::subscribe_core_events(core, ctx, player_ctrl);
}

pub fn bind_all(
    main_ui: &MainWindow,
    overlay_ui: &PlayerOverlayWindow,
    ctx: &AppCtx,
    player_ctrl: &Arc<PlayerController>,
    app_version: &'static str,
) {
    nav::bind(main_ui, overlay_ui, ctx, player_ctrl, app_version);
    servers::bind(main_ui, ctx, player_ctrl);
    localmedia::bind(main_ui, ctx, player_ctrl);
    library::bind(main_ui, ctx, player_ctrl);
    detail::bind(main_ui, ctx, player_ctrl);
    settings::bind(main_ui, ctx, app_version);
}
