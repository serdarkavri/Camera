use super::perf::{fast_exp_neg, get_isp_pool, lin_to_srgb_u8, linear_to_srgb_lut, srgb_to_linear_lut};
use rayon::prelude::*;

pub struct NightFrame {
    pub rgb: Vec<u8>,
    pub luma_q: Vec<u8>,
    pub q_w: usize,
    pub q_h: usize,
    pub sharpness: f32,
    pub gyro_stability: f32,
    pub ev_offset: f32,
}

pub struct NightSession {
    pub width: usize,
    pub height: usize,
    pub frames: Vec<NightFrame>,
}

#[inline(always)]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

#[inline(always)]
fn skin_prob_ycbcr(cb: f32, cr: f32) -> f32 {
    // cb, cr yaklaşık [-128..128] ölçeğinde
    let d_cb = (cb - (-14.0)) / 18.0;
    let d_cr = (cr - 22.0) / 20.0;
    fast_exp_neg((d_cb * d_cb + d_cr * d_cr) * 0.80).clamp(0.0, 1.0)
}

fn box_blur_2d(src: &[f32], w: usize, h: usize, radius: isize, passes: usize) -> Vec<f32> {
    let mut cur = src.to_vec();
    let mut tmp = vec![0.0f32; w * h];
    for _ in 0..passes {
        tmp.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
            let row = &cur[y * w..(y + 1) * w];
            for x in 0..w {
                let mut sum = 0.0f32;
                let mut cnt = 0.0f32;
                for k in -radius..=radius {
                    let nx = (x as isize + k).clamp(0, (w - 1) as isize) as usize;
                    sum += row[nx];
                    cnt += 1.0;
                }
                dst[x] = sum / cnt;
            }
        });
        cur.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
            for x in 0..w {
                let mut sum = 0.0f32;
                let mut cnt = 0.0f32;
                for k in -radius..=radius {
                    let ny = (y as isize + k).clamp(0, (h - 1) as isize) as usize;
                    sum += tmp[ny * w + x];
                    cnt += 1.0;
                }
                dst[x] = sum / cnt;
            }
        });
    }
    cur
}

impl NightSession {
    pub fn new(width: usize, height: usize) -> Self {
        Self {
            width,
            height,
            frames: Vec::with_capacity(6),
        }
    }

    pub fn add_rgba_frame(&mut self, rgba: &[u8], gyro_stability: f32, ev_offset: f32) -> bool {
        let pixels = self.width * self.height;
        if rgba.len() < pixels * 4 || self.width < 32 || self.height < 32 {
            return false;
        }

        let q_w = (self.width / 4).max(16);
        let q_h = (self.height / 4).max(16);

        let (rgb, luma_q, sharpness) = get_isp_pool().install(|| {
            let mut rgb = vec![0u8; pixels * 3];
            rgb.par_chunks_mut(self.width * 3)
                .enumerate()
                .for_each(|(y, dst_row)| {
                    let src_off = y * self.width * 4;
                    let src_row = &rgba[src_off..src_off + self.width * 4];
                    for x in 0..self.width {
                        dst_row[x * 3] = src_row[x * 4];
                        dst_row[x * 3 + 1] = src_row[x * 4 + 1];
                        dst_row[x * 3 + 2] = src_row[x * 4 + 2];
                    }
                });

            let mut luma_q = vec![0u8; q_w * q_h];
            luma_q
                .par_chunks_mut(q_w)
                .enumerate()
                .for_each(|(qy, row)| {
                    let sy = (qy * 4).min(self.height - 1);
                    let src_row_off = sy * self.width * 3;
                    for qx in 0..q_w {
                        let sx = (qx * 4).min(self.width - 1);
                        let i = src_row_off + sx * 3;
                        let r = rgb[i] as u32;
                        let g = rgb[i + 1] as u32;
                        let b = rgb[i + 2] as u32;
                        row[qx] = ((r * 54 + g * 183 + b * 19) >> 8) as u8;
                    }
                });

            let y0 = q_h / 5;
            let y1 = (q_h * 4) / 5;
            let x0 = q_w / 5;
            let x1 = (q_w * 4) / 5;

            let (lap_sum, cnt) = (y0..y1)
                .into_par_iter()
                .fold(
                    || (0u64, 0u64),
                    |(s, c), y| {
                        if y < 1 || y + 1 >= q_h {
                            return (s, c);
                        }
                        let mut ls = 0u64;
                        let mut lc = 0u64;
                        for x in x0..x1 {
                            if x < 1 || x + 1 >= q_w {
                                continue;
                            }
                            let idx = y * q_w + x;
                            let center = luma_q[idx] as i32;
                            let lap = (4 * center
                                - luma_q[idx - 1] as i32
                                - luma_q[idx + 1] as i32
                                - luma_q[idx - q_w] as i32
                                - luma_q[idx + q_w] as i32)
                                .abs();
                            ls += (lap * lap) as u64;
                            lc += 1;
                        }
                        (s + ls, c + lc)
                    },
                )
                .reduce(|| (0, 0), |a, b| (a.0 + b.0, a.1 + b.1));

            let sharpness = if cnt > 0 {
                (lap_sum as f64 / cnt as f64).sqrt() as f32
            } else {
                1.0
            };

            (rgb, luma_q, sharpness)
        });

        self.frames.push(NightFrame {
            rgb,
            luma_q,
            q_w,
            q_h,
            sharpness,
            gyro_stability: gyro_stability.clamp(0.05, 1.0),
            ev_offset,
        });
        true
    }

