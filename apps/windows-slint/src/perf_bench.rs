//! 桌面端渲染与滚动性能自动化基准测试（`LP_PERF_BENCH=1` 触发）。
//!
//! 真实创建 `MainWindow`（完整 OpenGL FemtoVG GPU 渲染管线），灌入接近真实重度片库规模的
//! 测试数据（7 张 1280x720 Hero 剧照、12 张继续观看、10 个媒体库横幅、12 行书架 × 16 张海报 = 192 张海报，
//! 以及媒体库 200 项多列网格），通过 `Window::set_rendering_notifier` 采集逐帧真实渲染耗时与帧间隔，
//! 给出可复现的 P50 / P95 / P99 / Max / 掉帧率量化指标与严格的 PASS/FAIL 性能红线。

use std::cell::RefCell;
use std::rc::Rc;
use std::time::{Duration, Instant};

use anyhow::Result;
use slint::{
    Color, ComponentHandle, Image, LogicalSize, ModelRc, RenderingState, Rgba8Pixel,
    SharedPixelBuffer, SharedString, VecModel,
};

use crate::core::images::{DecodedImage, HeroCardFold};
use crate::{HeroSlideData, HomeShelfData, LibraryViewData, MainWindow, MediaItemData};

#[derive(Clone, Debug)]
struct FrameSample {
    render_ms: f64,
    interval_ms: Option<f64>,
}

#[derive(Clone, Debug)]
struct PhaseReport {
    name: &'static str,
    frames: usize,
    avg_render_ms: f64,
    p50_render_ms: f64,
    p95_render_ms: f64,
    p99_render_ms: f64,
    max_render_ms: f64,
    avg_dt_ms: f64,
    p95_dt_ms: f64,
    jank_16ms: usize,
    jank_33ms: usize,
}

struct Recorder {
    active: bool,
    frame_start: Option<Instant>,
    last_frame_end: Option<Instant>,
    samples: Vec<FrameSample>,
}

impl Recorder {
    fn new() -> Self {
        Self {
            active: false,
            frame_start: None,
            last_frame_end: None,
            samples: Vec::with_capacity(512),
        }
    }

    fn start_phase(&mut self) {
        self.samples.clear();
        self.frame_start = None;
        self.last_frame_end = None;
        self.active = true;
    }

    fn finish_phase(&mut self, name: &'static str) -> PhaseReport {
        self.active = false;
        let samples = std::mem::take(&mut self.samples);
        summarize(name, &samples)
    }

    fn on_before_render(&mut self) {
        if self.active {
            self.frame_start = Some(Instant::now());
        }
    }

    fn on_after_render(&mut self) {
        if !self.active {
            return;
        }
        let now = Instant::now();
        if let Some(st) = self.frame_start.take() {
            let render_ms = st.elapsed().as_secs_f64() * 1000.0;
            let interval_ms = self
                .last_frame_end
                .map(|prev| now.duration_since(prev).as_secs_f64() * 1000.0);
            self.last_frame_end = Some(now);
            self.samples.push(FrameSample {
                render_ms,
                interval_ms,
            });
        }
    }
}

fn percentile(sorted: &[f64], p: f64) -> f64 {
    if sorted.is_empty() {
        return 0.0;
    }
    let idx = ((sorted.len() - 1) as f64 * p).round() as usize;
    sorted[idx.min(sorted.len() - 1)]
}

