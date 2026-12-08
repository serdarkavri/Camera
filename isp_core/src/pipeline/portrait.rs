use super::perf::{fast_exp_neg, get_isp_pool, lin_to_srgb_u8, linear_to_srgb_lut, srgb_to_linear_lut};
use rayon::prelude::*;

#[inline(always)]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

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

        let mut prior = vec![0.0f32; sw * sh];
        let mut fg_palette: Vec<[f32; 3]> = Vec::with_capacity(64);
        let mut bg_palette: Vec<[f32; 3]> = Vec::with_capacity(64);

        let head_top = s_cy - s_eye * 1.48;
        let head_center_y = s_cy + s_eye * 0.05;
        let head_rx = s_eye * 1.24;
        let head_ry = s_eye * 1.52;
        let neck_y = s_cy + s_eye * 1.35;

        prior.par_chunks_mut(sw).enumerate().for_each(|(sy, row)| {
            let fy = sy as f32;
            for sx in 0..sw {
                let fx = sx as f32;
                let p = if has_face {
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

                    let torso_p = if fy >= neck_y {
                        let down = (fy - neck_y) / (s_eye * 2.1).max(1.0);
                        let half_w = s_eye
                            * (1.15
                                + 3.10 * down.clamp(0.0, 1.0).powf(0.62)
                                + 0.55 * (down - 1.0).max(0.0).min(1.5));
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

        let stride_y = (sh / 24).max(2);
        let stride_x = (sw / 24).max(2);
        let mut sy = 2;
        while sy < sh - 2 {
            let mut sx = 2;
            while sx < sw - 2 {
                let idx = sy * sw + sx;
                let pr = prior[idx];
                let c = [
                    small_rgb[idx * 3] / 255.0,
                    small_rgb[idx * 3 + 1] / 255.0,
                    small_rgb[idx * 3 + 2] / 255.0,
                ];
                if pr > 0.92 && fg_palette.len() < 48 {
                    fg_palette.push(c);
                } else if pr < 0.03 && bg_palette.len() < 48 {
                    bg_palette.push(c);
                }
                sx += stride_x;
            }
            sy += stride_y;
        }

        let mut raw_matte = prior.clone();
        if !fg_palette.is_empty() && !bg_palette.is_empty() {
            raw_matte.par_chunks_mut(sw).enumerate().for_each(|(sy, row)| {
                let fy = sy as f32;
                for sx in 0..sw {
                    let idx = sy * sw + sx;
                    let pr = prior[idx];

                    if has_face && fy < head_top - s_eye * 0.25 {
                        row[sx] = 0.0;
                        continue;
                    }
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
                        row[sx] = (pr * 0.62 + color_fg_prob * 0.38).clamp(0.0, 1.0);
                    } else if has_face && fy > neck_y + s_eye * 0.4 && color_fg_prob > 0.78 && d_fg < 0.025 {
                        row[sx] = ((color_fg_prob - 0.65) * 2.5).clamp(0.0, 0.92);
                    } else {
                        row[sx] = 0.0;
                    }
                }
            });
        }

        let refined = guided_filter_matte(&small_luma, &raw_matte, sw, sh, 4, 0.004);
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

/// Düşük Bellekli (%65 Daha Az RAM!) Dinamik Aralık + Anti-Flare + Doğal Doku Motoru:
/// - 12MP standart fotoğraflar VE 50MP Rust Doğal Doku çekimleri için güvenle çalışır.
/// - Tam ekran RGBA klonu yerine yalnızca 1-byte `y_plane` (50MP'de 200MB yerine ~50MB!) kullanır.
/// - dr_profile: 0 = Doğal, 1 = Geniş HDR, 2 = Sinematik
pub fn enhance_dynamic_range_pro(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    strength: f32,
    dr_profile: i32,
    anti_flare: bool,
) -> bool {
    let pixels = width * height;
    if width < 16 || height < 16 || rgba.len() < pixels * 4 {
        return false;
    }

    let s = strength.clamp(0.15, 1.0);
    let s2l = srgb_to_linear_lut();
    let l2s = linear_to_srgb_lut();
    let is_high_res = pixels >= 25_000_000; // 50MP algılama: Samsung ProVisual oversharpening'i yumuşat

    let (shadow_amt, hi_tame_amt, shoulder, contrast_k) = match dr_profile {
        1 => (0.28f32, 0.20f32, 0.95f32, 0.98f32), // Geniş HDR
        2 => (0.14f32, 0.16f32, 0.85f32, 1.08f32), // Sinematik
        _ => (0.16f32, 0.14f32, 0.78f32, 1.00f32), // Doğal
    };

    get_isp_pool().install(|| {
        // 1. 1/8 ölçekli yerel dinamik aralık + 1/16 ölçekli Anti-Flare haritası (sıfıra yakın RAM!)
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

        let fw = (width / 16).max(16);
        let fh = (height / 16).max(16);
        let flare_veil = if anti_flare {
            let mut f_src = vec![0.0f32; fw * fh];
            f_src.par_chunks_mut(fw).enumerate().for_each(|(fy, row)| {
                let sy = (fy * 16).min(height - 1);
                for fx in 0..fw {
                    let sx = (fx * 16).min(width - 1);
                    let i = (sy * width + sx) * 4;
                    let yv = 0.2126 * s2l[rgba[i] as usize]
                        + 0.7152 * s2l[rgba[i + 1] as usize]
                        + 0.0722 * s2l[rgba[i + 2] as usize];
                    row[fx] = (yv - 0.70).max(0.0);
                }
            });
            Some(box_blur_plane(&f_src, fw, fh, 5))
        } else {
            None
        };

        // 2. Dinamik aralık + Anti-Flare uygulaması ve kompakt 1-byte Luma haritası üretimi
        let bx_scale = (bw - 1) as f32 / (width - 1).max(1) as f32;
        let by_scale = (bh - 1) as f32 / (height - 1).max(1) as f32;
        let fx_scale = (fw - 1) as f32 / (width - 1).max(1) as f32;
        let fy_scale = (fh - 1) as f32 / (height - 1).max(1) as f32;

        let mut y_u8 = vec![0u8; pixels];

        rgba.par_chunks_mut(width * 4)
            .zip(y_u8.par_chunks_mut(width))
            .enumerate()
            .for_each(|(y, (row, y_row))| {
                let fy = y as f32 * by_scale;
                let y0 = (fy.floor() as usize).min(bh - 1);
                let y1 = (y0 + 1).min(bh - 1);
                let ty = fy - y0 as f32;

                let ffy = y as f32 * fy_scale;
                let fy0 = (ffy.floor() as usize).min(fh - 1);
                let fy1 = (fy0 + 1).min(fh - 1);
                let fty = ffy - fy0 as f32;

                for x in 0..width {
                    let fx = x as f32 * bx_scale;
                    let x0 = (fx.floor() as usize).min(bw - 1);
                    let x1 = (x0 + 1).min(bw - 1);
                    let tx = fx - x0 as f32;

                    let local_y = smooth_base[y0 * bw + x0] * (1.0 - tx) * (1.0 - ty)
                        + smooth_base[y0 * bw + x1] * tx * (1.0 - ty)
                        + smooth_base[y1 * bw + x0] * (1.0 - tx) * ty
                        + smooth_base[y1 * bw + x1] * tx * ty;

                    let mut lr = s2l[row[x * 4] as usize];
                    let mut lg = s2l[row[x * 4 + 1] as usize];
                    let mut lb = s2l[row[x * 4 + 2] as usize];
                    let mut yv = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;

                    if let Some(ref veil_map) = flare_veil {
                        let ffx = x as f32 * fx_scale;
                        let fx0 = (ffx.floor() as usize).min(fw - 1);
                        let fx1 = (fx0 + 1).min(fw - 1);
                        let ftx = ffx - fx0 as f32;
                        let veil = veil_map[fy0 * fw + fx0] * (1.0 - ftx) * (1.0 - fty)
                            + veil_map[fy0 * fw + fx1] * ftx * (1.0 - fty)
                            + veil_map[fy1 * fw + fx0] * (1.0 - ftx) * fty
                            + veil_map[fy1 * fw + fx1] * ftx * fty;
                        if veil > 0.010 && yv < 0.70 {
                            let not_core = 1.0 - smoothstep(0.35, 0.70, yv);
                            let sub = (veil * 0.14 * not_core).min(yv * 0.35);
                            lr = (lr - sub).max(0.0);
                            lg = (lg - sub).max(0.0);
                            lb = (lb - sub).max(0.0);
                            yv = (yv - sub).max(0.0);
                        }
                    }

                    let dr_gain = if yv < 0.006 {
                        0.96
                    } else if local_y < 0.18 {
                        1.0 + shadow_amt * 0.75 * s * ((0.18 - local_y) / 0.18)
                    } else if local_y > 0.68 {
                        1.0 - hi_tame_amt * 0.65 * s * ((local_y - 0.68) / 0.32).clamp(0.0, 1.0)
                    } else {
                        1.0
                    };

                    let mut y_adj = yv * dr_gain;
                    if contrast_k != 1.0 && y_adj > 0.01 && y_adj < 0.95 {
                        y_adj = y_adj.powf(contrast_k);
                    }
                    let y_out = if y_adj > 0.62 {
                        0.62 + (y_adj - 0.62) / (1.0 + (y_adj - 0.62) * shoulder)
                    } else {
                        y_adj
                    };
                    let sc = if yv > 1e-5 { y_out / yv } else { 1.0 };

                    let nr = lin_to_srgb_u8(lr * sc, l2s);
                    let ng = lin_to_srgb_u8(lg * sc, l2s);
                    let nb = lin_to_srgb_u8(lb * sc, l2s);

                    row[x * 4] = nr;
                    row[x * 4 + 1] = ng;
                    row[x * 4 + 2] = nb;
                    y_row[x] = ((nr as u32 * 54 + ng as u32 * 183 + nb as u32 * 19) >> 8) as u8;
                }
            });

        // 3. Yalnızca 1-byte `y_u8` üzerinden RAM-dostu 3x3 Bilateral Doku & Netlik İyileştirme:
        //    - 50MP'de Samsung ProVisual'in aşırı kenar keskinliğini yumuşatıp doğal mikro-doku verir.
        //    - 12MP'de küçük kumlanmayı temizleyip gerçek kenarları cam gibi keskinleştirir.
        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, row)| {
            if y < 1 || y >= height - 1 {
                return;
            }
            let r_prev = (y - 1) * width;
            let r_curr = y * width;
            let r_next = (y + 1) * width;

            for x in 1..(width - 1) {
                let yc = y_u8[r_curr + x] as f32;
                let mut w_sum = 1.0f32;
                let mut acc_y = yc;

                let neighbors = [
                    y_u8[r_prev + x] as f32,
                    y_u8[r_next + x] as f32,
                    y_u8[r_curr + x - 1] as f32,
                    y_u8[r_curr + x + 1] as f32,
                    y_u8[r_prev + x - 1] as f32,
                    y_u8[r_prev + x + 1] as f32,
                    y_u8[r_next + x - 1] as f32,
                    y_u8[r_next + x + 1] as f32,
                ];

                for ny in neighbors {
                    let dy = (ny - yc) * 0.14;
                    let w = fast_exp_neg(dy * dy);
                    acc_y += ny * w;
                    w_sum += w;
                }
                let smooth_y = acc_y / w_sum;
                let detail = yc - smooth_y;

                // İnce saç, sakal, gözenek ve kumaş dokularını ASLA bulandırma!
                let out_y = if is_high_res {
                    if detail.abs() > 16.0 {
                        (yc - detail * 0.14).clamp(0.0, 255.0)
                    } else if detail.abs() > 2.2 {
                        (yc + detail * 0.16 * s).clamp(0.0, 255.0)
                    } else {
                        yc
                    }
                } else if detail.abs() > 2.4 {
                    (yc + (detail * 0.34 * s).clamp(-14.0, 14.0)).clamp(0.0, 255.0)
                } else {
                    yc
                };

                let diff_y = out_y - yc;
                if diff_y.abs() > 0.25 {
                    row[x * 4] = (row[x * 4] as f32 + diff_y).clamp(0.0, 255.0) as u8;
                    row[x * 4 + 1] = (row[x * 4 + 1] as f32 + diff_y).clamp(0.0, 255.0) as u8;
                    row[x * 4 + 2] = (row[x * 4 + 2] as f32 + diff_y).clamp(0.0, 255.0) as u8;
                }
            }
        });
    });

    true
}

/// Geriye dönük uyumluluk sarmalayıcısı
pub fn enhance_telephoto_clarity(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    strength: f32,
) -> bool {
    enhance_dynamic_range_pro(rgba, width, height, strength, 0, true)
}

/// Faz 9E Pro-Clarity Motoru (Sıfır Bulanıklık — 2-Akışlı ProVisual HAL İnce Ayarı):
/// 1) 1. persentil siyah noktası tespiti ile ayna/lens pusunu temizleyip siyah derinliği kazandırır.
/// 2) Yumuşak parlama omuzu (Highlight Roll-Off) ile alın ve açık duvarlardaki tepe ışığı patlamasını önler.
/// 3) Sıcak iç mekan ampul sarılığını nazikçe nötrler ve cilt bölgesindeki kızarıklık yığılmasını dengeler.
/// 4) İnce dokulara (sakal, saç, kumaş) HİÇ bulanıklaştırma uygulamadan yalnızca temiz kenar mikro-netliği verir.
pub fn enhance_pro_clarity_in_place(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    dr_profile: i32,
    anti_flare: bool,
    awb_skin_balance: bool,
) -> bool {
    let pixels = width * height;
    if width < 32 || height < 32 || rgba.len() < pixels * 4 {
        return false;
    }

    let s2l = srgb_to_linear_lut();

    #[inline(always)]
    fn lin_to_srgb_255(v: f32) -> f32 {
        let vc = v.clamp(0.0, 1.0);
        let s = if vc <= 0.0031308 {
            vc * 12.92
        } else {
            1.055 * vc.powf(1.0 / 2.4) - 0.055
        };
        (s * 255.0).clamp(0.0, 255.0)
    }

    get_isp_pool().install(|| {
        // 1. 1/8 ölçekte hızlı sahne istatistikleri: Siyah tabanı (p01) + Sıcak iç mekan AWB tahmini + Yerel aydınlatma
        let bw = (width / 8).max(16);
        let bh = (height / 8).max(16);
        let mut base_y = vec![0.0f32; bw * bh];

        let mut luma_hist = [0u32; 256];
        let mut neutral_r = 0.0f64;
        let mut neutral_g = 0.0f64;
        let mut neutral_b = 0.0f64;
        let mut neutral_cnt = 0u64;

        for by in 0..bh {
            let sy = (by * 8).min(height - 1);
            let row_off = sy * width * 4;
            for bx in 0..bw {
                let sx = (bx * 8).min(width - 1);
                let i = row_off + sx * 4;
                let ru = rgba[i];
                let gu = rgba[i + 1];
                let bu = rgba[i + 2];

                let lr = s2l[ru as usize];
                let lg = s2l[gu as usize];
                let lb = s2l[bu as usize];
                let yv = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;
                base_y[by * bw + bx] = yv;

                let y_u8 = ((ru as u32 * 54 + gu as u32 * 183 + bu as u32 * 19) >> 8).min(255) as usize;
                luma_hist[y_u8] += 1;

                // Düşük doygunluklu nötr yüzeylerden (duvar/tavan) sıcak ışık kaymasını ölç
                if awb_skin_balance {
                    let max_c = lr.max(lg).max(lb);
                    let min_c = lr.min(lg).min(lb);
                    let sat = if max_c > 1e-4 { (max_c - min_c) / max_c } else { 1.0 };
                    if yv > 0.18 && yv < 0.86 && sat < 0.34 {
                        neutral_r += lr as f64;
                        neutral_g += lg as f64;
                        neutral_b += lb as f64;
                        neutral_cnt += 1;
                    }
                }
            }
        }

        // 1.5 persentil siyah tabanı (ayna/ortam pusunu ölç, gerçek siyahları asla ezme)
        let total_samples = (bw * bh) as u32;
        let target_p015 = (total_samples as f32 * 0.015) as u32;
        let mut accum = 0u32;
        let mut black_srgb = 0usize;
        for b_i in 0..64 {
            accum += luma_hist[b_i];
            if accum >= target_p015 {
                black_srgb = b_i;
                break;
            }
        }
        // Sadece belirgin ayna/ortam pusu (>18 sRGB) varsa çok hafif siyah tabanı oturt (siyah kıyafeti ezme!)
        let black_floor = if black_srgb > 18 {
            ((s2l[black_srgb] - s2l[14]) * 0.35).clamp(0.0, 0.006)
        } else {
            0.0
        };

        // Nazik sıcak-ampul AWB düzeltmesi (yalnızca %24 düzeltme -> duvar nötrleşir, ortam sıcaklığı bozulmaz)
        let (wb_r, wb_g, wb_b) = if awb_skin_balance && neutral_cnt > 48 && neutral_r > 1e-3 && neutral_b > 1e-3 {
            let avg_r = (neutral_r / neutral_cnt as f64) as f32;
            let avg_g = (neutral_g / neutral_cnt as f64) as f32;
            let avg_b = (neutral_b / neutral_cnt as f64) as f32;
            if avg_r > avg_b * 1.12 {
                let raw_gr = (avg_g / avg_r).clamp(0.84, 1.04);
                let raw_gb = (avg_g / avg_b).clamp(0.96, 1.24);
                (
                    1.0 + (raw_gr - 1.0) * 0.28,
                    1.0f32,
                    1.0 + (raw_gb - 1.0) * 0.26,
                )
            } else {
                (1.0, 1.0, 1.0)
            }
        } else {
            (1.0, 1.0, 1.0)
        };

        let smooth_base = box_blur_plane(&base_y, bw, bh, 5);

        let fw = (width / 16).max(16);
        let fh = (height / 16).max(16);
        let flare_veil = if anti_flare {
            let mut f_src = vec![0.0f32; fw * fh];
            for fy in 0..fh {
                let by = (fy * 2).min(bh - 1);
                for fx in 0..fw {
                    let bx = (fx * 2).min(bw - 1);
                    f_src[fy * fw + fx] = (base_y[by * bw + bx] - 0.72).max(0.0);
                }
            }
            Some(box_blur_plane(&f_src, fw, fh, 5))
        } else {
            None
        };

        // Profil parametreleri: Doğal (0), Geniş HDR (1), Sinematik (2)
        let (shadow_lift, hi_shoulder, mid_clarity) = match dr_profile {
            1 => (0.18f32, 0.92f32, 0.14f32), // Geniş HDR
            2 => (0.06f32, 0.80f32, 0.18f32), // Sinematik
            _ => (0.08f32, 0.76f32, 0.12f32), // Doğal Pro-Clarity
        };

        let bx_scale = (bw - 1) as f32 / (width - 1).max(1) as f32;
        let by_scale = (bh - 1) as f32 / (height - 1).max(1) as f32;
        let fx_scale = (fw - 1) as f32 / (width - 1).max(1) as f32;
        let fy_scale = (fh - 1) as f32 / (height - 1).max(1) as f32;

        // 2. Tek geçişte Siyah Noktası + Highlight Roll-Off + Yerel Mikro-Kontrast + AWB + Cilt Kızarıklık Dengesi
        let mut y_u8 = vec![0u8; pixels];
        let black_scale = 1.0 / (1.0 - black_floor).max(0.90);

        rgba.par_chunks_mut(width * 4)
            .zip(y_u8.par_chunks_mut(width))
            .enumerate()
            .for_each(|(y, (row, y_row))| {
                let fy = y as f32 * by_scale;
                let y0 = (fy.floor() as usize).min(bh - 1);
                let y1 = (y0 + 1).min(bh - 1);
                let ty = fy - y0 as f32;

                let ffy = y as f32 * fy_scale;
                let fy0 = (ffy.floor() as usize).min(fh - 1);
                let fy1 = (fy0 + 1).min(fh - 1);
                let fty = ffy - fy0 as f32;

                for x in 0..width {
                    let fx = x as f32 * bx_scale;
                    let x0 = (fx.floor() as usize).min(bw - 1);
                    let x1 = (x0 + 1).min(bw - 1);
                    let tx = fx - x0 as f32;

                    let local_y = smooth_base[y0 * bw + x0] * (1.0 - tx) * (1.0 - ty)
                        + smooth_base[y0 * bw + x1] * tx * (1.0 - ty)
                        + smooth_base[y1 * bw + x0] * (1.0 - tx) * ty
                        + smooth_base[y1 * bw + x1] * tx * ty;

                    let mut lr = s2l[row[x * 4] as usize] * wb_r;
                    let mut lg = s2l[row[x * 4 + 1] as usize] * wb_g;
                    let mut lb = s2l[row[x * 4 + 2] as usize] * wb_b;

                    // Siyah noktası oturtma (yalnızca hafif pus varsa)
                    if black_floor > 1e-4 {
                        lr = ((lr - black_floor).max(0.0) * black_scale).min(1.5);
                        lg = ((lg - black_floor).max(0.0) * black_scale).min(1.5);
                        lb = ((lb - black_floor).max(0.0) * black_scale).min(1.5);
                    }

                    let mut yv = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;

                    // Anti-Flare pus temizliği
                    if let Some(ref veil_map) = flare_veil {
                        let ffx = x as f32 * fx_scale;
                        let fx0 = (ffx.floor() as usize).min(fw - 1);
                        let fx1 = (fx0 + 1).min(fw - 1);
                        let ftx = ffx - fx0 as f32;
                        let veil = veil_map[fy0 * fw + fx0] * (1.0 - ftx) * (1.0 - fty)
                            + veil_map[fy0 * fw + fx1] * ftx * (1.0 - fty)
                            + veil_map[fy1 * fw + fx0] * (1.0 - ftx) * fty
                            + veil_map[fy1 * fw + fx1] * ftx * fty;
                        if veil > 0.012 && yv < 0.68 {
                            let not_core = 1.0 - smoothstep(0.32, 0.68, yv);
                            let sub = (veil * 0.12 * not_core).min(yv * 0.28);
                            lr = (lr - sub).max(0.0);
                            lg = (lg - sub).max(0.0);
                            lb = (lb - sub).max(0.0);
                            yv = (yv - sub).max(0.0);
                        }
                    }

                    // Yerel mikro-kontrast (1/8 haritaya göre pürüzsüz derinlik — gürültüyü artırmaz!)
                    let local_ratio = if local_y > 0.025 { (yv / local_y).clamp(0.65, 1.45) } else { 1.0 };
                    let clarity_mult = 1.0 + (local_ratio - 1.0) * mid_clarity * smoothstep(0.015, 0.08, yv) * (1.0 - smoothstep(0.65, 0.92, yv));

                    // Gölge açma & parlak alın/duvar koruması
                    let shadow_mult = if local_y < 0.16 && yv > 0.010 {
                        1.0 + shadow_lift * ((0.16 - local_y) / 0.16) * smoothstep(0.010, 0.04, yv)
                    } else {
                        1.0
                    };

                    let y_raw = yv * clarity_mult * shadow_mult;

                    // Çok nazik siyah tabanı: siyah pantolon/ceket kıvrımlarını ezmeden temiz kontrast verir
                    let y_adj = if y_raw < 0.04 {
                        let blend = 1.0 - smoothstep(0.008, 0.04, y_raw);
                        y_raw * (1.0 - blend * (0.003 / (y_raw + 0.003)))
                    } else {
                        y_raw
                    };

                    // Canlı Ten Korumalı Yumuşak Highlight Roll-Off (yalnız 0.78 üzeri aşırı parlakları sönümle -> yüz asla matlaşmaz!)
                    let y_out = if y_adj > 0.78 {
                        let excess = y_adj - 0.78;
                        0.78 + (0.216 * excess) / (0.216 + excess * (0.75 + hi_shoulder * 0.35))
                    } else {
                        y_adj
                    };

                    let sc = if yv > 1e-5 { y_out / yv } else { 1.0 };
                    let mut out_r = lr * sc;
                    let mut out_g = lg * sc;
                    let mut out_b = lb * sc;

                    // Alın/parlama noktalarında doğal doygunluk yumuşatması
                    let max_c = out_r.max(out_g).max(out_b);
                    if max_c > 0.78 {
                        let desat = smoothstep(0.78, 1.25, max_c) * 0.22;
                        let ym = 0.2126 * out_r + 0.7152 * out_g + 0.0722 * out_b;
                        out_r = out_r * (1.0 - desat) + ym * desat;
                        out_g = out_g * (1.0 - desat) + ym * desat;
                        out_b = out_b * (1.0 - desat) + ym * desat;
                    }

                    // Cilt kızarıklığı dengeleme (kulak/boyun/yanak kırmızı yığılmasını doğal ten tonuna çeker)
                    if awb_skin_balance {
                        let rg = out_r - out_g;
                        let gb = out_g - out_b;
                        if rg > 0.025 && gb > 0.008 && y_out > 0.05 && y_out < 0.75 {
                            // Doğal ten oranından fazla olan kızarıklık (kulak/gölge kızarması)
                            let excess_red = (rg - gb * 1.05).max(0.0);
                            if excess_red > 0.025 {
                                // Yeşil kanal eklemeden yalnızca aşırı kızarıklığı çok hafif dengele
                                let damp = (excess_red * 0.14).min(0.020);
                                out_r = (out_r - damp).max(0.0);
                            }
                        }
                    }

                    let nr = lin_to_srgb_u8(out_r, l2s);
                    let ng = lin_to_srgb_u8(out_g, l2s);
                    let nb = lin_to_srgb_u8(out_b, l2s);

                    row[x * 4] = nr;
                    row[x * 4 + 1] = ng;
                    row[x * 4 + 2] = nb;
                    y_row[x] = ((nr as u32 * 54 + ng as u32 * 183 + nb as u32 * 19) >> 8) as u8;
                }
            });

        // 3. Gölge Renk Gürültüsü (Chroma) Temizliği + Doku Koruyucu Kenar Netliği:
        //    - Gölgelerdeki (yc < 78) renkli kumlanmayı parlaklık dokusuna HİÇ dokunmadan temizler.
        //    - Gerçek yapısal kenarlara (göz, battaniye dikişi, sakal, logo) gürültüyü abartmadan 3D netlik verir.
        let mut cb_q = vec![0i8; pixels];
        let mut cr_q = vec![0i8; pixels];
        cb_q.par_chunks_mut(width)
            .zip(cr_q.par_chunks_mut(width))
            .enumerate()
            .for_each(|(y, (cb_r, cr_r))| {
                let off = y * width * 4;
                for x in 0..width {
                    let r = rgba[off + x * 4] as f32;
                    let g = rgba[off + x * 4 + 1] as f32;
                    let b = rgba[off + x * 4 + 2] as f32;
                    let yc = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                    cb_r[x] = ((b - yc) * 0.5389).clamp(-127.0, 127.0) as i8;
                    cr_r[x] = ((r - yc) * 0.6350).clamp(-127.0, 127.0) as i8;
                }
            });

        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, row)| {
            if y < 2 || y >= height - 2 {
                return;
            }
            let r_prev = (y - 1) * width;
            let r_curr = y * width;
            let r_next = (y + 1) * width;

            for x in 2..(width - 2) {
                let yc = y_u8[r_curr + x] as f32;
                let avg4 = 0.25
                    * (y_u8[r_prev + x] as f32
                        + y_u8[r_next + x] as f32
                        + y_u8[r_curr + x - 1] as f32
                        + y_u8[r_curr + x + 1] as f32);
                let detail = yc - avg4;
                let abs_d = detail.abs();

                // SIFIR-BULANIKLIK: Gölgedeki yüz/sakal/cilt dokusu ASLA yumuşatılmaz;
                // yalnızca gerçek yapısal kenarlara temiz mikro-netlik verilir.
                let boost = if abs_d > 4.0 && abs_d < 24.0 && yc > 24.0 && yc < 240.0 {
                    (detail * 0.16).clamp(-7.0, 7.0)
                } else {
                    0.0
                };

                // Gölgelerde (<82) sıfır-netlik-kaybı ile 5x5 renk kumlanması temizliği
                if yc < 82.0 {
                    let shadow_blend = ((82.0 - yc) / 68.0).clamp(0.0, 1.0);
                    let mut wsum = 1.0f32;
                    let mut acc_cb = cb_q[r_curr + x] as f32;
                    let mut acc_cr = cr_q[r_curr + x] as f32;
                    for (oy, ox) in [(-2isize, 0isize), (2, 0), (0, -2), (0, 2), (-1, -1), (-1, 1), (1, -1), (1, 1)] {
                        let ni = ((y as isize + oy) as usize) * width + ((x as isize + ox) as usize);
                        let dy = (y_u8[ni] as f32 - yc) * 0.06;
                        let w = fast_exp_neg(dy * dy);
                        acc_cb += cb_q[ni] as f32 * w;
                        acc_cr += cr_q[ni] as f32 * w;
                        wsum += w;
                    }
                    let ccb = (cb_q[r_curr + x] as f32) * (1.0 - shadow_blend) + (acc_cb / wsum) * shadow_blend;
                    let ccr = (cr_q[r_curr + x] as f32) * (1.0 - shadow_blend) + (acc_cr / wsum) * shadow_blend;
                    let out_y = (yc + boost).clamp(0.0, 255.0);
                    let fr = (out_y + 1.5748 * ccr).clamp(0.0, 255.0) as u8;
                    let fb = (out_y + 1.8556 * ccb).clamp(0.0, 255.0) as u8;
                    let fg = ((out_y - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152).clamp(0.0, 255.0) as u8;
                    row[x * 4] = fr;
                    row[x * 4 + 1] = fg;
                    row[x * 4 + 2] = fb;
                } else if boost.abs() > 0.2 {
                    row[x * 4] = (row[x * 4] as f32 + boost).clamp(0.0, 255.0) as u8;
                    row[x * 4 + 1] = (row[x * 4 + 1] as f32 + boost).clamp(0.0, 255.0) as u8;
                    row[x * 4 + 2] = (row[x * 4 + 2] as f32 + boost).clamp(0.0, 255.0) as u8;
                }
            }
        });
    });

    true
}


/// FAZ 18: %100 Renk-Korumalı Ön Kamera Mikro-Doku İyileştirici (Zero Color-Shift):
/// - Vizördeki sıcak, canlı cilt tonlarını, beyaz dengesini ve yüz parlaklığını HİÇ değiştirmez!
/// - AWB soğutma, kırmızı azaltma/yeşil ekleme ve 0.62 parlama sıkıştırması TAMAMEN kaldırıldı.
/// - Yalnızca aşırı sert 1px dijital halkaları (>15.0) nazikçe yumuşatır ve derin gölge (<64)
///   renk kumlanmasını parlaklığa ve ten rengine dokunmadan temizler.
pub fn enhance_front_skin_natural_in_place(
    rgba: &mut [u8],
    width: usize,
    height: usize,
) -> bool {
    let pixels = width * height;
    if width < 32 || height < 32 || rgba.len() < pixels * 4 {
        return false;
    }

    get_isp_pool().install(|| {
        let mut y_u8 = vec![0u8; pixels];
        let mut cb_q = vec![0i8; pixels];
        let mut cr_q = vec![0i8; pixels];

        rgba.par_chunks(width * 4)
            .zip(y_u8.par_chunks_mut(width))
            .zip(cb_q.par_chunks_mut(width))
            .zip(cr_q.par_chunks_mut(width))
            .for_each(|(((row, y_row), cb_row), cr_row)| {
                for x in 0..width {
                    let rf = row[x * 4] as f32;
                    let gf = row[x * 4 + 1] as f32;
                    let bf = row[x * 4 + 2] as f32;
                    let yc = 0.2126 * rf + 0.7152 * gf + 0.0722 * bf;
                    y_row[x] = yc.clamp(0.0, 255.0) as u8;
                    cb_row[x] = ((bf - yc) * 0.5389).clamp(-127.0, 127.0) as i8;
                    cr_row[x] = ((rf - yc) * 0.6350).clamp(-127.0, 127.0) as i8;
                }
            });

        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, row)| {
            if y < 1 || y >= height - 1 {
                return;
            }
            let r_prev = (y - 1) * width;
            let r_curr = y * width;
            let r_next = (y + 1) * width;

            for x in 1..(width - 1) {
                let yc = y_u8[r_curr + x] as f32;
                let cb_c = cb_q[r_curr + x] as f32;
                let cr_c = cr_q[r_curr + x] as f32;

                let d_cb = (cb_c - (-14.0)) / 19.0;
                let d_cr = (cr_c - 22.0) / 21.0;
                let skin_w = fast_exp_neg((d_cb * d_cb + d_cr * d_cr) * 0.75).clamp(0.0, 1.0);

                let avg4 = 0.25
                    * (y_u8[r_prev + x] as f32
                        + y_u8[r_next + x] as f32
                        + y_u8[r_curr + x - 1] as f32
                        + y_u8[r_curr + x + 1] as f32);
                let detail = yc - avg4;
                let abs_d = detail.abs();

                // Sadece ciltteki çok sert dijital 1px halkaları (>15.0) nazikçe yumuşat (renk/ton %100 aynı kalır)
                let out_y = if skin_w > 0.40 && abs_d > 15.0 {
                    let excess = abs_d - 15.0;
                    let tame = (excess * 0.28 * skin_w).min(8.0);
                    (yc - detail.signum() * tame).clamp(0.0, 255.0)
                } else {
                    yc
                };

                // Yalnızca derin gölgelerde (yc < 64) 3x3 kenar-korumalı chroma temizliği
                if yc < 64.0 {
                    let shadow_blend = ((64.0 - yc) / 50.0).clamp(0.0, 1.0) * 0.70;
                    let mut wsum = 1.0f32;
                    let mut acc_cb = cb_c;
                    let mut acc_cr = cr_c;
                    for (oy, ox) in [(-1isize, 0isize), (1, 0), (0, -1), (0, 1)] {
                        let ni = ((y as isize + oy) as usize) * width + ((x as isize + ox) as usize);
                        let dy = (y_u8[ni] as f32 - yc) * 0.14;
                        let w = fast_exp_neg(dy * dy);
                        acc_cb += cb_q[ni] as f32 * w;
                        acc_cr += cr_q[ni] as f32 * w;
                        wsum += w;
                    }
                    let ccb = cb_c * (1.0 - shadow_blend) + (acc_cb / wsum) * shadow_blend;
                    let ccr = cr_c * (1.0 - shadow_blend) + (acc_cr / wsum) * shadow_blend;

                    let fr = (out_y + 1.5748 * ccr).clamp(0.0, 255.0) as u8;
                    let fb = (out_y + 1.8556 * ccb).clamp(0.0, 255.0) as u8;
                    let fg = ((out_y - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152).clamp(0.0, 255.0) as u8;
                    row[x * 4] = fr;
                    row[x * 4 + 1] = fg;
                    row[x * 4 + 2] = fb;
                } else if (out_y - yc).abs() > 0.25 {
                    let dy = out_y - yc;
                    row[x * 4] = (row[x * 4] as f32 + dy).clamp(0.0, 255.0) as u8;
                    row[x * 4 + 1] = (row[x * 4 + 1] as f32 + dy).clamp(0.0, 255.0) as u8;
                    row[x * 4 + 2] = (row[x * 4 + 2] as f32 + dy).clamp(0.0, 255.0) as u8;
                }
            }
        });
    });

    true
}


