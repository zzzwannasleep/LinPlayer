use std::cmp::Ordering;
use std::collections::{BinaryHeap, HashMap, HashSet};
use std::io::{Read, Write};
use std::net::TcpStream;
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::{Duration, Instant};

use image::GenericImageView;
use slint::{Image, Rgba8Pixel, SharedPixelBuffer};

use super::CoreClient;

const RUNGS: &[u32] = &[120, 180, 240, 330, 450, 600, 800, 1080, 1440, 1920];
const CACHE_MAX: usize = 600;
const NEG_CACHE_TTL: Duration = Duration::from_secs(300);

/// 固定并发工作线程数：替代原先每图一线程的爆发模式，既保证前面先加载完再加载后面，又避免触发服务端风控。
const WORKER_COUNT: usize = 3;
/// 单次未命中缓存回源后的最小起始间隔（命中缓存 0 延迟）。
const DEFAULT_MIN_MISS_INTERVAL: Duration = Duration::from_millis(110);
/// 每批未命中缓存的回源张数，批末额外停顿一下，避免单位时间请求密度过高吃风控。
const DEFAULT_BATCH_SIZE: usize = 8;
const DEFAULT_BATCH_PAUSE: Duration = Duration::from_millis(320);

/// 图片加载优先级：数值越小越先加载；同优先级严格按入队序号先进先出（从前到后）。
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Priority {
    Hero = 0,
    Primary = 1,
    Normal = 2,
    Low = 3,
}

/// 页面作用域：用于切换页面时暂停非当前页的排队请求，以及重刷页面时取消上一批陈旧队列。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Scope {
    Home,
    Library,
    Detail,
    Favorites,
    Search,
    Global,
}

impl Scope {
    pub fn from_route(route: &str) -> Option<Self> {
        match route {
            "home" => Some(Self::Home),
            "library" => Some(Self::Library),
            "detail" => Some(Self::Detail),
            "discover" | "favorites" | "calendar" | "aggregate" => Some(Self::Favorites),
            "search" => Some(Self::Search),
            _ => None,
        }
    }
}

#[derive(Clone)]
pub struct DecodedImage {
    buf: SharedPixelBuffer<Rgba8Pixel>,
}

impl DecodedImage {
    pub fn to_slint(&self) -> Image {
        Image::from_rgba8(self.buf.clone())
    }

    /// 检测详情页 Backdrop 右侧标题与操作按钮叠加区域的感知亮度（ITU-R BT.709），
    /// 返回 true 表示背景偏深，前景文字与按钮图标应自动反转为浅色以保证清晰可读。
    pub fn hero_region_is_dark(&self) -> bool {
        let w = self.buf.width() as usize;
        let h = self.buf.height() as usize;
        if w == 0 || h == 0 {
            return true;
        }
        // DetailPage Backdrop 采用顶对齐 cover 铺满，名义宽高比约 2.8:1；
        // 右侧主标题 / 元信息 / 操作按钮大致落在可视画幅 x:[22%, 72%]、y:[45%, 88%]。
        let img_aspect = (w as f64) / (h as f64);
        let visible_h_frac = (img_aspect / 2.8).clamp(0.35, 1.0);
        let x0 = ((w as f64) * 0.22) as usize;
        let x1 = (((w as f64) * 0.72) as usize).max(x0 + 1).min(w);
        let y0 = ((h as f64) * (0.45 * visible_h_frac)) as usize;
        let y1 = (((h as f64) * (0.88 * visible_h_frac)) as usize)
            .max(y0 + 1)
            .min(h);

        let step_x = ((x1 - x0) / 32).max(1);
        let step_y = ((y1 - y0) / 24).max(1);
        let pixels = self.buf.as_slice();

        let mut lum_sum = 0.0_f64;
        let mut count = 0u64;
        let mut y = y0;
        while y < y1 {
            let row_off = y * w;
            let mut x = x0;
            while x < x1 {
                let p = pixels[row_off + x];
                let lum = (0.2126 * p.r as f64 + 0.7152 * p.g as f64 + 0.0722 * p.b as f64) / 255.0;
                lum_sum += lum;
                count += 1;
                x += step_x;
            }
            y += step_y;
        }
        if count == 0 {
            return true;
        }
        (lum_sum / (count as f64)) < 0.54
    }
}

