use super::perf::{fast_exp_neg, get_isp_pool};
use rayon::prelude::*;

pub struct NightFrame {
    pub rgb: Vec<u8>,
    pub luma_q: Vec<u8>, // 1/4 ölçekli parlaklık haritası (hızlı piramit hizalama)
    pub q_w: usize,
    pub q_h: usize,
    pub sharpness: f32,
    pub gyro_stability: f32,
}

pub struct NightSession {
    pub width: usize,
    pub height: usize,
    pub frames: Vec<NightFrame>,
}

impl NightSession {
    pub fn new(width: usize, height: usize) -> Self {
        Self {
            width,
            height,
            frames: Vec::with_capacity(6),
        }
    }

    /// RGBA_8888 gelen kareyi kompakt RGB888'e dönüştürür, 1/4 piramit parlaklığı üretir
    /// ve Laplacian keskinlik puanını hesaplar.
    pub fn add_rgba_frame(&mut self, rgba: &[u8], gyro_stability: f32) -> bool {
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

            // Laplacian kenar keskinliği (orta %60 alanda ölçülür)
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
        });
        true
    }

    /// 1/4 ölçekli piramitte geniş menzilli (±48px tam çözünürlük) küresel kayma tahmini
    fn estimate_global_shift(ref_f: &NightFrame, cur_f: &NightFrame) -> (i32, i32) {
        let qw = ref_f.q_w;
        let qh = ref_f.q_h;
        let max_q_shift = 12i32; // 12 * 4 = ±48 piksel tam çözünürlük hareket telafisi
        let margin = (max_q_shift as usize) + 4;
        if qw <= margin * 2 + 4 || qh <= margin * 2 + 4 {
            return (0, 0);
        }

        // Kaba arama (adım 2)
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
                        let cv = cur_f.luma_q[c_row + ((x as i32 + dx) as usize)] as i32;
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

        // İnce arama (adım 1)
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
                        let cv = cur_f.luma_q[c_row + ((x as i32 + fdx) as usize)] as i32;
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

    /// 64x64 yerel karolar için mikro-hizalama (nefes/dönme/perspektif kaymalarını yok eder)
    fn estimate_tile_grid(
        ref_rgb: &[u8],
        cur_rgb: &[u8],
        width: usize,
        height: usize,
        global_dx: i32,
        global_dy: i32,
        tile_size: usize,
    ) -> (usize, usize, Vec<(i32, i32)>) {
        let cols = (width + tile_size - 1) / tile_size;
        let rows = (height + tile_size - 1) / tile_size;
        let mut shifts = vec![(global_dx, global_dy); cols * rows];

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
                    let mut best_sad = u64::MAX;

                    // Küresel kayma çevresinde ±6px ince arama (adım 2, sonra adım 1)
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
                                let mut sad = 0u64;
                                let mut samples = 0u64;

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
                                                let dg = (ref_rgb[ri + 1] as i32 - cur_rgb[ci + 1] as i32).abs();
                                                let dr = (ref_rgb[ri] as i32 - cur_rgb[ci] as i32).abs();
                                                sad += (dg * 2 + dr) as u64;
                                                samples += 1;
                                            }
                                            x += 4;
                                        }
                                    }
                                    y += 4;
                                }

                                if samples > 16 {
                                    let norm_sad = (sad * 256) / samples;
                                    if norm_sad < best_sad {
                                        best_sad = norm_sad;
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

    /// Tüm kareleri en keskin referansa hizalayıp birleştirir, derin siyah gökyüzü ve
    /// net gece detaylarıyla RGBA_8888 çıktısını yazar.
    pub fn finalize_to_rgba(&self, out_rgba: &mut [u8]) -> bool {
        let w = self.width;
        let h = self.height;
        let pixels = w * h;
        if self.frames.is_empty() || out_rgba.len() < pixels * 4 {
            return false;
        }

        // 1. En keskin + en stabil (nefes/titreme en az) referans kareyi seç
        let mut ref_idx = 0usize;
        let mut best_score = -1.0f32;
        for (i, f) in self.frames.iter().enumerate() {
            let score = f.sharpness * (0.45 + 0.55 * f.gyro_stability);
            if score > best_score {
                best_score = score;
                ref_idx = i;
            }
        }

        let ref_frame = &self.frames[ref_idx];
        let tile_size = 64usize;

        get_isp_pool().install(|| {
            // 2. Birikim tamponları (f32 yerine kompakt u32 — çok düşük RAM ve hızlı önbellek)
            let mut acc_r = vec![0u32; pixels];
            let mut acc_g = vec![0u32; pixels];
            let mut acc_b = vec![0u32; pixels];
            let mut acc_w = vec![0u32; pixels];

            // Referans kareye güçlü taban ağırlığı (256 = 1.0x, burada 2.0x = 512)
            acc_r
                .par_iter_mut()
                .zip(acc_g.par_iter_mut())
                .zip(acc_b.par_iter_mut())
                .zip(acc_w.par_iter_mut())
                .enumerate()
                .for_each(|(i, (((r, g), b), w_out))| {
                    let ri = i * 3;
                    *r = (ref_frame.rgb[ri] as u32) * 512;
                    *g = (ref_frame.rgb[ri + 1] as u32) * 512;
                    *b = (ref_frame.rgb[ri + 2] as u32) * 512;
                    *w_out = 512;
                });

            // 3. Diğer kareleri piramit + 64x64 karo hizalaması ve hayalet reddi ile birleştir
            for (idx, cur_frame) in self.frames.iter().enumerate() {
                if idx == ref_idx {
                    continue;
                }
                // Çok titrek veya belirgin bulanık kareleri tamamen ele
                if cur_frame.sharpness < ref_frame.sharpness * 0.62 && cur_frame.gyro_stability < 0.45 {
                    continue;
                }

                let (gdx, gdy) = Self::estimate_global_shift(ref_frame, cur_frame);
                let (t_cols, _t_rows, tile_shifts) = Self::estimate_tile_grid(
                    &ref_frame.rgb,
                    &cur_frame.rgb,
                    w,
                    h,
                    gdx,
                    gdy,
                    tile_size,
                );

                let frame_trust = ((0.55 + 0.45 * cur_frame.gyro_stability) * 256.0) as u32;

                acc_r
                    .par_chunks_mut(w)
                    .zip(acc_g.par_chunks_mut(w))
                    .zip(acc_b.par_chunks_mut(w))
                    .zip(acc_w.par_chunks_mut(w))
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

                            let rr = ref_frame.rgb[ri] as i32;
                            let rg = ref_frame.rgb[ri + 1] as i32;
                            let rb = ref_frame.rgb[ri + 2] as i32;

                            let cr = cur_frame.rgb[ci] as i32;
                            let cg = cur_frame.rgb[ci + 1] as i32;
                            let cb = cur_frame.rgb[ci + 2] as i32;

                            // Sağlam hayalet reddi (Robust Ghost Rejection):
                            // Gölgede küçük gürültü farkını tolere eder, parlak tel/kenar kaymasını anında reddeder!
                            let diff = (rr - cr).abs() + (rg - cg).abs() + (rb - cb).abs();
                            let luma = (rr + rg * 2 + rb) >> 2;
                            let max_tol = 28 + (luma >> 3); // Karanlıkta 28, aydınlıkta ~58

                            if diff < max_tol {
                                let ratio = (max_tol - diff) as u32;
                                let pix_w = (frame_trust * ratio) / (max_tol as u32).max(1);
                                r_row[x] += (cr as u32) * pix_w;
                                g_row[x] += (cg as u32) * pix_w;
                                b_row[x] += (cb as u32) * pix_w;
                                w_row[x] += pix_w;
                            }
                        }
                    });
            }

            // 4. Birleştirilmiş ham görüntü + Derin Siyah Gece Gökyüzü Ton Eğrisi
            //    (0..12 aralığındaki zifiri siyah gökyüzünü grileştirmeden temiz tutar, orta gölgeleri açar)
            let mut tone_lut = [0u8; 256];
            for i in 0..256 {
                let x = i as f32 / 255.0;
                let out = if x < 0.045 {
                    // Derin siyah gökyüzü ve gürültü tabanını temiz ve koyu tut (7034.heic referansı)
                    x * 0.78
                } else {
                    // Yumuşak orta-gölge kaldırma + parlak sokak ışıklarını koruyan omuz
                    let t = ((x - 0.045) / 0.955).clamp(0.0, 1.0);
                    let lifted = t.powf(0.84) + 0.09 * t * (1.0 - t) * (1.0 - t);
                    0.035 + lifted * 0.965
                };
                tone_lut[i] = (out.clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            }

            let mut merged_rgb = vec![0u8; pixels * 3];
            merged_rgb
                .par_chunks_mut(w * 3)
                .enumerate()
                .for_each(|(y, dst_row)| {
                    let row_off = y * w;
                    for x in 0..w {
                        let idx = row_off + x;
                        let denom = acc_w[idx].max(1);
                        let r = tone_lut[((acc_r[idx] / denom).min(255)) as usize];
                        let g = tone_lut[((acc_g[idx] / denom).min(255)) as usize];
                        let b = tone_lut[((acc_b[idx] / denom).min(255)) as usize];
                        dst_row[x * 3] = r;
                        dst_row[x * 3 + 1] = g;
                        dst_row[x * 3 + 2] = b;
                    }
                });

            // 5. Hızlı YCbCr Chroma Gürültü Temizliği + Kenar Korumalı Netleştirme (Unsharp Mask) -> RGBA_8888
            out_rgba
                .par_chunks_mut(w * 4)
                .enumerate()
                .for_each(|(y, out_row)| {
                    for x in 0..w {
                        let ci = (y * w + x) * 3;
                        let r0 = merged_rgb[ci] as f32;
                        let g0 = merged_rgb[ci + 1] as f32;
                        let b0 = merged_rgb[ci + 2] as f32;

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

                        // 5x5 seyreltilmiş chroma temizliği (gökyüzündeki mor/yeşil benekleri siler)
                        let mut wc_sum = 1.0f32;
                        let mut acc_cb = cb_c;
                        let mut acc_cr = cr_c;
                        for (oy, ox) in [(-2, -2), (-2, 0), (-2, 2), (0, -2), (0, 2), (2, -2), (2, 0), (2, 2), (-1, 0), (1, 0), (0, -1), (0, 1)] {
                            let ni = (((y as isize + oy) as usize) * w + ((x as isize + ox) as usize)) * 3;
                            let nr = merged_rgb[ni] as f32;
                            let ng = merged_rgb[ni + 1] as f32;
                            let nb = merged_rgb[ni + 2] as f32;
                            let ny = 0.2126 * nr + 0.7152 * ng + 0.0722 * nb;
                            let dy = (ny - y_c) * 0.04;
                            let wc = fast_exp_neg(dy * dy);
                            acc_cb += (nb - ny) * 0.5389 * wc;
                            acc_cr += (nr - ny) * 0.6350 * wc;
                            wc_sum += wc;
                        }
                        let clean_cb = acc_cb / wc_sum;
                        let clean_cr = acc_cr / wc_sum;

                        // Kenar korumalı netlik (tel örgü, tabela ve ağaç dallarını cam gibi keskinleştirir)
                        let l_at = |yy: usize, xx: usize| -> f32 {
                            let k = (yy * w + xx) * 3;
                            0.2126 * merged_rgb[k] as f32
                                + 0.7152 * merged_rgb[k + 1] as f32
                                + 0.0722 * merged_rgb[k + 2] as f32
                        };
                        let blur_y = 0.25 * (l_at(y - 1, x) + l_at(y + 1, x) + l_at(y, x - 1) + l_at(y, x + 1));
                        let detail = y_c - blur_y;
                        let sharp_y = if detail.abs() > 3.5 && y_c > 12.0 {
                            (y_c + (detail * 0.55).clamp(-26.0, 26.0)).clamp(0.0, 255.0)
                        } else {
                            y_c
                        };

                        // Hafif canlılık (turuncu bariyer/tabela gibi gece renklerini koru)
                        let sat = if sharp_y > 22.0 { 1.07 } else { 0.92 };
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
