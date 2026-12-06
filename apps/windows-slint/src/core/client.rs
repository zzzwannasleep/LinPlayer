use std::collections::HashMap;
use std::fmt;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, Mutex, RwLock, mpsc};
use std::thread::{self, JoinHandle};

use anyhow::{Result, bail};
use linplayer_core::{LP_ABI, LinPlayerCommands};
use serde_json::Value;

use super::ffi::LpCoreLib;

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

type EventListener = Box<dyn Fn(&CoreEvent) + Send + Sync>;

struct Inner {
    lib: LpCoreLib,
    seq: AtomicI64,
    stopped: AtomicBool,
    pending: Mutex<HashMap<i64, mpsc::Sender<Result<Value, CoreError>>>>,
    partials: Mutex<HashMap<i64, Box<dyn Fn(Value) + Send + Sync>>>,
    listeners: RwLock<Vec<EventListener>>,
    local_base_url: RwLock<String>,
    local_token: RwLock<String>,
}

/// 命令通道 + 单线程事件泵(SPEC §5.6)。
#[derive(Clone)]
pub struct CoreClient {
    inner: Arc<Inner>,
    pump: Arc<Mutex<Option<JoinHandle<()>>>>,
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
            local_base_url: RwLock::new(String::new()),
            local_token: RwLock::new(String::new()),
        });

        let pump_inner = Arc::clone(&inner);
        let handle = thread::Builder::new()
            .name("lp-event-pump".into())
            .spawn(move || pump_loop(pump_inner))?;

        Ok(Self {
            inner,
            pump: Arc::new(Mutex::new(Some(handle))),
        })
    }

    pub fn subscribe<F>(&self, cb: F)
    where
        F: Fn(&CoreEvent) + Send + Sync + 'static,
    {
        if let Ok(mut list) = self.inner.listeners.write() {
            list.push(Box::new(cb));
        }
    }

    #[allow(dead_code)]
    pub fn local_base_url(&self) -> String {
        self.inner
            .local_base_url
            .read()
            .map(|s| s.clone())
            .unwrap_or_default()
    }

    #[allow(dead_code)]
    pub fn local_token(&self) -> String {
        self.inner
            .local_token
            .read()
            .map(|s| s.clone())
            .unwrap_or_default()
    }

    /// 绑定或解绑原生 Win32 HWND(kind=2 绑定,kind=0 同步阻塞解绑)。
    pub fn set_surface(&self, kind: i32, hwnd: isize, width: i32, height: i32) -> i32 {
        self.inner.lib.set_surface(kind, hwnd as i64, width, height)
    }

    #[allow(dead_code)]
    pub fn call_with_partial<F>(&self, command: &str, args: Value, on_partial: F) -> Result<Value, CoreError>
    where
        F: Fn(Value) + Send + Sync + 'static,
    {
        let seq = self.inner.seq.fetch_add(1, Ordering::Relaxed) + 1;
        let (tx, rx) = mpsc::channel();
        {
            self.inner.pending.lock().unwrap().insert(seq, tx);
            self.inner
                .partials
                .lock()
                .unwrap()
                .insert(seq, Box::new(on_partial));
        }
        let args_str = if args.is_null() {
            "{}".to_string()
        } else {
            args.to_string()
        };
        let rc = self.inner.lib.call(seq, command, &args_str).map_err(|e| CoreError {
            code: "E_INVALID".into(),
            message: format!("命令参数编码失败: {e}"),
            detail: None,
            retryable: false,
        })?;
        if rc != 0 {
            self.inner.pending.lock().unwrap().remove(&seq);
            self.inner.partials.lock().unwrap().remove(&seq);
            return Err(CoreError {
                code: "E_INTERNAL".into(),
                message: format!("lp_call({command}) 返回错误码 {rc}"),
                detail: None,
                retryable: false,
            });
        }

        let res = rx.recv().unwrap_or_else(|_| {
            Err(CoreError {
                code: "E_SHUTDOWN".into(),
                message: "核心层事件通道已关闭".into(),
                detail: None,
                retryable: false,
            })
        });
        self.inner.partials.lock().unwrap().remove(&seq);
        res
    }

    pub fn shutdown(&self) {
        if self.inner.stopped.swap(true, Ordering::SeqCst) {
            return;
        }
        self.inner.lib.shutdown();
        if let Some(h) = self.pump.lock().unwrap().take() {
            let _ = h.join();
        }
    }
}

impl LinPlayerCommands for CoreClient {
    type Error = CoreError;

    fn call(&self, command: &str, args: Value) -> Result<Value, Self::Error> {
        let seq = self.inner.seq.fetch_add(1, Ordering::Relaxed) + 1;
        let (tx, rx) = mpsc::channel();
        self.inner.pending.lock().unwrap().insert(seq, tx);

        let args_str = if args.is_null() {
            "{}".to_string()
        } else {
            args.to_string()
        };
        let rc = self.inner.lib.call(seq, command, &args_str).map_err(|e| CoreError {
            code: "E_INVALID".into(),
            message: format!("命令参数编码失败: {e}"),
            detail: None,
            retryable: false,
        })?;
        if rc != 0 {
            self.inner.pending.lock().unwrap().remove(&seq);
            return Err(CoreError {
                code: "E_INTERNAL".into(),
                message: format!("lp_call({command}) 返回错误码 {rc}"),
                detail: None,
                retryable: false,
            });
        }

        rx.recv().unwrap_or_else(|_| {
            Err(CoreError {
                code: "E_SHUTDOWN".into(),
                message: "核心层事件通道已关闭".into(),
                detail: None,
                retryable: false,
            })
        })
    }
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
                if let Some(tx) = inner.pending.lock().unwrap().remove(&seq) {
                    let _ = tx.send(out);
                }
            }
            "partial" => {
                if let Some(seq) = doc.get("seq").and_then(Value::as_i64) {
                    let data = doc.get("data").cloned().unwrap_or(Value::Null);
                    if let Some(cb) = inner.partials.lock().unwrap().get(&seq) {
                        cb(data);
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

                if name == "localserve.ready" {
                    if let Some(u) = data.get("baseUrl").and_then(Value::as_str) {
                        *inner.local_base_url.write().unwrap() = u.to_string();
                    }
                    if let Some(tok) = data.get("token").and_then(Value::as_str) {
                        *inner.local_token.write().unwrap() = tok.to_string();
                    }
                }

                let ev = CoreEvent { name, data };
                if let Ok(list) = inner.listeners.read() {
                    for cb in list.iter() {
                        cb(&ev);
                    }
                }
            }
            _ => {}
        }
    }
}