#[derive(Clone)]
struct SchedulerConfig {
    worker_count: usize,
    min_miss_interval: Duration,
    batch_size: usize,
    batch_pause: Duration,
}

impl Default for SchedulerConfig {
    fn default() -> Self {
        Self {
            worker_count: WORKER_COUNT,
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

struct SchedulerState {
    entries: HashMap<String, (DecodedImage, u64)>,
    neg_cache: HashMap<String, Instant>,
    inflight: HashMap<String, Vec<Listener>>,
    in_progress: HashSet<String>,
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

struct ImageScheduler {
    state: Mutex<SchedulerState>,
    cv: Condvar,
    cfg: SchedulerConfig,
}

impl ImageScheduler {
    fn new(cfg: SchedulerConfig) -> Arc<Self> {
        let now = Instant::now();
        let sched = Arc::new(Self {
            state: Mutex::new(SchedulerState {
                entries: HashMap::new(),
                neg_cache: HashMap::new(),
                inflight: HashMap::new(),
                in_progress: HashSet::new(),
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

        for i in 0..sched.cfg.worker_count.max(1) {
            let s = Arc::clone(&sched);
            let _ = std::thread::Builder::new()
                .name(format!("lp-img-{i}"))
                .spawn(move || s.worker_loop());
        }
        sched
    }

    #[cfg(test)]
    fn shutdown(&self) {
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

    fn set_active_scope(&self, scope: Option<Scope>) {
        let mut st = self.state.lock().unwrap();
        if st.active_scope == scope {
            return;
        }
        st.active_scope = scope;
        // 把先前暂停的队列项重新检视：属于当前活跃页面的放回优先队列，保持原始 (priority, seq) 顺序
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

    fn begin_scope(&self, scope: Scope) -> u64 {
        if scope == Scope::Global {
            return 0;
        }
        let mut st = self.state.lock().unwrap();
        let next = st.scope_gens.get(&scope).copied().unwrap_or(0).wrapping_add(1);
        st.scope_gens.insert(scope, next);

        // 清理该作用域上一代的排队项与监听者，避免切库/重刷后还在浪费旧请求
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

    fn current_generation(&self, scope: Scope) -> u64 {
        let st = self.state.lock().unwrap();
        Self::current_gen_locked(&st, scope)
    }

    fn try_cached(&self, upstream_url: &str, max_height: u32) -> Option<DecodedImage> {
        let key = format!("{upstream_url}#h={}", ladder(max_height));
        let mut st = self.state.lock().unwrap();
        st.tick += 1;
        let tick = st.tick;
        if let Some(entry) = st.entries.get_mut(&key) {
            entry.1 = tick;
            return Some(entry.0.clone());
        }
        None
    }

    fn enqueue<F>(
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
        let cache_key = format!("{upstream_url}#h={rung}");

        let mut st = self.state.lock().unwrap();

        // 1. 内存缓存命中：零延迟直接回调
        st.tick += 1;
        let tick = st.tick;
        if let Some(entry) = st.entries.get_mut(&cache_key) {
            entry.1 = tick;
            let hit = entry.0.clone();
            drop(st);
            on_result(Some(hit));
            return;
        }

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
                rung,
                cache_key,
                retries: 0,
            };
            if Self::is_scope_runnable_locked(&st, scope) {
                st.queue.push(item);
                self.cv.notify_one();
            } else {
                st.paused.push(item);
            }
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
                FetchOutcome::Ok { img, cache_hit } => {
                    let listeners = {
                        let mut st = self.state.lock().unwrap();
                        st.in_progress.remove(&item.cache_key);
                        if !cache_hit {
                            self.record_network_miss_locked(&mut st);
                        }
                        if st.entries.len() >= CACHE_MAX {
                            if let Some(oldest_key) = st
                                .entries
                                .iter()
                                .min_by_key(|(_, (_, t))| *t)
                                .map(|(k, _)| k.clone())
                            {
                                st.entries.remove(&oldest_key);
                            }
                        }
                        st.tick += 1;
                        let tick = st.tick;
                        st.entries.insert(item.cache_key.clone(), (img.clone(), tick));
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
                FetchOutcome::Failed => {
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
        let now = Instant::now();
        st.miss_in_batch += 1;
        let mut delay = self.cfg.min_miss_interval;
        if self.cfg.batch_size > 0 && st.miss_in_batch >= self.cfg.batch_size {
            st.miss_in_batch = 0;
            delay = delay.saturating_add(self.cfg.batch_pause);
        }
        let next = now + delay;
        if next > st.next_miss_at {
            st.next_miss_at = next;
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

fn scheduler() -> &'static Arc<ImageScheduler> {
    SCHEDULER.get_or_init(|| ImageScheduler::new(SchedulerConfig::default()))
}

pub fn ladder(h: u32) -> u32 {
    if h == 0 {
        return 0;
    }
    for &r in RUNGS {
        if h <= r {
            return r;
        }
    }
    *RUNGS.last().unwrap()
}

/// 拼 Emby 上游图片地址(`kind`: `Primary` / `Backdrop` / `Logo`)。
pub fn emby_image_url(server: &str, item_id: &str, kind: &str) -> String {
    if server.is_empty() || item_id.is_empty() {
        return String::new();
    }
    let seg = if kind == "Backdrop" {
        "Backdrop/0"
    } else {
        kind
    };
    format!(
        "{}/Items/{item_id}/Images/{seg}?quality=90",
        server.trim_end_matches('/')
    )
}

/// 切换当前可见路由，暂停非活跃页的排队图片并恢复目标页剩余排队图片。
pub fn set_active_route(route: &str) {
    scheduler().set_active_scope(Scope::from_route(route));
}

/// 开启某个页面作用域的新一代加载，立刻丢弃该作用域上一代尚未开始的排队图片。
pub fn begin_scope(scope: Scope) -> u64 {
    scheduler().begin_scope(scope)
}

/// 查询某作用域当前代次，用于长任务（如首页分批书架）判断页面是否已被重刷。
pub fn current_generation(scope: Scope) -> u64 {
    scheduler().current_generation(scope)
}

#[allow(dead_code)]
pub fn try_cached(upstream_url: &str, max_height: u32) -> Option<DecodedImage> {
    scheduler().try_cached(upstream_url, max_height)
}

/// 异步从本地 HTTP 数据通道 `/img` 拉取并解码图片（默认 Global + Hero 优先级）。
#[allow(dead_code)]
pub fn load_async<F>(core: &CoreClient, upstream_url: String, max_height: u32, on_done: F)
where
    F: FnOnce(DecodedImage) + Send + 'static,
{
    load_with_priority(core, Scope::Global, Priority::Hero, upstream_url, max_height, on_done);
}

/// 指定作用域与优先级异步加载单张图片。
pub fn load_with_priority<F>(
    core: &CoreClient,
    scope: Scope,
    priority: Priority,
    upstream_url: String,
    max_height: u32,
    on_done: F,
) where
    F: FnOnce(DecodedImage) + Send + 'static,
{
    if upstream_url.is_empty() {
        return;
    }
    scheduler().enqueue(
        core.local_base_url(),
        core.local_token(),
        scope,
        priority,
        upstream_url,
        max_height,
        move |res| {
            if let Some(img) = res {
                on_done(img);
            }
        },
    );
}

/// 主图失败/404 时才按需回落到备选图（如 Hero Backdrop -> Primary），避免盲目定时重复拉取。
#[allow(clippy::too_many_arguments)]
pub fn load_with_fallback<F>(
    core: &CoreClient,
    scope: Scope,
    priority: Priority,
    primary_url: String,
    primary_height: u32,
    fallback_url: String,
    fallback_height: u32,
    on_done: F,
) where
    F: FnOnce(DecodedImage) + Send + 'static,
{
    if primary_url.is_empty() {
        load_with_priority(core, scope, priority, fallback_url, fallback_height, on_done);
        return;
    }
    let core_c = core.clone();
    scheduler().enqueue(
        core.local_base_url(),
        core.local_token(),
        scope,
        priority,
        primary_url,
        primary_height,
        move |res| match res {
            Some(img) => on_done(img),
            None if !fallback_url.is_empty() => {
                load_with_priority(&core_c, scope, priority, fallback_url, fallback_height, on_done);
            }
            None => {}
        },
    );
}

/// 按严格从前到后的顺序、分批限速为一组卡片索引触发异步图片加载。
/// 靠前的卡片自动享有更高优先级，确保先看到的前排图先加载出来，后面的按批次依次补齐。
pub fn batch_load_for_indices_scoped<F>(
    core: &CoreClient,
    scope: Scope,
    base_priority: Priority,
    urls: Vec<(usize, String)>,
    max_height: u32,
    on_each: F,
) where
    F: Fn(usize, DecodedImage) + Send + Sync + 'static,
{
    let cb = Arc::new(on_each);
    let base_url = core.local_base_url();
    let token = core.local_token();
    if base_url.is_empty() || token.is_empty() {
        return;
    }

    for (pos, (idx, url)) in urls.into_iter().enumerate() {
        if url.is_empty() {
            continue;
        }
        // 首屏前 12 张保持基准优先级，中段降一级，长列表尾部再降一级，且同级严格按 pos 先后出队
        let prio = match (base_priority, pos) {
            (Priority::Primary, 0..=11) => Priority::Primary,
            (Priority::Primary, 12..=35) => Priority::Normal,
            (Priority::Primary, _) => Priority::Low,
            (Priority::Normal, 0..=15) => Priority::Normal,
            (Priority::Normal, _) => Priority::Low,
            (p, _) => p,
        };
        let cb_c = Arc::clone(&cb);
        scheduler().enqueue(
            base_url.clone(),
            token.clone(),
            scope,
            prio,
            url,
            max_height,
            move |res| {
                if let Some(img) = res {
                    cb_c(idx, img);
                }
            },
        );
    }
}

/// 兼容旧签名：默认按 Global + Primary 分批顺序加载。
#[allow(dead_code)]
pub fn batch_load_for_indices<F>(
    core: &CoreClient,
    urls: Vec<(usize, String)>,
    max_height: u32,
    on_each: F,
) where
    F: Fn(usize, DecodedImage) + Send + Sync + 'static,
{
    batch_load_for_indices_scoped(core, Scope::Global, Priority::Primary, urls, max_height, on_each);
}

enum FetchOutcome {
    Ok { img: DecodedImage, cache_hit: bool },
    NotFound,
    RateLimited(Duration),
    Failed,
}

fn fetch_with_retry(base: &str, token: &str, upstream_url: &str, rung: u32) -> FetchOutcome {
    if base.is_empty() || token.is_empty() {
        return FetchOutcome::Failed;
    }
    for attempt in 0..2 {
        match fetch_once(base, token, upstream_url, rung) {
            FetchOutcome::Ok { img, cache_hit } => {
                return FetchOutcome::Ok { img, cache_hit };
            }
            FetchOutcome::NotFound => return FetchOutcome::NotFound,
            FetchOutcome::RateLimited(wait) => return FetchOutcome::RateLimited(wait),
            FetchOutcome::Failed if attempt == 0 => {
                std::thread::sleep(Duration::from_millis(400));
            }
            FetchOutcome::Failed => return FetchOutcome::Failed,
        }
    }
    FetchOutcome::Failed
}

fn fetch_once(base_url: &str, token: &str, upstream_url: &str, rung: u32) -> FetchOutcome {
    let host_port = base_url
        .strip_prefix("http://")
        .unwrap_or(base_url)
        .split('/')
        .next()
        .unwrap_or("");
    if host_port.is_empty() {
        return FetchOutcome::Failed;
    }

    let path = format!("/img?src={}&h={rung}", pct_encode(upstream_url));
    let Ok(mut stream) = TcpStream::connect(host_port) else {
        return FetchOutcome::Failed;
    };
    let _ = stream.set_read_timeout(Some(Duration::from_secs(20)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: {host_port}\r\nX-LP-Token: {token}\r\nConnection: close\r\n\r\n"
    );
    if stream.write_all(req.as_bytes()).is_err() {
        return FetchOutcome::Failed;
    }

    let mut raw = Vec::new();
    if stream.read_to_end(&mut raw).is_err() {
        return FetchOutcome::Failed;
    }
    let Some(split) = raw.windows(4).position(|w| w == b"\r\n\r\n") else {
        return FetchOutcome::Failed;
    };
    let Ok(header_str) = std::str::from_utf8(&raw[..split]) else {
        return FetchOutcome::Failed;
    };
    let mut lines = header_str.lines();
    let status_line = lines.next().unwrap_or("");
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);

    let mut is_chunked = false;
    let mut cache_hit = false;
    let mut retry_after_secs: Option<u64> = None;
    for l in lines {
        let lower = l.to_ascii_lowercase();
        if lower.starts_with("transfer-encoding:") && lower.contains("chunked") {
            is_chunked = true;
        } else if lower.starts_with("x-lp-cache:") && lower.contains("hit") {
            cache_hit = true;
        } else if lower.starts_with("retry-after:") {
            if let Some((_, val)) = l.split_once(':') {
                if let Ok(secs) = val.trim().parse::<u64>() {
                    retry_after_secs = Some(secs);
                }
            }
        }
    }

    if status == 404 || status == 400 || status == 410 {
        return FetchOutcome::NotFound;
    }
    if status == 429 {
        let secs = retry_after_secs.unwrap_or(10).clamp(5, 60);
        return FetchOutcome::RateLimited(Duration::from_secs(secs));
    }
    if status != 200 {
        return FetchOutcome::Failed;
    }

    let body_slice = &raw[split + 4..];
    let bytes = if is_chunked {
        let Some(b) = decode_chunked(body_slice) else {
            return FetchOutcome::Failed;
        };
        b
    } else {
        body_slice.to_vec()
    };

    let Ok(dyn_img) = image::load_from_memory(&bytes) else {
        return FetchOutcome::Failed;
    };
    let (w, h) = dyn_img.dimensions();
    let rgba = dyn_img.to_rgba8();
    let buf = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(rgba.as_raw(), w, h);
    FetchOutcome::Ok {
        img: DecodedImage { buf },
        cache_hit,
    }
}

fn decode_chunked(mut data: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    loop {
        let crlf = data.windows(2).position(|w| w == b"\r\n")?;
        let size_str = std::str::from_utf8(&data[..crlf])
            .ok()?
            .split(';')
            .next()?
            .trim();
        let size = usize::from_str_radix(size_str, 16).ok()?;
        data = &data[crlf + 2..];
        if size == 0 {
            break;
        }
        if data.len() < size + 2 {
            return None;
        }
        out.extend_from_slice(&data[..size]);
        data = &data[size + 2..];
    }
    Some(out)
}

fn pct_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 2);
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader};
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicUsize, Ordering as AtomicOrdering};
    use std::sync::mpsc;

    fn tiny_png() -> Vec<u8> {
        let img = image::RgbaImage::from_pixel(2, 2, image::Rgba([255, 255, 255, 255]));
        let mut cursor = std::io::Cursor::new(Vec::new());
        img.write_to(&mut cursor, image::ImageFormat::Png).unwrap();
        cursor.into_inner()
    }

    fn spawn_mock_img_server<F>(handler: F) -> (String, Arc<AtomicUsize>)
    where
        F: Fn(&str) -> (u16, &'static str, Vec<u8>) + Send + Sync + 'static,
    {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let active = Arc::new(AtomicUsize::new(0));
        let max_active = Arc::new(AtomicUsize::new(0));
        let max_ret = Arc::clone(&max_active);
        let handler = Arc::new(handler);

        std::thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let h = Arc::clone(&handler);
                let act = Arc::clone(&active);
                let max_a = Arc::clone(&max_active);
                std::thread::spawn(move || {
                    let cur = act.fetch_add(1, AtomicOrdering::SeqCst) + 1;
                    max_a.fetch_max(cur, AtomicOrdering::SeqCst);

                    let mut reader = BufReader::new(stream.try_clone().unwrap());
                    let mut req_line = String::new();
                    let _ = reader.read_line(&mut req_line);
                    let path = req_line.split_whitespace().nth(1).unwrap_or("").to_string();
                    let mut line = String::new();
                    while reader.read_line(&mut line).unwrap_or(0) > 0 {
                        if line == "\r\n" || line == "\n" {
                            break;
                        }
                        line.clear();
                    }

                    let (status, extra_hdr, body) = h(&path);
                    let mut s = stream;
                    let resp = format!(
                        "HTTP/1.1 {status} OK\r\nContent-Length: {}\r\n{extra_hdr}Connection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = s.write_all(resp.as_bytes());
                    let _ = s.write_all(&body);
                    let _ = s.flush();

                    act.fetch_sub(1, AtomicOrdering::SeqCst);
                });
            }
        });
        (format!("http://{addr}"), max_ret)
    }

    #[test]
    fn loads_in_strict_priority_and_front_to_back_order_with_concurrency_cap() {
        let png = tiny_png();
        let seen = Arc::new(Mutex::new(Vec::<String>::new()));
        let seen_c = Arc::clone(&seen);
        // 用同步闸门卡住首个占槽任务，确保 6 个不同优先级的测试任务全部进入队列后再放行，
        // 消除慢速 CI 机器上 worker 线程抢跑导致的非确定性排序抖动。
        let (blocker_started_tx, blocker_started_rx) = mpsc::channel::<()>();
        let (release_tx, release_rx) = mpsc::channel::<()>();
        let release_rx = Arc::new(Mutex::new(release_rx));
        let blocker_started_tx = Arc::new(Mutex::new(Some(blocker_started_tx)));

        let (base_url, max_concurrent) = spawn_mock_img_server(move |path| {
            let tag = path.to_string();
            seen_c.lock().unwrap().push(tag.clone());
            if tag.contains("blocker") {
                if let Some(tx) = blocker_started_tx.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                let _ = release_rx.lock().unwrap().recv_timeout(Duration::from_secs(5));
            } else {
                std::thread::sleep(Duration::from_millis(15));
            }
            (200, "X-LP-Cache: miss\r\n", png.clone())
        });

        let sched = ImageScheduler::new(SchedulerConfig {
            worker_count: 1, // 单 worker 严测严格先后顺序
            min_miss_interval: Duration::from_millis(5),
            batch_size: 4,
            batch_pause: Duration::from_millis(10),
        });
        sched.set_active_scope(Some(Scope::Home));

        let (tx, rx) = mpsc::channel();
        {
            let tx_c = tx.clone();
            sched.enqueue(
                base_url.clone(),
                "tok".into(),
                Scope::Home,
                Priority::Low,
                "http://img.test/blocker".into(),
                330,
                move |res| {
                    let _ = tx_c.send(("blocker", res.is_some()));
                },
            );
        }
        // 等单 worker 确实已经领走 blocker 并停在闸门前，此时后续入队项必定同时在队列里竞争优先级
        blocker_started_rx
            .recv_timeout(Duration::from_secs(5))
            .expect("blocker worker should start");

        // 故意先入队低优先级尾项，再入队高优先级与前排项
        for name in ["low-0", "low-1"] {
            let tx_c = tx.clone();
            sched.enqueue(
                base_url.clone(),
                "tok".into(),
                Scope::Home,
                Priority::Low,
                format!("http://img.test/{name}"),
                330,
                move |res| {
                    let _ = tx_c.send((name, res.is_some()));
                },
            );
        }
        for name in ["pri-0", "pri-1", "pri-2"] {
            let tx_c = tx.clone();
            sched.enqueue(
                base_url.clone(),
                "tok".into(),
                Scope::Home,
                Priority::Primary,
                format!("http://img.test/{name}"),
                330,
                move |res| {
                    let _ = tx_c.send((name, res.is_some()));
                },
            );
        }
        {
            let tx_c = tx.clone();
            sched.enqueue(
                base_url.clone(),
                "tok".into(),
                Scope::Home,
                Priority::Hero,
                "http://img.test/hero-0".into(),
                1080,
                move |res| {
                    let _ = tx_c.send(("hero-0", res.is_some()));
                },
            );
        }

        // 全部 6 项入队完毕，放行 blocker
        let _ = release_tx.send(());

        let mut done = Vec::new();
        for _ in 0..7 {
            let (name, ok) = rx.recv_timeout(Duration::from_secs(5)).unwrap();
            assert!(ok, "image {name} should load");
            done.push(name);
        }
        sched.shutdown();

        assert!(max_concurrent.load(AtomicOrdering::SeqCst) <= 1);
        // 首个是 blocker，其余 6 项必须严格按 Hero -> Primary(0,1,2) -> Low(0,1) 顺序完成
        assert_eq!(
            done,
            vec!["blocker", "hero-0", "pri-0", "pri-1", "pri-2", "low-0", "low-1"]
        );
    }

    #[test]
    fn coalesces_duplicate_inflight_callbacks_without_dropping_second_caller() {
        let png = tiny_png();
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_c = Arc::clone(&hits);
        let (base_url, _) = spawn_mock_img_server(move |_| {
            hits_c.fetch_add(1, AtomicOrdering::SeqCst);
            std::thread::sleep(Duration::from_millis(40));
            (200, "X-LP-Cache: miss\r\n", png.clone())
        });

        let sched = ImageScheduler::new(SchedulerConfig {
            worker_count: 2,
            min_miss_interval: Duration::from_millis(0),
            batch_size: 8,
            batch_pause: Duration::from_millis(0),
        });
        sched.set_active_scope(Some(Scope::Home));

        let (tx, rx) = mpsc::channel();
        for caller in ["home_libraries", "library_views"] {
            let tx_c = tx.clone();
            sched.enqueue(
                base_url.clone(),
                "tok".into(),
                Scope::Home,
                Priority::Primary,
                "http://img.test/shared-cover".into(),
                360,
                move |res| {
                    let _ = tx_c.send((caller, res.is_some()));
                },
            );
        }

        let r1 = rx.recv_timeout(Duration::from_secs(3)).unwrap();
        let r2 = rx.recv_timeout(Duration::from_secs(3)).unwrap();
        sched.shutdown();

        assert!(r1.1 && r2.1, "both callers must receive decoded image: {r1:?}, {r2:?}");
        assert_eq!(
            hits.load(AtomicOrdering::SeqCst),
            1,
            "duplicate inflight URL must only issue 1 HTTP fetch"
        );
    }

    #[test]
    fn caches_404_negatively_without_retrying() {
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_c = Arc::clone(&hits);
        let (base_url, _) = spawn_mock_img_server(move |_| {
            hits_c.fetch_add(1, AtomicOrdering::SeqCst);
            (404, "", Vec::new())
        });

        let sched = ImageScheduler::new(SchedulerConfig {
            worker_count: 2,
            min_miss_interval: Duration::from_millis(0),
            batch_size: 8,
            batch_pause: Duration::from_millis(0),
        });
        sched.set_active_scope(Some(Scope::Home));

        let (tx, rx) = mpsc::channel();
        sched.enqueue(
            base_url.clone(),
            "tok".into(),
            Scope::Home,
            Priority::Hero,
            "http://img.test/no-logo".into(),
            220,
            move |res| {
                let _ = tx.send(res.is_some());
            },
        );
        assert!(!rx.recv_timeout(Duration::from_secs(3)).unwrap());

        // 第二次请求同一 404 地址应命中负缓存，不再发 HTTP
        let (tx2, rx2) = mpsc::channel();
        sched.enqueue(
            base_url,
            "tok".into(),
            Scope::Home,
            Priority::Hero,
            "http://img.test/no-logo".into(),
            220,
            move |res| {
                let _ = tx2.send(res.is_some());
            },
        );
        assert!(!rx2.recv_timeout(Duration::from_secs(1)).unwrap());
        sched.shutdown();

        assert_eq!(hits.load(AtomicOrdering::SeqCst), 1, "404 must not be retried or refetched");
    }

    #[test]
    fn begin_scope_cancels_stale_queued_items() {
        let png = tiny_png();
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_c = Arc::clone(&hits);
        let (base_url, _) = spawn_mock_img_server(move |_| {
            hits_c.fetch_add(1, AtomicOrdering::SeqCst);
            std::thread::sleep(Duration::from_millis(20));
            (200, "X-LP-Cache: miss\r\n", png.clone())
        });

        let sched = ImageScheduler::new(SchedulerConfig {
            worker_count: 1,
            min_miss_interval: Duration::from_millis(10),
            batch_size: 8,
            batch_pause: Duration::from_millis(0),
        });
        // 先让 Library 处于非活跃，入队 10 个陈旧任务，然后 begin_scope 刷新并切换活跃
        sched.set_active_scope(Some(Scope::Home));
        for i in 0..10 {
            sched.enqueue(
                base_url.clone(),
                "tok".into(),
                Scope::Library,
                Priority::Primary,
                format!("http://img.test/stale-{i}"),
                330,
                |_| {},
            );
        }
        sched.begin_scope(Scope::Library);
        let (tx, rx) = mpsc::channel();
        sched.enqueue(
            base_url,
            "tok".into(),
            Scope::Library,
            Priority::Primary,
            "http://img.test/fresh-0".into(),
            330,
            move |res| {
                let _ = tx.send(res.is_some());
            },
        );
        sched.set_active_scope(Some(Scope::Library));

        assert!(rx.recv_timeout(Duration::from_secs(3)).unwrap());
        std::thread::sleep(Duration::from_millis(60));
        sched.shutdown();

        assert_eq!(
            hits.load(AtomicOrdering::SeqCst),
            1,
            "stale queued tasks from previous generation must never be fetched"
        );
    }

    #[test]
    fn paces_uncached_batches_and_caps_concurrency() {
        let png = tiny_png();
        let (base_url, max_concurrent) = spawn_mock_img_server(move |_| {
            std::thread::sleep(Duration::from_millis(15));
            (200, "X-LP-Cache: miss\r\n", png.clone())
        });

        let sched = ImageScheduler::new(SchedulerConfig {
            worker_count: 2,
            min_miss_interval: Duration::from_millis(20),
            batch_size: 4,
            batch_pause: Duration::from_millis(80),
        });
        sched.set_active_scope(Some(Scope::Library));

        let start = Instant::now();
        let (tx, rx) = mpsc::channel();
        for i in 0..6 {
            let tx_c = tx.clone();
            sched.enqueue(
                base_url.clone(),
                "tok".into(),
                Scope::Library,
                Priority::Primary,
                format!("http://img.test/batch-{i}"),
                330,
                move |res| {
                    let _ = tx_c.send((i, res.is_some()));
                },
            );
        }

        let mut received = Vec::new();
        for _ in 0..6 {
            let (i, ok) = rx.recv_timeout(Duration::from_secs(5)).unwrap();
            assert!(ok);
            received.push(i);
        }
        let elapsed = start.elapsed();
        sched.shutdown();

        assert!(
            max_concurrent.load(AtomicOrdering::SeqCst) <= 2,
            "concurrency must stay capped at worker_count=2"
        );
        // 6 张未缓存图至少跨越 1 次批间停顿(80ms) + 5 个起始间隔(>= 100ms)
        assert!(
            elapsed >= Duration::from_millis(140),
            "uncached batch must be paced to avoid burst rate-limiting, got {elapsed:?}"
        );
        // 第一批的前两项一定早于最后两项完成
        let pos0 = received.iter().position(|&x| x == 0).unwrap();
        let pos5 = received.iter().position(|&x| x == 5).unwrap();
        assert!(pos0 < pos5, "front item 0 must complete before tail item 5, got {received:?}");
    }

    #[test]
    fn hero_region_luminance_detects_dark_and_bright_backdrops() {
        let make_solid = |r: u8, g: u8, b: u8| -> DecodedImage {
            let mut buf = SharedPixelBuffer::<Rgba8Pixel>::new(320, 180);
            for p in buf.make_mut_slice() {
                *p = Rgba8Pixel { r, g, b, a: 255 };
            }
            DecodedImage { buf }
        };
        // 深蓝/深灰背景 → 判定为暗背景（前景反转为白色）
        assert!(make_solid(18, 34, 58).hero_region_is_dark());
        assert!(make_solid(90, 95, 105).hero_region_is_dark());
        // 明亮白色/浅暖色背景 → 判定为亮背景（前景使用深色）
        assert!(!make_solid(245, 242, 236).hero_region_is_dark());
        assert!(!make_solid(205, 190, 175).hero_region_is_dark());
    }
}
