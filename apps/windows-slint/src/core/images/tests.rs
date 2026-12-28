use super::*;
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering as AtomicOrdering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

use slint::{Rgba8Pixel, SharedPixelBuffer};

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
        cache_probe_workers: 0,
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
        cache_probe_workers: 0,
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
        cache_probe_workers: 0,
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
        cache_probe_workers: 0,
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
        cache_probe_workers: 0,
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

#[test]
fn hero_frosted_bg_blurs_and_detects_luminance_without_black_or_white_mask() {
    let mut buf = SharedPixelBuffer::<Rgba8Pixel>::new(640, 360);
    for (idx, p) in buf.make_mut_slice().iter_mut().enumerate() {
        let x = idx % 640;
        let y = idx / 640;
        // 外围四边涂亮绿，中心 2.2x 局部区域左红右蓝；验证局部放大确实聚焦内部区域且轻柔模糊自然混色
        *p = if x < 120 || x >= 520 || y < 60 || y >= 300 {
            Rgba8Pixel { r: 20, g: 240, b: 40, a: 255 }
        } else if x < 320 {
            Rgba8Pixel { r: 220, g: 50, b: 60, a: 255 }
        } else {
            Rgba8Pixel { r: 50, g: 120, b: 230, a: 255 }
        };
    }
    let (frosted, is_dark) = DecodedImage { buf }.to_hero_frosted_bg();
    assert_eq!(frosted.buf.width(), 480);
    assert_eq!(frosted.buf.height(), 270);
    assert!(is_dark, "vivid mid-dark red/blue art should be classified dark");
    let px = frosted.buf.as_slice();
    let mid = px[135 * 480 + 240];
    assert!(mid.r > 90 && mid.b > 90, "frosted blur must blend colors smoothly across seam, got {mid:?}");
    assert!(mid.g < 140, "2.2x local zoom must exclude outer green border from center, got {mid:?}");
    // 通透半透明 Alpha（约 44% ≈ 112）与底部自然羽化
    assert!((105..=120).contains(&mid.a), "frosted backdrop must be translucent (~44% alpha), got {}", mid.a);
    let bottom = px[269 * 480 + 240];
    assert!(bottom.a < mid.a / 2, "bottom edge should feather smoothly into canvas, got {}", bottom.a);

    // 亮暖色画面 → 判定为亮调画面
    let mut bright = SharedPixelBuffer::<Rgba8Pixel>::new(160, 90);
    for p in bright.make_mut_slice() {
        *p = Rgba8Pixel { r: 240, g: 232, b: 215, a: 255 };
    }
    let (_, bright_is_dark) = DecodedImage { buf: bright }.to_hero_frosted_bg();
    assert!(!bright_is_dark);
}

#[test]
fn prepare_clearlogo_trims_transparent_margins_and_detects_vertical_vs_horizontal() {
    // 800×300 宽画布里实际只有中间 100×260 的竖排书法艺术字，应裁紧并识别为竖版 (< 0.85)
    let mut tall_canvas = SharedPixelBuffer::<Rgba8Pixel>::new(800, 300);
    {
        let px = tall_canvas.make_mut_slice();
        for y in 20..280 {
            for x in 350..450 {
                px[y * 800 + x] = Rgba8Pixel { r: 255, g: 255, b: 255, a: 240 };
            }
        }
    }
    let (trimmed_tall, aspect_tall) = DecodedImage { buf: tall_canvas }.prepare_clearlogo();
    assert!(trimmed_tall.buf.width() <= 106, "expected trimmed width ~104, got {}", trimmed_tall.buf.width());
    assert!(trimmed_tall.buf.height() >= 256, "expected trimmed height ~264, got {}", trimmed_tall.buf.height());
    assert!(aspect_tall < 0.5, "vertical art on wide canvas must classify vertical, got {aspect_tall}");

    // 800×400 画布里居中 560×140 横版艺术字，裁紧后应识别为横版 (>= 1.55)
    let mut wide_canvas = SharedPixelBuffer::<Rgba8Pixel>::new(800, 400);
    {
        let px = wide_canvas.make_mut_slice();
        for y in 130..270 {
            for x in 120..680 {
                px[y * 800 + x] = Rgba8Pixel { r: 240, g: 220, b: 180, a: 255 };
            }
        }
    }
    let (trimmed_wide, aspect_wide) = DecodedImage { buf: wide_canvas }.prepare_clearlogo();
    assert!(trimmed_wide.buf.width() >= 556);
    assert!(trimmed_wide.buf.height() <= 148);
    assert!(aspect_wide > 3.5, "horizontal art must classify horizontal, got {aspect_wide}");
}