fn summarize(name: &'static str, samples: &[FrameSample]) -> PhaseReport {
    let mut renders: Vec<f64> = samples.iter().map(|s| s.render_ms).collect();
    renders.sort_by(|a, b| a.total_cmp(b));
    let mut dts: Vec<f64> = samples.iter().filter_map(|s| s.interval_ms).collect();
    dts.sort_by(|a, b| a.total_cmp(b));

    let avg_render_ms = if renders.is_empty() {
        0.0
    } else {
        renders.iter().sum::<f64>() / renders.len() as f64
    };
    let avg_dt_ms = if dts.is_empty() {
        0.0
    } else {
        dts.iter().sum::<f64>() / dts.len() as f64
    };
    // 跳过首帧冷启动采样统计掉帧（首帧常包含上下文初始化）
    let tail_renders = if samples.len() > 2 { &samples[1..] } else { samples };
    let jank_16ms = tail_renders.iter().filter(|s| s.render_ms > 16.67).count();
    let jank_33ms = tail_renders.iter().filter(|s| s.render_ms > 33.33).count();

    PhaseReport {
        name,
        frames: samples.len(),
        avg_render_ms,
        p50_render_ms: percentile(&renders, 0.50),
        p95_render_ms: percentile(&renders, 0.95),
        p99_render_ms: percentile(&renders, 0.99),
        max_render_ms: renders.last().copied().unwrap_or(0.0),
        avg_dt_ms,
        p95_dt_ms: percentile(&dts, 0.95),
        jank_16ms,
        jank_33ms,
    }
}

fn make_gradient_rgba(w: u32, h: u32, seed: u32) -> SharedPixelBuffer<Rgba8Pixel> {
    let mut buf = SharedPixelBuffer::<Rgba8Pixel>::new(w, h);
    let px = buf.make_mut_slice();
    let r0 = ((seed.wrapping_mul(73) + 40) % 180) as u8;
    let g0 = ((seed.wrapping_mul(137) + 50) % 180) as u8;
    let b0 = ((seed.wrapping_mul(199) + 60) % 180) as u8;
    let w_usize = w as usize;
    let h_f = h.max(1) as f32;
    let w_f = w.max(1) as f32;
    for y in 0..h as usize {
        let fy = y as f32 / h_f;
        let row = y * w_usize;
        for x in 0..w_usize {
            let fx = x as f32 / w_f;
            let wave = (((x ^ y) as u32).wrapping_add(seed * 17) & 31) as u8;
            px[row + x] = Rgba8Pixel {
                r: r0.saturating_add((fx * 70.0) as u8).saturating_add(wave / 2),
                g: g0.saturating_add((fy * 70.0) as u8),
                b: b0.saturating_add(((1.0 - fx) * 65.0) as u8),
                a: 255,
            };
        }
    }
    buf
}

fn make_decoded(w: u32, h: u32, seed: u32) -> DecodedImage {
    DecodedImage::from_rgba_buffer(make_gradient_rgba(w, h, seed))
}

