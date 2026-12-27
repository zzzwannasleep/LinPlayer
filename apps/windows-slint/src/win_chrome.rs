use std::collections::{HashMap, HashSet};
use std::ffi::OsString;
use std::os::windows::ffi::{OsStrExt, OsStringExt};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use raw_window_handle::{HasWindowHandle, RawWindowHandle};
use windows::Win32::Foundation::{BOOL, HANDLE, HINSTANCE, HWND, LPARAM, LRESULT, POINT, RECT, WPARAM};
use windows::Win32::Graphics::Dwm::{
    DWMWA_BORDER_COLOR, DWMWA_COLOR_NONE, DWMWA_USE_IMMERSIVE_DARK_MODE,
    DWMWA_WINDOW_CORNER_PREFERENCE, DWMWCP_DONOTROUND, DWMWCP_ROUND, DwmSetWindowAttribute,
};
use windows::Win32::Graphics::Gdi::{
    ClientToScreen, DEVMODEW, ENUM_CURRENT_SETTINGS, EnumDisplaySettingsW, GetMonitorInfoW,
    MONITOR_DEFAULTTONEAREST, MONITORINFO, MONITORINFOEXW, MonitorFromWindow, ScreenToClient,
};
use windows::Win32::Media::{timeBeginPeriod, timeEndPeriod};
use windows::Win32::System::Com::{
    CLSCTX_ALL, COINIT_APARTMENTTHREADED, CoCreateInstance, CoInitializeEx, CoTaskMemFree,
    CoUninitialize,
};
use windows::Win32::System::DataExchange::{
    CloseClipboard, EmptyClipboard, GetClipboardData, OpenClipboard, SetClipboardData,
};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::System::Memory::{GMEM_MOVEABLE, GlobalAlloc, GlobalLock, GlobalUnlock};
use windows::Win32::System::Power::{
    ES_CONTINUOUS, ES_DISPLAY_REQUIRED, ES_SYSTEM_REQUIRED, SetThreadExecutionState,
};
use windows::Win32::System::SystemInformation::{GetLocalTime, GetSystemTime};
use windows::Win32::UI::Input::KeyboardAndMouse::{GetDoubleClickTime, ReleaseCapture, SetFocus};
use windows::Win32::UI::Shell::Common::COMDLG_FILTERSPEC;
use windows::Win32::UI::Shell::{
    DragAcceptFiles, DragFinish, DragQueryFileW, FOS_FILEMUSTEXIST, FOS_FORCEFILESYSTEM,
    FOS_OVERWRITEPROMPT, FOS_PICKFOLDERS, FileOpenDialog, FileSaveDialog, HDROP,
    IFileOpenDialog, IFileSaveDialog, SIGDN_FILESYSPATH, ShellExecuteW,
};
use windows::Win32::UI::WindowsAndMessaging::{
    CallWindowProcW, GWLP_HWNDPARENT, GWLP_WNDPROC, GetClientRect, GetCursorPos,
    GetForegroundWindow, GetSystemMetrics, GetWindowRect, HTBOTTOM, HTBOTTOMLEFT, HTBOTTOMRIGHT,
    HTCAPTION, HTLEFT, HTRIGHT, HTTOP, HTTOPLEFT, HTTOPRIGHT, HWND_NOTOPMOST, ICON_BIG, ICON_SMALL,
    IMAGE_ICON, IsIconic, IsWindowVisible, IsZoomed, LR_DEFAULTCOLOR, LR_SHARED,
    LoadImageW, MINMAXINFO, PostMessageW, SC_MAXIMIZE, SC_MINIMIZE, SC_RESTORE, SM_CXDOUBLECLK,
    SM_CXICON, SM_CXSMICON, SM_CYDOUBLECLK, SM_CYICON, SM_CYSMICON, SPI_GETWHEELSCROLLLINES,
    SW_HIDE, SW_SHOWNOACTIVATE, SW_SHOWNORMAL, SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE,
    SWP_NOZORDER, SendMessageW, SetForegroundWindow, SetWindowLongPtrW, SetWindowPos, ShowWindow,
    SystemParametersInfoW, WM_DROPFILES, WM_EXITSIZEMOVE, WM_GETMINMAXINFO,
    WM_LBUTTONUP, WM_MOUSEMOVE, WM_MOUSEWHEEL, WM_MOVE, WM_NCACTIVATE, WM_NCHITTEST,
    WM_NCLBUTTONDOWN, WM_SETICON, WM_SIZE, WM_SYSCOMMAND, WM_WINDOWPOSCHANGED, WNDPROC,
};
use windows::core::{PCWSTR, w};

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum DroppedFile {
    Video(String),
    Subtitle(String),
    Danmaku(String),
}

type MaxStateCb = Arc<dyn Fn(bool) + Send + Sync>;
type DropFileCb = Arc<dyn Fn(DroppedFile) + Send + Sync>;

static ORIG_WNDPROCS: OnceLock<Mutex<HashMap<isize, isize>>> = OnceLock::new();
static MAX_CALLBACKS: OnceLock<Mutex<HashMap<isize, MaxStateCb>>> = OnceLock::new();
static LAST_ZOOMED: OnceLock<Mutex<HashMap<isize, bool>>> = OnceLock::new();
static DROP_CALLBACKS: OnceLock<Mutex<HashMap<isize, DropFileCb>>> = OnceLock::new();
static WAS_MAX_BEFORE_FS: OnceLock<Mutex<HashMap<isize, bool>>> = OnceLock::new();
static LAST_DRAG_CLICK: OnceLock<Mutex<HashMap<isize, (Instant, i32, i32)>>> = OnceLock::new();
static CAPTION_DRAG_ACTIVE: OnceLock<Mutex<HashSet<isize>>> = OnceLock::new();
static KEEP_AWAKE_ACTIVE: AtomicBool = AtomicBool::new(false);
static LAST_DARK_THEME: AtomicBool = AtomicBool::new(true);

/// 主窗口 HWND -> (播放浮层 HWND, 原生视频宿主 HWND)，用于锁步几何同步与最小化隐藏。
static PLAYER_OVERLAY_LINKS: OnceLock<Mutex<HashMap<isize, (isize, isize)>>> = OnceLock::new();
/// 播放浮层 HWND -> 主窗口 HWND，用于把浮层边缘拖拽缩放与窗口拖动转发到主窗口。
static OVERLAY_OWNERS: OnceLock<Mutex<HashMap<isize, isize>>> = OnceLock::new();

/// 把播放覆盖窗绑定为主窗口的 Win32 Owned Popup（非全局 TOPMOST）：
/// - 系统保证覆盖窗始终位于主窗口与视频子窗上方；
/// - 绝不盖住 Windows 任务栏和其他软件窗口；
/// - 主窗口拖动/缩放/最小化时通过 WM_WINDOWPOSCHANGED 零延迟锁步跟随。
pub fn attach_player_overlay(
    parent_win: &slint::Window,
    ov_win: &slint::Window,
    video_hwnd: isize,
) {
    let (Some(parent_hwnd), Some(ov_hwnd)) = (hwnd_of(parent_win), hwnd_of(ov_win)) else {
        return;
    };
    let pk = parent_hwnd.0 as isize;
    let ok = ov_hwnd.0 as isize;
    unsafe {
        let _ = SetWindowLongPtrW(ov_hwnd, GWLP_HWNDPARENT, pk);
        let _ = SetWindowPos(
            ov_hwnd,
            HWND_NOTOPMOST,
            0,
            0,
            0,
            0,
            SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE,
        );
    }
    if let Ok(mut g) = PLAYER_OVERLAY_LINKS
        .get_or_init(|| Mutex::new(HashMap::new()))
        .lock()
    {
        g.insert(pk, (ok, video_hwnd));
    }
    if let Ok(mut g) = OVERLAY_OWNERS
        .get_or_init(|| Mutex::new(HashMap::new()))
        .lock()
    {
        g.insert(ok, pk);
    }
    unsafe {
        sync_linked_overlay(parent_hwnd);
    }
}

