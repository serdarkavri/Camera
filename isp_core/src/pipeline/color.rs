use super::types::RgbPixel;
use rayon::prelude::*;

pub fn estimate_awb_gains(rgb: &[RgbPixel]) -> [f32; 3] {
    let (sum_r, sum_g, sum_b, count) = rgb
        .par_iter()
        .fold(
            || (0.0f64, 0.0f64, 0.0f64, 0u64),
            |(sr, sg, sb, c), p| {
                let lum = 0.2126 * p.r + 0.7152 * p.g + 0.0722 * p.b;
                // Aşırı doygun renkleri (mavi dosya, turuncu yelek vb.) beyaz dengesi hesabından hariç tut
                let max_c = p.r.max(p.g).max(p.b);
                let min_c = p.r.min(p.g).min(p.b);
                let chroma_ratio = if max_c > 1e-4 { (max_c - min_c) / max_c } else { 1.0 };

                if lum > 0.08 && lum < 0.85 && chroma_ratio < 0.38 {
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

/// Sensör AWB verisini nötr yüzey (low-chroma) AWB tahminiyle akıllı harmanlar;
/// yapay sıcak/soğuk kaymaları önleyerek insan gözünün algıladığı beyaz dengesini sağlar.
pub fn apply_white_balance(rgb: &mut [RgbPixel], gains: [f32; 3]) {
    let [gw_r, _, gw_b] = estimate_awb_gains(rgb);

    let (gain_r, gain_g, gain_b) = if gains[0] > 0.1 && gains[1] > 0.1 && gains[2] > 0.1 {
        let norm_r = (gains[0] / gains[1]).clamp(0.85, 3.3);
        let norm_b = (gains[2] / gains[1]).clamp(0.85, 3.3);
        (
            (norm_r * 0.78 + gw_r * 0.22).clamp(0.85, 3.3),
            1.0f32,
            (norm_b * 0.78 + gw_b * 0.22).clamp(0.85, 3.3),
        )
    } else {
        (gw_r, 1.0f32, gw_b)
    };

    let base_exp = 2.0f32.powf(0.68);
    let r_mult = gain_r * base_exp;
    let g_mult = gain_g * base_exp;
    let b_mult = gain_b * base_exp;

    rgb.par_iter_mut().for_each(|p| {
        p.r *= r_mult;
        p.g *= g_mult;
        p.b *= b_mult;
    });
}

/// İnsan gözü fotoreseptör tepkisine uygun Renk Kalibrasyon Matrisi (CCM),
/// Highlight Desaturation Roll-Off ve doğal AgX ton eşleme.
pub fn apply_ccm(rgb: &mut [RgbPixel], ccm: &[f32; 9]) {
    let human_eye_ccm: [f32; 9] = [
         1.52, -0.39, -0.13,
        -0.16,  1.34, -0.18,
        -0.05, -0.38,  1.43,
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
            blended[i] = ccm[i] * 0.70 + human_eye_ccm[i] * 0.30;
        }
        blended
    } else {
        human_eye_ccm
    };

    rgb.par_iter_mut().for_each(|p| {
        let mut r = (mat[0] * p.r + mat[1] * p.g + mat[2] * p.b).max(0.0);
        let mut g = (mat[3] * p.r + mat[4] * p.g + mat[5] * p.b).max(0.0);
        let mut b = (mat[6] * p.r + mat[7] * p.g + mat[8] * p.b).max(0.0);

        // İnsan gözü gibi parlak alanlarda (highlights) doğal doygunluk yumuşatması
        // (Tek kanal kırpılmasından kaynaklanan yapay neon renk sapmalarını önler)
        let lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        if lum > 0.55 {
            let desat = ((lum - 0.55) / 1.15).clamp(0.0, 0.42);
            r = r * (1.0 - desat) + lum * desat;
            g = g * (1.0 - desat) + lum * desat;
            b = b * (1.0 - desat) + lum * desat;
        }

        // Doğal AgX-benzeri kontrast eğrisi (gerçek siyah noktası + yumuşak omuz)
        let curve = |v: f32| -> f32 {
            let x = v.max(0.0);
            let num = x * (2.42 * x + 0.032);
            let den = x * (2.34 * x + 0.94) + 0.048;
            (num / den).clamp(0.0, 1.0)
        };

        p.r = curve(r);
        p.g = curve(g);
        p.b = curve(b);
    });
}
