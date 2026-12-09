use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::Value;

const MEM_MAX_ENTRIES: usize = 512;
const DISK_MAX_BYTES: u64 = 48 * 1024 * 1024;
const DISK_SWEEP_EVERY_BYTES: u64 = 6 * 1024 * 1024;
const DEFAULT_MAX_STALE: Duration = Duration::from_secs(7 * 24 * 3600);
/// 后台慢拉更新任务间的默认间隔，避免静默刷新瞬间打满服务器连接或触发风控。
const BG_MIN_INTERVAL: Duration = Duration::from_millis(240);

#[derive(Clone, Debug)]
pub struct CacheHit {
    pub value: Value,
    pub is_fresh: bool,
}

#[derive(Clone)]
struct MemRecord {
    value: Value,
    updated_ms: u64,
    tick: u64,
}

#[derive(Serialize, Deserialize)]
struct DiskRecord {
    k: String,
    ts: u64,
    v: Value,
}

struct BgJob {
    key: String,
    ready_at: Instant,
    run: Box<dyn FnOnce() + Send>,
}

struct MetaStore {
    dir: PathBuf,
    mem: HashMap<String, MemRecord>,
    tick: u64,
    written_since_sweep: u64,
    bg_inflight: HashSet<String>,
    bg_queue: VecDeque<BgJob>,
    bg_next_at: Instant,
    shutdown: bool,
}

pub struct MetaCache {
    state: Mutex<MetaStore>,
    cv: Condvar,
    bg_interval: Duration,
}

static GLOBAL_META: OnceLock<Arc<MetaCache>> = OnceLock::new();

pub fn init(data_dir: &Path) {
    let dir = data_dir.join("cache").join("meta");
    let _ = fs::create_dir_all(&dir);
    let _ = GLOBAL_META.get_or_init(|| MetaCache::new(dir, BG_MIN_INTERVAL));
}

fn global() -> Option<&'static Arc<MetaCache>> {
    GLOBAL_META.get()
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// 128-bit 双 FNV-1a 哈希，零外部依赖生成稳定定长文件名，且磁盘文件内附原始 key 二次校验防碰撞。
fn hash_key(key: &str) -> String {
    let mut h1: u64 = 0xcbf29ce484222325;
    let mut h2: u64 = 0x84222325cbf29ce4;
    for &b in key.as_bytes() {
        h1 ^= b as u64;
        h1 = h1.wrapping_mul(0x100000001b3);
        h2 = h2.wrapping_mul(0x100000001b3);
        h2 ^= (b ^ 0x5a) as u64;
    }
    format!("{h1:016x}{h2:016x}")
}

fn file_for(dir: &Path, key: &str) -> PathBuf {
    dir.join(format!("{}.json", hash_key(key)))
}

impl MetaCache {
    fn new(dir: PathBuf, bg_interval: Duration) -> Arc<Self> {
        let _ = fs::create_dir_all(&dir);
        let cache = Arc::new(Self {
            state: Mutex::new(MetaStore {
                dir,
                mem: HashMap::new(),
                tick: 0,
                written_since_sweep: 0,
                bg_inflight: HashSet::new(),
                bg_queue: VecDeque::new(),
                bg_next_at: Instant::now(),
                shutdown: false,
            }),
            cv: Condvar::new(),
            bg_interval,
        });
        let worker = Arc::clone(&cache);
        let _ = std::thread::Builder::new()
            .name("lp-meta-bg".into())
            .spawn(move || worker.bg_loop());
        cache
    }

    #[cfg(test)]
    fn shutdown(&self) {
        if let Ok(mut st) = self.state.lock() {
            st.shutdown = true;
            self.cv.notify_all();
        }
    }

