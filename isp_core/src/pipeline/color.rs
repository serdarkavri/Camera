use super::types::RgbPixel;
use rayon::prelude::*;

pub fn estimate_awb_gains(rgb: &[RgbPixel]) -> [f32; 3] {
    let (sum_r, sum_g, sum_b, count) = rgb
        .par_iter()
        .fold(
            || (0.0f64, 0.0f64, 0.0f64, 0u64),
            |(sr, sg, sb, c), p| {
                let lum = 0.2126 * p.r + 0.7152 * p.g + 0.0722 * p.b;
                if lum > 0.06 && lum < 0.85 {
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
            (avg_g / avg_r).clamp(0.9, 3.2),
            1.0f32,
            (avg_g / avg_b).clamp(0.9, 3.2),
        ]
    } else {
        [1.75f32, 1.0f32, 1.45f32]
    }
}

/// Sensörün kendi ölçtüğü AWB kazanımlarını doğrudan kullanır (soğuk/mor sapmayı önler).
/// Yalnızca sensör verisi yoksa Gray-World yedek devresine geçer.
pub fn apply_white_balance(rgb: &mut [RgbPixel], gains: [f32; 3]) {
    let (gain_r, gain_g, gain_b) = if gains[0] > 0.1 && gains[1] > 0.1 && gains[2] > 0.1 {
        let norm_r = (gains[0] / gains[1]).clamp(0.85, 3.4);
        let norm_b = (gains[2] / gains[1]).clamp(0.85, 3.4);
        (norm_r, 1.0f32, norm_b)
    } else {
        let [gw_r, _, gw_b] = estimate_awb_gains(rgb);
        (gw_r, 1.0f32, gw_b)
    };

    // DNG referans pozlamasıyla eşleşen dengeli kazanç (+0.65 EV)
    let base_exp = 2.0f32.powf(0.65);
    let r_mult = gain_r * base_exp;
    let g_mult = gain_g * base_exp;
    let b_mult = gain_b * base_exp;

    rgb.par_iter_mut().for_each(|p| {
        p.r *= r_mult;
        p.g *= g_mult;
        p.b *= b_mult;
    });
}

/// DNG renk bilimine eşdeğer yüksek ayrışımlı sRGB matrisi + S-Curve kontrast
pub fn apply_ccm(rgb: &mut [RgbPixel], ccm: &[f32; 9]) {
    // DNG referansındaki canlı mavi, sıcak-nötr beyaz duvar ve doğal çelik tonlarını veren kalibre matris
    let calibrated_ccm: [f32; 9] = [
         1.58, -0.44, -0.14,
        -0.18,  1.38, -0.20,
        -0.05, -0.42,  1.47,
    ];

    let r_sum = ccm[0] + ccm[1] + ccm[2];
    let g_sum = ccm[3] + ccm[4] + ccm[5];
    let b_sum = ccm[6] + ccm[7] + ccm[8];

    // Sensör matrisi sağlıklıysa %65 sensör matrisi + %35 kalibre matris harmanla
    let mat = if (r_sum - 1.0).abs() < 0.20
        && (g_sum - 1.0).abs() < 0.20
        && (b_sum - 1.0).abs() < 0.20
    {
        let mut blended = [0.0f32; 9];
        for i in 0..9 {
            blended[i] = ccm[i] * 0.65 + calibrated_ccm[i] * 0.35;
        }
        blended
    } else {
        calibrated_ccm
    };

    rgb.par_iter_mut().for_each(|p| {
        let mut r = (mat[0] * p.r + mat[1] * p.g + mat[2] * p.b).max(0.0);
        let mut g = (mat[3] * p.r + mat[4] * p.g + mat[5] * p.b).max(0.0);
        let mut b = (mat[6] * p.r + mat[7] * p.g + mat[8] * p.b).max(0.0);

        // Filmic S-Curve kontrast (puslu görünümü kaldırır, gölgeleri derinleştirip orta tonları canlandırır)
        let s_curve = |v: f32| -> f32 {
            let x = v.max(0.0);
            // Toe (gölge derinleştirme) + orta ton kontrastı + yumuşak omuz
            let num = x * (2.35 * x + 0.04);
            let den = x * (2.25 * x + 0.92) + 0.055;
            (num / den).clamp(0.0, 1.0)
        };

        r = s_curve(r);
        g = s_curve(g);
        b = s_curve(b);

        p.r = r;
        p.g = g;
        p.b = b;
    });
}
