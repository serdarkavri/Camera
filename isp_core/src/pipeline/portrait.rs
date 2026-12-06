use super::perf::{fast_exp_neg, get_isp_pool, lin_to_srgb_u8, linear_to_srgb_lut, srgb_to_linear_lut};
use rayon::prelude::*;

fn box_blur_plane(src: &[f32], w: usize, h: usize, radius: usize) -> Vec<f32> {
    let r = radius.max(1) as isize;
    let mut tmp = vec![0.0f32; w * h];
    let mut dst = vec![0.0f32; w * h];

    tmp.par_chunks_mut(w).enumerate().for_each(|(y, out_row)| {
        let in_row = &src[y * w..(y + 1) * w];
        for x in 0..w {
            let mut sum = 0.0f32;
            let mut cnt = 0.0f32;
            for k in -r..=r {
                let nx = (x as isize + k).clamp(0, (w - 1) as isize) as usize;
                sum += in_row[nx];
                cnt += 1.0;
            }
            out_row[x] = sum / cnt;
        }
    });

    dst.par_chunks_mut(w).enumerate().for_each(|(y, out_row)| {
        for x in 0..w {
            let mut sum = 0.0f32;
            let mut cnt = 0.0f32;
            for k in -r..=r {
                let ny = (y as isize + k).clamp(0, (h - 1) as isize) as usize;
                sum += tmp[ny * w + x];
                cnt += 1.0;
            }
            out_row[x] = sum / cnt;
        }
    });

    dst
}

/// He et al. Hızlı Kenar Korumalı Guided Filter (O(N)):
/// Maskeyi gerçek görüntüdeki saç, kulak, omuz ve yelek kenarlarına piksel keskinliğinde kilitler!
fn guided_filter_matte(guide: &[f32], matte: &[f32], w: usize, h: usize, radius: usize, eps: f32) -> Vec<f32> {
    let mean_i = box_blur_plane(guide, w, h, radius);
    let mean_p = box_blur_plane(matte, w, h, radius);

    let mut ii = vec![0.0f32; w * h];
    let mut ip = vec![0.0f32; w * h];
    ii.par_iter_mut()
        .zip(ip.par_iter_mut())
        .enumerate()
        .for_each(|(k, (o_ii, o_ip))| {
            *o_ii = guide[k] * guide[k];
            *o_ip = guide[k] * matte[k];
        });

    let corr_ii = box_blur_plane(&ii, w, h, radius);
    let corr_ip = box_blur_plane(&ip, w, h, radius);

    let mut a = vec![0.0f32; w * h];
    let mut b = vec![0.0f32; w * h];
    a.par_iter_mut()
        .zip(b.par_iter_mut())
        .enumerate()
        .for_each(|(k, (oa, ob))| {
            let var_i = (corr_ii[k] - mean_i[k] * mean_i[k]).max(0.0);
            let cov_ip = corr_ip[k] - mean_i[k] * mean_p[k];
            let ak = cov_ip / (var_i + eps);
            *oa = ak;
            *ob = mean_p[k] - ak * mean_i[k];
        });

    let mean_a = box_blur_plane(&a, w, h, radius);
    let mean_b = box_blur_plane(&b, w, h, radius);

    let mut out = vec![0.0f32; w * h];
    out.par_iter_mut().enumerate().for_each(|(k, o)| {
        *o = (mean_a[k] * guide[k] + mean_b[k]).clamp(0.0, 1.0);
    });
    out
}

#[inline(always)]
fn min_color_dist2(r: f32, g: f32, b: f32, palette: &[[f32; 3]]) -> f32 {
    let mut best = f32::MAX;
    for c in palette {
        let dr = r - c[0];
        let dg = g - c[1];
        let db = b - c[2];
        let d2 = dr * dr + dg * dg + db * db;
        if d2 < best {
            best = d2;
        }
    }
    best
}

