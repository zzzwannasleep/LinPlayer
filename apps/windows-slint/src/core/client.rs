use std::collections::{HashMap, VecDeque};
use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, Condvar, Mutex, RwLock, mpsc};
use std::thread::{self, JoinHandle};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use anyhow::{Result, bail};
use linplayer_core::{LP_ABI, LinPlayerCommands};
use serde_json::Value;

use super::ffi::LpCoreLib;

const EVENT_DISPATCH_CAP: usize = 256;
const LOG_MAX_BYTES: u64 = 4 * 1024 * 1024;

#[derive(Debug, Clone)]
pub struct CoreError {
    pub code: String,
    pub message: String,
    pub detail: Option<String>,
    #[allow(dead_code)]
    pub retryable: bool,
}

impl CoreError {
    /// 与 C# 端 CoreClient.CoreException.Advice 对齐:固定建议不能盖掉核心层给的真实原因。
    pub fn advice(&self) -> String {
        let what = match self.code.as_str() {
            "E_AUTH" => "登录状态失效或凭据不对,请重新登录",
            "E_NETWORK" => "连不上服务器",
            "E_UNSUPPORTED" => "这台服务器或这个平台不支持这项功能",
            "E_NOTFOUND" => "找不到这个内容",
            "E_PERMISSION" => "当前账号没有权限",
            "E_TIMEOUT" => "操作超时，请稍后重试",
            "E_SHUTDOWN" => "核心服务已停止",
            _ => "",
        };
        let mut why = self.message.trim().to_string();
        if let Some(d) = &self.detail {
            let d = d.trim();
            if !d.is_empty() {
                if why.is_empty() {
                    why = d.to_string();
                } else {
                    why = format!("{why} ({d})");
                }
            }
        }
        if what.is_empty() {
            return if why.is_empty() {
                format!("出错了 ({})", self.code)
            } else {
                why
            };
        }
        if !why.is_empty() && why != what {
            format!("{what} —— {why}")
        } else {
            what.to_string()
        }
    }
}

impl fmt::Display for CoreError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}", self.advice())
    }
}

impl std::error::Error for CoreError {}

#[derive(Debug, Clone)]
pub struct CoreEvent {
    pub name: String,
    pub data: Value,
}

type EventListener = Arc<dyn Fn(&CoreEvent) + Send + Sync>;
type PartialCallback = Arc<dyn Fn(Value) + Send + Sync>;

/// 有界事件派发队列（满时丢弃最旧事件，对齐 Android `MutableSharedFlow`），
/// 彻底解耦 `pump_loop` 与业务监听器，消除监听器慢操作或回调 `CoreClient` 导致的死锁。
struct EventQueue {
    state: Mutex<(VecDeque<CoreEvent>, bool)>,
    cv: Condvar,
    cap: usize,
}

impl EventQueue {
    fn new(cap: usize) -> Self {
        Self {
            state: Mutex::new((VecDeque::with_capacity(cap), false)),
            cv: Condvar::new(),
            cap: cap.max(1),
        }
    }

    fn push(&self, ev: CoreEvent) {
        let mut g = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if g.1 {
            return;
        }
        while g.0.len() >= self.cap {
            g.0.pop_front();
        }
        g.0.push_back(ev);
        self.cv.notify_one();
    }

    fn pop(&self) -> Option<CoreEvent> {
        let mut g = self.state.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if let Some(ev) = g.0.pop_front() {
                return Some(ev);
            }
            if g.1 {
                return None;
            }
            g = self.cv.wait(g).unwrap_or_else(|e| e.into_inner());
        }
    }

    fn close(&self) {
        let mut g = self.state.lock().unwrap_or_else(|e| e.into_inner());
        g.1 = true;
        self.cv.notify_all();
    }
}

/// 轻量级单备份轮转日志文件（供核心层 `"log"` 事件落盘，不阻塞播放事件流）。
struct RotatingLog {
    path: PathBuf,
    backup_path: PathBuf,
    max_bytes: u64,
    written: u64,
    file: Option<File>,
}

impl RotatingLog {
    fn new(log_dir: &Path, max_bytes: u64) -> Self {
        let path = log_dir.join("core.log");
        let backup_path = log_dir.join("core.log.1");
        let written = fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
        Self {
            path,
            backup_path,
            max_bytes: max_bytes.max(4096),
            written,
            file: None,
        }
    }

