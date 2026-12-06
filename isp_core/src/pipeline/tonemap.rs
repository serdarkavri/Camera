use super::types::RgbPixel;

#[inline(always)]
pub fn linear_to_srgb(c: f32) -> f32 {
    let v = c.clamp(0.0, 1.0);
    if v <= 0.0031308 {
        12.92 * v
    } else {
        1.055 * v.powf(1.0 / 2.4) - 0.055
    }
}

#[allow(dead_code)]
pub fn aces_filmic_pixel(_rgb: &mut [RgbPixel]) {}