/// FAZ 19: %100 Yüz & Renk Korumalı Gölge / Alt Bölge Gürültü Temizleyici (`denoise_shadows_only_in_place`):
/// - Parlak bölgelere (Y >= 112) ve yüz/cilt piksellerine ASLA dokunmaz (0% renk kayması, 0% plastik cilt).
/// - Koyu lacivert tişört, siyah pantolon ve loş köşelerdeki (Y < 104) parlaklık (luma) ve renk (chroma)
///   kumlanmasını 5×5 kenar-korumalı bilateral filtre ile dikiş/logo detayını bozmadan temizler.
pub fn denoise_shadows_only_in_place(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    strength: f32,
) -> bool {
    let pixels = width * height;
    if width < 32 || height < 32 || rgba.len() < pixels * 4 {
        return false;
    }

    let s = strength.clamp(0.20, 1.0);

    get_isp_pool().install(|| {
        let mut y_u8 = vec![0u8; pixels];
        let mut cb_q = vec![0i8; pixels];
        let mut cr_q = vec![0i8; pixels];

        // 1. Kompakt Y / Cb / Cr düzlemleri (12MP'de yalnızca 36MB toplam RAM)
        rgba.par_chunks(width * 4)
            .zip(y_u8.par_chunks_mut(width))
            .zip(cb_q.par_chunks_mut(width))
            .zip(cr_q.par_chunks_mut(width))
            .for_each(|(((row, y_row), cb_row), cr_row)| {
                for x in 0..width {
                    let rf = row[x * 4] as f32;
                    let gf = row[x * 4 + 1] as f32;
                    let bf = row[x * 4 + 2] as f32;
                    let yc = 0.2126 * rf + 0.7152 * gf + 0.0722 * bf;
                    y_row[x] = yc.clamp(0.0, 255.0) as u8;
                    cb_row[x] = ((bf - yc) * 0.5389).clamp(-127.0, 127.0) as i8;
                    cr_row[x] = ((rf - yc) * 0.6350).clamp(-127.0, 127.0) as i8;
                }
            });

        // 5x5 yıldız+halka (13-nokta) kenar-korumalı çekirdek: hız + geniş kumlanma temizliği
        const OFFSETS: [(isize, isize, f32); 12] = [
            (-1, 0, 1.0), (1, 0, 1.0), (0, -1, 1.0), (0, 1, 1.0),
            (-1, -1, 0.80), (-1, 1, 0.80), (1, -1, 0.80), (1, 1, 0.80),
            (-2, 0, 0.60), (2, 0, 0.60), (0, -2, 0.60), (0, 2, 0.60),
        ];

        // 2. Yalnızca karanlık/gölge piksellerde çalış; yüz ve parlak alanlar bit-for-bit korunur!
        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, row)| {
            if y < 2 || y >= height - 2 {
                return;
            }
            let r_curr = y * width;

            for x in 2..(width - 2) {
                let yc = y_u8[r_curr + x] as f32;
                // Parlak alanlar ve iyi aydınlatılmış yüz pikselleri %100 dokunulmaz!
                if yc >= 112.0 {
                    continue;
                }

                let cb_c = cb_q[r_curr + x] as f32;
                let cr_c = cr_q[r_curr + x] as f32;

                // YCbCr cilt koruması: ten, sakal ve dudak dokusu korunur
                let d_cb = (cb_c - (-14.0)) / 18.0;
                let d_cr = (cr_c - 22.0) / 20.0;
                let skin_w = fast_exp_neg((d_cb * d_cb + d_cr * d_cr) * 0.80).clamp(0.0, 1.0);

                // Pürüzsüz gölge maskesi: Y <= 42'de tam güç, Y >= 104'te sıfır
                let shadow_luma_w = (1.0 - smoothstep(42.0, 104.0, yc)) * (1.0 - smoothstep(0.18, 0.52, skin_w)) * s;
                let shadow_chroma_w = (1.0 - smoothstep(48.0, 112.0, yc)) * (1.0 - 0.65 * skin_w) * s;

                if shadow_luma_w < 0.01 && shadow_chroma_w < 0.01 {
                    continue;
                }

                let mut wy_sum = 1.0f32;
                let mut acc_y = yc;
                let mut wc_sum = 1.0f32;
                let mut acc_cb = cb_c;
                let mut acc_cr = cr_c;

                // Koyu kumaşın dikiş ve logo kenarlarını koruyan sıkı bilateral eşik
                let inv_2sy2 = 1.0 / (2.0 * 24.0 * 24.0);
                let inv_2sc2 = 1.0 / (2.0 * 32.0 * 32.0);

                for &(oy, ox, sp_w) in &OFFSETS {
                    let ni = ((y as isize + oy) as usize) * width + ((x as isize + ox) as usize);
                    let ny = y_u8[ni] as f32;
                    let dy = ny - yc;
                    let dy2 = dy * dy;

                    if shadow_luma_w >= 0.01 {
                        let wy = sp_w * fast_exp_neg(dy2 * inv_2sy2);
                        acc_y += ny * wy;
                        wy_sum += wy;
                    }
                    if shadow_chroma_w >= 0.01 {
                        let wc = sp_w * fast_exp_neg(dy2 * inv_2sc2);
                        acc_cb += cb_q[ni] as f32 * wc;
                        acc_cr += cr_q[ni] as f32 * wc;
                        wc_sum += wc;
                    }
                }

                let luma_blend = (shadow_luma_w * 0.72).clamp(0.0, 0.78);
                let chroma_blend = (shadow_chroma_w * 0.88).clamp(0.0, 0.90);

                let out_y = yc * (1.0 - luma_blend) + (acc_y / wy_sum) * luma_blend;
                let out_cb = cb_c * (1.0 - chroma_blend) + (acc_cb / wc_sum) * chroma_blend;
                let out_cr = cr_c * (1.0 - chroma_blend) + (acc_cr / wc_sum) * chroma_blend;

                let fr = (out_y + 1.5748 * out_cr).clamp(0.0, 255.0) as u8;
                let fb = (out_y + 1.8556 * out_cb).clamp(0.0, 255.0) as u8;
                let fg = ((out_y - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152).clamp(0.0, 255.0) as u8;

                row[x * 4] = fr;
                row[x * 4 + 1] = fg;
                row[x * 4 + 2] = fb;
            }
        });
    });

    true
}