    fn write_line(&mut self, level: &str, msg: &str) {
        if self.written >= self.max_bytes {
            self.file = None;
            let _ = fs::remove_file(&self.backup_path);
            let _ = fs::rename(&self.path, &self.backup_path);
            self.written = 0;
        }
        if self.file.is_none() {
            if let Some(parent) = self.path.parent() {
                let _ = fs::create_dir_all(parent);
            }
            self.file = OpenOptions::new()
                .create(true)
                .append(true)
                .open(&self.path)
                .ok();
        }
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        let line = format!("[{ts}] [{level}] {msg}\n");
        if let Some(f) = self.file.as_mut() {
            if f.write_all(line.as_bytes()).is_ok() {
                self.written = self.written.saturating_add(line.len() as u64);
            }
        }
    }
}

struct Inner {
    lib: LpCoreLib,
    seq: AtomicI64,
    stopped: AtomicBool,
    pending: Mutex<HashMap<i64, mpsc::Sender<Result<Value, CoreError>>>>,
    partials: Mutex<HashMap<i64, PartialCallback>>,
    listeners: RwLock<Vec<EventListener>>,
    event_queue: EventQueue,
    log: Mutex<RotatingLog>,
    local_base_url: RwLock<String>,
    local_token: RwLock<String>,
}

/// 命令通道 + 单线程事件泵 + 独立有界异步派发线程(SPEC §5.6)。
#[derive(Clone)]
pub struct CoreClient {
    inner: Arc<Inner>,
    pump: Arc<Mutex<Option<JoinHandle<()>>>>,
    dispatcher: Arc<Mutex<Option<JoinHandle<()>>>>,
}

fn shutdown_error(message: &str) -> CoreError {
    CoreError {
        code: "E_SHUTDOWN".into(),
        message: message.into(),
        detail: None,
        retryable: false,
    }
}

fn drain_pending_shutdown(inner: &Inner) {
    let waiters: Vec<_> = {
        let mut pending = inner.pending.lock().unwrap_or_else(|e| e.into_inner());
        pending.drain().map(|(_, tx)| tx).collect()
    };
    inner.partials.lock().unwrap_or_else(|e| e.into_inner()).clear();
    for tx in waiters {
        let _ = tx.send(Err(shutdown_error("核心层已关闭")));
    }
}

impl CoreClient {
    pub fn start(core_dll: &Path, data_dir: &Path, version: &str) -> Result<Self> {
        let lib = LpCoreLib::load(core_dll)?;

        let core_abi = lib.abi_version();
        if core_abi != LP_ABI {
            bail!(
                "核心层 ABI 不兼容: 宿主期望 {LP_ABI}, 核心库为 {core_abi}。请同步重建 lpcore.dll 与前端绑定。"
            );
        }

        let cfg = serde_json::json!({
            "dataDir": data_dir.to_string_lossy(),
            "platform": "windows",
            "version": version,
        })
        .to_string();

        let rc = lib.init(&cfg)?;
        if rc != 0 {
            bail!("lp_init 失败, 错误码 {rc}");
        }

        let inner = Arc::new(Inner {
            lib,
            seq: AtomicI64::new(0),
            stopped: AtomicBool::new(false),
            pending: Mutex::new(HashMap::new()),
            partials: Mutex::new(HashMap::new()),
            listeners: RwLock::new(Vec::new()),
            event_queue: EventQueue::new(EVENT_DISPATCH_CAP),
            log: Mutex::new(RotatingLog::new(&data_dir.join("logs"), LOG_MAX_BYTES)),
            local_base_url: RwLock::new(String::new()),
            local_token: RwLock::new(String::new()),
        });

        let dispatch_inner = Arc::clone(&inner);
        let dispatch_handle = thread::Builder::new()
            .name("lp-event-dispatch".into())
            .spawn(move || dispatch_loop(dispatch_inner))?;

        let pump_inner = Arc::clone(&inner);
        let pump_handle = thread::Builder::new()
            .name("lp-event-pump".into())
            .spawn(move || pump_loop(pump_inner))?;

        Ok(Self {
            inner,
            pump: Arc::new(Mutex::new(Some(pump_handle))),
            dispatcher: Arc::new(Mutex::new(Some(dispatch_handle))),
        })
    }

    pub fn subscribe<F>(&self, cb: F)
    where
        F: Fn(&CoreEvent) + Send + Sync + 'static,
    {
        let mut list = self.inner.listeners.write().unwrap_or_else(|e| e.into_inner());
        list.push(Arc::new(cb));
    }

    #[allow(dead_code)]
    pub fn local_base_url(&self) -> String {
        self.inner
            .local_base_url
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }

    #[allow(dead_code)]
    pub fn local_token(&self) -> String {
        self.inner
            .local_token
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }

