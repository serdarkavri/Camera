use super::types::{CfaPattern, RgbPixel};
use rayon::prelude::*;

/// Samsung ISOCELL HP2 (S25 Ultra) gibi sensörlerde Gr ve Gb kanalları arasındaki
/// mikro hassasiyet farkını eşitleyerek 2x2 piksel/ızgara (maze/zipper) bozulmalarını yok eder.
fn equilibrate_greens(raw: &[f32], width: usize, height: usize, pattern: CfaPattern) -> Vec<f32> {
    let mut out = raw.to_vec();
    if width < 6 || height < 6 {
        return out;
    }

    let (gr_row, gr_col, gb_row, gb_col) = match pattern {
        CfaPattern::Rggb => (0usize, 1usize, 1usize, 0usize),
        CfaPattern::Bggr => (1usize, 0usize, 0usize, 1usize),
        CfaPattern::Grbg => (0usize, 0usize, 1usize, 1usize),
        CfaPattern::Gbrg => (1usize, 1usize, 0usize, 0usize),
    };

    let (sum_gr, sum_gb, pairs) = (2..(height - 2))
        .into_par_iter()
        .fold(
            || (0.0f64, 0.0f64, 0u64),
            |(s_gr, s_gb, cnt), y| {
                if (y & 1) != gr_row {
                    return (s_gr, s_gb, cnt);
                }
                let mut l_gr = 0.0f64;
                let mut l_gb = 0.0f64;
                let mut l_cnt = 0u64;
                let mut x = 2 + ((gr_col + 2) & 1);
                while x < width - 2 {
                    let gr = raw[y * width + x];
                    // Çapraz komşu Gb pikselleri
                    let gb1 = raw[(y - 1) * width + (x - 1)];
                    let gb2 = raw[(y - 1) * width + (x + 1)];
                    let gb3 = raw[(y + 1) * width + (x - 1)];
                    let gb4 = raw[(y + 1) * width + (x + 1)];
                    let gb_avg = 0.25 * (gb1 + gb2 + gb3 + gb4);

                    if gr > 0.02 && gr < 0.85 && (gr - gb_avg).abs() < 0.06 {
                        l_gr += gr as f64;
                        l_gb += gb_avg as f64;
                        l_cnt += 1;
                    }
                    x += 2;
                }
                (s_gr + l_gr, s_gb + l_gb, cnt + l_cnt)
            },
        )
        .reduce(
            || (0.0, 0.0, 0),
            |a, b| (a.0 + b.0, a.1 + b.1, a.2 + b.2),
        );

    if pairs > 256 && sum_gr > 1e-3 && sum_gb > 1e-3 {
        let ratio = (sum_gb / sum_gr) as f32;
        // Sadece sensör içi küçük sapmaları (%0.92 - %1.08) düzelt
        if (ratio - 1.0).abs() < 0.08 {
            out.par_chunks_mut(width).enumerate().for_each(|(y, row)| {
                if (y & 1) == gr_row {
                    let mut x = gr_col;
                    while x < width {
                        row[x] *= ratio;
                        x += 2;
                    }
                }
            });
        }
    }

    let _ = gb_row;
    let _ = gb_col;
    out
}

#[inline(always)]
fn sample_clamped(buf: &[f32], width: usize, height: usize, x: isize, y: isize) -> f32 {
    let cx = x.clamp(0, (width - 1) as isize) as usize;
    let cy = y.clamp(0, (height - 1) as isize) as usize;
    buf[cy * width + cx]
}