/// 将 Win32 键盘焦点切到指定窗口（用于播放态聚焦覆盖窗、退播交回主窗）。
pub fn focus_window(window: &slint::Window) {
    let Some(hwnd) = hwnd_of(window) else {
        return;
    };
    unsafe {
        let _ = SetForegroundWindow(hwnd);
        let _ = SetFocus(hwnd);
    }
}

pub fn detach_player_overlay(parent_win: &slint::Window) {
    let Some(parent_hwnd) = hwnd_of(parent_win) else {
        return;
    };
    let pk = parent_hwnd.0 as isize;
    let removed = PLAYER_OVERLAY_LINKS
        .get()
        .and_then(|m| m.lock().ok())
        .and_then(|mut g| g.remove(&pk));
    if let Some((ok, _)) = removed {
        if let Ok(mut g) = OVERLAY_OWNERS
            .get_or_init(|| Mutex::new(HashMap::new()))
            .lock()
        {
            g.remove(&ok);
        }
    }
}

/// 判断主窗口或其已绑定的播放覆盖窗当前是否处于前台且未最小化（后台线程可安全调用）。
pub fn is_player_window_foreground(parent_hwnd: isize) -> bool {
    if parent_hwnd == 0 {
        return false;
    }
    let ph = HWND(parent_hwnd as *mut std::ffi::c_void);
    let ov_raw = PLAYER_OVERLAY_LINKS
        .get()
        .and_then(|m| m.lock().ok())
        .and_then(|g| g.get(&parent_hwnd).map(|(o, _)| *o))
        .unwrap_or(0);
    unsafe {
        if IsIconic(ph).as_bool() {
            return false;
        }
        let fg = GetForegroundWindow();
        fg == ph || (ov_raw != 0 && fg.0 as isize == ov_raw)
    }
}

unsafe fn sync_linked_overlay(parent_hwnd: HWND) {
    let pk = parent_hwnd.0 as isize;
    let link = PLAYER_OVERLAY_LINKS
        .get()
        .and_then(|m| m.lock().ok())
        .and_then(|g| g.get(&pk).copied());
    let Some((ov_raw, vid_raw)) = link else {
        return;
    };
    let ov_hwnd = HWND(ov_raw as *mut std::ffi::c_void);
    unsafe {
        if IsIconic(parent_hwnd).as_bool() {
            if IsWindowVisible(ov_hwnd).as_bool() {
                let _ = ShowWindow(ov_hwnd, SW_HIDE);
            }
            return;
        }
        let mut rc = RECT::default();
        if GetClientRect(parent_hwnd, &mut rc).is_err() {
            return;
        }
        let w = (rc.right - rc.left).max(1);
        let h = (rc.bottom - rc.top).max(1);
        if vid_raw != 0 {
            let _ = SetWindowPos(
                HWND(vid_raw as *mut std::ffi::c_void),
                None,
                0,
                0,
                w,
                h,
                SWP_NOZORDER | SWP_NOACTIVATE,
            );
        }
        let mut tl = POINT {
            x: rc.left,
            y: rc.top,
        };
        let mut br = POINT {
            x: rc.right,
            y: rc.bottom,
        };
        if ClientToScreen(parent_hwnd, &mut tl).as_bool()
            && ClientToScreen(parent_hwnd, &mut br).as_bool()
        {
            let sw = (br.x - tl.x).max(1);
            let sh = (br.y - tl.y).max(1);
            let _ = SetWindowPos(
                ov_hwnd,
                None,
                tl.x,
                tl.y,
                sw,
                sh,
                SWP_NOZORDER | SWP_NOACTIVATE,
            );
            if !IsWindowVisible(ov_hwnd).as_bool() {
                let _ = ShowWindow(ov_hwnd, SW_SHOWNOACTIVATE);
            }
        }
    }
}

/// 从播放覆盖窗发起主窗口拖拽：先释放覆盖窗指针抓手并补发抬起事件，再启动主窗原生标题栏拖拽。
pub fn begin_drag_from_overlay(main_win: &slint::Window, ov_win: &slint::Window) {
    if let Some(ov_hwnd) = hwnd_of(ov_win) {
        unsafe {
            let _ = ReleaseCapture();
            let mut pt = POINT::default();
            let _ = GetCursorPos(&mut pt);
            let _ = ScreenToClient(ov_hwnd, &mut pt);
            let lp = pack_screen_lparam(pt.x, pt.y);
            let _ = PostMessageW(ov_hwnd, WM_LBUTTONUP, WPARAM(0), lp);
        }
    }
    begin_drag(main_win);
}

fn is_rect_fullscreen(hwnd: HWND) -> bool {
    let mut rc = RECT::default();
    if unsafe { GetWindowRect(hwnd, &mut rc).is_err() } {
        return false;
    }
    let mon = unsafe { MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST) };
    let mut mi = MONITORINFO {
        cbSize: std::mem::size_of::<MONITORINFO>() as u32,
        ..Default::default()
    };
    if !unsafe { GetMonitorInfoW(mon, &mut mi).as_bool() } {
        return false;
    }
    let m = mi.rcMonitor;
    rc.left <= m.left && rc.top <= m.top && rc.right >= m.right && rc.bottom >= m.bottom
}

/// 将 Windows 系统定时器精度提高到 1ms（默认 15.625ms 会把 Slint 高刷 180Hz/5ms 帧调度节流成 ~30-60fps），
/// 退出时通过 Drop 自动调用 `timeEndPeriod(1)` 归还系统功耗。
pub struct HighResTimerGuard {
    active: bool,
}

impl Drop for HighResTimerGuard {
    fn drop(&mut self) {
        if self.active {
            unsafe {
                let _ = timeEndPeriod(1);
            }
        }
    }
}

pub fn enable_high_res_timer() -> HighResTimerGuard {
    let ok = unsafe { timeBeginPeriod(1) == 0 };
    HighResTimerGuard { active: ok }
}

fn mark_caption_drag(key: isize) {
    if let Ok(mut g) = CAPTION_DRAG_ACTIVE
        .get_or_init(|| Mutex::new(HashSet::new()))
        .lock()
    {
        g.insert(key);
    }
}

fn take_caption_drag(key: isize) -> bool {
    CAPTION_DRAG_ACTIVE
        .get()
        .and_then(|m| m.lock().ok())
        .map(|mut g| g.remove(&key))
        .unwrap_or(false)
}

unsafe fn sync_zoomed_state(hwnd: HWND) {
    let zoomed = unsafe { IsZoomed(hwnd).as_bool() };
    let key = hwnd.0 as isize;
    // 仅在最大化状态变化时通知 UI，且先释放锁再调回调，杜绝 WndProc 重入死锁与逐像素刷屏。
    let changed = LAST_ZOOMED
        .get_or_init(|| Mutex::new(HashMap::new()))
        .lock()
        .map(|mut g| {
            let prev = g.insert(key, zoomed);
            prev != Some(zoomed)
        })
        .unwrap_or(false);
    if changed {
        // 最大化时同步关闭 Win11 DWM 圆角与描边，避免 DWM 对 2K/4K 满屏 OpenGL 表面逐帧做圆角掩膜合成；
        // 还原回普通窗口且非真全屏时自动恢复圆角与发丝边框。
        apply_dwm_chrome_for_fullscreen(hwnd, zoomed || is_rect_fullscreen(hwnd));
        let cb = MAX_CALLBACKS
            .get()
            .and_then(|m| m.lock().ok())
            .and_then(|g| g.get(&key).cloned());
        if let Some(cb) = cb {
            cb(zoomed);
        }
    }
}

