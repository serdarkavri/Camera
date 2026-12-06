use super::types::RgbPixel;

pub struct Lut3D {
    pub size: usize,
    pub table: Vec<RgbPixel>,
}

impl Lut3D {
    pub fn cinematic_natural(size: usize) -> Self {
        let mut table = Vec::with_capacity(size * size * size);
        let max_idx = (size - 1) as f32;

        for b_i in 0..size {
            for g_i in 0..size {
                for r_i in 0..size {
                    let r = r_i as f32 / max_idx;
                    let g = g_i as f32 / max_idx;
                    let b = b_i as f32 / max_idx;

                    let luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                    let sat_boost = 1.04;
                    let r_out = (luma + (r - luma) * sat_boost).clamp(0.0, 1.0);
                    let g_out = (luma + (g - luma) * sat_boost).clamp(0.0, 1.0);
                    let b_out = (luma + (b - luma) * (sat_boost * 0.98)).clamp(0.0, 1.0);

                    table.push(RgbPixel {
                        r: r_out,
                        g: g_out,
                        b: b_out,
                    });
                }
            }
        }

        Self { size, table }
    }

    #[inline(always)]
    fn fetch(&self, r: usize, g: usize, b: usize) -> RgbPixel {
        self.table[(b * self.size + g) * self.size + r]
    }

    #[inline(always)]
    pub fn sample_tetrahedral(&self, p: RgbPixel) -> RgbPixel {
        let scale = (self.size - 1) as f32;
        let r = p.r.clamp(0.0, 1.0) * scale;
        let g = p.g.clamp(0.0, 1.0) * scale;
        let b = p.b.clamp(0.0, 1.0) * scale;

        let r0 = (r.floor() as usize).min(self.size - 2);
        let g0 = (g.floor() as usize).min(self.size - 2);
        let b0 = (b.floor() as usize).min(self.size - 2);

        let r1 = r0 + 1;
        let g1 = g0 + 1;
        let b1 = b0 + 1;

        let dr = r - r0 as f32;
        let dg = g - g0 as f32;
        let db = b - b0 as f32;

        let c000 = self.fetch(r0, g0, b0);
        let c111 = self.fetch(r1, g1, b1);

        let (c1, c2, w1, w2, w3) = if dr >= dg {
            if dg >= db {
                (self.fetch(r1, g0, b0), self.fetch(r1, g1, b0), 1.0 - dr, dr - dg, dg - db)
            } else if dr >= db {
                (self.fetch(r1, g0, b0), self.fetch(r1, g0, b1), 1.0 - dr, dr - db, db - dg)
            } else {
                (self.fetch(r0, g0, b1), self.fetch(r1, g0, b1), 1.0 - db, db - dr, dr - dg)
            }
        } else if db > dg {
            (self.fetch(r0, g0, b1), self.fetch(r0, g1, b1), 1.0 - db, db - dg, dg - dr)
        } else if db > dr {
            (self.fetch(r0, g1, b0), self.fetch(r0, g1, b1), 1.0 - dg, dg - db, db - dr)
        } else {
            (self.fetch(r0, g1, b0), self.fetch(r1, g1, b0), 1.0 - dg, dg - dr, dr - db)
        };

        let w4 = 1.0 - (w1 + w2 + w3);

        RgbPixel {
            r: c000.r * w1 + c1.r * w2 + c2.r * w3 + c111.r * w4,
            g: c000.g * w1 + c1.g * w2 + c2.g * w3 + c111.g * w4,
            b: c000.b * w1 + c1.b * w2 + c2.b * w3 + c111.b * w4,
        }
    }
}