    /// 绑定或解绑原生 Win32 HWND(kind=2 绑定,kind=0 同步阻塞解绑)。
    pub fn set_surface(&self, kind: i32, hwnd: isize, width: i32, height: i32) -> i32 {
        self.inner.lib.set_surface(kind, hwnd as i64, width, height)
    }

    /// 带超时的命令调用：超时主动调用 `lp_cancel(seq)` 并清理 `pending`/`partials`。
    #[allow(dead_code)]
    pub fn call_timeout(
        &self,
        command: &str,
        args: Value,
        timeout: Duration,
    ) -> Result<Value, CoreError> {
        self.call_impl(command, args, Some(timeout), None)
    }

    #[allow(dead_code)]
    pub fn call_with_partial<F>(&self, command: &str, args: Value, on_partial: F) -> Result<Value, CoreError>
    where
        F: Fn(Value) + Send + Sync + 'static,
    {
        self.call_impl(command, args, None, Some(Arc::new(on_partial)))
    }

    fn call_impl(
        &self,
        command: &str,
        args: Value,
        timeout: Option<Duration>,
        on_partial: Option<PartialCallback>,
    ) -> Result<Value, CoreError> {
        if self.inner.stopped.load(Ordering::Acquire) {
            return Err(shutdown_error("核心层事件通道已关闭"));
        }
        let seq = self.inner.seq.fetch_add(1, Ordering::Relaxed) + 1;
        let (tx, rx) = mpsc::channel();
        let has_partial = on_partial.is_some();
        {
            self.inner
                .pending
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .insert(seq, tx);
            if let Some(cb) = on_partial {
                self.inner
                    .partials
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .insert(seq, cb);
            }
        }
        // 二次检查避免与 shutdown() 并发竞态导致挂死
        if self.inner.stopped.load(Ordering::Acquire) {
            self.inner.pending.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
            if has_partial {
                self.inner.partials.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
            }
            return Err(shutdown_error("核心层事件通道已关闭"));
        }

        let args_str = if args.is_null() {
            "{}".to_string()
        } else {
            args.to_string()
        };
        let rc = match self.inner.lib.call(seq, command, &args_str) {
            Ok(rc) => rc,
            Err(e) => {
                self.inner.pending.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
                if has_partial {
                    self.inner.partials.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
                }
                return Err(CoreError {
                    code: "E_INVALID".into(),
                    message: format!("命令参数编码失败: {e}"),
                    detail: None,
                    retryable: false,
                });
            }
        };
        if rc != 0 {
            self.inner.pending.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
            if has_partial {
                self.inner.partials.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
            }
            return Err(CoreError {
                code: "E_INTERNAL".into(),
                message: format!("lp_call({command}) 返回错误码 {rc}"),
                detail: None,
                retryable: false,
            });
        }

        let res = match timeout {
            Some(dur) => match rx.recv_timeout(dur) {
                Ok(r) => r,
                Err(mpsc::RecvTimeoutError::Timeout) => {
                    self.inner.lib.cancel(seq);
                    self.inner.pending.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
                    self.inner.partials.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
                    Err(CoreError {
                        code: "E_TIMEOUT".into(),
                        message: format!("命令 {command} 执行超时 ({}ms)", dur.as_millis()),
                        detail: None,
                        retryable: true,
                    })
                }
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    self.inner.pending.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
                    Err(shutdown_error("核心层事件通道已关闭"))
                }
            },
            None => rx
                .recv()
                .unwrap_or_else(|_| Err(shutdown_error("核心层事件通道已关闭"))),
        };
        if has_partial {
            self.inner.partials.lock().unwrap_or_else(|e| e.into_inner()).remove(&seq);
        }
        res
    }

    pub fn shutdown(&self) {
        if self.inner.stopped.swap(true, Ordering::SeqCst) {
            return;
        }
        self.inner.lib.shutdown();
        drain_pending_shutdown(&self.inner);
        self.inner.event_queue.close();
        let cur_tid = thread::current().id();
        if let Some(h) = self.pump.lock().unwrap_or_else(|e| e.into_inner()).take() {
            if h.thread().id() != cur_tid {
                let _ = h.join();
            }
        }
        if let Some(h) = self.dispatcher.lock().unwrap_or_else(|e| e.into_inner()).take() {
            if h.thread().id() != cur_tid {
                let _ = h.join();
            }
        }
    }
}

impl LinPlayerCommands for CoreClient {
    type Error = CoreError;

    fn call(&self, command: &str, args: Value) -> Result<Value, Self::Error> {
        self.call_impl(command, args, None, None)
    }
}

