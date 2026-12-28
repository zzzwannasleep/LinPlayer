use std::sync::{LazyLock, Mutex};

mod cloud;
mod rematch;
mod scan;
mod sources;

pub use cloud::{
    cancel_cloud_qr, load_cloud_drivers, login_cloud_cookie, login_cloud_password, login_cloud_sms,
    login_cloud_token, open_cloud_web_login, open_spaces_modal, paste_clipboard_to_cookie,
    send_cloud_sms, set_cloud_space, start_cloud_qr,
};
pub use rematch::{
    ai_recognize_unmatched, apply_tmdb_match, load_scraper_settings, load_unmatched_page,
    open_rematch_modal, open_unmatched_panel, refresh_scraper_rules, save_scraper_settings,
    search_tmdb_match,
};
pub use scan::{
    cancel_scan, handle_scan_finished_event, handle_scan_progress_event, load_source_dir,
    refresh_current_source_dir, set_library_view_mode, source_dir_up, start_scan,
    sync_active_source_state,
};
pub use sources::{
    add_local_source, open_active_scrape_modal, open_source_scrape_modal, pick_local_add_subroot,
    pick_local_source_folder, remove_local_add_subroot, save_source_scrape_config,
    scrape_picker_add_root, scrape_picker_enter, scrape_picker_remove_root,
    scrape_picker_select_current, scrape_picker_up,
};

pub(super) static SOURCE_DIR_STACK: LazyLock<Mutex<Vec<(String, String)>>> =
    LazyLock::new(|| Mutex::new(Vec::new()));
pub(super) static LAST_SEEN_MATCHED: LazyLock<Mutex<i32>> = LazyLock::new(|| Mutex::new(-1));

pub(super) fn format_bytes(size: i64) -> String {
    if size <= 0 {
        return String::new();
    }
    let f = size as f64;
    if f >= 1_073_741_824.0 {
        format!("{:.2} GB", f / 1_073_741_824.0)
    } else if f >= 1_048_576.0 {
        format!("{:.1} MB", f / 1_048_576.0)
    } else {
        format!("{:.0} KB", (f / 1024.0).max(1.0))
    }
}