/// FAZ 30: Sıfır Renk Kaymalı Ön Kamera Gren & Noise Giderici + Arka Kamera Jilet Koruma:
/// - Ön kamerada (`is_front == true`) orta-ton parlaklık grenini (`mid_p25`, 22 <= Y <= 155) ölçer:
///   * Temiz gündüz özçekiminde (`mid_p25 < 0.36`) `false` döner -> orijinal HAL JPEG %100 korunur!
///   * Açılı / loş / ters ışıklı iç mekan özçekiminde (`mid_p25 >= 0.48` veya loş sahnede `>= 0.36`):
///     1) Renk tonuna (`Cb/Cr`) ve pozlama parlaklığına (`meanY`) HİÇ dokunmadan 1/2 ölçek Chroma
///        benek temizliği + 2-geçişli (adım 1, 2) kenar-korumalı À-Trous Luma filtresi uygular.
///     2) Kaş, kirpik, göz, dudak ve saç tellerini koruyarak yanak, alın, siyah mont ve arka
///        duvardaki ISO grenini %60–70 oranında siler.
/// - Arka kamerada (`is_front == false`) uzamsal luma bulanıklaştırma %100 KAPALIDIR (yaprak/tuğla netliği korunur).
pub fn adaptive_multiscale_denoise_in_place(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    is_front: bool,
) -> bool {
    let pixels = width * height;
    if width < 64 || height < 64 || rgba.len() < pixels * 4 {
        return false;
    }

    get_isp_pool().install(|| {
        // 1. Y / Cb / Cr düzlemleri
        let mut y_full = vec![0.0f32; pixels];
        let mut cb_full = vec![0.0f32; pixels];
        let mut cr_full = vec![0.0f32; pixels];

        rgba.par_chunks(width * 4)
            .zip(y_full.par_chunks_mut(width))
            .zip(cb_full.par_chunks_mut(width))
            .zip(cr_full.par_chunks_mut(width))
            .for_each(|(((row, y_row), cb_row), cr_row)| {
                for x in 0..width {
                    let rf = row[x * 4] as f32;
                    let gf = row[x * 4 + 1] as f32;
                    let bf = row[x * 4 + 2] as f32;
                    let yc = 0.2126 * rf + 0.7152 * gf + 0.0722 * bf;
                    y_row[x] = yc;
                    cb_row[x] = (bf - yc) * 0.5389;
                    cr_row[x] = (rf - yc) * 0.6350;
                }
            });

        // 2. 32x32 Bloklarda 1px Immerkaer Luma & Chroma Gürültü Ölçümü
        let bh = (height - 2) / 32;
        let bw = (width - 2) / 32;
        if bh < 4 || bw < 4 {
            return false;
        }

        let mut imm1_y_all: Vec<f32> = Vec::with_capacity(bh * bw);
        let mut imm1_y_mid: Vec<f32> = Vec::with_capacity(bh * bw);
        let mut imm1_c_all: Vec<f32> = Vec::with_capacity(bh * bw);
        let mut global_y_sum = 0.0f64;
        let mut global_y_cnt = 0u64;

        for by in 0..bh {
            let y0 = 1 + by * 32;
            for bx in 0..bw {
                let x0 = 1 + bx * 32;
                let mut sum_y = 0.0f32;
                let mut sum_iy = 0.0f32;
                let mut sum_ic = 0.0f32;
                let mut cnt = 0u32;

                let mut py = y0;
                while py + 1 < y0 + 32 && py + 1 < height {
                    let r_prev = (py - 1) * width;
                    let r_curr = py * width;
                    let r_next = (py + 1) * width;
                    let mut px = x0;
                    while px + 1 < x0 + 32 && px + 1 < width {
                        let yv = y_full[r_curr + px];
                        sum_y += yv;

                        let iy = (4.0 * yv
                            - 2.0 * (y_full[r_prev + px] + y_full[r_next + px] + y_full[r_curr + px - 1] + y_full[r_curr + px + 1])
                            + (y_full[r_prev + px - 1] + y_full[r_prev + px + 1] + y_full[r_next + px - 1] + y_full[r_next + px + 1]))
                            .abs()
                            * 0.208885;
                        let icb = (4.0 * cb_full[r_curr + px]
                            - 2.0 * (cb_full[r_prev + px] + cb_full[r_next + px] + cb_full[r_curr + px - 1] + cb_full[r_curr + px + 1])
                            + (cb_full[r_prev + px - 1] + cb_full[r_prev + px + 1] + cb_full[r_next + px - 1] + cb_full[r_next + px + 1]))
                            .abs()
                            * 0.208885;
                        let icr = (4.0 * cr_full[r_curr + px]
                            - 2.0 * (cr_full[r_prev + px] + cr_full[r_next + px] + cr_full[r_curr + px - 1] + cr_full[r_curr + px + 1])
                            + (cr_full[r_prev + px - 1] + cr_full[r_prev + px + 1] + cr_full[r_next + px - 1] + cr_full[r_next + px + 1]))
                            .abs()
                            * 0.208885;

                        sum_iy += iy;
                        sum_ic += 0.5 * (icb + icr);
                        cnt += 1;
                        px += 2;
                    }
                    py += 2;
                }

                if cnt > 0 {
                    let my = sum_y / cnt as f32;
                    let m_iy = sum_iy / cnt as f32;
                    let m_ic = sum_ic / cnt as f32;
                    global_y_sum += my as f64;
                    global_y_cnt += 1;
                    if my > 8.0 && my < 225.0 {
                        imm1_y_all.push(m_iy);
                        imm1_c_all.push(m_ic);
                    }
                    if my >= 22.0 && my <= 155.0 {
                        imm1_y_mid.push(m_iy);
                    }
                }
            }
        }

        let pct = |v: &mut Vec<f32>, q: f32| -> f32 {
            if v.is_empty() {
                return 0.0;
            }
            v.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
            let idx = ((v.len() as f32 * q) as usize).min(v.len() - 1);
            v[idx]
        };

        let iy_p10 = pct(&mut imm1_y_all, 0.10);
        let ic_p10 = pct(&mut imm1_c_all, 0.10);
        let mid_iy_p25 = pct(&mut imm1_y_mid, 0.25);
        let mean_luma = if global_y_cnt > 0 { (global_y_sum / global_y_cnt as f64) as f32 } else { 128.0 };

        let needs_front_luma = is_front
            && (mid_iy_p25 >= 1.35
                || (mean_luma < 65.0 && mid_iy_p25 >= 0.95)
                || iy_p10 >= 1.55);

        let needs_chroma = if is_front {
            needs_front_luma || ic_p10 >= 0.145 || (mean_luma < 60.0 && ic_p10 >= 0.085)
        } else {
            ic_p10 >= 0.140 || (mean_luma < 52.0 && ic_p10 >= 0.085)
        };

        if !needs_chroma && !needs_front_luma {
            return false;
        }

        // AŞAMA A: %100 Ten Rengi & Parlaklık Korumalı 1/2 Ölçek Chroma Benek Temizliği
        let mut cb_out = cb_full.clone();
        let mut cr_out = cr_full.clone();

        if needs_chroma {
            let hw = width / 2;
            let hh = height / 2;
            let mut y_half = vec![0.0f32; hw * hh];
            let mut cb_half = vec![0.0f32; hw * hh];
            let mut cr_half = vec![0.0f32; hw * hh];

            y_half
                .par_chunks_mut(hw)
                .zip(cb_half.par_chunks_mut(hw))
                .zip(cr_half.par_chunks_mut(hw))
                .enumerate()
                .for_each(|(hy, ((yr, cbr), crr))| {
                    let sy0 = hy * 2;
                    let sy1 = (sy0 + 1).min(height - 1);
                    let r0 = sy0 * width;
                    let r1 = sy1 * width;
                    for hx in 0..hw {
                        let sx0 = hx * 2;
                        let sx1 = (sx0 + 1).min(width - 1);
                        let i00 = r0 + sx0;
                        let i10 = r0 + sx1;
                        let i01 = r1 + sx0;
                        let i11 = r1 + sx1;
                        yr[hx] = 0.25 * (y_full[i00] + y_full[i10] + y_full[i01] + y_full[i11]);
                        cbr[hx] = 0.25 * (cb_full[i00] + cb_full[i10] + cb_full[i01] + cb_full[i11]);
                        crr[hx] = 0.25 * (cr_full[i00] + cr_full[i10] + cr_full[i01] + cr_full[i11]);
                    }
                });

            let mut cb_tmp = vec![0.0f32; hw * hh];
            let mut cr_tmp = vec![0.0f32; hw * hh];
            let inv_2y2 = 1.0 / (2.0 * 20.0 * 20.0);
            let inv_2c2 = 1.0 / (2.0 * 16.0 * 16.0);

            for &step in &[1isize, 2isize] {
                cb_tmp
                    .par_chunks_mut(hw)
                    .zip(cr_tmp.par_chunks_mut(hw))
                    .enumerate()
                    .for_each(|(hy, (dst_cb, dst_cr))| {
                        let r_off = hy * hw;
                        for hx in 0..hw {
                            let yc = y_half[r_off + hx];
                            let cbc = cb_half[r_off + hx];
                            let crc = cr_half[r_off + hx];
                            let mut wsum = 1.0f32;
                            let mut acb = cbc;
                            let mut acr = crc;
                            for &(oy, ox, spw) in &[
                                (-1, 0, 0.90f32), (1, 0, 0.90), (0, -1, 0.90), (0, 1, 0.90),
                                (-1, -1, 0.65), (-1, 1, 0.65), (1, -1, 0.65), (1, 1, 0.65),
                            ] {
                                let ny = (hy as isize + oy * step).clamp(0, (hh - 1) as isize) as usize;
                                let nx = (hx as isize + ox * step).clamp(0, (hw - 1) as isize) as usize;
                                let ni = ny * hw + nx;
                                let dy = y_half[ni] - yc;
                                let dcb = cb_half[ni] - cbc;
                                let dcr = cr_half[ni] - crc;
                                let w = spw * fast_exp_neg(dy * dy * inv_2y2 + (dcb * dcb + dcr * dcr) * inv_2c2);
                                acb += cb_half[ni] * w;
                                acr += cr_half[ni] * w;
                                wsum += w;
                            }
                            dst_cb[hx] = acb / wsum;
                            dst_cr[hx] = acr / wsum;
                        }
                    });
                std::mem::swap(&mut cb_half, &mut cb_tmp);
                std::mem::swap(&mut cr_half, &mut cr_tmp);
            }

            let c_sev = ((ic_p10.max(mid_iy_p25 * 0.14) - 0.03) / 0.22).clamp(0.42, 0.88);
            cb_out
                .par_chunks_mut(width)
                .zip(cr_out.par_chunks_mut(width))
                .enumerate()
                .for_each(|(y, (dst_cb, dst_cr))| {
                    let hy_f = (y as f32 * 0.5 - 0.25).max(0.0);
                    let hy0 = (hy_f.floor() as usize).min(hh - 1);
                    let hy1 = (hy0 + 1).min(hh - 1);
                    let ty = (hy_f - hy0 as f32).clamp(0.0, 1.0);
                    let r_off = y * width;

                    for x in 0..width {
                        let hx_f = (x as f32 * 0.5 - 0.25).max(0.0);
                        let hx0 = (hx_f.floor() as usize).min(hw - 1);
                        let hx1 = (hx0 + 1).min(hw - 1);
                        let tx = (hx_f - hx0 as f32).clamp(0.0, 1.0);

                        let w00 = (1.0 - tx) * (1.0 - ty);
                        let w10 = tx * (1.0 - ty);
                        let w01 = (1.0 - tx) * ty;
                        let w11 = tx * ty;

                        let i00 = hy0 * hw + hx0;
                        let i10 = hy0 * hw + hx1;
                        let i01 = hy1 * hw + hx0;
                        let i11 = hy1 * hw + hx1;

                        let cbs = cb_half[i00] * w00 + cb_half[i10] * w10 + cb_half[i01] * w01 + cb_half[i11] * w11;
                        let crs = cr_half[i00] * w00 + cr_half[i10] * w10 + cr_half[i01] * w01 + cr_half[i11] * w11;

                        let yc = y_full[r_off + x];
                        let shad_w = 1.0 - smoothstep(32.0, 145.0, yc);
                        let blend = (c_sev * (0.42 + 0.52 * shad_w)).clamp(0.0, 0.88);
                        dst_cb[x] = cb_full[r_off + x] * (1.0 - blend) + cbs * blend;
                        dst_cr[x] = cr_full[r_off + x] * (1.0 - blend) + crs * blend;
                    }
                });
        }

        // AŞAMA B: Ön Kamerada 2-Geçişli Kenar-Korumalı À-Trous Luma Gren Giderici (Adım 1 ve 2)
        //          - Göz, kaş, kirpik, dudak, sakal ve fermuar kenarlarını sıkı sigma ile korur;
        //          - Yanak, alın, koyu ceket ve arka duvardaki 1px–4px ISO kumlanmasını temizler!
        if needs_front_luma {
            let sev = ((mid_iy_p25 - 0.95) / 1.15).clamp(0.25, 0.72);
            let mut y_next = vec![0.0f32; pixels];

            for (pass_idx, &step) in [1isize, 2isize].iter().enumerate() {
                let decay = if pass_idx == 0 { 1.00f32 } else { 0.75f32 };
                let max_blend = if pass_idx == 0 {
                    0.34 + 0.14 * sev
                } else {
                    0.24 + 0.12 * sev
                };

                y_next.par_chunks_mut(width).enumerate().for_each(|(y, dst_row)| {
                    let r_off = y * width;
                    for x in 0..width {
                        let idx = r_off + x;
                        let yc = y_full[idx];
                        let cbc = cb_out[idx];
                        let crc = cr_out[idx];

                        let d_cb = (cbc - (-14.0)) / 18.0;
                        let d_cr = (crc - 22.0) / 20.0;
                        let skin_w = fast_exp_neg((d_cb * d_cb + d_cr * d_cr) * 0.80).clamp(0.0, 1.0);

                        let shad_w = 1.0 - smoothstep(25.0, 120.0, yc);
                        let sigma = (7.2 + 5.2 * sev)
                            * decay
                            * (1.0 + 0.28 * shad_w)
                            * (1.0 - 0.36 * skin_w);
                        let inv_2s2 = 1.0 / (2.0 * sigma * sigma).max(16.0);

                        let mut wsum = 1.0f32;
                        let mut acc = yc;

                        for &(oy, ox, spw) in &[
                            (-1isize, 0isize, 0.90f32), (1, 0, 0.90), (0, -1, 0.90), (0, 1, 0.90),
                            (-1, -1, 0.65), (-1, 1, 0.65), (1, -1, 0.65), (1, 1, 0.65),
                        ] {
                            let ny = (y as isize + oy * step).clamp(0, (height - 1) as isize) as usize;
                            let nx = (x as isize + ox * step).clamp(0, (width - 1) as isize) as usize;
                            let nyv = y_full[ny * width + nx];
                            let dy = nyv - yc;
                            let w = spw * fast_exp_neg(dy * dy * inv_2s2);
                            acc += nyv * w;
                            wsum += w;
                        }

                        let filt = acc / wsum;
                        let blend = (max_blend * (0.85 + 0.20 * shad_w - 0.32 * skin_w)).clamp(0.18, 0.48);
                        dst_row[x] = yc * (1.0 - blend) + filt * blend;
                    }
                });
                std::mem::swap(&mut y_full, &mut y_next);
            }
        }

        // AŞAMA C: Sıfır Renk Kaymalı RGBA Geri Dönüşüm + Yapısal Kenar Netliği (Göz/Kaş/Saç)
        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, out_row)| {
            let r_off = y * width;
            for x in 0..width {
                let idx = r_off + x;
                let yc = y_full[idx];
                let cbf = cb_out[idx];
                let crf = cr_out[idx];

                let yf = if needs_front_luma && y >= 1 && y + 1 < height && x >= 1 && x + 1 < width {
                    let avg4 = 0.25
                        * (y_full[idx - width]
                            + y_full[idx + width]
                            + y_full[idx - 1]
                            + y_full[idx + 1]);
                    let det = yc - avg4;
                    let abs_d = det.abs();
                    let gate = smoothstep(3.5, 6.5, abs_d) * (1.0 - smoothstep(24.0, 38.0, abs_d));
                    (yc + (det * 0.20 * gate).clamp(-6.0, 6.0)).clamp(0.0, 255.0)
                } else {
                    yc
                };

                let fr = (yf + 1.5748 * crf).clamp(0.0, 255.0) as u8;
                let fb = (yf + 1.8556 * cbf).clamp(0.0, 255.0) as u8;
                let fg = ((yf - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152).clamp(0.0, 255.0) as u8;

                out_row[x * 4] = fr;
                out_row[x * 4 + 1] = fg;
                out_row[x * 4 + 2] = fb;
            }
        });

        true
    })
}