/// 根据显示器 `rcWork` 与 `rcMonitor` 计算无边框窗口最大化的位置与尺寸：
/// - 正常有任务栏时严丝合缝贴齐 `rcWork`；
/// - 当任务栏自动隐藏（`rcWork == rcMonitor`）时底部留出 1 物理像素：
///   1. 防止 NVIDIA/Windows OpenGL WGL 将无边框最大化窗口误判为「独占/无边框全屏」导致 Optimus/DWM 呈现掉帧卡顿；
///   2. 允许鼠标移到底边正常呼出自动隐藏的系统任务栏（对齐 Chromium/Electron/Qt 方案）。
fn compute_maximized_bounds(work: RECT, mon: RECT) -> (POINT, POINT) {
    let pos = POINT {
        x: work.left - mon.left,
        y: work.top - mon.top,
    };
    let w = (work.right - work.left).max(1);
    let mut h = (work.bottom - work.top).max(1);
    let covers_full_monitor = work.left <= mon.left
        && work.top <= mon.top
        && work.right >= mon.right
        && work.bottom >= mon.bottom;
    if covers_full_monitor && h > 1 {
        h -= 1;
    }
    (pos, POINT { x: w, y: h })
}

/// 结束标题栏拖拽/点击还原后补发合成 `WM_LBUTTONUP` + `WM_MOUSEMOVE`：
/// `begin_drag` 直接向窗口投递 `WM_NCLBUTTONDOWN(HTCAPTION)` 后，Windows 模态拖拽循环会吞掉真实的 `WM_LBUTTONUP`，
/// 且 winit 仅在其内部 `state.dragging` 为真时才补发；若不补发，Slint 的 `mouse_grabber` 会永久卡在顶栏拖拽 `TouchArea` 上，
/// 导致所有顶栏按钮点击失效（直到双击触发 `SC_MAXIMIZE` 才释放）。
/// Windows 下 winit 0.30 处理 `WM_MOUSEWHEEL` 时直接把 `delta / 120` 当成 `LineDelta(1.0)`，
/// 忽略了系统 `SPI_GETWHEELSCROLLLINES`（默认 3 行），导致 Slint `Flickable` 每滚一格仅移动 60px，
/// 浏览长页面发涩发卡。在转发给 winit 前按系统滚轮行数缩放高 16 位 delta（约 180px/格，对齐浏览器手感），
/// 并严格钳制在 i16 范围防止溢出；触控板小增量同步温和放大保持跟手。
pub fn scale_wheel_wparam(wparam_raw: usize, scroll_lines: u32) -> usize {
    let lo = wparam_raw & 0xFFFF;
    let delta = ((wparam_raw >> 16) & 0xFFFF) as u16 as i16 as i32;
    if delta == 0 {
        return wparam_raw;
    }
    let mult: i32 = if delta.abs() >= 60 {
        scroll_lines.clamp(2, 4) as i32
    } else {
        2
    };
    let scaled = (delta * mult).clamp(i16::MIN as i32, i16::MAX as i32) as i16 as u16 as usize;
    (scaled << 16) | lo
}

fn system_wheel_scroll_lines() -> u32 {
    let mut lines: u32 = 3;
    unsafe {
        let _ = SystemParametersInfoW(
            SPI_GETWHEELSCROLLLINES,
            0,
            Some((&mut lines as *mut u32).cast()),
            windows::Win32::UI::WindowsAndMessaging::SYSTEM_PARAMETERS_INFO_UPDATE_FLAGS(0),
        );
    }
    if lines == 0 || lines == u32::MAX {
        3
    } else {
        lines
    }
}

unsafe fn finish_caption_drag(hwnd: HWND) {
    if !take_caption_drag(hwnd.0 as isize) {
        return;
    }
    let mut pt = POINT::default();
    let _ = unsafe { GetCursorPos(&mut pt) };
    let _ = unsafe { ScreenToClient(hwnd, &mut pt) };
    let lp = pack_screen_lparam(pt.x, pt.y);
    unsafe {
        let _ = PostMessageW(hwnd, WM_LBUTTONUP, WPARAM(0), lp);
        let _ = PostMessageW(hwnd, WM_MOUSEMOVE, WPARAM(0), lp);
        sync_zoomed_state(hwnd);
    }
}

const VIDEO_EXTS: &[&str] = &[
    "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "m4v", "ts", "m2ts", "mpg", "mpeg", "rmvb",
    "iso", "strm",
];

const SUBTITLE_EXTS: &[&str] = &["srt", "ass", "ssa", "vtt", "sub", "sup", "idx", "smi", "lrc"];
const DANMAKU_EXTS: &[&str] = &["xml"];

fn hwnd_of(window: &slint::Window) -> Option<HWND> {
    let wh = window.window_handle();
    let handle = wh.window_handle().ok()?;
    let RawWindowHandle::Win32(h) = handle.as_raw() else {
        return None;
    };
    Some(HWND(h.hwnd.get() as *mut std::ffi::c_void))
}

/// 从 exe 内嵌的 ID=1 多尺寸 ICON 资源加载大小图标并绑定到窗口(任务栏 / Alt+Tab / 标题栏)。
unsafe fn apply_window_icon(hwnd: HWND) {
    let Ok(hmod) = (unsafe { GetModuleHandleW(None) }) else {
        return;
    };
    let hinst = HINSTANCE(hmod.0);
    let res_id = PCWSTR(1usize as *const u16);
    let flags = LR_DEFAULTCOLOR | LR_SHARED;
    let big_w = unsafe { GetSystemMetrics(SM_CXICON) }.max(32);
    let big_h = unsafe { GetSystemMetrics(SM_CYICON) }.max(32);
    let sm_w = unsafe { GetSystemMetrics(SM_CXSMICON) }.max(16);
    let sm_h = unsafe { GetSystemMetrics(SM_CYSMICON) }.max(16);
    if let Ok(big) = unsafe { LoadImageW(hinst, res_id, IMAGE_ICON, big_w, big_h, flags) }
        && !big.0.is_null()
    {
        unsafe {
            SendMessageW(
                hwnd,
                WM_SETICON,
                WPARAM(ICON_BIG as usize),
                LPARAM(big.0 as isize),
            );
        }
    }
    if let Ok(sm) = unsafe { LoadImageW(hinst, res_id, IMAGE_ICON, sm_w, sm_h, flags) }
        && !sm.0.is_null()
    {
        unsafe {
            SendMessageW(
                hwnd,
                WM_SETICON,
                WPARAM(ICON_SMALL as usize),
                LPARAM(sm.0 as isize),
            );
        }
    }
}

/// 为无边框主窗口注入 Windows 11 原生特性:
/// 1. 深色沉浸模式 + 原生圆角(DWMWCP_ROUND) + 发丝边框
/// 2. 拦截 WM_GETMINMAXINFO 按显示器 rcWork 限制最大化尺寸(防止无边框最大化溢出 8px 顶掉按钮)
/// 3. 拦截 WM_NCHITTEST 恢复 8 方向原生边缘拖拽缩放
/// 4. 拦截 WM_SIZE 回读真实最大化状态(覆盖 Win+↑ / 双击标题栏)
/// 5. 启用 WM_DROPFILES 接收拖入的本地视频文件(带扩展名越狱闸)
pub fn install_frameless_chrome<F, D>(
    window: &slint::Window,
    on_max_changed: F,
    on_drop_file: D,
) -> bool
where
    F: Fn(bool) + Send + Sync + 'static,
    D: Fn(DroppedFile) + Send + Sync + 'static,
{
    let Some(hwnd) = hwnd_of(window) else {
        return false;
    };
    unsafe {
        let dark = BOOL(1);
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_USE_IMMERSIVE_DARK_MODE,
            (&dark as *const BOOL).cast(),
            std::mem::size_of::<BOOL>() as u32,
        );
        let corner = DWMWCP_ROUND;
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_WINDOW_CORNER_PREFERENCE,
            std::ptr::addr_of!(corner).cast(),
            std::mem::size_of_val(&corner) as u32,
        );
        let border: u32 = 0x0026_2626;
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_BORDER_COLOR,
            (&border as *const u32).cast(),
            std::mem::size_of::<u32>() as u32,
        );
        DragAcceptFiles(hwnd, true);
        apply_window_icon(hwnd);

        let key = hwnd.0 as isize;
        MAX_CALLBACKS
            .get_or_init(|| Mutex::new(HashMap::new()))
            .lock()
            .unwrap()
            .insert(key, Arc::new(on_max_changed));
        LAST_ZOOMED
            .get_or_init(|| Mutex::new(HashMap::new()))
            .lock()
            .unwrap()
            .insert(key, IsZoomed(hwnd).as_bool());
        DROP_CALLBACKS
            .get_or_init(|| Mutex::new(HashMap::new()))
            .lock()
            .unwrap()
            .insert(key, Arc::new(on_drop_file));

        let map = ORIG_WNDPROCS.get_or_init(|| Mutex::new(HashMap::new()));
        if let Ok(mut guard) = map.lock() {
            if !guard.contains_key(&key) {
                let prev = SetWindowLongPtrW(
                    hwnd,
                    GWLP_WNDPROC,
                    frameless_wndproc as *const () as isize,
                );
                if prev != 0 {
                    guard.insert(key, prev);
                }
            }
        }
    }
    true
}

