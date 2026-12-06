/// Canlı 320x240 YUV_420_888 önizleme karesinden tek geçişte (<0.25 ms):
/// 1) 64-bin R, G, B histogram (out_hist: 192 byte -> [R0..R63, G0..G63, B0..B63], 0..255 normalize)
/// 2) grid_w x grid_h Zebra (bit 0: Y >= 242) + Focus Peaking (bit 1: yüksek Sobel kenar gradyanı)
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

            // Hızlı tamsayı BT.601 YUV -> RGB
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

    // Histogramı 0..255 aralığına normalize et (en uç 0 ve 63. kutuların ölçeği ezmemesi için orta max al)
    if out_hist.len() >= 192 {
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

    // Zebra (bit 0) ve Focus Peaking (bit 1) ızgara haritası
    let grid_len = grid_w * grid_h;
    if out_grid.len() >= grid_len {
        let cell_w = (width / grid_w).max(2);
        let cell_h = (height / grid_h).max(2);

        for gy in 0..grid_h {
            let sy = (gy * cell_h + cell_h / 2).clamp(1, height - 2);
            let row_prev = (sy - 1) * y_row_stride;
            let row_curr = sy * y_row_stride;
            let row_next = (sy + 1) * y_row_stride;
            if row_next + width > y_plane.len() {
                continue;
            }
            for gx in 0..grid_w {
                let sx = (gx * cell_w + cell_w / 2).clamp(1, width - 2);
                let c = y_plane[row_curr + sx];
                let mut flags = 0u8;

                // Bit 0: Zebra (patlayan parlak beyaz alan >= 242)
                if c >= 242 {
                    flags |= 1;
                }

                // Bit 1: Focus Peaking (3x3 Sobel yüksek keskinlik kenarı)
                let tl = y_plane[row_prev + sx - 1] as i32;
                let tc = y_plane[row_prev + sx] as i32;
                let tr = y_plane[row_prev + sx + 1] as i32;
                let ml = y_plane[row_curr + sx - 1] as i32;
                let mr = y_plane[row_curr + sx + 1] as i32;
                let bl = y_plane[row_next + sx - 1] as i32;
                let bc = y_plane[row_next + sx] as i32;
                let br = y_plane[row_next + sx + 1] as i32;

                let grad_x = (tr + 2 * mr + br) - (tl + 2 * ml + bl);
                let grad_y = (bl + 2 * bc + br) - (tl + 2 * tc + tr);
                let mag = grad_x.abs() + grad_y.abs();
                if mag >= 135 {
                    flags |= 2;
                }

                out_grid[gy * grid_w + gx] = flags;
            }
        }
    }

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
