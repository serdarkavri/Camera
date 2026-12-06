use super::types::RgbPixel;
use rayon::prelude::*;

/// Parlak nötr yüzeylere ağırlık veren Gray-World AWB tahmini.
pub fn estimate_awb_gains(rgb: &[RgbPixel]) -> [f32; 3] {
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

    if count > 100 && sum_r > 1e-4 && sum_b > 1e-4 {
        let avg_r = (sum_r / count as f64) as f32;
        let avg_g = (sum_g / count as f64) as f32;
        let avg_b = (sum_b / count as f64) as f32;
        [
            (avg_g / avg_r).clamp(0.8, 3.0),
            1.0f32,
            (avg_g / avg_b).clamp(0.8, 3.0),
        ]
    } else {
        [1.60f32, 1.0f32, 1.55f32]
    }
}

/// Sensör AWB kazanımlarını Gray-World ile harmanlayarak yeşil sapmayı kırar
/// ve DNG ile uyumlu +0.90 EV taban pozlama kazancını uygular.
pub fn apply_white_balance(rgb: &mut [RgbPixel], gains: [f32; 3]) {
    let [gw_r, _, gw_b] = estimate_awb_gains(rgb);

    let (gain_r, gain_g, gain_b) = if gains[0] > 0.1 && gains[1] > 0.1 && gains[2] > 0.1 {
        let norm_r = gains[0] / gains[1];
        let norm_b = gains[2] / gains[1];
        (
            (norm_r * 0.50 + gw_r * 0.50).clamp(0.8, 3.0),
            1.0f32,
            (norm_b * 0.50 + gw_b * 0.50).clamp(0.8, 3.0),
        )
    } else {
        (gw_r, 1.0f32, gw_b)
    };

    // DNG referans parlaklığı için taban pozlama kazancı (+0.90 EV)
    let base_exp = 2.0f32.powf(0.90);
    let r_mult = gain_r * base_exp;
    let g_mult = gain_g * base_exp;
    let b_mult = gain_b * base_exp;

    rgb.par_iter_mut().for_each(|p| {
        p.r *= r_mult;
        p.g *= g_mult;
        p.b *= b_mult;
    });
}

/// Renk kalibrasyon matrisi (CCM), ters ışık gölge açma (Shadow Lift)
/// ve alın/tırnak parlamaları için yumuşak highlight omuz eğrisi uygular.
pub fn apply_ccm(rgb: &mut [RgbPixel], ccm: &[f32; 9]) {
    let default_ccm: [f32; 9] = [
         1.34, -0.26, -0.08,
        -0.14,  1.28, -0.14,
        -0.06, -0.32,  1.38,
    ];

    let r_sum = ccm[0] + ccm[1] + ccm[2];
    let g_sum = ccm[3] + ccm[4] + ccm[5];
    let b_sum = ccm[6] + ccm[7] + ccm[8];

    let mat = if (r_sum - 1.0).abs() < 0.25
        && (g_sum - 1.0).abs() < 0.25
        && (b_sum - 1.0).abs() < 0.25
    {
        *ccm
    } else {
        default_ccm
    };

    rgb.par_iter_mut().for_each(|p| {
        let mut r = (mat[0] * p.r + mat[1] * p.g + mat[2] * p.b).max(0.0);
        let mut g = (mat[3] * p.r + mat[4] * p.g + mat[5] * p.b).max(0.0);
        let mut b = (mat[6] * p.r + mat[7] * p.g + mat[8] * p.b).max(0.0);

        // Ters ışıkta gölge açma (Shadow Lift)
        let lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        if lum > 1e-5 && lum < 0.28 {
            let shadow_t = 1.0 - (lum / 0.28);
            let lift = 1.0 + shadow_t * shadow_t * 0.65;
            r *= lift;
            g *= lift;
            b *= lift;
        }

        // Alın ve tırnak parlamaları için yumuşak highlight sıkıştırma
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