unsafe extern "system" fn frameless_wndproc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    let orig = ORIG_WNDPROCS
        .get()
        .and_then(|m| m.lock().ok())
        .and_then(|g| g.get(&(hwnd.0 as isize)).copied())
        .unwrap_or(0);

    if msg == WM_GETMINMAXINFO {
        // 先让 winit 原生计算 DPI 缩放下的 min_inner_size，再按当前显示器 rcWork 钳制最大化尺寸，
        // 避免覆盖 winit 内部状态并防止无边框最大化四周溢出 8px。
        if orig != 0 {
            let proc: WNDPROC = unsafe { std::mem::transmute(orig) };
            unsafe {
                let _ = CallWindowProcW(proc, hwnd, msg, wparam, lparam);
            }
        }
        let mmi = lparam.0 as *mut MINMAXINFO;
        if !mmi.is_null() {
            let monitor = unsafe { MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST) };
            let mut mi = MONITORINFO {
                cbSize: std::mem::size_of::<MONITORINFO>() as u32,
                ..Default::default()
            };
            if unsafe { GetMonitorInfoW(monitor, &mut mi).as_bool() } {
                let (max_pos, max_size) = compute_maximized_bounds(mi.rcWork, mi.rcMonitor);
                unsafe {
                    (*mmi).ptMaxPosition = max_pos;
                    (*mmi).ptMaxSize = max_size;
                }
            }
        }
        return LRESULT(0);
    } else if msg == WM_NCHITTEST && unsafe { !IsZoomed(hwnd).as_bool() } {
        let x = (lparam.0 & 0xFFFF) as i16 as i32;
        let y = ((lparam.0 >> 16) & 0xFFFF) as i16 as i32;
        let mut rect = RECT::default();
        if unsafe { GetWindowRect(hwnd, &mut rect).is_ok() } {
            const BORDER: i32 = 6;
            let left = x < rect.left + BORDER;
            let right = x >= rect.right - BORDER;
            let top = y < rect.top + BORDER;
            let bottom = y >= rect.bottom - BORDER;
            if top && left {
                return LRESULT(HTTOPLEFT as isize);
            }
            if top && right {
                return LRESULT(HTTOPRIGHT as isize);
            }
            if bottom && left {
                return LRESULT(HTBOTTOMLEFT as isize);
            }
            if bottom && right {
                return LRESULT(HTBOTTOMRIGHT as isize);
            }
            if left {
                return LRESULT(HTLEFT as isize);
            }
            if right {
                return LRESULT(HTRIGHT as isize);
            }
            if top {
                return LRESULT(HTTOP as isize);
            }
            if bottom {
                return LRESULT(HTBOTTOM as isize);
            }
        }
    } else if msg == WM_NCACTIVATE {
        // #48: 无边框/全屏窗口失去焦点时，DefWindowProcW 绘制默认非客户区框架会在顶部产生白边/强调色条。
        // 拦截 WM_NCACTIVATE 直接返回 TRUE(1) 仅抑制系统画旧标题栏框，不影响 WM_ACTIVATE/焦点事件。
        if unsafe { !IsIconic(hwnd).as_bool() } {
            return LRESULT(1);
        }
    } else if msg == WM_SIZE {
        unsafe {
            sync_zoomed_state(hwnd);
            sync_linked_overlay(hwnd);
        }
    } else if msg == WM_MOVE || msg == WM_WINDOWPOSCHANGED {
        let res = if orig != 0 {
            let proc: WNDPROC = unsafe { std::mem::transmute(orig) };
            unsafe { CallWindowProcW(proc, hwnd, msg, wparam, lparam) }
        } else {
            LRESULT(0)
        };
        unsafe { sync_linked_overlay(hwnd) };
        return res;
    } else if msg == WM_NCLBUTTONDOWN && wparam.0 == HTCAPTION as usize {
        let res = if orig != 0 {
            let proc: WNDPROC = unsafe { std::mem::transmute(orig) };
            unsafe { CallWindowProcW(proc, hwnd, msg, wparam, lparam) }
        } else {
            LRESULT(0)
        };
        // 模态拖拽/单击返回后，确保释放被 Windows 吞掉的 WM_LBUTTONUP，不让顶栏按钮失灵
        unsafe { finish_caption_drag(hwnd) };
        return res;
    } else if msg == WM_EXITSIZEMOVE {
        unsafe { finish_caption_drag(hwnd) };
    } else if msg == WM_MOUSEWHEEL && orig != 0 {
        // 严禁用 Win32 WM_TIMER 把单次滚轮拆包喂给 winit/Slint：
        // 拆包会与 Slint 内置渲染帧动画双重打架，导致「往下滑一段→再来一段→再来一小段」的阶梯卡顿。
        // 这里仅把每次真实滚轮按系统滚轮行数一次性缩放，交给 UI 层单层 VSync 临界阻尼弹簧(SmoothScroll)丝滑推进。
        let lo = wparam.0 & 0xFFFF;
        let ctrl_down = (lo & 0x0008) != 0;
        let wp = if ctrl_down {
            wparam
        } else {
            WPARAM(scale_wheel_wparam(wparam.0, system_wheel_scroll_lines()))
        };
        let proc: WNDPROC = unsafe { std::mem::transmute(orig) };
        return unsafe { CallWindowProcW(proc, hwnd, msg, wp, lparam) };
    } else if msg == WM_DROPFILES {
        let hdrop = HDROP(wparam.0 as *mut std::ffi::c_void);
        let count = unsafe { DragQueryFileW(hdrop, 0xFFFF_FFFF, None) };
        let mut dropped = Vec::new();
        for i in 0..count {
            let len = unsafe { DragQueryFileW(hdrop, i, None) };
            if len == 0 {
                continue;
            }
            let mut buf = vec![0u16; (len + 1) as usize];
            unsafe {
                DragQueryFileW(hdrop, i, Some(&mut buf));
            }
            let path = OsString::from_wide(&buf[..len as usize])
                .to_string_lossy()
                .to_string();
            if let Some(item) = classify_dropped_path(&path) {
                dropped.push(item);
            }
        }
        unsafe {
            DragFinish(hdrop);
        }
        if !dropped.is_empty() {
            let key = hwnd.0 as isize;
            let cb = DROP_CALLBACKS
                .get()
                .and_then(|m| m.lock().ok())
                .and_then(|g| g.get(&key).cloned());
            if let Some(cb) = cb {
                for item in dropped {
                    cb(item);
                }
            }
        }
        return LRESULT(0);
    }

    if orig != 0 {
        let proc: WNDPROC = unsafe { std::mem::transmute(orig) };
        unsafe { CallWindowProcW(proc, hwnd, msg, wparam, lparam) }
    } else {
        LRESULT(0)
    }
}

