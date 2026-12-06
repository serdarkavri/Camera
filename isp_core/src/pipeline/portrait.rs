use super::perf::{fast_exp_neg, get_isp_pool};
use rayon::prelude::*;

/// Kenar duyarlı (Color-Edge Guided) ve Ön Plan Ayrıştırmalı Optik Bokeh Motoru:
/// - Odak merkezindeki nesnenin/yüzün renk ve kenar sınırlarını analiz ederek maskeyi nesneye oturtur.
/// - Arka plan bulanıklaştırılırken keskin ön plan pikselleri ağırlık dışı bırakılır ->
///   7049.jpg'deki gibi siyah kilit/omuz çevresinde beyaz/gri hale (halo) ASLA oluşmaz.
pub fn apply_edge_aware_portrait_bokeh(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    focus_cx: f32,
    focus_cy: f32,
    focus_rx: f32,
    focus_ry: f32,
    blur_strength: f32,
) -> bool {
    let pixels = width * height;
    if width < 32 || height < 32 || rgba.len() < pixels * 4 {
        return false;
    }

    let rx = focus_rx.max(width as f32 * 0.14);
    let ry = focus_ry.max(height as f32 * 0.14);
    let strength = blur_strength.clamp(0.25, 1.0);

    get_isp_pool().install(|| {
        // 1. Odak çekirdeğindeki ortalama ön plan rengini ölç (nesne kenarlarına yapışma için)
        let (sum_r, sum_g, sum_b, cnt) = (0..height)
            .into_par_iter()
            .step_by(4)
            .fold(
                || (0.0f64, 0.0f64, 0.0f64, 0u64),
                |(sr, sg, sb, c), y| {
                    let dy = (y as f32 - focus_cy) / (ry * 0.55);
                    if dy * dy > 1.0 {
                        return (sr, sg, sb, c);
                    }
                    let mut lr = 0.0f64;
                    let mut lg = 0.0f64;
                    let mut lb = 0.0f64;
                    let mut lc = 0u64;
                    let mut x = 0usize;
                    while x < width {
                        let dx = (x as f32 - focus_cx) / (rx * 0.55);
                        if dx * dx + dy * dy <= 1.0 {
                            let i = (y * width + x) * 4;
                            lr += rgba[i] as f64;
                            lg += rgba[i + 1] as f64;
                            lb += rgba[i + 2] as f64;
                            lc += 1;
                        }
                        x += 4;
                    }
                    (sr + lr, sg + lg, sb + lb, c + lc)
                },
            )
            .reduce(|| (0.0, 0.0, 0.0, 0), |a, b| (a.0 + b.0, a.1 + b.1, a.2 + b.2, a.3 + b.3));

        let fg_r = if cnt > 0 { (sum_r / cnt as f64) as f32 } else { 128.0 };
        let fg_g = if cnt > 0 { (sum_g / cnt as f64) as f32 } else { 128.0 };
        let fg_b = if cnt > 0 { (sum_b / cnt as f64) as f32 } else { 128.0 };

        // 2. 1/4 ölçekli çalışma tamponu (dairesel bokeh + ön plan hariç tutma için çok hızlı ve pürüzsüz)
        let sw = (width / 4).max(32);
        let sh = (height / 4).max(32);
        let s_cx = focus_cx * (sw as f32 / width as f32);
        let s_cy = focus_cy * (sh as f32 / height as f32);
        let s_rx = rx * (sw as f32 / width as f32);
        let s_ry = ry * (sh as f32 / height as f32);

        let mut small_rgb = vec![0.0f32; sw * sh * 3];
        let mut small_fg = vec![0.0f32; sw * sh];

        small_rgb
            .par_chunks_mut(sw * 3)
            .zip(small_fg.par_chunks_mut(sw))
            .enumerate()
            .for_each(|(sy, (rgb_row, fg_row))| {
                let y0 = (sy * 4).min(height - 1);
                let y1 = (y0 + 3).min(height - 1);
                for sx in 0..sw {
                    let x0 = (sx * 4).min(width - 1);
                    let x1 = (x0 + 3).min(width - 1);
                    let mut ar = 0.0f32;
                    let mut ag = 0.0f32;
                    let mut ab = 0.0f32;
                    let mut n = 0.0f32;
                    for yy in [y0, y1] {
                        for xx in [x0, x1] {
                            let i = (yy * width + xx) * 4;
                            ar += rgba[i] as f32;
                            ag += rgba[i + 1] as f32;
                            ab += rgba[i + 2] as f32;
                            n += 1.0;
                        }
                    }
                    ar /= n;
                    ag /= n;
                    ab /= n;
                    rgb_row[sx * 3] = ar;
                    rgb_row[sx * 3 + 1] = ag;
                    rgb_row[sx * 3 + 2] = ab;

                    // Geometrik mesafe + ön plan renk benzerliği ile kenara oturan maske
                    let dx = (sx as f32 - s_cx) / s_rx;
                    let dy = (sy as f32 - s_cy) / s_ry;
                    let dist = (dx * dx + dy * dy).sqrt();

                    let color_d = ((ar - fg_r).powi(2) + (ag - fg_g).powi(2) + (ab - fg_b).powi(2)).sqrt() / 255.0;
                    let color_sim = fast_exp_neg(color_d * color_d * 6.5);

                    let alpha = if dist < 0.62 {
                        1.0
                    } else if dist < 1.38 {
                        let t = (dist - 0.62) / 0.76;
                        let geo = 1.0 - t * t * (3.0 - 2.0 * t);
                        // Ön plan rengine benzeyen nesne kenarlarını koru, arka planı hızla bırak
                        (geo * (0.55 + 0.65 * color_sim)).clamp(0.0, 1.0)
                    } else {
                        0.0
                    };
                    fg_row[sx] = alpha;
                }
            });

        // 3. Ön Plan Hariç Tutmalı (Halo-Free) Dairesel Optik Bokeh Konvolüsyonu (1/4 ölçekte)
        let bokeh_rad = ((sw.max(sh) as f32 * 0.022 * strength) as isize).clamp(4, 14);
        let mut bokeh_small = vec![0.0f32; sw * sh * 3];

        bokeh_small
            .par_chunks_mut(sw * 3)
            .enumerate()
            .for_each(|(sy, dst_row)| {
                for sx in 0..sw {
                    let mut wr = 0.0f32;
                    let mut wg = 0.0f32;
                    let mut wb = 0.0f32;
                    let mut wsum = 0.0f32;

                    let r2_max = (bokeh_rad * bokeh_rad) as f32;
                    let step = if bokeh_rad > 8 { 2isize } else { 1isize };
                    let mut ky = -bokeh_rad;
                    while ky <= bokeh_rad {
                        let ny = (sy as isize + ky).clamp(0, (sh - 1) as isize) as usize;
                        let mut kx = -bokeh_rad;
                        while kx <= bokeh_rad {
                            let d2 = (kx * kx + ky * ky) as f32;
                            if d2 <= r2_max {
                                let nx = (sx as isize + kx).clamp(0, (sw - 1) as isize) as usize;
                                let n_idx = ny * sw + nx;
                                // KRİTİK: Keskin ön plan piksellerini arka plan bokeh hesabından çıkar (HALO YOK!)
                                let bg_w = (1.0 - small_fg[n_idx]).max(0.03);
                                let ri = n_idx * 3;
                                let pr = small_rgb[ri];
                                let pg = small_rgb[ri + 1];
                                let pb = small_rgb[ri + 2];
                                // Parlak ışık noktalarına hafif optik bokeh parıltısı (specular highlight boost)
                                let luma = (pr + pg + pb) * (1.0 / 765.0);
                                let spec_w = bg_w * (1.0 + luma * luma * 0.9);

                                wr += pr * spec_w;
                                wg += pg * spec_w;
                                wb += pb * spec_w;
                                wsum += spec_w;
                            }
                            kx += step;
                        }
                        ky += step;
                    }

                    let inv = 1.0 / wsum.max(1e-5);
                    dst_row[sx * 3] = wr * inv;
                    dst_row[sx * 3 + 1] = wg * inv;
                    dst_row[sx * 3 + 2] = wb * inv;
                }
            });

        // 4. Tam çözünürlükte kenar-bilinçli bilineer birleştirme
        let sx_scale = (sw - 1) as f32 / (width - 1).max(1) as f32;
        let sy_scale = (sh - 1) as f32 / (height - 1).max(1) as f32;

        rgba.par_chunks_mut(width * 4)
            .enumerate()
            .for_each(|(y, row)| {
                let fy = y as f32 * sy_scale;
                let y0 = (fy.floor() as usize).min(sh - 1);
                let y1 = (y0 + 1).min(sh - 1);
                let ty = fy - y0 as f32;

                for x in 0..width {
                    let fx = x as f32 * sx_scale;
                    let x0 = (fx.floor() as usize).min(sw - 1);
                    let x1 = (x0 + 1).min(sw - 1);
                    let tx = fx - x0 as f32;

                    let w00 = (1.0 - tx) * (1.0 - ty);
                    let w10 = tx * (1.0 - ty);
                    let w01 = (1.0 - tx) * ty;
                    let w11 = tx * ty;

                    let i00 = y0 * sw + x0;
                    let i10 = y0 * sw + x1;
                    let i01 = y1 * sw + x0;
                    let i11 = y1 * sw + x1;

                    let sharp_r = row[x * 4] as f32;
                    let sharp_g = row[x * 4 + 1] as f32;
                    let sharp_b = row[x * 4 + 2] as f32;

                    // Tam çözünürlük kenar düzeltmesi: gerçek pikselin ön plan rengine yakınlığına göre maskeyi keskinleştir
                    let base_fg = small_fg[i00] * w00 + small_fg[i10] * w10 + small_fg[i01] * w01 + small_fg[i11] * w11;
                    let fg_alpha = if base_fg > 0.88 {
                        1.0
                    } else if base_fg < 0.06 {
                        0.0
                    } else {
                        let cd = ((sharp_r - fg_r).powi(2) + (sharp_g - fg_g).powi(2) + (sharp_b - fg_b).powi(2)).sqrt() / 255.0;
                        let refine = fast_exp_neg(cd * cd * 5.0);
                        (base_fg * (0.68 + 0.55 * refine)).clamp(0.0, 1.0)
                    };

                    if fg_alpha >= 0.995 {
                        continue;
                    }

                    let br = bokeh_small[i00 * 3] * w00
                        + bokeh_small[i10 * 3] * w10
                        + bokeh_small[i01 * 3] * w01
                        + bokeh_small[i11 * 3] * w11;
                    let bg = bokeh_small[i00 * 3 + 1] * w00
                        + bokeh_small[i10 * 3 + 1] * w10
                        + bokeh_small[i01 * 3 + 1] * w01
                        + bokeh_small[i11 * 3 + 1] * w11;
                    let bb = bokeh_small[i00 * 3 + 2] * w00
                        + bokeh_small[i10 * 3 + 2] * w10
                        + bokeh_small[i01 * 3 + 2] * w01
                        + bokeh_small[i11 * 3 + 2] * w11;

                    let bg_alpha = 1.0 - fg_alpha;
                    row[x * 4] = (sharp_r * fg_alpha + br * bg_alpha).clamp(0.0, 255.0) as u8;
                    row[x * 4 + 1] = (sharp_g * fg_alpha + bg * bg_alpha).clamp(0.0, 255.0) as u8;
                    row[x * 4 + 2] = (sharp_b * fg_alpha + bb * bg_alpha).clamp(0.0, 255.0) as u8;
                }
            });
    });

    true
}

