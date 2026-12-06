use super::types::{BayerPattern, RgbPixel};
use rayon::prelude::*;

pub fn demosaic_mhc(
    bayer: &[f32],
    width: usize,
    height: usize,
    cfa: BayerPattern,
) -> Vec<RgbPixel> {
    let mut rgb = vec![RgbPixel::default(); width * height];

    #[inline(always)]
    fn at(buf: &[f32], w: usize, h: usize, x: isize, y: isize) -> f32 {
        let cx = x.clamp(0, (w - 1) as isize) as usize;
        let cy = y.clamp(0, (h - 1) as isize) as usize;
        buf[cy * w + cx]
    }

    rgb.par_chunks_mut(width)
        .enumerate()
        .for_each(|(y, out_row)| {
            let iy = y as isize;
            for x in 0..width {
                let ix = x as isize;
                let c = at(bayer, width, height, ix, iy);
                let color_type = cfa.color_at(x, y);

                let n1 = at(bayer, width, height, ix, iy - 1);
                let s1 = at(bayer, width, height, ix, iy + 1);
                let w1 = at(bayer, width, height, ix - 1, iy);
                let e1 = at(bayer, width, height, ix + 1, iy);

                let n2 = at(bayer, width, height, ix, iy - 2);
                let s2 = at(bayer, width, height, ix, iy + 2);
                let w2 = at(bayer, width, height, ix - 2, iy);
                let e2 = at(bayer, width, height, ix + 2, iy);

                let nw = at(bayer, width, height, ix - 1, iy - 1);
                let ne = at(bayer, width, height, ix + 1, iy - 1);
                let sw = at(bayer, width, height, ix - 1, iy + 1);
                let se = at(bayer, width, height, ix + 1, iy + 1);

                // Dengeli gradyan katsayısı (0.72): Uzak dokuyu korurken yakın planda aşırı mikro-keskinliği önler
                let (r, g, b) = match color_type {
                    0 => {
                        let g_base = 0.25 * (n1 + s1 + w1 + e1);
                        let g_corr = (c - 0.25 * (n2 + s2 + w2 + e2)) * 0.36;
                        let b_base = 0.25 * (nw + ne + sw + se);
                        let b_corr = (c - 0.25 * (n2 + s2 + w2 + e2)) * 0.54;
                        (c, g_base + g_corr, b_base + b_corr)
                    }
                    1 => {
                        let r_base = 0.5 * (w1 + e1);
                        let r_corr = (c - 0.125 * (w2 + e2 + nw + ne + sw + se) + 0.0625 * (n2 + s2)) * 0.45;
                        let b_base = 0.5 * (n1 + s1);
                        let b_corr = (c - 0.125 * (n2 + s2 + nw + ne + sw + se) + 0.0625 * (w2 + e2)) * 0.45;
                        (r_base + r_corr, c, b_base + b_corr)
                    }
                    2 => {
                        let r_base = 0.5 * (n1 + s1);
                        let r_corr = (c - 0.125 * (n2 + s2 + nw + ne + sw + se) + 0.0625 * (w2 + e2)) * 0.45;
                        let b_base = 0.5 * (w1 + e1);
                        let b_corr = (c - 0.125 * (w2 + e2 + nw + ne + sw + se) + 0.0625 * (n2 + s2)) * 0.45;
                        (r_base + r_corr, c, b_base + b_corr)
                    }
                    _ => {
                        let g_base = 0.25 * (n1 + s1 + w1 + e1);
                        let g_corr = (c - 0.25 * (n2 + s2 + w2 + e2)) * 0.36;
                        let r_base = 0.25 * (nw + ne + sw + se);
                        let r_corr = (c - 0.25 * (n2 + s2 + w2 + e2)) * 0.54;
                        (r_base + r_corr, g_base + g_corr, c)
                    }
                };

                out_row[x] = RgbPixel {
                    r: r.clamp(0.0, 1.0),
                    g: g.clamp(0.0, 1.0),
                    b: b.clamp(0.0, 1.0),
                };
            }
        });

    rgb
}
