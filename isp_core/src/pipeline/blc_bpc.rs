use super::types::IspConfig;
use rayon::prelude::*;

pub fn normalize_and_correct_blc_lsc(
    raw_u16: &[u16],
    width: usize,
    height: usize,
    row_stride_u16: usize,
    config: &IspConfig,
) -> Vec<f32> {
    let mut out = vec![0.0f32; width * height];
    let cx = (width as f32) * 0.5;
    let cy = (height as f32) * 0.5;
    let inv_max_r2 = 1.0 / (cx * cx + cy * cy);
    let lsc_k = config.lens_shading_strength;

    out.par_chunks_mut(width)
        .enumerate()
        .for_each(|(y, out_row)| {
            let src_row = &raw_u16[y * row_stride_u16..y * row_stride_u16 + width];
            let dy = (y as f32) - cy;
            let dy2 = dy * dy;
            let y_phase = (y & 1) << 1;

            for x in 0..width {
                let phase = y_phase | (x & 1);
                let bl = config.black_level[phase];
                let range = (config.white_level - bl).max(1.0);

                let raw_val = src_row[x] as f32;
                let mut norm = ((raw_val - bl) / range).max(0.0);

                if lsc_k > 0.0 {
                    let dx = (x as f32) - cx;
                    let r2 = (dx * dx + dy2) * inv_max_r2;
                    let gain = 1.0 + lsc_k * r2 + (lsc_k * 0.35) * r2 * r2;
                    norm *= gain;
                }

                out_row[x] = norm.min(1.0);
            }
        });

    out
}

pub fn correct_bad_pixels(bayer: &mut [f32], width: usize, height: usize) {
    let snapshot = bayer.to_vec();

    bayer
        .par_chunks_mut(width)
        .enumerate()
        .for_each(|(y, row)| {
            if y < 2 || y >= height - 2 {
                return;
            }
            for x in 2..(width - 2) {
                let idx = y * width + x;
                let center = snapshot[idx];

                let neighbors = [
                    snapshot[(y - 2) * width + (x - 2)],
                    snapshot[(y - 2) * width + x],
                    snapshot[(y - 2) * width + (x + 2)],
                    snapshot[y * width + (x - 2)],
                    snapshot[y * width + (x + 2)],
                    snapshot[(y + 2) * width + (x - 2)],
                    snapshot[(y + 2) * width + x],
                    snapshot[(y + 2) * width + (x + 2)],
                ];

                let mut min_v = f32::MAX;
                let mut max_v = f32::MIN;
                let mut sum = 0.0f32;

                for &n in &neighbors {
                    if n < min_v {
                        min_v = n;
                    }
                    if n > max_v {
                        max_v = n;
                    }
                    sum += n;
                }

                let mean = sum * 0.125;
                let tolerance = (max_v - min_v) * 0.45 + 0.03;

                if center > max_v + tolerance || center < min_v - tolerance {
                    row[x] = mean;
                }
            }
        });
}