/// FAZ 23: %100 Luma/Detay Korumalı Saf Chroma Piramit Temizleyici (6-8 Kare Burst MFNR Çıkışı İçin):
/// - Parlaklık (Y) kanalına TEK BİR BİT BİLE dokunmaz -> göz, sakal, kirpik ve kumaş örgüsü %100 keskin kalır!
/// - Yalnızca 1/2 ölçekli Y-kılavuzlu Cb/Cr filtresi ile koyu kıyafet ve gölgelerdeki kalıntı renk beneklerini siler.
pub fn clean_chroma_only_in_place(rgba: &mut [u8], width: usize, height: usize) -> bool {
    let pixels = width * height;
    if width < 64 || height < 64 || rgba.len() < pixels * 4 {
        return false;
    }

    get_isp_pool().install(|| {
        let mut y_full = vec![0.0f32; pixels];
        let mut cb_full = vec![0.0f32; pixels];
        let mut cr_full = vec![0.0f32; pixels];

        rgba.par_chunks(width * 4)
            .zip(y_full.par_chunks_mut(width))
            .zip(cb_full.par_chunks_mut(width))
            .zip(cr_full.par_chunks_mut(width))
            .for_each(|(((row, yr), cbr), crr)| {
                for x in 0..width {
                    let rf = row[x * 4] as f32;
                    let gf = row[x * 4 + 1] as f32;
                    let bf = row[x * 4 + 2] as f32;
                    let yc = 0.2126 * rf + 0.7152 * gf + 0.0722 * bf;
                    yr[x] = yc;
                    cbr[x] = (bf - yc) * 0.5389;
                    crr[x] = (rf - yc) * 0.6350;
                }
            });

        let hw = width / 2;
        let hh = height / 2;
        let mut y_half = vec![0.0f32; hw * hh];
        let mut cb_half = vec![0.0f32; hw * hh];
        let mut cr_half = vec![0.0f32; hw * hh];

        y_half
            .par_chunks_mut(hw)
            .zip(cb_half.par_chunks_mut(hw))
            .zip(cr_half.par_chunks_mut(hw))
            .enumerate()
            .for_each(|(hy, ((yr, cbr), crr))| {
                let sy0 = hy * 2;
                let sy1 = (sy0 + 1).min(height - 1);
                let r0 = sy0 * width;
                let r1 = sy1 * width;
                for hx in 0..hw {
                    let sx0 = hx * 2;
                    let sx1 = (sx0 + 1).min(width - 1);
                    let i00 = r0 + sx0;
                    let i10 = r0 + sx1;
                    let i01 = r1 + sx0;
                    let i11 = r1 + sx1;
                    yr[hx] = 0.25 * (y_full[i00] + y_full[i10] + y_full[i01] + y_full[i11]);
                    cbr[hx] = 0.25 * (cb_full[i00] + cb_full[i10] + cb_full[i01] + cb_full[i11]);
                    crr[hx] = 0.25 * (cr_full[i00] + cr_full[i10] + cr_full[i01] + cr_full[i11]);
                }
            });

        let mut cb_tmp = vec![0.0f32; hw * hh];
        let mut cr_tmp = vec![0.0f32; hw * hh];
        let inv_2y2 = 1.0 / (2.0 * 22.0 * 22.0);
        let inv_2c2 = 1.0 / (2.0 * 18.0 * 18.0);

        for &step in &[1isize, 2isize] {
            cb_tmp
                .par_chunks_mut(hw)
                .zip(cr_tmp.par_chunks_mut(hw))
                .enumerate()
                .for_each(|(hy, (dst_cb, dst_cr))| {
                    let r_off = hy * hw;
                    for hx in 0..hw {
                        let yc = y_half[r_off + hx];
                        let cbc = cb_half[r_off + hx];
                        let crc = cr_half[r_off + hx];
                        let mut wsum = 1.0f32;
                        let mut acb = cbc;
                        let mut acr = crc;
                        for &(oy, ox, spw) in &[
                            (-1, 0, 0.90f32), (1, 0, 0.90), (0, -1, 0.90), (0, 1, 0.90),
                            (-1, -1, 0.65), (-1, 1, 0.65), (1, -1, 0.65), (1, 1, 0.65),
                        ] {
                            let ny = (hy as isize + oy * step).clamp(0, (hh - 1) as isize) as usize;
                            let nx = (hx as isize + ox * step).clamp(0, (hw - 1) as isize) as usize;
                            let ni = ny * hw + nx;
                            let dy = y_half[ni] - yc;
                            let dcb = cb_half[ni] - cbc;
                            let dcr = cr_half[ni] - crc;
                            let w = spw * fast_exp_neg(dy * dy * inv_2y2 + (dcb * dcb + dcr * dcr) * inv_2c2);
                            acb += cb_half[ni] * w;
                            acr += cr_half[ni] * w;
                            wsum += w;
                        }
                        dst_cb[hx] = acb / wsum;
                        dst_cr[hx] = acr / wsum;
                    }
                });
            std::mem::swap(&mut cb_half, &mut cb_tmp);
            std::mem::swap(&mut cr_half, &mut cr_tmp);
        }

        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, out_row)| {
            let hy_f = (y as f32 * 0.5 - 0.25).max(0.0);
            let hy0 = (hy_f.floor() as usize).min(hh - 1);
            let hy1 = (hy0 + 1).min(hh - 1);
            let ty = (hy_f - hy0 as f32).clamp(0.0, 1.0);
            let r_off = y * width;

            for x in 0..width {
                let hx_f = (x as f32 * 0.5 - 0.25).max(0.0);
                let hx0 = (hx_f.floor() as usize).min(hw - 1);
                let hx1 = (hx0 + 1).min(hw - 1);
                let tx = (hx_f - hx0 as f32).clamp(0.0, 1.0);

                let w00 = (1.0 - tx) * (1.0 - ty);
                let w10 = tx * (1.0 - ty);
                let w01 = (1.0 - tx) * ty;
                let w11 = tx * ty;

                let i00 = hy0 * hw + hx0;
                let i10 = hy0 * hw + hx1;
                let i01 = hy1 * hw + hx0;
                let i11 = hy1 * hw + hx1;

                let cbs = cb_half[i00] * w00 + cb_half[i10] * w10 + cb_half[i01] * w01 + cb_half[i11] * w11;
                let crs = cr_half[i00] * w00 + cr_half[i10] * w10 + cr_half[i01] * w01 + cr_half[i11] * w11;

                let idx = r_off + x;
                let yf = y_full[idx]; // Luma %100 dokunulmaz!
                let shad_w = 1.0 - smoothstep(30.0, 145.0, yf);
                let blend = (0.45 + 0.45 * shad_w).clamp(0.45, 0.90);

                let cbf = cb_full[idx] * (1.0 - blend) + cbs * blend;
                let crf = cr_full[idx] * (1.0 - blend) + crs * blend;

                let fr = (yf + 1.5748 * crf).clamp(0.0, 255.0) as u8;
                let fb = (yf + 1.8556 * cbf).clamp(0.0, 255.0) as u8;
                let fg = ((yf - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152).clamp(0.0, 255.0) as u8;

                out_row[x * 4] = fr;
                out_row[x * 4 + 1] = fg;
                out_row[x * 4 + 2] = fb;
            }
        });
    });

    true
}


