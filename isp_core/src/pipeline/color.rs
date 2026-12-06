use super::perf::get_isp_pool;
use super::types::RgbPixel;
use rayon::prelude::*;

pub fn estimate_awb_gains(rgb: &[RgbPixel]) -> [f32; 3] {
    let (sum_r, sum_g, sum_b, count) = get_isp_pool().install(|| {
        rgb.par_iter()
            .fold(
                || (0.0f64, 0.0f64, 0.0f64, 0u64),
                |(sr, sg, sb, c), p| {
                    let lum = 0.2126 * p.r + 0.7152 * p.g + 0.0722 * p.b;
                    let max_c = p.r.max(p.g).max(p.b);
                    let min_c = p.r.min(p.g).min(p.b);
                    let chroma_ratio = if max_c > 1e-4 { (max_c - min_c) / max_c } else { 1.0 };

                    if lum > 0.08 && lum < 0.84 && chroma_ratio < 0.36 {
                        (sr + p.r as f64, sg + p.g as f64, sb + p.b as f64, c + 1)
                    } else {
                        (sr, sg, sb, c)
                    }
                },
            )
            .reduce(
                || (0.0, 0.0, 0.0, 0),
                |a, b| (a.0 + b.0, a.1 + b.1, a.2 + b.2, a.3 + b.3),
            )
    });

    if count > 150 && sum_r > 1e-4 && sum_b > 1e-4 {
        let avg_r = (sum_r / count as f64) as f32;
        let avg_g = (sum_g / count as f64) as f32;
        let avg_b = (sum_b / count as f64) as f32;
        [
            (avg_g / avg_r).clamp(0.95, 3.1),
            1.0f32,
            (avg_g / avg_b).clamp(0.95, 3.1),
        ]
    } else {
        [1.72f32, 1.0f32, 1.48f32]
    }
}

pub fn apply_white_balance(rgb: &mut [RgbPixel], gains: [f32; 3]) {
    let [gw_r, _, gw_b] = estimate_awb_gains(rgb);

    let (gain_r, gain_g, gain_b) = if gains[0] > 0.1 && gains[1] > 0.1 && gains[2] > 0.1 {
        let norm_r = (gains[0] / gains[1]).clamp(0.85, 3.3);
        let norm_b = (gains[2] / gains[1]).clamp(0.85, 3.3);
        (
            (norm_r * 0.80 + gw_r * 0.20).clamp(0.85, 3.3),
            1.0f32,
            (norm_b * 0.80 + gw_b * 0.20).clamp(0.85, 3.3),
        )
    } else {
        (gw_r, 1.0f32, gw_b)
    };

    // Parlak alanlarda pay bırakan dinamik aralık dostu pozlama (+0.60 EV)
    let base_exp = 2.0f32.powf(0.60);
    let r_mult = gain_r * base_exp;
    let g_mult = gain_g * base_exp;
    let b_mult = gain_b * base_exp;

    get_isp_pool().install(|| {
        rgb.par_iter_mut().for_each(|p| {
            p.r *= r_mult;
            p.g *= g_mult;
            p.b *= b_mult;
        });
    });
}

/// Geniş Dinamik Aralık + Renk Koruyucu Parlaklık Omuzu (Luminance-Preserving Filmic Curve)
pub fn apply_ccm(rgb: &mut [RgbPixel], ccm: &[f32; 9]) {
    let human_eye_ccm: [f32; 9] = [
         1.50, -0.38, -0.12,
        -0.15,  1.32, -0.17,
        -0.05, -0.36,  1.41,
    ];

    let r_sum = ccm[0] + ccm[1] + ccm[2];
    let g_sum = ccm[3] + ccm[4] + ccm[5];
    let b_sum = ccm[6] + ccm[7] + ccm[8];

    let mat = if (r_sum - 1.0).abs() < 0.20
        && (g_sum - 1.0).abs() < 0.20
        && (b_sum - 1.0).abs() < 0.20
    {
        let mut blended = [0.0f32; 9];
        for i in 0..9 {
            blended[i] = ccm[i] * 0.72 + human_eye_ccm[i] * 0.28;
        }
        blended
    } else {
        human_eye_ccm
    };

    get_isp_pool().install(|| {
        rgb.par_iter_mut().for_each(|p| {
            let mut r = (mat[0] * p.r + mat[1] * p.g + mat[2] * p.b).max(0.0);
            let mut g = (mat[3] * p.r + mat[4] * p.g + mat[5] * p.b).max(0.0);
            let mut b = (mat[6] * p.r + mat[7] * p.g + mat[8] * p.b).max(0.0);

            let lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;

            // Geniş dinamik aralık: gölgeleri derin siyahı bozmadan aç, parlak alanları renk bozmadan sıkıştır
            let target_lum = if lum <= 0.015 {
                lum * 0.90
            } else {
                let lifted = if lum < 0.20 {
                    let t = (lum - 0.015) / 0.185;
                    lum * (1.0 + 0.34 * t * (1.0 - t))
                } else {
                    lum
                };
                // Yumuşak parlaklık omuzu (parlama/patlama önleyici)
                let num = lifted * (2.25 * lifted + 0.035);
                let den = lifted * (2.22 * lifted + 0.96) + 0.042;
                (num / den).clamp(0.0, 1.0)
            };

            let scale = if lum > 1e-5 { target_lum / lum } else { 1.0 };
            r *= scale;
            g *= scale;
            b *= scale;

            // Çok parlak ışık noktalarında yumuşak doygunluk roll-off
            let max_c = r.max(g).max(b);
            if max_c > 0.84 {
                let desat = ((max_c - 0.84) / 0.50).clamp(0.0, 0.38);
                let ym = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                r = r * (1.0 - desat) + ym * desat;
                g = g * (1.0 - desat) + ym * desat;
                b = b * (1.0 - desat) + ym * desat;
            }

            p.r = r.clamp(0.0, 1.0);
            p.g = g.clamp(0.0, 1.0);
            p.b = b.clamp(0.0, 1.0);
        });
    });
}