/// 为播放浮层窗口注册独立的文件拖放接收（让用户播放中把字幕/弹幕/视频直接拖进画面即可生效）。
pub fn install_drop_target<D>(window: &slint::Window, on_drop_file: D)
where
    D: Fn(DroppedFile) + Send + Sync + 'static,
{
    let Some(hwnd) = hwnd_of(window) else {
        return;
    };
    unsafe {
        DragAcceptFiles(hwnd, true);
        apply_window_icon(hwnd);
        let key = hwnd.0 as isize;
        DROP_CALLBACKS
            .get_or_init(|| Mutex::new(HashMap::new()))
            .lock()
            .unwrap()
            .insert(key, Arc::new(on_drop_file));

        let map = ORIG_WNDPROCS.get_or_init(|| Mutex::new(HashMap::new()));
        if let Ok(mut guard) = map.lock() {
            if !guard.contains_key(&key) {
                let prev = SetWindowLongPtrW(hwnd, GWLP_WNDPROC, drop_only_wndproc as *const () as isize);
                guard.insert(key, prev);
            }
        }
    }
}

unsafe extern "system" fn drop_only_wndproc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    // 播放态覆盖窗边缘 6px 命中检测 + 把非客户区缩放转发给主窗口，让播放页同样能自由拉边改尺寸
    if msg == WM_NCHITTEST {
        let owner_raw = OVERLAY_OWNERS
            .get()
            .and_then(|m| m.lock().ok())
            .and_then(|g| g.get(&(hwnd.0 as isize)).copied())
            .unwrap_or(0);
        if owner_raw != 0 {
            let owner = HWND(owner_raw as *mut std::ffi::c_void);
            if unsafe { !IsZoomed(owner).as_bool() } && !is_rect_fullscreen(owner) {
                let x = (lparam.0 & 0xFFFF) as i16 as i32;
                let y = ((lparam.0 >> 16) & 0xFFFF) as i16 as i32;
                let mut rect = RECT::default();
                if unsafe { GetWindowRect(hwnd, &mut rect).is_ok() } {
                    const BORDER: i32 = 6;
                    let left = x < rect.left + BORDER;
                    let right = x >= rect.right - BORDER;
                    let top = y < rect.top + BORDER;
                    let bottom = y >= rect.bottom - BORDER;
                    if top && left {
                        return LRESULT(HTTOPLEFT as isize);
                    }
                    if top && right {
                        return LRESULT(HTTOPRIGHT as isize);
                    }
                    if bottom && left {
                        return LRESULT(HTBOTTOMLEFT as isize);
                    }
                    if bottom && right {
                        return LRESULT(HTBOTTOMRIGHT as isize);
                    }
                    if left {
                        return LRESULT(HTLEFT as isize);
                    }
                    if right {
                        return LRESULT(HTRIGHT as isize);
                    }
                    if top {
                        return LRESULT(HTTOP as isize);
                    }
                    if bottom {
                        return LRESULT(HTBOTTOM as isize);
                    }
                }
            }
        }
    } else if msg == WM_NCLBUTTONDOWN {
        let ht = wparam.0 as u32;
        if matches!(
            ht,
            HTLEFT | HTRIGHT | HTTOP | HTTOPLEFT | HTTOPRIGHT | HTBOTTOM | HTBOTTOMLEFT | HTBOTTOMRIGHT
        ) {
            let owner_raw = OVERLAY_OWNERS
                .get()
                .and_then(|m| m.lock().ok())
                .and_then(|g| g.get(&(hwnd.0 as isize)).copied())
                .unwrap_or(0);
            if owner_raw != 0 {
                let owner = HWND(owner_raw as *mut std::ffi::c_void);
                unsafe {
                    let _ = ReleaseCapture();
                    let _ = PostMessageW(owner, WM_NCLBUTTONDOWN, wparam, lparam);
                }
                return LRESULT(0);
            }
        }
    }
    if msg == WM_DROPFILES {
        let hdrop = HDROP(wparam.0 as *mut std::ffi::c_void);
        let count = unsafe { DragQueryFileW(hdrop, 0xFFFF_FFFF, None) };
        let mut dropped = Vec::new();
        for i in 0..count {
            let len = unsafe { DragQueryFileW(hdrop, i, None) };
            if len == 0 {
                continue;
            }
            let mut buf = vec![0u16; (len + 1) as usize];
            unsafe {
                DragQueryFileW(hdrop, i, Some(&mut buf));
            }
            let path = OsString::from_wide(&buf[..len as usize])
                .to_string_lossy()
                .to_string();
            if let Some(item) = classify_dropped_path(&path) {
                dropped.push(item);
            }
        }
        unsafe {
            DragFinish(hdrop);
        }
        if !dropped.is_empty() {
            let key = hwnd.0 as isize;
            let cb = DROP_CALLBACKS
                .get()
                .and_then(|m| m.lock().ok())
                .and_then(|g| g.get(&key).cloned());
            if let Some(cb) = cb {
                for item in dropped {
                    cb(item);
                }
            }
        }
        return LRESULT(0);
    }
    let orig = ORIG_WNDPROCS
        .get()
        .and_then(|m| m.lock().ok())
        .and_then(|g| g.get(&(hwnd.0 as isize)).copied())
        .unwrap_or(0);
    if orig != 0 {
        let proc: WNDPROC = unsafe { std::mem::transmute(orig) };
        unsafe { CallWindowProcW(proc, hwnd, msg, wparam, lparam) }
    } else {
        LRESULT(0)
    }
}

pub fn classify_dropped_ext(path: &str) -> Option<DroppedFile> {
    let ext = Path::new(path).extension()?.to_str()?.to_ascii_lowercase();
    if VIDEO_EXTS.contains(&ext.as_str()) {
        Some(DroppedFile::Video(path.to_string()))
    } else if SUBTITLE_EXTS.contains(&ext.as_str()) {
        Some(DroppedFile::Subtitle(path.to_string()))
    } else if DANMAKU_EXTS.contains(&ext.as_str()) {
        Some(DroppedFile::Danmaku(path.to_string()))
    } else {
        None
    }
}

pub fn classify_dropped_path(path: &str) -> Option<DroppedFile> {
    if !Path::new(path).is_file() {
        return None;
    }
    classify_dropped_ext(path)
}

pub fn is_allowed_video_path(path: &str) -> bool {
    matches!(classify_dropped_path(path), Some(DroppedFile::Video(_)))
}

fn pack_screen_lparam(x: i32, y: i32) -> LPARAM {
    let lo = (x as i16 as u16) as u32;
    let hi = ((y as i16 as u16) as u32) << 16;
    LPARAM((hi | lo) as isize)
}

fn is_double_click(
    prev: Option<(Instant, i32, i32)>,
    now: Instant,
    x: i32,
    y: i32,
    max_dt: Duration,
    max_dx: i32,
    max_dy: i32,
) -> bool {
    let Some((t0, x0, y0)) = prev else {
        return false;
    };
    now.saturating_duration_since(t0) <= max_dt
        && (x - x0).abs() <= max_dx
        && (y - y0).abs() <= max_dy
}