fn populate_heavy_fixture(ui: &MainWindow) -> Vec<HeroSlideData> {
    // 7 张高清 1280x720 Hero 剧照 → 预圆角主卡 + 毛玻璃背景 + 左右 ±62° 透视侧翼
    let mut hero_slides = Vec::with_capacity(7);
    for i in 0..7u32 {
        let dec = make_decoded(1280, 720, 100 + i);
        let (dk, lt) = dec.extract_ambient_colors();
        let center = dec.to_hero_center_card();
        let (frosted, frosted_is_dark) = dec.to_hero_frosted_bg();
        let fold_l = dec.to_hero_folded_card(HeroCardFold::LeftSide);
        let fold_r = dec.to_hero_folded_card(HeroCardFold::RightSide);
        hero_slides.push(HeroSlideData {
            id: SharedString::from(format!("hero-{i}")),
            title: SharedString::from(format!("影院精选演示影片 #{i}：星际穿越者")),
            overview: SharedString::from("基准性能压测用高分辨率剧照与元数据"),
            year: SharedString::from(format!("{}", 2020 + (i % 7))),
            rating: SharedString::from(format!("{:.1}", 8.2 + (i as f32) * 0.15)),
            genres: SharedString::from("科幻 · 动作 · 悬疑"),
            runtime: SharedString::from("138 分钟"),
            backdrop: center.to_slint(),
            has_backdrop: true,
            frosted_bg: frosted.to_slint(),
            has_frosted_bg: true,
            frosted_is_dark,
            folded: fold_l.to_slint(),
            has_folded: true,
            folded_left: fold_l.to_slint(),
            has_folded_left: true,
            folded_right: fold_r.to_slint(),
            has_folded_right: true,
            ambient_dark: Color::from_rgb_u8(dk[0], dk[1], dk[2]),
            ambient_light: Color::from_rgb_u8(lt[0], lt[1], lt[2]),
            has_ambient: true,
            logo: Image::default(),
            has_logo: false,
        });
    }

    // 真实重度首页：为每张继续观看、媒体库横幅、192 张分库书架海报与 200 张媒体库网格项生成独立不重复纹理，
    // 并搭配 1000+ 不重复真实常用汉字片名，严格复现用户“首次下拉整页”时的冷纹理上传 + 冷中文字形光栅化压力。
    const CJK_POOL: &str = "星际穿越者沙丘奥本海默盗梦空间蝙蝠侠黑暗骑士阿凡达水之道流浪地球瞬息全宇宙寄生虫千与千寻龙猫天空之城风之谷哈尔移动城堡幽灵公主红猪悬崖上金鱼姬起风了你想活出怎样人生铃芽之旅你的名字天气之子秒速五厘米言叶之庭进击巨人鬼灭之刃咒术回战葬送芙莉莲药屋少女独语孤独摇滚间谍过家家链锯人钢之炼金术师命运石之门新世纪福音战士攻壳机动队星际牛仔银魂海贼王火影忍者死神名侦探柯南灌篮高手排球少年蓝色监狱冰海战记无职转生关于转生变成史莱姆这档事刀剑神域青春猪头少年辉夜大小姐想让我告白紫罗兰永恒花园轻音少女凉宫春日忧郁魔法少女小圆乒乓四叠半神话大系春宵苦短少女前进吧白箱花开伊吕波吹响上低音号冰菓命运长夜空之境界物语系列虫师夏目友人帐三月的狮子蜂蜜与四叶草绝命毒师风骚律师权力的游戏黑道家族火线兄弟连太平洋战争切尔诺贝利真探西部世界怪奇物语黑镜爱死亡机器人双城之战辐射最后生还者曼达洛人安多幕府将军三体漫长的季节繁花狂飙沉默的真相隐秘的角落觉醒年代大明王朝琅琊榜甄嬛传武林外传潜伏我的团长我的团士兵突击长安十二时辰庆余年唐朝诡事录莲花楼山海情毛骗白夜追凶无证之罪肖申克救赎霸王别姬教父辛德勒名单楚门的世界海上钢琴师放牛班春天美丽人生绿皮书当幸福来敲门泰坦尼克号指环王王者归来黑客帝国搏击俱乐部七宗罪沉默羔羊低俗小说这个杀手不太冷让子弹飞功夫大话西游无间道花样年华重庆森林春光乍泄阿飞正传一一杨德昌牯岭街少年杀人事件饮食男女卧虎藏龙色戒活着鬼子来了阳光灿烂日子";
    let cjk_chars: Vec<char> = CJK_POOL.chars().collect();
    let make_cjk_title = |seed: usize, len: usize| -> String {
        let mut s = String::with_capacity(len * 3);
        let n = cjk_chars.len();
        let start = (seed * 7) % n;
        for k in 0..len {
            s.push(cjk_chars[(start + k) % n]);
        }
        s
    };

    // 12 张独立继续观看横图
    let resume: Vec<MediaItemData> = (0..12usize)
        .map(|i| {
            let img = make_decoded(420, 236, 500 + i as u32)
                .to_rounded_landscape_card()
                .to_slint();
            MediaItemData {
                id: SharedString::from(format!("res-{i}")),
                title: SharedString::from(format!("{} · S01E{:02}", make_cjk_title(i, 6), i + 1)),
                subtitle: SharedString::from(format!("第 {} 集：{}", i + 1, make_cjk_title(i + 50, 5))),
                year: SharedString::from("2025"),
                rating: SharedString::from("8.7"),
                badge: SharedString::from(format!("S1E{}", i + 1)),
                remaining: SharedString::from("剩 28 分钟"),
                progress: 0.35 + (i as f32) * 0.04,
                played: false,
                unplayed_count: 0,
                poster: img,
                has_poster: true,
            }
        })
        .collect();

    // 10 个独立媒体库横幅
    let libraries: Vec<LibraryViewData> = (0..10usize)
        .map(|i| {
            let img = make_decoded(420, 236, 700 + i as u32)
                .to_rounded_landscape_card()
                .to_slint();
            LibraryViewData {
                id: SharedString::from(format!("lib-{i}")),
                name: SharedString::from(format!("{}分区", make_cjk_title(100 + i, 4))),
                collection_type: SharedString::from("movies"),
                blocked: false,
                cover: img,
                has_cover: true,
            }
        })
        .collect();

    // 12 行分库书架 × 16 张完全独立海报 = 192 张唯一 GPU 纹理 + 不重复中文片名
    let mut shelves = Vec::with_capacity(12);
    let mut poster_pool: Vec<Image> = Vec::with_capacity(192);
    for s in 0..12usize {
        let items: Vec<MediaItemData> = (0..16usize)
            .map(|i| {
                let uid = s * 16 + i;
                let img = make_decoded(240, 356, 1000 + uid as u32)
                    .to_rounded_poster_card()
                    .to_slint();
                poster_pool.push(img.clone());
                MediaItemData {
                    id: SharedString::from(format!("sh-{s}-{i}")),
                    title: SharedString::from(make_cjk_title(200 + uid, 8)),
                    subtitle: SharedString::from(format!("{} · {}", 2010 + (uid % 16), make_cjk_title(400 + uid, 4))),
                    year: SharedString::from(format!("{}", 2010 + (uid % 16))),
                    rating: SharedString::from(format!("{:.1}", 7.0 + ((uid % 28) as f32) * 0.1)),
                    badge: SharedString::default(),
                    remaining: SharedString::default(),
                    progress: if i % 4 == 0 { 0.4 } else { 0.0 },
                    played: i % 5 == 0,
                    unplayed_count: if i % 3 == 0 { (i % 9) as i32 + 1 } else { 0 },
                    poster: img,
                    has_poster: true,
                }
            })
            .collect();
        shelves.push(HomeShelfData {
            id: SharedString::from(format!("shelf-{s}")),
            title: SharedString::from(format!("最近更新 · {}", make_cjk_title(900 + s, 5))),
            items: ModelRc::from(Rc::new(VecModel::from(items))),
        });
    }

    // 200 项媒体库海报网格（独立纹理 + 独立中文标题）
    let lib_items: Vec<MediaItemData> = (0..200usize)
        .map(|i| {
            let img = if i < poster_pool.len() {
                poster_pool[i].clone()
            } else {
                make_decoded(240, 356, 3000 + i as u32)
                    .to_rounded_poster_card()
                    .to_slint()
            };
            MediaItemData {
                id: SharedString::from(format!("libitem-{i}")),
                title: SharedString::from(make_cjk_title(600 + i, 8)),
                subtitle: SharedString::from("2024"),
                year: SharedString::from("2024"),
                rating: SharedString::from("8.4"),
                badge: SharedString::default(),
                remaining: SharedString::default(),
                progress: if i % 6 == 0 { 0.5 } else { 0.0 },
                played: i % 7 == 0,
                unplayed_count: if i % 4 == 0 { 3 } else { 0 },
                poster: img,
                has_poster: true,
            }
        })
        .collect();

    ui.set_has_server(true);
    ui.set_server_name("PerfBench Media Server".into());
    ui.set_current_route("home".into());
    ui.set_home_hero(hero_slides[0].clone());
    ui.set_home_prev_hero(hero_slides[6].clone());
    ui.set_home_hero_items(ModelRc::from(Rc::new(VecModel::from(hero_slides.clone()))));
    ui.set_home_hero_step(0);
    ui.set_home_hero_count(hero_slides.len() as i32);
    ui.set_home_hero_index(0);
    ui.set_home_resume(ModelRc::from(Rc::new(VecModel::from(resume))));
    ui.set_home_libraries(ModelRc::from(Rc::new(VecModel::from(libraries.clone()))));
    ui.set_home_library_shelves(ModelRc::from(Rc::new(VecModel::from(shelves))));
    ui.set_library_views(ModelRc::from(Rc::new(VecModel::from(libraries))));
    ui.set_library_active_view("lib-0".into());
    ui.set_library_active_name("电影总库".into());
    ui.set_library_items(ModelRc::from(Rc::new(VecModel::from(lib_items))));
    ui.set_library_total_count(200);

    hero_slides
}