/// Stabil ve Gerçekçi Portre Bokeh Motoru (v2.0):
/// - İnsan yüzü tespit edildiğinde (has_face=true) gerçek Baş + Boyun + Omuz + Gövde anatomik modeli
///   kullanır: Başın hemen üstündeki/arkasındaki arka plan (ör. damacana, kağıtlar) yumuşakça bulanıklaşırken,
///   omuzlar, kollar, yelek ve alt gövde KESİNLİKLE keskin kalır!
/// - Çoklu ön plan/arka plan renk paleti + bilateral kenar yayılımı + Guided Filter ile maskeyi
///   gerçek nesne sınırlarına kilitler.
/// - Ön plan pikselleri arka plan bokeh konvolüsyonundan çıkarıldığı için HALE (halo) oluşmaz.
pub fn apply_edge_aware_portrait_bokeh(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    focus_cx: f32,
    focus_cy: f32,
    focus_rx: f32,
    focus_ry: f32,
    has_face: bool,
    eye_dist_px: f32,
    blur_strength: f32,
) -> bool {
    let pixels = width * height;
    if width < 32 || height < 32 || rgba.len() < pixels * 4 {
        return false;
    }

    let strength = blur_strength.clamp(0.25, 0.90);

    get_isp_pool().install(|| {
        // 1/4 çalışma çözünürlüğü (ör. 750x1000 — hem yüksek kenar kalitesi hem hızlı işlem)
        let sw = (width / 4).max(48);
        let sh = (height / 4).max(48);
        let sx_f = sw as f32 / width as f32;
        let sy_f = sh as f32 / height as f32;

        let s_cx = focus_cx * sx_f;
        let s_cy = focus_cy * sy_f;
        let s_eye = (eye_dist_px * sx_f).max(sw as f32 * 0.055);
        let s_rx = (focus_rx * sx_f).max(sw as f32 * 0.14);
        let s_ry = (focus_ry * sy_f).max(sh as f32 * 0.14);

        let mut small_rgb = vec![0.0f32; sw * sh * 3];
        let mut small_luma = vec![0.0f32; sw * sh];

        small_rgb
            .par_chunks_mut(sw * 3)
            .zip(small_luma.par_chunks_mut(sw))
            .enumerate()
            .for_each(|(sy, (rgb_row, l_row))| {
                let y0 = (sy * 4).min(height - 1);
                let y1 = (y0 + 3).min(height - 1);
                for sx in 0..sw {
                    let x0 = (sx * 4).min(width - 1);
                    let x1 = (x0 + 3).min(width - 1);
                    let mut ar = 0.0f32;
                    let mut ag = 0.0f32;
                    let mut ab = 0.0f32;
                    for yy in [y0, y1] {
                        for xx in [x0, x1] {
                            let i = (yy * width + xx) * 4;
                            ar += rgba[i] as f32;
                            ag += rgba[i + 1] as f32;
                            ab += rgba[i + 2] as f32;
                        }
                    }
                    ar *= 0.25;
                    ag *= 0.25;
                    ab *= 0.25;
                    rgb_row[sx * 3] = ar;
                    rgb_row[sx * 3 + 1] = ag;
                    rgb_row[sx * 3 + 2] = ab;
                    l_row[sx] = (0.2126 * ar + 0.7152 * ag + 0.0722 * ab) / 255.0;
                }
            });

        // 1. Anatomik Baş + Boyun + Omuz + Gövde Ön Önceliği (veya Nesne Önceliği)
        let mut prior = vec![0.0f32; sw * sh];
        let mut fg_palette: Vec<[f32; 3]> = Vec::with_capacity(64);
        let mut bg_palette: Vec<[f32; 3]> = Vec::with_capacity(64);

        // Yüz/vücut geometrisi (focus_cx, focus_cy = gözler arası orta nokta!)
        let head_top = s_cy - s_eye * 1.48;
        let head_bottom = s_cy + s_eye * 1.42;
        let head_center_y = s_cy + s_eye * 0.05;
        let head_rx = s_eye * 1.24;
        let head_ry = s_eye * 1.52;
        let neck_y = s_cy + s_eye * 1.35;

        prior.par_chunks_mut(sw).enumerate().for_each(|(sy, row)| {
            let fy = sy as f32;
            for sx in 0..sw {
                let fx = sx as f32;
                let p = if has_face {
                    // A) Baş elipsi (saç tepesinden çeneye, kulaklar dahil — başın üstü kesin 0!)
                    let hdx = (fx - s_cx) / head_rx;
                    let hdy = (fy - head_center_y) / head_ry;
                    let h_dist = (hdx * hdx + hdy * hdy).sqrt();
                    let head_p = if fy < head_top - s_eye * 0.15 {
                        0.0
                    } else if h_dist <= 0.92 {
                        1.0
                    } else if h_dist <= 1.18 {
                        1.0 - (h_dist - 0.92) / 0.26
                    } else {
                        0.0
                    };

                    // B) Boyun + Omuzlar + Gövde + Kollar (çenenin altından kadrajın altına kadar keskin!)
                    let torso_p = if fy >= neck_y {
                        let down = (fy - neck_y) / (s_eye * 2.1).max(1.0);
                        // Omuzlar çene altında hızla genişler (1.2x -> 4.2x eyeDist), aşağı indikçe kolları kapsar
                        let half_w = s_eye * (1.15 + 3.10 * down.clamp(0.0, 1.0).powf(0.62) + 0.55 * (down - 1.0).max(0.0).min(1.5));
                        let rel_x = (fx - s_cx).abs() / half_w.max(1.0);
                        if rel_x <= 0.85 {
                            0.98
                        } else if rel_x <= 1.22 {
                            0.98 * (1.0 - (rel_x - 0.85) / 0.37)
                        } else {
                            0.0
                        }
                    } else {
                        0.0
                    };

                    head_p.max(torso_p)
                } else {
                    // Nesne portresi (dokunulan nokta merkezli yumuşak elips)
                    let dx = (fx - s_cx) / s_rx;
                    let dy = (fy - s_cy) / s_ry;
                    let d = (dx * dx + dy * dy).sqrt();
                    if d <= 0.72 {
                        1.0
                    } else if d <= 1.28 {
                        1.0 - (d - 0.72) / 0.56
                    } else {
                        0.0
                    }
                };
                row[sx] = p;
            }
        });

        // 2. Çoklu renk örnekleri topla (Ön plan: yüz + göğüs/yelek + omuzlar; Arka plan: üst + yan duvarlar)
        let stride_y = (sh / 24).max(2);
        let stride_x = (sw / 24).max(2);
        let mut sy = 2;
        while sy < sh - 2 {
            let mut sx = 2;
            while sx < sw - 2 {
                let idx = sy * sw + sx;
                let pr = prior[idx];
                let c = [small_rgb[idx * 3] / 255.0, small_rgb[idx * 3 + 1] / 255.0, small_rgb[idx * 3 + 2] / 255.0];
                if pr > 0.92 && fg_palette.len() < 48 {
                    fg_palette.push(c);
                } else if pr < 0.03 && bg_palette.len() < 48 {
                    bg_palette.push(c);
                }
                sx += stride_x;
            }
            sy += stride_y;
        }

        // 3. Sınır bölgesinde (0.05..0.95) renk benzerliği ile omuz/kol/saç sınırlarını kesinleştir
        let mut raw_matte = prior.clone();
        if !fg_palette.is_empty() && !bg_palette.is_empty() {
            raw_matte.par_chunks_mut(sw).enumerate().for_each(|(sy, row)| {
                let fy = sy as f32;
                for sx in 0..sw {
                    let idx = sy * sw + sx;
                    let pr = prior[idx];

                    // Başın üstündeki alan kesin arka plan olarak korunur (damacana/duvar keskin kalmaz!)
                    if has_face && fy < head_top - s_eye * 0.25 {
                        row[sx] = 0.0;
                        continue;
                    }

                    // Kesin ön plan çekirdeği (yüz ve göğüs ortası) asla bulanıklaşmaz
                    if pr > 0.95 {
                        row[sx] = 1.0;
                        continue;
                    }

                    let r = small_rgb[idx * 3] / 255.0;
                    let g = small_rgb[idx * 3 + 1] / 255.0;
                    let b = small_rgb[idx * 3 + 2] / 255.0;

                    let d_fg = min_color_dist2(r, g, b, &fg_palette);
                    let d_bg = min_color_dist2(r, g, b, &bg_palette);
                    let color_fg_prob = d_bg / (d_fg + d_bg + 1e-4);

                    if pr > 0.02 {
                        // Geçiş kuşağında geometrik öncelik + renk kanıtı birleşimi
                        row[sx] = (pr * 0.62 + color_fg_prob * 0.38).clamp(0.0, 1.0);
                    } else if has_face && fy > neck_y + s_eye * 0.4 && color_fg_prob > 0.78 && d_fg < 0.025 {
                        // Omuz dışına taşan kol/el/yelek parçasını kurtar!
                        row[sx] = ((color_fg_prob - 0.65) * 2.5).clamp(0.0, 0.92);
                    } else {
                        row[sx] = 0.0;
                    }
                }
            });
        }

        // 4. Edge-Aware Guided Filter: Maskeyi gerçek saç/kulak/omuz/kıyafet kenarlarına oturt
        let refined = guided_filter_matte(&small_luma, &raw_matte, sw, sh, 4, 0.004);
        // Yumuşak S-kontrast ile temiz ayrım sağla, yüz/göğüs çekirdeğini %100 kilitle
        let small_fg: Vec<f32> = refined
            .par_iter()
            .zip(prior.par_iter())
            .map(|(&m, &p)| {
                if p > 0.95 {
                    1.0
                } else if m > 0.68 {
                    let t = ((m - 0.68) / 0.32).clamp(0.0, 1.0);
                    0.75 + 0.25 * t
                } else if m < 0.22 {
                    0.0
                } else {
                    let t = (m - 0.22) / 0.46;
                    0.75 * t * t * (3.0 - 2.0 * t)
                }
            })
            .collect();

        // 5. Halo'suz Gerçekçi DSLR f/2.0 Dairesel Optik Bokeh Konvolüsyonu
        let bokeh_rad = ((sw.max(sh) as f32 * 0.017 * strength) as isize).clamp(3, 11);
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
                    let step = if bokeh_rad > 7 { 2isize } else { 1isize };
                    let mut ky = -bokeh_rad;
                    while ky <= bokeh_rad {
                        let ny = (sy as isize + ky).clamp(0, (sh - 1) as isize) as usize;
                        let mut kx = -bokeh_rad;
                        while kx <= bokeh_rad {
                            let d2 = (kx * kx + ky * ky) as f32;
                            if d2 <= r2_max {
                                let nx = (sx as isize + kx).clamp(0, (sw - 1) as isize) as usize;
                                let n_idx = ny * sw + nx;
                                // Ön plan piksellerini arka plan bulanıklığından kesin olarak çıkar -> HALO SIFIR!
                                let bg_w = (1.0 - small_fg[n_idx]).powi(2).max(0.015);
                                let ri = n_idx * 3;
                                let pr = small_rgb[ri];
                                let pg = small_rgb[ri + 1];
                                let pb = small_rgb[ri + 2];
                                let luma = (pr + pg + pb) * (1.0 / 765.0);
                                let spec_w = bg_w * (1.0 + luma * luma * 0.65);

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

        // 6. Tam çözünürlükte pürüzsüz birleştirme + ön planda doğal dinamik aralık / cilt netliği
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

                    let fg_alpha = (small_fg[i00] * w00
                        + small_fg[i10] * w10
                        + small_fg[i01] * w01
                        + small_fg[i11] * w11)
                        .clamp(0.0, 1.0);

                    if fg_alpha >= 0.995 {
                        continue;
                    }

                    let sharp_r = row[x * 4] as f32;
                    let sharp_g = row[x * 4 + 1] as f32;
                    let sharp_b = row[x * 4 + 2] as f32;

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

/// Standart Fotoğraf ve Telefoto (2x/3x/5x) Dinamik Aralık & Optik Netlik Motoru:
/// - Yüksek ISO/telefoto kumlanmasını önce kenar korumalı YCbCr ile temizler (cildi pütürleştirmez).
/// - Lineer uzayda yerel gölge açma + parlak alan koruması (Dynamic Range) uygular.
/// - Doğal insan gözü tonlarında cam gibi keskinlik verir.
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

    let s = strength.clamp(0.15, 1.0);
    let s2l = srgb_to_linear_lut();
    let l2s = linear_to_srgb_lut();

    get_isp_pool().install(|| {
        // 1. 1/8 ölçekli yerel dinamik aralık haritası
        let bw = (width / 8).max(16);
        let bh = (height / 8).max(16);
        let mut base_y = vec![0.0f32; bw * bh];
        base_y.par_chunks_mut(bw).enumerate().for_each(|(by, row)| {
            let sy = (by * 8).min(height - 1);
            for bx in 0..bw {
                let sx = (bx * 8).min(width - 1);
                let i = (sy * width + sx) * 4;
                row[bx] = 0.2126 * s2l[rgba[i] as usize]
                    + 0.7152 * s2l[rgba[i + 1] as usize]
                    + 0.0722 * s2l[rgba[i + 2] as usize];
            }
        });
        let smooth_base = box_blur_plane(&base_y, bw, bh, 4);

        // 2. Dinamik aralık optimizasyonu (gölge açma + parlama koruma)
        let bx_scale = (bw - 1) as f32 / (width - 1).max(1) as f32;
        let by_scale = (bh - 1) as f32 / (height - 1).max(1) as f32;

        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, row)| {
            let fy = y as f32 * by_scale;
            let y0 = (fy.floor() as usize).min(bh - 1);
            let y1 = (y0 + 1).min(bh - 1);
            let ty = fy - y0 as f32;

            for x in 0..width {
                let fx = x as f32 * bx_scale;
                let x0 = (fx.floor() as usize).min(bw - 1);
                let x1 = (x0 + 1).min(bw - 1);
                let tx = fx - x0 as f32;

                let local_y = smooth_base[y0 * bw + x0] * (1.0 - tx) * (1.0 - ty)
                    + smooth_base[y0 * bw + x1] * tx * (1.0 - ty)
                    + smooth_base[y1 * bw + x0] * (1.0 - tx) * ty
                    + smooth_base[y1 * bw + x1] * tx * ty;

                let lr = s2l[row[x * 4] as usize];
                let lg = s2l[row[x * 4 + 1] as usize];
                let lb = s2l[row[x * 4 + 2] as usize];
                let yv = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;

                let dr_gain = if yv < 0.008 {
                    0.94
                } else if local_y < 0.20 {
                    1.0 + 0.16 * s * ((0.20 - local_y) / 0.20)
                } else if local_y > 0.55 {
                    1.0 - 0.14 * s * ((local_y - 0.55) / 0.45).clamp(0.0, 1.0)
                } else {
                    1.0
                };

                // Yumuşak highlight roll-off
                let y_adj = yv * dr_gain;
                let y_out = if y_adj > 0.65 {
                    0.65 + (y_adj - 0.65) / (1.0 + (y_adj - 0.65) * 0.85)
                } else {
                    y_adj
                };
                let sc = if yv > 1e-5 { y_out / yv } else { 1.0 };

                row[x * 4] = lin_to_srgb_u8(lr * sc, l2s);
                row[x * 4 + 1] = lin_to_srgb_u8(lg * sc, l2s);
                row[x * 4 + 2] = lin_to_srgb_u8(lb * sc, l2s);
            }
        });

        // 3. YCbCr gürültü temizliği + kenar korumalı optik mikro-netlik (cilt kumlanmasını artırmaz!)
        let src_copy = rgba.to_vec();
        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, row)| {
            if y < 2 || y >= height - 2 {
                return;
            }
            for x in 2..(width - 2) {
                let ci = (y * width + x) * 4;
                let r0 = src_copy[ci] as f32;
                let g0 = src_copy[ci + 1] as f32;
                let b0 = src_copy[ci + 2] as f32;
                let yc = 0.2126 * r0 + 0.7152 * g0 + 0.0722 * b0;
                let cbc = (b0 - yc) * 0.5389;
                let crc = (r0 - yc) * 0.6350;

                // 3x3 bilateral Luma + 5x5 Chroma temizliği
                let mut wy_sum = 1.0f32;
                let mut acc_y = yc;
                for (oy, ox) in [(-1, 0), (1, 0), (0, -1), (0, 1), (-1, -1), (-1, 1), (1, -1), (1, 1)] {
                    let ni = (((y as isize + oy) as usize) * width + ((x as isize + ox) as usize)) * 4;
                    let ny = 0.2126 * src_copy[ni] as f32
                        + 0.7152 * src_copy[ni + 1] as f32
                        + 0.0722 * src_copy[ni + 2] as f32;
                    let dy = (ny - yc) * 0.14;
                    let w = fast_exp_neg(dy * dy);
                    acc_y += ny * w;
                    wy_sum += w;
                }
                let smooth_y = acc_y / wy_sum;

                let mut wc_sum = 1.0f32;
                let mut acc_cb = cbc;
                let mut acc_cr = crc;
                for (oy, ox) in [(-2, 0), (2, 0), (0, -2), (0, 2), (-1, -1), (1, 1), (-1, 1), (1, -1)] {
                    let ni = (((y as isize + oy) as usize) * width + ((x as isize + ox) as usize)) * 4;
                    let nr = src_copy[ni] as f32;
                    let ng = src_copy[ni + 1] as f32;
                    let nb = src_copy[ni + 2] as f32;
                    let ny = 0.2126 * nr + 0.7152 * ng + 0.0722 * nb;
                    let dy = (ny - yc) * 0.05;
                    let wc = fast_exp_neg(dy * dy);
                    acc_cb += (nb - ny) * 0.5389 * wc;
                    acc_cr += (nr - ny) * 0.6350 * wc;
                    wc_sum += wc;
                }
                let clean_cb = acc_cb / wc_sum;
                let clean_cr = acc_cr / wc_sum;

                // Sadece gerçek kenarlarda (>3.5) keskinlik ver; küçük kumlanmayı yumuşat!
                let detail = yc - smooth_y;
                let out_y = if detail.abs() > 3.6 {
                    (yc + (detail * 0.42 * s).clamp(-16.0, 16.0)).clamp(0.0, 255.0)
                } else {
                    (yc * 0.68 + smooth_y * 0.32).clamp(0.0, 255.0)
                };

                let fr = (out_y + 1.5748 * clean_cr).clamp(0.0, 255.0) as u8;
                let fb = (out_y + 1.8556 * clean_cb).clamp(0.0, 255.0) as u8;
                let fg = ((out_y - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152)
                    .clamp(0.0, 255.0) as u8;

                row[x * 4] = fr;
                row[x * 4 + 1] = fg;
                row[x * 4 + 2] = fb;
            }
        });
    });

    true
}
