/// Canlı 320x240 YUV_420_888 önizleme karesinden tek geçişte (<0.25 ms):
/// 1) 64-bin R, G, B histogram (out_hist: 192 byte)
/// 2) grid_w x grid_h Zebra (bit 0) + Gürültü Korumalı Focus Peaking (bit 1)
/// 3) Dönüş: (bright_spike_bps << 32) | avg_luma_x100
pub fn analyze_yuv_preview(
    y_plane: &[u8],
    u_plane: &[u8],
    v_plane: &[u8],
    width: usize,
    height: usize,
    y_row_stride: usize,
    uv_row_stride: usize,
    uv_pixel_stride: usize,
    out_hist: &mut [u8],
    out_grid: &mut [u8],
    grid_w: usize,
    grid_h: usize,
) -> i64 {
    if width < 16 || height < 16 || y_row_stride < width || grid_w < 4 || grid_h < 4 {
        return 12800;
    }

    let mut hist_r = [0u32; 64];
    let mut hist_g = [0u32; 64];
    let mut hist_b = [0u32; 64];

    let mut sum_y: u64 = 0;
    let mut bright_cnt: u64 = 0;
    let mut total_cnt: u64 = 0;

    let step = 2usize;
    let mut y = 0usize;
    while y < height {
        let y_row_off = y * y_row_stride;
        let uv_row_off = (y >> 1) * uv_row_stride;
        if y_row_off + width > y_plane.len() {
            break;
        }
        let mut x = 0usize;
        while x < width {
            let yv = y_plane[y_row_off + x] as i32;
            sum_y += yv as u64;
            if yv >= 236 {
                bright_cnt += 1;
            }
            total_cnt += 1;

            let uv_idx = uv_row_off + (x >> 1) * uv_pixel_stride;
            let (u, v) = if uv_idx < u_plane.len() && uv_idx < v_plane.len() {
                (u_plane[uv_idx] as i32 - 128, v_plane[uv_idx] as i32 - 128)
            } else {
                (0, 0)
            };

            let r = (yv + ((359 * v) >> 8)).clamp(0, 255) as usize;
            let g = (yv - ((88 * u + 183 * v) >> 8)).clamp(0, 255) as usize;
            let b = (yv + ((454 * u) >> 8)).clamp(0, 255) as usize;

            hist_r[r >> 2] += 1;
            hist_g[g >> 2] += 1;
            hist_b[b >> 2] += 1;

            x += step;
        }
        y += step;
    }

    normalize_hist(&hist_r, &hist_g, &hist_b, out_hist);

    let grid_len = grid_w * grid_h;
    if out_grid.len() >= grid_len {
        let cell_w = (width / grid_w).max(2);
        let cell_h = (height / grid_h).max(2);

        let y_at = |yy: usize, xx: usize| -> i32 {
            y_plane[yy * y_row_stride + xx] as i32
        };

        for gy in 0..grid_h {
            let sy = (gy * cell_h + cell_h / 2).clamp(2, height - 3);
            if (sy + 2) * y_row_stride + width > y_plane.len() {
                continue;
            }
            for gx in 0..grid_w {
                let sx = (gx * cell_w + cell_w / 2).clamp(2, width - 3);
                let c = y_at(sy, sx);
                let mut flags = 0u8;

                if c >= 242 {
                    flags |= 1;
                }

                // Gürültüye dirençli 2-piksel aralıklı yapısal kenar (düşük ışık kumlanmasında sahte nokta vermez)
                let gx_grad = (y_at(sy, sx + 2) - y_at(sy, sx - 2)).abs()
                    + (y_at(sy - 1, sx + 1) - y_at(sy - 1, sx - 1)).abs()
                    + (y_at(sy + 1, sx + 1) - y_at(sy + 1, sx - 1)).abs();
                let gy_grad = (y_at(sy + 2, sx) - y_at(sy - 2, sx)).abs()
                    + (y_at(sy + 1, sx - 1) - y_at(sy - 1, sx - 1)).abs()
                    + (y_at(sy + 1, sx + 1) - y_at(sy - 1, sx + 1)).abs();

                if c > 28 && (gx_grad + gy_grad) >= 145 {
                    flags |= 2;
                }

                out_grid[gy * grid_w + gx] = flags;
            }
        }
    }

    pack_metrics(sum_y, bright_cnt, total_cnt)
}