fn dispatch_loop(inner: Arc<Inner>) {
    while let Some(ev) = inner.event_queue.pop() {
        let snapshot: Vec<EventListener> = inner
            .listeners
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone();
        for cb in &snapshot {
            let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| cb(&ev)));
        }
    }
}

fn record_core_log(inner: &Inner, data: &Value) {
    let level = data
        .get("level")
        .and_then(Value::as_str)
        .unwrap_or("info");
    let msg = data
        .get("msg")
        .or_else(|| data.get("message"))
        .and_then(Value::as_str)
        .unwrap_or("");
    if msg.is_empty() {
        return;
    }
    inner
        .log
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .write_line(level, msg);
    #[cfg(debug_assertions)]
    eprintln!("[lpcore:{level}] {msg}");
}

fn pump_loop(inner: Arc<Inner>) {
    while !inner.stopped.load(Ordering::Relaxed) {
        let Some(raw) = inner.lib.next_event(250) else {
            continue;
        };
        let Ok(doc) = serde_json::from_str::<Value>(&raw) else {
            continue;
        };
        let t = doc.get("t").and_then(Value::as_str).unwrap_or("");
        match t {
            "eof" => {
                break;
            }
            "log" => {
                let payload = doc.get("data").unwrap_or(&doc);
                record_core_log(&inner, payload);
            }
            "result" => {
                let Some(seq) = doc.get("seq").and_then(Value::as_i64) else {
                    continue;
                };
                let ok = doc.get("ok").and_then(Value::as_bool).unwrap_or(false);
                let out = if ok {
                    Ok(doc.get("data").cloned().unwrap_or(Value::Null))
                } else {
                    let err_obj = doc.get("err");
                    Err(CoreError {
                        code: err_obj
                            .and_then(|e| e.get("code"))
                            .and_then(Value::as_str)
                            .unwrap_or("E_INTERNAL")
                            .to_string(),
                        message: err_obj
                            .and_then(|e| e.get("msg"))
                            .and_then(Value::as_str)
                            .unwrap_or("未知错误")
                            .to_string(),
                        detail: err_obj
                            .and_then(|e| e.get("detail"))
                            .and_then(Value::as_str)
                            .map(ToString::to_string),
                        retryable: err_obj
                            .and_then(|e| e.get("retryable"))
                            .and_then(Value::as_bool)
                            .unwrap_or(false),
                    })
                };
                let tx = inner
                    .pending
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .remove(&seq);
                if let Some(tx) = tx {
                    let _ = tx.send(out);
                }
            }
            "partial" => {
                if let Some(seq) = doc.get("seq").and_then(Value::as_i64) {
                    let data = doc.get("data").cloned().unwrap_or(Value::Null);
                    let cb = inner
                        .partials
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .get(&seq)
                        .cloned();
                    if let Some(cb) = cb {
                        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| cb(data)));
                    }
                }
            }
            "event" => {
                let name = doc
                    .get("name")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                let data = doc.get("data").cloned().unwrap_or(Value::Null);

                if name == "log" {
                    record_core_log(&inner, &data);
                    continue;
                }

                if name == "localserve.ready" {
                    if let Some(u) = data.get("baseUrl").and_then(Value::as_str) {
                        *inner.local_base_url.write().unwrap_or_else(|e| e.into_inner()) =
                            u.to_string();
                    }
                    if let Some(tok) = data.get("token").and_then(Value::as_str) {
                        *inner.local_token.write().unwrap_or_else(|e| e.into_inner()) =
                            tok.to_string();
                    }
                }

                inner.event_queue.push(CoreEvent { name, data });
            }
            _ => {}
        }
    }
    // 无论是收到 "eof" 还是主动 stop，退出泵时都排空残余 pending 并关闭异步派发队列
    drain_pending_shutdown(&inner);
    inner.event_queue.close();
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn event_queue_drops_oldest_when_full() {
        let q = EventQueue::new(3);
        for i in 0..5 {
            q.push(CoreEvent {
                name: format!("ev-{i}"),
                data: json!(i),
            });
        }
        q.close();
        let mut names = Vec::new();
        while let Some(ev) = q.pop() {
            names.push(ev.name);
        }
        assert_eq!(names, vec!["ev-2", "ev-3", "ev-4"]);
    }

    #[test]
    fn rotating_log_rolls_over_at_limit() {
        let dir = std::env::temp_dir().join(format!("lp_client_log_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let mut log = RotatingLog::new(&dir, 4096);
        let payload = "x".repeat(512);
        for _ in 0..12 {
            log.write_line("info", &payload);
        }
        assert!(dir.join("core.log").exists());
        assert!(dir.join("core.log.1").exists());
        let _ = fs::remove_dir_all(&dir);
    }
}