pub fn run() -> Result<()> {
    let _high_res_timer = crate::win_chrome::enable_high_res_timer();
    let ui = MainWindow::new()?;
    ui.window().set_size(LogicalSize::new(1440.0, 900.0));

    let hero_slides = Rc::new(populate_heavy_fixture(&ui));

    let recorder = Rc::new(RefCell::new(Recorder::new()));
    {
        let rec = Rc::clone(&recorder);
        let _ = ui.window().set_rendering_notifier(move |state, _api| match state {
            RenderingState::BeforeRendering => rec.borrow_mut().on_before_render(),
            RenderingState::AfterRendering => rec.borrow_mut().on_after_render(),
            _ => {}
        });
    }

    ui.show()?;
    // 真实模拟首页加载完成后自动触发的后台空闲字形图集预热
    crate::pages::home::schedule_home_glyph_warmup(&ui);

    let reports: Rc<RefCell<Vec<PhaseReport>>> = Rc::new(RefCell::new(Vec::new()));
    let ui_weak = ui.as_weak();
    let rec_c = Rc::clone(&recorder);
    let rep_c = Rc::clone(&reports);
    let slides_c = Rc::clone(&hero_slides);

    // 驱动器状态机：预热 → 场景1(首页垂直大滚动) → 场景2(Hero切换动画) → 场景3(媒体库200卡滚动) → 输出报告
    let step_idx = Rc::new(RefCell::new(0usize));
    let hero_idx = Rc::new(RefCell::new(0usize));
    let timer = slint::Timer::default();
    timer.start(slint::TimerMode::Repeated, Duration::from_millis(16), move || {
        let Some(ui) = ui_weak.upgrade() else {
            return;
        };
        let mut s = step_idx.borrow_mut();
        let cur = *s;
        *s += 1;

        match cur {
            // 0..29: 模拟用户打开首页首屏停留 ~480ms（后台空闲中文字形图集预热器同步运行）
            0..=29 => {}
            // 30..85: 场景 1A —— 首页「初次冷滚」从顶滚到底（192 张全新未上传 GPU 纹理 + 12 行不重复中文片名）
            30 => {
                ui.set_home_scroll_y(0.0);
                rec_c.borrow_mut().start_phase();
            }
            31..=84 => {
                if cur % 2 == 0 {
                    let y = ui.get_home_scroll_y();
                    ui.set_home_scroll_y((y - 200.0).max(-5200.0));
                }
            }
            85 => {
                let r = rec_c.borrow_mut().finish_phase("home_cold_scroll_first_pass");
                rep_c.borrow_mut().push(r);
                rec_c.borrow_mut().start_phase();
            }
            // 86..140: 场景 1B —— 首页「二次热滚」从底滚回顶（纹理与字形均已热）
            86..=139 => {
                if cur % 2 == 0 {
                    let y = ui.get_home_scroll_y();
                    ui.set_home_scroll_y((y + 220.0).min(0.0));
                }
            }
            140 => {
                let r = rec_c.borrow_mut().finish_phase("home_warm_scroll_second_pass");
                rep_c.borrow_mut().push(r);
                ui.set_home_scroll_y(0.0);
            }
            // 等待滚回顶部弹簧彻底停稳（~480ms），截取静止态 Hero 并开始场景 2
            172 => {
                if let Ok(dir) = std::env::var("LP_PERF_SNAP_DIR") {
                    if let Ok(buf) = ui.window().take_snapshot() {
                        let p = std::path::Path::new(&dir).join("hero_rest.png");
                        let _ = image::save_buffer(&p, buf.as_bytes(), buf.width(), buf.height(), image::ColorType::Rgba8);
                    }
                }
            }
            175 => {
                rec_c.borrow_mut().start_phase();
            }
            176..=308 => {
                if (cur - 176) % 44 == 0 {
                    let mut hi = hero_idx.borrow_mut();
                    let old_i = *hi;
                    let dir = if cur < 260 { 1isize } else { -1isize };
                    let n = slides_c.len();
                    let next_i = ((old_i as isize + dir).rem_euclid(n as isize)) as usize;
                    *hi = next_i;
                    ui.set_home_prev_hero(slides_c[old_i].clone());
                    ui.set_home_hero_dir(if dir < 0 { -1 } else { 1 });
                    ui.set_home_hero(slides_c[next_i].clone());
                    ui.set_home_hero_index(next_i as i32);
                    ui.set_home_hero_step(ui.get_home_hero_step().saturating_add(dir as i32));
                    ui.set_home_hero_flip(!ui.get_home_hero_flip());
                } else if cur == 182 || cur == 192 || cur == 206 {
                    if let Ok(dir) = std::env::var("LP_PERF_SNAP_DIR") {
                        if let Ok(buf) = ui.window().take_snapshot() {
                            let name = match cur {
                                182 => "hero_switch_t1_early.png",
                                192 => "hero_switch_t2_mid.png",
                                _ => "hero_switch_t3_late.png",
                            };
                            let p = std::path::Path::new(&dir).join(name);
                            let _ = image::save_buffer(&p, buf.as_bytes(), buf.width(), buf.height(), image::ColorType::Rgba8);
                        }
                    }
                }
            }
            309 => {
                let r = rec_c.borrow_mut().finish_phase("home_hero_switch_animation");
                rep_c.borrow_mut().push(r);
                ui.set_current_route("library".into());
                ui.set_library_scroll_y(0.0);
            }
            // 322: 开始场景 3 —— 媒体库 200 张海报多列网格滚动
            322 => {
                rec_c.borrow_mut().start_phase();
            }
            323..=412 => {
                if cur % 2 == 0 {
                    let y = ui.get_library_scroll_y();
                    let next = if cur <= 372 {
                        (y - 200.0).max(-5200.0)
                    } else {
                        (y + 240.0).min(0.0)
                    };
                    ui.set_library_scroll_y(next);
                }
            }
            413 => {
                let r = rec_c.borrow_mut().finish_phase("library_grid_scroll_200_cards");
                rep_c.borrow_mut().push(r);
                let _ = slint::quit_event_loop();
            }
            _ => {}
        }
    });

    slint::run_event_loop()?;
    drop(timer);

    let list = reports.borrow();
    println!("=== LinPlayer Desktop GPU Perf Benchmark (1440x900) ===");
    let mut all_pass = true;
    for r in list.iter() {
        let is_hero = r.name == "home_hero_switch_animation";
        let (p95_lim, p99_lim, max_j16) = if is_hero {
            (13.0, 15.5, 1usize)
        } else {
            (6.5, 9.0, 0usize)
        };
        let pass = r.p95_render_ms <= p95_lim
            && r.p99_render_ms <= p99_lim
            && r.jank_16ms <= max_j16
            && r.jank_33ms == 0;
        if !pass {
            all_pass = false;
        }
        println!(
            "[{status}] {name:<32} frames={frames:>3} | render avg={avg:.2}ms p50={p50:.2}ms p95={p95:.2}ms p99={p99:.2}ms max={max:.2}ms | dt avg={dt:.2}ms p95={dt95:.2}ms | >16ms={j16} >33ms={j33}",
            status = if pass { "PASS" } else { "FAIL" },
            name = r.name,
            frames = r.frames,
            avg = r.avg_render_ms,
            p50 = r.p50_render_ms,
            p95 = r.p95_render_ms,
            p99 = r.p99_render_ms,
            max = r.max_render_ms,
            dt = r.avg_dt_ms,
            dt95 = r.p95_dt_ms,
            j16 = r.jank_16ms,
            j33 = r.jank_33ms,
        );
    }
    println!(
        "OVERALL: {} (Scroll: p95<=6.5ms p99<=9.0ms >16ms==0 | Hero3D: p95<=13.0ms p99<=15.5ms >33ms==0)",
        if all_pass { "PASS" } else { "FAIL" }
    );
    if !all_pass && std::env::var("LP_PERF_ENFORCE").is_ok() {
        anyhow::bail!("Desktop GPU perf benchmark failed performance thresholds");
    }
    Ok(())
}