/// 触发 Windows 原生标题栏拖拽(带 Aero Snap 贴靠到顶最大化/左右分屏与双击最大化/还原)。
///
/// ★★ 必须使用异步 `PostMessageW`（严禁在 Slint 鼠标回调栈内调用同步 `SendMessageW` / `ShowWindow`）：
/// 同步 `SendMessageW(WM_NCLBUTTONDOWN)` 会直接卡在 Windows 模态拖拽循环里，
/// 拖拽最大窗口还原或双击还原时同步重入 winit 事件分发导致整窗死锁卡死。
pub fn begin_drag(window: &slint::Window) {
    let Some(hwnd) = hwnd_of(window) else {
        return;
    };
    unsafe {
        let mut pt = POINT::default();
        let _ = GetCursorPos(&mut pt);
        let now = Instant::now();
        let dbl_ms = Duration::from_millis((GetDoubleClickTime() as u64).clamp(150, 800));
        let max_dx = GetSystemMetrics(SM_CXDOUBLECLK).max(6);
        let max_dy = GetSystemMetrics(SM_CYDOUBLECLK).max(6);
        let key = hwnd.0 as isize;

        let was_dbl = LAST_DRAG_CLICK
            .get_or_init(|| Mutex::new(HashMap::new()))
            .lock()
            .map(|mut g| {
                let prev = g.get(&key).copied();
                if is_double_click(prev, now, pt.x, pt.y, dbl_ms, max_dx, max_dy) {
                    g.remove(&key);
                    true
                } else {
                    g.insert(key, (now, pt.x, pt.y));
                    false
                }
            })
            .unwrap_or(false);

        let _ = ReleaseCapture();
        if was_dbl {
            let _ = take_caption_drag(key);
            let cmd = if IsZoomed(hwnd).as_bool() {
                SC_RESTORE
            } else {
                SC_MAXIMIZE
            };
            let _ = PostMessageW(hwnd, WM_SYSCOMMAND, WPARAM(cmd as usize), LPARAM(0));
            // 同步补发释放，避免双击最大化/还原瞬间吞掉 mouseup 导致顶栏抓手残留
            let mut client_pt = pt;
            let _ = ScreenToClient(hwnd, &mut client_pt);
            let _ = PostMessageW(
                hwnd,
                WM_LBUTTONUP,
                WPARAM(0),
                pack_screen_lparam(client_pt.x, client_pt.y),
            );
        } else {
            mark_caption_drag(key);
            let _ = PostMessageW(
                hwnd,
                WM_NCLBUTTONDOWN,
                WPARAM(HTCAPTION as usize),
                pack_screen_lparam(pt.x, pt.y),
            );
        }
    }
}

pub fn minimize(window: &slint::Window) {
    if let Some(hwnd) = hwnd_of(window) {
        unsafe {
            let _ = PostMessageW(hwnd, WM_SYSCOMMAND, WPARAM(SC_MINIMIZE as usize), LPARAM(0));
        }
    }
}

pub fn is_maximized(window: &slint::Window) -> bool {
    hwnd_of(window)
        .map(|h| unsafe { IsZoomed(h).as_bool() })
        .unwrap_or(false)
}

pub fn set_maximized(window: &slint::Window, maxed: bool) {
    if let Some(hwnd) = hwnd_of(window) {
        unsafe {
            let cmd = if maxed { SC_MAXIMIZE } else { SC_RESTORE };
            let _ = PostMessageW(hwnd, WM_SYSCOMMAND, WPARAM(cmd as usize), LPARAM(0));
        }
    }
}

pub fn toggle_maximize(window: &slint::Window) -> bool {
    let Some(hwnd) = hwnd_of(window) else {
        return false;
    };
    unsafe {
        let next_max = !IsZoomed(hwnd).as_bool();
        let cmd = if next_max { SC_MAXIMIZE } else { SC_RESTORE };
        let _ = PostMessageW(hwnd, WM_SYSCOMMAND, WPARAM(cmd as usize), LPARAM(0));
        next_max
    }
}

/// 契约单出口(UI_PC.md §3.3): 进全屏前必须先退最大化, 退全屏后若之前是最大化则自动还原。
/// 同时在全屏期间关闭 DWM 圆角与窗口边框色(#48 消除失焦顶边白线/强调色边框)。
pub fn set_fullscreen_safe(window: &slint::Window, want_fs: bool) -> bool {
    let Some(hwnd) = hwnd_of(window) else {
        window.set_fullscreen(want_fs);
        return want_fs;
    };
    let key = hwnd.0 as isize;
    let store = WAS_MAX_BEFORE_FS.get_or_init(|| Mutex::new(HashMap::new()));
    if want_fs {
        let was_max = unsafe { IsZoomed(hwnd).as_bool() };
        if let Ok(mut g) = store.lock() {
            g.insert(key, was_max);
        }
        if was_max {
            window.set_maximized(false);
        }
        window.set_fullscreen(true);
        apply_dwm_chrome_for_fullscreen(hwnd, true);
        true
    } else {
        window.set_fullscreen(false);
        apply_dwm_chrome_for_fullscreen(hwnd, false);
        let restore_max = store
            .lock()
            .ok()
            .and_then(|mut g| g.remove(&key))
            .unwrap_or(false);
        if restore_max {
            unsafe {
                let _ = PostMessageW(hwnd, WM_SYSCOMMAND, WPARAM(SC_MAXIMIZE as usize), LPARAM(0));
            }
        }
        false
    }
}

fn fullscreen_border_color(is_fullscreen: bool, dark: bool) -> u32 {
    if is_fullscreen {
        DWMWA_COLOR_NONE
    } else if dark {
        0x0026_2626
    } else {
        0x00DC_DCDF
    }
}

fn apply_dwm_chrome_for_fullscreen(hwnd: HWND, is_fullscreen: bool) {
    let corner = if is_fullscreen {
        DWMWCP_DONOTROUND
    } else {
        DWMWCP_ROUND
    };
    let border = fullscreen_border_color(is_fullscreen, LAST_DARK_THEME.load(Ordering::Relaxed));
    unsafe {
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_WINDOW_CORNER_PREFERENCE,
            std::ptr::addr_of!(corner).cast(),
            std::mem::size_of_val(&corner) as u32,
        );
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_BORDER_COLOR,
            (&border as *const u32).cast(),
            std::mem::size_of::<u32>() as u32,
        );
    }
}

/// 播放状态是否需要阻止系统息屏/自动待机(#67)。
pub fn should_keep_awake(playing: bool, paused: bool) -> bool {
    playing && !paused
}

/// 维护当前线程的 Windows 电源执行状态(#67)。
/// 必须在长期存活的主 UI 线程上调用（`SetThreadExecutionState` 为按线程状态，短命后台线程退出即失效）。
pub fn set_keep_awake_on_current_thread(active: bool) {
    let prev = KEEP_AWAKE_ACTIVE.swap(active, Ordering::AcqRel);
    if prev == active {
        return;
    }
    let flags = if active {
        ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED
    } else {
        ES_CONTINUOUS
    };
    unsafe {
        let _ = SetThreadExecutionState(flags);
    }
}

/// 线程安全入口：切回主 UI 线程更新防待机状态，杜绝在短命子线程调用失效。
pub fn set_keep_awake(active: bool) {
    if KEEP_AWAKE_ACTIVE.load(Ordering::Acquire) == active {
        return;
    }
    let _ = slint::invoke_from_event_loop(move || {
        set_keep_awake_on_current_thread(active);
    });
}

/// 读取当前合法的窗口物理尺寸(滤掉最小化 -32000 哨兵值),供退出前落盘记忆。
pub fn read_window_memory(window: &slint::Window) -> Option<(i32, i32, bool)> {
    let hwnd = hwnd_of(window)?;
    unsafe {
        if IsIconic(hwnd).as_bool() {
            return None;
        }
        let maxed = IsZoomed(hwnd).as_bool();
        let mut rc = RECT::default();
        if GetWindowRect(hwnd, &mut rc).is_err() {
            return None;
        }
        if rc.left <= -30000 || rc.top <= -30000 {
            return None;
        }
        let scale = window.scale_factor().max(0.5);
        let w = ((rc.right - rc.left) as f32 / scale).round() as i32;
        let h = ((rc.bottom - rc.top) as f32 / scale).round() as i32;
        if w < 640 || h < 420 {
            return None;
        }
        Some((w, h, maxed))
    }
}