#[test]
fn rounded_cover_clips_corners_cleanly_for_zero_fbo_cards() {
    let mut buf = SharedPixelBuffer::<Rgba8Pixel>::new(400, 600);
    for p in buf.make_mut_slice() {
        *p = Rgba8Pixel { r: 180, g: 140, b: 100, a: 255 };
    }
    let rounded = DecodedImage { buf }.to_rounded_poster_card();
    let w = rounded.buf.width() as usize;
    let h = rounded.buf.height() as usize;
    assert_eq!(w, 208);
    assert_eq!(h, 308);
    let px = rounded.buf.as_slice();
    // 四个极端角像素必须透明，中心像素保持不透明，底部暗角已烘焙进像素
    assert_eq!(px[0].a, 0);
    assert_eq!(px[w - 1].a, 0);
    assert_eq!(px[(h - 1) * w].a, 0);
    assert_eq!(px[(h - 1) * w + (w - 1)].a, 0);
    let mid = px[(h / 2) * w + (w / 2)];
    let bot = px[(h - 6) * w + (w / 2)];
    assert_eq!(mid.a, 255);
    assert!(bot.r < mid.r - 30, "bottom vignette should be baked into card texture");
}

#[test]
fn fast_cache_lane_bypasses_slow_upstream_pacing() {
    let png = tiny_png();
    let (base_url, _) = spawn_mock_img_server(move |path| {
        if path.contains("cached-") && path.contains("cache_only=1") {
            return (200, "X-LP-Cache: hit\r\n", png.clone());
        }
        if path.contains("cache_only=1") {
            return (204, "", Vec::new());
        }
        // 未缓存回源刻意延迟 160ms
        std::thread::sleep(Duration::from_millis(160));
        (200, "X-LP-Cache: miss\r\n", png.clone())
    });

    let sched = ImageScheduler::new(SchedulerConfig {
        worker_count: 1,
        cache_probe_workers: 2,
        min_miss_interval: Duration::from_millis(120),
        batch_size: 4,
        batch_pause: Duration::from_millis(120),
    });
    sched.set_active_scope(Some(Scope::Home));

    let (tx, rx) = mpsc::channel();
    // 先入队 1 张慢回源图，再入队 3 张命中本地磁盘缓存的图
    {
        let tx_c = tx.clone();
        sched.enqueue(
            base_url.clone(),
            "tok".into(),
            Scope::Home,
            Priority::Primary,
            "http://img.test/slow-miss".into(),
            330,
            move |res| {
                let _ = tx_c.send(("slow-miss", res.is_some()));
            },
        );
    }
    for name in ["cached-0", "cached-1", "cached-2"] {
        let tx_c = tx.clone();
        sched.enqueue(
            base_url.clone(),
            "tok".into(),
            Scope::Home,
            Priority::Normal,
            format!("http://img.test/{name}"),
            330,
            move |res| {
                let _ = tx_c.send((name, res.is_some()));
            },
        );
    }

    let mut order = Vec::new();
    for _ in 0..4 {
        let (name, ok) = rx.recv_timeout(Duration::from_secs(5)).unwrap();
        assert!(ok);
        order.push(name);
    }
    sched.shutdown();

    let slow_pos = order.iter().position(|&n| n == "slow-miss").unwrap();
    assert!(
        slow_pos > 0,
        "cached covers must finish via fast lane before slow upstream miss, got {order:?}"
    );
}