/// 3x / 5x Telefoto lenslerdeki düşük ışık sisini (haze) ve yumuşaklığı gideren
/// çok hızlı yerel kontrast + kenar korumalı optik mikro-netleştirme filtresi.
pub fn enhance_telephoto_clarity(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    strength: f32,
) -> bool {
    let pixels = width * height;
    if width < 16 || height < 16 || rgba.len() < pixels * 4 {
        return false;
    }

    let s = strength.clamp(0.1, 1.0);

    get_isp_pool().install(|| {
        // Sadece parlaklık (Y) kanalı kopyası (~12MB, çok düşük bellek)
        let luma: Vec<f32> = rgba
            .par_chunks_exact(4)
            .map(|p| 0.2126 * p[0] as f32 + 0.7152 * p[1] as f32 + 0.0722 * p[2] as f32)
            .collect();

        rgba.par_chunks_mut(width * 4)
            .enumerate()
            .for_each(|(y, row)| {
                if y < 2 || y >= height - 2 {
                    return;
                }
                for x in 2..(width - 2) {
                    let idx = y * width + x;
                    let yc = luma[idx];

                    // 3x3 ince keskinlik + 5x5 yerel kontrast (haze temizleme)
                    let blur_fine = 0.25 * (luma[idx - 1] + luma[idx + 1] + luma[idx - width] + luma[idx + width]);
                    let blur_wide = 0.25 * (luma[idx - 2] + luma[idx + 2] + luma[idx - width * 2] + luma[idx + width * 2]);

                    let fine_detail = yc - blur_fine;
                    let local_contrast = yc - blur_wide;

                    let mut delta = 0.0f32;
                    if fine_detail.abs() > 2.2 {
                        delta += (fine_detail * 0.58 * s).clamp(-22.0, 22.0);
                    }
                    if local_contrast.abs() > 4.0 {
                        delta += (local_contrast * 0.22 * s).clamp(-14.0, 14.0);
                    }

                    // Hafif dehaze (puslu gri siyah tabanını temizle)
                    let dehaze_bias = if yc < 32.0 { -2.5 * s * (1.0 - yc / 32.0) } else { 0.0 };
                    let target_y = (yc + delta + dehaze_bias).clamp(0.0, 255.0);

                    if yc > 1.0 {
                        let scale = (target_y / yc).clamp(0.72, 1.38);
                        row[x * 4] = (row[x * 4] as f32 * scale).clamp(0.0, 255.0) as u8;
                        row[x * 4 + 1] = (row[x * 4 + 1] as f32 * scale).clamp(0.0, 255.0) as u8;
                        row[x * 4 + 2] = (row[x * 4 + 2] as f32 * scale).clamp(0.0, 255.0) as u8;
                    }
                }
            });
    });

    true
}
