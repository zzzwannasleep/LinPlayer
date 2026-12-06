use std::ffi::{CStr, CString, c_char};
use std::path::Path;

use anyhow::{Context, Result};
use libloading::{Library, Symbol};

/// 包装 lpcore.dll 的 C ABI 导出符号(SPEC §5.1)。
///
/// 本壳走通道 A(Windows HWND `--wid` 原生播放),因此只绑定控制通道 + `lp_set_surface`,
/// 不再引入 OpenGL FBO 通道 B。
pub struct LpCoreLib {
    _lib: Library,
    fn_abi_version: unsafe extern "C" fn() -> i32,
    fn_init: unsafe extern "C" fn(*const c_char) -> i32,
    fn_call: unsafe extern "C" fn(i64, *const c_char, *const c_char) -> i32,
    #[allow(dead_code)]
    fn_cancel: unsafe extern "C" fn(i64),
    fn_next_event: unsafe extern "C" fn(i32) -> *mut c_char,
    fn_free: unsafe extern "C" fn(*mut c_char),
    fn_shutdown: unsafe extern "C" fn(),
    fn_set_surface: unsafe extern "C" fn(i32, i64, i32, i32) -> i32,
}

// lpcore 导出的 C 函数是线程安全的(除了 lp_next_event 契约要求单消费者调用,由 CoreClient 守住)。
unsafe impl Send for LpCoreLib {}
unsafe impl Sync for LpCoreLib {}

impl LpCoreLib {
    pub fn load(dll_path: &Path) -> Result<Self> {
        unsafe {
            let lib = Library::new(dll_path)
                .with_context(|| format!("无法加载核心库: {}", dll_path.display()))?;

            let fn_abi_version = *lib
                .get::<unsafe extern "C" fn() -> i32>(b"lp_abi_version\0")
                .context("缺少符号 lp_abi_version")?;
            let fn_init = *lib
                .get::<unsafe extern "C" fn(*const c_char) -> i32>(b"lp_init\0")
                .context("缺少符号 lp_init")?;
            let fn_call = *lib
                .get::<unsafe extern "C" fn(i64, *const c_char, *const c_char) -> i32>(b"lp_call\0")
                .context("缺少符号 lp_call")?;
            let fn_cancel = *lib
                .get::<unsafe extern "C" fn(i64)>(b"lp_cancel\0")
                .context("缺少符号 lp_cancel")?;
            let fn_next_event = *lib
                .get::<unsafe extern "C" fn(i32) -> *mut c_char>(b"lp_next_event\0")
                .context("缺少符号 lp_next_event")?;
            let fn_free = *lib
                .get::<unsafe extern "C" fn(*mut c_char)>(b"lp_free\0")
                .context("缺少符号 lp_free")?;
            let fn_shutdown = *lib
                .get::<unsafe extern "C" fn()>(b"lp_shutdown\0")
                .context("缺少符号 lp_shutdown")?;
            let fn_set_surface = *lib
                .get::<unsafe extern "C" fn(i32, i64, i32, i32) -> i32>(b"lp_set_surface\0")
                .context("缺少符号 lp_set_surface")?;

            // 验证一次常见符号表无误后再移交所有权
            let _: Symbol<'_, unsafe extern "C" fn() -> i32> =
                lib.get(b"lp_abi_version\0")?;

            Ok(Self {
                _lib: lib,
                fn_abi_version,
                fn_init,
                fn_call,
                fn_cancel,
                fn_next_event,
                fn_free,
                fn_shutdown,
                fn_set_surface,
            })
        }
    }

    pub fn abi_version(&self) -> i32 {
        unsafe { (self.fn_abi_version)() }
    }

    pub fn init(&self, config_json: &str) -> Result<i32> {
        let c_cfg = CString::new(config_json)?;
        Ok(unsafe { (self.fn_init)(c_cfg.as_ptr()) })
    }

    pub fn call(&self, seq: i64, cmd: &str, args_json: &str) -> Result<i32> {
        let c_cmd = CString::new(cmd)?;
        let c_args = CString::new(args_json)?;
        Ok(unsafe { (self.fn_call)(seq, c_cmd.as_ptr(), c_args.as_ptr()) })
    }

    #[allow(dead_code)]
    pub fn cancel(&self, seq: i64) {
        unsafe { (self.fn_cancel)(seq) }
    }

    /// 取下一条事件。内部通过 RAII 在读取 UTF-8 后立刻调用 `lp_free`,防止 C 堆内存泄漏。
    pub fn next_event(&self, timeout_ms: i32) -> Option<String> {
        let ptr = unsafe { (self.fn_next_event)(timeout_ms) };
        if ptr.is_null() {
            return None;
        }
        let _guard = CoreStrGuard {
            ptr,
            free_fn: self.fn_free,
        };
        let s = unsafe { CStr::from_ptr(ptr) }.to_string_lossy().into_owned();
        Some(s)
    }

    pub fn shutdown(&self) {
        unsafe { (self.fn_shutdown)() }
    }

    pub fn set_surface(&self, kind: i32, handle: i64, w: i32, h: i32) -> i32 {
        unsafe { (self.fn_set_surface)(kind, handle, w, h) }
    }
}

struct CoreStrGuard {
    ptr: *mut c_char,
    free_fn: unsafe extern "C" fn(*mut c_char),
}

impl Drop for CoreStrGuard {
    fn drop(&mut self) {
        if !self.ptr.is_null() {
            unsafe { (self.free_fn)(self.ptr) };
        }
    }
}
