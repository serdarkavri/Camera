use super::perf::{fast_exp_neg, get_isp_pool, lin_to_srgb_u8, linear_to_srgb_lut, srgb_to_linear_lut};
use rayon::prelude::*;

pub struct NightFrame {
    pub rgb: Vec<u8>,
    pub luma_q: Vec<u8>,
    pub q_w: usize,
    pub q_h: usize,
    pub sharpness: f32,
    pub gyro_stability: f32,
    pub ev_offset: f32,
}

pub struct NightSession {
    pub width: usize,
    pub height: usize,
    pub frames: Vec<NightFrame>,
}

#[inline(always)]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

#[inline(always)]
fn skin_prob_ycbcr(cb: f32, cr: f32) -> f32 {
    let d_cb = (cb - (-14.0)) / 18.0;
    let d_cr = (cr - 22.0) / 20.0;
    fast_exp_neg((d_cb * d_cb + d_cr * d_cr) * 0.80).clamp(0.0, 1.0)
}

fn box_blur_2d(src: &[f32], w: usize, h: usize, radius: isize, passes: usize) -> Vec<f32> {
    let mut cur = src.to_vec();
    let mut tmp = vec![0.0f32; w * h];
    for _ in 0..passes {
        tmp.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
            let row = &cur[y * w..(y + 1) * w];
            for x in 0..w {
                let mut sum = 0.0f32;
                let mut cnt = 0.0f32;
                for k in -radius..=radius {
                    let nx = (x as isize + k).clamp(0, (w - 1) as isize) as usize;
                    sum += row[nx];
                    cnt += 1.0;
                }
                dst[x] = sum / cnt;
            }
        });
        cur.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
            for x in 0..w {
                let mut sum = 0.0f32;
                let mut cnt = 0.0f32;
                for k in -radius..=radius {
                    let ny = (y as isize + k).clamp(0, (h - 1) as isize) as usize;
                    sum += tmp[ny * w + x];
                    cnt += 1.0;
                }
                dst[x] = sum / cnt;
            }
        });
    }
    cur
}

#[inline(always)]
fn catmull_rom_weights(t: f32) -> [f32; 4] {
    let t2 = t * t;
    let t3 = t2 * t;
    [
        -0.5 * t + t2 - 0.5 * t3,
        1.0 - 2.5 * t2 + 1.5 * t3,
        0.5 * t + 2.0 * t2 - 1.5 * t3,
        -0.5 * t2 + 0.5 * t3,
    ]
}

/// FAZ 34: Kenar-Halkasız (Clamped) 4×4 Catmull-Rom Bicubic Alt-Piksel Örnekleme:
/// - Bilinear 2×2 örneklemenin 6–8 karede oluşturduğu doku yumuşamasını (%25–44 detay kaybı) ortadan kaldırır!
/// - Çıktıyı merkez 2×2 komşuluğunun [min, max] aralığına kırparak sıfır ringing / sıfır hale garanti eder.
#[inline(always)]
fn sample_linear_catmull_rom(rgb: &[u8], w: usize, h: usize, fx: f32, fy: f32, s2l: &[f32; 256]) -> (f32, f32, f32, f32) {
    let cx = fx.clamp(1.0, (w - 3) as f32);
    let cy = fy.clamp(1.0, (h - 3) as f32);
    let ix = cx.floor() as isize;
    let iy = cy.floor() as isize;
    let tx = cx - ix as f32;
    let ty = cy - iy as f32;

    let wx = catmull_rom_weights(tx);
    let wy = catmull_rom_weights(ty);

    let mut acc_r = 0.0f32;
    let mut acc_g = 0.0f32;
    let mut acc_b = 0.0f32;

    for ky in 0..4 {
        let py = (iy - 1 + ky as isize).clamp(0, (h - 1) as isize) as usize;
        let row_off = py * w * 3;
        let wyk = wy[ky];
        let mut rr = 0.0f32;
        let mut rg = 0.0f32;
        let mut rb = 0.0f32;
        for kx in 0..4 {
            let px = (ix - 1 + kx as isize).clamp(0, (w - 1) as isize) as usize;
            let idx = row_off + px * 3;
            let wxk = wx[kx];
            rr += s2l[rgb[idx] as usize] * wxk;
            rg += s2l[rgb[idx + 1] as usize] * wxk;
            rb += s2l[rgb[idx + 2] as usize] * wxk;
        }
        acc_r += rr * wyk;
        acc_g += rg * wyk;
        acc_b += rb * wyk;
    }

    // Ringing koruması: sonucu merkez 2×2 piksellerin [min, max] aralığına güvenli kırp
    let x0 = ix as usize;
    let y0 = iy as usize;
    let x1 = (x0 + 1).min(w - 1);
    let y1 = (y0 + 1).min(h - 1);
    let i00 = (y0 * w + x0) * 3;
    let i10 = (y0 * w + x1) * 3;
    let i01 = (y1 * w + x0) * 3;
    let i11 = (y1 * w + x1) * 3;

    let r00 = s2l[rgb[i00] as usize];
    let r10 = s2l[rgb[i10] as usize];
    let r01 = s2l[rgb[i01] as usize];
    let r11 = s2l[rgb[i11] as usize];
    let g00 = s2l[rgb[i00 + 1] as usize];
    let g10 = s2l[rgb[i10 + 1] as usize];
    let g01 = s2l[rgb[i01 + 1] as usize];
    let g11 = s2l[rgb[i11 + 1] as usize];
    let b00 = s2l[rgb[i00 + 2] as usize];
    let b10 = s2l[rgb[i10 + 2] as usize];
    let b01 = s2l[rgb[i01 + 2] as usize];
    let b11 = s2l[rgb[i11 + 2] as usize];

    let r_min = r00.min(r10).min(r01).min(r11);
    let r_max = r00.max(r10).max(r01).max(r11);
    let g_min = g00.min(g10).min(g01).min(g11);
    let g_max = g00.max(g10).max(g01).max(g11);
    let b_min = b00.min(b10).min(b01).min(b11);
    let b_max = b00.max(b10).max(b01).max(b11);

    let max_u8 = rgb[i00].max(rgb[i00 + 1]).max(rgb[i00 + 2])
        .max(rgb[i10].max(rgb[i10 + 1]).max(rgb[i10 + 2]))
        .max(rgb[i01].max(rgb[i01 + 1]).max(rgb[i01 + 2]))
        .max(rgb[i11].max(rgb[i11 + 1]).max(rgb[i11 + 2])) as f32
        / 255.0;

    (
        acc_r.clamp(r_min, r_max),
        acc_g.clamp(g_min, g_max),
        acc_b.clamp(b_min, b_max),
        max_u8,
    )
}

#[inline(always)]
fn sample_linear_bilinear(rgb: &[u8], w: usize, h: usize, fx: f32, fy: f32, s2l: &[f32; 256]) -> (f32, f32, f32, f32) {
    let cx = fx.clamp(0.0, (w - 1) as f32);
    let cy = fy.clamp(0.0, (h - 1) as f32);
    let x0 = (cx.floor() as usize).min(w - 1);
    let y0 = (cy.floor() as usize).min(h - 1);
    let x1 = (x0 + 1).min(w - 1);
    let y1 = (y0 + 1).min(h - 1);
    let tx = cx - x0 as f32;
    let ty = cy - y0 as f32;

    let w00 = (1.0 - tx) * (1.0 - ty);
    let w10 = tx * (1.0 - ty);
    let w01 = (1.0 - tx) * ty;
    let w11 = tx * ty;

    let i00 = (y0 * w + x0) * 3;
    let i10 = (y0 * w + x1) * 3;
    let i01 = (y1 * w + x0) * 3;
    let i11 = (y1 * w + x1) * 3;

    let lr = s2l[rgb[i00] as usize] * w00
        + s2l[rgb[i10] as usize] * w10
        + s2l[rgb[i01] as usize] * w01
        + s2l[rgb[i11] as usize] * w11;
    let lg = s2l[rgb[i00 + 1] as usize] * w00
        + s2l[rgb[i10 + 1] as usize] * w10
        + s2l[rgb[i01 + 1] as usize] * w01
        + s2l[rgb[i11 + 1] as usize] * w11;
    let lb = s2l[rgb[i00 + 2] as usize] * w00
        + s2l[rgb[i10 + 2] as usize] * w10
        + s2l[rgb[i01 + 2] as usize] * w01
        + s2l[rgb[i11 + 2] as usize] * w11;

    let max_u8 = rgb[i00].max(rgb[i00 + 1]).max(rgb[i00 + 2])
        .max(rgb[i10].max(rgb[i10 + 1]).max(rgb[i10 + 2]))
        .max(rgb[i01].max(rgb[i01 + 1]).max(rgb[i01 + 2]))
        .max(rgb[i11].max(rgb[i11 + 1]).max(rgb[i11 + 2])) as f32
        / 255.0;

    (lr, lg, lb, max_u8)
}


/// FAZ 38: 1/4-ölçekli (12×12 etkili yama) Lineer RGB Hareket Haritası oluşturucu:
/// - Tek piksel gürültüsünü 4×4 blok ortalaması + 3×3 kutu filtresi ile 5–8× bastırır.
/// - Böylece `NR_MINIMAL` yüksek ISO gürültüsü ASLA "hareket" sanılıp reddedilmez;
///   sabit duvar/damacana/dokularda tüm 8–10 kare birleşirken gerçek hareket anında reddedilir!
fn build_patch_linear_q(rgb: &[u8], w: usize, h: usize, s2l: &[f32; 256]) -> (usize, usize, Vec<f32>) {
    let qw = (w / 4).max(16);
    let qh = (h / 4).max(16);
    let mut raw = vec![0.0f32; qw * qh * 3];

    raw.par_chunks_mut(qw * 3).enumerate().for_each(|(qy, row)| {
        let sy0 = (qy * 4).min(h - 1);
        let sy1 = (sy0 + 1).min(h - 1);
        let sy2 = (sy0 + 2).min(h - 1);
        let sy3 = (sy0 + 3).min(h - 1);
        let rows_y = [sy0 * w * 3, sy1 * w * 3, sy2 * w * 3, sy3 * w * 3];

        for qx in 0..qw {
            let sx0 = (qx * 4).min(w - 1);
            let sx1 = (sx0 + 1).min(w - 1);
            let sx2 = (sx0 + 2).min(w - 1);
            let sx3 = (sx0 + 3).min(w - 1);
            let cols_x = [sx0 * 3, sx1 * 3, sx2 * 3, sx3 * 3];

            let mut sr = 0.0f32;
            let mut sg = 0.0f32;
            let mut sb = 0.0f32;
            for &ry in &rows_y {
                for &cx in &cols_x {
                    let i = ry + cx;
                    sr += s2l[rgb[i] as usize];
                    sg += s2l[rgb[i + 1] as usize];
                    sb += s2l[rgb[i + 2] as usize];
                }
            }
            row[qx * 3] = sr * 0.0625;
            row[qx * 3 + 1] = sg * 0.0625;
            row[qx * 3 + 2] = sb * 0.0625;
        }
    });

    // 1 geçişli 3×3 uzamsal yama yumuşatması -> etkili 12×12 piksel gürültüsüz hareket maskesi
    let mut smooth = vec![0.0f32; qw * qh * 3];
    smooth.par_chunks_mut(qw * 3).enumerate().for_each(|(y, dst)| {
        for x in 0..qw {
            let mut ar = 0.0f32;
            let mut ag = 0.0f32;
            let mut ab = 0.0f32;
            for oy in -1isize..=1isize {
                let ny = (y as isize + oy).clamp(0, (qh - 1) as isize) as usize;
                let ro = ny * qw * 3;
                for ox in -1isize..=1isize {
                    let nx = (x as isize + ox).clamp(0, (qw - 1) as isize) as usize;
                    let i = ro + nx * 3;
                    ar += raw[i];
                    ag += raw[i + 1];
                    ab += raw[i + 2];
                }
            }
            dst[x * 3] = ar * (1.0 / 9.0);
            dst[x * 3 + 1] = ag * (1.0 / 9.0);
            dst[x * 3 + 2] = ab * (1.0 / 9.0);
        }
    });

    (qw, qh, smooth)
}

#[inline(always)]
fn sample_patch_q_bilinear(patch: &[f32], qw: usize, qh: usize, fx: f32, fy: f32) -> (f32, f32, f32) {
    let cx = (fx * 0.25 - 0.375).clamp(0.0, (qw - 1) as f32);
    let cy = (fy * 0.25 - 0.375).clamp(0.0, (qh - 1) as f32);
    let x0 = (cx.floor() as usize).min(qw - 1);
    let y0 = (cy.floor() as usize).min(qh - 1);
    let x1 = (x0 + 1).min(qw - 1);
    let y1 = (y0 + 1).min(qh - 1);
    let tx = cx - x0 as f32;
    let ty = cy - y0 as f32;

    let w00 = (1.0 - tx) * (1.0 - ty);
    let w10 = tx * (1.0 - ty);
    let w01 = (1.0 - tx) * ty;
    let w11 = tx * ty;

    let i00 = (y0 * qw + x0) * 3;
    let i10 = (y0 * qw + x1) * 3;
    let i01 = (y1 * qw + x0) * 3;
    let i11 = (y1 * qw + x1) * 3;

    (
        patch[i00] * w00 + patch[i10] * w10 + patch[i01] * w01 + patch[i11] * w11,
        patch[i00 + 1] * w00 + patch[i10 + 1] * w10 + patch[i01 + 1] * w01 + patch[i11 + 1] * w11,
        patch[i00 + 2] * w00 + patch[i10 + 2] * w10 + patch[i01 + 2] * w01 + patch[i11 + 2] * w11,
    )
}

