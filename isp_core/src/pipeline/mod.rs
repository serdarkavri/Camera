pub mod raw_hdr_merge;
pub mod super_res;
pub mod analyzer;
pub mod perf;
pub mod night;
pub mod portrait;
pub mod types;
pub mod blc_bpc;
pub mod demosaic;
pub mod color;
pub mod denoise;
pub mod tonemap;
pub mod lut;

use rayon::prelude::*;
use types::{IspConfig, IspError, RgbPixel};

/// Çıktıyı ekstra Vec<u8> ayırmadan doğrudan JNI çıkış tamponuna (`out_rgba`) yazar.
pub fn process_raw_frame_into(
    raw_u16: &[u16],
    out_rgba: &mut [u8],
    width: usize,
    height: usize,
    row_stride_u16: usize,
    config: &IspConfig,
    lut_3d: Option<&lut::Lut3D>,
) -> Result<(), IspError> {
    if width < 8 || height < 8 || width % 2 != 0 || height % 2 != 0 {
        return Err(IspError::InvalidDimensions { width, height });
    }
    if row_stride_u16 < width {
        return Err(IspError::InvalidStride {
            stride: row_stride_u16,
            width,
        });
    }
    let expected_raw = (height - 1) * row_stride_u16 + width;
    if raw_u16.len() < expected_raw {
        return Err(IspError::BufferTooSmall {
            expected: expected_raw,
            actual: raw_u16.len(),
        });
    }
    let expected_out = width * height * 4;
    if out_rgba.len() < expected_out {
        return Err(IspError::BufferTooSmall {
            expected: expected_out,
            actual: out_rgba.len(),
        });
    }

    let mut linear_bayer = blc_bpc::normalize_and_correct_blc_lsc(
        raw_u16,
        width,
        height,
        row_stride_u16,
        config,
    );

    blc_bpc::correct_bad_pixels(&mut linear_bayer, width, height);

    let mut rgb_buffer = demosaic::demosaic_mhc(&linear_bayer, width, height, config.cfa);

    let wb_gains = if config.use_auto_wb {
        color::estimate_awb_gains(&rgb_buffer)
    } else {
        config.wb_gains
    };
    color::apply_white_balance(&mut rgb_buffer, wb_gains);

    color::apply_ccm(&mut rgb_buffer, &config.ccm);

    if config.denoise_strength > 0.001 {
        denoise::denoise_ycbcr_edge_preserving(
            &mut rgb_buffer,
            width,
            height,
            config.denoise_strength,
        );
    }

    let exposure_mult = 2.0f32.powf(config.exposure_ev);

    out_rgba[..expected_out]
        .par_chunks_mut(width * 4)
        .enumerate()
        .for_each(|(y, out_row)| {
            let src_row = &rgb_buffer[y * width..(y + 1) * width];
            for x in 0..width {
                let mut p = RgbPixel {
                    r: src_row[x].r * exposure_mult,
                    g: src_row[x].g * exposure_mult,
                    b: src_row[x].b * exposure_mult,
                };

                p = tonemap::aces_filmic_pixel(p);

                if let Some(lut) = lut_3d {
                    p = lut.sample_tetrahedral(p);
                }

                let r_u8 = (tonemap::linear_to_srgb(p.r) * 255.0 + 0.5).clamp(0.0, 255.0) as u8;
                let g_u8 = (tonemap::linear_to_srgb(p.g) * 255.0 + 0.5).clamp(0.0, 255.0) as u8;
                let b_u8 = (tonemap::linear_to_srgb(p.b) * 255.0 + 0.5).clamp(0.0, 255.0) as u8;

                let idx = x * 4;
                out_row[idx] = r_u8;
                out_row[idx + 1] = g_u8;
                out_row[idx + 2] = b_u8;
                out_row[idx + 3] = 255;
            }
        });

    Ok(())
}
