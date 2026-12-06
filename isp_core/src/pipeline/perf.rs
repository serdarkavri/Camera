use rayon::{ThreadPool, ThreadPoolBuilder};
use std::sync::OnceLock;

static ISP_POOL: OnceLock<ThreadPool> = OnceLock::new();
static SRGB_TO_LIN_LUT: OnceLock<[f32; 256]> = OnceLock::new();
static LIN_TO_SRGB_LUT: OnceLock<[u8; 4096]> = OnceLock::new();

/// Snapdragon 8 Elite (8 çekirdek) için dengeli iş parçacığı havuzu:
/// 2 çekirdeği Android 120Hz UI / RenderThread ve Camera2 HAL önizlemesi için boş bırakır,
/// kalan 4-6 çekirdeği maksimum verim ve düşük ısınma ile görüntü işleme için kullanır.
pub fn get_isp_pool() -> &'static ThreadPool {
    ISP_POOL.get_or_init(|| {
        let logical = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(6);
        let workers = logical.saturating_sub(2).clamp(4, 6);
        ThreadPoolBuilder::new()
            .num_threads(workers)
            .thread_name(|i| format!("rust-isp-{}", i))
            .build()
            .expect("ISP Rayon thread pool baslatilamadi")
    })
}

/// Hızlı ve dalgasız exp(-x) yaklaşımı (x >= 0.0).
#[inline(always)]
pub fn fast_exp_neg(x: f32) -> f32 {
    if x <= 0.0 {
        return 1.0;
    }
    if x >= 11.5 {
        return 0.0;
    }
    let t = 1.0 + x * 0.125;
    let t2 = t * t;
    let t4 = t2 * t2;
    1.0 / (t4 * t4)
}

/// Ön hesaplanmış sRGB u8 -> Linear f32 [0.0..1.0] tablosu (döngü içinde powf çağrısı sıfır)
#[inline(always)]
pub fn srgb_to_linear_lut() -> &'static [f32; 256] {
    SRGB_TO_LIN_LUT.get_or_init(|| {
        let mut lut = [0.0f32; 256];
        for i in 0..256 {
            let s = i as f32 / 255.0;
            lut[i] = if s <= 0.04045 {
                s / 12.92
            } else {
                ((s + 0.055) / 1.055).powf(2.4)
            };
        }
        lut
    })
}

/// Ön hesaplanmış Linear f32 [0.0..1.0] -> sRGB u8 tablosu (4096 adım = 12-bit hassasiyet)
#[inline(always)]
pub fn linear_to_srgb_lut() -> &'static [u8; 4096] {
    LIN_TO_SRGB_LUT.get_or_init(|| {
        let mut lut = [0u8; 4096];
        for i in 0..4096 {
            let v = i as f32 / 4095.0;
            let s = if v <= 0.0031308 {
                12.92 * v
            } else {
                1.055 * v.powf(1.0 / 2.4) - 0.055
            };
            lut[i] = (s.clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
        }
        lut
    })
}

#[inline(always)]
pub fn lin_to_srgb_u8(v: f32, lut: &[u8; 4096]) -> u8 {
    let idx = (v.clamp(0.0, 1.0) * 4095.0 + 0.5) as usize;
    lut[idx.min(4095)]
}