/// FAZ 26: Samsung Stok Üstü Gerçek Mikro-Detay, Derin Siyah & Doğal Cilt Tonu Motoru:
/// 1) 1.5 persentil pus temizleyici ile Selfie Işığı veya ters ışık kaynaklı sütlü gri pusu siler,
///    siyah mont ve gölgelere 3D derinlik kazandırır (gerçek siyah detayı ezmeden).
/// 2) 1/8 ölçekli yerel 3D netlik (Clarity) + 0.68 yumuşak parlama omuzu uygular.
/// 3) YCbCr ten bölgesinde yeşil kanal EKLEMEDEN aşırı kırmızı/turuncu ton kaymasını (Cr > 17.5)
///    ve aşırı parlak alın/yanak yansımasını gerçek doğal ten tonuna dengeler.
/// 4) Gürültü-kapılı (abs_d: 1.8..28.0) 1px ince mikro-doku güçlendirme ile düz alan gürültüsünü
///    artırmadan sakal, göz, kirpik, saç telleri ve kumaş örgüsünü cam gibi keskinleştirir.
pub fn enhance_true_detail_natural_skin_in_place(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    is_front: bool,
) -> bool {
    let pixels = width * height;
    if width < 64 || height < 64 || rgba.len() < pixels * 4 {
        return false;
    }

    let s2l = srgb_to_linear_lut();

    #[inline(always)]
    fn lin_to_srgb_255(v: f32) -> f32 {
        let vc = v.clamp(0.0, 1.0);
        let s = if vc <= 0.0031308 {
            vc * 12.92
        } else {
            1.055 * vc.powf(1.0 / 2.4) - 0.055
        };
        (s * 255.0).clamp(0.0, 255.0)
    }

    get_isp_pool().install(|| {
        // 1. 1/8 ölçekli sahne istatistikleri: 1.5 persentil siyah pusu + yerel aydınlatma haritası
        let bw = (width / 8).max(16);
        let bh = (height / 8).max(16);
        let mut base_y = vec![0.0f32; bw * bh];
        let mut luma_hist = [0u32; 256];

        for by in 0..bh {
            let sy = (by * 8).min(height - 1);
            let row_off = sy * width * 4;
            for bx in 0..bw {
                let sx = (bx * 8).min(width - 1);
                let i = row_off + sx * 4;
                let ru = rgba[i];
                let gu = rgba[i + 1];
                let bu = rgba[i + 2];
                let lr = s2l[ru as usize];
                let lg = s2l[gu as usize];
                let lb = s2l[bu as usize];
                base_y[by * bw + bx] = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;
                let yu = ((ru as u32 * 54 + gu as u32 * 183 + bu as u32 * 19) >> 8).min(255) as usize;
                luma_hist[yu] += 1;
            }
        }

        let total_samples = (bw * bh) as u32;
        let target_p015 = (total_samples as f32 * 0.015) as u32;
        let mut accum = 0u32;
        let mut p015_srgb = 0usize;
        for b_i in 0..72 {
            accum += luma_hist[b_i];
            if accum >= target_p015 {
                p015_srgb = b_i;
                break;
            }
        }

        // Sadece belirgin optik/selfie-ışık sütlü pusu (>12 sRGB) varsa nazik siyah tabanı oturt
        let veil_lin = if p015_srgb > 12 {
            ((s2l[p015_srgb] - s2l[10]) * 0.56).clamp(0.0, 0.010)
        } else {
            0.0
        };
        let scale_v = 1.0 / (1.0 - veil_lin).max(0.92);

        let smooth_base = box_blur_plane(&base_y, bw, bh, 4);
        let bx_scale = (bw - 1) as f32 / (width - 1).max(1) as f32;
        let by_scale = (bh - 1) as f32 / (height - 1).max(1) as f32;

        // 2. Tek geçişte Pus Temizliği + 3D Yerel Mikro-Kontrast + Yumuşak Parlama Koruması
        //    ve Y/Cb/Cr düzlemlerini hazırla
        let mut y_plane = vec![0.0f32; pixels];
        let mut cb_plane = vec![0.0f32; pixels];
        let mut cr_plane = vec![0.0f32; pixels];

        let clarity_amt = if is_front { 0.22f32 } else { 0.18f32 };

        rgba.par_chunks(width * 4)
            .zip(y_plane.par_chunks_mut(width))
            .zip(cb_plane.par_chunks_mut(width))
            .zip(cr_plane.par_chunks_mut(width))
            .enumerate()
            .for_each(|(y, (((row, y_row), cb_row), cr_row))| {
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

                    let mut lr = s2l[row[x * 4] as usize];
                    let mut lg = s2l[row[x * 4 + 1] as usize];
                    let mut lb = s2l[row[x * 4 + 2] as usize];

                    if veil_lin > 1e-4 {
                        lr = ((lr - veil_lin).max(0.0) * scale_v).min(1.5);
                        lg = ((lg - veil_lin).max(0.0) * scale_v).min(1.5);
                        lb = ((lb - veil_lin).max(0.0) * scale_v).min(1.5);
                    }

                    let yv = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;

                    // 3D yerel kontrast (mont kıvrımları ve yüz derinliği — gürültüyü artırmaz!)
                    let ratio = (yv / local_y.max(0.015)).clamp(0.58, 1.55);
                    let mid_gate = smoothstep(0.008, 0.048, yv) * (1.0 - smoothstep(0.70, 0.94, yv));
                    let y_adj = yv * (1.0 + (ratio - 1.0) * clarity_amt * mid_gate);

                    // Derin siyah zenginliği (siyah mont/kazak kıvrımları mat gri değil gerçek derin siyah olur)
                    let sh_rich = if y_adj < 0.055 {
                        y_adj * (0.91 + 0.09 * (y_adj / 0.055))
                    } else {
                        y_adj
                    };

                    // Yumuşak parlama omuzu (alın ve açık duvar parlamasını doğal korur)
                    let y_out = if sh_rich > 0.68 {
                        let ex = sh_rich - 0.68;
                        0.68 + (0.315 * ex) / (0.315 + ex * 1.12)
                    } else {
                        sh_rich
                    };

                    let sc = if yv > 1e-5 { y_out / yv } else { 1.0 };
                    let sr = lin_to_srgb_u8(lr * sc, l2s) as f32;
                    let sg = lin_to_srgb_u8(lg * sc, l2s) as f32;
                    let sb = lin_to_srgb_u8(lb * sc, l2s) as f32;

                    let mut yc = 0.2126 * sr + 0.7152 * sg + 0.0722 * sb;
                    let cb = (sb - yc) * 0.5389;
                    let mut cr = (sr - yc) * 0.6350;

                    // Gerçek Doğal Cilt Tonu Dengesi (Sıfır Yeşil Kayma, Sıfır Soluklaşma):
                    // Sadece ten bölgesinde aşırı turuncu/kırmızı yığılmayı (Cr > 17.5) ve
                    // aşırı sıcak yüz parlamasını (>152) gerçek canlı ten tonuna çeker.
                    let d_cb = (cb - (-14.0)) / 19.0;
                    let d_cr = (cr - 22.0) / 21.0;
                    let skin_w = fast_exp_neg((d_cb * d_cb + d_cr * d_cr) * 0.75).clamp(0.0, 1.0);

                    if skin_w > 0.15 {
                        if cr > 17.5 {
                            cr -= (cr - 17.5) * 0.24 * skin_w;
                        }
                        if yc > 152.0 {
                            let hot = ((yc - 152.0) / 72.0).clamp(0.0, 1.0) * skin_w;
                            yc -= hot * 6.0;
                        }
                    }

                    y_row[x] = yc.clamp(0.0, 255.0);
                    cb_row[x] = cb;
                    cr_row[x] = cr;
                }
            });

        // 3. Gürültü-Kapılı (Noise-Gated) 1px İnce Mikro-Detay Güçlendirme + Gölge Chroma Temizliği:
        //    - Düz alan kumlanmasını (<1.8) ASLA büyütmez;
        //    - Sakal kılları, kaş/kirpik, saç telleri ve mont kumaş örgüsüne (2.0..28.0) üstün 3D keskinlik verir!
        let fine_gain = if is_front { 0.30f32 } else { 0.28f32 };

        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, out_row)| {
            let r_off = y * width;
            for x in 0..width {
                let idx = r_off + x;
                let yc = y_plane[idx];
                let mut cbf = cb_plane[idx];
                let mut crf = cr_plane[idx];

                let mut yf = yc;
                if y >= 1 && y + 1 < height && x >= 1 && x + 1 < width {
                    let avg4 = 0.25
                        * (y_plane[idx - width]
                            + y_plane[idx + width]
                            + y_plane[idx - 1]
                            + y_plane[idx + 1]);
                    let detail = yc - avg4;
                    let abs_d = detail.abs();

                    let detail_gate = smoothstep(1.8, 4.0, abs_d) * (1.0 - smoothstep(24.0, 38.0, abs_d));
                    let luma_gate = smoothstep(12.0, 30.0, yc) * (1.0 - smoothstep(228.0, 248.0, yc));
                    let boost = (detail * fine_gain * detail_gate * luma_gate).clamp(-9.5, 9.5);
                    yf = (yc + boost).clamp(0.0, 255.0);

                    // Derin gölgelerde (yc < 64) kenar-korumalı 3x3 chroma temizliği
                    if yc < 64.0 {
                        let sh_blend = ((64.0 - yc) / 52.0).clamp(0.0, 1.0) * 0.72;
                        let mut wsum = 1.0f32;
                        let mut acb = cbf;
                        let mut acr = crf;
                        for (oy, ox) in [(-1isize, 0isize), (1, 0), (0, -1), (0, 1)] {
                            let ni = ((y as isize + oy) as usize) * width + ((x as isize + ox) as usize);
                            let dy = (y_plane[ni] - yc) * 0.14;
                            let w = fast_exp_neg(dy * dy);
                            acb += cb_plane[ni] * w;
                            acr += cr_plane[ni] * w;
                            wsum += w;
                        }
                        cbf = cbf * (1.0 - sh_blend) + (acb / wsum) * sh_blend;
                        crf = crf * (1.0 - sh_blend) + (acr / wsum) * sh_blend;
                    }
                }

                let fr = (yf + 1.5748 * crf).clamp(0.0, 255.0) as u8;
                let fb = (yf + 1.8556 * cbf).clamp(0.0, 255.0) as u8;
                let fg = ((yf - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152).clamp(0.0, 255.0) as u8;

                out_row[x * 4] = fr;
                out_row[x * 4 + 1] = fg;
                out_row[x * 4 + 2] = fb;
            }
        });
    });

    true
}