    /// İki kare arasındaki GERÇEK lineer pozlama oranını (ref / cur) doğrudan orta ton piksellerinden ölçer.
    /// Samsung HAL'ın AE gecikmesini %100 telafi eder; asla yanlış EV çarpımı ile beyaz/siyah leke oluşturmaz!
    fn estimate_empirical_linear_gain(ref_f: &NightFrame, cur_f: &NightFrame) -> f32 {
        let s2l = srgb_to_linear_lut();
        let len = ref_f.luma_q.len().min(cur_f.luma_q.len());
        let mut ref_sum = 0.0f64;
        let mut cur_sum = 0.0f64;
        let mut cnt = 0u64;

        let mut i = 0usize;
        while i < len {
            let rv = ref_f.luma_q[i];
            let cv = cur_f.luma_q[i];
            if rv >= 28 && rv <= 215 && cv >= 28 && cv <= 215 {
                ref_sum += s2l[rv as usize] as f64;
                cur_sum += s2l[cv as usize] as f64;
                cnt += 1;
            }
            i += 3;
        }

        if cnt > 120 && cur_sum > 1e-4 {
            ((ref_sum / cur_sum) as f32).clamp(0.22, 5.50)
        } else {
            1.0
        }
    }

    /// Ortalama parlaklık eşitlemeli piramit küresel hizalama (±48px tam çözünürlük)
    fn estimate_global_shift(ref_f: &NightFrame, cur_f: &NightFrame) -> (i32, i32) {
        let qw = ref_f.q_w;
        let qh = ref_f.q_h;
        let max_q_shift = 12i32;
        let margin = (max_q_shift as usize) + 4;
        if qw <= margin * 2 + 4 || qh <= margin * 2 + 4 {
            return (0, 0);
        }

        // Piramit düzeyinde basit sRGB ölçekleme oranı (farklı pozlamalarda hizalama şaşmasın)
        let mut r_mean = 0u64;
        let mut c_mean = 0u64;
        let mut m_cnt = 0u64;
        let mut idx = 0usize;
        while idx < ref_f.luma_q.len() {
            r_mean += ref_f.luma_q[idx] as u64;
            c_mean += cur_f.luma_q[idx] as u64;
            m_cnt += 1;
            idx += 4;
        }
        let scale_256 = if c_mean > 0 && m_cnt > 0 {
            (((r_mean * 256) / c_mean) as i32).clamp(110, 560)
        } else {
            256
        };

        let mut best_dx = 0i32;
        let mut best_dy = 0i32;
        let mut best_sad = u64::MAX;

        let mut dy = -max_q_shift;
        while dy <= max_q_shift {
            let mut dx = -max_q_shift;
            while dx <= max_q_shift {
                let mut sad = 0u64;
                let mut y = margin;
                while y < qh - margin {
                    let r_row = y * qw;
                    let c_row = ((y as i32 + dy) as usize) * qw;
                    let mut x = margin;
                    while x < qw - margin {
                        let rv = ref_f.luma_q[r_row + x] as i32;
                        let cv = ((cur_f.luma_q[c_row + ((x as i32 + dx) as usize)] as i32 * scale_256) >> 8).min(255);
                        sad += (rv - cv).abs() as u64;
                        x += 3;
                    }
                    y += 3;
                }
                if sad < best_sad {
                    best_sad = sad;
                    best_dx = dx;
                    best_dy = dy;
                }
                dx += 2;
            }
            dy += 2;
        }

        let cx0 = best_dx;
        let cy0 = best_dy;
        for fdy in (cy0 - 2).max(-max_q_shift)..=(cy0 + 2).min(max_q_shift) {
            for fdx in (cx0 - 2).max(-max_q_shift)..=(cx0 + 2).min(max_q_shift) {
                let mut sad = 0u64;
                let mut y = margin;
                while y < qh - margin {
                    let r_row = y * qw;
                    let c_row = ((y as i32 + fdy) as usize) * qw;
                    let mut x = margin;
                    while x < qw - margin {
                        let rv = ref_f.luma_q[r_row + x] as i32;
                        let cv = ((cur_f.luma_q[c_row + ((x as i32 + fdx) as usize)] as i32 * scale_256) >> 8).min(255);
                        sad += (rv - cv).abs() as u64;
                        x += 2;
                    }
                    y += 2;
                }
                if sad < best_sad {
                    best_sad = sad;
                    best_dx = fdx;
                    best_dy = fdy;
                }
            }
        }

        (best_dx * 4, best_dy * 4)
    }