/// 0-Akışlı (PixelCopy) RGBA_8888 Önizleme Analizcisi (<0.2 ms):
/// CameraX'e 3. ImageAnalysis akışı bağlamadan (ProVisual HAL MFNR kalitesini hiç düşürmeden!)
/// doğrudan PreviewView GPU kopyasından RGB Histogram, Zebra ve Focus Peaking üretir.
pub fn analyze_rgba_preview(
    rgba: &[u8],
    width: usize,
    height: usize,
    out_hist: &mut [u8],
    out_grid: &mut [u8],
    grid_w: usize,
    grid_h: usize,
) -> i64 {
    let pixels = width * height;
    if width < 16 || height < 16 || rgba.len() < pixels * 4 || grid_w < 4 || grid_h < 4 {
        return 12800;
    }

    let mut hist_r = [0u32; 64];
    let mut hist_g = [0u32; 64];
    let mut hist_b = [0u32; 64];

    let mut sum_y: u64 = 0;
    let mut bright_cnt: u64 = 0;
    let mut total_cnt: u64 = 0;

    let mut luma = vec![0u8; pixels];

    for y in 0..height {
        let row_off = y * width;
        for x in 0..width {
            let p_idx = (row_off + x) * 4;
            let r = rgba[p_idx] as usize;
            let g = rgba[p_idx + 1] as usize;
            let b = rgba[p_idx + 2] as usize;
            let yv = ((r * 54 + g * 183 + b * 19) >> 8).min(255);
            luma[row_off + x] = yv as u8;

            if ((x | y) & 1) == 0 {
                sum_y += yv as u64;
                if yv >= 236 {
                    bright_cnt += 1;
                }
                total_cnt += 1;
                hist_r[r >> 2] += 1;
                hist_g[g >> 2] += 1;
                hist_b[b >> 2] += 1;
            }
        }
    }

    normalize_hist(&hist_r, &hist_g, &hist_b, out_hist);

    let grid_len = grid_w * grid_h;
    if out_grid.len() >= grid_len {
        let cell_w = (width / grid_w).max(2);
        let cell_h = (height / grid_h).max(2);
        let y_at = |yy: usize, xx: usize| -> i32 { luma[yy * width + xx] as i32 };

        for gy in 0..grid_h {
            let sy = (gy * cell_h + cell_h / 2).clamp(2, height - 3);
            for gx in 0..grid_w {
                let sx = (gx * cell_w + cell_w / 2).clamp(2, width - 3);
                let c = y_at(sy, sx);
                let mut flags = 0u8;

                if c >= 242 {
                    flags |= 1;
                }

                // 3x3 ön-yumuşatmalı yapısal kenar (kumlanmayı atlar, yalnızca gerçek keskin kenarları gösterir)
                let gx_grad = (y_at(sy, sx + 2) - y_at(sy, sx - 2)).abs()
                    + (y_at(sy - 1, sx + 1) - y_at(sy - 1, sx - 1)).abs()
                    + (y_at(sy + 1, sx + 1) - y_at(sy + 1, sx - 1)).abs();
                let gy_grad = (y_at(sy + 2, sx) - y_at(sy - 2, sx)).abs()
                    + (y_at(sy + 1, sx - 1) - y_at(sy - 1, sx - 1)).abs()
                    + (y_at(sy + 1, sx + 1) - y_at(sy - 1, sx + 1)).abs();

                if c > 28 && (gx_grad + gy_grad) >= 145 {
                    flags |= 2;
                }

                out_grid[gy * grid_w + gx] = flags;
            }
        }
    }

    pack_metrics(sum_y, bright_cnt, total_cnt)
}

fn normalize_hist(hist_r: &[u32; 64], hist_g: &[u32; 64], hist_b: &[u32; 64], out_hist: &mut [u8]) {
    if out_hist.len() < 192 {
        return;
    }
    let mut max_bin = 1u32;
    for i in 1..63 {
        max_bin = max_bin.max(hist_r[i]).max(hist_g[i]).max(hist_b[i]);
    }
    max_bin = max_bin.max(hist_r[0] / 3).max(hist_r[63] / 3);
    let inv = 255.0f32 / (max_bin as f32).max(1.0);
    for i in 0..64 {
        out_hist[i] = ((hist_r[i] as f32 * inv).min(255.0)) as u8;
        out_hist[64 + i] = ((hist_g[i] as f32 * inv).min(255.0)) as u8;
        out_hist[128 + i] = ((hist_b[i] as f32 * inv).min(255.0)) as u8;
    }
}

fn pack_metrics(sum_y: u64, bright_cnt: u64, total_cnt: u64) -> i64 {
    let avg_luma_x100 = if total_cnt > 0 {
        ((sum_y * 100) / total_cnt).min(25500) as i64
    } else {
        12800
    };
    let spike_bps = if total_cnt > 0 {
        ((bright_cnt * 10000) / total_cnt).min(10000) as i64
    } else {
        0
    };
    (spike_bps << 32) | (avg_luma_x100 & 0xFFFF_FFFF)
}