    fn bg_loop(&self) {
        loop {
            let job = {
                let mut st = self.state.lock().unwrap();
                loop {
                    if st.shutdown {
                        return;
                    }
                    let now = Instant::now();
                    // 优先找到最早到点（ready_at <= now）的任务
                    if let Some(pos) = st.bg_queue.iter().position(|j| j.ready_at <= now) {
                        if now < st.bg_next_at {
                            let wait = st.bg_next_at - now;
                            let (g, _) = self.cv.wait_timeout(st, wait).unwrap();
                            st = g;
                            continue;
                        }
                        st.bg_next_at = now + self.bg_interval;
                        break st.bg_queue.remove(pos).unwrap();
                    }
                    // 没有已到点任务：若有延迟任务则等到最早 ready_at，否则休眠等待
                    if let Some(min_ready) = st.bg_queue.iter().map(|j| j.ready_at).min() {
                        let wait = min_ready.saturating_duration_since(now);
                        let (g, _) = self.cv.wait_timeout(st, wait).unwrap();
                        st = g;
                    } else {
                        st = self.cv.wait(st).unwrap();
                    }
                }
            };

            let key = job.key;
            (job.run)();

            if let Ok(mut st) = self.state.lock() {
                st.bg_inflight.remove(&key);
            }
        }
    }

    fn insert_mem_locked(st: &mut MetaStore, key: String, value: Value, updated_ms: u64) {
        if st.mem.len() >= MEM_MAX_ENTRIES && !st.mem.contains_key(&key) {
            if let Some(oldest) = st
                .mem
                .iter()
                .min_by_key(|(_, rec)| rec.tick)
                .map(|(k, _)| k.clone())
            {
                st.mem.remove(&oldest);
            }
        }
        st.tick += 1;
        let tick = st.tick;
        st.mem.insert(
            key,
            MemRecord {
                value,
                updated_ms,
                tick,
            },
        );
    }

    pub fn get(&self, key: &str, fresh_ttl: Duration, max_stale: Duration) -> Option<CacheHit> {
        let now_ms = now_unix_ms();
        let dir = {
            let mut st = self.state.lock().unwrap();
            if let Some(rec) = st.mem.get(key) {
                let age_ms = now_ms.saturating_sub(rec.updated_ms);
                let age = Duration::from_millis(age_ms);
                if age <= max_stale {
                    let value = rec.value.clone();
                    st.tick += 1;
                    let tick = st.tick;
                    if let Some(r) = st.mem.get_mut(key) {
                        r.tick = tick;
                    }
                    return Some(CacheHit {
                        value,
                        is_fresh: age <= fresh_ttl,
                    });
                } else {
                    st.mem.remove(key);
                }
            }
            st.dir.clone()
        };

        // L2 磁盘层回查
        let path = file_for(&dir, key);
        let raw = fs::read_to_string(&path).ok()?;
        let rec: DiskRecord = match serde_json::from_str(&raw) {
            Ok(r) => r,
            Err(_) => {
                let _ = fs::remove_file(&path);
                return None;
            }
        };
        if rec.k != key {
            return None;
        }
        let age_ms = now_ms.saturating_sub(rec.ts);
        let age = Duration::from_millis(age_ms);
        if age > max_stale {
            let _ = fs::remove_file(&path);
            return None;
        }
        if let Ok(mut st) = self.state.lock() {
            Self::insert_mem_locked(&mut st, key.to_string(), rec.v.clone(), rec.ts);
        }
        Some(CacheHit {
            value: rec.v,
            is_fresh: age <= fresh_ttl,
        })
    }

    pub fn put(&self, key: &str, value: Value) {
        let now_ms = now_unix_ms();
        let dir = {
            let mut st = self.state.lock().unwrap();
            Self::insert_mem_locked(&mut st, key.to_string(), value.clone(), now_ms);
            st.dir.clone()
        };

        let _ = fs::create_dir_all(&dir);
        let path = file_for(&dir, key);
        let rec = DiskRecord {
            k: key.to_string(),
            ts: now_ms,
            v: value,
        };
        let Ok(bytes) = serde_json::to_vec(&rec) else {
            return;
        };
        let tmp = path.with_extension(format!(
            "tmp.{}",
            now_ms.wrapping_add(std::process::id() as u64)
        ));
        if fs::write(&tmp, &bytes).is_ok() {
            if fs::rename(&tmp, &path).is_err() {
                // Windows 上目标文件已存在时 rename 可能失败，兜底覆盖写
                let _ = fs::remove_file(&path);
                if fs::rename(&tmp, &path).is_err() {
                    let _ = fs::remove_file(&tmp);
                    return;
                }
            }
            let should_sweep = {
                let mut st = self.state.lock().unwrap();
                st.written_since_sweep = st.written_since_sweep.saturating_add(bytes.len() as u64);
                if st.written_since_sweep >= DISK_SWEEP_EVERY_BYTES {
                    st.written_since_sweep = 0;
                    true
                } else {
                    false
                }
            };
            if should_sweep {
                let sweep_dir = dir;
                std::thread::spawn(move || sweep_disk(&sweep_dir));
            }
        }
    }