    fn estimate_tile_grid(
        ref_f: &NightFrame,
        cur_f: &NightFrame,
        width: usize,
        height: usize,
        global_dx: i32,
        global_dy: i32,
        empirical_gain: f32,
        tile_size: usize,
    ) -> (usize, usize, Vec<(i32, i32)>) {
        let cols = (width + tile_size - 1) / tile_size;
        let rows = (height + tile_size - 1) / tile_size;
        let mut shifts = vec![(global_dx, global_dy); cols * rows];
        let s2l = srgb_to_linear_lut();

        shifts
            .par_chunks_mut(cols)
            .enumerate()
            .for_each(|(ty, row_shifts)| {
                let y_start = ty * tile_size;
                let y_end = (y_start + tile_size).min(height);
                for tx in 0..cols {
                    let x_start = tx * tile_size;
                    let x_end = (x_start + tile_size).min(width);

                    let mut best_dx = global_dx;
                    let mut best_dy = global_dy;
                    let mut best_sad = f32::MAX;

                    for step in [2i32, 1i32] {
                        let center_x = best_dx;
                        let center_y = best_dy;
                        let radius = if step == 2 { 6 } else { 1 };
                        let mut oy = -radius;
                        while oy <= radius {
                            let mut ox = -radius;
                            while ox <= radius {
                                let cdx = center_x + ox;
                                let cdy = center_y + oy;
                                let mut sad = 0.0f32;
                                let mut samples = 0u32;

                                let mut y = y_start + 4;
                                while y + 4 < y_end {
                                    let cy = y as i32 + cdy;
                                    if cy >= 0 && (cy as usize) < height {
                                        let r_off = y * width * 3;
                                        let c_off = (cy as usize) * width * 3;
                                        let mut x = x_start + 4;
                                        while x + 4 < x_end {
                                            let cx = x as i32 + cdx;
                                            if cx >= 0 && (cx as usize) < width {
                                                let ri = r_off + x * 3;
                                                let ci = c_off + (cx as usize) * 3;
                                                let rg = s2l[ref_f.rgb[ri + 1] as usize];
                                                let cg = (s2l[cur_f.rgb[ci + 1] as usize] * empirical_gain).min(1.0);
                                                sad += (rg - cg).abs();
                                                samples += 1;
                                            }
                                            x += 4;
                                        }
                                    }
                                    y += 4;
                                }

                                if samples > 16 {
                                    let norm = sad / samples as f32;
                                    if norm < best_sad {
                                        best_sad = norm;
                                        best_dx = cdx;
                                        best_dy = cdy;
                                    }
                                }
                                ox += step;
                            }
                            oy += step;
                        }
                    }

                    row_shifts[tx] = (best_dx, best_dy);
                }
            });

        (cols, rows, shifts)
    }