#[test]
fn reuses_memory_cache_across_lines_and_rungs() {
    let png = tiny_png();
    let hits = Arc::new(AtomicUsize::new(0));
    let hits_c = Arc::clone(&hits);
    let (base_url, _) = spawn_mock_img_server(move |path| {
        if path.contains("cache_only=1") {
            return (204, "", Vec::new());
        }
        hits_c.fetch_add(1, AtomicOrdering::SeqCst);
        (200, "X-LP-Cache: miss\r\n", png.clone())
    });

    let sched = ImageScheduler::new(SchedulerConfig {
        worker_count: 1,
        cache_probe_workers: 0,
        min_miss_interval: Duration::from_millis(0),
        batch_size: 8,
        batch_pause: Duration::from_millis(0),
    });
    sched.set_active_scope(Some(Scope::Home));
    sched.set_origin_alias("https://line2.example.com", "https://main.example.com");

    // 1. 先加载主线 600px 海报
    let (tx, rx) = mpsc::channel();
    sched.enqueue(
        base_url.clone(),
        "tok".into(),
        Scope::Home,
        Priority::Primary,
        "https://main.example.com/Items/10/Images/Primary?quality=90".into(),
        600,
        move |res| {
            let _ = tx.send(res.is_some());
        },
    );
    assert!(rx.recv_timeout(Duration::from_secs(3)).unwrap());
    assert_eq!(hits.load(AtomicOrdering::SeqCst), 1);

    // 2. 切到备用线路请求 330px：直接精确命中高档位内存缓存，0 请求
    let m = sched.try_cached_best(
        "https://line2.example.com/Items/10/Images/Primary?quality=90",
        330,
    );
    assert!(m.is_some_and(|x| x.is_exact()));

    // 3. 请求 1080px：先拿到 600px Preview，供详情页零闪烁先展示
    let m_hi = sched.try_cached_best(
        "https://line2.example.com/Items/10/Images/Primary?quality=90",
        1080,
    );
    assert!(matches!(m_hi, Some(CachedMatch::Preview(_))));
    sched.shutdown();
}

#[test]
fn hero_folded_card_converges_toward_center() {
    let mut src_buf = SharedPixelBuffer::<Rgba8Pixel>::new(320, 180);
    for p in src_buf.make_mut_slice() {
        *p = Rgba8Pixel { r: 210, g: 180, b: 140, a: 255 };
    }
    let src = DecodedImage { buf: src_buf };

    let col_span = |img: &DecodedImage, x: usize| -> usize {
        let w = img.buf.width() as usize;
        let h = img.buf.height() as usize;
        let px = img.buf.as_slice();
        (0..h).filter(|&y| px[y * w + x].a > 128).count()
    };

    let left = src.to_hero_folded_card(HeroCardFold::LeftSide);
    let lw = left.buf.width() as usize;
    let lh = left.buf.height() as usize;
    let x_lo = lw / 10;
    let x_hi = lw - lw / 10;
    let left_outer = col_span(&left, x_lo);
    let left_inner = col_span(&left, x_hi);
    assert!(
        left_outer > left_inner + lh / 5,
        "LeftSide card must fold inward: outer={left_outer}, inner={left_inner}"
    );

    let right = src.to_hero_folded_card(HeroCardFold::RightSide);
    let right_inner = col_span(&right, x_lo);
    let right_outer = col_span(&right, x_hi);
    assert!(
        right_outer > right_inner + lh / 5,
        "RightSide card must fold inward: outer={right_outer}, inner={right_inner}"
    );
    assert!((left_outer as isize - right_outer as isize).abs() <= 2);
    assert!((left_inner as isize - right_inner as isize).abs() <= 2);
}

