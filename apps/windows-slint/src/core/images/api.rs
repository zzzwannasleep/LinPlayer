use std::sync::Arc;

use crate::core::CoreClient;

use super::hero::{HERO_CENTER_CACHE, HERO_FOLDED_CACHE, HERO_FROSTED_CACHE};
use super::scheduler::scheduler;
use super::{CachedMatch, DecodedImage, Priority, Scope, RUNGS};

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

/// 登记当前会话的线路 origin → 账号主 origin 别名，切线时 100% 复用内存中已解码封面。
pub fn set_origin_alias(active_server: &str, canonical_server: &str) {
    scheduler().set_origin_alias(active_server, canonical_server);
}

/// 清空前端进程内解码图片、Hero 衍生纹理与负缓存（在设置页点击「清除缓存」时与核心层磁盘缓存同步清空）。
pub fn clear_memory_cache() {
    scheduler().clear_memory_cache();
    if let Some(m) = HERO_FOLDED_CACHE.get() {
        m.lock().unwrap_or_else(|e| e.into_inner()).clear();
    }
    if let Some(m) = HERO_CENTER_CACHE.get() {
        m.lock().unwrap_or_else(|e| e.into_inner()).clear();
    }
    if let Some(m) = HERO_FROSTED_CACHE.get() {
        m.lock().unwrap_or_else(|e| e.into_inner()).clear();
    }
}

/// 查内存缓存（支持精确/高档位复用，以及低档位零闪烁预览）。
pub fn try_cached_best(upstream_url: &str, max_height: u32) -> Option<CachedMatch> {
    scheduler().try_cached_best(upstream_url, max_height)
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
        // 首屏前 16 张保持基准优先级，中段降一级，长列表尾部再降一级，且同级严格按 pos 先后出队
        let prio = match (base_priority, pos) {
            (Priority::Primary, 0..=15) => Priority::Primary,
            (Priority::Primary, 16..=47) => Priority::Normal,
            (Priority::Primary, _) => Priority::Low,
            (Priority::Normal, 0..=23) => Priority::Normal,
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
