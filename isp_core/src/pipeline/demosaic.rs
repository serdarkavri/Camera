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

                let (r, g, b) = match color_type {
                    0 => {
                        let g_est = (2.0 * (n1 + s1 + w1 + e1)
                            + 4.0 * c
                            - (n2 + s2 + w2 + e2))
                            * 0.125;
                        let b_est = (2.0 * (nw + ne + sw + se)
                            + 6.0 * c
                            - 1.5 * (n2 + s2 + w2 + e2))
                            * 0.125;
                        (c, g_est, b_est)
                    }
                    1 => {
                        let r_est = (4.0 * (w1 + e1)
                            + 5.0 * c
                            - (w2 + e2 + nw + ne + sw + se)
                            + 0.5 * (n2 + s2))
                            * 0.125;
                        let b_est = (4.0 * (n1 + s1)
                            + 5.0 * c
                            - (n2 + s2 + nw + ne + sw + se)
                            + 0.5 * (w2 + e2))
                            * 0.125;
                        (r_est, c, b_est)
                    }
                    2 => {
                        let r_est = (4.0 * (n1 + s1)
                            + 5.0 * c
                            - (n2 + s2 + nw + ne + sw + se)
                            + 0.5 * (w2 + e2))
                            * 0.125;
                        let b_est = (4.0 * (w1 + e1)
                            + 5.0 * c
                            - (w2 + e2 + nw + ne + sw + se)
                            + 0.5 * (n2 + s2))
                            * 0.125;
                        (r_est, c, b_est)
                    }
                    _ => {
                        let g_est = (2.0 * (n1 + s1 + w1 + e1)
                            + 4.0 * c
                            - (n2 + s2 + w2 + e2))
                            * 0.125;
                        let r_est = (2.0 * (nw + ne + sw + se)
                            + 6.0 * c
                            - 1.5 * (n2 + s2 + w2 + e2))
                            * 0.125;
                        (r_est, g_est, c)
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
