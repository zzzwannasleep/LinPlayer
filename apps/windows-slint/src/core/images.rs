use std::cell::RefCell;
use std::cmp::Ordering;
use std::collections::{BinaryHeap, HashMap, HashSet};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpStream;
use std::sync::atomic::{AtomicBool, Ordering as AtomicOrdering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::{Duration, Instant};

static UI_SCROLLING: AtomicBool = AtomicBool::new(false);

/// 通知图片上屏管线当前页面是否正处于平滑滚动中（用于滚动时延缓大纹理批量提交，保持帧率顺滑）。
pub fn set_scrolling(scrolling: bool) {
    UI_SCROLLING.store(scrolling, AtomicOrdering::Relaxed);
}

pub fn is_scrolling() -> bool {
    UI_SCROLLING.load(AtomicOrdering::Relaxed)
}

use image::GenericImageView;
use slint::{Image, Rgba8Pixel, SharedPixelBuffer};

use super::CoreClient;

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
            "library" => Some(Self::Library),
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

#[derive(Clone)]
pub struct DecodedImage {
    buf: SharedPixelBuffer<Rgba8Pixel>,
}

impl DecodedImage {
    pub fn from_rgba_buffer(buf: SharedPixelBuffer<Rgba8Pixel>) -> Self {
        Self { buf }
    }

    pub fn byte_len(&self) -> usize {
        (self.buf.width() as usize)
            .saturating_mul(self.buf.height() as usize)
            .saturating_mul(4)
    }

    pub fn to_slint(&self) -> Image {
        Image::from_rgba8(self.buf.clone())
    }

    /// 裁掉 ClearLogo 艺术字四周冗余透明留白并返回真实可视宽高比（横版 >= 1.55 / 方版 0.85..1.55 / 竖版 < 0.85），
    /// 避免 Emby/TMDB 透明画布留白把艺术字缩得过小或误判横竖版。
    pub fn prepare_clearlogo(&self) -> (DecodedImage, f32) {
        let src_w = self.buf.width() as usize;
        let src_h = self.buf.height() as usize;
        if src_w == 0 || src_h == 0 {
            return (self.clone(), 2.5);
        }
        let px = self.buf.as_slice();
        let mut min_x = src_w;
        let mut min_y = src_h;
        let mut max_x = 0usize;
        let mut max_y = 0usize;
        let mut any = false;
        for y in 0..src_h {
            let row = &px[y * src_w..(y + 1) * src_w];
            for (x, p) in row.iter().enumerate() {
                if p.a >= 10 {
                    if x < min_x { min_x = x; }
                    if x > max_x { max_x = x; }
                    if y < min_y { min_y = y; }
                    if y > max_y { max_y = y; }
                    any = true;
                }
            }
        }
        if !any {
            return (self.clone(), (src_w as f32) / (src_h.max(1) as f32));
        }
        // 保留 2px 安全边缘避免切掉抗锯齿柔光外沿
        let x0 = min_x.saturating_sub(2);
        let y0 = min_y.saturating_sub(2);
        let x1 = (max_x + 2).min(src_w - 1);
        let y1 = (max_y + 2).min(src_h - 1);
        let cw = x1 - x0 + 1;
        let ch = y1 - y0 + 1;
        let aspect = (cw as f32) / (ch.max(1) as f32);
        if cw * ch * 100 >= src_w * src_h * 94 {
            return (self.clone(), aspect);
        }
        let mut out = SharedPixelBuffer::<Rgba8Pixel>::new(cw as u32, ch as u32);
        let dst = out.make_mut_slice();
        for dy in 0..ch {
            let src_row = &px[(y0 + dy) * src_w + x0..(y0 + dy) * src_w + x0 + cw];
            dst[dy * cw..(dy + 1) * cw].copy_from_slice(src_row);
        }
        (DecodedImage { buf: out }, aspect)
    }

    /// 生成带抗锯齿透明圆角的居中裁剪（cover）卡片纹理：
    /// - 消除 FemtoVG `border-radius > 0 + clip: true` 触发的每卡独立 OpenGL FBO 分配；
    /// - 同时将外部图床忽略 `maxHeight` 返回的 4K 原图规整为精确显示尺寸，杜绝滚屏显存抖动。
    pub fn to_rounded_cover(&self, out_w: u32, out_h: u32, radius_px: f32) -> DecodedImage {
        let src_w = self.buf.width() as usize;
        let src_h = self.buf.height() as usize;
        let mut out = SharedPixelBuffer::<Rgba8Pixel>::new(out_w, out_h);
        if src_w == 0 || src_h == 0 || out_w == 0 || out_h == 0 {
            return DecodedImage { buf: out };
        }
        let src_px = self.buf.as_slice();
        let target_aspect = (out_w as f32) / (out_h as f32);
        let src_aspect = (src_w as f32) / (src_h as f32);
        let (crop_x0, crop_w, crop_y0, crop_h) = if src_aspect > target_aspect {
            let cw = (src_h as f32) * target_aspect;
            (((src_w as f32) - cw) * 0.5, cw, 0.0_f32, src_h as f32)
        } else {
            let ch = (src_w as f32) / target_aspect;
            (0.0_f32, src_w as f32, ((src_h as f32) - ch) * 0.5, ch)
        };

        let out_slice = out.make_mut_slice();
        let ow = out_w as usize;
        let oh = out_h as usize;
        let max_sx = (src_w - 1) as i32;
        let max_sy = (src_h - 1) as i32;
        let inv_ow = 1.0 / (out_w as f32);
        let inv_oh = 1.0 / (out_h as f32);
        let r = radius_px.clamp(0.0, (out_w.min(out_h) as f32) * 0.5);
        let r_ceil = (r.ceil() as usize + 1).min(ow / 2).min(oh / 2);

        // 预计算每列双线性采样索引与权重
        let mut col_x0 = vec![0usize; ow];
        let mut col_x1 = vec![0usize; ow];
        let mut col_tx = vec![0.0_f32; ow];
        for x in 0..ow {
            let u = ((x as f32) + 0.5) * inv_ow;
            let fx = (crop_x0 + u * crop_w - 0.5).clamp(0.0, max_sx as f32);
            let i0 = (fx.floor() as i32).clamp(0, max_sx) as usize;
            let i1 = ((i0 as i32 + 1).min(max_sx)) as usize;
            col_x0[x] = i0;
            col_x1[x] = i1;
            col_tx[x] = fx - (i0 as f32);
        }

        for y in 0..oh {
            let v = ((y as f32) + 0.5) * inv_oh;
            let fy = (crop_y0 + v * crop_h - 0.5).clamp(0.0, max_sy as f32);
            let iy0 = (fy.floor() as i32).clamp(0, max_sy) as usize;
            let iy1 = ((iy0 as i32 + 1).min(max_sy)) as usize;
            let ty = fy - (iy0 as f32);
            let omt_y = 1.0 - ty;
            let r0 = iy0 * src_w;
            let r1 = iy1 * src_w;
            let dst_row = y * ow;
            let in_corner_y = y < r_ceil || y >= oh - r_ceil;
            let cy = if y < r_ceil {
                r - ((y as f32) + 0.5)
            } else {
                ((y as f32) + 0.5) - ((oh as f32) - r)
            };

            for x in 0..ow {
                let mut alpha = 255u8;
                if in_corner_y && (x < r_ceil || x >= ow - r_ceil) {
                    let cx = if x < r_ceil {
                        r - ((x as f32) + 0.5)
                    } else {
                        ((x as f32) + 0.5) - ((ow as f32) - r)
                    };
                    if cx > 0.0 && cy > 0.0 {
                        let dist = cx.hypot(cy) - r;
                        let cov = (0.5 - dist).clamp(0.0, 1.0);
                        if cov <= 0.002 {
                            continue;
                        }
                        alpha = (cov * 255.0).round() as u8;
                    }
                }
                let ix0 = col_x0[x];
                let ix1 = col_x1[x];
                let tx = col_tx[x];
                let omt_x = 1.0 - tx;

                let p00 = src_px[r0 + ix0];
                let p10 = src_px[r0 + ix1];
                let p01 = src_px[r1 + ix0];
                let p11 = src_px[r1 + ix1];

                let w00 = omt_x * omt_y;
                let w10 = tx * omt_y;
                let w01 = omt_x * ty;
                let w11 = tx * ty;

                let pr = (p00.r as f32) * w00
                    + (p10.r as f32) * w10
                    + (p01.r as f32) * w01
                    + (p11.r as f32) * w11;
                let pg = (p00.g as f32) * w00
                    + (p10.g as f32) * w10
                    + (p01.g as f32) * w01
                    + (p11.g as f32) * w11;
                let pb = (p00.b as f32) * w00
                    + (p10.b as f32) * w10
                    + (p01.b as f32) * w01
                    + (p11.b as f32) * w11;

                out_slice[dst_row + x] = Rgba8Pixel {
                    r: pr.clamp(0.0, 255.0).round() as u8,
                    g: pg.clamp(0.0, 255.0).round() as u8,
                    b: pb.clamp(0.0, 255.0).round() as u8,
                    a: alpha,
                };
            }
        }
        DecodedImage { buf: out }
    }

    /// 将底部柔和暗角渐变与 1px 细腻玻璃内描边直接烘焙进预圆角卡片像素中：
    /// 每张可见卡片在 Slint/FemtoVG 中从 5 层圆角矢量路径缩减为 1 张纯 Image，显著降低单帧 GPU 指令数。
    fn bake_card_vignette_and_rim(mut card: DecodedImage, radius_px: f32, bottom_start: f32, bottom_dark: f32) -> DecodedImage {
        let w = card.buf.width() as usize;
        let h = card.buf.height() as usize;
        if w < 4 || h < 4 {
            return card;
        }
        let half_w = (w as f32) * 0.5;
        let half_h = (h as f32) * 0.5;
        let r_corner = radius_px.clamp(0.0, half_w.min(half_h));
        let px = card.buf.make_mut_slice();
        for y in 0..h {
            let v = (y as f32) / (h as f32);
            let gain = if v > bottom_start {
                let t = ((v - bottom_start) / (1.0 - bottom_start).max(0.01)).clamp(0.0, 1.0);
                1.0 - bottom_dark * (t * t * 0.35 + t * 0.65)
            } else {
                1.0
            };
            let ay = ((y as f32) + 0.5 - half_h).abs();
            let qy = ay - (half_h - r_corner);
            let near_edge_y = y <= 2 || y + 3 >= h || ay >= half_h - r_corner - 2.0;
            let row = y * w;
            for x in 0..w {
                let p = &mut px[row + x];
                if p.a == 0 {
                    continue;
                }
                let mut r = (p.r as f32) * gain;
                let mut g = (p.g as f32) * gain;
                let mut b = (p.b as f32) * gain;

                if near_edge_y || x <= 2 || x + 3 >= w {
                    let ax = ((x as f32) + 0.5 - half_w).abs();
                    let qx = ax - (half_w - r_corner);
                    let sdf = qx.max(0.0).hypot(qy.max(0.0)) + qx.max(qy).min(0.0) - r_corner;
                    if sdf >= -1.6 && sdf <= 0.4 {
                        // 微妙半透明玻璃内框（深浅主题下边缘皆利落）
                        let rim = 0.13 * (1.0 - ((sdf + 0.6).abs() / 1.0).clamp(0.0, 1.0));
                        r = r * (1.0 - rim) + 255.0 * rim;
                        g = g * (1.0 - rim) + 255.0 * rim;
                        b = b * (1.0 - rim) + 255.0 * rim;
                    }
                }
                p.r = r.clamp(0.0, 255.0).round() as u8;
                p.g = g.clamp(0.0, 255.0).round() as u8;
                p.b = b.clamp(0.0, 255.0).round() as u8;
            }
        }
        card
    }

    pub fn to_rounded_poster_card(&self) -> DecodedImage {
        Self::bake_card_vignette_and_rim(self.to_rounded_cover(208, 308, 16.0), 16.0, 0.76, 0.58)
    }

    pub fn to_rounded_landscape_card(&self) -> DecodedImage {
        Self::bake_card_vignette_and_rim(self.to_rounded_cover(384, 216, 16.0), 16.0, 0.72, 0.54)
    }

    /// 首页居中 Hero 16:9 展示卡（抗锯齿圆角 + 顶部微高光 + 底部影院暗角 + 1.5px 玻璃高光描边），
    /// 免除 `clip: true` FBO 与重叠边框/阴影层过绘。
    pub fn to_hero_center_card(&self) -> DecodedImage {
        let mut card = self.to_rounded_cover(960, 540, 24.0);
        let w = card.buf.width() as usize;
        let h = card.buf.height() as usize;
        let r_corner: f32 = 24.0;
        let half_w = (w as f32) * 0.5;
        let half_h = (h as f32) * 0.5;
        let px = card.buf.make_mut_slice();
        for y in 0..h {
            let v = (y as f32) / (h.max(1) as f32);
            let ay = ((y as f32) + 0.5 - half_h).abs();
            let qy = ay - (half_h - r_corner);
            let row = y * w;
            let sheen = if v < 0.14 { (1.0 - v / 0.14) * 0.08 } else { 0.0 };
            let gain = if v > 0.78 {
                1.0 - 0.22 * ((v - 0.78) / 0.22)
            } else {
                1.0
            };
            for x in 0..w {
                let p = &mut px[row + x];
                if p.a == 0 {
                    continue;
                }
                let mut rf = (p.r as f32) * gain;
                let mut gf = (p.g as f32) * gain;
                let mut bf = (p.b as f32) * gain;
                if sheen > 0.0 {
                    rf += (255.0 - rf) * sheen;
                    gf += (255.0 - gf) * sheen;
                    bf += (255.0 - bf) * sheen;
                }
                // 仅边缘 3px 区域计算解析 SDF 玻璃描边
                if x < 28 || x >= w - 28 || y < 28 || y >= h - 28 {
                    let ax = ((x as f32) + 0.5 - half_w).abs();
                    let qx = ax - (half_w - r_corner);
                    let sdf = if qx > 0.0 && qy > 0.0 {
                        qx.hypot(qy) - r_corner
                    } else {
                        qx.max(qy) - r_corner
                    };
                    let inner_px = -sdf;
                    if inner_px < 2.2 {
                        let rim = ((2.2 - inner_px.max(0.0)) / 1.8).clamp(0.0, 1.0) * 0.36;
                        rf += (255.0 - rf) * rim;
                        gf += (255.0 - gf) * rim;
                        bf += (255.0 - bf) * rim;
                    }
                }
                p.r = rf.clamp(0.0, 255.0).round() as u8;
                p.g = gf.clamp(0.0, 255.0).round() as u8;
                p.b = bf.clamp(0.0, 255.0).round() as u8;
            }
        }
        card
    }

    /// 生成首页 Banner 专用局部放大轻柔毛玻璃背景（480x270，2.2x 局部裁剪放大 + 三遍轻柔箱式模糊 + 约 44% 通透半透明与底部自然羽化），
    /// 保留影片原图真实色彩光晕与通透玻璃质感，不做白/黑遮罩；同时返回原始画面感知暗度。
    pub fn to_hero_frosted_bg(&self) -> (DecodedImage, bool) {
        const W: usize = 480;
        const H: usize = 270;
        const RADIUS: usize = 6;
        const ZOOM: f32 = 2.2;
        const BASE_ALPHA: f32 = 0.44;

        let src_w = self.buf.width() as usize;
        let src_h = self.buf.height() as usize;
        if src_w == 0 || src_h == 0 {
            let mut empty = SharedPixelBuffer::<Rgba8Pixel>::new(W as u32, H as u32);
            for p in empty.make_mut_slice() {
                *p = Rgba8Pixel { r: 24, g: 26, b: 32, a: (255.0 * BASE_ALPHA).round() as u8 };
            }
            return (DecodedImage { buf: empty }, true);
        }

        // 先按 16:9 适配，再做 2.2x 局部放大裁剪（取画面偏上中心焦点区域），双线性采样避免放大锯齿
        let src_px = self.buf.as_slice();
        let target_aspect = (W as f32) / (H as f32);
        let src_aspect = (src_w as f32) / (src_h as f32);
        let (fit_x0, fit_w, fit_y0, fit_h) = if src_aspect > target_aspect {
            let cw = (src_h as f32) * target_aspect;
            (((src_w as f32) - cw) * 0.5, cw, 0.0_f32, src_h as f32)
        } else {
            let ch = (src_w as f32) / target_aspect;
            (0.0_f32, src_w as f32, ((src_h as f32) - ch) * 0.5, ch)
        };
        let crop_w = fit_w / ZOOM;
        let crop_h = fit_h / ZOOM;
        let crop_x0 = fit_x0 + (fit_w - crop_w) * 0.5;
        let crop_y0 = fit_y0 + (fit_h - crop_h) * 0.42;

        let mut cur = vec![[0.0_f32; 3]; W * H];
        let mut tmp = vec![[0.0_f32; 3]; W * H];
        let max_sx = (src_w - 1) as f32;
        let max_sy = (src_h - 1) as f32;

        for y in 0..H {
            let v = ((y as f32) + 0.5) / (H as f32);
            let fy = (crop_y0 + v * crop_h - 0.5).clamp(0.0, max_sy);
            let y0 = fy.floor() as usize;
            let y1 = (y0 + 1).min(src_h - 1);
            let ty = fy - (y0 as f32);
            let omt_y = 1.0 - ty;
            let srow0 = y0 * src_w;
            let srow1 = y1 * src_w;
            let drow = y * W;
            for x in 0..W {
                let u = ((x as f32) + 0.5) / (W as f32);
                let fx = (crop_x0 + u * crop_w - 0.5).clamp(0.0, max_sx);
                let x0 = fx.floor() as usize;
                let x1 = (x0 + 1).min(src_w - 1);
                let tx = fx - (x0 as f32);
                let omt_x = 1.0 - tx;

                let p00 = src_px[srow0 + x0];
                let p10 = src_px[srow0 + x1];
                let p01 = src_px[srow1 + x0];
                let p11 = src_px[srow1 + x1];

                let w00 = omt_x * omt_y;
                let w10 = tx * omt_y;
                let w01 = omt_x * ty;
                let w11 = tx * ty;

                cur[drow + x] = [
                    (p00.r as f32) * w00 + (p10.r as f32) * w10 + (p01.r as f32) * w01 + (p11.r as f32) * w11,
                    (p00.g as f32) * w00 + (p10.g as f32) * w10 + (p01.g as f32) * w01 + (p11.g as f32) * w11,
                    (p00.b as f32) * w00 + (p10.b as f32) * w10 + (p01.b as f32) * w01 + (p11.b as f32) * w11,
                ];
            }
        }

        // 3 遍轻柔水平 + 垂直滑动窗口盒式模糊，严格 O(W*H) 保留局部光影轮廓与通透毛玻璃质感
        let win = (2 * RADIUS + 1) as f32;
        let inv_win = 1.0 / win;
        for _ in 0..3 {
            // 水平
            for y in 0..H {
                let row = y * W;
                let mut sr = cur[row][0] * (RADIUS as f32 + 1.0);
                let mut sg = cur[row][1] * (RADIUS as f32 + 1.0);
                let mut sb = cur[row][2] * (RADIUS as f32 + 1.0);
                for k in 1..=RADIUS {
                    let c = cur[row + k.min(W - 1)];
                    sr += c[0];
                    sg += c[1];
                    sb += c[2];
                }
                for x in 0..W {
                    tmp[row + x] = [sr * inv_win, sg * inv_win, sb * inv_win];
                    let add_x = (x + RADIUS + 1).min(W - 1);
                    let sub_x = x.saturating_sub(RADIUS);
                    let ca = cur[row + add_x];
                    let cs = cur[row + sub_x];
                    sr += ca[0] - cs[0];
                    sg += ca[1] - cs[1];
                    sb += ca[2] - cs[2];
                }
            }
            // 垂直
            for x in 0..W {
                let mut sr = tmp[x][0] * (RADIUS as f32 + 1.0);
                let mut sg = tmp[x][1] * (RADIUS as f32 + 1.0);
                let mut sb = tmp[x][2] * (RADIUS as f32 + 1.0);
                for k in 1..=RADIUS {
                    let c = tmp[k.min(H - 1) * W + x];
                    sr += c[0];
                    sg += c[1];
                    sb += c[2];
                }
                for y in 0..H {
                    cur[y * W + x] = [sr * inv_win, sg * inv_win, sb * inv_win];
                    let add_y = (y + RADIUS + 1).min(H - 1);
                    let sub_y = y.saturating_sub(RADIUS);
                    let ca = tmp[add_y * W + x];
                    let cs = tmp[sub_y * W + x];
                    sr += ca[0] - cs[0];
                    sg += ca[1] - cs[1];
                    sb += ca[2] - cs[2];
                }
            }
        }

        // 自然通透毛玻璃：轻度保真饱和度（1.05x）+ 约 44% 半透明 Alpha 直接烘焙进像素（零 FBO、无白/黑遮罩），底部 12% 柔和羽化融入画布
        let mut out = SharedPixelBuffer::<Rgba8Pixel>::new(W as u32, H as u32);
        let out_slice = out.make_mut_slice();
        let mut lum_sum = 0.0_f64;
        for y in 0..H {
            let v = ((y as f32) + 0.5) / (H as f32);
            let edge_fade = if v > 0.88 {
                let t = ((1.0 - v) / 0.12).clamp(0.0, 1.0);
                t * t * (3.0 - 2.0 * t)
            } else {
                1.0
            };
            let alpha_u8 = (255.0 * BASE_ALPHA * edge_fade).clamp(0.0, 255.0).round() as u8;
            let row = y * W;
            for x in 0..W {
                let c = cur[row + x];
                let r = c[0];
                let g = c[1];
                let b = c[2];
                let lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                let sat_boost = 1.05_f32;
                let rr = (lum + (r - lum) * sat_boost).clamp(0.0, 255.0);
                let gg = (lum + (g - lum) * sat_boost).clamp(0.0, 255.0);
                let bb = (lum + (b - lum) * sat_boost).clamp(0.0, 255.0);
                lum_sum += (0.2126 * rr as f64 + 0.7152 * gg as f64 + 0.0722 * bb as f64) / 255.0;
                out_slice[row + x] = Rgba8Pixel {
                    r: rr.round() as u8,
                    g: gg.round() as u8,
                    b: bb.round() as u8,
                    a: alpha_u8,
                };
            }
        }
        let avg_lum = lum_sum / ((W * H) as f64);
        // 亮度低于 0.58 视为暗调画面
        (DecodedImage { buf: out }, avg_lum < 0.58)
    }

    /// 按 TV 端 `Hero3DShelf` 同款 3D Y 轴透视折翼投影（±62°、景深比例 1.18、圆角梯形抗锯齿 + 透视描边 + 内侧景深压暗），
    /// 将原始剧照直接渲染为带透明底的真 3D 折叠侧卡纹理，使左右卡片向中央主卡自然聚拢。
    pub fn to_hero_folded_card(&self, fold: HeroCardFold) -> DecodedImage {
        const OUT_W: u32 = 280;
        const OUT_H: u32 = 420;
        const PAD: f32 = 4.0;

        let src_w = self.buf.width() as usize;
        let src_h = self.buf.height() as usize;
        let mut out = SharedPixelBuffer::<Rgba8Pixel>::new(OUT_W, OUT_H);
        if src_w == 0 || src_h == 0 {
            return DecodedImage { buf: out };
        }
        let src_px = self.buf.as_slice();

        // 源图居中裁剪为 16:9，避免海报兜底图被拉伸变形
        let target_aspect = 16.0_f32 / 9.0_f32;
        let src_aspect = (src_w as f32) / (src_h as f32);
        let (crop_x0, crop_w, crop_y0, crop_h) = if src_aspect > target_aspect {
            let cw = (src_h as f32) * target_aspect;
            (((src_w as f32) - cw) * 0.5, cw, 0.0_f32, src_h as f32)
        } else {
            let ch = (src_w as f32) / target_aspect;
            (0.0_f32, src_w as f32, ((src_h as f32) - ch) * 0.5, ch)
        };

        // 精确复刻 TV 端 Hero3DShelf：scale=0.76, rotationY=±62°, cameraDistance/W=1.18
        let card_w: f32 = 0.76;
        let card_h: f32 = card_w * (9.0 / 16.0);
        let half_w: f32 = card_w * 0.5;
        let half_h: f32 = card_h * 0.5;
        let radius: f32 = card_w * 0.044;
        let theta: f32 = 62.0_f32.to_radians();
        let sin_t = theta.sin();
        let cos_t = theta.cos();
        let cam_d: f32 = 1.18;
        let s: f32 = match fold {
            HeroCardFold::LeftSide => 1.0,
            HeroCardFold::RightSide => -1.0,
        };

        let f_left = cam_d / (cam_d + s * (-half_w) * sin_t);
        let f_right = cam_d / (cam_d + s * half_w * sin_t);
        let x_left = (-half_w) * cos_t * f_left;
        let x_right = half_w * cos_t * f_right;
        let proj_w = x_right - x_left;
        let max_half_y = half_h * f_left.max(f_right);
        let proj_h = 2.0 * max_half_y;
        let x_mid = 0.5 * (x_left + x_right);

        let px_scale = (((OUT_W as f32) - 2.0 * PAD) / proj_w)
            .min(((OUT_H as f32) - 2.0 * PAD) / proj_h);
        let cx_out = (OUT_W as f32) * 0.5;
        let cy_out = (OUT_H as f32) * 0.5;

        let out_slice = out.make_mut_slice();
        let out_w_usize = OUT_W as usize;
        let max_sx_i = (src_w - 1) as i32;
        let max_sy_i = (src_h - 1) as i32;

        // 逐列预计算逆透视映射，仅 280 次除法即可覆盖全部 117,600 像素
        for px in 0..OUT_W {
            let sx = x_mid + ((px as f32) + 0.5 - cx_out) / px_scale;
            let denom = cam_d * cos_t - s * sx * sin_t;
            if denom <= 1e-4 {
                continue;
            }
            let card_x = (sx * cam_d) / denom;
            // 留出 2px 屏幕容差供解析抗锯齿渐变
            let f_col = cam_d / (cam_d + s * card_x * sin_t);
            let scale_x_px = px_scale * cos_t * f_col * f_col;
            let scale_y_px = px_scale * f_col;
            if card_x.abs() > half_w + 2.5 / scale_x_px {
                continue;
            }

            let u = (card_x / card_w + 0.5).clamp(0.0, 1.0);
            let inner_t = match fold {
                HeroCardFold::LeftSide => u,
                HeroCardFold::RightSide => 1.0 - u,
            };
            // 向中心折入侧更深的 3D 景深暗化，外侧保留通透画质
            let depth_shade = 1.0 - (0.14 + 0.34 * inner_t);
            let rim_strength = 0.34 * (1.0 - 0.42 * inner_t);

            let src_fx = (crop_x0 + u * crop_w - 0.5).clamp(0.0, max_sx_i as f32);
            let ix0 = (src_fx.floor() as i32).clamp(0, max_sx_i) as usize;
            let ix1 = ((ix0 as i32 + 1).min(max_sx_i)) as usize;
            let tx = src_fx - (ix0 as f32);
            let omt_x = 1.0 - tx;

            let y_limit = half_h + 2.5 / scale_y_px;
            let py_start = ((cy_out - y_limit * scale_y_px).floor() as i32).clamp(0, OUT_H as i32) as u32;
            let py_end = ((cy_out + y_limit * scale_y_px).ceil() as i32).clamp(0, OUT_H as i32) as u32;

            let ax = card_x.abs();
            let qx = ax - (half_w - radius);
            let inv_sx_px = 1.0 / scale_x_px;
            let inv_sy_px = 1.0 / scale_y_px;

            for py in py_start..py_end {
                let sy = ((py as f32) + 0.5 - cy_out) / px_scale;
                let card_y = sy / f_col;
                let ay = card_y.abs();
                let qy = ay - (half_h - radius);

                // 圆角矩形解析 SDF 及其单位法向量（各向异性屏幕空间精确抗锯齿 + 等宽透视描边）
                let (sdf, nx, ny) = if qx > 0.0 && qy > 0.0 {
                    let dist = qx.hypot(qy);
                    let inv = if dist > 1e-6 { 1.0 / dist } else { 0.0 };
                    (dist - radius, qx * inv, qy * inv)
                } else if qx > qy {
                    (qx - radius, 1.0, 0.0)
                } else {
                    (qy - radius, 0.0, 1.0)
                };

                let step_c = (nx * inv_sx_px).hypot(ny * inv_sy_px).max(1e-6);
                let screen_dist = sdf / step_c;
                let cov = (0.5 - screen_dist).clamp(0.0, 1.0);
                if cov <= 0.002 {
                    continue;
                }

                let v = (card_y / card_h + 0.5).clamp(0.0, 1.0);
                let src_fy = (crop_y0 + v * crop_h - 0.5).clamp(0.0, max_sy_i as f32);
                let iy0 = (src_fy.floor() as i32).clamp(0, max_sy_i) as usize;
                let iy1 = ((iy0 as i32 + 1).min(max_sy_i)) as usize;
                let ty = src_fy - (iy0 as f32);
                let omt_y = 1.0 - ty;

                let r0 = iy0 * src_w;
                let r1 = iy1 * src_w;
                let p00 = src_px[r0 + ix0];
                let p10 = src_px[r0 + ix1];
                let p01 = src_px[r1 + ix0];
                let p11 = src_px[r1 + ix1];

                let w00 = omt_x * omt_y;
                let w10 = tx * omt_y;
                let w01 = omt_x * ty;
                let w11 = tx * ty;

                let mut r = (p00.r as f32) * w00
                    + (p10.r as f32) * w10
                    + (p01.r as f32) * w01
                    + (p11.r as f32) * w11;
                let mut g = (p00.g as f32) * w00
                    + (p10.g as f32) * w10
                    + (p01.g as f32) * w01
                    + (p11.g as f32) * w11;
                let mut b = (p00.b as f32) * w00
                    + (p10.b as f32) * w10
                    + (p01.b as f32) * w01
                    + (p11.b as f32) * w11;

                // 3D 景深光影：内侧压暗 + 顶部微高光 + 底部影院暗角
                let bot_vig = if v > 0.72 {
                    1.0 - 0.26 * ((v - 0.72) / 0.28)
                } else {
                    1.0
                };
                let gain = depth_shade * bot_vig;
                r *= gain;
                g *= gain;
                b *= gain;

                if v < 0.12 {
                    let sheen = (1.0 - v / 0.12) * 0.08;
                    r += (255.0 - r) * sheen;
                    g += (255.0 - g) * sheen;
                    b += (255.0 - b) * sheen;
                }

                // 1.4px 透视玻璃描边（外侧更明亮、内侧自然柔隐）
                let inner_px = -screen_dist;
                if inner_px < 1.8 {
                    let border_k = ((1.8 - inner_px.max(0.0)) / 1.4).clamp(0.0, 1.0) * rim_strength;
                    r += (255.0 - r) * border_k;
                    g += (255.0 - g) * border_k;
                    b += (255.0 - b) * border_k;
                }

                out_slice[(py as usize) * out_w_usize + (px as usize)] = Rgba8Pixel {
                    r: r.clamp(0.0, 255.0).round() as u8,
                    g: g.clamp(0.0, 255.0).round() as u8,
                    b: b.clamp(0.0, 255.0).round() as u8,
                    a: (cov * 255.0).round() as u8,
                };
            }
        }

        DecodedImage { buf: out }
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

    /// 从剧照/封面主画面提取主氛围色，分别生成适配深色主题与浅色主题的平滑过渡色：
    /// - 深色模式：保留封面色相的深邃影院氛围色（低明度、适度饱和），底部自然融向纯黑；
    /// - 浅色模式：保留封面色相的柔和宣纸通透色（高明度、克制饱和），底部自然融向纯白，消除黑块突兀感。
    pub fn extract_ambient_colors(&self) -> ([u8; 3], [u8; 3]) {
        let w = self.buf.width() as usize;
        let h = self.buf.height() as usize;
        if w == 0 || h == 0 {
            return ([18, 20, 26], [234, 236, 240]);
        }
        let pixels = self.buf.as_slice();
        let x0 = (w * 8) / 100;
        let x1 = ((w * 92) / 100).max(x0 + 1).min(w);
        let y0 = (h * 8) / 100;
        let y1 = ((h * 92) / 100).max(y0 + 1).min(h);
        let step_x = ((x1 - x0) / 28).max(1);
        let step_y = ((y1 - y0) / 16).max(1);

        let mut wr = 0.0_f32;
        let mut wg = 0.0_f32;
        let mut wb = 0.0_f32;
        let mut wsum = 0.0_f32;

        let mut y = y0;
        while y < y1 {
            let row_off = y * w;
            let mut x = x0;
            while x < x1 {
                let p = pixels[row_off + x];
                let rf = p.r as f32 / 255.0;
                let gf = p.g as f32 / 255.0;
                let bf = p.b as f32 / 255.0;
                let (_, s, l) = rgb_to_hsl(rf, gf, bf);
                let lum_w = (1.0 - ((l - 0.45).abs() * 1.75)).clamp(0.12, 1.0);
                let sat_w = 0.22 + s * s * 2.8;
                let weight = lum_w * sat_w;
                wr += rf * weight;
                wg += gf * weight;
                wb += bf * weight;
                wsum += weight;
                x += step_x;
            }
            y += step_y;
        }

        if wsum <= 1e-5 {
            return ([18, 20, 26], [234, 236, 240]);
        }
        let (hue, sat, lum) = rgb_to_hsl(wr / wsum, wg / wsum, wb / wsum);
        let s_dark = if sat < 0.07 { sat } else { (sat * 0.92).clamp(0.20, 0.58) };
        let l_dark = (lum * 0.34).clamp(0.11, 0.22);
        let s_light = if sat < 0.07 { sat } else { (sat * 0.74).clamp(0.16, 0.42) };
        let l_light = (0.81 + lum * 0.08).clamp(0.81, 0.89);

        (
            hsl_to_rgb_u8(hue, s_dark, l_dark),
            hsl_to_rgb_u8(hue, s_light, l_light),
        )
    }
}

fn rgb_to_hsl(r: f32, g: f32, b: f32) -> (f32, f32, f32) {
    let max_c = r.max(g).max(b);
    let min_c = r.min(g).min(b);
    let l = 0.5 * (max_c + min_c);
    let d = max_c - min_c;
    if d <= 1e-5 {
        return (0.0, 0.0, l);
    }
    let s = if l > 0.5 {
        d / (2.0 - max_c - min_c).max(1e-5)
    } else {
        d / (max_c + min_c).max(1e-5)
    };
    let mut h = if (max_c - r).abs() <= 1e-5 {
        (g - b) / d + if g < b { 6.0 } else { 0.0 }
    } else if (max_c - g).abs() <= 1e-5 {
        (b - r) / d + 2.0
    } else {
        (r - g) / d + 4.0
    };
    h /= 6.0;
    (h.rem_euclid(1.0), s.clamp(0.0, 1.0), l.clamp(0.0, 1.0))
}

fn hsl_to_rgb_u8(h: f32, s: f32, l: f32) -> [u8; 3] {
    if s <= 1e-5 {
        let v = (l * 255.0).clamp(0.0, 255.0).round() as u8;
        return [v, v, v];
    }
    let q = if l < 0.5 { l * (1.0 + s) } else { l + s - l * s };
    let p = 2.0 * l - q;
    let hue2rgb = |mut t: f32| -> f32 {
        if t < 0.0 {
            t += 1.0;
        }
        if t > 1.0 {
            t -= 1.0;
        }
        if t < 1.0 / 6.0 {
            p + (q - p) * 6.0 * t
        } else if t < 0.5 {
            q
        } else if t < 2.0 / 3.0 {
            p + (q - p) * (2.0 / 3.0 - t) * 6.0
        } else {
            p
        }
    };
    [
        (hue2rgb(h + 1.0 / 3.0) * 255.0).clamp(0.0, 255.0).round() as u8,
        (hue2rgb(h) * 255.0).clamp(0.0, 255.0).round() as u8,
        (hue2rgb(h - 1.0 / 3.0) * 255.0).clamp(0.0, 255.0).round() as u8,
    ]
}

static HERO_FOLDED_CACHE: OnceLock<Mutex<HashMap<(String, HeroCardFold, u32, u32), DecodedImage>>> =
    OnceLock::new();
static HERO_CENTER_CACHE: OnceLock<Mutex<HashMap<(String, u32, u32), DecodedImage>>> =
    OnceLock::new();
static HERO_FROSTED_CACHE: OnceLock<Mutex<HashMap<(String, u32, u32), (DecodedImage, bool)>>> =
    OnceLock::new();

/// 首页 3D 货架侧卡透视纹理小缓存（至多缓存 32 张左右折翼，切换轮播 0ms 零延迟复现）。
pub fn hero_folded_cached(key: &str, fold: HeroCardFold, src: &DecodedImage) -> DecodedImage {
    let map = HERO_FOLDED_CACHE.get_or_init(|| Mutex::new(HashMap::new()));
    let ck = (key.to_string(), fold, src.buf.width(), src.buf.height());
    {
        let g = map.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(hit) = g.get(&ck) {
            return hit.clone();
        }
    }
    let rendered = src.to_hero_folded_card(fold);
    {
        let mut g = map.lock().unwrap_or_else(|e| e.into_inner());
        if g.len() >= 32 {
            g.clear();
        }
        g.insert(ck, rendered.clone());
    }
    rendered
}

/// 首页居中 Hero 16:9 抗锯齿圆角纹理缓存（零 `clip: true` FBO）。
pub fn hero_center_cached(key: &str, src: &DecodedImage) -> DecodedImage {
    let map = HERO_CENTER_CACHE.get_or_init(|| Mutex::new(HashMap::new()));
    let ck = (key.to_string(), src.buf.width(), src.buf.height());
    {
        let g = map.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(hit) = g.get(&ck) {
            return hit.clone();
        }
    }
    let rendered = src.to_hero_center_card();
    {
        let mut g = map.lock().unwrap_or_else(|e| e.into_inner());
        if g.len() >= 24 {
            g.clear();
        }
        g.insert(ck, rendered.clone());
    }
    rendered
}

/// 首页毛玻璃高斯模糊背景缓存（320x180 纹理 + 感知暗度布尔值，切卡 0ms 复现）。
pub fn hero_frosted_cached(key: &str, src: &DecodedImage) -> (DecodedImage, bool) {
    let map = HERO_FROSTED_CACHE.get_or_init(|| Mutex::new(HashMap::new()));
    let ck = (key.to_string(), src.buf.width(), src.buf.height());
    {
        let g = map.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(hit) = g.get(&ck) {
            return hit.clone();
        }
    }
    let rendered = src.to_hero_frosted_bg();
    {
        let mut g = map.lock().unwrap_or_else(|e| e.into_inner());
        if g.len() >= 24 {
            g.clear();
        }
        g.insert(ck, rendered.clone());
    }
    rendered
}

#[derive(Clone)]
struct SchedulerConfig {
    worker_count: usize,
    cache_probe_workers: usize,
    min_miss_interval: Duration,
    batch_size: usize,
    batch_pause: Duration,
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

struct SchedulerState {
    /// `(img, lru_tick, rgba_bytes)`
    entries: HashMap<String, (DecodedImage, u64, usize)>,
    entry_bytes: usize,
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

    fn set_origin_alias(&self, active_url: &str, canonical_url: &str) {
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

    fn clear_memory_cache(&self) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        st.entries.clear();
        st.entry_bytes = 0;
        st.neg_cache.clear();
    }

    #[cfg(test)]
    fn set_max_cache_bytes(&self, limit: usize) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        st.max_cache_bytes = limit;
    }

    fn insert_entry_locked(st: &mut SchedulerState, key: String, img: DecodedImage) {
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

    fn lookup_best_locked(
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

    fn begin_scope(&self, scope: Scope) -> u64 {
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

    fn current_generation(&self, scope: Scope) -> u64 {
        let st = self.state.lock().unwrap();
        Self::current_gen_locked(&st, scope)
    }

    fn try_cached_best(&self, upstream_url: &str, max_height: u32) -> Option<CachedMatch> {
        if upstream_url.is_empty() {
            return None;
        }
        let rung = ladder(max_height);
        let mut st = self.state.lock().unwrap();
        Self::lookup_best_locked(&mut st, upstream_url, rung)
    }

    fn try_cached(&self, upstream_url: &str, max_height: u32) -> Option<DecodedImage> {
        match self.try_cached_best(upstream_url, max_height) {
            Some(CachedMatch::Exact(img)) => Some(img),
            _ => None,
        }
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

enum FetchOutcome {
    Ok {
        img: DecodedImage,
        cache_hit: bool,
        is_raw: bool,
    },
    CacheMiss,
    NotFound,
    RateLimited(Duration),
    Failed,
}

fn fetch_with_retry(base: &str, token: &str, upstream_url: &str, rung: u32) -> FetchOutcome {
    if base.is_empty() || token.is_empty() {
        return FetchOutcome::Failed;
    }
    for attempt in 0..2 {
        match fetch_once(base, token, upstream_url, rung, false) {
            FetchOutcome::Ok { img, cache_hit, is_raw } => {
                return FetchOutcome::Ok { img, cache_hit, is_raw };
            }
            FetchOutcome::CacheMiss => return FetchOutcome::CacheMiss,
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

thread_local! {
    /// 每个图片工作线程复用一条到本地 localserve 的 HTTP/1.1 Keep-Alive 长连接，
    /// 消除 Windows 上高频短连接 TCP 握手与 TIME_WAIT 堆积。
    static LOCAL_HTTP_CONN: RefCell<Option<(String, BufReader<TcpStream>)>> = const { RefCell::new(None) };
}

fn read_http_response_keepalive(
    reader: &mut BufReader<TcpStream>,
) -> Option<(u16, bool, bool, bool, Option<u64>, Vec<u8>)> {
    let mut status_line = String::new();
    let n = reader.read_line(&mut status_line).ok()?;
    if n == 0 {
        return None;
    }
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    if status == 0 {
        return None;
    }

    let mut is_chunked = false;
    let mut cache_hit = false;
    let mut is_raw = false;
    let mut keep_alive = true;
    let mut content_length: Option<usize> = None;
    let mut retry_after_secs: Option<u64> = None;

    let mut line = String::new();
    let mut header_count = 0usize;
    loop {
        line.clear();
        let read = reader.read_line(&mut line).ok()?;
        if read == 0 {
            return None;
        }
        let trimmed = line.trim_end_matches(&['\r', '\n'][..]);
        if trimmed.is_empty() {
            break;
        }
        header_count += 1;
        if header_count > MAX_HTTP_HEADERS {
            return None;
        }
        let lower = trimmed.to_ascii_lowercase();
        if lower.starts_with("transfer-encoding:") && lower.contains("chunked") {
            is_chunked = true;
        } else if lower.starts_with("content-length:") {
            if let Some((_, val)) = trimmed.split_once(':') {
                if let Ok(len) = val.trim().parse::<usize>() {
                    content_length = Some(len);
                }
            }
        } else if lower.starts_with("connection:") && lower.contains("close") {
            keep_alive = false;
        } else if lower.starts_with("x-lp-cache:") && lower.contains("hit") {
            cache_hit = true;
        } else if lower.starts_with("x-lp-raw:") && lower.contains('1') {
            is_raw = true;
        } else if lower.starts_with("retry-after:") {
            if let Some((_, val)) = trimmed.split_once(':') {
                if let Ok(secs) = val.trim().parse::<u64>() {
                    retry_after_secs = Some(secs);
                }
            }
        }
    }

    let body = if status == 204 || status == 304 {
        Vec::new()
    } else if is_chunked {
        let mut out = Vec::new();
        let mut size_line = String::new();
        loop {
            size_line.clear();
            if reader.read_line(&mut size_line).ok()? == 0 {
                return None;
            }
            let size_str = size_line.trim().split(';').next()?.trim();
            let size = usize::from_str_radix(size_str, 16).ok()?;
            if size == 0 {
                // 读取尾部 CRLF（以及可能存在的 trailer 行）
                let mut trailers = 0usize;
                loop {
                    size_line.clear();
                    if reader.read_line(&mut size_line).ok()? == 0 {
                        break;
                    }
                    if size_line == "\r\n" || size_line == "\n" {
                        break;
                    }
                    trailers += 1;
                    if trailers > MAX_HTTP_HEADERS {
                        return None;
                    }
                }
                break;
            }
            let new_len = out.len().checked_add(size)?;
            if new_len > MAX_HTTP_BODY_BYTES {
                return None;
            }
            let start = out.len();
            out.resize(new_len, 0);
            reader.read_exact(&mut out[start..]).ok()?;
            let mut crlf = [0u8; 2];
            reader.read_exact(&mut crlf).ok()?;
        }
        out
    } else if let Some(len) = content_length {
        if len > MAX_HTTP_BODY_BYTES {
            return None;
        }
        let mut out = vec![0u8; len];
        if len > 0 {
            reader.read_exact(&mut out).ok()?;
        }
        out
    } else {
        keep_alive = false;
        let mut out = Vec::new();
        reader
            .take((MAX_HTTP_BODY_BYTES + 1) as u64)
            .read_to_end(&mut out)
            .ok()?;
        if out.len() > MAX_HTTP_BODY_BYTES {
            return None;
        }
        out
    };

    Some((status, cache_hit, is_raw, keep_alive, retry_after_secs, body))
}

fn fetch_once(
    base_url: &str,
    token: &str,
    upstream_url: &str,
    rung: u32,
    cache_only: bool,
) -> FetchOutcome {
    let host_port = base_url
        .strip_prefix("http://")
        .unwrap_or(base_url)
        .split('/')
        .next()
        .unwrap_or("");
    if host_port.is_empty() {
        return FetchOutcome::Failed;
    }

    let path = if cache_only {
        format!("/img?src={}&h={rung}&cache_only=1", pct_encode(upstream_url))
    } else {
        format!("/img?src={}&h={rung}", pct_encode(upstream_url))
    };
    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: {host_port}\r\nX-LP-Token: {token}\r\nConnection: keep-alive\r\n\r\n"
    );
    let read_timeout = if cache_only {
        Duration::from_secs(3)
    } else {
        Duration::from_secs(20)
    };

    // 最多尝试 2 次：第 1 次尝试复用 Keep-Alive 长连接，若服务端已关闭则立即新建连接重试一次。
    let mut parsed = None;
    for attempt in 0..2 {
        let mut pooled = if attempt == 0 {
            LOCAL_HTTP_CONN.with(|cell| {
                let mut g = cell.borrow_mut();
                match g.take() {
                    Some((hp, reader)) if hp == host_port => Some(reader),
                    _ => None,
                }
            })
        } else {
            None
        };

        let reused = pooled.is_some();
        let mut reader = match pooled.take() {
            Some(r) => r,
            None => {
                let Ok(stream) = TcpStream::connect(host_port) else {
                    return FetchOutcome::Failed;
                };
                let _ = stream.set_nodelay(true);
                BufReader::with_capacity(32 * 1024, stream)
            }
        };

        let _ = reader.get_ref().set_read_timeout(Some(read_timeout));
        let _ = reader.get_ref().set_write_timeout(Some(Duration::from_secs(5)));

        if reader.get_mut().write_all(req.as_bytes()).is_err() {
            if reused {
                continue;
            }
            return FetchOutcome::Failed;
        }

        match read_http_response_keepalive(&mut reader) {
            Some((status, cache_hit, is_raw, keep_alive, retry_after_secs, body)) => {
                if keep_alive {
                    LOCAL_HTTP_CONN.with(|cell| {
                        *cell.borrow_mut() = Some((host_port.to_string(), reader));
                    });
                }
                parsed = Some((status, cache_hit, is_raw, retry_after_secs, body));
                break;
            }
            None => {
                if reused {
                    continue;
                }
                return FetchOutcome::Failed;
            }
        }
    }

    let Some((status, cache_hit, is_raw, retry_after_secs, bytes)) = parsed else {
        return FetchOutcome::Failed;
    };

    if status == 204 {
        return FetchOutcome::CacheMiss;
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

    let Ok(dyn_img) = image::load_from_memory(&bytes) else {
        return FetchOutcome::Failed;
    };
    // 防止不支持 maxHeight 参数的上游/CDN 返回 4K 超大图撑爆卡片 GPU 纹理显存
    let max_h = if rung <= 800 {
        (rung * 3 / 2).max(rung)
    } else {
        rung.max(1440)
    };
    let (w0, h0) = dyn_img.dimensions();
    let resized = if h0 > max_h && w0 > 0 && h0 > 0 {
        let nw = (((w0 as u64) * (max_h as u64)) / (h0 as u64)).max(1) as u32;
        dyn_img.resize_exact(nw, max_h, image::imageops::FilterType::Triangle)
    } else {
        dyn_img
    };
    let (w, h) = resized.dimensions();
    let rgba = resized.to_rgba8();
    let buf = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(rgba.as_raw(), w, h);
    FetchOutcome::Ok {
        img: DecodedImage { buf },
        cache_hit,
        is_raw,
    }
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
}
