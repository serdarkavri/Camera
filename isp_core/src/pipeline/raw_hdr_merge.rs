use super::perf::get_isp_pool;
use rayon::prelude::*;

pub struct RawBayerFrame {
    pub data: Vec<u16>,
    pub luma_q: Vec<u16>, // Bayer-faz korumalı 1/4 veya 1/8 ölçekli yeşil kanal piramidi
    pub q_w: usize,
    pub q_h: usize,
    pub pyr_step: usize,
    pub sharpness: f32,
}

pub struct RawHdrSession {
    pub width: usize,
    pub height: usize,
    pub frames: Vec<RawBayerFrame>,
}

impl RawHdrSession {
    pub fn new(width: usize, height: usize) -> Self {
        Self {
            width,
            height,
            frames: Vec::with_capacity(6),
        }
    }

    /// Adım 1 & 2: 16-bit Little-Endian ham Bayer (RAW_SENSOR) verisini okur,
    /// kompakt yeşil kanal piramidi oluşturur ve Laplacian keskinlik skorunu ölçer.
    pub fn add_raw_u16_le_frame(&mut self, bytes: &[u8]) -> bool {
        let pixels = self.width * self.height;
        if self.width < 32 || self.height < 32 || bytes.len() < pixels * 2 {
            return false;
        }

        // 200MP (width > 8192) için 1/8 piramit, 12MP-50MP için 1/4 piramit (daima çift adım -> Bayer fazı korunur)
        let pyr_step = if self.width > 8192 { 8usize } else { 4usize };
        let q_w = (self.width / pyr_step).max(16);
        let q_h = (self.height / pyr_step).max(16);

        let (data, luma_q, sharpness) = get_isp_pool().install(|| {
            let mut data = vec![0u16; pixels];
            data.par_chunks_mut(self.width)
                .enumerate()
                .for_each(|(y, dst_row)| {
                    let row_off = y * self.width * 2;
                    let src_row = &bytes[row_off..row_off + self.width * 2];
                    for x in 0..self.width {
                        dst_row[x] = u16::from_le_bytes([src_row[x * 2], src_row[x * 2 + 1]]);
                    }
                });

            // 2x2 Bayer bloğunun 4 kanal ortalaması ile moire'siz parlaklık piramidi
            let mut luma_q = vec![0u16; q_w * q_h];
            luma_q
                .par_chunks_mut(q_w)
                .enumerate()
                .for_each(|(qy, row)| {
                    let sy = (qy * pyr_step).min(self.height - 2) & !1;
                    let r0 = sy * self.width;
                    let r1 = (sy + 1) * self.width;
                    for qx in 0..q_w {
                        let sx = (qx * pyr_step).min(self.width - 2) & !1;
                        let s = data[r0 + sx] as u32
                            + data[r0 + sx + 1] as u32
                            + data[r1 + sx] as u32
                            + data[r1 + sx + 1] as u32;
                        row[qx] = (s >> 2) as u16;
                    }
                });

            // Referans kare seçimi için orta %60 alanda Laplacian kenar keskinliği
            let y0 = q_h / 5;
            let y1 = (q_h * 4) / 5;
            let x0 = q_w / 5;
            let x1 = (q_w * 4) / 5;

            let (lap_sum, cnt) = (y0..y1)
                .into_par_iter()
                .fold(
                    || (0f64, 0u64),
                    |(acc, c), y| {
                        if y < 1 || y + 1 >= q_h {
                            return (acc, c);
                        }
                        let mut la = 0f64;
                        let mut lc = 0u64;
                        for x in x0..x1 {
                            if x < 1 || x + 1 >= q_w {
                                continue;
                            }
                            let i = y * q_w + x;
                            let center = luma_q[i] as f64;
                            let lap = (4.0 * center
                                - luma_q[i - 1] as f64
                                - luma_q[i + 1] as f64
                                - luma_q[i - q_w] as f64
                                - luma_q[i + q_w] as f64)
                                .abs();
                            la += lap * lap;
                            lc += 1;
                        }
                        (acc + la, c + lc)
                    },
                )
                .reduce(|| (0.0, 0), |a, b| (a.0 + b.0, a.1 + b.1));

            let sharpness = if cnt > 0 {
                (lap_sum / cnt as f64).sqrt() as f32
            } else {
                1.0
            };

            (data, luma_q, sharpness)
        });

        self.frames.push(RawBayerFrame {
            data,
            luma_q,
            q_w,
            q_h,
            pyr_step,
            sharpness,
        });
        true
    }