    pub fn invalidate(&self, key: &str) {
        let dir = {
            let mut st = self.state.lock().unwrap();
            st.mem.remove(key);
            st.dir.clone()
        };
        let _ = fs::remove_file(file_for(&dir, key));
    }

    pub fn invalidate_prefix(&self, prefix: &str) {
        let dir = {
            let mut st = self.state.lock().unwrap();
            let removed: Vec<String> = st
                .mem
                .keys()
                .filter(|k| k.starts_with(prefix))
                .cloned()
                .collect();
            for k in &removed {
                st.mem.remove(k);
            }
            let dir = st.dir.clone();
            drop(st);
            for k in removed {
                let _ = fs::remove_file(file_for(&dir, &k));
            }
            dir
        };
        // 同步清掉尚未加载进内存的磁盘同前缀记录
        if let Ok(rd) = fs::read_dir(&dir) {
            for ent in rd.flatten() {
                let p = ent.path();
                if p.extension().and_then(|s| s.to_str()) != Some("json") {
                    continue;
                }
                if let Ok(raw) = fs::read_to_string(&p) {
                    if let Ok(rec) = serde_json::from_str::<DiskRecord>(&raw) {
                        if rec.k.starts_with(prefix) {
                            let _ = fs::remove_file(&p);
                        }
                    }
                }
            }
        }
    }

    pub fn clear_all(&self) {
        let dir = {
            let mut st = self.state.lock().unwrap();
            st.mem.clear();
            st.written_since_sweep = 0;
            st.dir.clone()
        };
        if let Ok(rd) = fs::read_dir(&dir) {
            for ent in rd.flatten() {
                let _ = fs::remove_file(ent.path());
            }
        }
    }

    /// 安排一个后台慢拉更新任务：同 key 自动去重，按固定节流节奏错峰执行，绝不阻塞主交互。
    pub fn schedule_bg_refresh<F>(&self, key: String, initial_delay: Duration, task: F)
    where
        F: FnOnce() + Send + 'static,
    {
        let mut st = self.state.lock().unwrap();
        if !st.bg_inflight.insert(key.clone()) {
            return;
        }
        st.bg_queue.push_back(BgJob {
            key,
            ready_at: Instant::now() + initial_delay,
            run: Box::new(task),
        });
        self.cv.notify_one();
    }
}

fn sweep_disk(dir: &Path) {
    let Ok(rd) = fs::read_dir(dir) else {
        return;
    };
    let mut entries: Vec<(SystemTime, u64, PathBuf)> = Vec::new();
    let mut total: u64 = 0;
    let now = SystemTime::now();
    for ent in rd.flatten() {
        let p = ent.path();
        let Ok(meta) = ent.metadata() else {
            continue;
        };
        if !meta.is_file() {
            continue;
        }
        let mt = meta.modified().unwrap_or(UNIX_EPOCH);
        if now.duration_since(mt).unwrap_or_default() > DEFAULT_MAX_STALE {
            let _ = fs::remove_file(&p);
            continue;
        }
        total = total.saturating_add(meta.len());
        entries.push((mt, meta.len(), p));
    }
    if total <= DISK_MAX_BYTES {
        return;
    }
    entries.sort_by_key(|(mt, _, _)| *mt);
    let target = DISK_MAX_BYTES * 9 / 10;
    for (_, sz, p) in entries {
        if total <= target {
            break;
        }
        if fs::remove_file(&p).is_ok() {
            total = total.saturating_sub(sz);
        }
    }
}

