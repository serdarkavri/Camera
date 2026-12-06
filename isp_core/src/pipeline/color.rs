use super::types::RgbPixel;
use rayon::prelude::*;

pub fn estimate_awb_gains(rgb: &[RgbPixel]) -> [f32; 3] {
    let (sum_r, sum_g, sum_b, count) = rgb
        .par_iter()
        .step_by(4)
        .fold(
            || (0.0f64, 0.0f64, 0.0f64, 0usize),
            |(sr, sg, sb, cnt), p| {
                if p.g > 0.02 && p.g < 0.92 && p.r < 0.95 && p.b < 0.95 {
                    (sr + p.r as f64, sg + p.g as f64, sb + p.b as f64, cnt + 1)
                } else {
                    (sr, sg, sb, cnt)
                }
            },
        )
        .reduce(
            || (0.0, 0.0, 0.0, 0),
            |(r1, g1, b1, c1), (r2, g2, b2, c2)| (r1 + r2, g1 + g2, b1 + b2, c1 + c2),
        );

    if count < 64 || sum_r <= 1e-5 || sum_b <= 1e-5 {
        return [1.0, 1.0, 1.0];
    }

    let avg_r = sum_r / count as f64;
    let avg_g = sum_g / count as f64;
    let avg_b = sum_b / count as f64;

    let r_gain = (avg_g / avg_r).clamp(0.6, 3.5) as f32;
    let b_gain = (avg_g / avg_b).clamp(0.6, 3.5) as f32;

    [r_gain, 1.0, b_gain]
}

pub fn apply_white_balance(rgb: &mut [RgbPixel], gains: [f32; 3]) {
    let [rg, gg, bg] = gains;
    rgb.par_iter_mut().for_each(|p| {
        p.r = (p.r * rg).max(0.0);
        p.g = (p.g * gg).max(0.0);
        p.b = (p.b * bg).max(0.0);
    });
}

pub fn apply_ccm(rgb: &mut [RgbPixel], ccm: &[f32; 9]) {
    rgb.par_iter_mut().for_each(|p| {
        let r = p.r * ccm[0] + p.g * ccm[1] + p.b * ccm[2];
        let g = p.r * ccm[3] + p.g * ccm[4] + p.b * ccm[5];
        let b = p.r * ccm[6] + p.g * ccm[7] + p.b * ccm[8];

        p.r = r.max(0.0);
        p.g = g.max(0.0);
        p.b = b.max(0.0);
    });
}