    /// Küresel kayma tahmini (dönüş değerleri Bayer fazını korumak için DAİMA çifttir!)
    fn estimate_global_bayer_shift(ref_f: &RawBayerFrame, cur_f: &RawBayerFrame) -> (i32, i32) {
        let qw = ref_f.q_w;
        let qh = ref_f.q_h;
        let max_q = 10i32;
        let margin = (max_q as usize) + 4;
        if qw <= margin * 2 + 4 || qh <= margin * 2 + 4 {
            return (0, 0);
        }

        let mut best_dx = 0i32;
        let mut best_dy = 0i32;
        let mut best_sad = u64::MAX;

        // Kaba arama (adım 2)
        let mut dy = -max_q;
        while dy <= max_q {
            let mut dx = -max_q;
            while dx <= max_q {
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
        for fdy in (cy0 - 2).max(-max_q)..=(cy0 + 2).min(max_q) {
            for fdx in (cx0 - 2).max(-max_q)..=(cx0 + 2).min(max_q) {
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

        let step = ref_f.pyr_step as i32;
        // Çift tam sayı zorunluluğu -> RGGB/BGGR/GRBG/GBRG Bayer düzeni asla kaymaz!
        ((best_dx * step) & !1, (best_dy * step) & !1)
    }

    /// Adım 3: 16x16 Blok Hizalama (Tile Alignment) — Bayer-faz korumalı (±4 piksel, adım 2)
    fn estimate_16x16_bayer_tiles(
        ref_data: &[u16],
        cur_data: &[u16],
        width: usize,
        height: usize,
        global_dx: i32,
        global_dy: i32,
    ) -> (usize, usize, Vec<(i32, i32)>) {
        const TILE: usize = 16;
        let cols = (width + TILE - 1) / TILE;
        let rows = (height + TILE - 1) / TILE;
        let mut shifts = vec![(global_dx, global_dy); cols * rows];

        shifts
            .par_chunks_mut(cols)
            .enumerate()
            .for_each(|(ty, row_shifts)| {
                let y0 = ty * TILE;
                let y1 = (y0 + TILE).min(height);
                for tx in 0..cols {
                    let x0 = tx * TILE;
                    let x1 = (x0 + TILE).min(width);

                    let mut best_dx = global_dx;
                    let mut best_dy = global_dy;
                    let mut best_sad = u64::MAX;

                    // Bayer fazını korumak için yalnızca çift ofsetler (-4, -2, 0, +2, +4)
                    for oy in [-4i32, -2, 0, 2, 4] {
                        for ox in [-4i32, -2, 0, 2, 4] {
                            let cdx = global_dx + ox;
                            let cdy = global_dy + oy;
                            let mut sad = 0u64;
                            let mut samples = 0u32;

                            let mut y = y0;
                            while y < y1 {
                                let cy = y as i32 + cdy;
                                if cy >= 0 && (cy as usize) < height {
                                    let r_row = y * width;
                                    let c_row = (cy as usize) * width;
                                    let mut x = x0;
                                    while x < x1 {
                                        let cx = x as i32 + cdx;
                                        if cx >= 0 && (cx as usize) < width {
                                            let rv = ref_data[r_row + x] as i32;
                                            let cv = cur_data[c_row + cx as usize] as i32;
                                            sad += (rv - cv).abs() as u64;
                                            samples += 1;
                                        }
                                        x += 2;
                                    }
                                }
                                y += 2;
                            }

                            if samples >= 16 {
                                let norm = (sad * 64) / samples as u64;
                                // Küçük hareketleri tercih eden hafif düzenlileştirme (düz alan gürültü sıçramasını önler)
                                let reg = ((ox.abs() + oy.abs()) as u64) * 3;
                                if norm + reg < best_sad {
                                    best_sad = norm + reg;
                                    best_dx = cdx;
                                    best_dy = cdy;
                                }
                            }
                        }
                    }

                    row_shifts[tx] = (best_dx & !1, best_dy & !1);
                }
            });

        (cols, rows, shifts)
    }

    /// Adım 4: Google HDR+ Sağlam Birleştirme (Robust Merging / Temporal Denoising)
    /// Hizalanmış tüm kareleri referans kare üzerine hareket reddiyle birleştirir ve
    /// temizlenmiş 16-bit Little-Endian Bayer matrisini `out_bytes` tamponuna yazar.
    pub fn merge_to_u16_le(&self, out_bytes: &mut [u8], noise_threshold: f32) -> bool {
        let w = self.width;
        let h = self.height;
        let pixels = w * h;
        if self.frames.is_empty() || out_bytes.len() < pixels * 2 {
            return false;
        }

        // Adım 2: En keskin referans kareyi seç
        let mut ref_idx = 0usize;
        let mut best_sharp = -1.0f32;
        for (i, f) in self.frames.iter().enumerate() {
            if f.sharpness > best_sharp {
                best_sharp = f.sharpness;
                ref_idx = i;
            }
        }

        let ref_frame = &self.frames[ref_idx];

        // Tek kare varsa doğrudan kopyala
        if self.frames.len() == 1 {
            get_isp_pool().install(|| {
                out_bytes
                    .par_chunks_mut(w * 2)
                    .enumerate()
                    .for_each(|(y, dst_row)| {
                        let off = y * w;
                        for x in 0..w {
                            let b = ref_frame.data[off + x].to_le_bytes();
                            dst_row[x * 2] = b[0];
                            dst_row[x * 2 + 1] = b[1];
                        }
                    });
            });
            return true;
        }

        let base_sigma = noise_threshold.clamp(16.0, 260.0);

        get_isp_pool().install(|| {
            // Diğer karelerin 16x16 karo kayma haritalarını önceden hesapla
            let mut aligned_maps: Vec<(usize, usize, Vec<(i32, i32)>)> = Vec::with_capacity(self.frames.len());
            for (idx, cur) in self.frames.iter().enumerate() {
                if idx == ref_idx {
                    aligned_maps.push((0, 0, Vec::new()));
                } else {
                    let (gdx, gdy) = Self::estimate_global_bayer_shift(ref_frame, cur);
                    let grid = Self::estimate_16x16_bayer_tiles(&ref_frame.data, &cur.data, w, h, gdx, gdy);
                    aligned_maps.push(grid);
                }
            }

            // Çıktı tamponunu satır-satır paralel üret (ekstra 200MP f32 birikim tamponu ayırmadan -> %0 ekstra RAM!)
            out_bytes
                .par_chunks_mut(w * 2)
                .enumerate()
                .for_each(|(y, dst_row)| {
                    let ty = y >> 4; // y / 16
                    let row_off = y * w;

                    for x in 0..w {
                        let tx = x >> 4; // x / 16
                        let ref_val = ref_frame.data[row_off + x] as f32;

                        // Referans kareye güçlü 1.5x taban ağırlık
                        let mut sum = ref_val * 1.5;
                        let mut w_sum = 1.5f32;

                        // Foton-gürültüsü + okuma-gürültüsü uyarlamalı hayalet reddi eşiği
                        let sigma = base_sigma + 0.65 * ref_val.sqrt();
                        let inv_sigma = 1.0 / sigma.max(12.0);

                        for (idx, cur_f) in self.frames.iter().enumerate() {
                            if idx == ref_idx {
                                continue;
                            }
                            let (t_cols, _t_rows, ref shifts) = aligned_maps[idx];
                            let (dx, dy) = shifts[ty * t_cols + tx];
                            let cy = y as i32 + dy;
                            let cx = x as i32 + dx;
                            if cy < 0 || cy >= h as i32 || cx < 0 || cx >= w as i32 {
                                continue;
                            }

                            let cur_val = cur_f.data[(cy as usize) * w + (cx as usize)] as f32;
                            let diff = (cur_val - ref_val).abs();

                            // C∞ pürüzsüz Cauchy hayalet reddi: hareketli nesneyi dışlar, statik gürültüyü ortalar!
                            let u = diff * inv_sigma;
                            let u2 = u * u;
                            let weight = 1.0 / (1.0 + u2 * u2);

                            if weight > 0.02 {
                                sum += cur_val * weight;
                                w_sum += weight;
                            }
                        }

                        let merged = (sum / w_sum + 0.5).clamp(0.0, 65535.0) as u16;
                        let le = merged.to_le_bytes();
                        dst_row[x * 2] = le[0];
                        dst_row[x * 2 + 1] = le[1];
                    }
                });
        });

        true
    }
}