#[test]
fn extract_ambient_colors_preserves_hue_for_dark_and_light() {
    let mut warm = SharedPixelBuffer::<Rgba8Pixel>::new(64, 36);
    for p in warm.make_mut_slice() {
        *p = Rgba8Pixel { r: 220, g: 110, b: 45, a: 255 };
    }
    let (dark_w, light_w) = DecodedImage { buf: warm }.extract_ambient_colors();
    assert!(dark_w[0] > dark_w[2] + 10, "warm dark ambient should stay warm: {dark_w:?}");
    assert!(light_w[0] > light_w[2] + 15, "warm light ambient should stay warm: {light_w:?}");
    assert!(light_w[0] > 195 && dark_w[0] < 110);

    let mut cool = SharedPixelBuffer::<Rgba8Pixel>::new(64, 36);
    for p in cool.make_mut_slice() {
        *p = Rgba8Pixel { r: 30, g: 120, b: 215, a: 255 };
    }
    let (dark_c, light_c) = DecodedImage { buf: cool }.extract_ambient_colors();
    assert!(dark_c[2] > dark_c[0] + 10, "cool dark ambient should stay cool: {dark_c:?}");
    assert!(light_c[2] > light_c[0] + 15, "cool light ambient should stay cool: {light_c:?}");
}

#[test]
fn byte_budget_lru_evicts_oldest_and_respects_limit() {
    let sched = ImageScheduler::new(SchedulerConfig {
        worker_count: 1,
        cache_probe_workers: 0,
        min_miss_interval: Duration::ZERO,
        batch_size: 4,
        batch_pause: Duration::ZERO,
    });
    // 每张 100x100 RGBA = 40_000 字节；预算 90_000 字节最多容纳 2 张
    sched.set_max_cache_bytes(90_000);
    let mk = || DecodedImage {
        buf: SharedPixelBuffer::<Rgba8Pixel>::new(100, 100),
    };
    {
        let mut st = sched.state.lock().unwrap();
        ImageScheduler::insert_entry_locked(&mut st, "http://t/a#h=330".into(), mk());
        ImageScheduler::insert_entry_locked(&mut st, "http://t/b#h=330".into(), mk());
        // 触摸 a 刷新其 LRU 时间戳，使 b 成为最旧项
        assert!(ImageScheduler::lookup_best_locked(&mut st, "http://t/a", 330).is_some());
        ImageScheduler::insert_entry_locked(&mut st, "http://t/c#h=330".into(), mk());
        assert_eq!(st.entries.len(), 2);
        assert!(st.entry_bytes <= 90_000);
        assert!(st.entries.contains_key("http://t/a#h=330"));
        assert!(st.entries.contains_key("http://t/c#h=330"));
        assert!(!st.entries.contains_key("http://t/b#h=330"));
    }
    sched.shutdown();
}

#[test]
fn clear_memory_cache_also_clears_hero_caches() {
    let src = DecodedImage {
        buf: SharedPixelBuffer::<Rgba8Pixel>::new(32, 18),
    };
    let _ = hero_folded_cached("clear-test", HeroCardFold::LeftSide, &src);
    let _ = hero_center_cached("clear-test", &src);
    let _ = hero_frosted_cached("clear-test", &src);
    clear_memory_cache();
    assert!(HERO_FOLDED_CACHE.get().unwrap().lock().unwrap().is_empty());
    assert!(HERO_CENTER_CACHE.get().unwrap().lock().unwrap().is_empty());
    assert!(HERO_FROSTED_CACHE.get().unwrap().lock().unwrap().is_empty());
}

#[test]
fn http_keepalive_rejects_oversized_content_length_without_oom() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    std::thread::spawn(move || {
        if let Ok((mut s, _)) = listener.accept() {
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                MAX_HTTP_BODY_BYTES + 1
            );
            let _ = s.write_all(resp.as_bytes());
            let _ = s.flush();
        }
    });
    let stream = TcpStream::connect(addr).unwrap();
    let mut reader = BufReader::new(stream);
    assert!(read_http_response_keepalive(&mut reader).is_none());
}
