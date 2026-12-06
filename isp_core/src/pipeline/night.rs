use super::perf::{fast_exp_neg, get_isp_pool, lin_to_srgb_u8, linear_to_srgb_lut, srgb_to_linear_lut};
use rayon::prelude::*;

pub struct NightFrame {
    pub rgb: Vec<u8>,
    pub luma_q: Vec<u8>, // Pozlama normalize edilmiş 1/4 ölçekli parlaklık haritası
    pub q_w: usize,
    pub q_h: usize,
    pub sharpness: f32,
    pub gyro_stability: f32,
    pub ev_offset: f32, // Örneğin -1.6 EV, -0.2 EV, +1.2 EV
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

    /// RGBA_8888 kareyi kompakt RGB888 olarak kaydeder; hizalama için EV-normalize 1/4 parlaklık
    /// haritası ve Laplacian keskinlik skoru üretir.
    pub fn add_rgba_frame(&mut self, rgba: &[u8], gyro_stability: f32, ev_offset: f32) -> bool {
        let pixels = self.width * self.height;
        if rgba.len() < pixels * 4 || self.width < 32 || self.height < 32 {
            return false;
        }

        let q_w = (self.width / 4).max(16);
        let q_h = (self.height / 4).max(16);
        let s2l = srgb_to_linear_lut();
        let l2s = linear_to_srgb_lut();
        // Farklı EV'deki karelerin hizalama haritasını ortak 0 EV parlaklığına getir
        let ev_norm = 2.0f32.powf(-ev_offset.clamp(-2.5, 2.5));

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
                        let lr = s2l[rgb[i] as usize];
                        let lg = s2l[rgb[i + 1] as usize];
                        let lb = s2l[rgb[i + 2] as usize];
                        let ly = (0.2126 * lr + 0.7152 * lg + 0.0722 * lb) * ev_norm;
                        row[qx] = lin_to_srgb_u8(ly.min(1.0), l2s);
                    }
                });

            // Laplacian kenar keskinliği (orta %60 alanda)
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

    fn estimate_global_shift(ref_f: &NightFrame, cur_f: &NightFrame) -> (i32, i32) {
        let qw = ref_f.q_w;
        let qh = ref_f.q_h;
        let max_q_shift = 12i32; // ±48px tam çözünürlük hareket telafisi
        let margin = (max_q_shift as usize) + 4;
        if qw <= margin * 2 + 4 || qh <= margin * 2 + 4 {
            return (0, 0);
        }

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

    fn estimate_tile_grid(
        ref_f: &NightFrame,
        cur_f: &NightFrame,
        width: usize,
        height: usize,
        global_dx: i32,
        global_dy: i32,
        tile_size: usize,
    ) -> (usize, usize, Vec<(i32, i32)>) {
        let cols = (width + tile_size - 1) / tile_size;
        let rows = (height + tile_size - 1) / tile_size;
        let mut shifts = vec![(global_dx, global_dy); cols * rows];

        let s2l = srgb_to_linear_lut();
        let ref_scale = 2.0f32.powf(-ref_f.ev_offset.clamp(-2.5, 2.5));
        let cur_scale = 2.0f32.powf(-cur_f.ev_offset.clamp(-2.5, 2.5));
        let ratio = (cur_scale / ref_scale).clamp(0.15, 6.5);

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
                                                let cg = (s2l[cur_f.rgb[ci + 1] as usize] * ratio).min(1.0);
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

    /// Lineer HDR füzyon + yerel dinamik aralık ton eşleme + parlama koruması:
    /// mode: 0 = Gece HDR+, 1 = Gündüz/Ters Işık HDR, 2 = Telefoto Super-Clarity
    pub fn finalize_to_rgba(&self, out_rgba: &mut [u8], mode: i32) -> bool {
        let w = self.width;
        let h = self.height;
        let pixels = w * h;
        if self.frames.is_empty() || out_rgba.len() < pixels * 4 {
            return false;
        }

        let s2l = srgb_to_linear_lut();
        let l2s = linear_to_srgb_lut();

        // 1. Referans kare seçimi: 0 EV'ye en yakın, en keskin ve en stabil kareyi seç
        let mut ref_idx = 0usize;
        let mut best_score = -1.0f32;
        for (i, f) in self.frames.iter().enumerate() {
            let ev_pref = 1.0 / (1.0 + f.ev_offset.abs() * 0.75);
            let score = f.sharpness * (0.45 + 0.55 * f.gyro_stability) * ev_pref;
            if score > best_score {
                best_score = score;
                ref_idx = i;
            }
        }

        let ref_frame = &self.frames[ref_idx];
        let tile_size = 64usize;

        get_isp_pool().install(|| {
            // 2. Lineer HDR birikim tamponları (f32 — dinamik aralıkta 0.0..6.0 arası sıfır kırpılma)
            let mut hdr_r = vec![0.0f32; pixels];
            let mut hdr_g = vec![0.0f32; pixels];
            let mut hdr_b = vec![0.0f32; pixels];
            let mut hdr_w = vec![0.0f32; pixels];

            // İyi pozlama ağırlık fonksiyonu: ne tam siyah (0.0) ne patlamış beyaz (1.0)
            // Özellikle parlak alanlarda (>0.82) patlayan karenin ağırlığını hızla sıfırlar!
            let exposure_trust = |r_u8: u8, g_u8: u8, b_u8: u8, ev_off: f32| -> f32 {
                let max_c = r_u8.max(g_u8).max(b_u8) as f32 / 255.0;
                let min_c = r_u8.min(g_u8).min(b_u8) as f32 / 255.0;

                // Patlama koruması: bir kanal 0.92'yi geçiyorsa o kare parlak alanda güvenilmezdir!
                let hi_trust = if max_c > 0.96 {
                    0.02
                } else if max_c > 0.80 {
                    let t = (0.96 - max_c) / 0.16;
                    0.02 + 0.98 * t * t
                } else {
                    1.0
                };

                // Gölge gürültü koruması: çok karanlık kareler (-1.6 EV) gölgede daha az ağırlık alır
                let lo_trust = if ev_off < -0.5 && min_c < 0.08 {
                    0.20 + 0.80 * (min_c / 0.08)
                } else {
                    1.0
                };

                hi_trust * lo_trust
            };

            let ref_ev_mult = 2.0f32.powf(-ref_frame.ev_offset.clamp(-2.5, 2.5));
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
                    let trust = exposure_trust(ru, gu, bu, ref_frame.ev_offset) * 1.65;
                    *r_o = s2l[ru as usize] * ref_ev_mult * trust;
                    *g_o = s2l[gu as usize] * ref_ev_mult * trust;
                    *b_o = s2l[bu as usize] * ref_ev_mult * trust;
                    *w_o = trust;
                });

            // 3. Diğer kareleri hizalayıp lineer HDR uzayında birleştir
            for (idx, cur_frame) in self.frames.iter().enumerate() {
                if idx == ref_idx {
                    continue;
                }
                if cur_frame.sharpness < ref_frame.sharpness * 0.55 && cur_frame.gyro_stability < 0.40 {
                    continue;
                }

                let (gdx, gdy) = Self::estimate_global_shift(ref_frame, cur_frame);
                let (t_cols, _t_rows, tile_shifts) = Self::estimate_tile_grid(
                    ref_frame,
                    cur_frame,
                    w,
                    h,
                    gdx,
                    gdy,
                    tile_size,
                );

                let cur_ev_mult = 2.0f32.powf(-cur_frame.ev_offset.clamp(-2.5, 2.5));
                let stab_w = 0.55 + 0.45 * cur_frame.gyro_stability;
                let is_underexposed = cur_frame.ev_offset < -0.5;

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

                            let ref_lr = s2l[rru as usize] * ref_ev_mult;
                            let ref_lg = s2l[rgu as usize] * ref_ev_mult;
                            let ref_lb = s2l[rbu as usize] * ref_ev_mult;

                            let cur_lr = s2l[cru as usize] * cur_ev_mult;
                            let cur_lg = s2l[cgu as usize] * cur_ev_mult;
                            let cur_lb = s2l[cbu as usize] * cur_ev_mult;

                            let ref_max_u8 = rru.max(rgu).max(rbu);
                            let cur_max_u8 = cru.max(cgu).max(cbu);

                            // Referans karede patlama varsa (-1.6 EV'den gelen temiz parlak pikseli koşulsuz kurtar!)
                            let pix_trust = if is_underexposed && ref_max_u8 > 218 && cur_max_u8 < 248 {
                                let boost = ((ref_max_u8 as f32 - 210.0) / 45.0).clamp(0.2, 1.0);
                                stab_w * (2.5 + 8.0 * boost)
                            } else {
                                // Normal bölgede sağlam hayalet reddi (Ghost Rejection)
                                let ref_y = (0.2126 * ref_lr + 0.7152 * ref_lg + 0.0722 * ref_lb).min(1.0);
                                let cur_y = (0.2126 * cur_lr + 0.7152 * cur_lg + 0.0722 * cur_lb).min(1.0);
                                let diff = (ref_lr.min(1.0) - cur_lr.min(1.0)).abs()
                                    + (ref_lg.min(1.0) - cur_lg.min(1.0)).abs()
                                    + (ref_lb.min(1.0) - cur_lb.min(1.0)).abs();
                                let tol = 0.085 + 0.24 * ref_y.max(cur_y);
                                if diff < tol {
                                    let ratio = (tol - diff) / tol;
                                    stab_w * exposure_trust(cru, cgu, cbu, cur_frame.ev_offset) * ratio
                                } else {
                                    0.0
                                }
                            };

                            if pix_trust > 0.001 {
                                r_row[x] += cur_lr * pix_trust;
                                g_row[x] += cur_lg * pix_trust;
                                b_row[x] += cur_lb * pix_trust;
                                w_row[x] += pix_trust;
                            }
                        }
                    });
            }

            // 4. Normalize HDR parlaklığı + 1/8 ölçekli Yerel Aydınlatma Haritası (Local Tone Mapping)
            //    Bu sayede karanlık köşeler açılırken sarı bariyerler/lambalar ASLA parlayıp patlamaz!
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

            // 1/8 ölçekli log-parlaklık haritası (yerel dinamik aralık sıkıştırması için)
            let bw = (w / 8).max(16);
            let bh = (h / 8).max(16);
            let mut base_luma = vec![0.0f32; bw * bh];
            base_luma
                .par_chunks_mut(bw)
                .enumerate()
                .for_each(|(by, brow)| {
                    let sy = (by * 8).min(h - 1);
                    let row_off = sy * w * 3;
                    for bx in 0..bw {
                        let sx = (bx * 8).min(w - 1);
                        let ci = row_off + sx * 3;
                        let yv = 0.2126 * lin_rgb[ci] + 0.7152 * lin_rgb[ci + 1] + 0.0722 * lin_rgb[ci + 2];
                        brow[bx] = yv;
                    }
                });

            // 3 geçişli ayrılabilir kutu bulanıklığı ile pürüzsüz yerel aydınlatma haritası (halo önler)
            let mut tmp_base = vec![0.0f32; bw * bh];
            for _ in 0..2 {
                // Yatay
                tmp_base.par_chunks_mut(bw).enumerate().for_each(|(by, dst)| {
                    let src_row = &base_luma[by * bw..(by + 1) * bw];
                    for bx in 0..bw {
                        let mut sum = 0.0f32;
                        let mut cnt = 0.0f32;
                        for k in -4isize..=4 {
                            let nx = (bx as isize + k).clamp(0, (bw - 1) as isize) as usize;
                            sum += src_row[nx];
                            cnt += 1.0;
                        }
                        dst[bx] = sum / cnt;
                    }
                });
                // Dikey
                base_luma.par_chunks_mut(bw).enumerate().for_each(|(by, dst)| {
                    for bx in 0..bw {
                        let mut sum = 0.0f32;
                        let mut cnt = 0.0f32;
                        for k in -4isize..=4 {
                            let ny = (by as isize + k).clamp(0, (bh - 1) as isize) as usize;
                            sum += tmp_base[ny * bw + bx];
                            cnt += 1.0;
                        }
                        dst[bx] = sum / cnt;
                    }
                });
            }

            // 5. Dinamik Aralık Ton Eşleme (Highlight-Safe Filmic Roll-Off) -> sRGB ara tampon
            //    Parlak alanları (sarı bariyer, tabela, lamba) doğal tonunda korur, gölgeleri temiz açar!
            let (shadow_lift_amt, highlight_shoulder, sky_floor, clarity_gain) = match mode {
                0 => (0.28f32, 0.85f32, 0.012f32, 0.34f32), // Gece HDR+: sıfır parlama, derin siyah gökyüzü
                1 => (0.34f32, 1.05f32, 0.004f32, 0.28f32), // Gündüz HDR: geniş dinamik aralık
                _ => (0.14f32, 0.65f32, 0.005f32, 0.32f32), // Telefoto Super-Clarity: doğal & cam gibi
            };

            let mut mapped_rgb = vec![0u8; pixels * 3];
            let bx_scale = (bw - 1) as f32 / (w - 1).max(1) as f32;
            let by_scale = (bh - 1) as f32 / (h - 1).max(1) as f32;

            mapped_rgb
                .par_chunks_mut(w * 3)
                .enumerate()
                .for_each(|(y, dst_row)| {
                    let fy = y as f32 * by_scale;
                    let y0 = (fy.floor() as usize).min(bh - 1);
                    let y1 = (y0 + 1).min(bh - 1);
                    let ty = fy - y0 as f32;
                    let src_off = y * w * 3;

                    for x in 0..w {
                        let fx = x as f32 * bx_scale;
                        let x0 = (fx.floor() as usize).min(bw - 1);
                        let x1 = (x0 + 1).min(bw - 1);
                        let tx = fx - x0 as f32;

                        let local_y = base_luma[y0 * bw + x0] * (1.0 - tx) * (1.0 - ty)
                            + base_luma[y0 * bw + x1] * tx * (1.0 - ty)
                            + base_luma[y1 * bw + x0] * (1.0 - tx) * ty
                            + base_luma[y1 * bw + x1] * tx * ty;

                        let ci = src_off + x * 3;
                        let r = lin_rgb[ci];
                        let g = lin_rgb[ci + 1];
                        let b = lin_rgb[ci + 2];
                        let y_val = 0.2126 * r + 0.7152 * g + 0.0722 * b;

                        // Yerel dinamik aralık kazancı:
                        // - Zifiri siyah gökyüzünü (y < sky_floor) açma (gürültüsüz derin siyah kalsın)
                        // - Karanlık ağaç/duvar gölgelerini yumuşakça aç
                        // - Parlak bariyer/lamba bölgesini (local_y > 0.35) yumuşakça baskıla (sıfır parlama!)
                        let local_gain = if y_val < sky_floor {
                            0.88
                        } else if local_y < 0.22 {
                            let s_factor = ((0.22 - local_y) / 0.22).clamp(0.0, 1.0);
                            let smooth_gate = ((y_val - sky_floor) / (sky_floor * 3.0 + 0.01)).clamp(0.0, 1.0);
                            1.0 + shadow_lift_amt * s_factor * smooth_gate
                        } else if local_y > 0.42 {
                            let h_factor = ((local_y - 0.42) / 1.4).clamp(0.0, 0.32);
                            1.0 - h_factor
                        } else {
                            1.0
                        };

                        let r_adj = r * local_gain;
                        let g_adj = g * local_gain;
                        let b_adj = b * local_gain;
                        let y_adj = y_val * local_gain;

                        // Renk koruyucu parlaklık omuz sıkıştırması (Reinhard-Extended Luminance Roll-off):
                        // Kanal bazlı kırpılma yerine parlaklık bazlı sıkıştırma -> sarı bariyerler beyaza dönmez, doğal sarı kalır!
                        let mapped_y = (y_adj * (1.0 + y_adj * 0.14)) / (1.0 + y_adj * highlight_shoulder);
                        let lum_scale = if y_adj > 1e-5 { mapped_y / y_adj } else { 1.0 };

                        let mut mr = r_adj * lum_scale;
                        let mut mg = g_adj * lum_scale;
                        let mut mb = b_adj * lum_scale;

                        // Çok parlak ışık kaynaklarında (>0.82) sadece hafif doğal doygunluk yumuşatması
                        let max_c = mr.max(mg).max(mb);
                        if max_c > 0.85 {
                            let blend = ((max_c - 0.85) / 0.55).clamp(0.0, 0.35);
                            let ym = 0.2126 * mr + 0.7152 * mg + 0.0722 * mb;
                            mr = mr * (1.0 - blend) + ym * blend;
                            mg = mg * (1.0 - blend) + ym * blend;
                            mb = mb * (1.0 - blend) + ym * blend;
                        }

                        dst_row[x * 3] = lin_to_srgb_u8(mr, l2s);
                        dst_row[x * 3 + 1] = lin_to_srgb_u8(mg, l2s);
                        dst_row[x * 3 + 2] = lin_to_srgb_u8(mb, l2s);
                    }
                });

            // 6. Kenar Korumalı Chroma Temizliği + Doğal Mikro-Netlik (Halo'suz) -> RGBA_8888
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

                        // 5x5 seyreltilmiş chroma gürültü temizliği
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

                        // İnce kenar korumalı netlik (gürültüyü abartmadan cam gibi keskinlik)
                        let l_at = |yy: usize, xx: usize| -> f32 {
                            let k = (yy * w + xx) * 3;
                            0.2126 * mapped_rgb[k] as f32
                                + 0.7152 * mapped_rgb[k + 1] as f32
                                + 0.0722 * mapped_rgb[k + 2] as f32
                        };
                        let blur_y = 0.25 * (l_at(y - 1, x) + l_at(y + 1, x) + l_at(y, x - 1) + l_at(y, x + 1));
                        let detail = y_c - blur_y;

                        // Telefoto/yüzlerde düşük genlikli kumlanmayı yumuşat, gerçek kenarları keskinleştir
                        let sharp_y = if detail.abs() > 3.8 && y_c > 14.0 {
                            (y_c + (detail * clarity_gain).clamp(-18.0, 18.0)).clamp(0.0, 255.0)
                        } else if mode == 2 && detail.abs() < 2.2 {
                            // Telefotoda ince düz kumlanmayı hafifçe temizle
                            y_c * 0.80 + blur_y * 0.20
                        } else {
                            y_c
                        };

                        // Doğal renk doygunluğu (aşırı patlama/yapaylık yok)
                        let sat = if sharp_y < 20.0 { 0.90 } else { 1.01 };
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