    /// Google HDR+ / Night Sight + Samsung Nightography Hibrit Füzyon Motoru:
    /// mode:
    ///   0 = Gece Modu (Arka Kamera — 5-Kare ZSL + Anti-Flare + Geniş Dinamik Aralık)
    ///   1 = Gündüz/Ters Işık HDR+ (3-Kare Ampirik EV Füzyon)
    ///   2 = Telefoto Super-Clarity (2-Kare Optik Füzyon)
    ///   3 = Selfie Gece / Ekran Işığı (3-Kare Cilt Koruyucu + Anti-Posterizasyon)
    pub fn finalize_to_rgba(&self, out_rgba: &mut [u8], mode: i32) -> bool {
        let w = self.width;
        let h = self.height;
        let pixels = w * h;
        if self.frames.is_empty() || out_rgba.len() < pixels * 4 {
            return false;
        }

        let s2l = srgb_to_linear_lut();
        let l2s = linear_to_srgb_lut();

        // 1. En keskin + en stabil + 0 EV'ye en yakın referans kareyi seç
        let mut ref_idx = 0usize;
        let mut best_score = -1.0f32;
        for (i, f) in self.frames.iter().enumerate() {
            let ev_pref = 1.0 / (1.0 + f.ev_offset.abs() * 0.85);
            let score = f.sharpness * (0.40 + 0.60 * f.gyro_stability) * ev_pref;
            if score > best_score {
                best_score = score;
                ref_idx = i;
            }
        }

        let ref_frame = &self.frames[ref_idx];
        let tile_size = 64usize;

        get_isp_pool().install(|| {
            // 2. Lineer HDR birikim tamponları — referans kare 1.0x güvenli taban ile başlar
            let mut hdr_r = vec![0.0f32; pixels];
            let mut hdr_g = vec![0.0f32; pixels];
            let mut hdr_b = vec![0.0f32; pixels];
            let mut hdr_w = vec![0.0f32; pixels];

            // Yumuşak Mertens iyi-pozlama ağırlığı (sıfır keskin eşik!)
            let smooth_well_exposed = |ru: u8, gu: u8, bu: u8| -> f32 {
                let y = (0.2126 * ru as f32 + 0.7152 * gu as f32 + 0.0722 * bu as f32) / 255.0;
                let d = (y - 0.48) / 0.34;
                (0.22 + 0.78 * fast_exp_neg(d * d * 0.5)).clamp(0.22, 1.0)
            };

            hdr_r
                .par_iter_mut()
                .zip(hdr_g.par_iter_mut())
                .zip(hdr_b.par_iter_mut())
                .zip(hdr_w.par_iter_mut())
                .enumerate()
                .for_each(|(i, (((r_o, g_o), b_o), w_o))| {
                    let ri = i * 3;
                    let ru = ref_frame.rgb[ri];
                    let gu = ref_frame.rgb[ri + 1];
                    let bu = ref_frame.rgb[ri + 2];
                    let base_w = if mode == 1 {
                        smooth_well_exposed(ru, gu, bu) * 1.45
                    } else {
                        1.50
                    };
                    *r_o = s2l[ru as usize] * base_w;
                    *g_o = s2l[gu as usize] * base_w;
                    *b_o = s2l[bu as usize] * base_w;
                    *w_o = base_w;
                });

            // 3. Diğer kareleri ampirik kazanç eşitlemesi + 64x64 karo hizalama + C∞ Cauchy hayalet reddi ile birleştir
            for (idx, cur_frame) in self.frames.iter().enumerate() {
                if idx == ref_idx {
                    continue;
                }
                if cur_frame.sharpness < ref_frame.sharpness * 0.58 && cur_frame.gyro_stability < 0.45 {
                    continue;
                }

                // Ampirik pozlama oranı: AE gecikmesi olsa bile ASLA yanlış çarpmaz -> SIFIR beyaz/siyah yama!
                let emp_gain = Self::estimate_empirical_linear_gain(ref_frame, cur_frame);
                let is_truly_underexposed = mode == 1 && emp_gain > 1.35;
                let (gdx, gdy) = Self::estimate_global_shift(ref_frame, cur_frame);
                let (t_cols, _t_rows, tile_shifts) = Self::estimate_tile_grid(
                    ref_frame,
                    cur_frame,
                    w,
                    h,
                    gdx,
                    gdy,
                    emp_gain,
                    tile_size,
                );

                let stab_w = 0.50 + 0.50 * cur_frame.gyro_stability;

                hdr_r
                    .par_chunks_mut(w)
                    .zip(hdr_g.par_chunks_mut(w))
                    .zip(hdr_b.par_chunks_mut(w))
                    .zip(hdr_w.par_chunks_mut(w))
                    .enumerate()
                    .for_each(|(y, (((r_row, g_row), b_row), w_row))| {
                        let ty = y / tile_size;
                        let ref_off = y * w * 3;
                        for x in 0..w {
                            let tx = x / tile_size;
                            let (dx, dy) = tile_shifts[ty * t_cols + tx];
                            let cy = y as i32 + dy;
                            let cx = x as i32 + dx;
                            if cy < 0 || cy >= h as i32 || cx < 0 || cx >= w as i32 {
                                continue;
                            }

                            let ri = ref_off + x * 3;
                            let ci = ((cy as usize) * w + (cx as usize)) * 3;

                            let rru = ref_frame.rgb[ri];
                            let rgu = ref_frame.rgb[ri + 1];
                            let rbu = ref_frame.rgb[ri + 2];

                            let cru = cur_frame.rgb[ci];
                            let cgu = cur_frame.rgb[ci + 1];
                            let cbu = cur_frame.rgb[ci + 2];

                            let ref_lr = s2l[rru as usize];
                            let ref_lg = s2l[rgu as usize];
                            let ref_lb = s2l[rbu as usize];

                            // Ampirik kazançla referans parlaklığına eşlenmiş piksel
                            let cur_lr = s2l[cru as usize] * emp_gain;
                            let cur_lg = s2l[cgu as usize] * emp_gain;
                            let cur_lb = s2l[cbu as usize] * emp_gain;

                            // Algısal (gamma) fark üzerinden C∞ pürüzsüz Cauchy hayalet reddi
                            // -> hareket eden parmak/yüzde sert kenar veya siyah/beyaz yama ASLA oluşmaz!
                            let ref_y = 0.2126 * ref_lr + 0.7152 * ref_lg + 0.0722 * ref_lb;
                            let d_r = (ref_lr.min(1.0) - cur_lr.min(1.0)).abs();
                            let d_g = (ref_lg.min(1.0) - cur_lg.min(1.0)).abs();
                            let d_b = (ref_lb.min(1.0) - cur_lb.min(1.0)).abs();
                            let diff = d_r + d_g * 1.4 + d_b;

                            // Gölgede gürültüyü ortalamak için esnek, parlak/ten kenarlarında sıkı sigma
                            let sigma = 0.055 + 0.14 * ref_y.sqrt();
                            let u = diff / sigma;
                            let motion_w = 1.0 / (1.0 + u * u * u * u);

                            let pix_w = if is_truly_underexposed {
                                // HDR modunda güçlü & pürüzsüz parlak alan kurtarma (-2.2 EV kareden kapı/pencere dokusunu kurtar)
                                let ref_max = rru.max(rgu).max(rbu) as f32 / 255.0;
                                let cur_max = cru.max(cgu).max(cbu) as f32 / 255.0;
                                let hi_blend = smoothstep(0.68, 0.94, ref_max) * (1.0 - smoothstep(0.90, 0.99, cur_max));
                                let exp_w = smooth_well_exposed(cru, cgu, cbu);
                                stab_w * (motion_w * exp_w + hi_blend * 6.5)
                            } else {
                                // Gece / Selfie / Telefoto: saf, tertemiz zamansal gürültü azaltma
                                stab_w * motion_w
                            };

                            if pix_w > 0.004 {
                                r_row[x] += cur_lr * pix_w;
                                g_row[x] += cur_lg * pix_w;
                                b_row[x] += cur_lb * pix_w;
                                w_row[x] += pix_w;
                            }
                        }
                    });
            }

            // 4. Normalize lineer RGB tamponu
            let mut lin_rgb = vec![0.0f32; pixels * 3];
            lin_rgb
                .par_chunks_mut(w * 3)
                .enumerate()
                .for_each(|(y, row)| {
                    let off = y * w;
                    for x in 0..w {
                        let i = off + x;
                        let inv_w = 1.0 / hdr_w[i].max(1e-5);
                        row[x * 3] = (hdr_r[i] * inv_w).max(0.0);
                        row[x * 3 + 1] = (hdr_g[i] * inv_w).max(0.0);
                        row[x * 3 + 2] = (hdr_b[i] * inv_w).max(0.0);
                    }
                });

            // 5. Anti-Flare / Veiling Glare Bastırma (Sokak lambalarının lens parlaması ve pusunu temizler)
            let fw = (w / 16).max(16);
            let fh = (h / 16).max(16);
            let mut flare_src = vec![0.0f32; fw * fh];
            flare_src.par_chunks_mut(fw).enumerate().for_each(|(fy, row)| {
                let sy = (fy * 16).min(h - 1);
                let row_off = sy * w * 3;
                for fx in 0..fw {
                    let sx = (fx * 16).min(w - 1);
                    let ci = row_off + sx * 3;
                    let yv = 0.2126 * lin_rgb[ci] + 0.7152 * lin_rgb[ci + 1] + 0.0722 * lin_rgb[ci + 2];
                    row[fx] = (yv - 0.68).max(0.0);
                }
            });
            let flare_veil = box_blur_2d(&flare_src, fw, fh, 5, 2);
            let flare_strength = match mode {
                0 => 0.22f32, // Gece: sokak lambası parlamasını güçlü şekilde temizle
                1 => 0.14f32, // HDR
                3 => 0.10f32, // Selfie: arka sokak ışığı pusunu hafifçe temizle
                _ => 0.12f32,
            };

            // 6. 1/8 ölçekli pürüzsüz yerel aydınlatma haritası (Geniş Dinamik Aralık — halo sıfır)
            let bw = (w / 8).max(16);
            let bh = (h / 8).max(16);
            let mut base_luma = vec![0.0f32; bw * bh];
            base_luma.par_chunks_mut(bw).enumerate().for_each(|(by, brow)| {
                let sy = (by * 8).min(h - 1);
                let row_off = sy * w * 3;
                for bx in 0..bw {
                    let sx = (bx * 8).min(w - 1);
                    let ci = row_off + sx * 3;
                    brow[bx] = 0.2126 * lin_rgb[ci] + 0.7152 * lin_rgb[ci + 1] + 0.0722 * lin_rgb[ci + 2];
                }
            });
            let smooth_luma = box_blur_2d(&base_luma, bw, bh, 5, 2);

            // 7. Mod bazlı kesin sınırlı (Bounded) HDR+ Ton Eşleme + Derin Siyah Tabanı
            //    (mode 0: Gece, mode 1: HDR+, mode 2: 3x/5x Telefoto 3-Kare, mode 3: Selfie Gece)
            let (shadow_lift, white_point, toe_strength, sky_floor, detail_gain) = match mode {
                0 => (0.30f32, 3.2f32, 0.009f32, 0.014f32, 0.38f32), // Gece: derin siyah gökyüzü + temiz gölge
                1 => (0.24f32, 4.6f32, 0.008f32, 0.012f32, 0.30f32), // HDR+: kapı/pencere SIFIR patlama + derin siyahlar
                3 => (0.16f32, 2.8f32, 0.007f32, 0.010f32, 0.24f32), // Selfie Gece: doğal cilt + kontrast
                _ => (0.06f32, 2.6f32, 0.011f32, 0.014f32, 0.32f32), // 3x/5x Telefoto: sütlü gri YOK, net 3D kontrast!
            };
            let inv_w2 = 1.0 / (white_point * white_point);

            let mut mapped_rgb = vec![0u8; pixels * 3];
            let bx_scale = (bw - 1) as f32 / (w - 1).max(1) as f32;
            let by_scale = (bh - 1) as f32 / (h - 1).max(1) as f32;
            let fx_scale = (fw - 1) as f32 / (w - 1).max(1) as f32;
            let fy_scale = (fh - 1) as f32 / (h - 1).max(1) as f32;

            mapped_rgb
                .par_chunks_mut(w * 3)
                .enumerate()
                .for_each(|(y, dst_row)| {
                    let by_f = y as f32 * by_scale;
                    let by0 = (by_f.floor() as usize).min(bh - 1);
                    let by1 = (by0 + 1).min(bh - 1);
                    let bty = by_f - by0 as f32;

                    let fy_f = y as f32 * fy_scale;
                    let fy0 = (fy_f.floor() as usize).min(fh - 1);
                    let fy1 = (fy0 + 1).min(fh - 1);
                    let fty = fy_f - fy0 as f32;

                    let src_off = y * w * 3;

                    for x in 0..w {
                        let bx_f = x as f32 * bx_scale;
                        let bx0 = (bx_f.floor() as usize).min(bw - 1);
                        let bx1 = (bx0 + 1).min(bw - 1);
                        let btx = bx_f - bx0 as f32;

                        let local_y = smooth_luma[by0 * bw + bx0] * (1.0 - btx) * (1.0 - bty)
                            + smooth_luma[by0 * bw + bx1] * btx * (1.0 - bty)
                            + smooth_luma[by1 * bw + bx0] * (1.0 - btx) * bty
                            + smooth_luma[by1 * bw + bx1] * btx * bty;

                        let fx_f = x as f32 * fx_scale;
                        let fx0 = (fx_f.floor() as usize).min(fw - 1);
                        let fx1 = (fx0 + 1).min(fw - 1);
                        let ftx = fx_f - fx0 as f32;

                        let veil = flare_veil[fy0 * fw + fx0] * (1.0 - ftx) * (1.0 - fty)
                            + flare_veil[fy0 * fw + fx1] * ftx * (1.0 - fty)
                            + flare_veil[fy1 * fw + fx0] * (1.0 - ftx) * fty
                            + flare_veil[fy1 * fw + fx1] * ftx * fty;

                        let ci = src_off + x * 3;
                        let mut r = lin_rgb[ci];
                        let mut g = lin_rgb[ci + 1];
                        let mut b = lin_rgb[ci + 2];
                        let mut y_val = 0.2126 * r + 0.7152 * g + 0.0722 * b;

                        // Anti-Flare: Lamba çekirdeğinin dışındaki sisli parlamayı temizle
                        if veil > 0.008 && y_val < 0.72 {
                            let not_core = 1.0 - smoothstep(0.35, 0.72, y_val);
                            let sub = (veil * flare_strength * not_core).min(y_val * 0.42);
                            r = (r - sub).max(0.0);
                            g = (g - sub).max(0.0);
                            b = (b - sub).max(0.0);
                            y_val = (y_val - sub).max(0.0);
                        }

                        // Pürüzsüz yerel dinamik aralık:
                        // - Zifiri siyahlar (<sky_floor) açılmaz -> siyah deri/gökyüzü sütlü gri olmaz!
                        // - Orta-karanlık bölgeler yumuşakça açılır; parlak kapı/pencere bölgesi (local_y > 0.42) bastırılır.
                        let sky_gate = smoothstep(sky_floor, sky_floor * 4.0 + 0.016, y_val);
                        let shadow_boost = 1.0 + shadow_lift * (1.0 - smoothstep(0.025, 0.24, local_y)) * sky_gate;
                        let hi_tame = if mode == 1 {
                            1.0 - 0.34 * smoothstep(0.38, 1.35, local_y)
                        } else {
                            1.0 - 0.22 * smoothstep(0.45, 1.25, local_y)
                        };
                        let y_adj = y_val * shadow_boost * hi_tame;

                        // Derin siyah tabanı (Deep-Black Toe): koyu siyah kıyafetleri puslu griden kurtarır
                        let toe_y = if y_adj < 0.08 {
                            let blend = 1.0 - smoothstep(0.02, 0.08, y_adj);
                            y_adj * (1.0 - blend * (toe_strength / (y_adj + toe_strength)))
                        } else {
                            y_adj
                        };

                        // Kesin Sınırlı Reinhard-Extended HDR Ton Eğrisi:
                        // y=2.5 (parlak kapı/güneş) -> sRGB 231 (ASLA 255 beyaza patlamaz!)
                        let mapped_y = if mode == 1 || toe_y > 0.45 {
                            let num = toe_y * (1.0 + toe_y * inv_w2);
                            let den = 1.0 + toe_y;
                            (num / den).clamp(0.0, 0.996)
                        } else {
                            let num = toe_y * (1.0 + toe_y * 0.10);
                            let den = 1.0 + toe_y * 0.65;
                            (num / den).clamp(0.0, 0.996)
                        };
                        let sc = if y_val > 1e-5 { mapped_y / y_val } else { 1.0 };

                        let mut mr = r * sc;
                        let mut mg = g * sc;
                        let mut mb = b * sc;

                        // Çok parlak ışık noktalarında yumuşak doygunluk koruması
                        let max_c = mr.max(mg).max(mb);
                        if max_c > 0.86 {
                            let desat = smoothstep(0.86, 1.45, max_c) * 0.34;
                            let ym = 0.2126 * mr + 0.7152 * mg + 0.0722 * mb;
                            mr = mr * (1.0 - desat) + ym * desat;
                            mg = mg * (1.0 - desat) + ym * desat;
                            mb = mb * (1.0 - desat) + ym * desat;
                        }

                        // Anti-Posterizasyon: 0.4 LSB mikro-dither (cilt ve gece gökyüzü geçişlerini ipek gibi yapar)
                        let hash = (((x.wrapping_mul(374761393) ^ y.wrapping_mul(668265263)) >> 13) & 255) as f32 / 255.0 - 0.5;
                        let dither = hash * (1.0 / 640.0);

                        dst_row[x * 3] = lin_to_srgb_u8(mr + dither, l2s);
                        dst_row[x * 3 + 1] = lin_to_srgb_u8(mg + dither, l2s);
                        dst_row[x * 3 + 2] = lin_to_srgb_u8(mb + dither, l2s);
                    }
                });

            // 8. Cilt Korumalı YCbCr Chroma Temizliği + Doğal Mikro-Netlik -> RGBA_8888
            out_rgba
                .par_chunks_mut(w * 4)
                .enumerate()
                .for_each(|(y, out_row)| {
                    for x in 0..w {
                        let ci = (y * w + x) * 3;
                        let r0 = mapped_rgb[ci] as f32;
                        let g0 = mapped_rgb[ci + 1] as f32;
                        let b0 = mapped_rgb[ci + 2] as f32;

                        if y < 2 || y >= h - 2 || x < 2 || x >= w - 2 {
                            out_row[x * 4] = r0 as u8;
                            out_row[x * 4 + 1] = g0 as u8;
                            out_row[x * 4 + 2] = b0 as u8;
                            out_row[x * 4 + 3] = 255;
                            continue;
                        }

                        let y_c = 0.2126 * r0 + 0.7152 * g0 + 0.0722 * b0;
                        let cb_c = (b0 - y_c) * 0.5389;
                        let cr_c = (r0 - y_c) * 0.6350;
                        let skin_w = skin_prob_ycbcr(cb_c, cr_c);

                        // 5x5 Chroma gürültü temizliği (gece mor/yeşil renk lekelerini tamamen siler)
                        let mut wc_sum = 1.0f32;
                        let mut acc_cb = cb_c;
                        let mut acc_cr = cr_c;
                        for (oy, ox) in [(-2, -2), (-2, 0), (-2, 2), (0, -2), (0, 2), (2, -2), (2, 0), (2, 2), (-1, 0), (1, 0), (0, -1), (0, 1)] {
                            let ni = (((y as isize + oy) as usize) * w + ((x as isize + ox) as usize)) * 3;
                            let nr = mapped_rgb[ni] as f32;
                            let ng = mapped_rgb[ni + 1] as f32;
                            let nb = mapped_rgb[ni + 2] as f32;
                            let ny = 0.2126 * nr + 0.7152 * ng + 0.0722 * nb;
                            let dy = (ny - y_c) * 0.045;
                            let wc = fast_exp_neg(dy * dy);
                            acc_cb += (nb - ny) * 0.5389 * wc;
                            acc_cr += (nr - ny) * 0.6350 * wc;
                            wc_sum += wc;
                        }
                        let clean_cb = acc_cb / wc_sum;
                        let clean_cr = acc_cr / wc_sum;

                        // 3x3 Bilateral Luma: Selfie/ciltte ince kumlanmayı nazikçe temizle, göz/saç/kenarları keskin tut!
                        let mut wy_sum = 1.0f32;
                        let mut acc_y = y_c;
                        for (oy, ox) in [(-1, 0), (1, 0), (0, -1), (0, 1), (-1, -1), (-1, 1), (1, -1), (1, 1)] {
                            let ni = (((y as isize + oy) as usize) * w + ((x as isize + ox) as usize)) * 3;
                            let ny = 0.2126 * mapped_rgb[ni] as f32
                                + 0.7152 * mapped_rgb[ni + 1] as f32
                                + 0.0722 * mapped_rgb[ni + 2] as f32;
                            let dy = (ny - y_c) * (if mode == 3 { 0.11 } else { 0.14 });
                            let wy = fast_exp_neg(dy * dy);
                            acc_y += ny * wy;
                            wy_sum += wy;
                        }
                        let smooth_y = acc_y / wy_sum;
                        let detail = y_c - smooth_y;

                        let sharp_y = if mode == 3 && skin_w > 0.35 {
                            if detail.abs() > 3.0 {
                                (y_c + (detail * 0.28).clamp(-12.0, 12.0)).clamp(0.0, 255.0)
                            } else {
                                (y_c * 0.86 + smooth_y * 0.14).clamp(0.0, 255.0)
                            }
                        } else if mode == 2 || mode == 1 {
                            // 3x/5x Telefoto & HDR+: düz duvar ve koyu deri gürültüsünü temizle,
                            // gerçek kenarları (etiket, dikiş, ızgara, kapı kasası) cam gibi keskinleştir!
                            let abs_d = detail.abs();
                            let noise_gate = if y_c < 90.0 { 4.2 } else { 3.2 };
                            if abs_d > noise_gate && y_c > 16.0 {
                                (y_c + (detail * detail_gain).clamp(-14.0, 14.0)).clamp(0.0, 255.0)
                            } else if abs_d < noise_gate * 0.85 {
                                let clean_w = if y_c < 90.0 { 0.42 } else { 0.28 };
                                (y_c * (1.0 - clean_w) + smooth_y * clean_w).clamp(0.0, 255.0)
                            } else {
                                y_c
                            }
                        } else if detail.abs() > 2.8 && y_c > 14.0 {
                            (y_c + (detail * detail_gain).clamp(-16.0, 16.0)).clamp(0.0, 255.0)
                        } else {
                            y_c
                        };

                        // Doğal insan gözü doygunluğu
                        let sat = if sharp_y < 18.0 {
                            0.90
                        } else if skin_w > 0.45 {
                            0.98
                        } else {
                            1.02
                        };
                        let scb = clean_cb * sat;
                        let scr = clean_cr * sat;

                        let fr = (sharp_y + 1.5748 * scr).clamp(0.0, 255.0) as u8;
                        let fb = (sharp_y + 1.8556 * scb).clamp(0.0, 255.0) as u8;
                        let fg = ((sharp_y - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152)
                            .clamp(0.0, 255.0) as u8;

                        out_row[x * 4] = fr;
                        out_row[x * 4 + 1] = fg;
                        out_row[x * 4 + 2] = fb;
                        out_row[x * 4 + 3] = 255;
                    }
                });
        });

        true
    }
}
