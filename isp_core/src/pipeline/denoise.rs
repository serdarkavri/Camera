use super::types::RgbPixel;
use rayon::prelude::*;

#[inline(always)]
fn skin_confidence(cb: f32, cr: f32) -> f32 {
    let d_cb = (cb - (-0.075)) / 0.068;
    let d_cr = (cr - 0.115) / 0.078;
    let dist2 = d_cb * d_cb + d_cr * d_cr;
    (-dist2 * 0.85).exp().clamp(0.0, 1.0)
}

pub fn denoise_ycbcr_edge_preserving(
    rgb: &mut [RgbPixel],
    width: usize,
    height: usize,
    strength: f32,
) {
    if width < 8 || height < 8 {
        return;
    }

    let len = width * height;
    let mut y_plane = vec![0.0f32; len];
    let mut cb_plane = vec![0.0f32; len];
    let mut cr_plane = vec![0.0f32; len];

    y_plane
        .par_iter_mut()
        .zip(cb_plane.par_iter_mut())
        .zip(cr_plane.par_iter_mut())
        .zip(rgb.par_iter())
        .for_each(|(((y_out, cb_out), cr_out), p)| {
            let y = 0.2126 * p.r + 0.7152 * p.g + 0.0722 * p.b;
            let cb = (p.b - y) / 1.8556;
            let cr = (p.r - y) / 1.5748;
            *y_out = y;
            *cb_out = cb;
            *cr_out = cr;
        });

    let mut y_denoised = y_plane.clone();
    let mut cb_denoised = cb_plane.clone();
    let mut cr_denoised = cr_plane.clone();

    let s = strength.clamp(0.05, 1.0);
    let base_sigma_luma = 0.013 * s;
    let base_sigma_chroma = 0.145 * s.max(0.32);

    y_denoised
        .par_chunks_mut(width)
        .zip(cb_denoised.par_chunks_mut(width))
        .zip(cr_denoised.par_chunks_mut(width))
        .enumerate()
        .for_each(|(y, ((y_row, cb_row), cr_row))| {
            if y < 3 || y >= height - 3 {
                return;
            }
            for x in 3..(width - 3) {
                let c_idx = y * width + x;
                let cy = y_plane[c_idx];
                let ccb = cb_plane[c_idx];
                let ccr = cr_plane[c_idx];

                let skin_w = skin_confidence(ccb, ccr);
                let shadow_w = ((0.20 - cy).max(0.0) / 0.20).clamp(0.0, 1.0);

                // 1. Asama: Genis 7x7 Chroma (Cb/Cr) temizligi (renk kumlanmasini netligi bozmadan siler)
                let sigma_c = base_sigma_chroma * (1.0 + shadow_w * 1.10);
                let inv_2_sc2 = 1.0 / (2.0 * sigma_c * sigma_c + 1e-7);

                let mut wc_sum = 0.0f32;
                let mut acc_cb = 0.0f32;
                let mut acc_cr = 0.0f32;

                for ky in [-3isize, -2, -1, 0, 1, 2, 3] {
                    let ny = (y as isize + ky) as usize;
                    let row_off = ny * width;
                    for kx in [-3isize, -2, -1, 0, 1, 2, 3] {
                        let nx = (x as isize + kx) as usize;
                        let n_idx = row_off + nx;

                        let ny_val = y_plane[n_idx];
                        let ncb_val = cb_plane[n_idx];
                        let ncr_val = cr_plane[n_idx];

                        let dy = ny_val - cy;
                        let dcb = ncb_val - ccb;
                        let dcr = ncr_val - ccr;
                        let dist2 = dy * dy * 3.8 + dcb * dcb + dcr * dcr;
                        let spatial = 1.0 / (1.0 + 0.18 * ((kx * kx + ky * ky) as f32));
                        let wc = spatial * (-dist2 * inv_2_sc2).exp();

                        acc_cb += ncb_val * wc;
                        acc_cr += ncr_val * wc;
                        wc_sum += wc;
                    }
                }

                // 2. Asama: Kenar koruyucu 3x3 Luma filtresi
                let sigma_y = base_sigma_luma * (1.0 + shadow_w * 0.45);
                let inv_2_sy2 = 1.0 / (2.0 * sigma_y * sigma_y + 1e-7);

                let mut wy_sum = 0.0f32;
                let mut acc_y = 0.0f32;

                for ky in -1isize..=1 {
                    let ny = (y as isize + ky) as usize;
                    let row_off = ny * width;
                    for kx in -1isize..=1 {
                        let nx = (x as isize + kx) as usize;
                        let ny_val = y_plane[row_off + nx];
                        let dy = ny_val - cy;
                        let spatial = match kx * kx + ky * ky {
                            0 => 1.0,
                            1 => 0.80,
                            _ => 0.60,
                        };
                        let wy = spatial * (-dy * dy * inv_2_sy2).exp();
                        acc_y += ny_val * wy;
                        wy_sum += wy;
                    }
                }

                let filtered_y = acc_y / wy_sum.max(1e-6);
                let detail = cy - filtered_y;
                let abs_d = detail.abs();

                let out_y = if skin_w > 0.45 {
                    if abs_d > 0.015 {
                        (cy + detail * 0.28).max(0.0)
                    } else {
                        cy * 0.68 + filtered_y * 0.32
                    }
                } else if abs_d > 0.008 {
                    (cy + detail * 0.52).max(0.0)
                } else {
                    cy * 0.72 + filtered_y * 0.28
                };

                y_row[x] = out_y;
                cb_row[x] = acc_cb / wc_sum.max(1e-6);
                cr_row[x] = acc_cr / wc_sum.max(1e-6);
            }
        });

    rgb.par_iter_mut()
        .zip(y_denoised.par_iter())
        .zip(cb_denoised.par_iter())
        .zip(cr_denoised.par_iter())
        .for_each(|(((p, &y), &cb), &cr)| {
            let r = y + 1.5748 * cr;
            let b = y + 1.8556 * cb;
            let g = (y - 0.2126 * r - 0.0722 * b) / 0.7152;

            p.r = r.max(0.0);
            p.g = g.max(0.0);
            p.b = b.max(0.0);
        });
}