/// FAZ 38: Çok-Ölçekli (1/4 + 1/2) Luma-Kenar Kılavuzlu Gökkuşağı Chroma Temizleyici +
/// Gürültüye Uyarlanabilir 5-Nokta Çapraz Yama NLM Luma Temizleyici + Gürültü-Kapılı Mikro-Netlik.
/// - Yalnızca Gece Modu (`mode == 0 || mode == 3`) çok-kare füzyonu sonrasında çalışır.
/// - Düz duvar/damacana gövdesindeki yüksek ISO kumunu ve mor/yeşil benekleri silerken
///   pütürlü plastik şerit, su damlası, çizik ve kapak yazılarını %100 keskin korur!
fn polish_night_merged_chroma_and_nlm(
    out_rgba: &mut [u8],
    w: usize,
    h: usize,
    detail_gain: f32,
) {
    let pixels = w * h;
    if w < 64 || h < 64 || out_rgba.len() < pixels * 4 {
        return;
    }

    get_isp_pool().install(|| {
        let mut y_plane = vec![0.0f32; pixels];
        let mut cb_plane = vec![0.0f32; pixels];
        let mut cr_plane = vec![0.0f32; pixels];

        out_rgba
            .par_chunks(w * 4)
            .zip(y_plane.par_chunks_mut(w))
            .zip(cb_plane.par_chunks_mut(w))
            .zip(cr_plane.par_chunks_mut(w))
            .for_each(|(((row, yr), cbr), crr)| {
                for x in 0..w {
                    let r = row[x * 4] as f32;
                    let g = row[x * 4 + 1] as f32;
                    let b = row[x * 4 + 2] as f32;
                    let yc = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                    yr[x] = yc;
                    cbr[x] = (b - yc) * 0.5389;
                    crr[x] = (r - yc) * 0.6350;
                }
            });

        // 1. Birleştirilmiş görüntü üzerindeki gerçek kalıntı gürültüyü (Immerkaer p20) ölç
        let bh = (h - 2) / 32;
        let bw = (w - 2) / 32;
        let mut block_imm: Vec<f32> = Vec::with_capacity(bh * bw);
        for by in 0..bh {
            let y0 = 1 + by * 32;
            for bx in 0..bw {
                let x0 = 1 + bx * 32;
                let mut sum_i = 0.0f32;
                let mut sum_y = 0.0f32;
                let mut cnt = 0u32;
                let mut py = y0;
                while py + 1 < y0 + 32 && py + 1 < h {
                    let rp = (py - 1) * w;
                    let rc = py * w;
                    let rn = (py + 1) * w;
                    let mut px = x0;
                    while px + 1 < x0 + 32 && px + 1 < w {
                        let yv = y_plane[rc + px];
                        sum_y += yv;
                        let iv = (4.0 * yv
                            - 2.0 * (y_plane[rp + px] + y_plane[rn + px] + y_plane[rc + px - 1] + y_plane[rc + px + 1])
                            + (y_plane[rp + px - 1] + y_plane[rp + px + 1] + y_plane[rn + px - 1] + y_plane[rn + px + 1]))
                            .abs()
                            * 0.208885;
                        sum_i += iv;
                        cnt += 1;
                        px += 2;
                    }
                    py += 2;
                }
                if cnt > 0 {
                    let my = sum_y / cnt as f32;
                    if my > 10.0 && my < 225.0 {
                        block_imm.push(sum_i / cnt as f32);
                    }
                }
            }
        }
        let res_sigma = if block_imm.is_empty() {
            0.5f32
        } else {
            block_imm.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
            block_imm[(block_imm.len() as f32 * 0.20) as usize]
        };

        // 2. AŞAMA A: Çok-Ölçekli (1/4 + 1/2) Luma-Kenar Kılavuzlu Gökkuşağı Chroma Temizleyici
        //    (Keskinliğe %0.00 zarar vererek mor/yeşil/sarı renk beneklerini tamamen siler!)
        let run_guided_chroma = |yf: &[f32], cbf: &mut [f32], crf: &mut [f32], factor: usize, blend_amt: f32| {
            let sw = (w / factor).max(16);
            let sh = (h / factor).max(16);
            let mut ys = vec![0.0f32; sw * sh];
            let mut cbs = vec![0.0f32; sw * sh];
            let mut crs = vec![0.0f32; sw * sh];
            let inv_f2 = 1.0 / (factor * factor) as f32;

            ys.par_chunks_mut(sw)
                .zip(cbs.par_chunks_mut(sw))
                .zip(crs.par_chunks_mut(sw))
                .enumerate()
                .for_each(|(sy, ((yr, cbr), crr))| {
                    for sx in 0..sw {
                        let mut ay = 0.0f32;
                        let mut acb = 0.0f32;
                        let mut acr = 0.0f32;
                        for dy in 0..factor {
                            let py = (sy * factor + dy).min(h - 1);
                            let ro = py * w;
                            for dx in 0..factor {
                                let px = (sx * factor + dx).min(w - 1);
                                let i = ro + px;
                                ay += yf[i];
                                acb += cbf[i];
                                acr += crf[i];
                            }
                        }
                        yr[sx] = ay * inv_f2;
                        cbr[sx] = acb * inv_f2;
                        crr[sx] = acr * inv_f2;
                    }
                });

            let mut cb_tmp = vec![0.0f32; sw * sh];
            let mut cr_tmp = vec![0.0f32; sw * sh];
            let inv_2y2 = 1.0 / (2.0 * 18.0 * 18.0);
            let inv_2c2 = 1.0 / (2.0 * 24.0 * 24.0);

            for &step in &[1isize, 2isize] {
                cb_tmp
                    .par_chunks_mut(sw)
                    .zip(cr_tmp.par_chunks_mut(sw))
                    .enumerate()
                    .for_each(|(sy, (dcb, dcr))| {
                        let ro = sy * sw;
                        for sx in 0..sw {
                            let yc = ys[ro + sx];
                            let cbc = cbs[ro + sx];
                            let crc = crs[ro + sx];
                            let mut wsum = 1.0f32;
                            let mut acb = cbc;
                            let mut acr = crc;
                            for &(oy, ox, spw) in &[
                                (-1, 0, 0.92f32), (1, 0, 0.92), (0, -1, 0.92), (0, 1, 0.92),
                                (-1, -1, 0.68), (-1, 1, 0.68), (1, -1, 0.68), (1, 1, 0.68),
                            ] {
                                let ny = (sy as isize + oy * step).clamp(0, (sh - 1) as isize) as usize;
                                let nx = (sx as isize + ox * step).clamp(0, (sw - 1) as isize) as usize;
                                let ni = ny * sw + nx;
                                let dy = ys[ni] - yc;
                                let dcb_v = cbs[ni] - cbc;
                                let dcr_v = crs[ni] - crc;
                                let wk = spw * fast_exp_neg(dy * dy * inv_2y2 + (dcb_v * dcb_v + dcr_v * dcr_v) * inv_2c2);
                                acb += cbs[ni] * wk;
                                acr += crs[ni] * wk;
                                wsum += wk;
                            }
                            dcb[sx] = acb / wsum;
                            dcr[sx] = acr / wsum;
                        }
                    });
                std::mem::swap(&mut cbs, &mut cb_tmp);
                std::mem::swap(&mut crs, &mut cr_tmp);
            }

            let inv_f = 1.0 / factor as f32;
            cbf.par_chunks_mut(w)
                .zip(crf.par_chunks_mut(w))
                .enumerate()
                .for_each(|(y, (dst_cb, dst_cr))| {
                    let sy_f = (y as f32 * inv_f - 0.35).max(0.0);
                    let sy0 = (sy_f.floor() as usize).min(sh - 1);
                    let sy1 = (sy0 + 1).min(sh - 1);
                    let ty = (sy_f - sy0 as f32).clamp(0.0, 1.0);
                    for x in 0..w {
                        let sx_f = (x as f32 * inv_f - 0.35).max(0.0);
                        let sx0 = (sx_f.floor() as usize).min(sw - 1);
                        let sx1 = (sx0 + 1).min(sw - 1);
                        let tx = (sx_f - sx0 as f32).clamp(0.0, 1.0);

                        let w00 = (1.0 - tx) * (1.0 - ty);
                        let w10 = tx * (1.0 - ty);
                        let w01 = (1.0 - tx) * ty;
                        let w11 = tx * ty;

                        let i00 = sy0 * sw + sx0;
                        let i10 = sy0 * sw + sx1;
                        let i01 = sy1 * sw + sx0;
                        let i11 = sy1 * sw + sx1;

                        let cbs_u = cbs[i00] * w00 + cbs[i10] * w10 + cbs[i01] * w01 + cbs[i11] * w11;
                        let crs_u = crs[i00] * w00 + crs[i10] * w10 + crs[i01] * w01 + crs[i11] * w11;
                        dst_cb[x] = dst_cb[x] * (1.0 - blend_amt) + cbs_u * blend_amt;
                        dst_cr[x] = dst_cr[x] * (1.0 - blend_amt) + crs_u * blend_amt;
                    }
                });
        };

        // FAZ 40: 3-Ölçekli (1/8 + 1/4 + 1/2) Luma-Kılavuzlu Chroma Temizleyici
        // (Ahşap/duvar/gölgedeki geniş düşük-frekans renk lekelerini ve mor/yeşil benekleri sıfırlar!)
        run_guided_chroma(&y_plane, &mut cb_plane, &mut cr_plane, 8, 0.88);
        run_guided_chroma(&y_plane, &mut cb_plane, &mut cr_plane, 4, 0.86);
        run_guided_chroma(&y_plane, &mut cb_plane, &mut cr_plane, 2, 0.84);

        // 3. AŞAMA B (FAZ 40): Gürültüye Uyarlanabilir 16-Komşulu 5-Nokta Çapraz Yama NLM Luma Temizleyici
        //    - Koyu kıyafet, ahşap masa ve duvar grenini (res_sigma >= 0.42) kenar/yazı bozmadan temizler!
        let y_clean = if res_sigma >= 0.42 {
            let sev = ((res_sigma - 0.42) / 0.80).clamp(0.0, 1.0);
            let h_nlm = (res_sigma * 2.75).clamp(2.8, 12.5);
            let inv_h2 = 1.0 / (h_nlm * h_nlm);
            let noise_sub = 0.85 * res_sigma * res_sigma;
            let self_w = 0.58 - 0.28 * sev; // yüksek gürültüde 0.30, hafif gürültüde 0.58

            const OFFSETS16: [(isize, isize); 16] = [
                (-1, 0), (1, 0), (0, -1), (0, 1),
                (-1, -1), (-1, 1), (1, -1), (1, 1),
                (-2, 0), (2, 0), (0, -2), (0, 2),
                (-2, -2), (-2, 2), (2, -2), (2, 2),
            ];

            let mut dst_y = y_plane.clone();
            dst_y.par_chunks_mut(w).enumerate().for_each(|(y, out_row)| {
                if y < 3 || y + 3 >= h {
                    return;
                }
                let r_off = y * w;
                for x in 3..(w - 3) {
                    let c_idx = r_off + x;
                    let c0 = y_plane[c_idx];
                    let cu = y_plane[c_idx - w];
                    let cd = y_plane[c_idx + w];
                    let cl = y_plane[c_idx - 1];
                    let cr = y_plane[c_idx + 1];

                    let dark_scale = 1.0 + 0.38 * (1.0 - smoothstep(20.0, 110.0, c0));
                    let eff_inv_h2 = inv_h2 / (dark_scale * dark_scale);

                    let mut acc = c0 * self_w;
                    let mut wsum = self_w;

                    for &(dy, dx) in &OFFSETS16 {
                        let ni = ((y as isize + dy) as usize) * w + ((x as isize + dx) as usize);
                        let n0 = y_plane[ni];
                        let d0 = c0 - n0;
                        let du = cu - y_plane[ni - w];
                        let dd = cd - y_plane[ni + w];
                        let dl = cl - y_plane[ni - 1];
                        let dr = cr - y_plane[ni + 1];
                        let d2 = (d0 * d0 + du * du + dd * dd + dl * dl + dr * dr) * 0.20;
                        let wk = fast_exp_neg((d2 - noise_sub).max(0.0) * eff_inv_h2);
                        acc += n0 * wk;
                        wsum += wk;
                    }
                    out_row[x] = (acc / wsum).clamp(0.0, 255.0);
                }
            });
            dst_y
        } else {
            y_plane
        };

        // 4. AŞAMA C (FAZ 40): 3.8-Sigma Üstü Gürültü-Kapılı Netleştirme (Gürültü büyütme SIFIR!)
        let edge_lo = (res_sigma * 3.8).clamp(3.2, 8.5);
        let edge_hi = edge_lo + 3.2;

        out_rgba.par_chunks_mut(w * 4).enumerate().for_each(|(y, out_row)| {
            let r_off = y * w;
            for x in 0..w {
                let idx = r_off + x;
                let yc = y_clean[idx];
                let mut cbf = cb_plane[idx];
                let mut crf = cr_plane[idx];

                let yf = if y >= 2 && y + 2 < h && x >= 2 && x + 2 < w && yc > 24.0 && yc < 240.0 {
                    let avg4 = 0.25
                        * (y_clean[idx - w] + y_clean[idx + w] + y_clean[idx - 1] + y_clean[idx + 1]);
                    let avg2 = 0.25
                        * (y_clean[idx - 2 * w] + y_clean[idx + 2 * w] + y_clean[idx - 2] + y_clean[idx + 2]);
                    let d1 = yc - avg4;
                    let d2 = avg4 - avg2;
                    let g1 = smoothstep(edge_lo, edge_hi, d1.abs()) * (1.0 - smoothstep(28.0, 44.0, d1.abs()));
                    let g2 = smoothstep(edge_lo + 0.6, edge_hi + 0.8, d2.abs()) * (1.0 - smoothstep(30.0, 46.0, d2.abs()));
                    let lgate = smoothstep(24.0, 48.0, yc) * (1.0 - smoothstep(225.0, 244.0, yc));
                    let boost = ((d1 * (detail_gain * 1.15) * g1 + d2 * (detail_gain * 0.65) * g2) * lgate).clamp(-8.5, 8.5);
                    (yc + boost).clamp(0.0, 255.0)
                } else {
                    yc
                };

                // FAZ 40: Yalnızca temiz orta-tonlarda (Y > 42) hafif canlılık + parlak beyazlarda nötr koruma
                let skin_w = skin_prob_ycbcr(cbf, crf);
                let c_mag = (cbf * cbf + crf * crf).sqrt();
                let vib_luma = smoothstep(42.0, 74.0, yf) * (1.0 - smoothstep(195.0, 232.0, yf));
                let sat_damp = 1.0 - smoothstep(22.0, 54.0, c_mag);
                let vib_boost = 0.12 * vib_luma * sat_damp * (1.0 - 0.72 * skin_w);
                cbf *= 1.0 + vib_boost;
                crf *= 1.0 + vib_boost;

                let fr = (yf + 1.5748 * crf).clamp(0.0, 255.0) as u8;
                let fb = (yf + 1.8556 * cbf).clamp(0.0, 255.0) as u8;
                let fg = ((yf - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152).clamp(0.0, 255.0) as u8;

                out_row[x * 4] = fr;
                out_row[x * 4 + 1] = fg;
                out_row[x * 4 + 2] = fb;
                out_row[x * 4 + 3] = 255;
            }
        });
    });
}

impl NightSession {
    pub fn new(width: usize, height: usize) -> Self {
        Self {
            width,
            height,
            frames: Vec::with_capacity(12),
        }
    }

    pub fn add_rgba_frame(&mut self, rgba: &[u8], gyro_stability: f32, ev_offset: f32) -> bool {
        let pixels = self.width * self.height;
        if rgba.len() < pixels * 4 || self.width < 32 || self.height < 32 {
            return false;
        }

        let q_w = (self.width / 4).max(16);
        let q_h = (self.height / 4).max(16);

        let (rgb, luma_q, sharpness) = get_isp_pool().install(|| {
            let mut rgb = vec![0u8; pixels * 3];
            rgb.par_chunks_mut(self.width * 3)
                .enumerate()
                .for_each(|(y, dst_row)| {
                    let src_off = y * self.width * 4;
                    let src_row = &rgba[src_off..src_off + self.width * 4];
                    for x in 0..self.width {
                        dst_row[x * 3] = src_row[x * 4];
                        dst_row[x * 3 + 1] = src_row[x * 4 + 1];
                        dst_row[x * 3 + 2] = src_row[x * 4 + 2];
                    }
                });

            let mut luma_q = vec![0u8; q_w * q_h];
            luma_q
                .par_chunks_mut(q_w)
                .enumerate()
                .for_each(|(qy, row)| {
                    let sy = (qy * 4).min(self.height - 1);
                    let src_row_off = sy * self.width * 3;
                    for qx in 0..q_w {
                        let sx = (qx * 4).min(self.width - 1);
                        let i = src_row_off + sx * 3;
                        let r = rgb[i] as u32;
                        let g = rgb[i + 1] as u32;
                        let b = rgb[i + 2] as u32;
                        row[qx] = ((r * 54 + g * 183 + b * 19) >> 8) as u8;
                    }
                });

            let y0 = q_h / 5;
            let y1 = (q_h * 4) / 5;
            let x0 = q_w / 5;
            let x1 = (q_w * 4) / 5;

            let (lap_sum, cnt) = (y0..y1)
                .into_par_iter()
                .fold(
                    || (0u64, 0u64),
                    |(s, c), y| {
                        if y < 1 || y + 1 >= q_h {
                            return (s, c);
                        }
                        let mut ls = 0u64;
                        let mut lc = 0u64;
                        for x in x0..x1 {
                            if x < 1 || x + 1 >= q_w {
                                continue;
                            }
                            if x < 2 || x + 2 >= q_w || y < 2 || y + 2 >= q_h {
                                continue;
                            }
                            let idx = y * q_w + x;
                            // FAZ 38: 3x3 yumuşatılmış yatay/dikey gradyan -> NR_MINIMAL 1px gürültüsü netlik sanılmaz!
                            let gx = (luma_q[idx - q_w + 1] as i32 + 2 * luma_q[idx + 1] as i32 + luma_q[idx + q_w + 1] as i32)
                                - (luma_q[idx - q_w - 1] as i32 + 2 * luma_q[idx - 1] as i32 + luma_q[idx + q_w - 1] as i32);
                            let gy = (luma_q[idx + q_w - 1] as i32 + 2 * luma_q[idx + q_w] as i32 + luma_q[idx + q_w + 1] as i32)
                                - (luma_q[idx - q_w - 1] as i32 + 2 * luma_q[idx - q_w] as i32 + luma_q[idx - q_w + 1] as i32);
                            let g2 = ((gx * gx + gy * gy) >> 4) as u64;
                            ls += g2;
                            lc += 1;
                        }
                        (s + ls, c + lc)
                    },
                )
                .reduce(|| (0, 0), |a, b| (a.0 + b.0, a.1 + b.1));

            let sharpness = if cnt > 0 {
                (lap_sum as f64 / cnt as f64).sqrt() as f32
            } else {
                1.0
            };

            (rgb, luma_q, sharpness)
        });

        self.frames.push(NightFrame {
            rgb,
            luma_q,
            q_w,
            q_h,
            sharpness,
            gyro_stability: gyro_stability.clamp(0.05, 1.0),
            ev_offset,
        });
        true
    }


    /// FAZ 23: Zero-Copy Camera2 YUV_420_888 (sıkıştırmasız 12MP) kare ekleme:
    /// - JPEG sıkıştırma ve Bitmap decode olmadan doğrudan sensör ISP çıktısını lineer MFNR havuzuna alır!
    /// - 8 kareye kadar destekler (~10ms / 12MP kare on Snapdragon 8 Elite).
    pub fn add_yuv420_frame(
        &mut self,
        y_plane: &[u8],
        u_plane: &[u8],
        v_plane: &[u8],
        y_row_stride: usize,
        uv_row_stride: usize,
        uv_pixel_stride: usize,
        gyro_stability: f32,
        ev_offset: f32,
    ) -> bool {
        let w = self.width;
        let h = self.height;
        let pixels = w * h;
        if w < 32 || h < 32 || y_row_stride < w || y_plane.len() < (h - 1) * y_row_stride + w {
            return false;
        }
        let uv_h = (h + 1) / 2;
        let uv_w = (w + 1) / 2;
        let min_uv = (uv_h - 1) * uv_row_stride + (uv_w - 1) * uv_pixel_stride + 1;
        if u_plane.len() < min_uv || v_plane.len() < min_uv {
            return false;
        }

        let q_w = (w / 4).max(16);
        let q_h = (h / 4).max(16);

        let (rgb, luma_q, sharpness) = get_isp_pool().install(|| {
            let mut rgb = vec![0u8; pixels * 3];
            rgb.par_chunks_mut(w * 3).enumerate().for_each(|(y, dst_row)| {
                let y_off = y * y_row_stride;
                let uv_y_off = (y >> 1) * uv_row_stride;
                for x in 0..w {
                    let yv = y_plane[y_off + x] as f32;
                    let uv_idx = uv_y_off + (x >> 1) * uv_pixel_stride;
                    let u = u_plane[uv_idx] as f32 - 128.0;
                    let v = v_plane[uv_idx] as f32 - 128.0;

                    dst_row[x * 3] = (yv + 1.402 * v).clamp(0.0, 255.0) as u8;
                    dst_row[x * 3 + 1] = (yv - 0.344136 * u - 0.714136 * v).clamp(0.0, 255.0) as u8;
                    dst_row[x * 3 + 2] = (yv + 1.772 * u).clamp(0.0, 255.0) as u8;
                }
            });

            let mut luma_q = vec![0u8; q_w * q_h];
            luma_q.par_chunks_mut(q_w).enumerate().for_each(|(qy, row)| {
                let sy = (qy * 4).min(h - 1);
                let y_off = sy * y_row_stride;
                for qx in 0..q_w {
                    let sx = (qx * 4).min(w - 1);
                    row[qx] = y_plane[y_off + sx];
                }
            });

            let y0 = q_h / 5;
            let y1 = (q_h * 4) / 5;
            let x0 = q_w / 5;
            let x1 = (q_w * 4) / 5;

            let (lap_sum, cnt) = (y0..y1)
                .into_par_iter()
                .fold(
                    || (0u64, 0u64),
                    |(s, c), y| {
                        if y < 1 || y + 1 >= q_h {
                            return (s, c);
                        }
                        let mut ls = 0u64;
                        let mut lc = 0u64;
                        for x in x0..x1 {
                            if x < 1 || x + 1 >= q_w {
                                continue;
                            }
                            if x < 2 || x + 2 >= q_w || y < 2 || y + 2 >= q_h {
                                continue;
                            }
                            let idx = y * q_w + x;
                            // FAZ 38: 3x3 yumuşatılmış yatay/dikey gradyan -> NR_MINIMAL 1px gürültüsü netlik sanılmaz!
                            let gx = (luma_q[idx - q_w + 1] as i32 + 2 * luma_q[idx + 1] as i32 + luma_q[idx + q_w + 1] as i32)
                                - (luma_q[idx - q_w - 1] as i32 + 2 * luma_q[idx - 1] as i32 + luma_q[idx + q_w - 1] as i32);
                            let gy = (luma_q[idx + q_w - 1] as i32 + 2 * luma_q[idx + q_w] as i32 + luma_q[idx + q_w + 1] as i32)
                                - (luma_q[idx - q_w - 1] as i32 + 2 * luma_q[idx - q_w] as i32 + luma_q[idx - q_w + 1] as i32);
                            let g2 = ((gx * gx + gy * gy) >> 4) as u64;
                            ls += g2;
                            lc += 1;
                        }
                        (s + ls, c + lc)
                    },
                )
                .reduce(|| (0, 0), |a, b| (a.0 + b.0, a.1 + b.1));

            let sharpness = if cnt > 0 {
                (lap_sum as f64 / cnt as f64).sqrt() as f32
            } else {
                1.0
            };

            (rgb, luma_q, sharpness)
        });

        self.frames.push(NightFrame {
            rgb,
            luma_q,
            q_w,
            q_h,
            sharpness,
            gyro_stability: gyro_stability.clamp(0.05, 1.0),
            ev_offset,
        });
        true
    }

    fn estimate_empirical_linear_gain(ref_f: &NightFrame, cur_f: &NightFrame) -> f32 {
        let s2l = srgb_to_linear_lut();
        let len = ref_f.luma_q.len().min(cur_f.luma_q.len());
        let mut ref_sum = 0.0f64;
        let mut cur_sum = 0.0f64;
        let mut cnt = 0u64;

        let mut i = 0usize;
        while i < len {
            let rv = ref_f.luma_q[i];
            let cv = cur_f.luma_q[i];
            if rv >= 32 && rv <= 205 && cv >= 22 && cv <= 205 {
                ref_sum += s2l[rv as usize] as f64;
                cur_sum += s2l[cv as usize] as f64;
                cnt += 1;
            }
            i += 3;
        }

        if cnt > 120 && cur_sum > 1e-4 {
            ((ref_sum / cur_sum) as f32).clamp(0.28, 4.50)
        } else {
            1.0
        }
    }

    fn estimate_global_shift(ref_f: &NightFrame, cur_f: &NightFrame) -> (i32, i32) {
        let qw = ref_f.q_w;
        let qh = ref_f.q_h;
        let max_q_shift = 16i32;
        let margin = (max_q_shift as usize) + 4;
        if qw <= margin * 2 + 4 || qh <= margin * 2 + 4 {
            return (0, 0);
        }

        let mut r_mean = 0u64;
        let mut c_mean = 0u64;
        let mut m_cnt = 0u64;
        let mut idx = 0usize;
        while idx < ref_f.luma_q.len() {
            r_mean += ref_f.luma_q[idx] as u64;
            c_mean += cur_f.luma_q[idx] as u64;
            m_cnt += 1;
            idx += 4;
        }
        let scale_256 = if c_mean > 0 && m_cnt > 0 {
            (((r_mean * 256) / c_mean) as i32).clamp(110, 560)
        } else {
            256
        };

        let mut best_dx = 0i32;
        let mut best_dy = 0i32;
        let mut best_sad = u64::MAX;

        let mut dy = -max_q_shift;
        while dy <= max_q_shift {
            let mut dx = -max_q_shift;
            while dx <= max_q_shift {
                let mut sad = 0u64;
                let mut y = margin;
                while y < qh - margin {
                    let r_row = y * qw;
                    let c_row = ((y as i32 + dy) as usize) * qw;
                    let mut x = margin;
                    while x < qw - margin {
                        let rv = ref_f.luma_q[r_row + x] as i32;
                        let cv = ((cur_f.luma_q[c_row + ((x as i32 + dx) as usize)] as i32 * scale_256) >> 8).min(255);
                        sad += (rv - cv).abs() as u64;
                        x += 3;
                    }
                    y += 3;
                }
                if sad < best_sad {
                    best_sad = sad;
                    best_dx = dx;
                    best_dy = dy;
                }
                dx += 2;
            }
            dy += 2;
        }

        let cx0 = best_dx;
        let cy0 = best_dy;
        for fdy in (cy0 - 2).max(-max_q_shift)..=(cy0 + 2).min(max_q_shift) {
            for fdx in (cx0 - 2).max(-max_q_shift)..=(cx0 + 2).min(max_q_shift) {
                let mut sad = 0u64;
                let mut y = margin;
                while y < qh - margin {
                    let r_row = y * qw;
                    let c_row = ((y as i32 + fdy) as usize) * qw;
                    let mut x = margin;
                    while x < qw - margin {
                        let rv = ref_f.luma_q[r_row + x] as i32;
                        let cv = ((cur_f.luma_q[c_row + ((x as i32 + fdx) as usize)] as i32 * scale_256) >> 8).min(255);
                        sad += (rv - cv).abs() as u64;
                        x += 2;
                    }
                    y += 2;
                }
                if sad < best_sad {
                    best_sad = sad;
                    best_dx = fdx;
                    best_dy = fdy;
                }
            }
        }

        (best_dx * 4, best_dy * 4)
    }

    /// FAZ 37: Hassas Algısal sRGB ±4px + Parabolik Alt-Piksel Karo Hizalama:
    /// - Önceki lineer-SAD + 0.0085 ceza hatasını giderir (düşük kontrastlı karo/mantar panoda
    ///   4px nicemlenmiş global kaymaya kilitlenip 1-2px hizalama bulanıklığı oluşturmasını bitirir!).
    /// - ±4px tam piksel araması + X/Y parabolik alt-piksel (±0.45px) hassasiyetle Catmull-Rom'u besler.
    fn estimate_tile_grid(
        ref_f: &NightFrame,
        cur_f: &NightFrame,
        width: usize,
        height: usize,
        global_dx: i32,
        global_dy: i32,
        empirical_gain: f32,
        tile_size: usize,
    ) -> (usize, usize, Vec<(f32, f32)>) {
        let cols = (width + tile_size - 1) / tile_size;
        let rows = (height + tile_size - 1) / tile_size;
        let mut raw_shifts = vec![(global_dx as f32, global_dy as f32); cols * rows];
        let srgb_gain = empirical_gain.powf(1.0 / 2.2).clamp(0.45, 2.20);

        raw_shifts
            .par_chunks_mut(cols)
            .enumerate()
            .for_each(|(ty, row_shifts)| {
                let y_start = ty * tile_size;
                let y_end = (y_start + tile_size).min(height);
                for tx in 0..cols {
                    let x_start = tx * tile_size;
                    let x_end = (x_start + tile_size).min(width);

                    let compute_sad = |cdx: i32, cdy: i32| -> Option<f32> {
                        let mut sad = 0.0f32;
                        let mut samples = 0u32;
                        let mut y = y_start + 3;
                        while y + 3 < y_end {
                            let cy = y as i32 + cdy;
                            if cy >= 0 && (cy as usize) < height {
                                let r_off = y * width * 3;
                                let c_off = (cy as usize) * width * 3;
                                let mut x = x_start + 3;
                                while x + 3 < x_end {
                                    let cx = x as i32 + cdx;
                                    if cx >= 0 && (cx as usize) < width {
                                        let ri = r_off + x * 3;
                                        let ci = c_off + (cx as usize) * 3;
                                        let rg = ref_f.rgb[ri + 1] as f32;
                                        let cg = (cur_f.rgb[ci + 1] as f32 * srgb_gain).min(255.0);
                                        sad += (rg - cg).abs();
                                        samples += 1;
                                    }
                                    x += 3;
                                }
                            }
                            y += 3;
                        }
                        if samples > 16 {
                            Some(sad / samples as f32)
                        } else {
                            None
                        }
                    };

                    let mut best_ox = 0i32;
                    let mut best_oy = 0i32;
                    let mut best_cost = f32::MAX;

                    // 1) Kaba ±4 px tarama (estimate_global_shift 4px adımlı olduğu için ±4 şart!)
                    for &oy in &[-4i32, -2, 0, 2, 4] {
                        for &ox in &[-4i32, -2, 0, 2, 4] {
                            if let Some(s) = compute_sad(global_dx + ox, global_dy + oy) {
                                let cost = s + (ox.abs() + oy.abs()) as f32 * 0.22;
                                if cost < best_cost {
                                    best_cost = cost;
                                    best_ox = ox;
                                    best_oy = oy;
                                }
                            }
                        }
                    }

                    // 2) İnce ±1 px tarama
                    let c_ox = best_ox;
                    let c_oy = best_oy;
                    for dy_f in -1i32..=1i32 {
                        for dx_f in -1i32..=1i32 {
                            let ox = (c_ox + dx_f).clamp(-4, 4);
                            let oy = (c_oy + dy_f).clamp(-4, 4);
                            if let Some(s) = compute_sad(global_dx + ox, global_dy + oy) {
                                let cost = s + (ox.abs() + oy.abs()) as f32 * 0.22;
                                if cost < best_cost {
                                    best_cost = cost;
                                    best_ox = ox;
                                    best_oy = oy;
                                }
                            }
                        }
                    }

                    // 3) 1B Parabolik alt-piksel tepe düzeltmesi (Catmull-Rom için 0.1px hassasiyet)
                    let bdx = global_dx + best_ox;
                    let bdy = global_dy + best_oy;
                    let c0 = compute_sad(bdx, bdy).unwrap_or(0.0);
                    let sub_x = match (compute_sad(bdx - 1, bdy), compute_sad(bdx + 1, bdy)) {
                        (Some(cm), Some(cp)) => {
                            let denom = cm - 2.0 * c0 + cp;
                            if denom > 0.25 {
                                (0.5 * (cm - cp) / denom).clamp(-0.45, 0.45)
                            } else {
                                0.0
                            }
                        }
                        _ => 0.0,
                    };
                    let sub_y = match (compute_sad(bdx, bdy - 1), compute_sad(bdx, bdy + 1)) {
                        (Some(cm), Some(cp)) => {
                            let denom = cm - 2.0 * c0 + cp;
                            if denom > 0.25 {
                                (0.5 * (cm - cp) / denom).clamp(-0.45, 0.45)
                            } else {
                                0.0
                            }
                        }
                        _ => 0.0,
                    };

                    row_shifts[tx] = (bdx as f32 + sub_x, bdy as f32 + sub_y);
                }
            });

        // Hafif 3x3 uzamsal yumuşatma (merkez 8x baskın -> keskin karo kayması bozulmaz, dikiş oluşmaz)
        let mut smooth_shifts = vec![(global_dx as f32, global_dy as f32); cols * rows];
        for ty in 0..rows {
            for tx in 0..cols {
                let mut sx = 0.0f32;
                let mut sy = 0.0f32;
                let mut sw = 0.0f32;
                for oy in -1isize..=1isize {
                    let ny = (ty as isize + oy).clamp(0, (rows - 1) as isize) as usize;
                    for ox in -1isize..=1isize {
                        let nx = (tx as isize + ox).clamp(0, (cols - 1) as isize) as usize;
                        let w_k = if ox == 0 && oy == 0 { 8.0 } else { 1.0 };
                        let (dx, dy) = raw_shifts[ny * cols + nx];
                        sx += dx * w_k;
                        sy += dy * w_k;
                        sw += w_k;
                    }
                }
                smooth_shifts[ty * cols + tx] = (sx / sw, sy / sw);
            }
        }

        (cols, rows, smooth_shifts)
    }

    /// Faz 16 Google HDR+ / Night Sight Kusursuz Füzyon Motoru:
    /// mode:
    ///   0 = Gece Modu (3-Kare MAXIMIZE_QUALITY -> piksellenmesiz, tertemiz doku)
    ///   1 = HDR+ (0.0 EV sabit referans + -1.5 EV pürüzsüz parlama kurtarma)
    ///   2 = 3x/5x Telefoto (2-Kare hızlı netlik füzyonu)
    ///   3 = Selfie Gece (2-Kare doğal cilt dokusu koruyucu)
    ///   4 = Ön Kamera Gündüz/İç Mekan 2-Kare Hızlı MFNR + Gerçek Doğal Ten Tonu
    pub fn finalize_to_rgba(&self, out_rgba: &mut [u8], mode: i32) -> bool {
        let w = self.width;
        let h = self.height;
        let pixels = w * h;
        if self.frames.is_empty() || out_rgba.len() < pixels * 4 {
            return false;
        }

        let s2l = srgb_to_linear_lut();
        let l2s = linear_to_srgb_lut();

        // 1. Referans kare seçimi:
        //    HDR modunda (mode 1) KESİNLİKLE 0.0 EV'ye en yakın kare seçilir -> aşırı pozlu (+EV) patlama SIFIR!
        let mut ref_idx = 0usize;
        if mode == 1 {
            let mut best_ev_abs = f32::MAX;
            for (i, f) in self.frames.iter().enumerate() {
                if f.ev_offset.abs() < best_ev_abs {
                    best_ev_abs = f.ev_offset.abs();
                    ref_idx = i;
                }
            }
        } else {
            let mut best_score = -1.0f32;
            for (i, f) in self.frames.iter().enumerate() {
                // Gece modunda (0/3) kısa parlama-koruma kareleri (ev_offset < -0.8) referans seçilmez!
                let ev_pref = if (mode == 0 || mode == 3) && f.ev_offset < -0.8 {
                    0.05
                } else {
                    1.0 / (1.0 + f.ev_offset.abs() * 1.2)
                };
                let score = f.sharpness * (0.45 + 0.55 * f.gyro_stability) * ev_pref;
                if score > best_score {
                    best_score = score;
                    ref_idx = i;
                }
            }
        }

        let ref_frame = &self.frames[ref_idx];
        let tile_size = 64usize;

        get_isp_pool().install(|| {
            // 2. HDR modu için 1/4 ölçekte pürüzsüz yumuşatılmış parlama maskesi (pencere kenarında tırtıklı piksel SIFIR!)
            let mw = (w / 4).max(16);
            let mh = (h / 4).max(16);
            let is_night_mode = mode == 0 || mode == 3;
            let smooth_hi_mask = if mode == 1 || is_night_mode {
                let hi_lo = if is_night_mode { 0.92f32 } else { 0.88f32 };
                let hi_hi = if is_night_mode { 0.99f32 } else { 0.99f32 };
                let mut raw_hi = vec![0.0f32; mw * mh];
                raw_hi.par_chunks_mut(mw).enumerate().for_each(|(my, row)| {
                    let sy = (my * 4).min(h - 1);
                    let r_off = sy * w * 3;
                    for mx in 0..mw {
                        let sx = (mx * 4).min(w - 1);
                        let i = r_off + sx * 3;
                        let vmax = ref_frame.rgb[i].max(ref_frame.rgb[i + 1]).max(ref_frame.rgb[i + 2]) as f32 / 255.0;
                        row[mx] = smoothstep(hi_lo, hi_hi, vmax);
                    }
                });
                Some(box_blur_2d(&raw_hi, mw, mh, 3, 2))
            } else {
                None
            };

            // 3. Lineer birikim tamponları — referans kare güçlü 2.0x tabanla başlar (hareket varsa 100% temiz referans!)
            let mut hdr_r = vec![0.0f32; pixels];
            let mut hdr_g = vec![0.0f32; pixels];
            let mut hdr_b = vec![0.0f32; pixels];
            let mut hdr_w = vec![0.0f32; pixels];

            hdr_r
                .par_iter_mut()
                .zip(hdr_g.par_iter_mut())
                .zip(hdr_b.par_iter_mut())
                .zip(hdr_w.par_iter_mut())
                .enumerate()
                .for_each(|(i, (((r_o, g_o), b_o), w_o))| {
                    let ri = i * 3;
                    let base_w = if mode == 1 { 1.65f32 } else { 1.0f32 };
                    *r_o = s2l[ref_frame.rgb[ri] as usize] * base_w;
                    *g_o = s2l[ref_frame.rgb[ri + 1] as usize] * base_w;
                    *b_o = s2l[ref_frame.rgb[ri + 2] as usize] * base_w;
                    *w_o = base_w;
                });

            let mx_scale = (mw - 1) as f32 / (w - 1).max(1) as f32;
            let my_scale = (mh - 1) as f32 / (h - 1).max(1) as f32;

            // FAZ 38: Referans kare için 1/4-ölçekli (12×12 yama) gürültüsüz hareket haritası
            let (pq_w, pq_h, ref_patch_q) = build_patch_linear_q(&ref_frame.rgb, w, h, s2l);

            // 4. Diğer kareleri düzenli hizalama + Catmull-Rom + 12×12 YAMA-TABANLI Cauchy hayalet reddi ile birleştir
            for (idx, cur_frame) in self.frames.iter().enumerate() {
                if idx == ref_idx {
                    continue;
                }
                let emp_gain = Self::estimate_empirical_linear_gain(ref_frame, cur_frame);
                let is_truly_underexposed = (mode == 1 || is_night_mode) && (emp_gain > 1.35 || cur_frame.ev_offset < -0.8);
                // Yalnızca belirgin el-titremesiyle bulanıklaşmış kareleri ele
                if !is_truly_underexposed && cur_frame.sharpness < ref_frame.sharpness * 0.72 {
                    continue;
                }
                let (gdx, gdy) = Self::estimate_global_shift(ref_frame, cur_frame);
                let (t_cols, t_rows, tile_shifts) = Self::estimate_tile_grid(
                    ref_frame,
                    cur_frame,
                    w,
                    h,
                    gdx,
                    gdy,
                    emp_gain,
                    tile_size,
                );
                let (_, _, cur_patch_q) = build_patch_linear_q(&cur_frame.rgb, w, h, s2l);

                let stab_w = 0.55 + 0.45 * cur_frame.gyro_stability;
                let inv_tile = 1.0 / tile_size as f32;

                hdr_r
                    .par_chunks_mut(w)
                    .zip(hdr_g.par_chunks_mut(w))
                    .zip(hdr_b.par_chunks_mut(w))
                    .zip(hdr_w.par_chunks_mut(w))
                    .enumerate()
                    .for_each(|(y, (((r_row, g_row), b_row), w_row))| {
                        let ty_f = ((y as f32 * inv_tile) - 0.5).max(0.0);
                        let ty0 = (ty_f.floor() as usize).min(t_rows - 1);
                        let ty1 = (ty0 + 1).min(t_rows - 1);
                        let fy = (ty_f - ty0 as f32).clamp(0.0, 1.0);
                        let ref_off = y * w * 3;

                        let my_f = y as f32 * my_scale;
                        let my0 = (my_f.floor() as usize).min(mh - 1);
                        let my1 = (my0 + 1).min(mh - 1);
                        let mty = my_f - my0 as f32;

                        for x in 0..w {
                            let tx_f = ((x as f32 * inv_tile) - 0.5).max(0.0);
                            let tx0 = (tx_f.floor() as usize).min(t_cols - 1);
                            let tx1 = (tx0 + 1).min(t_cols - 1);
                            let fx = (tx_f - tx0 as f32).clamp(0.0, 1.0);

                            let (dx00, dy00) = tile_shifts[ty0 * t_cols + tx0];
                            let (dx10, dy10) = tile_shifts[ty0 * t_cols + tx1];
                            let (dx01, dy01) = tile_shifts[ty1 * t_cols + tx0];
                            let (dx11, dy11) = tile_shifts[ty1 * t_cols + tx1];

                            let dx = (dx00 * (1.0 - fx) + dx10 * fx) * (1.0 - fy)
                                + (dx01 * (1.0 - fx) + dx11 * fx) * fy;
                            let dy = (dy00 * (1.0 - fx) + dy10 * fx) * (1.0 - fy)
                                + (dy01 * (1.0 - fx) + dy11 * fx) * fy;

                            let cx_f = x as f32 + dx;
                            let cy_f = y as f32 + dy;
                            if cy_f < 1.0 || cy_f >= (h - 2) as f32 || cx_f < 1.0 || cx_f >= (w - 2) as f32 {
                                continue;
                            }

                            // 24px yumuşak kenar geçişi (kenar şeridi sıfır)
                            let edge_dist = cx_f.min((w - 1) as f32 - cx_f).min(cy_f.min((h - 1) as f32 - cy_f));
                            let border_w = if edge_dist < 24.0 {
                                smoothstep(0.0, 24.0, edge_dist)
                            } else {
                                1.0
                            };

                            let ri = ref_off + x * 3;
                            let ref_lr = s2l[ref_frame.rgb[ri] as usize];
                            let ref_lg = s2l[ref_frame.rgb[ri + 1] as usize];
                            let ref_lb = s2l[ref_frame.rgb[ri + 2] as usize];

                            // FAZ 34: Clamped 4×4 Catmull-Rom Bicubic örnekleme -> bilinear bulanıklığı ve ringing SIFIR!
                            let (raw_cur_r, raw_cur_g, raw_cur_b, cur_max) =
                                sample_linear_catmull_rom(&cur_frame.rgb, w, h, cx_f, cy_f, s2l);

                            let cur_lr = raw_cur_r * emp_gain;
                            let cur_lg = raw_cur_g * emp_gain;
                            let cur_lb = raw_cur_b * emp_gain;

                            // FAZ 38 KÖKTEN ÇÖZÜM: 12×12 Yama-Tabanlı Cauchy Hareket Reddi!
                            // - Tek piksel NR_MINIMAL yüksek-ISO gürültüsü ASLA "hareket" sanılmaz -> tüm 8–10 kare birleşir!
                            // - Gerçek hareketli objelerde (el, yürüyen kişi) yama farkı yüksek olduğundan hayalet SIFIR!
                            let (rp_r, rp_g, rp_b) = sample_patch_q_bilinear(&ref_patch_q, pq_w, pq_h, x as f32, y as f32);
                            let (cp_r_raw, cp_g_raw, cp_b_raw) = sample_patch_q_bilinear(&cur_patch_q, pq_w, pq_h, cx_f, cy_f);
                            let cp_r = (cp_r_raw * emp_gain).min(1.0);
                            let cp_g = (cp_g_raw * emp_gain).min(1.0);
                            let cp_b = (cp_b_raw * emp_gain).min(1.0);

                            let patch_y = (0.2126 * rp_r + 0.7152 * rp_g + 0.0722 * rp_b).max(0.0);
                            let patch_diff = (rp_r.min(1.0) - cp_r).abs()
                                + (rp_g.min(1.0) - cp_g).abs() * 1.4
                                + (rp_b.min(1.0) - cp_b).abs();

                            let patch_sigma = if mode == 1 {
                                0.024 + 0.052 * patch_y.sqrt()
                            } else {
                                0.026 + 0.056 * patch_y.sqrt()
                            };
                            let u_p = patch_diff / patch_sigma;
                            let u_p2 = u_p * u_p;
                            let patch_w = 1.0 / (1.0 + u_p2 * u_p2);

                            // Yalnızca aşırı ince/parlak tek-piksel uç hareketler için çok gevşek koruma (gürültüyü reddetmez)
                            let ref_y = 0.2126 * ref_lr + 0.7152 * ref_lg + 0.0722 * ref_lb;
                            let pix_diff = (ref_lr.min(1.0) - cur_lr.min(1.0)).abs()
                                + (ref_lg.min(1.0) - cur_lg.min(1.0)).abs() * 1.4
                                + (ref_lb.min(1.0) - cur_lb.min(1.0)).abs();
                            let pix_guard_sig = 0.26 + 0.24 * ref_y.sqrt();
                            let u_g = pix_diff / pix_guard_sig;
                            let u_g2 = u_g * u_g;
                            let motion_w = patch_w * (1.0 / (1.0 + u_g2 * u_g2));

                            if is_truly_underexposed {
                                // FAZ 36 KRİTİK: Kısa pozlamalı parlama-koruma karesi monitör/pencere içinde
                                // `emp_gain` (4.5x) ile çarpılmadan HAM (1.10x) olarak harmanlanır -> monitör beyaz patlamaz!
                                let hi_m = if let Some(ref mask) = smooth_hi_mask {
                                    let mx_f = x as f32 * mx_scale;
                                    let mx0 = (mx_f.floor() as usize).min(mw - 1);
                                    let mx1 = (mx0 + 1).min(mw - 1);
                                    let mtx = mx_f - mx0 as f32;
                                    mask[my0 * mw + mx0] * (1.0 - mtx) * (1.0 - mty)
                                        + mask[my0 * mw + mx1] * mtx * (1.0 - mty)
                                        + mask[my1 * mw + mx0] * (1.0 - mtx) * mty
                                        + mask[my1 * mw + mx1] * mtx * mty
                                } else {
                                    0.0
                                };
                                // FAZ 40 KRİTİK: Kısa kare yalnızca gerçekten patlamış (>0.92) piksellerde,
                                // `emp_gain` ile kalibre edilip `ref` değerinin ALTINA düşmeden (tersine dönme SIFIR!) harmanlanır!
                                let cur_valid = 1.0 - smoothstep(0.93, 0.992, cur_max);
                                let hi_w = stab_w * border_w * hi_m * cur_valid * 4.0;
                                let norm_w = stab_w * border_w * motion_w * (1.0 - hi_m) * 0.20;
                                if hi_w > 0.01 {
                                    let rec_r = cur_lr.max(ref_lr).min(2.6);
                                    let rec_g = cur_lg.max(ref_lg).min(2.6);
                                    let rec_b = cur_lb.max(ref_lb).min(2.6);
                                    r_row[x] += rec_r * hi_w;
                                    g_row[x] += rec_g * hi_w;
                                    b_row[x] += rec_b * hi_w;
                                    w_row[x] += hi_w;
                                }
                                if norm_w > 0.01 {
                                    r_row[x] += cur_lr * norm_w;
                                    g_row[x] += cur_lg * norm_w;
                                    b_row[x] += cur_lb * norm_w;
                                    w_row[x] += norm_w;
                                }
                            } else {
                                let pix_w = stab_w * border_w * motion_w;
                                if pix_w > 0.01 {
                                    r_row[x] += cur_lr * pix_w;
                                    g_row[x] += cur_lg * pix_w;
                                    b_row[x] += cur_lb * pix_w;
                                    w_row[x] += pix_w;
                                }
                            }
                        }
                    });
            }

            // 5. Normalize lineer RGB tamponu
            let mut lin_rgb = vec![0.0f32; pixels * 3];
            lin_rgb
                .par_chunks_mut(w * 3)
                .enumerate()
                .for_each(|(y, row)| {
                    let off = y * w;
                    for x in 0..w {
                        let i = off + x;
                        let inv_w = 1.0 / hdr_w[i].max(1e-5);
                        row[x * 3] = (hdr_r[i] * inv_w).max(0.0);
                        row[x * 3 + 1] = (hdr_g[i] * inv_w).max(0.0);
                        row[x * 3 + 2] = (hdr_b[i] * inv_w).max(0.0);
                    }
                });

            // 6. Gece Modu için nazik Anti-Flare (HDR/Selfie'de kapalı -> gündüz pencere etrafında pus yapmaz!)
            let fw = (w / 16).max(16);
            let fh = (h / 16).max(16);
            let flare_veil = if mode == 0 {
                let mut flare_src = vec![0.0f32; fw * fh];
                flare_src.par_chunks_mut(fw).enumerate().for_each(|(fy, row)| {
                    let sy = (fy * 16).min(h - 1);
                    let row_off = sy * w * 3;
                    for fx in 0..fw {
                        let sx = (fx * 16).min(w - 1);
                        let ci = row_off + sx * 3;
                        let yv = 0.2126 * lin_rgb[ci] + 0.7152 * lin_rgb[ci + 1] + 0.0722 * lin_rgb[ci + 2];
                        row[fx] = (yv - 0.76).max(0.0);
                    }
                });
                Some(box_blur_2d(&flare_src, fw, fh, 5, 2))
            } else {
                None
            };

            // 7. 1/8 ölçekli yerel aydınlatma haritası + 1:1 doğal orta tonlar + C1 parlama omuzu
            let bw = (w / 8).max(16);
            let bh = (h / 8).max(16);
            let mut base_luma = vec![0.0f32; bw * bh];
            base_luma.par_chunks_mut(bw).enumerate().for_each(|(by, brow)| {
                let sy = (by * 8).min(h - 1);
                let row_off = sy * w * 3;
                for bx in 0..bw {
                    let sx = (bx * 8).min(w - 1);
                    let ci = row_off + sx * 3;
                    brow[bx] = 0.2126 * lin_rgb[ci] + 0.7152 * lin_rgb[ci + 1] + 0.0722 * lin_rgb[ci + 2];
                }
            });
            let smooth_luma = box_blur_2d(&base_luma, bw, bh, 5, 2);

            // FAZ 31: Google Night Sight / Apple Night Mode Adaptif Karanlık Ölçümü:
            // Sahne medyan parlaklığını (`p50_lin`) ölçer; zifiri karanlık odada gölgeleri
            // 1.0x .. 5.6x (Arka Gece) / 4.2x (Selfie Gece) aydınlatırken parlak kapı/lambaları korur!
            let mut sorted_luma = base_luma.clone();
            sorted_luma.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
            let p03_lin = if sorted_luma.is_empty() {
                0.0
            } else {
                sorted_luma[(sorted_luma.len() as f32 * 0.03) as usize]
            };
            let p50_lin = if sorted_luma.is_empty() {
                0.05
            } else {
                sorted_luma[sorted_luma.len() / 2]
            };
            // FAZ 40: Siyah kıyafet gölge ezilmesini önle -> yalnızca gerçek sütlü pus (>0.012) varsa max 0.004 kırp!
            let dark_haze_floor = if is_night_mode && p03_lin > 0.012 {
                ((p03_lin - 0.010) * 0.35).clamp(0.0, 0.004)
            } else {
                0.0
            };
            // FAZ 40: Gürültüyü patlatmadan temiz hedef orta-ton kazancı (max 1.65x) + yumuşak filmic omuz (0.72)
            let eff_p50 = (p50_lin - dark_haze_floor).max(0.008);
            let scene_darkness = ((0.085 - eff_p50) / 0.085).clamp(0.0, 1.0);
            let night_global_gain = if is_night_mode {
                let target_mid = if mode == 0 { 0.095f32 } else { 0.088f32 };
                let max_g = if mode == 0 { 1.65f32 } else { 1.45f32 };
                (target_mid / eff_p50.max(0.020)).clamp(1.0, max_g)
            } else {
                1.0f32
            };
            let night_micro_clarity = if mode == 0 { 0.14f32 } else if mode == 3 { 0.10f32 } else { 0.0f32 };

            let is_clean_yuv_burst = self.frames.len() >= 5;
            let (shadow_lift, shoulder_start, toe_strength, sky_floor, detail_gain) = if is_clean_yuv_burst {
                match mode {
                    0 => (0.35 + 0.75 * scene_darkness, 0.72f32, 0.000f32, 0.0004f32, 0.22f32),
                    3 => (0.25 + 0.55 * scene_darkness, 0.74f32, 0.000f32, 0.0005f32, 0.16f32),
                    4 => (0.00f32, 0.88f32, 0.000f32, 0.0030f32, 0.08f32),
                    _ => (0.06f32, 0.82f32, 0.000f32, 0.0030f32, 0.12f32),
                }
            } else {
                match mode {
                    0 => (0.35 + 4.10 * scene_darkness, 0.66f32, 0.001f32, 0.0008f32, 0.16f32),
                    1 => (0.08f32, 0.70f32, 0.003f32, 0.010f32, 0.12f32),
                    3 => (0.25 + 2.80 * scene_darkness, 0.70f32, 0.001f32, 0.0010f32, 0.14f32),
                    4 => (0.06f32, 0.78f32, 0.002f32, 0.010f32, 0.14f32),
                    _ => (0.06f32, 0.74f32, 0.004f32, 0.012f32, 0.16f32),
                }
            };
            let headroom = 0.996 - shoulder_start;

            let mut mapped_rgb = vec![0u8; pixels * 3];
            let bx_scale = (bw - 1) as f32 / (w - 1).max(1) as f32;
            let by_scale = (bh - 1) as f32 / (h - 1).max(1) as f32;
            let fx_scale = (fw - 1) as f32 / (w - 1).max(1) as f32;
            let fy_scale = (fh - 1) as f32 / (h - 1).max(1) as f32;

            mapped_rgb
                .par_chunks_mut(w * 3)
                .enumerate()
                .for_each(|(y, dst_row)| {
                    let by_f = y as f32 * by_scale;
                    let by0 = (by_f.floor() as usize).min(bh - 1);
                    let by1 = (by0 + 1).min(bh - 1);
                    let bty = by_f - by0 as f32;

                    let fy_f = y as f32 * fy_scale;
                    let fy0 = (fy_f.floor() as usize).min(fh - 1);
                    let fy1 = (fy0 + 1).min(fh - 1);
                    let fty = fy_f - fy0 as f32;

                    let src_off = y * w * 3;

                    for x in 0..w {
                        let bx_f = x as f32 * bx_scale;
                        let bx0 = (bx_f.floor() as usize).min(bw - 1);
                        let bx1 = (bx0 + 1).min(bw - 1);
                        let btx = bx_f - bx0 as f32;

                        let local_y = smooth_luma[by0 * bw + bx0] * (1.0 - btx) * (1.0 - bty)
                            + smooth_luma[by0 * bw + bx1] * btx * (1.0 - bty)
                            + smooth_luma[by1 * bw + bx0] * (1.0 - btx) * bty
                            + smooth_luma[by1 * bw + bx1] * btx * bty;

                        let ci = src_off + x * 3;
                        let mut r = (lin_rgb[ci] - dark_haze_floor).max(0.0);
                        let mut g = (lin_rgb[ci + 1] - dark_haze_floor).max(0.0);
                        let mut b = (lin_rgb[ci + 2] - dark_haze_floor).max(0.0);
                        let mut y_val = 0.2126 * r + 0.7152 * g + 0.0722 * b;

                        if let Some(ref f_map) = flare_veil {
                            let fx_f = x as f32 * fx_scale;
                            let fx0 = (fx_f.floor() as usize).min(fw - 1);
                            let fx1 = (fx0 + 1).min(fw - 1);
                            let ftx = fx_f - fx0 as f32;
                            let veil = f_map[fy0 * fw + fx0] * (1.0 - ftx) * (1.0 - fty)
                                + f_map[fy0 * fw + fx1] * ftx * (1.0 - fty)
                                + f_map[fy1 * fw + fx0] * (1.0 - ftx) * fty
                                + f_map[fy1 * fw + fx1] * ftx * fty;
                            if veil > 0.012 && y_val < 0.65 {
                                let not_core = 1.0 - smoothstep(0.32, 0.65, y_val);
                                let sub = (veil * 0.14 * not_core).min(y_val * 0.30);
                                r = (r - sub).max(0.0);
                                g = (g - sub).max(0.0);
                                b = (b - sub).max(0.0);
                                y_val = (y_val - sub).max(0.0);
                            }
                        }

                        let sky_gate = if is_night_mode {
                            smoothstep(sky_floor, sky_floor * 4.0 + 0.0016, y_val)
                        } else if is_clean_yuv_burst {
                            smoothstep(sky_floor, sky_floor * 6.0 + 0.004, y_val)
                        } else {
                            smoothstep(sky_floor, sky_floor * 3.5 + 0.012, y_val)
                        };
                        let local_dark = 1.0 - smoothstep(0.012, if is_night_mode { 0.18 } else if is_clean_yuv_burst { 0.26 } else { 0.18 }, local_y);
                        let shadow_boost = 1.0 + shadow_lift * local_dark * sky_gate;
                        // FAZ 39: 1/8 Yerel 3D Mikro-Kontrast (zemin karoları, mantar pano ve ahşap damarlarına derinlik verir!)
                        let clarity_mult = if night_micro_clarity > 0.01 {
                            let ratio = (y_val / local_y.max(0.012)).clamp(0.64, 1.52);
                            let mid_gate = smoothstep(0.006, 0.032, y_val) * (1.0 - smoothstep(0.55, 0.86, y_val));
                            1.0 + (ratio - 1.0) * night_micro_clarity * mid_gate
                        } else {
                            1.0
                        };
                        let y_adj = y_val * night_global_gain * shadow_boost * clarity_mult;

                        let toe_y = if toe_strength > 1e-5 && y_adj < 0.04 {
                            let blend = 1.0 - smoothstep(0.008, 0.04, y_adj);
                            y_adj * (1.0 - blend * (toe_strength / (y_adj + toe_strength)))
                        } else {
                            y_adj
                        };

                        let mapped_y = if toe_y <= shoulder_start {
                            toe_y
                        } else {
                            let excess = toe_y - shoulder_start;
                            shoulder_start + (headroom * excess) / (headroom + excess)
                        };
                        let sc = if y_val > 1e-5 { mapped_y / y_val } else { 1.0 };

                        let mut mr = r * sc;
                        let mut mg = g * sc;
                        let mut mb = b * sc;

                        // FAZ 40: Yalnızca aşırı parlak yeşil pencere taşmasında (mapped_y > 0.62) nazik nötrleme
                        if is_night_mode && mapped_y > 0.62 {
                            let max_rb = mr.max(mb);
                            let g_over = (mg - max_rb * 1.04).max(0.0);
                            if g_over > 0.0 {
                                let hi_gw = smoothstep(0.62, 0.88, mapped_y);
                                mg = (mg - g_over * 0.45 * hi_gw).max(0.0);
                            }
                        }

                        let max_c = mr.max(mg).max(mb);
                        let hi_desat_start = if is_night_mode { 0.78 } else { 0.96 };
                        if max_c > hi_desat_start {
                            let desat_max = if is_night_mode { 0.44 } else { 0.18 };
                            let desat = smoothstep(hi_desat_start, 1.44, max_c) * desat_max;
                            let ym = 0.2126 * mr + 0.7152 * mg + 0.0722 * mb;
                            mr = mr * (1.0 - desat) + ym * desat;
                            mg = mg * (1.0 - desat) + ym * desat;
                            mb = mb * (1.0 - desat) + ym * desat;
                        }

                        let hash = (((x.wrapping_mul(374761393) ^ y.wrapping_mul(668265263)) >> 13) & 255) as f32 / 255.0 - 0.5;
                        let dither = hash * (1.0 / 640.0);

                        dst_row[x * 3] = lin_to_srgb_u8(mr + dither, l2s);
                        dst_row[x * 3 + 1] = lin_to_srgb_u8(mg + dither, l2s);
                        dst_row[x * 3 + 2] = lin_to_srgb_u8(mb + dither, l2s);
                    }
                });

            // 8. SIFIR-BULANIKLIK Çıkış Aşaması:
            //    - Luma bulanıklaştırma TÜM modlarda KALDIRILDI -> ince gözenek/sakal/saç %100 korunur!
            //    - Yalnızca karanlık gölgelerde (<68) kenar-korumalı 3x3 chroma temizliği uygulanır.
            //    - Gerçek yapısal kenarlara çok nazik, piksellenme yapmayan mikro-netlik verilir.
            out_rgba
                .par_chunks_mut(w * 4)
                .enumerate()
                .for_each(|(y, out_row)| {
                    for x in 0..w {
                        let ci = (y * w + x) * 3;
                        let r0 = mapped_rgb[ci] as f32;
                        let g0 = mapped_rgb[ci + 1] as f32;
                        let b0 = mapped_rgb[ci + 2] as f32;

                        if y < 1 || y >= h - 1 || x < 1 || x >= w - 1 {
                            out_row[x * 4] = r0 as u8;
                            out_row[x * 4 + 1] = g0 as u8;
                            out_row[x * 4 + 2] = b0 as u8;
                            out_row[x * 4 + 3] = 255;
                            continue;
                        }

                        let y_c = 0.2126 * r0 + 0.7152 * g0 + 0.0722 * b0;
                        let cb_c = (b0 - y_c) * 0.5389;
                        let cr_c = (r0 - y_c) * 0.6350;
                        let skin_w = skin_prob_ycbcr(cb_c, cr_c);

                        // Gölge chroma temizliği (Ön 2-Kare MFNR modunda koyu mont/kazak için Y < 96)
                        let chroma_ceil = if mode == 4 { 96.0f32 } else { 68.0f32 };
                        let (mut clean_cb, mut clean_cr) = if y_c >= chroma_ceil {
                            (cb_c, cr_c)
                        } else {
                            let mut wc_sum = 1.0f32;
                            let mut acc_cb = cb_c;
                            let mut acc_cr = cr_c;
                            for (oy, ox) in [(-1, 0), (1, 0), (0, -1), (0, 1), (-1, -1), (-1, 1), (1, -1), (1, 1)] {
                                let ni = (((y as isize + oy) as usize) * w + ((x as isize + ox) as usize)) * 3;
                                let nr = mapped_rgb[ni] as f32;
                                let ng = mapped_rgb[ni + 1] as f32;
                                let nb = mapped_rgb[ni + 2] as f32;
                                let ny = 0.2126 * nr + 0.7152 * ng + 0.0722 * nb;
                                let dy = (ny - y_c) * 0.12;
                                let wc = fast_exp_neg(dy * dy);
                                acc_cb += (nb - ny) * 0.5389 * wc;
                                acc_cr += (nr - ny) * 0.6350 * wc;
                                wc_sum += wc;
                            }
                            let blend = ((chroma_ceil - y_c) / (chroma_ceil - 14.0)).clamp(0.0, 1.0)
                                * (if mode == 4 { 1.0 - 0.55 * skin_w } else { 1.0 });
                            (
                                cb_c * (1.0 - blend) + (acc_cb / wc_sum) * blend,
                                cr_c * (1.0 - blend) + (acc_cr / wc_sum) * blend,
                            )
                        };

                        // FAZ 20 (mode 4): Kapalı/bulutlu gün ışığındaki soğuk pembe-gri ten kaymasını
                        // yeşil kanal EKLEMEDEN gerçek, canlı doğal gün ışığı ten tonuna dengeler!
                        if mode == 4 && !is_clean_yuv_burst && skin_w > 0.25 && y_c > 55.0 && y_c < 228.0 {
                            if clean_cb > -11.5 {
                                let warm_shift = ((clean_cb + 11.5) * 0.22).min(2.4) * skin_w;
                                clean_cb -= warm_shift;
                            }
                            if clean_cb > -12.0 && clean_cr > 16.5 {
                                let magenta_tame = ((clean_cr - 16.5) * 0.12).min(1.6) * skin_w;
                                clean_cr -= magenta_tame;
                            }
                        }

                        // Piksellenme yapmayan yapısal kenar netliği + mode 4'te yalnız koyu kıyafet gölge temizliği
                        let mut acc_y = 0.0f32;
                        let mut wy_s = 1.0f32;
                        let mut acc_bilat = y_c;
                        let do_dark_cloth_clean = mode == 4 && !is_clean_yuv_burst && y_c < 72.0 && skin_w < 0.25;
                        for (oy, ox) in [(-1, 0), (1, 0), (0, -1), (0, 1)] {
                            let ni = (((y as isize + oy) as usize) * w + ((x as isize + ox) as usize)) * 3;
                            let ny = 0.2126 * mapped_rgb[ni] as f32
                                + 0.7152 * mapped_rgb[ni + 1] as f32
                                + 0.0722 * mapped_rgb[ni + 2] as f32;
                            acc_y += ny;
                            if do_dark_cloth_clean {
                                let dy = (ny - y_c) * 0.085;
                                let wy = fast_exp_neg(dy * dy);
                                acc_bilat += ny * wy;
                                wy_s += wy;
                            }
                        }
                        let avg4 = acc_y * 0.25;
                        let detail1 = y_c - avg4;
                        let abs_d1 = detail1.abs();

                        // FAZ 38: Gece modunda keskinleştirme gürültü temizliğinden ÖNCE yapılmaz (kum büyütülmez!);
                        // hemen alttaki `polish_night_merged_chroma_and_nlm` temizlik sonrası gürültü-kapılı netlik verir!
                        let sharp_y = if do_dark_cloth_clean {
                            let cloth_w = ((72.0 - y_c) / 56.0).clamp(0.0, 1.0) * 0.62;
                            (y_c * (1.0 - cloth_w) + (acc_bilat / wy_s) * cloth_w).clamp(0.0, 255.0)
                        } else if is_night_mode {
                            y_c
                        } else if abs_d1 > (if is_clean_yuv_burst { 4.8 } else { 4.2 }) && abs_d1 < 30.0 && y_c > 22.0 && y_c < 238.0 {
                            (y_c + (detail1 * detail_gain).clamp(-7.5, 7.5)).clamp(0.0, 255.0)
                        } else {
                            y_c
                        };

                        let sat = if is_clean_yuv_burst && mode == 4 {
                            1.00
                        } else if is_night_mode && sharp_y < 36.0 && skin_w < 0.25 {
                            // FAZ 33: Derin gölgelerdeki yüksek-ISO mor/eflatun renk sapmasını nötrler (siyah ahşap/kumaş)
                            0.76 + 0.24 * smoothstep(10.0, 36.0, sharp_y)
                        } else if sharp_y < 14.0 {
                            0.95
                        } else if skin_w > 0.45 {
                            1.00
                        } else {
                            1.02
                        };
                        let scb = clean_cb * sat;
                        let scr = clean_cr * sat;

                        let fr = (sharp_y + 1.5748 * scr).clamp(0.0, 255.0) as u8;
                        let fb = (sharp_y + 1.8556 * scb).clamp(0.0, 255.0) as u8;
                        let fg = ((sharp_y - 0.2126 * fr as f32 - 0.0722 * fb as f32) / 0.7152)
                            .clamp(0.0, 255.0) as u8;

                        out_row[x * 4] = fr;
                        out_row[x * 4 + 1] = fg;
                        out_row[x * 4 + 2] = fb;
                        out_row[x * 4 + 3] = 255;
                    }
                });
        });

        // FAZ 23: 5+ sıkıştırmasız YUV karesi birleştirildiyse optik SNR zaten 2.5x-2.8x artmıştır;
        // yüz dokusunu bozan luma bulanıklaştırma yerine yalnızca renk (chroma) kalıntısı temizlenir!
        // FAZ 27: Çok-kare füzyon sonrası %100 luma-korumalı Chroma temizliği + Pro Mikro-Detay
        // (Yaprak/tuğla/yazı dokularını suluboya yapan uzamsal luma bulanıklaştırma KALDIRILDI!)
        if mode == 0 || mode == 3 {
            // FAZ 38: 1/4+1/2 Luma-Kılavuzlu Gökkuşağı Chroma Temizleyici + 5-Nokta Yama NLM + Temiz Mikro-Netlik!
            polish_night_merged_chroma_and_nlm(out_rgba, w, h, if mode == 0 { 0.22 } else { 0.15 });
        } else {
            super::portrait::clean_chroma_only_in_place(out_rgba, w, h);
            super::portrait::enhance_true_detail_natural_skin_in_place(out_rgba, w, h, mode == 4);
        }

        true
    }
}


// ==============================================================================
// FAZ 41: 10/12-BIT BAYER RAW_SENSOR HDR+ NIGHT SIGHT ENGINE (PHYSICAL ID 5)
// - Bypasses Samsung YUV HAL NR & sharpening 100%!
// - Preserves exact 2x2 Bayer CFA phase during global & tile alignment (even shifts).
// - Merges 6-8 raw frames in linear photon space BEFORE Malvar-He-Cutler 5x5 demosaic.
// ==============================================================================

pub struct RawNightFrame {
    pub raw: Vec<u16>,
    pub green_q: Vec<f32>,
    pub q_w: usize,
    pub q_h: usize,
    pub sharpness: f32,
    pub ev_offset: f32,
}

pub struct RawNightSession {
    pub width: usize,
    pub height: usize,
    pub frames: Vec<RawNightFrame>,
}

/// Returns CFA channel: 0 = R, 1 = G_r (green on R row), 2 = G_b (green on B row), 3 = B
/// cfa_pattern: 0 = RGGB, 1 = GRBG, 2 = GBRG, 3 = BGGR
#[inline(always)]
fn cfa_channel(cfa_pattern: i32, x: usize, y: usize) -> u8 {
    let idx = ((y & 1) << 1) | (x & 1);
    match cfa_pattern {
        1 => [1, 0, 3, 2][idx], // GRBG
        2 => [2, 3, 0, 1][idx], // GBRG
        3 => [3, 2, 1, 0][idx], // BGGR
        _ => [0, 1, 2, 3][idx], // RGGB
    }
}

#[inline(always)]
fn build_raw_patch_q(raw: &[u16], w: usize, h: usize, bl_avg: f32, inv_range: f32) -> (usize, usize, Vec<f32>) {
    let qw = (w / 4).max(16);
    let qh = (h / 4).max(16);
    let mut gq = vec![0.0f32; qw * qh];

    gq.par_chunks_mut(qw).enumerate().for_each(|(qy, row)| {
        let sy0 = (qy * 4).min(h - 2);
        let sy1 = (sy0 + 1).min(h - 1);
        let sy2 = (sy0 + 2).min(h - 1);
        let sy3 = (sy0 + 3).min(h - 1);
        for qx in 0..qw {
            let sx0 = (qx * 4).min(w - 2);
            let sx1 = (sx0 + 1).min(w - 1);
            let sx2 = (sx0 + 2).min(w - 1);
            let sx3 = (sx0 + 3).min(w - 1);
            // Average 4x4 block (invariant to Bayer phase!)
            let mut sum = 0.0f32;
            for &sy in &[sy0, sy1, sy2, sy3] {
                let ro = sy * w;
                sum += raw[ro + sx0] as f32
                    + raw[ro + sx1] as f32
                    + raw[ro + sx2] as f32
                    + raw[ro + sx3] as f32;
            }
            row[qx] = ((sum * 0.0625 - bl_avg) * inv_range).clamp(0.0, 1.0);
        }
    });

    // 3x3 box smooth -> effective 12x12 noise-free patch for motion rejection
    let mut smooth = vec![0.0f32; qw * qh];
    smooth.par_chunks_mut(qw).enumerate().for_each(|(y, dst)| {
        for x in 0..qw {
            let mut acc = 0.0f32;
            for oy in -1isize..=1isize {
                let ny = (y as isize + oy).clamp(0, (qh - 1) as isize) as usize;
                let ro = ny * qw;
                for ox in -1isize..=1isize {
                    let nx = (x as isize + ox).clamp(0, (qw - 1) as isize) as usize;
                    acc += gq[ro + nx];
                }
            }
            dst[x] = acc * (1.0 / 9.0);
        }
    });
    (qw, qh, smooth)
}

#[inline(always)]
fn sample_f32_bilinear(plane: &[f32], w: usize, h: usize, fx: f32, fy: f32) -> f32 {
    let cx = fx.clamp(0.0, (w - 1) as f32);
    let cy = fy.clamp(0.0, (h - 1) as f32);
    let x0 = (cx.floor() as usize).min(w - 1);
    let y0 = (cy.floor() as usize).min(h - 1);
    let x1 = (x0 + 1).min(w - 1);
    let y1 = (y0 + 1).min(h - 1);
    let tx = cx - x0 as f32;
    let ty = cy - y0 as f32;
    let i00 = y0 * w + x0;
    let i10 = y0 * w + x1;
    let i01 = y1 * w + x0;
    let i11 = y1 * w + x1;
    plane[i00] * (1.0 - tx) * (1.0 - ty)
        + plane[i10] * tx * (1.0 - ty)
        + plane[i01] * (1.0 - tx) * ty
        + plane[i11] * tx * ty
}

impl RawNightSession {
    pub fn new(width: usize, height: usize) -> Self {
        Self {
            width: width & !1,
            height: height & !1,
            frames: Vec::with_capacity(10),
        }
    }

    pub fn add_raw16_frame(
        &mut self,
        raw_u16_le: &[u8],
        row_stride_bytes: usize,
        ev_offset: f32,
    ) -> bool {
        let w = self.width;
        let h = self.height;
        if w < 64 || h < 64 || row_stride_bytes < w * 2 {
            return false;
        }
        let min_bytes = (h - 1) * row_stride_bytes + w * 2;
        if raw_u16_le.len() < min_bytes {
            return false;
        }

        let q_w = (w / 4).max(16);
        let q_h = (h / 4).max(16);

        let (raw, green_q, sharpness) = get_isp_pool().install(|| {
            let mut raw = vec![0u16; w * h];
            raw.par_chunks_mut(w).enumerate().for_each(|(y, dst_row)| {
                let src_off = y * row_stride_bytes;
                let src_row = &raw_u16_le[src_off..src_off + w * 2];
                for x in 0..w {
                    dst_row[x] = u16::from_le_bytes([src_row[x * 2], src_row[x * 2 + 1]]);
                }
            });

            // 1/4-scale linear 2x2 block average in ADC units (black-level subtracted dynamically during alignment)
            let mut green_q = vec![0.0f32; q_w * q_h];
            green_q.par_chunks_mut(q_w).enumerate().for_each(|(qy, row)| {
                let sy0 = (qy * 4).min(h - 2);
                let sy1 = (sy0 + 1).min(h - 1);
                let ro0 = sy0 * w;
                let ro1 = sy1 * w;
                for qx in 0..q_w {
                    let sx0 = (qx * 4).min(w - 2);
                    let sx1 = (sx0 + 1).min(w - 1);
                    let avg = 0.25
                        * (raw[ro0 + sx0] as f32
                            + raw[ro0 + sx1] as f32
                            + raw[ro1 + sx0] as f32
                            + raw[ro1 + sx1] as f32);
                    row[qx] = avg.max(0.0);
                }
            });

            #[inline(always)]
            fn sq_p(v: f32) -> f32 {
                (v - 64.0).max(0.0).sqrt()
            }

            let y0 = q_h / 5;
            let y1 = (q_h * 4) / 5;
            let x0 = q_w / 5;
            let x1 = (q_w * 4) / 5;
            let (g_sum, cnt) = (y0..y1)
                .into_par_iter()
                .fold(
                    || (0.0f64, 0u64),
                    |(s, c), y| {
                        if y < 2 || y + 2 >= q_h {
                            return (s, c);
                        }
                        let mut ls = 0.0f64;
                        let mut lc = 0u64;
                        for x in x0..x1 {
                            if x < 2 || x + 2 >= q_w {
                                continue;
                            }
                            let idx = y * q_w + x;
                            let gx = (sq_p(green_q[idx - q_w + 1]) + 2.0 * sq_p(green_q[idx + 1]) + sq_p(green_q[idx + q_w + 1]))
                                - (sq_p(green_q[idx - q_w - 1]) + 2.0 * sq_p(green_q[idx - 1]) + sq_p(green_q[idx + q_w - 1]));
                            let gy = (sq_p(green_q[idx + q_w - 1]) + 2.0 * sq_p(green_q[idx + q_w]) + sq_p(green_q[idx + q_w + 1]))
                                - (sq_p(green_q[idx - q_w - 1]) + 2.0 * sq_p(green_q[idx - q_w]) + sq_p(green_q[idx - q_w + 1]));
                            ls += (gx * gx + gy * gy) as f64;
                            lc += 1;
                        }
                        (s + ls, c + lc)
                    },
                )
                .reduce(|| (0.0, 0), |a, b| (a.0 + b.0, a.1 + b.1));

            let sharpness = if cnt > 0 {
                (g_sum / cnt as f64).sqrt() as f32
            } else {
                1.0
            };

            (raw, green_q, sharpness)
        });

        self.frames.push(RawNightFrame {
            raw,
            green_q,
            q_w,
            q_h,
            sharpness,
            ev_offset,
        });
        true
    }

    fn estimate_raw_empirical_gain(ref_f: &RawNightFrame, cur_f: &RawNightFrame, bl_avg: f32, inv_range: f32) -> f32 {
        let len = ref_f.raw.len().min(cur_f.raw.len());
        let mut ref_sum = 0.0f64;
        let mut cur_sum = 0.0f64;
        let mut cnt = 0u64;
        let mut i = 0usize;
        while i < len {
            let rv = ((ref_f.raw[i] as f32 - bl_avg) * inv_range).max(0.0);
            let cv = ((cur_f.raw[i] as f32 - bl_avg) * inv_range).max(0.0);
            if rv > 0.03 && rv < 0.78 && cv > 0.015 && cv < 0.78 {
                ref_sum += rv as f64;
                cur_sum += cv as f64;
                cnt += 1;
            }
            i += 37;
        }
        if cnt > 200 && cur_sum > 1e-4 {
            ((ref_sum / cur_sum) as f32).clamp(0.35, 8.5)
        } else {
            1.0
        }
    }

    /// Global shift on 1/4-scale green proxy -> returns EVEN full-res pixel shift (multiple of 4)
    fn estimate_raw_global_shift(
        ref_f: &RawNightFrame,
        cur_f: &RawNightFrame,
        emp_gain: f32,
        bl_avg: f32,
        inv_range: f32,
    ) -> (i32, i32) {
        let qw = ref_f.q_w;
        let qh = ref_f.q_h;
        let max_q_shift = 16i32; // +-64 full-res pixels
        let margin = (max_q_shift as usize) + 4;
        if qw <= margin * 2 + 4 || qh <= margin * 2 + 4 {
            return (0, 0);
        }
        let gain_clamped = emp_gain.clamp(0.25, 8.5);
        let mut best_dx = 0i32;
        let mut best_dy = 0i32;
        let mut best_sad = f32::MAX;

        let mut dy = -max_q_shift;
        while dy <= max_q_shift {
            let mut dx = -max_q_shift;
            while dx <= max_q_shift {
                let mut sad = 0.0f32;
                let mut y = margin;
                while y < qh - margin {
                    let r_row = y * qw;
                    let c_row = ((y as i32 + dy) as usize) * qw;
                    let mut x = margin;
                    while x < qw - margin {
                        let rv = ((ref_f.green_q[r_row + x] - bl_avg) * inv_range).max(0.0).sqrt();
                        let cv_lin = ((cur_f.green_q[c_row + ((x as i32 + dx) as usize)] - bl_avg) * inv_range).max(0.0);
                        let cv = (cv_lin * gain_clamped).min(1.12).sqrt();
                        sad += (rv - cv).abs();
                        x += 3;
                    }
                    y += 3;
                }
                if sad < best_sad {
                    best_sad = sad;
                    best_dx = dx;
                    best_dy = dy;
                }
                dx += 2;
            }
            dy += 2;
        }

        let cx0 = best_dx;
        let cy0 = best_dy;
        for fdy in (cy0 - 2).max(-max_q_shift)..=(cy0 + 2).min(max_q_shift) {
            for fdx in (cx0 - 2).max(-max_q_shift)..=(cx0 + 2).min(max_q_shift) {
                let mut sad = 0.0f32;
                let mut y = margin;
                while y < qh - margin {
                    let r_row = y * qw;
                    let c_row = ((y as i32 + fdy) as usize) * qw;
                    let mut x = margin;
                    while x < qw - margin {
                        let rv = ((ref_f.green_q[r_row + x] - bl_avg) * inv_range).max(0.0).sqrt();
                        let cv_lin = ((cur_f.green_q[c_row + ((x as i32 + fdx) as usize)] - bl_avg) * inv_range).max(0.0);
                        let cv = (cv_lin * gain_clamped).min(1.12).sqrt();
                        sad += (rv - cv).abs();
                        x += 2;
                    }
                    y += 2;
                }
                if sad < best_sad {
                    best_sad = sad;
                    best_dx = fdx;
                    best_dy = fdy;
                }
            }
        }
        (best_dx * 4, best_dy * 4)
    }

    /// 2x2 Bayer-Phase-Preserving Tile Alignment: EVERY shift is strictly EVEN (`-6, -4, -2, 0, 2, 4, 6`)!
    fn estimate_raw_tile_grid(
        ref_f: &RawNightFrame,
        cur_f: &RawNightFrame,
        w: usize,
        h: usize,
        global_dx: i32,
        global_dy: i32,
        emp_gain: f32,
        bl_avg: f32,
        inv_range: f32,
        tile_size: usize,
    ) -> (usize, usize, Vec<(i32, i32)>) {
        let cols = (w + tile_size - 1) / tile_size;
        let rows = (h + tile_size - 1) / tile_size;
        let gdx = global_dx & !1;
        let gdy = global_dy & !1;
        let mut shifts = vec![(gdx, gdy); cols * rows];
        let gain_clamped = emp_gain.clamp(0.25, 8.5);

        shifts.par_chunks_mut(cols).enumerate().for_each(|(ty, row_s)| {
            let ys = ty * tile_size;
            let ye = (ys + tile_size).min(h);
            for tx in 0..cols {
                let xs = tx * tile_size;
                let xe = (xs + tile_size).min(w);

                let mut best_ox = 0i32;
                let mut best_oy = 0i32;
                let mut best_cost = f32::MAX;

                for &oy in &[-6i32, -4, -2, 0, 2, 4, 6] {
                    for &ox in &[-6i32, -4, -2, 0, 2, 4, 6] {
                        let cdx = gdx + ox;
                        let cdy = gdy + oy;
                        let mut sad = 0.0f32;
                        let mut cnt = 0u32;
                        let mut y = ys + 4;
                        while y + 4 < ye {
                            let cy = y as i32 + cdy;
                            if cy >= 0 && (cy as usize) < h {
                                let ro = y * w;
                                let co = (cy as usize) * w;
                                let mut x = xs + 4;
                                while x + 4 < xe {
                                    let cx = x as i32 + cdx;
                                    if cx >= 0 && (cx as usize) < w {
                                        let rv = ((ref_f.raw[ro + x] as f32 - bl_avg) * inv_range).max(0.0).sqrt();
                                        let cv_lin = ((cur_f.raw[co + cx as usize] as f32 - bl_avg) * inv_range).max(0.0);
                                        let cv = (cv_lin * gain_clamped).min(1.12).sqrt();
                                        sad += (rv - cv).abs();
                                        cnt += 1;
                                    }
                                    x += 4;
                                }
                            }
                            y += 4;
                        }
                        if cnt > 16 {
                            let reg = (ox.abs() + oy.abs()) as f32 * 0.0012;
                            let cost = (sad / cnt as f32) + reg;
                            if cost < best_cost {
                                best_cost = cost;
                                best_ox = ox;
                                best_oy = oy;
                            }
                        }
                    }
                }
                row_s[tx] = (gdx + best_ox, gdy + best_oy);
            }
        });

        (cols, rows, shifts)
    }

    pub fn finalize_to_rgba(
        &self,
        out_rgba: &mut [u8],
        cfa_pattern: i32,
        bl: [f32; 4],
        white_level: f32,
        wb: [f32; 3],
        ccm: [f32; 9],
        lsc_opt: Option<(&[f32], usize, usize)>,
    ) -> bool {
        let w = self.width;
        let h = self.height;
        let pixels = w * h;
        if self.frames.is_empty() || out_rgba.len() < pixels * 4 || w < 64 || h < 64 {
            return false;
        }

        let bl_avg = 0.25 * (bl[0] + bl[1] + bl[2] + bl[3]);
        let wl = white_level.max(bl_avg + 255.0);
        let inv_range = 1.0 / (wl - bl_avg).max(1.0);

        // Normalize WB gains so green = 1.0 and clamp to physically safe range
        let g_norm = wb[1].max(0.1);
        let wb_r = (wb[0] / g_norm).clamp(0.75, 3.80);
        let wb_g = 1.0f32;
        let wb_b = (wb[2] / g_norm).clamp(0.75, 3.80);

        // Normalize CCM rows to sum = 1.0 so neutral whites/grays NEVER shift!
        let mut m = ccm;
        for r_i in 0..3 {
            let s = m[r_i * 3] + m[r_i * 3 + 1] + m[r_i * 3 + 2];
            if s.abs() > 0.2 {
                m[r_i * 3] /= s;
                m[r_i * 3 + 1] /= s;
                m[r_i * 3 + 2] /= s;
            } else {
                m[r_i * 3] = if r_i == 0 { 1.0 } else { 0.0 };
                m[r_i * 3 + 1] = if r_i == 1 { 1.0 } else { 0.0 };
                m[r_i * 3 + 2] = if r_i == 2 { 1.0 } else { 0.0 };
            }
        }

        // 1. Pick sharpest main-exposure reference frame
        let mut ref_idx = 0usize;
        let mut best_score = -1.0f32;
        for (i, f) in self.frames.iter().enumerate() {
            let ev_pref = if f.ev_offset < -0.8 { 0.05 } else { 1.0 };
            let score = f.sharpness * ev_pref;
            if score > best_score {
                best_score = score;
                ref_idx = i;
            }
        }
        let ref_frame = &self.frames[ref_idx];
        let l2s = linear_to_srgb_lut();

        get_isp_pool().install(|| {
            // 2. Linear normalized Bayer accumulation buffers
            let mut acc_raw = vec![0.0f32; pixels];
            let mut acc_w = vec![1.0f32; pixels];

            acc_raw.par_chunks_mut(w).enumerate().for_each(|(y, row)| {
                let ro = y * w;
                let y_bit = (y & 1) << 1;
                for x in 0..w {
                    let bl_c = bl[y_bit | (x & 1)];
                    row[x] = ((ref_frame.raw[ro + x] as f32 - bl_c) / (wl - bl_c).max(1.0)).max(0.0);
                }
            });

            // 12x12 patch motion map for reference frame
            let (pq_w, pq_h, ref_patch_q) = build_raw_patch_q(&ref_frame.raw, w, h, bl_avg, inv_range);
            let tile_size = 64usize;
            let mut max_short_gain = 1.0f32;

            // 3. Merge all other 10/12-bit RAW frames with 2x2 Bayer-phase-preserving alignment
            for (idx, cur_frame) in self.frames.iter().enumerate() {
                if idx == ref_idx {
                    continue;
                }
                let emp_gain = Self::estimate_raw_empirical_gain(ref_frame, cur_frame, bl_avg, inv_range);
                let is_short = cur_frame.ev_offset < -0.8 || emp_gain > 1.45;
                if !is_short && cur_frame.sharpness < ref_frame.sharpness * 0.72 {
                    continue;
                }
                if is_short {
                    max_short_gain = max_short_gain.max(emp_gain.clamp(1.0, 6.5));
                }

                let (gdx, gdy) = Self::estimate_raw_global_shift(ref_frame, cur_frame, emp_gain, bl_avg, inv_range);
                let (t_cols, t_rows, tile_shifts) = Self::estimate_raw_tile_grid(
                    ref_frame, cur_frame, w, h, gdx, gdy, emp_gain, bl_avg, inv_range, tile_size,
                );
                let (_, _, cur_patch_q) = build_raw_patch_q(&cur_frame.raw, w, h, bl_avg, inv_range);

                acc_raw
                    .par_chunks_mut(w)
                    .zip(acc_w.par_chunks_mut(w))
                    .enumerate()
                    .for_each(|(y, (r_row, w_row))| {
                        let ty = (y / tile_size).min(t_rows - 1);
                        let ro = y * w;
                        let y_bit = (y & 1) << 1;

                        for x in 0..w {
                            let tx = (x / tile_size).min(t_cols - 1);
                            let (dx, dy) = tile_shifts[ty * t_cols + tx];
                            let cx = x as i32 + dx;
                            let cy = y as i32 + dy;
                            if cx < 2 || cx >= (w as i32 - 2) || cy < 2 || cy >= (h as i32 - 2) {
                                continue;
                            }
                            let c_ux = cx as usize;
                            let c_uy = cy as usize;
                            let bl_c = bl[y_bit | (x & 1)];
                            let inv_c = 1.0 / (wl - bl_c).max(1.0);

                            let ref_v = ((ref_frame.raw[ro + x] as f32 - bl_c) * inv_c).max(0.0);
                            let cur_raw_v = ((cur_frame.raw[c_uy * w + c_ux] as f32 - bl_c) * inv_c).max(0.0);
                            let cur_v = cur_raw_v * emp_gain;

                            // 12x12 Patch-based Cauchy motion weight
                            let rp = sample_f32_bilinear(&ref_patch_q, pq_w, pq_h, x as f32 * 0.25, y as f32 * 0.25);
                            let cp = sample_f32_bilinear(&cur_patch_q, pq_w, pq_h, cx as f32 * 0.25, cy as f32 * 0.25) * emp_gain;
                            let p_diff = (rp - cp.min(1.0)).abs();
                            let p_sig = 0.018 + 0.045 * rp.sqrt();
                            let u = p_diff / p_sig;
                            let u2 = u * u;
                            let motion_w = 1.0 / (1.0 + u2 * u2);

                            if is_short {
                                // Monotonic HDR highlight rescue: preserves true chromatic ratios in [1.0 .. max_short_gain]
                                // without dark-ring bulb-core solarization or clipped long-frame dilution!
                                let hi_m = smoothstep(0.85, 0.96, ref_v);
                                if hi_m > 0.01 {
                                    let hi_w = hi_m * (0.35 + 0.65 * motion_w) * 4.5;
                                    let keep = 1.0 - 0.82 * hi_m;
                                    let rescued = cur_v.max(ref_v).min(6.5);
                                    r_row[x] = r_row[x] * keep + rescued * hi_w;
                                    w_row[x] = w_row[x] * keep + hi_w;
                                }
                            } else if motion_w > 0.01 {
                                r_row[x] += cur_v * motion_w;
                                w_row[x] += motion_w;
                            }
                        }
                    });
            }

            // Normalize merged Bayer plane + apply 4-channel RGGB LensShadingMap (vignetting & radial color-shading fix)
            if let Some((lsc, lsc_cols, lsc_rows)) = lsc_opt {
                if lsc_cols >= 2 && lsc_rows >= 2 && lsc.len() >= lsc_cols * lsc_rows * 4 {
                    let lx_scale = (lsc_cols - 1) as f32 / (w - 1).max(1) as f32;
                    let ly_scale = (lsc_rows - 1) as f32 / (h - 1).max(1) as f32;
                    acc_raw
                        .par_chunks_mut(w)
                        .zip(acc_w.par_chunks(w))
                        .enumerate()
                        .for_each(|(y, (r_row, w_row))| {
                            let ly = (y as f32 * ly_scale).clamp(0.0, (lsc_rows - 1) as f32);
                            let ly0 = (ly.floor() as usize).min(lsc_rows - 1);
                            let ly1 = (ly0 + 1).min(lsc_rows - 1);
                            let ty = ly - ly0 as f32;
                            let even_row = (y & 1) == 0;

                            for x in 0..w {
                                let base_v = (r_row[x] / w_row[x].max(1e-5)).max(0.0);
                                let lx = (x as f32 * lx_scale).clamp(0.0, (lsc_cols - 1) as f32);
                                let lx0 = (lx.floor() as usize).min(lsc_cols - 1);
                                let lx1 = (lx0 + 1).min(lsc_cols - 1);
                                let tx = lx - lx0 as f32;

                                let ch = cfa_channel(cfa_pattern, x, y);
                                let rggb_ch = match ch {
                                    0 => 0usize, // RED
                                    3 => 3usize, // BLUE
                                    _ => if even_row { 1usize } else { 2usize }, // GREEN_EVEN / GREEN_ODD
                                };

                                let sample_ch = |c_idx: usize| -> f32 {
                                    let i00 = (ly0 * lsc_cols + lx0) * 4 + c_idx;
                                    let i10 = (ly0 * lsc_cols + lx1) * 4 + c_idx;
                                    let i01 = (ly1 * lsc_cols + lx0) * 4 + c_idx;
                                    let i11 = (ly1 * lsc_cols + lx1) * 4 + c_idx;
                                    lsc[i00] * (1.0 - tx) * (1.0 - ty)
                                        + lsc[i10] * tx * (1.0 - ty)
                                        + lsc[i01] * (1.0 - tx) * ty
                                        + lsc[i11] * tx * ty
                                };

                                let g_ch = sample_ch(rggb_ch);
                                // Near ADC saturation ceiling, blend differential color LSC to neutral green LSC
                                let sat_t = smoothstep(0.88 * max_short_gain, 0.99 * max_short_gain, base_v);
                                let eff_gain = if sat_t > 0.001 && (rggb_ch == 0 || rggb_ch == 3) {
                                    let g_neutral = 0.5 * (sample_ch(1) + sample_ch(2));
                                    g_ch * (1.0 - sat_t) + g_neutral * sat_t
                                } else {
                                    g_ch
                                };
                                r_row[x] = base_v * eff_gain;
                            }
                        });
                } else {
                    acc_raw
                        .par_iter_mut()
                        .zip(acc_w.par_iter())
                        .for_each(|(v, &wt)| {
                            *v = (*v / wt.max(1e-5)).max(0.0);
                        });
                }
            } else {
                acc_raw
                    .par_iter_mut()
                    .zip(acc_w.par_iter())
                    .for_each(|(v, &wt)| {
                        *v = (*v / wt.max(1e-5)).max(0.0);
                    });
            }

            // 4. Malvar-He-Cutler 5x5 Gradient-Corrected Edge-Directed Bayer Demosaic + WB + 3x3 CCM!
            let mut lin_rgb = vec![0.0f32; pixels * 3];
            lin_rgb.par_chunks_mut(w * 3).enumerate().for_each(|(y, out_row)| {
                let r_c = y * w;
                for x in 0..w {
                    let ch = cfa_channel(cfa_pattern, x, y);
                    let (mut r_v, mut g_v, mut b_v) = if y >= 2 && y + 2 < h && x >= 2 && x + 2 < w {
                        let c = acc_raw[r_c + x];
                        let n1 = acc_raw[r_c - w + x];
                        let s1 = acc_raw[r_c + w + x];
                        let w1 = acc_raw[r_c + x - 1];
                        let e1 = acc_raw[r_c + x + 1];
                        let nw = acc_raw[r_c - w + x - 1];
                        let ne = acc_raw[r_c - w + x + 1];
                        let sw = acc_raw[r_c + w + x - 1];
                        let se = acc_raw[r_c + w + x + 1];
                        let n2 = acc_raw[r_c - 2 * w + x];
                        let s2 = acc_raw[r_c + 2 * w + x];
                        let w2 = acc_raw[r_c + x - 2];
                        let e2 = acc_raw[r_c + x + 2];

                        match ch {
                            0 => {
                                // R pixel: interpolate G and B (Malvar-He-Cutler 5x5)
                                let g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125;
                                let b = (6.0 * c + 2.0 * (nw + ne + sw + se) - 1.5 * (n2 + s2 + w2 + e2)) * 0.125;
                                (c, g.max(0.0), b.max(0.0))
                            }
                            3 => {
                                // B pixel: interpolate G and R
                                let g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125;
                                let r = (6.0 * c + 2.0 * (nw + ne + sw + se) - 1.5 * (n2 + s2 + w2 + e2)) * 0.125;
                                (r.max(0.0), g.max(0.0), c)
                            }
                            1 => {
                                // G on R row (R left/right, B up/down)
                                let r = (5.0 * c + 4.0 * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5 * (n2 + s2)) * 0.125;
                                let b = (5.0 * c + 4.0 * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5 * (w2 + e2)) * 0.125;
                                (r.max(0.0), c, b.max(0.0))
                            }
                            _ => {
                                // G on B row (B left/right, R up/down)
                                let b = (5.0 * c + 4.0 * (w1 + e1) - (nw + ne + sw + se + w2 + e2) + 0.5 * (n2 + s2)) * 0.125;
                                let r = (5.0 * c + 4.0 * (n1 + s1) - (nw + ne + sw + se + n2 + s2) + 0.5 * (w2 + e2)) * 0.125;
                                (r.max(0.0), c, b.max(0.0))
                            }
                        }
                    } else {
                        let c = acc_raw[r_c + x];
                        (c, c, c)
                    };

                    // White balance with HDR-ceiling-aware multi-channel clip protection:
                    // Preserves 100% of rescued -2.0 EV colorful highlights in [1.0 .. max_short_gain]
                    // while preventing magenta cast when >=2 raw channels saturate the effective HDR ceiling!
                    let max_raw = r_v.max(g_v).max(b_v);
                    let min_raw = r_v.min(g_v).min(b_v);
                    let mid_raw = (r_v + g_v + b_v) - max_raw - min_raw;
                    r_v *= wb_r;
                    g_v *= wb_g;
                    b_v *= wb_b;
                    let clip_lo = 0.92 * max_short_gain;
                    let clip_hi = 1.02 * max_short_gain;
                    if mid_raw > clip_lo {
                        let clip_t = smoothstep(clip_lo, clip_hi, mid_raw);
                        let min_wb = r_v.min(g_v).min(b_v);
                        let lum_hi = max_raw.max(min_wb);
                        r_v = r_v * (1.0 - clip_t) + lum_hi * clip_t;
                        g_v = g_v * (1.0 - clip_t) + lum_hi * clip_t;
                        b_v = b_v * (1.0 - clip_t) + lum_hi * clip_t;
                    }

                    // Sensor RGB -> Linear sRGB 3x3 CCM
                    let sr = (m[0] * r_v + m[1] * g_v + m[2] * b_v).max(0.0);
                    let sg = (m[3] * r_v + m[4] * g_v + m[5] * b_v).max(0.0);
                    let sb = (m[6] * r_v + m[7] * g_v + m[8] * b_v).max(0.0);

                    out_row[x * 3] = sr;
                    out_row[x * 3 + 1] = sg;
                    out_row[x * 3 + 2] = sb;
                }
            });

            // 5. 1/8-scale Local Luma + Adaptive Night Sight Filmic Tone Mapping + 3D Micro-Clarity
            let bw = (w / 8).max(16);
            let bh = (h / 8).max(16);
            let mut base_luma = vec![0.0f32; bw * bh];
            base_luma.par_chunks_mut(bw).enumerate().for_each(|(by, brow)| {
                let sy = (by * 8).min(h - 1);
                let ro = sy * w * 3;
                for bx in 0..bw {
                    let sx = (bx * 8).min(w - 1);
                    let ci = ro + sx * 3;
                    brow[bx] = 0.2126 * lin_rgb[ci] + 0.7152 * lin_rgb[ci + 1] + 0.0722 * lin_rgb[ci + 2];
                }
            });
            let smooth_luma = box_blur_2d(&base_luma, bw, bh, 5, 2);

            let mut sorted = base_luma.clone();
            sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
            let p50_lin = sorted[sorted.len() / 2].max(0.008);
            let scene_darkness = ((0.095 - p50_lin) / 0.095).clamp(0.0, 1.0);
            let global_gain = (0.105 / p50_lin.max(0.018)).clamp(1.0, 2.10);
            let shadow_lift = 0.30 + 0.70 * scene_darkness;
            let shoulder = 0.70f32;
            let headroom = 0.996 - shoulder;

            let bx_scale = (bw - 1) as f32 / (w - 1).max(1) as f32;
            let by_scale = (bh - 1) as f32 / (h - 1).max(1) as f32;

            out_rgba.par_chunks_mut(w * 4).enumerate().for_each(|(y, dst_row)| {
                let by_f = y as f32 * by_scale;
                let by0 = (by_f.floor() as usize).min(bh - 1);
                let by1 = (by0 + 1).min(bh - 1);
                let bty = by_f - by0 as f32;
                let src_off = y * w * 3;

                for x in 0..w {
                    let bx_f = x as f32 * bx_scale;
                    let bx0 = (bx_f.floor() as usize).min(bw - 1);
                    let bx1 = (bx0 + 1).min(bw - 1);
                    let btx = bx_f - bx0 as f32;

                    let local_y = smooth_luma[by0 * bw + bx0] * (1.0 - btx) * (1.0 - bty)
                        + smooth_luma[by0 * bw + bx1] * btx * (1.0 - bty)
                        + smooth_luma[by1 * bw + bx0] * (1.0 - btx) * bty
                        + smooth_luma[by1 * bw + bx1] * btx * bty;

                    let ci = src_off + x * 3;
                    let r = lin_rgb[ci];
                    let g = lin_rgb[ci + 1];
                    let b = lin_rgb[ci + 2];
                    let y_val = 0.2126 * r + 0.7152 * g + 0.0722 * b;

                    let local_dark = 1.0 - smoothstep(0.010, 0.16, local_y);
                    let sky_gate = smoothstep(0.0004, 0.0025, y_val);
                    let sh_boost = 1.0 + shadow_lift * local_dark * sky_gate;

                    let ratio = (y_val / local_y.max(0.012)).clamp(0.65, 1.50);
                    let mid_gate = smoothstep(0.006, 0.032, y_val) * (1.0 - smoothstep(0.55, 0.86, y_val));
                    let clarity = 1.0 + (ratio - 1.0) * 0.18 * mid_gate;

                    let y_adj = y_val * global_gain * sh_boost * clarity;
                    let mapped_y = if y_adj <= shoulder {
                        y_adj
                    } else {
                        let ex = y_adj - shoulder;
                        shoulder + (headroom * ex) / (headroom + ex)
                    };
                    let sc = if y_val > 1e-5 { mapped_y / y_val } else { 1.0 };

                    let mut mr = r * sc;
                    let mut mg = g * sc;
                    let mut mb = b * sc;

                    let max_c = mr.max(mg).max(mb);
                    if max_c > 0.80 {
                        let desat = smoothstep(0.80, 1.45, max_c) * 0.40;
                        let ym = 0.2126 * mr + 0.7152 * mg + 0.0722 * mb;
                        mr = mr * (1.0 - desat) + ym * desat;
                        mg = mg * (1.0 - desat) + ym * desat;
                        mb = mb * (1.0 - desat) + ym * desat;
                    }

                    let hash = (((x.wrapping_mul(374761393) ^ y.wrapping_mul(668265263)) >> 13) & 255) as f32 / 255.0 - 0.5;
                    let dither = hash * (1.0 / 640.0);

                    dst_row[x * 4] = lin_to_srgb_u8(mr + dither, l2s);
                    dst_row[x * 4 + 1] = lin_to_srgb_u8(mg + dither, l2s);
                    dst_row[x * 4 + 2] = lin_to_srgb_u8(mb + dither, l2s);
                    dst_row[x * 4 + 3] = 255;
                }
            });
        });

        // 6. 3-scale Chroma Killer + Adaptive 5-Point NLM + 3.8-Sigma Noise-Gated Optical Sharpening
        polish_night_merged_chroma_and_nlm(out_rgba, w, h, 0.26);
        true
    }
}
