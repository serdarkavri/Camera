use super::types::RgbPixel;
use rayon::prelude::*;

pub fn apply_awb_and_ccm(
    rgb: &mut [RgbPixel],
    awb_gains: Option<[f32; 3]>,
    ccm: Option<[f32; 9]>,
    exposure_ev: f32,
) {
    let (sum_r, sum_g, sum_b, count) = rgb
        .par_iter()
        .fold(
            || (0.0f64, 0.0f64, 0.0f64, 0u64),
            |(sr, sg, sb, c), p| {
                let lum = 0.2126 * p.r + 0.7152 * p.g + 0.0722 * p.b;
                if lum > 0.03 && lum < 0.88 {
                    (sr + p.r as f64, sg + p.g as f64, sb + p.b as f64, c + 1)
                } else {
                    (sr, sg, sb, c)
                }
            },
        )
        .reduce(
            || (0.0, 0.0, 0.0, 0),
            |a, b| (a.0 + b.0, a.1 + b.1, a.2 + b.2, a.3 + b.3),
        );

    let (gw_r, gw_g, gw_b) = if count > 100 && sum_r > 1e-4 && sum_b > 1e-4 {
        let avg_r = (sum_r / count as f64) as f32;
        let avg_g = (sum_g / count as f64) as f32;
        let avg_b = (sum_b / count as f64) as f32;
        (avg_g / avg_r, 1.0f32, avg_g / avg_b)
    } else {
        (1.60f32, 1.0f32, 1.55f32)
    };

    let (gain_r, gain_g, gain_b) = match awb_gains {
        Some([sr, sg, sb]) if sr > 0.1 && sg > 0.1 && sb > 0.1 => {
            let norm_r = sr / sg;
            let norm_b = sb / sg;
            (
                (norm_r * 0.50 + gw_r * 0.50).clamp(0.8, 3.0),
                1.0f32,
                (norm_b * 0.50 + gw_b * 0.50).clamp(0.8, 3.0),
            )
        }
        _ => (gw_r.clamp(0.8, 3.0), gw_g, gw_b.clamp(0.8, 3.0)),
    };

    // Kızarıklığı abartmayan dengeli doğal sRGB matrisi (satır toplamı = 1.00)
    let default_ccm: [f32; 9] = [
         1.34, -0.26, -0.08,
        -0.14,  1.28, -0.14,
        -0.06, -0.32,  1.38,
    ];

    let mat = match ccm {
        Some(m) => {
            let r_sum = m[0] + m[1] + m[2];
            let g_sum = m[3] + m[4] + m[5];
            let b_sum = m[6] + m[7] + m[8];
            if (r_sum - 1.0).abs() < 0.25 && (g_sum - 1.0).abs() < 0.25 && (b_sum - 1.0).abs() < 0.25 {
                m
            } else {
                default_ccm
            }
        }
        None => default_ccm,
    };

    let total_ev = exposure_ev + 0.90;
    let exp_mult = 2.0f32.powf(total_ev);

    rgb.par_iter_mut().for_each(|p| {
        let r_wb = p.r * gain_r * exp_mult;
        let g_wb = p.g * gain_g * exp_mult;
        let b_wb = p.b * gain_b * exp_mult;

        let mut r = (mat[0] * r_wb + mat[1] * g_wb + mat[2] * b_wb).max(0.0);
        let mut g = (mat[3] * r_wb + mat[4] * g_wb + mat[5] * b_wb).max(0.0);
        let mut b = (mat[6] * r_wb + mat[7] * g_wb + mat[8] * b_wb).max(0.0);

        // 1. Ters ışıkta gölge açma (Shadow Lift)
        let lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        if lum > 1e-5 && lum < 0.28 {
            let shadow_t = 1.0 - (lum / 0.28);
            let lift = 1.0 + shadow_t * shadow_t * 0.65;
            r *= lift;
            g *= lift;
            b *= lift;
        }

        // 2. Alın ve tırnak parlamaları için yumuşak highlight omuz eğrisi
        let compress = |v: f32| -> f32 {
            if v > 0.75 {
                0.75 + (v - 0.75) / (1.0 + (v - 0.75) * 1.45)
            } else {
                v
            }
        };

        p.r = compress(r);
        p.g = compress(g);
        p.b = compress(b);
    });
}