/// 切换深色(纯黑)与浅色(纯白)时同步刷新 Win11 DWM 沉浸模式与窗口发丝边框。
pub fn set_window_theme(window: &slint::Window, dark: bool) {
    LAST_DARK_THEME.store(dark, Ordering::Relaxed);
    let Some(hwnd) = hwnd_of(window) else {
        return;
    };
    unsafe {
        let val = BOOL(if dark { 1 } else { 0 });
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_USE_IMMERSIVE_DARK_MODE,
            (&val as *const BOOL).cast(),
            std::mem::size_of::<BOOL>() as u32,
        );
        let borderless_full = IsZoomed(hwnd).as_bool() || is_rect_fullscreen(hwnd);
        let border = fullscreen_border_color(borderless_full, dark);
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_BORDER_COLOR,
            (&border as *const u32).cast(),
            std::mem::size_of::<u32>() as u32,
        );
    }
}

fn to_wide_null(s: &str) -> Vec<u16> {
    OsString::from(s)
        .encode_wide()
        .chain(std::iter::once(0))
        .collect()
}

/// Win32 原生文件夹选择器(COM IFileOpenDialog + FOS_PICKFOLDERS)。
pub fn pick_folder(title: &str) -> Option<String> {
    unsafe {
        let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        let res = (|| -> windows::core::Result<String> {
            let dialog: IFileOpenDialog = CoCreateInstance(&FileOpenDialog, None, CLSCTX_ALL)?;
            let opts = dialog.GetOptions()?;
            dialog.SetOptions(opts | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM)?;
            let title_w = to_wide_null(title);
            dialog.SetTitle(PCWSTR(title_w.as_ptr()))?;
            dialog.Show(HWND::default())?;
            let item = dialog.GetResult()?;
            let ptr = item.GetDisplayName(SIGDN_FILESYSPATH)?;
            let text = ptr.to_string().unwrap_or_default();
            CoTaskMemFree(Some(ptr.0.cast()));
            Ok(text)
        })();
        CoUninitialize();
        res.ok().filter(|s| !s.is_empty())
    }
}

/// Win32 原生文件打开选择器。filter_spec 例如 `("字幕文件", "*.srt;*.ass;*.ssa;*.vtt;*.sub")`。
pub fn pick_file(title: &str, filter_name: &str, filter_spec: &str) -> Option<String> {
    unsafe {
        let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        let res = (|| -> windows::core::Result<String> {
            let dialog: IFileOpenDialog = CoCreateInstance(&FileOpenDialog, None, CLSCTX_ALL)?;
            let opts = dialog.GetOptions()?;
            dialog.SetOptions(opts | FOS_FILEMUSTEXIST | FOS_FORCEFILESYSTEM)?;
            let title_w = to_wide_null(title);
            dialog.SetTitle(PCWSTR(title_w.as_ptr()))?;
            let name_w = to_wide_null(filter_name);
            let spec_w = to_wide_null(filter_spec);
            let all_name = to_wide_null("所有文件");
            let all_spec = to_wide_null("*.*");
            let filters = [
                COMDLG_FILTERSPEC {
                    pszName: PCWSTR(name_w.as_ptr()),
                    pszSpec: PCWSTR(spec_w.as_ptr()),
                },
                COMDLG_FILTERSPEC {
                    pszName: PCWSTR(all_name.as_ptr()),
                    pszSpec: PCWSTR(all_spec.as_ptr()),
                },
            ];
            let _ = dialog.SetFileTypes(&filters);
            dialog.Show(HWND::default())?;
            let item = dialog.GetResult()?;
            let ptr = item.GetDisplayName(SIGDN_FILESYSPATH)?;
            let text = ptr.to_string().unwrap_or_default();
            CoTaskMemFree(Some(ptr.0.cast()));
            Ok(text)
        })();
        CoUninitialize();
        res.ok().filter(|s| !s.is_empty())
    }
}

/// Win32 原生文件保存选择器。
pub fn save_file(
    title: &str,
    default_name: &str,
    filter_name: &str,
    filter_spec: &str,
) -> Option<String> {
    unsafe {
        let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        let res = (|| -> windows::core::Result<String> {
            let dialog: IFileSaveDialog = CoCreateInstance(&FileSaveDialog, None, CLSCTX_ALL)?;
            let opts = dialog.GetOptions()?;
            dialog.SetOptions(opts | FOS_OVERWRITEPROMPT | FOS_FORCEFILESYSTEM)?;
            let title_w = to_wide_null(title);
            dialog.SetTitle(PCWSTR(title_w.as_ptr()))?;
            let def_w = to_wide_null(default_name);
            let _ = dialog.SetFileName(PCWSTR(def_w.as_ptr()));
            let name_w = to_wide_null(filter_name);
            let spec_w = to_wide_null(filter_spec);
            let filters = [COMDLG_FILTERSPEC {
                pszName: PCWSTR(name_w.as_ptr()),
                pszSpec: PCWSTR(spec_w.as_ptr()),
            }];
            let _ = dialog.SetFileTypes(&filters);
            dialog.Show(HWND::default())?;
            let item = dialog.GetResult()?;
            let ptr = item.GetDisplayName(SIGDN_FILESYSPATH)?;
            let text = ptr.to_string().unwrap_or_default();
            CoTaskMemFree(Some(ptr.0.cast()));
            Ok(text)
        })();
        CoUninitialize();
        res.ok().filter(|s| !s.is_empty())
    }
}

/// 复制 UTF-8 文本到 Windows 系统剪贴板(CF_UNICODETEXT = 13)。
pub fn copy_to_clipboard(text: &str) -> bool {
    let wide = to_wide_null(text);
    let byte_len = wide.len() * std::mem::size_of::<u16>();
    unsafe {
        if OpenClipboard(HWND::default()).is_err() {
            return false;
        }
        let _ = EmptyClipboard();
        let Ok(hmem) = GlobalAlloc(GMEM_MOVEABLE, byte_len) else {
            let _ = CloseClipboard();
            return false;
        };
        let ptr = GlobalLock(hmem);
        if ptr.is_null() {
            let _ = CloseClipboard();
            return false;
        }
        std::ptr::copy_nonoverlapping(wide.as_ptr(), ptr.cast::<u16>(), wide.len());
        let _ = GlobalUnlock(hmem);
        let ok = SetClipboardData(13, HANDLE(hmem.0)).is_ok();
        let _ = CloseClipboard();
        ok
    }
}

/// 从 Windows 系统剪贴板读取 UTF-8 文本(CF_UNICODETEXT = 13)。
pub fn read_clipboard() -> Option<String> {
    use windows::Win32::Foundation::HGLOBAL;
    unsafe {
        if OpenClipboard(HWND::default()).is_err() {
            return None;
        }
        let result = (|| -> Option<String> {
            let handle = GetClipboardData(13).ok()?;
            let hglobal = HGLOBAL(handle.0);
            let ptr = GlobalLock(hglobal) as *const u16;
            if ptr.is_null() {
                return None;
            }
            let mut len = 0usize;
            while *ptr.add(len) != 0 {
                len += 1;
                if len > 1_048_576 {
                    break;
                }
            }
            let slice = std::slice::from_raw_parts(ptr, len);
            let text = String::from_utf16_lossy(slice);
            let _ = GlobalUnlock(hglobal);
            Some(text)
        })();
        let _ = CloseClipboard();
        result
    }
}

/// 读取窗口所在显示器的真实刷新率(Hz)，支持 60/120/144/165/240Hz 与多屏拖动自动适配。
pub fn monitor_refresh_hz(hwnd_raw: isize) -> f64 {
    unsafe {
        let mut dev_name: Option<PCWSTR> = None;
        let mut mi = MONITORINFOEXW::default();
        if hwnd_raw != 0 {
            let hwnd = HWND(hwnd_raw as *mut std::ffi::c_void);
            let hmon = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
            mi.monitorInfo.cbSize = std::mem::size_of::<MONITORINFOEXW>() as u32;
            if GetMonitorInfoW(hmon, &mut mi.monitorInfo as *mut MONITORINFO).as_bool() {
                dev_name = Some(PCWSTR(mi.szDevice.as_ptr()));
            }
        }
        let mut dm = DEVMODEW::default();
        dm.dmSize = std::mem::size_of::<DEVMODEW>() as u16;
        let ok = EnumDisplaySettingsW(dev_name.unwrap_or(PCWSTR::null()), ENUM_CURRENT_SETTINGS, &mut dm).as_bool();
        if ok && dm.dmDisplayFrequency > 1 {
            return (dm.dmDisplayFrequency as f64).clamp(30.0, 360.0);
        }
    }
    60.0
}

