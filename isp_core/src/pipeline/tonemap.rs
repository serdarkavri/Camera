use super::types::RgbPixel;

#[inline(always)]
pub fn aces_filmic_channel(x: f32) -> f32 {
    let v = x.max(0.0);
    let a = 2.51;
    let b = 0.03;
    let c = 2.43;
    let d = 0.59;
    let e = 0.14;
    ((v * (a * v + b)) / (v * (c * v + d) + e)).clamp(0.0, 1.0)
}

#[inline(always)]
pub fn aces_filmic_pixel(p: RgbPixel) -> RgbPixel {
    RgbPixel {
        r: aces_filmic_channel(p.r),
        g: aces_filmic_channel(p.g),
        b: aces_filmic_channel(p.b),
    }
}

#[inline(always)]
pub fn linear_to_srgb(linear: f32) -> f32 {
    let c = linear.clamp(0.0, 1.0);
    if c <= 0.0031308 {
        12.92 * c
    } else {
        1.055 * c.powf(1.0 / 2.4) - 0.055
    }
}
