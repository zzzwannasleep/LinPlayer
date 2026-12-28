use std::cmp::Ordering;
use std::collections::{BinaryHeap, HashMap, HashSet};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::{Duration, Instant};

use super::api::ladder;
use super::fetch::{fetch_once, fetch_with_retry, FetchOutcome};
use super::{
    CachedMatch, DecodedImage, Priority, Scope, CACHE_MAX, CACHE_MAX_BYTES, CACHE_PROBE_WORKERS,
    DEFAULT_BATCH_PAUSE, DEFAULT_BATCH_SIZE, DEFAULT_MIN_MISS_INTERVAL, NEG_CACHE_TTL, RUNGS,
    WORKER_COUNT,
};

#[derive(Clone)]
pub(super) struct SchedulerConfig {
    pub(super) worker_count: usize,
    pub(super) cache_probe_workers: usize,
    pub(super) min_miss_interval: Duration,
    pub(super) batch_size: usize,
    pub(super) batch_pause: Duration,
}

impl Default for SchedulerConfig {
    fn default() -> Self {
        Self {
            worker_count: WORKER_COUNT,
            cache_probe_workers: CACHE_PROBE_WORKERS,
            min_miss_interval: DEFAULT_MIN_MISS_INTERVAL,
            batch_size: DEFAULT_BATCH_SIZE,
            batch_pause: DEFAULT_BATCH_PAUSE,
        }
    }
}

struct Listener {
    scope: Scope,
    generation: u64,
    callback: Box<dyn FnOnce(Option<DecodedImage>) + Send>,
}

#[derive(Clone)]
struct QueueItem {
    priority: Priority,
    seq: u64,
    scope: Scope,
    generation: u64,
    base_url: String,
    token: String,
    upstream_url: String,
    canon_url: String,
    rung: u32,
    cache_key: String,
    retries: u8,
}

impl PartialEq for QueueItem {
    fn eq(&self, other: &Self) -> bool {
        self.priority == other.priority && self.seq == other.seq
    }
}

impl Eq for QueueItem {}

impl PartialOrd for QueueItem {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

/// `BinaryHeap` 是最大堆，反向比较以实现最小 `(priority, seq)` 优先出队：
/// 1. 高优先级先出队；
/// 2. 同优先级严格按 `seq` 从小到大（前面的卡片一定比后面的先发请求）。
impl Ord for QueueItem {
    fn cmp(&self, other: &Self) -> Ordering {
        other
            .priority
            .cmp(&self.priority)
            .then_with(|| other.seq.cmp(&self.seq))
    }
}

pub(super) struct SchedulerState {
    /// `(img, lru_tick, rgba_bytes)`
    pub(super) entries: HashMap<String, (DecodedImage, u64, usize)>,
    pub(super) entry_bytes: usize,
    max_cache_bytes: usize,
    neg_cache: HashMap<String, Instant>,
    /// 多线路归一名映射：线路 origin → 账号主 origin（切线后内存已解码封面 100% 复用）
    origin_aliases: HashMap<String, String>,
    inflight: HashMap<String, Vec<Listener>>,
    in_progress: HashSet<String>,
    /// 快通道：先探测本地磁盘/内存缓存（cache_only=1），零节流秒出图
    cache_queue: BinaryHeap<QueueItem>,
    cache_paused: Vec<QueueItem>,
    /// 慢通道：仅处理真正未命中缓存的回源下载，受单源间隔与批停顿保护
    queue: BinaryHeap<QueueItem>,
    paused: Vec<QueueItem>,
    active_scope: Option<Scope>,
    scope_gens: HashMap<Scope, u64>,
    tick: u64,
    seq: u64,
    miss_in_batch: usize,
    next_miss_at: Instant,
    cooldown_until: Option<Instant>,
    shutdown: bool,
}

fn split_origin(url: &str) -> Option<(String, &str)> {
    let scheme_end = url.find("://")?;
    let after_scheme = &url[scheme_end + 3..];
    let host_end = after_scheme.find(['/', '?', '#']).unwrap_or(after_scheme.len());
    if host_end == 0 {
        return None;
    }
    let origin = url[..scheme_end + 3 + host_end].to_ascii_lowercase();
    let rest = &after_scheme[host_end..];
    Some((origin, rest))
}

fn canonicalize_url(aliases: &HashMap<String, String>, url: &str) -> String {
    if aliases.is_empty() {
        return url.to_string();
    }
    if let Some((origin, rest)) = split_origin(url) {
        if let Some(canon) = aliases.get(&origin) {
            return format!("{canon}{rest}");
        }
    }
    url.to_string()
}

fn max_reusable_rung(want: u32) -> u32 {
    if want <= 450 {
        800
    } else if want <= 800 {
        1440
    } else {
        1920
    }
}

pub(super) struct ImageScheduler {
    pub(super) state: Mutex<SchedulerState>,
    cv: Condvar,
    cfg: SchedulerConfig,
}

impl ImageScheduler {
    pub(super) fn new(cfg: SchedulerConfig) -> Arc<Self> {
        let now = Instant::now();
        let sched = Arc::new(Self {
            state: Mutex::new(SchedulerState {
                entries: HashMap::new(),
                entry_bytes: 0,
                max_cache_bytes: CACHE_MAX_BYTES,
                neg_cache: HashMap::new(),
                origin_aliases: HashMap::new(),
                inflight: HashMap::new(),
                in_progress: HashSet::new(),
                cache_queue: BinaryHeap::new(),
                cache_paused: Vec::new(),
                queue: BinaryHeap::new(),
                paused: Vec::new(),
                active_scope: Some(Scope::Home),
                scope_gens: HashMap::new(),
                tick: 0,
                seq: 0,
                miss_in_batch: 0,
                next_miss_at: now,
                cooldown_until: None,
                shutdown: false,
            }),
            cv: Condvar::new(),
            cfg,
        });

        for i in 0..sched.cfg.cache_probe_workers {
            let s = Arc::clone(&sched);
            let _ = std::thread::Builder::new()
                .name(format!("lp-img-cache-{i}"))
                .spawn(move || s.cache_worker_loop());
        }
        for i in 0..sched.cfg.worker_count.max(1) {
            let s = Arc::clone(&sched);
            let _ = std::thread::Builder::new()
                .name(format!("lp-img-{i}"))
                .spawn(move || s.worker_loop());
        }
        sched
    }

