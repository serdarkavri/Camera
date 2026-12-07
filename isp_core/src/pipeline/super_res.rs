use super::perf::get_isp_pool;
use rayon::prelude::*;

pub struct SrFrame {
    pub rgb: Vec<u8>,
    pub luma_q: Vec<u8>,
    pub q_w: usize,
    pub q_h: usize,
    pub sharpness: f32,
}

pub struct SuperResSession {
    pub width: usize,
    pub height: usize,
    pub frames: Vec<SrFrame>,
}

impl SuperResSession {
    pub fn new(width: usize, height: usize) -> Self {
        Self {
            width,
            height,
            frames: Vec::with_capacity(4),
        }
    }

    pub fn add_rgba_frame(&mut self, rgba: &[u8]) -> bool {
        let pixels = self.width * self.height;
        if self.width < 32 || self.height < 32 || rgba.len() < pixels * 4 {
            return false;
        }

        let q_w = (self.width / 4).max(16);
        let q_h = (self.height / 4).max(16);

        let (rgb, luma_q, sharpness) = get_isp_pool().install(|| {
            let mut rgb = vec![0u8; pixels * 3];
            rgb.par_chunks_mut(self.width * 3)
                .enumerate()
                .for_each(|(y, dst)| {
                    let s_off = y * self.width * 4;
                    let src = &rgba[s_off..s_off + self.width * 4];
                    for x in 0..self.width {
                        dst[x * 3] = src[x * 4];
                        dst[x * 3 + 1] = src[x * 4 + 1];
                        dst[x * 3 + 2] = src[x * 4 + 2];
                    }
                });

            let mut luma_q = vec![0u8; q_w * q_h];
            luma_q.par_chunks_mut(q_w).enumerate().for_each(|(qy, row)| {
                let sy = (qy * 4).min(self.height - 1);
                let off = sy * self.width * 3;
                for qx in 0..q_w {
                    let sx = (qx * 4).min(self.width - 1);
                    let i = off + sx * 3;
                    row[qx] = ((rgb[i] as u32 * 54 + rgb[i + 1] as u32 * 183 + rgb[i + 2] as u32 * 19) >> 8) as u8;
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
                            let i = y * q_w + x;
                            let lap = (4 * luma_q[i] as i32
                                - luma_q[i - 1] as i32
                                - luma_q[i + 1] as i32
                                - luma_q[i - q_w] as i32
                                - luma_q[i + q_w] as i32)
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

        self.frames.push(SrFrame {
            rgb,
            luma_q,
            q_w,
            q_h,
            sharpness,
        });
        true
    }

    /// Alt-piksel (0.25px hassasiyetli) küresel kayma tahmini (el titremesi paralaksını yakalar!)
    fn estimate_subpixel_shift(ref_f: &SrFrame, cur_f: &SrFrame, width: usize, height: usize) -> (f32, f32) {
        let qw = ref_f.q_w;
        let qh = ref_f.q_h;
        let max_q = 10i32;
        let margin = (max_q as usize) + 4;
        if qw <= margin * 2 + 4 || qh <= margin * 2 + 4 {
            return (0.0, 0.0);
        }

        let mut best_dx = 0i32;
        let mut best_dy = 0i32;
        let mut best_sad = u64::MAX;

        for dy in (-max_q..=max_q).step_by(2) {
            for dx in (-max_q..=max_q).step_by(2) {
                let mut sad = 0u64;
                let mut y = margin;
                while y < qh - margin {
                    let r_row = y * qw;
                    let c_row = ((y as i32 + dy) as usize) * qw;
                    let mut x = margin;
                    while x < qw - margin {
                        sad += (ref_f.luma_q[r_row + x] as i32 - cur_f.luma_q[c_row + ((x as i32 + dx) as usize)] as i32).abs() as u64;
                        x += 3;
                    }
                    y += 3;
                }
                if sad < best_sad {
                    best_sad = sad;
                    best_dx = dx;
                    best_dy = dy;
                }
            }
        }

        let cx0 = best_dx * 4;
        let cy0 = best_dy * 4;

        // Tam çözünürlükte orta bölgede (±5px -> ±0.5px parabolik) ince alt-piksel arama
        let y_start = height / 4;
        let y_end = (height * 3) / 4;
        let x_start = width / 4;
        let x_end = (width * 3) / 4;

        let eval_sad = |dx: i32, dy: i32| -> u64 {
            let mut sad = 0u64;
            let mut y = y_start;
            while y < y_end {
                let cy = y as i32 + dy;
                if cy >= 0 && (cy as usize) < height {
                    let r_off = y * width * 3;
                    let c_off = (cy as usize) * width * 3;
                    let mut x = x_start;
                    while x < x_end {
                        let cx = x as i32 + dx;
                        if cx >= 0 && (cx as usize) < width {
                            let rg = ref_f.rgb[r_off + x * 3 + 1] as i32;
                            let cg = cur_f.rgb[c_off + (cx as usize) * 3 + 1] as i32;
                            sad += (rg - cg).abs() as u64;
                        }
                        x += 10;
                    }
                }
                y += 10;
            }
            sad
        };

        let mut fx = cx0;
        let mut fy = cy0;
        let mut fbest = u64::MAX;
        for dy in (cy0 - 5)..=(cy0 + 5) {
            for dx in (cx0 - 5)..=(cx0 + 5) {
                let s = eval_sad(dx, dy);
                if s < fbest {
                    fbest = s;
                    fx = dx;
                    fy = dy;
                }
            }
        }

        // Parabolik alt-piksel interpolasyon (el hareketinden gerçek 0.25-0.5 piksel detayı yakalar!)
        let sx_l = eval_sad(fx - 1, fy) as f32;
        let sx_c = fbest as f32;
        let sx_r = eval_sad(fx + 1, fy) as f32;
        let sub_x = {
            let denom = 2.0 * (sx_l - 2.0 * sx_c + sx_r);
            if denom.abs() > 1e-3 {
                ((sx_l - sx_r) / denom).clamp(-0.5, 0.5)
            } else {
                0.0
            }
        };

        let sy_u = eval_sad(fx, fy - 1) as f32;
        let sy_d = eval_sad(fx, fy + 1) as f32;
        let sub_y = {
            let denom = 2.0 * (sy_u - 2.0 * sx_c + sy_d);
            if denom.abs() > 1e-3 {
                ((sy_u - sy_d) / denom).clamp(-0.5, 0.5)
            } else {
                0.0
            }
        };

        (fx as f32 + sub_x, fy as f32 + sub_y)
    }

    #[inline(always)]
    fn sample_bilinear(rgb: &[u8], w: usize, h: usize, fx: f32, fy: f32) -> [f32; 3] {
        let cx = fx.clamp(0.0, (w - 1) as f32);
        let cy = fy.clamp(0.0, (h - 1) as f32);
        let x0 = (cx.floor() as usize).min(w - 1);
        let y0 = (cy.floor() as usize).min(h - 1);
        let x1 = (x0 + 1).min(w - 1);
        let y1 = (y0 + 1).min(h - 1);
        let tx = cx - x0 as f32;
        let ty = cy - y0 as f32;

        let w00 = (1.0 - tx) * (1.0 - ty);
        let w10 = tx * (1.0 - ty);
        let w01 = (1.0 - tx) * ty;
        let w11 = tx * ty;

        let i00 = (y0 * w + x0) * 3;
        let i10 = (y0 * w + x1) * 3;
        let i01 = (y1 * w + x0) * 3;
        let i11 = (y1 * w + x1) * 3;

        [
            rgb[i00] as f32 * w00 + rgb[i10] as f32 * w10 + rgb[i01] as f32 * w01 + rgb[i11] as f32 * w11,
            rgb[i00 + 1] as f32 * w00 + rgb[i10 + 1] as f32 * w10 + rgb[i01 + 1] as f32 * w01 + rgb[i11 + 1] as f32 * w11,
            rgb[i00 + 2] as f32 * w00 + rgb[i10 + 2] as f32 * w10 + rgb[i01 + 2] as f32 * w01 + rgb[i11 + 2] as f32 * w11,
        ]
    }

    /// 4 kareyi alt-piksel hassasiyetle doğrudan 2× çözünürlüklü (ör. 8000×6000 = 48MP) RGBA tamponuna
    /// sıfır ekstra birikim RAM'iyle birleştirir ve kenar korumalı süper-detay netleştirmesi uygular.
    pub fn finalize_2x_to_rgba(&self, out_rgba: &mut [u8]) -> bool {
        let w = self.width;
        let h = self.height;
        let out_w = w * 2;
        let out_h = h * 2;
        if self.frames.is_empty() || out_rgba.len() < out_w * out_h * 4 {
            return false;
        }

        // En keskin referans kareyi seç
        let mut ref_idx = 0usize;
        let mut best_sharp = -1.0f32;
        for (i, f) in self.frames.iter().enumerate() {
            if f.sharpness > best_sharp {
                best_sharp = f.sharpness;
                ref_idx = i;
            }
        }
        let ref_f = &self.frames[ref_idx];

        let mut shifts = vec![(0.0f32, 0.0f32); self.frames.len()];
        for (i, f) in self.frames.iter().enumerate() {
            if i != ref_idx {
                shifts[i] = Self::estimate_subpixel_shift(ref_f, f, w, h);
            }
        }

        get_isp_pool().install(|| {
            // Adım 1: Doğrudan 2x çıktıda alt-piksel çoklu-kare füzyon + Cauchy hayalet reddi
            out_rgba
                .par_chunks_mut(out_w * 4)
                .enumerate()
                .for_each(|(oy, dst_row)| {
                    let sy_base = oy as f32 * 0.5;
                    for ox in 0..out_w {
                        let sx_base = ox as f32 * 0.5;
                        let ref_rgb = Self::sample_bilinear(&ref_f.rgb, w, h, sx_base, sy_base);

                        let mut ar = ref_rgb[0] * 1.45;
                        let mut ag = ref_rgb[1] * 1.45;
                        let mut ab = ref_rgb[2] * 1.45;
                        let mut wsum = 1.45f32;

                        for (idx, cur_f) in self.frames.iter().enumerate() {
                            if idx == ref_idx {
                                continue;
                            }
                            let (dx, dy) = shifts[idx];
                            let cx = sx_base + dx;
                            let cy = sy_base + dy;
                            if cx < 0.0 || cy < 0.0 || cx > (w - 1) as f32 || cy > (h - 1) as f32 {
                                continue;
                            }

                            let c_rgb = Self::sample_bilinear(&cur_f.rgb, w, h, cx, cy);
                            let diff = (c_rgb[0] - ref_rgb[0]).abs()
                                + (c_rgb[1] - ref_rgb[1]).abs() * 1.4
                                + (c_rgb[2] - ref_rgb[2]).abs();

                            // Alt-piksel yakınlık bonusu: tam sensör pikseline yakın düşen karelere daha yüksek ağırlık!
                            let frac_x = (cx - cx.round()).abs();
                            let frac_y = (cy - cy.round()).abs();
                            let sharp_bonus = 1.35 - 0.70 * (frac_x + frac_y);

                            let u = diff / 34.0;
                            let u2 = u * u;
                            let motion_w = 1.0 / (1.0 + u2 * u2);
                            let pw = motion_w * sharp_bonus.max(0.55);

                            if pw > 0.02 {
                                ar += c_rgb[0] * pw;
                                ag += c_rgb[1] * pw;
                                ab += c_rgb[2] * pw;
                                wsum += pw;
                            }
                        }

                        let inv = 1.0 / wsum;
                        dst_row[ox * 4] = (ar * inv).clamp(0.0, 255.0) as u8;
                        dst_row[ox * 4 + 1] = (ag * inv).clamp(0.0, 255.0) as u8;
                        dst_row[ox * 4 + 2] = (ab * inv).clamp(0.0, 255.0) as u8;
                        dst_row[ox * 4 + 3] = 255;
                    }
                });

            // Adım 2: 2x yüksek çözünürlükte 1-byte y_plane üzerinden hafif mikro-netlik (48MB RAM)
            let mut y_plane = vec![0u8; out_w * out_h];
            y_plane
                .par_chunks_mut(out_w)
                .enumerate()
                .for_each(|(y, y_row)| {
                    let row = &out_rgba[y * out_w * 4..(y + 1) * out_w * 4];
                    for x in 0..out_w {
                        y_row[x] = ((row[x * 4] as u32 * 54
                            + row[x * 4 + 1] as u32 * 183
                            + row[x * 4 + 2] as u32 * 19)
                            >> 8) as u8;
                    }
                });

            out_rgba
                .par_chunks_mut(out_w * 4)
                .enumerate()
                .for_each(|(y, row)| {
                    if y < 2 || y >= out_h - 2 {
                        return;
                    }
                    let r_u = (y - 2) * out_w;
                    let r_c = y * out_w;
                    let r_d = (y + 2) * out_w;
                    for x in 2..(out_w - 2) {
                        let yc = y_plane[r_c + x] as f32;
                        let avg = 0.25
                            * (y_plane[r_u + x] as f32
                                + y_plane[r_d + x] as f32
                                + y_plane[r_c + x - 2] as f32
                                + y_plane[r_c + x + 2] as f32);
                        let detail = yc - avg;
                        if detail.abs() > 3.2 && detail.abs() < 32.0 && yc > 16.0 && yc < 242.0 {
                            let boost = (detail * 0.34).clamp(-14.0, 14.0);
                            row[x * 4] = (row[x * 4] as f32 + boost).clamp(0.0, 255.0) as u8;
                            row[x * 4 + 1] = (row[x * 4 + 1] as f32 + boost).clamp(0.0, 255.0) as u8;
                            row[x * 4 + 2] = (row[x * 4 + 2] as f32 + boost).clamp(0.0, 255.0) as u8;
                        }
                    }
                });
        });

        true
    }

    /// FAZ 13: Sıfır-OOM Doğrudan 2× NV21 (Y + VU) Süper Çözünürlük Füzyonu:
    /// - 8000×6000 çıktı için 192MB RGBA + 192MB Bitmap yerine yalnızca 72MB NV21 üretir (%81 daha az RAM!).
    /// - Derin siyah tabanı + yumuşak parlama omuzu ile yüksek kontrastlı, temiz 48MP çıktı verir.
    /// - Y-kanalı 2× mikro-netleştirmesi için 48MB kopya yerine yalnızca 5 satırlık (~40 KB) tampon kullanır.
    pub fn finalize_2x_to_nv21(&self, out_nv21: &mut [u8]) -> bool {
        let w = self.width;
        let h = self.height;
        let out_w = w * 2;
        let out_h = h * 2;
        let y_len = out_w * out_h;
        let uv_len = (out_w * out_h) / 2;
        if self.frames.is_empty() || out_nv21.len() < y_len + uv_len {
            return false;
        }

        // En keskin referans kareyi seç
        let mut ref_idx = 0usize;
        let mut best_sharp = -1.0f32;
        for (i, f) in self.frames.iter().enumerate() {
            if f.sharpness > best_sharp {
                best_sharp = f.sharpness;
                ref_idx = i;
            }
        }
        let ref_f = &self.frames[ref_idx];

        let mut shifts = vec![(0.0f32, 0.0f32); self.frames.len()];
        for (i, f) in self.frames.iter().enumerate() {
            if i != ref_idx {
                shifts[i] = Self::estimate_subpixel_shift(ref_f, f, w, h);
            }
        }

        #[inline(always)]
        fn tone_refine_srgb(r: f32, g: f32, b: f32) -> (f32, f32, f32) {
            // Hafif derin siyah tabanı + parlama omuzu (sütlü gri siyah ve patlamayı engeller)
            let y = 0.299 * r + 0.587 * g + 0.114 * b;
            let mut gain = 1.0f32;
            if y < 38.0 {
                let t = (38.0 - y) / 38.0;
                gain = 1.0 - 0.14 * t * t;
            } else if y > 218.0 {
                let excess = y - 218.0;
                let y_new = 218.0 + (36.0 * excess) / (36.0 + excess * 0.65);
                gain = y_new / y.max(1.0);
            }
            (
                (r * gain).clamp(0.0, 255.0),
                (g * gain).clamp(0.0, 255.0),
                (b * gain).clamp(0.0, 255.0),
            )
        }

        let fuse_pixel = |ox: usize, oy: usize| -> (f32, f32, f32) {
            let sx_base = ox as f32 * 0.5;
            let sy_base = oy as f32 * 0.5;
            let ref_rgb = Self::sample_bilinear(&ref_f.rgb, w, h, sx_base, sy_base);

            let mut ar = ref_rgb[0] * 1.45;
            let mut ag = ref_rgb[1] * 1.45;
            let mut ab = ref_rgb[2] * 1.45;
            let mut wsum = 1.45f32;

            for (idx, cur_f) in self.frames.iter().enumerate() {
                if idx == ref_idx {
                    continue;
                }
                let (dx, dy) = shifts[idx];
                let cx = sx_base + dx;
                let cy = sy_base + dy;
                if cx < 0.0 || cy < 0.0 || cx > (w - 1) as f32 || cy > (h - 1) as f32 {
                    continue;
                }

                let c_rgb = Self::sample_bilinear(&cur_f.rgb, w, h, cx, cy);
                let diff = (c_rgb[0] - ref_rgb[0]).abs()
                    + (c_rgb[1] - ref_rgb[1]).abs() * 1.4
                    + (c_rgb[2] - ref_rgb[2]).abs();

                let frac_x = (cx - cx.round()).abs();
                let frac_y = (cy - cy.round()).abs();
                let sharp_bonus = 1.35 - 0.70 * (frac_x + frac_y);

                let u = diff / 34.0;
                let u2 = u * u;
                let motion_w = 1.0 / (1.0 + u2 * u2);
                let pw = motion_w * sharp_bonus.max(0.55);

                if pw > 0.02 {
                    ar += c_rgb[0] * pw;
                    ag += c_rgb[1] * pw;
                    ab += c_rgb[2] * pw;
                    wsum += pw;
                }
            }

            let inv = 1.0 / wsum;
            tone_refine_srgb(ar * inv, ag * inv, ab * inv)
        };

        get_isp_pool().install(|| {
            let (y_plane, vu_plane) = out_nv21.split_at_mut(y_len);

            // Adım 1: 2x2 bloklar halinde Y + VU (NV21) paralel üretim (sıfır geçici tampon!)
            y_plane
                .par_chunks_mut(out_w * 2)
                .zip(vu_plane.par_chunks_mut(out_w))
                .enumerate()
                .for_each(|(by, (y_pair, vu_row))| {
                    let oy0 = by * 2;
                    let oy1 = oy0 + 1;
                    let (y_row0, y_row1) = y_pair.split_at_mut(out_w);

                    for bx in 0..(out_w / 2) {
                        let ox0 = bx * 2;
                        let ox1 = ox0 + 1;

                        let (r00, g00, b00) = fuse_pixel(ox0, oy0);
                        let (r10, g10, b10) = fuse_pixel(ox1, oy0);
                        let (r01, g01, b01) = fuse_pixel(ox0, oy1);
                        let (r11, g11, b11) = fuse_pixel(ox1, oy1);

                        y_row0[ox0] = (0.299 * r00 + 0.587 * g00 + 0.114 * b00).clamp(0.0, 255.0) as u8;
                        y_row0[ox1] = (0.299 * r10 + 0.587 * g10 + 0.114 * b10).clamp(0.0, 255.0) as u8;
                        y_row1[ox0] = (0.299 * r01 + 0.587 * g01 + 0.114 * b01).clamp(0.0, 255.0) as u8;
                        y_row1[ox1] = (0.299 * r11 + 0.587 * g11 + 0.114 * b11).clamp(0.0, 255.0) as u8;

                        // 2x2 blok ortalaması üzerinden BT.601 Full-Range NV21 (önce V, sonra U!)
                        let ar = (r00 + r10 + r01 + r11) * 0.25;
                        let ag = (g00 + g10 + g01 + g11) * 0.25;
                        let ab = (b00 + b10 + b01 + b11) * 0.25;

                        let v_val = (0.500000 * ar - 0.418688 * ag - 0.081312 * ab + 128.0).clamp(0.0, 255.0) as u8;
                        let u_val = (-0.168736 * ar - 0.331264 * ag + 0.500000 * ab + 128.0).clamp(0.0, 255.0) as u8;
                        vu_row[ox0] = v_val;
                        vu_row[ox1] = u_val;
                    }
                });
        });

        // Adım 2: Yalnızca 5-satırlık (~40 KB!) kayan pencere ile sıfır-RAM Y-kanalı 2x mikro-netlik
        if out_h >= 6 && out_w >= 6 {
            let y_plane = &mut out_nv21[..y_len];
            let mut ring: [Vec<u8>; 5] = [
                y_plane[0..out_w].to_vec(),
                y_plane[out_w..out_w * 2].to_vec(),
                y_plane[out_w * 2..out_w * 3].to_vec(),
                y_plane[out_w * 3..out_w * 4].to_vec(),
                y_plane[out_w * 4..out_w * 5].to_vec(),
            ];

            for y in 2..(out_h - 2) {
                let row_u = &ring[(y - 2) % 5];
                let row_c = &ring[y % 5];
                let row_d = &ring[(y + 2) % 5];
                let dst = &mut y_plane[y * out_w..(y + 1) * out_w];

                for x in 2..(out_w - 2) {
                    let yc = row_c[x] as f32;
                    let avg = 0.25 * (row_u[x] as f32 + row_d[x] as f32 + row_c[x - 2] as f32 + row_c[x + 2] as f32);
                    let detail = yc - avg;
                    let abs_d = detail.abs();
                    if abs_d > 3.4 && abs_d < 32.0 && yc > 18.0 && yc < 242.0 {
                        dst[x] = (yc + (detail * 0.34).clamp(-14.0, 14.0)).clamp(0.0, 255.0) as u8;
                    }
                }

                // Bir sonraki y+3 satırını kopyala (sıfır ekstra bellek tahsisi)
                if y + 3 < out_h {
                    let slot = (y + 3) % 5;
                    ring[slot].copy_from_slice(&y_plane[(y + 3) * out_w..(y + 4) * out_w]);
                }
            }
        }

        true
    }
}
