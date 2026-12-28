mod api;
mod decode;
mod fetch;
mod hero;
mod scheduler;
#[cfg(test)]
mod tests;

use std::sync::atomic::{AtomicBool, Ordering as AtomicOrdering};
use std::time::Duration;

#[allow(unused_imports)]
pub use api::{
    batch_load_for_indices, batch_load_for_indices_scoped, begin_scope, clear_memory_cache,
    current_generation, emby_image_url, ladder, load_async, load_with_fallback, load_with_priority,
    set_active_route, set_origin_alias, try_cached, try_cached_best,
};
pub use decode::DecodedImage;
pub use hero::{hero_center_cached, hero_folded_cached, hero_frosted_cached};

#[cfg(test)]
use fetch::read_http_response_keepalive;
#[cfg(test)]
use hero::{HERO_CENTER_CACHE, HERO_FOLDED_CACHE, HERO_FROSTED_CACHE};
#[cfg(test)]
use scheduler::{ImageScheduler, SchedulerConfig};

static UI_SCROLLING: AtomicBool = AtomicBool::new(false);

/// 通知图片上屏管线当前页面是否正处于平滑滚动中（用于滚动时延缓大纹理批量提交，保持帧率顺滑）。
pub fn set_scrolling(scrolling: bool) {
    UI_SCROLLING.store(scrolling, AtomicOrdering::Relaxed);
}

pub fn is_scrolling() -> bool {
    UI_SCROLLING.load(AtomicOrdering::Relaxed)
}

const RUNGS: &[u32] = &[120, 180, 240, 330, 450, 600, 800, 1080, 1440, 1920];
const CACHE_MAX: usize = 720;
const CACHE_MAX_BYTES: usize = 256 * 1024 * 1024;
const MAX_HTTP_BODY_BYTES: usize = 32 * 1024 * 1024;
const MAX_HTTP_HEADERS: usize = 128;
const NEG_CACHE_TTL: Duration = Duration::from_secs(300);

/// 固定并发工作线程数：既保证前面先加载完再加载后面、快速铺满首屏封面，又为 UI 渲染/OpenGL 驱动预留充足 CPU 余量。
const WORKER_COUNT: usize = 6;
/// 本地 L1/L2 缓存快通道并发数：只读本地 127.0.0.1 缓存（cache_only=1），零节流并行解码秒出图，不与回源队列互相阻塞。
const CACHE_PROBE_WORKERS: usize = 4;
/// 单次未命中缓存回源的最小起始错峰间隔（命中缓存 0 延迟），防止 8 个 worker 同毫秒齐射。
const DEFAULT_MIN_MISS_INTERVAL: Duration = Duration::from_millis(20);
/// 连续大批量未命中回源时，每批轻微停顿一下避免吃风控（遇 429 另有自动冷却窗口兜底）。
const DEFAULT_BATCH_SIZE: usize = 24;
const DEFAULT_BATCH_PAUSE: Duration = Duration::from_millis(80);

/// 内存解码缓存查询结果：区分「可直接复用无需请求」与「先用小图零闪烁预览，后台静默升级高清」。
#[derive(Clone)]
pub enum CachedMatch {
    Exact(DecodedImage),
    Preview(DecodedImage),
}

impl CachedMatch {
    pub fn into_image(self) -> DecodedImage {
        match self {
            Self::Exact(img) | Self::Preview(img) => img,
        }
    }

    pub fn is_exact(&self) -> bool {
        matches!(self, Self::Exact(_))
    }
}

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
            "library" | "poster_wall" => Some(Self::Library),
            "detail" => Some(Self::Detail),
            "discover" | "favorites" | "calendar" | "aggregate" => Some(Self::Favorites),
            "search" => Some(Self::Search),
            _ => None,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum HeroCardFold {
    /// 位于中心卡左侧：外侧左边缘更近更高，内侧右边缘向中心收拢纵深折入。
    LeftSide,
    /// 位于中心卡右侧：内侧左边缘向中心收拢纵深折入，外侧右边缘更近更高。
    RightSide,
}