    pub(super) fn set_origin_alias(&self, active_url: &str, canonical_url: &str) {
        let Some((from, _)) = split_origin(active_url) else {
            return;
        };
        let Some((to, _)) = split_origin(canonical_url) else {
            return;
        };
        if from == to {
            return;
        }
        if let Ok(mut st) = self.state.lock() {
            st.origin_aliases.insert(from, to);
        }
    }

    pub(super) fn clear_memory_cache(&self) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        st.entries.clear();
        st.entry_bytes = 0;
        st.neg_cache.clear();
    }

    #[cfg(test)]
    pub(super) fn set_max_cache_bytes(&self, limit: usize) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        st.max_cache_bytes = limit;
    }

    pub(super) fn insert_entry_locked(st: &mut SchedulerState, key: String, img: DecodedImage) {
        let bytes = img.byte_len();
        if let Some((_, _, old_bytes)) = st.entries.remove(&key) {
            st.entry_bytes = st.entry_bytes.saturating_sub(old_bytes);
        }
        while !st.entries.is_empty()
            && (st.entries.len() >= CACHE_MAX
                || st.entry_bytes.saturating_add(bytes) > st.max_cache_bytes)
        {
            if let Some(oldest_key) = st
                .entries
                .iter()
                .min_by_key(|(_, (_, t, _))| *t)
                .map(|(k, _)| k.clone())
            {
                if let Some((_, _, evicted_bytes)) = st.entries.remove(&oldest_key) {
                    st.entry_bytes = st.entry_bytes.saturating_sub(evicted_bytes);
                }
            } else {
                break;
            }
        }
        if bytes <= st.max_cache_bytes {
            st.tick += 1;
            let tick = st.tick;
            st.entries.insert(key, (img, tick, bytes));
            st.entry_bytes = st.entry_bytes.saturating_add(bytes);
        }
    }

    pub(super) fn lookup_best_locked(
        st: &mut SchedulerState,
        upstream_url: &str,
        rung: u32,
    ) -> Option<CachedMatch> {
        let canon = canonicalize_url(&st.origin_aliases, upstream_url);
        let raw_key = format!("{canon}#raw");
        if st.entries.contains_key(&raw_key) {
            st.tick += 1;
            let tick = st.tick;
            if let Some(e) = st.entries.get_mut(&raw_key) {
                e.1 = tick;
                return Some(CachedMatch::Exact(e.0.clone()));
            }
        }
        let exact_key = format!("{canon}#h={rung}");
        if st.entries.contains_key(&exact_key) {
            st.tick += 1;
            let tick = st.tick;
            if let Some(e) = st.entries.get_mut(&exact_key) {
                e.1 = tick;
                return Some(CachedMatch::Exact(e.0.clone()));
            }
        }
        // 向下复用更高清晰度档位（例如详情页加载过 600px，回到首页/媒体库 330px 零开销直接复用）
        let cap = max_reusable_rung(rung);
        for &r in RUNGS {
            if r <= rung || r > cap {
                continue;
            }
            let hi_key = format!("{canon}#h={r}");
            if st.entries.contains_key(&hi_key) {
                st.tick += 1;
                let tick = st.tick;
                if let Some(e) = st.entries.get_mut(&hi_key) {
                    e.1 = tick;
                    return Some(CachedMatch::Exact(e.0.clone()));
                }
            }
        }
        // 找最接近目标清晰度的已有低档位图，供详情页/大图场景先零闪烁展示预览，后台静默升级高清
        for &r in RUNGS.iter().rev() {
            if r >= rung {
                continue;
            }
            let lo_key = format!("{canon}#h={r}");
            if st.entries.contains_key(&lo_key) {
                st.tick += 1;
                let tick = st.tick;
                if let Some(e) = st.entries.get_mut(&lo_key) {
                    e.1 = tick;
                    return Some(CachedMatch::Preview(e.0.clone()));
                }
            }
        }
        None
    }

    #[cfg(test)]
    pub(super) fn shutdown(&self) {
        let mut st = self.state.lock().unwrap();
        st.shutdown = true;
        self.cv.notify_all();
    }

    fn current_gen_locked(st: &SchedulerState, scope: Scope) -> u64 {
        st.scope_gens.get(&scope).copied().unwrap_or(0)
    }

    fn is_scope_runnable_locked(st: &SchedulerState, scope: Scope) -> bool {
        scope == Scope::Global || st.active_scope == Some(scope)
    }

    fn is_gen_valid_locked(st: &SchedulerState, scope: Scope, generation: u64) -> bool {
        scope == Scope::Global || Self::current_gen_locked(st, scope) == generation
    }

    pub(super) fn set_active_scope(&self, scope: Option<Scope>) {
        let mut st = self.state.lock().unwrap();
        if st.active_scope == scope {
            return;
        }
        st.active_scope = scope;
        // 把先前暂停的快慢两路队列项重新检视：属于当前活跃页面的放回优先队列，保持原始 (priority, seq) 顺序
        let old_cache_paused = std::mem::take(&mut st.cache_paused);
        for item in old_cache_paused {
            if !Self::is_gen_valid_locked(&st, item.scope, item.generation) {
                continue;
            }
            if Self::is_scope_runnable_locked(&st, item.scope) {
                st.cache_queue.push(item);
            } else {
                st.cache_paused.push(item);
            }
        }
        let old_paused = std::mem::take(&mut st.paused);
        for item in old_paused {
            if !Self::is_gen_valid_locked(&st, item.scope, item.generation) {
                continue;
            }
            if Self::is_scope_runnable_locked(&st, item.scope) {
                st.queue.push(item);
            } else {
                st.paused.push(item);
            }
        }
        self.cv.notify_all();
    }

    pub(super) fn begin_scope(&self, scope: Scope) -> u64 {
        if scope == Scope::Global {
            return 0;
        }
        let mut st = self.state.lock().unwrap();
        let next = st.scope_gens.get(&scope).copied().unwrap_or(0).wrapping_add(1);
        st.scope_gens.insert(scope, next);

        // 清理该作用域上一代的排队项与监听者，避免切库/重刷后还在浪费旧请求
        let kept_cache: Vec<QueueItem> = st
            .cache_queue
            .drain()
            .filter(|it| it.scope != scope || it.generation == next)
            .collect();
        st.cache_queue = BinaryHeap::from(kept_cache);
        st.cache_paused
            .retain(|it| it.scope != scope || it.generation == next);

        let kept: Vec<QueueItem> = st
            .queue
            .drain()
            .filter(|it| it.scope != scope || it.generation == next)
            .collect();
        st.queue = BinaryHeap::from(kept);
        st.paused
            .retain(|it| it.scope != scope || it.generation == next);
        st.inflight.retain(|_, listeners| {
            listeners.retain(|l| l.scope != scope || l.generation == next);
            !listeners.is_empty()
        });
        next
    }

    pub(super) fn current_generation(&self, scope: Scope) -> u64 {
        let st = self.state.lock().unwrap();
        Self::current_gen_locked(&st, scope)
    }

    pub(super) fn try_cached_best(&self, upstream_url: &str, max_height: u32) -> Option<CachedMatch> {
        if upstream_url.is_empty() {
            return None;
        }
        let rung = ladder(max_height);
        let mut st = self.state.lock().unwrap();
        Self::lookup_best_locked(&mut st, upstream_url, rung)
    }

    pub(super) fn try_cached(&self, upstream_url: &str, max_height: u32) -> Option<DecodedImage> {
        match self.try_cached_best(upstream_url, max_height) {
            Some(CachedMatch::Exact(img)) => Some(img),
            _ => None,
        }
    }

    pub(super) fn enqueue<F>(
        &self,
        base_url: String,
        token: String,
        scope: Scope,
        priority: Priority,
        upstream_url: String,
        max_height: u32,
        on_result: F,
    ) where
        F: FnOnce(Option<DecodedImage>) + Send + 'static,
    {
        if upstream_url.is_empty() || base_url.is_empty() || token.is_empty() {
            on_result(None);
            return;
        }
        let rung = ladder(max_height);

        let mut st = self.state.lock().unwrap();

        // 1. 内存缓存命中（含同 URL 原始图复用、切线复用、更高清晰度向下复用）：零延迟直接回调
        if let Some(CachedMatch::Exact(hit)) = Self::lookup_best_locked(&mut st, &upstream_url, rung) {
            drop(st);
            on_result(Some(hit));
            return;
        }

        let canon_url = canonicalize_url(&st.origin_aliases, &upstream_url);
        let cache_key = format!("{canon_url}#h={rung}");

        // 2. 404 负缓存命中：不重复骚扰服务端
        if let Some(&exp) = st.neg_cache.get(&cache_key) {
            if Instant::now() < exp {
                drop(st);
                on_result(None);
                return;
            }
            st.neg_cache.remove(&cache_key);
        }

        let generation = Self::current_gen_locked(&st, scope);
        let already_in_progress = st.in_progress.contains(&cache_key);
        let listener = Listener {
            scope,
            generation,
            callback: Box::new(on_result),
        };
        let listeners = st.inflight.entry(cache_key.clone()).or_default();
        let had_queued = !listeners.is_empty();
        listeners.push(listener);

        // 若已在工作线程网络下载中，只需挂到监听列表，完成后一起广播，绝不重复发请求、也绝不丢回调
        if already_in_progress {
            return;
        }

        // 若尚未在下载中：首次入队或本次处于活跃作用域且更高优先级，则入队（重复项出队时 O(1) 跳过）
        if !had_queued || Self::is_scope_runnable_locked(&st, scope) {
            st.seq += 1;
            let seq = st.seq;
            let item = QueueItem {
                priority,
                seq,
                scope,
                generation,
                base_url,
                token,
                upstream_url,
                canon_url,
                rung,
                cache_key,
                retries: 0,
            };
            let use_cache_lane = self.cfg.cache_probe_workers > 0;
            if Self::is_scope_runnable_locked(&st, scope) {
                if use_cache_lane {
                    st.cache_queue.push(item);
                } else {
                    st.queue.push(item);
                }
                self.cv.notify_all();
            } else if use_cache_lane {
                st.cache_paused.push(item);
            } else {
                st.paused.push(item);
            }
        }
    }

    fn cache_worker_loop(&self) {
        loop {
            let item = match self.pop_next_cache_probe() {
                Some(it) => it,
                None => return,
            };

            let outcome = fetch_once(
                &item.base_url,
                &item.token,
                &item.upstream_url,
                item.rung,
                true,
            );

            match outcome {
                FetchOutcome::Ok { img, is_raw, .. } => {
                    let listeners = {
                        let mut st = self.state.lock().unwrap();
                        st.in_progress.remove(&item.cache_key);
                        Self::insert_entry_locked(&mut st, item.cache_key.clone(), img.clone());
                        if is_raw {
                            Self::insert_entry_locked(
                                &mut st,
                                format!("{}#raw", item.canon_url),
                                img.clone(),
                            );
                        }
                        st.inflight.remove(&item.cache_key).unwrap_or_default()
                    };
                    for l in listeners {
                        (l.callback)(Some(img.clone()));
                    }
                }
                FetchOutcome::NotFound => {
                    let listeners = {
                        let mut st = self.state.lock().unwrap();
                        st.in_progress.remove(&item.cache_key);
                        st.neg_cache
                            .insert(item.cache_key.clone(), Instant::now() + NEG_CACHE_TTL);
                        st.inflight.remove(&item.cache_key).unwrap_or_default()
                    };
                    for l in listeners {
                        (l.callback)(None);
                    }
                }
                FetchOutcome::CacheMiss | FetchOutcome::Failed | FetchOutcome::RateLimited(_) => {
                    // 本地磁盘未命中：转交慢速回源通道按节奏在后台平稳拉取
                    let mut st = self.state.lock().unwrap();
                    st.in_progress.remove(&item.cache_key);
                    let valid = Self::is_gen_valid_locked(&st, item.scope, item.generation)
                        && st.inflight.get(&item.cache_key).is_some_and(|ls| !ls.is_empty());
                    if valid {
                        if Self::is_scope_runnable_locked(&st, item.scope) {
                            st.queue.push(item);
                        } else {
                            st.paused.push(item);
                        }
                        self.cv.notify_all();
                    }
                }
            }
        }
    }

    fn pop_next_cache_probe(&self) -> Option<QueueItem> {
        let mut st = self.state.lock().unwrap();
        loop {
            if st.shutdown {
                return None;
            }
            while let Some(it) = st.cache_queue.pop() {
                if !Self::is_gen_valid_locked(&st, it.scope, it.generation) {
                    continue;
                }
                if !Self::is_scope_runnable_locked(&st, it.scope) {
                    st.cache_paused.push(it);
                    continue;
                }
                if st.in_progress.contains(&it.cache_key)
                    || st.entries.contains_key(&it.cache_key)
                    || !st.inflight.contains_key(&it.cache_key)
                {
                    continue;
                }
                st.in_progress.insert(it.cache_key.clone());
                return Some(it);
            }
            st = self.cv.wait(st).unwrap();
        }
    }

    fn worker_loop(&self) {
        loop {
            let item = match self.pop_next_runnable() {
                Some(it) => it,
                None => return,
            };

            let outcome = fetch_with_retry(&item.base_url, &item.token, &item.upstream_url, item.rung);

            match outcome {
                FetchOutcome::Ok { img, cache_hit, is_raw } => {
                    let listeners = {
                        let mut st = self.state.lock().unwrap();
                        st.in_progress.remove(&item.cache_key);
                        if !cache_hit {
                            self.record_network_miss_locked(&mut st);
                        }
                        Self::insert_entry_locked(&mut st, item.cache_key.clone(), img.clone());
                        if is_raw {
                            Self::insert_entry_locked(
                                &mut st,
                                format!("{}#raw", item.canon_url),
                                img.clone(),
                            );
                        }
                        st.inflight.remove(&item.cache_key).unwrap_or_default()
                    };
                    for l in listeners {
                        (l.callback)(Some(img.clone()));
                    }
                }
                FetchOutcome::NotFound => {
                    let listeners = {
                        let mut st = self.state.lock().unwrap();
                        st.in_progress.remove(&item.cache_key);
                        st.neg_cache
                            .insert(item.cache_key.clone(), Instant::now() + NEG_CACHE_TTL);
                        st.inflight.remove(&item.cache_key).unwrap_or_default()
                    };
                    for l in listeners {
                        (l.callback)(None);
                    }
                }
                FetchOutcome::RateLimited(wait) => {
                    let mut st = self.state.lock().unwrap();
                    st.in_progress.remove(&item.cache_key);
                    let until = Instant::now() + wait;
                    if st.cooldown_until.map_or(true, |prev| until > prev) {
                        st.cooldown_until = Some(until);
                    }
                    let has_valid_listeners = st
                        .inflight
                        .get(&item.cache_key)
                        .is_some_and(|ls| !ls.is_empty());
                    if item.retries == 0 && has_valid_listeners {
                        let mut retry_item = item;
                        retry_item.retries = 1;
                        if Self::is_scope_runnable_locked(&st, retry_item.scope) {
                            st.queue.push(retry_item);
                        } else {
                            st.paused.push(retry_item);
                        }
                        self.cv.notify_all();
                    } else {
                        let listeners = st.inflight.remove(&item.cache_key).unwrap_or_default();
                        drop(st);
                        for l in listeners {
                            (l.callback)(None);
                        }
                    }
                }
                FetchOutcome::CacheMiss | FetchOutcome::Failed => {
                    let listeners = {
                        let mut st = self.state.lock().unwrap();
                        st.in_progress.remove(&item.cache_key);
                        self.record_network_miss_locked(&mut st);
                        st.inflight.remove(&item.cache_key).unwrap_or_default()
                    };
                    for l in listeners {
                        (l.callback)(None);
                    }
                }
            }
        }
    }

    fn record_network_miss_locked(&self, st: &mut SchedulerState) {
        // 单张起始错峰间隔已在 pop_next_runnable 出发时预占，这里不再重复叠加 min_miss_interval，
        // 仅在连续未命中达到整批上限时追加一次轻量 batch_pause，既保持高并发吞吐又防瞬时打爆上游。
        if self.cfg.batch_size == 0 || self.cfg.batch_pause.is_zero() {
            return;
        }
        st.miss_in_batch += 1;
        if st.miss_in_batch >= self.cfg.batch_size {
            st.miss_in_batch = 0;
            let next = Instant::now() + self.cfg.batch_pause;
            if next > st.next_miss_at {
                st.next_miss_at = next;
            }
        }
    }

    fn pop_next_runnable(&self) -> Option<QueueItem> {
        let mut st = self.state.lock().unwrap();
        loop {
            if st.shutdown {
                return None;
            }

            // 1. 若触发 429 冷却期，全员休眠到冷却结束
            if let Some(until) = st.cooldown_until {
                let now = Instant::now();
                if now < until {
                    let (guard, _) = self.cv.wait_timeout(st, until - now).unwrap();
                    st = guard;
                    continue;
                }
                st.cooldown_until = None;
            }

            // 2. 尝试从优先队列取出最靠前、且属于当前活跃页的有效项
            let mut candidate: Option<QueueItem> = None;
            while let Some(it) = st.queue.pop() {
                if !Self::is_gen_valid_locked(&st, it.scope, it.generation) {
                    continue;
                }
                if !Self::is_scope_runnable_locked(&st, it.scope) {
                    st.paused.push(it);
                    continue;
                }
                if st.in_progress.contains(&it.cache_key)
                    || st.entries.contains_key(&it.cache_key)
                    || !st.inflight.contains_key(&it.cache_key)
                {
                    continue;
                }
                candidate = Some(it);
                break;
            }

            let Some(item) = candidate else {
                st = self.cv.wait(st).unwrap();
                continue;
            };

            // 3. 若处于未命中回源后的分批节流窗口内，则先放回队列等待到点再发（确保更高优先级的后来项仍可插队）
            let now = Instant::now();
            if now < st.next_miss_at {
                let wait = st.next_miss_at - now;
                st.queue.push(item);
                let (guard, _) = self.cv.wait_timeout(st, wait).unwrap();
                st = guard;
                continue;
            }

            // 预占节流间隔槽位，避免 3 个 worker 在同一毫秒把一批请求同时打出去
            if !self.cfg.min_miss_interval.is_zero() {
                st.next_miss_at = now + self.cfg.min_miss_interval;
            }
            st.in_progress.insert(item.cache_key.clone());
            return Some(item);
        }
    }
}

static SCHEDULER: OnceLock<Arc<ImageScheduler>> = OnceLock::new();

pub(super) fn scheduler() -> &'static Arc<ImageScheduler> {
    SCHEDULER.get_or_init(|| ImageScheduler::new(SchedulerConfig::default()))
}
