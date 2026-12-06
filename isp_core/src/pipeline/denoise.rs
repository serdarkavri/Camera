use super::types::RgbPixel;
use rayon::prelude::*;

pub fn denoise_ycbcr_edge_preserving(
    rgb: &mut [RgbPixel],
    width: usize,
    height: usize,
    strength: f32,
) {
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

    let sigma_luma = 0.025 * strength;
    let sigma_chroma = 0.085 * strength;
    let inv_2_sigma_luma2 = 1.0 / (2.0 * sigma_luma * sigma_luma + 1e-7);
    let inv_2_sigma_chroma2 = 1.0 / (2.0 * sigma_chroma * sigma_chroma + 1e-7);

    y_denoised
        .par_chunks_mut(width)
        .zip(cb_denoised.par_chunks_mut(width))
        .zip(cr_denoised.par_chunks_mut(width))
        .enumerate()
        .for_each(|(y, ((y_row, cb_row), cr_row))| {
            if y < 2 || y >= height - 2 {
                return;
            }
            for x in 2..(width - 2) {
                let c_idx = y * width + x;
                let cy = y_plane[c_idx];
                let ccb = cb_plane[c_idx];
                let ccr = cr_plane[c_idx];

                let mut w_y_sum = 0.0f32;
                let mut acc_y = 0.0f32;

                let mut w_c_sum = 0.0f32;
                let mut acc_cb = 0.0f32;
                let mut acc_cr = 0.0f32;

                for ky in -2isize..=2 {
                    let ny = (y as isize + ky) as usize;
                    let row_offset = ny * width;
                    for kx in -2isize..=2 {
                        let nx = (x as isize + kx) as usize;
                        let n_idx = row_offset + nx;

                        let ny_val = y_plane[n_idx];
                        let ncb_val = cb_plane[n_idx];
                        let ncr_val = cr_plane[n_idx];

                        let spatial_w = match kx * kx + ky * ky {
                            0 => 1.0,
                            1 => 0.85,
                            2 => 0.70,
                            4 => 0.50,
                            5 => 0.35,
                            _ => 0.20,
                        };

                        if kx.abs() <= 1 && ky.abs() <= 1 {
                            let dy = ny_val - cy;
                            let wy = spatial_w * (-dy * dy * inv_2_sigma_luma2).exp();
                            acc_y += ny_val * wy;
                            w_y_sum += wy;
                        }

                        let dy_guide = ny_val - cy;
                        let dcb = ncb_val - ccb;
                        let dcr = ncr_val - ccr;
                        let dist2 = dy_guide * dy_guide * 2.0 + dcb * dcb + dcr * dcr;
                        let wc = spatial_w * (-dist2 * inv_2_sigma_chroma2).exp();

                        acc_cb += ncb_val * wc;
                        acc_cr += ncr_val * wc;
                        w_c_sum += wc;
                    }
                }

                let filtered_y = acc_y / w_y_sum.max(1e-6);
                y_row[x] = cy * 0.40 + filtered_y * 0.60;
                cb_row[x] = acc_cb / w_c_sum.max(1e-6);
                cr_row[x] = acc_cr / w_c_sum.max(1e-6);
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