pub fn get(key: &str, fresh_ttl: Duration) -> Option<CacheHit> {
    get_with_stale(key, fresh_ttl, DEFAULT_MAX_STALE)
}

pub fn get_with_stale(key: &str, fresh_ttl: Duration, max_stale: Duration) -> Option<CacheHit> {
    global()?.get(key, fresh_ttl, max_stale)
}

pub fn put(key: &str, value: Value) {
    if let Some(c) = global() {
        c.put(key, value);
    }
}

pub fn invalidate(key: &str) {
    if let Some(c) = global() {
        c.invalidate(key);
    }
}

pub fn invalidate_prefix(prefix: &str) {
    if let Some(c) = global() {
        c.invalidate_prefix(prefix);
    }
}

pub fn clear_all() {
    if let Some(c) = global() {
        c.clear_all();
    }
}

pub fn schedule_bg_refresh<F>(key: impl Into<String>, initial_delay: Duration, task: F)
where
    F: FnOnce() + Send + 'static,
{
    if let Some(c) = global() {
        c.schedule_bg_refresh(key.into(), initial_delay, task);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::mpsc;

    fn temp_dir(tag: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!(
            "lp_metacache_{tag}_{}_{}",
            std::process::id(),
            now_unix_ms()
        ));
        let _ = fs::remove_dir_all(&p);
        fs::create_dir_all(&p).unwrap();
        p
    }

    #[test]
    fn persists_to_disk_and_distinguishes_fresh_vs_stale() {
        let dir = temp_dir("persist");
        let mc = MetaCache::new(dir.clone(), Duration::from_millis(10));
        mc.put("acct|home:views", json!([{"id": "1", "name": "电影"}]));

        // L1 命中且新鲜
        let hit = mc
            .get("acct|home:views", Duration::from_secs(60), Duration::from_secs(3600))
            .unwrap();
        assert!(hit.is_fresh);
        assert_eq!(hit.value[0]["name"], "电影");

        // 清空 L1 模拟重启，应从 L2 磁盘层恢复
        mc.state.lock().unwrap().mem.clear();
        let hit2 = mc
            .get("acct|home:views", Duration::from_secs(0), Duration::from_secs(3600))
            .unwrap();
        assert_eq!(hit2.value[0]["id"], "1");

        // 精准失效
        mc.invalidate("acct|home:views");
        assert!(
            mc.get("acct|home:views", Duration::from_secs(60), Duration::from_secs(3600))
                .is_none()
        );
        mc.shutdown();
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn deduplicates_and_paces_background_refresh() {
        let dir = temp_dir("bg");
        let mc = MetaCache::new(dir.clone(), Duration::from_millis(60));
        let ran = Arc::new(AtomicUsize::new(0));
        let (tx, rx) = mpsc::channel();

        // 同一 key 连续投递 3 次，应只执行 1 次
        for _ in 0..3 {
            let r = Arc::clone(&ran);
            let tx_c = tx.clone();
            mc.schedule_bg_refresh("k1".into(), Duration::from_millis(10), move || {
                r.fetch_add(1, Ordering::SeqCst);
                let _ = tx_c.send("k1");
            });
        }
        {
            let r = Arc::clone(&ran);
            let tx_c = tx.clone();
            mc.schedule_bg_refresh("k2".into(), Duration::from_millis(10), move || {
                r.fetch_add(1, Ordering::SeqCst);
                let _ = tx_c.send("k2");
            });
        }

        let start = Instant::now();
        let first = rx.recv_timeout(Duration::from_secs(3)).unwrap();
        let second = rx.recv_timeout(Duration::from_secs(3)).unwrap();
        let elapsed = start.elapsed();

        assert_eq!((first, second), ("k1", "k2"));
        assert_eq!(ran.load(Ordering::SeqCst), 2);
        assert!(
            elapsed >= Duration::from_millis(50),
            "background refreshes must be gently paced, got {elapsed:?}"
        );
        mc.shutdown();
        let _ = fs::remove_dir_all(&dir);
    }
}
