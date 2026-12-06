use super::types::RgbPixel;

#[inline(always)]
pub fn aces_filmic_pixel(p: RgbPixel) -> RgbPixel {
    // S-Curve kontrast eğrisi color.rs içinde uygulandığı için çift sıkıştırma yapmadan geçir
    p
}

#[inline(always)]
pub fn linear_to_srgb(c: f32) -> f32 {
    let v = c.clamp(0.0, 1.0);
    if v <= 0.0031308 {
        12.92 * v
    } else {
        1.055 * v.powf(1.0 / 2.4) - 0.055
    }
}
