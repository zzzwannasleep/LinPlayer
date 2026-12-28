use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use slint::{Rgba8Pixel, SharedPixelBuffer};

use super::{DecodedImage, HeroCardFold};

impl DecodedImage {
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
}

pub(super) static HERO_FOLDED_CACHE: OnceLock<Mutex<HashMap<(String, HeroCardFold, u32, u32), DecodedImage>>> =
    OnceLock::new();
pub(super) static HERO_CENTER_CACHE: OnceLock<Mutex<HashMap<(String, u32, u32), DecodedImage>>> =
    OnceLock::new();
pub(super) static HERO_FROSTED_CACHE: OnceLock<Mutex<HashMap<(String, u32, u32), (DecodedImage, bool)>>> =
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