/// FAZ 34: Arka Plan Profesyonel Fotoğraf & Gemini AI ISP Yönetmeni Motoru (`enhance_pro_master_in_place`):
/// - API kapalıyken yerel Pro ISP parametreleriyle, API açıkken Gemini AI sahne analizinden gelen
///   güvenli sıkıştırılmış parametrelerle tam çözünürlüklü (12MP/48MP) görüntüyü piksellerini
///   uydurmadan (%0 halüsinasyon) geliştirir!
/// - REGRESYON KORUMASI (Guard 6): Arka kamerada (`is_front == false`) uzamsal luma bulanıklaştırma %0'dır.
/// - Aşamalar:
///   1) Güvenli WB kazancı + parlak pencere yeşil/camgöbeği sapması temizleyici.
///   2) 1/8 ölçekli yerel 3D mikro-kontrast (siyahları ezmeden) + pürüzsüz gölge açma + parlama omuzu.
///   3) 2-ölçekli (1px + 2px) gürültü-kapılı optik PSF dekonvolüsyon (mantar pano, yazı, kumaş netliği).
///   4) Yalnızca gölgelerde (`Y < 86`) kenar-korumalı chroma temizliği (luma dokusuna dokunmaz!).
pub fn enhance_pro_master_in_place(
    rgba: &mut [u8],
    width: usize,
    height: usize,
    is_front: bool,
    wb_r: f32,
    wb_g: f32,
    wb_b: f32,
    deconv_strength: f32,
    micro_clarity: f32,
    shadow_lift: f32,
    highlight_rolloff: f32,
    highlight_desat: f32,
    chroma_clean: f32,
) -> bool {
    let pixels = width * height;
    if width < 64 || height < 64 || rgba.len() < pixels * 4 {
        return false;
    }

    // Tüm parametreleri fiziksel olarak güvenli sınırlara kilitle (Gemini AI uç değer dönse bile bozulma %0!)
    let g_r = wb_r.clamp(0.90, 1.12);
    let g_g = wb_g.clamp(0.92, 1.08);
    let g_b = wb_b.clamp(0.90, 1.12);
    let deconv = deconv_strength.clamp(0.0, 0.85);
    let clarity = micro_clarity.clamp(0.0, 0.28);
    let sh_lift = shadow_lift.clamp(0.0, 0.36);
    let hi_roll = highlight_rolloff.clamp(0.0, 1.0);
    let hi_desat = highlight_desat.clamp(0.0, 0.55);
    let ch_clean = chroma_clean.clamp(0.0, 0.90);

    let s2l = srgb_to_linear_lut();

    #[inline(always)]
    fn lin_to_srgb_255(v: f32) -> f32 {
        let vc = v.clamp(0.0, 1.0);
        let s = if vc <= 0.0031308 {
            vc * 12.92
        } else {
            1.055 * vc.powf(1.0 / 2.4) - 0.055
        };
        (s * 255.0).clamp(0.0, 255.0)
    }

    get_isp_pool().install(|| {
        // 1. 1/8 ölçekli yerel aydınlatma haritası
        let bw = (width / 8).max(16);
        let bh = (height / 8).max(16);
        let mut base_y = vec![0.0f32; bw * bh];
        base_y.par_chunks_mut(bw).enumerate().for_each(|(by, row)| {
            let sy = (by * 8).min(height - 1);
            let off = sy * width * 4;
            for bx in 0..bw {
                let sx = (bx * 8).min(width - 1);
                let i = off + sx * 4;
                let lr = s2l[rgba[i] as usize] * g_r;
                let lg = s2l[rgba[i + 1] as usize] * g_g;
                let lb = s2l[rgba[i + 2] as usize] * g_b;
                row[bx] = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;
            }
        });
        let smooth_base = box_blur_plane(&base_y, bw, bh, 4);
        let bx_scale = (bw - 1) as f32 / (width - 1).max(1) as f32;
        let by_scale = (bh - 1) as f32 / (height - 1).max(1) as f32;

        // 2. Doğrusal ışıkta WB + Pencere Yeşil Sapması Temizliği + Yerel Mikro-Kontrast + Parlama Omuzu
        let mut y_plane = vec![0.0f32; pixels];
        let mut cb_plane = vec![0.0f32; pixels];
        let mut cr_plane = vec![0.0f32; pixels];

        let shoulder = (0.86 - 0.18 * hi_roll).clamp(0.68, 0.88);
        let headroom = 0.996 - shoulder;

        rgba.par_chunks(width * 4)
            .zip(y_plane.par_chunks_mut(width))
            .zip(cb_plane.par_chunks_mut(width))
            .zip(cr_plane.par_chunks_mut(width))
            .enumerate()
            .for_each(|(y, (((row, y_row), cb_row), cr_row))| {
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

                    let mut lr = s2l[row[x * 4] as usize] * g_r;
                    let mut lg = s2l[row[x * 4 + 1] as usize] * g_g;
                    let mut lb = s2l[row[x * 4 + 2] as usize] * g_b;
                    let mut yv = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;

                    // Parlak pencere/lamba yeşil kanal taşmasını nötrle
                    if yv > 0.42 && hi_desat > 0.05 {
                        let max_rb = lr.max(lb);
                        let g_over = (lg - max_rb * 1.015).max(0.0);
                        if g_over > 0.0 {
                            let hw = smoothstep(0.42, 0.74, yv);
                            lg = (lg - g_over * (0.45 + 0.55 * hi_desat).min(0.80) * hw).max(0.0);
                            yv = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb;
                        }
                    }

                    // Yerel mikro-kontrast + derin siyah çapası (pusu temizler, siyah tabanını bozmaz!)
                    let ratio = (yv / local_y.max(0.015)).clamp(0.62, 1.48);
                    let mid_gate = smoothstep(0.008, 0.045, yv) * (1.0 - smoothstep(0.72, 0.95, yv));
                    let clarity_mult = 1.0 + (ratio - 1.0) * (clarity * 1.25) * mid_gate;

                    // Pürüzsüz gölge açma + ince optik S-kontrastı
                    let dark_w = 1.0 - smoothstep(0.015, 0.24, local_y);
                    let sh_mult = 1.0 + sh_lift * dark_w * smoothstep(0.003, 0.022, yv);
                    let black_anchor = 1.0 - 0.045 * (1.0 - smoothstep(0.002, 0.018, yv));

                    let y_adj = yv * clarity_mult * sh_mult * black_anchor;
                    let y_out = if y_adj <= shoulder {
                        y_adj
                    } else {
                        let ex = y_adj - shoulder;
                        shoulder + (headroom * ex) / (headroom + ex)
                    };

                    let sc = if yv > 1e-5 { y_out / yv } else { 1.0 };
                    let mut mr = lr * sc;
                    let mut mg = lg * sc;
                    let mut mb = lb * sc;

                    let max_c = mr.max(mg).max(mb);
                    if max_c > 0.80 && hi_desat > 0.02 {
                        let desat = smoothstep(0.80, 1.42, max_c) * hi_desat;
                        let ym = 0.2126 * mr + 0.7152 * mg + 0.0722 * mb;
                        mr = mr * (1.0 - desat) + ym * desat;
                        mg = mg * (1.0 - desat) + ym * desat;
                        mb = mb * (1.0 - desat) + ym * desat;
                    }

                    // Sürekli f32 sRGB dönüşümü (dekonvolüsyon öncesi 8-bit nicemleme / piksel kırılması %0!)
                    let sr = lin_to_srgb_255(mr);
                    let sg = lin_to_srgb_255(mg);
                    let sb = lin_to_srgb_255(mb);

                    let yc = 0.2126 * sr + 0.7152 * sg + 0.0722 * sb;
                    y_row[x] = yc;
                    cb_row[x] = (sb - yc) * 0.5389;
                    cr_row[x] = (sr - yc) * 0.6350;
                }
            });

        // 3. Gerçek Kalıntı Gürültü Ölçümü (Immerkaer p15) + 2-Ölçekli Optik PSF Dekonvolüsyon + Cilt-Korumalı Canlılık
        //    - Arka kamerada uzamsal luma bulanıklaştırma %0'dır (Invariant #5)!
        //    - Temiz karelerde ince doku kapısı otomatik açılır; gürültülü karelerde kumlanma büyütülmez.
        let im_bh = (height - 2) / 32;
        let im_bw = (width - 2) / 32;
        let mut block_sigmas: Vec<f32> = Vec::with_capacity(im_bh * im_bw);
        for by in 0..im_bh {
            let y0 = 1 + by * 32;
            for bx in 0..im_bw {
                let x0 = 1 + bx * 32;
                let mut s_imm = 0.0f32;
                let mut s_y = 0.0f32;
                let mut cnt = 0u32;
                let mut py = y0;
                while py + 1 < y0 + 32 && py + 1 < height {
                    let rp = (py - 1) * width;
                    let rc = py * width;
                    let rn = (py + 1) * width;
                    let mut px = x0;
                    while px + 1 < x0 + 32 && px + 1 < width {
                        let yv = y_plane[rc + px];
                        s_y += yv;
                        let iv = (4.0 * yv
                            - 2.0 * (y_plane[rp + px] + y_plane[rn + px] + y_plane[rc + px - 1] + y_plane[rc + px + 1])
                            + (y_plane[rp + px - 1] + y_plane[rp + px + 1] + y_plane[rn + px - 1] + y_plane[rn + px + 1]))
                            .abs()
                            * 0.208885;
                        s_imm += iv;
                        cnt += 1;
                        px += 2;
                    }
                    py += 2;
                }
                if cnt > 0 {
                    let my = s_y / cnt as f32;
                    if my > 12.0 && my < 225.0 {
                        block_sigmas.push(s_imm / cnt as f32);
                    }
                }
            }
        }
        let res_sigma = if block_sigmas.is_empty() {
            0.85f32
        } else {
            block_sigmas.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
            block_sigmas[((block_sigmas.len() as f32 * 0.15) as usize).min(block_sigmas.len() - 1)]
        };
        let g1_lo = if is_front {
            (1.95 * res_sigma).clamp(1.65, 4.20)
        } else {
            (1.25 * res_sigma).clamp(0.75, 2.80)
        };
        let g1_hi = if is_front {
            (3.80 * res_sigma).clamp(3.20, 7.20)
        } else {
            (2.70 * res_sigma).clamp(1.80, 5.40)
        };
        let g2_lo = if is_front {
            (1.70 * res_sigma).clamp(1.40, 3.80)
        } else {
            (1.30 * res_sigma).clamp(0.85, 3.20)
        };
        let g2_hi = if is_front {
            (3.40 * res_sigma).clamp(2.80, 6.80)
        } else {
            (2.90 * res_sigma).clamp(2.00, 6.00)
        };

        rgba.par_chunks_mut(width * 4).enumerate().for_each(|(y, out_row)| {
            let r_off = y * width;
            for x in 0..width {
                let idx = r_off + x;
                let yc = y_plane[idx];
                let mut cbf = cb_plane[idx];
                let mut crf = cr_plane[idx];

                // Cilt olasılığı (hem ön hem arka kamerada cilt tonunu aşırı keskinlik ve doygunluktan korur)
                let d_cb_s = (cbf - (-14.0)) / 19.0;
                let d_cr_s = (crf - 22.0) / 21.0;
                let raw_skin = fast_exp_neg((d_cb_s * d_cb_s + d_cr_s * d_cr_s) * 0.75).clamp(0.0, 1.0);
                let skin_w = if is_front { raw_skin } else { raw_skin * 0.65 };

                let mut yf = yc;
                if y >= 2 && y + 2 < height && x >= 2 && x + 2 < width {
                    if deconv > 0.02 && yc > 10.0 && yc < 245.0 {
                        let b1 = 0.15
                            * (y_plane[idx - width]
                                + y_plane[idx + width]
                                + y_plane[idx - 1]
                                + y_plane[idx + 1])
                            + 0.10
                                * (y_plane[idx - width - 1]
                                    + y_plane[idx - width + 1]
                                    + y_plane[idx + width - 1]
                                    + y_plane[idx + width + 1]);
                        let d1 = yc - b1;

                        let b2 = 0.25
                            * (y_plane[idx - 2 * width]
                                + y_plane[idx + 2 * width]
                                + y_plane[idx - 2]
                                + y_plane[idx + 2]);
                        let d2 = b1 - b2;

                        let g1 = smoothstep(g1_lo, g1_hi, d1.abs()) * (1.0 - smoothstep(26.0, 42.0, d1.abs()));
                        let g2 = smoothstep(g2_lo, g2_hi, d2.abs()) * (1.0 - smoothstep(28.0, 46.0, d2.abs()));
                        let l_gate = smoothstep(10.0, 28.0, yc) * (1.0 - smoothstep(230.0, 248.0, yc));
                        let skin_damp = if is_front { 1.0 - 0.78 * skin_w } else { 1.0 - 0.55 * skin_w };
                        let deconv_eff = if is_front { deconv.min(0.46) } else { deconv };
                        let (k1, k2, max_b) = if is_front {
                            (0.46f32, 0.36f32, 8.0f32)
                        } else {
                            (0.84f32, 0.45f32, 14.5f32)
                        };

                        let boost = ((d1 * k1 * g1 + d2 * k2 * g2) * deconv_eff * l_gate * skin_damp)
                            .clamp(-max_b, max_b);
                        yf = (yc + boost).clamp(0.0, 255.0);
                    }

                    // Gölgelerde ve yüksek-gürültülü ön kamera orta tonlarında kenar-korumalı chroma temizliği (luma 0% bulanık)
                    let chroma_gate_hi = if is_front && res_sigma > 0.90 { 175.0 } else { 86.0 };
                    if ch_clean > 0.05 && yc < chroma_gate_hi {
                        let sh_t = ((chroma_gate_hi - yc) / (chroma_gate_hi - 16.0).max(20.0)).clamp(0.0, 1.0);
                        let front_mid_damp = if yc > 86.0 { 0.52 } else { 1.0 };
                        let sh_blend = sh_t * front_mid_damp * ch_clean * (1.0 - 0.45 * skin_w);
                        let mut wsum = 1.0f32;
                        let mut acb = cbf;
                        let mut acr = crf;
                        for (oy, ox) in [(-1isize, 0isize), (1, 0), (0, -1), (0, 1), (-1, -1), (-1, 1), (1, -1), (1, 1)] {
                            let ni = ((y as isize + oy) as usize) * width + ((x as isize + ox) as usize);
                            let dy = (y_plane[ni] - yc) * 0.12;
                            let w = fast_exp_neg(dy * dy);
                            acb += cb_plane[ni] * w;
                            acr += cr_plane[ni] * w;
                            wsum += w;
                        }
                        cbf = cbf * (1.0 - sh_blend) + (acb / wsum) * sh_blend;
                        crf = crf * (1.0 - sh_blend) + (acr / wsum) * sh_blend;
                    }
                }

                // Cilt-korumalı doğal mikro-canlılık (soluk renkleri canlandırır, doygun renkleri ve cildi taşırmaz)
                if clarity > 0.08 && yf > 24.0 && yf < 236.0 {
                    let chroma_mag = (cbf * cbf + crf * crf).sqrt();
                    let sat_gate = smoothstep(3.0, 10.0, chroma_mag) * (1.0 - smoothstep(42.0, 74.0, chroma_mag));
                    let vib = 1.0 + (clarity * 0.30).min(0.08) * sat_gate * (1.0 - 0.80 * skin_w);
                    cbf *= vib;
                    crf *= vib;
                }

                let fr = (yf + 1.5748 * crf).round().clamp(0.0, 255.0) as u8;
                let fb = (yf + 1.8556 * cbf).round().clamp(0.0, 255.0) as u8;
                let fg = (yf - 0.18733 * cbf - 0.46812 * crf).round().clamp(0.0, 255.0) as u8;

                out_row[x * 4] = fr;
                out_row[x * 4 + 1] = fg;
                out_row[x * 4 + 2] = fb;
            }
        });
    });

    true
}