/// 5x5 Malvar-He-Cutler (MHC) + Yönlü Gradyan Koruma + Yanlış Renk (False-Color) Bastırma.
/// Piksel kırılmalarını ve renkli hareleri ortadan kaldırır.
pub fn demosaic_mhc(
    raw: &[f32],
    width: usize,
    height: usize,
    pattern: CfaPattern,
) -> Vec<RgbPixel> {
    let len = width * height;
    let eq_raw = equilibrate_greens(raw, width, height, pattern);
    let mut rgb = vec![RgbPixel::default(); len];

    // 1. Aşama: Yönlü gradyan ağırlıklı Yeşil (G) kanal enterpolasyonu (zipper etkisini önler)
    let mut g_plane = vec![0.0f32; len];
    g_plane
        .par_chunks_mut(width)
        .enumerate()
        .for_each(|(y, g_row)| {
            let yi = y as isize;
            for x in 0..width {
                let xi = x as isize;
                let c = sample_clamped(&eq_raw, width, height, xi, yi);
                let is_green = match pattern {
                    CfaPattern::Rggb | CfaPattern::Bggr => ((x + y) & 1) == 1,
                    CfaPattern::Grbg | CfaPattern::Gbrg => ((x + y) & 1) == 0,
                };

                if is_green {
                    g_row[x] = c;
                } else {
                    let g_n = sample_clamped(&eq_raw, width, height, xi, yi - 1);
                    let g_s = sample_clamped(&eq_raw, width, height, xi, yi + 1);
                    let g_w = sample_clamped(&eq_raw, width, height, xi - 1, yi);
                    let g_e = sample_clamped(&eq_raw, width, height, xi + 1, yi);

                    let c_n2 = sample_clamped(&eq_raw, width, height, xi, yi - 2);
                    let c_s2 = sample_clamped(&eq_raw, width, height, xi, yi + 2);
                    let c_w2 = sample_clamped(&eq_raw, width, height, xi - 2, yi);
                    let c_e2 = sample_clamped(&eq_raw, width, height, xi + 2, yi);

                    // Yatay ve dikey gradyan analizi
                    let grad_h = (g_w - g_e).abs() + (2.0 * c - c_w2 - c_e2).abs() * 0.5;
                    let grad_v = (g_n - g_s).abs() + (2.0 * c - c_n2 - c_s2).abs() * 0.5;

                    let est_h = 0.5 * (g_w + g_e) + 0.25 * (2.0 * c - c_w2 - c_e2);
                    let est_v = 0.5 * (g_n + g_s) + 0.25 * (2.0 * c - c_n2 - c_s2);

                    let w_h = 1.0 / (grad_h * grad_h + 1e-5);
                    let w_v = 1.0 / (grad_v * grad_v + 1e-5);
                    let g_est = (est_h * w_h + est_v * w_v) / (w_h + w_v);

                    let g_min = g_n.min(g_s).min(g_w).min(g_e);
                    let g_max = g_n.max(g_s).max(g_w).max(g_e);
                    g_row[x] = g_est.clamp(g_min * 0.85, g_max * 1.15).max(0.0);
                }
            }
        });

    // 2. Aşama: Renk farkı uzayında (R - G, B - G) yüksek doğruluklu R ve B enterpolasyonu
    rgb.par_chunks_mut(width)
        .enumerate()
        .for_each(|(y, out_row)| {
            let yi = y as isize;
            for x in 0..width {
                let xi = x as isize;
                let idx = y * width + x;
                let g_c = g_plane[idx];
                let raw_c = eq_raw[idx];

                // Pikselin Bayer kimliği: 0=R, 1=Gr(R satırında G), 2=Gb(B satırında G), 3=B
                let cell = match pattern {
                    CfaPattern::Rggb => ((y & 1) << 1) | (x & 1),
                    CfaPattern::Grbg => ((y & 1) << 1) | ((x + 1) & 1),
                    CfaPattern::Gbrg => (((y + 1) & 1) << 1) | (x & 1),
                    CfaPattern::Bggr => (((y + 1) & 1) << 1) | ((x + 1) & 1),
                };

                let (r_val, b_val) = match cell {
                    0 => {
                        // R pikseli: B çapraz komşulardan (B - G) farkı ile bulunur
                        let d_nw = sample_clamped(&eq_raw, width, height, xi - 1, yi - 1)
                            - sample_clamped(&g_plane, width, height, xi - 1, yi - 1);
                        let d_ne = sample_clamped(&eq_raw, width, height, xi + 1, yi - 1)
                            - sample_clamped(&g_plane, width, height, xi + 1, yi - 1);
                        let d_sw = sample_clamped(&eq_raw, width, height, xi - 1, yi + 1)
                            - sample_clamped(&g_plane, width, height, xi - 1, yi + 1);
                        let d_se = sample_clamped(&eq_raw, width, height, xi + 1, yi + 1)
                            - sample_clamped(&g_plane, width, height, xi + 1, yi + 1);

                        let grad_d1 = (d_nw - d_se).abs();
                        let grad_d2 = (d_ne - d_sw).abs();
                        let w1 = 1.0 / (grad_d1 * grad_d1 + 1e-5);
                        let w2 = 1.0 / (grad_d2 * grad_d2 + 1e-5);
                        let b_diff = (0.5 * (d_nw + d_se) * w1 + 0.5 * (d_ne + d_sw) * w2) / (w1 + w2);
                        (raw_c, (g_c + b_diff).max(0.0))
                    }
                    1 => {
                        // Gr pikseli (yatayda R, dikeyde B)
                        let r_w = sample_clamped(&eq_raw, width, height, xi - 1, yi)
                            - sample_clamped(&g_plane, width, height, xi - 1, yi);
                        let r_e = sample_clamped(&eq_raw, width, height, xi + 1, yi)
                            - sample_clamped(&g_plane, width, height, xi + 1, yi);
                        let b_n = sample_clamped(&eq_raw, width, height, xi, yi - 1)
                            - sample_clamped(&g_plane, width, height, xi, yi - 1);
                        let b_s = sample_clamped(&eq_raw, width, height, xi, yi + 1)
                            - sample_clamped(&g_plane, width, height, xi, yi + 1);

                        (
                            (g_c + 0.5 * (r_w + r_e)).max(0.0),
                            (g_c + 0.5 * (b_n + b_s)).max(0.0),
                        )
                    }
                    2 => {
                        // Gb pikseli (yatayda B, dikeyde R)
                        let b_w = sample_clamped(&eq_raw, width, height, xi - 1, yi)
                            - sample_clamped(&g_plane, width, height, xi - 1, yi);
                        let b_e = sample_clamped(&eq_raw, width, height, xi + 1, yi)
                            - sample_clamped(&g_plane, width, height, xi + 1, yi);
                        let r_n = sample_clamped(&eq_raw, width, height, xi, yi - 1)
                            - sample_clamped(&g_plane, width, height, xi, yi - 1);
                        let r_s = sample_clamped(&eq_raw, width, height, xi, yi + 1)
                            - sample_clamped(&g_plane, width, height, xi, yi + 1);

                        (
                            (g_c + 0.5 * (r_n + r_s)).max(0.0),
                            (g_c + 0.5 * (b_w + b_e)).max(0.0),
                        )
                    }
                    _ => {
                        // B pikseli: R çapraz komşulardan (R - G) farkı ile bulunur
                        let d_nw = sample_clamped(&eq_raw, width, height, xi - 1, yi - 1)
                            - sample_clamped(&g_plane, width, height, xi - 1, yi - 1);
                        let d_ne = sample_clamped(&eq_raw, width, height, xi + 1, yi - 1)
                            - sample_clamped(&g_plane, width, height, xi + 1, yi - 1);
                        let d_sw = sample_clamped(&eq_raw, width, height, xi - 1, yi + 1)
                            - sample_clamped(&g_plane, width, height, xi - 1, yi + 1);
                        let d_se = sample_clamped(&eq_raw, width, height, xi + 1, yi + 1)
                            - sample_clamped(&g_plane, width, height, xi + 1, yi + 1);

                        let grad_d1 = (d_nw - d_se).abs();
                        let grad_d2 = (d_ne - d_sw).abs();
                        let w1 = 1.0 / (grad_d1 * grad_d1 + 1e-5);
                        let w2 = 1.0 / (grad_d2 * grad_d2 + 1e-5);
                        let r_diff = (0.5 * (d_nw + d_se) * w1 + 0.5 * (d_ne + d_sw) * w2) / (w1 + w2);
                        ((g_c + r_diff).max(0.0), raw_c)
                    }
                };

                out_row[x] = RgbPixel {
                    r: r_val,
                    g: g_c,
                    b: b_val,
                };
            }
        });

    rgb
}
