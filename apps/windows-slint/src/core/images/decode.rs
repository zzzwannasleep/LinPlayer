use slint::{Image, Rgba8Pixel, SharedPixelBuffer};

#[derive(Clone)]
pub struct DecodedImage {
    pub(super) buf: SharedPixelBuffer<Rgba8Pixel>,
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
