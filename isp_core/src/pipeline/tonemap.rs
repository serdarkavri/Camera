use super::types::RgbPixel;
use rayon::prelude::*;

#[inline(always)]
fn linear_to_srgb(c: f32) -> f32 {
    let v = c.clamp(0.0, 1.0);
    if v <= 0.0031308 {
        12.92 * v
    } else {
        1.055 * v.powf(1.0 / 2.4) - 0.055
    }
}

pub fn apply_aces_and_srgb_gamma(rgb: &mut [RgbPixel]) {
    rgb.par_iter_mut().for_each(|p| {
        p.r = linear_to_srgb(p.r);
        p.g = linear_to_srgb(p.g);
        p.b = linear_to_srgb(p.b);
    });
}