/// 返回当前本地公历日期 `(year, month, day, weekday_0_mon, utc_offset_minutes)`。
/// 用于追剧日历精确计算本周 7 天日期、高亮「今天」以及把 UTC 放送时刻换算成本地 `HH:MM`。
pub fn local_calendar_clock() -> (i32, u32, u32, i32, i32) {
    unsafe {
        let lt = GetLocalTime();
        let st = GetSystemTime();
        // SYSTEMTIME.wDayOfWeek: 0=周日, 1=周一..6=周六 -> 归一化到 0=周一..6=周日
        let wd_mon0 = if lt.wDayOfWeek == 0 {
            6
        } else {
            (lt.wDayOfWeek as i32) - 1
        };
        let local_days = civil_to_days(lt.wYear as i64, lt.wMonth as i64, lt.wDay as i64);
        let utc_days = civil_to_days(st.wYear as i64, st.wMonth as i64, st.wDay as i64);
        let local_mins = local_days * 1440 + (lt.wHour as i64) * 60 + (lt.wMinute as i64);
        let utc_mins = utc_days * 1440 + (st.wHour as i64) * 60 + (st.wMinute as i64);
        let offset_mins = (local_mins - utc_mins).clamp(-14 * 60, 14 * 60) as i32;
        (lt.wYear as i32, lt.wMonth as u32, lt.wDay as u32, wd_mon0, offset_mins)
    }
}

/// Howard Hinnant `days_from_civil`：无依赖把 `(year, month, day)` 转为 epoch 天数。
pub fn civil_to_days(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = if m > 2 { m - 3 } else { m + 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + doe - 719468
}

/// Howard Hinnant `civil_from_days`：epoch 天数还原 `(year, month, day)`。
pub fn days_to_civil(z: i64) -> (i32, u32, u32) {
    let z = z + 719468;
    let era = if z >= 0 { z } else { z - 146096 } / 146097;
    let doe = z - era * 146097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let mut y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    if m <= 2 {
        y += 1;
    }
    (y as i32, m as u32, d as u32)
}

/// 使用系统默认浏览器 / 资源管理器打开 URL 或目录。
pub fn open_external(target: &str) {
    let wide = to_wide_null(target);
    unsafe {
        ShellExecuteW(
            HWND::default(),
            w!("open"),
            PCWSTR(wide.as_ptr()),
            PCWSTR::null(),
            PCWSTR::null(),
            SW_SHOWNORMAL,
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_video_subtitle_and_danmaku_drops() {
        assert_eq!(
            classify_dropped_ext("D:\\Movies\\demo.MKV"),
            Some(DroppedFile::Video("D:\\Movies\\demo.MKV".into()))
        );
        assert_eq!(
            classify_dropped_ext("C:\\subs\\ep01.ass"),
            Some(DroppedFile::Subtitle("C:\\subs\\ep01.ass".into()))
        );
        assert_eq!(
            classify_dropped_ext("C:\\subs\\ep01.srt"),
            Some(DroppedFile::Subtitle("C:\\subs\\ep01.srt".into()))
        );
        assert_eq!(
            classify_dropped_ext("C:\\dm\\ep01.xml"),
            Some(DroppedFile::Danmaku("C:\\dm\\ep01.xml".into()))
        );
        assert_eq!(classify_dropped_ext("C:\\tmp\\evil.exe"), None);
    }

    #[test]
    fn packs_screen_coordinates_including_negative_multimonitor_coords() {
        let lp = pack_screen_lparam(-320, 480);
        let x = (lp.0 & 0xFFFF) as i16 as i32;
        let y = ((lp.0 >> 16) & 0xFFFF) as i16 as i32;
        assert_eq!((x, y), (-320, 480));
    }

    #[test]
    fn detects_titlebar_double_click_within_time_and_distance() {
        let t0 = Instant::now();
        assert!(is_double_click(
            Some((t0, 400, 20)),
            t0 + Duration::from_millis(180),
            403,
            22,
            Duration::from_millis(500),
            6,
            6,
        ));
        assert!(!is_double_click(
            Some((t0, 400, 20)),
            t0 + Duration::from_millis(620),
            400,
            20,
            Duration::from_millis(500),
            6,
            6,
        ));
        assert!(!is_double_click(
            Some((t0, 400, 20)),
            t0 + Duration::from_millis(120),
            450,
            20,
            Duration::from_millis(500),
            6,
            6,
        ));
    }

    #[test]
    fn keep_awake_only_when_actively_playing() {
        assert!(should_keep_awake(true, false));
        assert!(!should_keep_awake(true, true));
        assert!(!should_keep_awake(false, false));
        assert!(!should_keep_awake(false, true));
    }

    #[test]
    fn fullscreen_clears_dwm_border_color() {
        assert_eq!(fullscreen_border_color(true, true), DWMWA_COLOR_NONE);
        assert_eq!(fullscreen_border_color(true, false), DWMWA_COLOR_NONE);
        assert_eq!(fullscreen_border_color(false, true), 0x0026_2626);
        assert_eq!(fullscreen_border_color(false, false), 0x00DC_DCDF);
    }

    #[test]
    fn caption_drag_flag_is_consumed_once() {
        let fake_hwnd: isize = 0x1234_5678;
        assert!(!take_caption_drag(fake_hwnd));
        mark_caption_drag(fake_hwnd);
        assert!(take_caption_drag(fake_hwnd));
        assert!(!take_caption_drag(fake_hwnd));
    }

    #[test]
    fn scales_mouse_wheel_delta_safely_without_overflow() {
        // 标准鼠标一格向下 (-120) 在系统 3 行设置下放大为 -360，并保留低 16 位按键掩码
        let mk = |d: i16, lo: u16| (((d as u16) as usize) << 16) | (lo as usize);
        let delta_of = |wp: usize| ((wp >> 16) as u16) as i16;
        let out = scale_wheel_wparam(mk(-120, 0x0008), 3);
        assert_eq!(delta_of(out), -360);
        assert_eq!(out & 0xFFFF, 0x0008);
        // 触控板微增量 (-20) 温和放大 2 倍为 -40
        assert_eq!(delta_of(scale_wheel_wparam(mk(-20, 0), 3)), -40);
        // 极值不溢出回绕
        assert_eq!(delta_of(scale_wheel_wparam(mk(i16::MAX, 0), 4)), i16::MAX);
        assert_eq!(delta_of(scale_wheel_wparam(mk(i16::MIN, 0), 4)), i16::MIN);
    }

    #[test]
    fn maximized_bounds_avoids_exact_monitor_rect_when_taskbar_autohides() {
        let mon = RECT {
            left: 0,
            top: 0,
            right: 2560,
            bottom: 1600,
        };
        // 任务栏自动隐藏时 rcWork == rcMonitor：高度减 1 物理像素，防止 WGL 误进独占全屏且可唤出任务栏
        let (pos, sz) = compute_maximized_bounds(mon, mon);
        assert_eq!((pos.x, pos.y), (0, 0));
        assert_eq!((sz.x, sz.y), (2560, 1599));

        // 任务栏常驻时保持 rcWork 原样
        let work = RECT {
            left: 0,
            top: 0,
            right: 2560,
            bottom: 1528,
        };
        let (pos2, sz2) = compute_maximized_bounds(work, mon);
        assert_eq!((pos2.x, pos2.y), (0, 0));
        assert_eq!((sz2.x, sz2.y), (2560, 1528));
    }
}
