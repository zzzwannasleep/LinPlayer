use std::sync::OnceLock;

use windows::Win32::Foundation::{HWND, LPARAM, LRESULT, POINT, RECT, WPARAM};
use windows::Win32::Graphics::Gdi::{BLACK_BRUSH, ClientToScreen, GetStockObject, HBRUSH};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::WindowsAndMessaging::{
    CS_HREDRAW, CS_OWNDC, CS_VREDRAW, CreateWindowExW, DefWindowProcW, DestroyWindow,
    RegisterClassExW, SW_HIDE, SW_SHOWNOACTIVATE, SWP_NOACTIVATE, SWP_NOZORDER, SetWindowPos,
    ShowWindow, WNDCLASSEXW, WS_CHILD, WS_CLIPCHILDREN, WS_CLIPSIBLINGS, WS_EX_NOPARENTNOTIFY,
    WS_VISIBLE,
};
use windows::core::w;

use crate::core::CoreClient;

const SURFACE_KIND_HWND: i32 = 2;

static CLASS_REG: OnceLock<()> = OnceLock::new();

unsafe extern "system" fn video_wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) }
}

fn ensure_class() {
    CLASS_REG.get_or_init(|| unsafe {
        let hinstance = GetModuleHandleW(None).unwrap_or_default();
        let wc = WNDCLASSEXW {
            cbSize: std::mem::size_of::<WNDCLASSEXW>() as u32,
            style: CS_OWNDC | CS_HREDRAW | CS_VREDRAW,
            lpfnWndProc: Some(video_wnd_proc),
            hInstance: hinstance.into(),
            hbrBackground: HBRUSH(GetStockObject(BLACK_BRUSH).0),
            lpszClassName: w!("LinPlayerNativeVideoHost"),
            ..Default::default()
        };
        RegisterClassExW(&wc);
    });
}

/// 原生 Win32 视频宿主子窗(视频通道 A,SPEC §7.2):
/// 把子 HWND 交给核心层 `lp_set_surface(2, hwnd, w, h)`,
/// 让 mpv 直接使用 `vo=gpu-next` + `gpu-api=d3d11` + `hwdec=d3d11va` 零拷贝渲染。
pub struct VideoSurfaceHost {
    parent: isize,
    video_hwnd: isize,
    bound: bool,
}

impl VideoSurfaceHost {
    pub fn new() -> Self {
        Self {
            parent: 0,
            video_hwnd: 0,
            bound: false,
        }
    }

    pub fn attach(&mut self, parent_hwnd: isize, core: &CoreClient, w: i32, h: i32) {
        if parent_hwnd == 0 {
            return;
        }
        let parent = HWND(parent_hwnd as *mut std::ffi::c_void);
        if self.video_hwnd == 0 {
            ensure_class();
            let hinstance = unsafe { GetModuleHandleW(None).unwrap_or_default() };
            let hwnd = unsafe {
                CreateWindowExW(
                    WS_EX_NOPARENTNOTIFY,
                    w!("LinPlayerNativeVideoHost"),
                    w!(""),
                    WS_CHILD | WS_VISIBLE | WS_CLIPSIBLINGS | WS_CLIPCHILDREN,
                    0,
                    0,
                    w.max(1),
                    h.max(1),
                    parent,
                    None,
                    hinstance,
                    None,
                )
            };
            if let Ok(hwnd) = hwnd {
                self.parent = parent_hwnd;
                self.video_hwnd = hwnd.0 as isize;
            }
        }

        if self.video_hwnd != 0 {
            let hwnd = HWND(self.video_hwnd as *mut std::ffi::c_void);
            unsafe {
                let _ = ShowWindow(hwnd, SW_SHOWNOACTIVATE);
                let _ = SetWindowPos(
                    hwnd,
                    None,
                    0,
                    0,
                    w.max(1),
                    h.max(1),
                    SWP_NOZORDER | SWP_NOACTIVATE,
                );
            }
            if !self.bound {
                let rc = core.set_surface(SURFACE_KIND_HWND, self.video_hwnd, w.max(1), h.max(1));
                self.bound = rc == 0;
            }
        }
    }

    pub fn video_hwnd(&self) -> isize {
        self.video_hwnd
    }

    pub fn sync_bounds(&self, x: i32, y: i32, w: i32, h: i32) {
        if self.video_hwnd != 0 {
            let hwnd = HWND(self.video_hwnd as *mut std::ffi::c_void);
            unsafe {
                let _ = SetWindowPos(
                    hwnd,
                    None,
                    x,
                    y,
                    w.max(1),
                    h.max(1),
                    SWP_NOZORDER | SWP_NOACTIVATE,
                );
            }
        }
    }

    /// 把父窗口客户区矩形换算成屏幕坐标,供独立透明 OSD/弹幕覆盖窗对齐。
    pub fn screen_rect(&self, client_rect: RECT) -> Option<RECT> {
        if self.parent == 0 {
            return None;
        }
        let parent = HWND(self.parent as *mut std::ffi::c_void);
        let mut tl = POINT {
            x: client_rect.left,
            y: client_rect.top,
        };
        let mut br = POINT {
            x: client_rect.right,
            y: client_rect.bottom,
        };
        unsafe {
            if !ClientToScreen(parent, &mut tl).as_bool()
                || !ClientToScreen(parent, &mut br).as_bool()
            {
                return None;
            }
        }
        Some(RECT {
            left: tl.x,
            top: tl.y,
            right: br.x,
            bottom: br.y,
        })
    }

    pub fn hide(&self) {
        if self.video_hwnd != 0 {
            unsafe {
                let _ = ShowWindow(HWND(self.video_hwnd as *mut std::ffi::c_void), SW_HIDE);
            }
        }
    }

    /// ☠ 必须先调用 `core.set_surface(0, ...)` 同步解绑,等 mpv 停止访问 SwapChain 后才能 DestroyWindow。
    pub fn detach(&mut self, core: &CoreClient) {
        if self.bound {
            core.set_surface(0, 0, 0, 0);
            self.bound = false;
        }
        if self.video_hwnd != 0 {
            let hwnd = HWND(self.video_hwnd as *mut std::ffi::c_void);
            self.video_hwnd = 0;
            unsafe {
                let _ = DestroyWindow(hwnd);
            }
        }
        self.parent = 0;
    }
}
