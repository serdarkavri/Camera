use rayon::{ThreadPool, ThreadPoolBuilder};
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::OnceLock;

/// 0 = Pil Dostu (3 çekirdek), 1 = Dengeli (5 çekirdek), 2 = Maksimum Oryon V2 (6 çekirdek)
/// Snapdragon 8 Elite (SM8750-AC) 8 çekirdeklidir; 2 çekirdek daima 120Hz RenderThread ve
/// Samsung ProVisual HAL önizlemesine ayrılır.
static ACTIVE_PERF_PROFILE: AtomicU8 = AtomicU8::new(1);

static POOL_ECO: OnceLock<ThreadPool> = OnceLock::new();
static POOL_BALANCED: OnceLock<ThreadPool> = OnceLock::new();
static POOL_MAX: OnceLock<ThreadPool> = OnceLock::new();

static SRGB_TO_LIN_LUT: OnceLock<[f32; 256]> = OnceLock::new();
static LIN_TO_SRGB_LUT: OnceLock<[u8; 4096]> = OnceLock::new();

pub fn set_performance_profile(profile: u8) {
    ACTIVE_PERF_PROFILE.store(profile.min(2), Ordering::Relaxed);
}

pub fn get_performance_profile() -> u8 {
    ACTIVE_PERF_PROFILE.load(Ordering::Relaxed)
}

fn build_pool(target_threads: usize, prefix: &'static str) -> ThreadPool {
    let logical = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(8);
    let max_safe = logical.saturating_sub(2).clamp(2, 6);
    let workers = target_threads.min(max_safe).max(2);
    ThreadPoolBuilder::new()
        .num_threads(workers)
        .thread_name(move |i| format!("{}-{}", prefix, i))
        .build()
        .expect("ISP Rayon thread pool baslatilamadi")
}

pub fn get_isp_pool() -> &'static ThreadPool {
    match ACTIVE_PERF_PROFILE.load(Ordering::Relaxed) {
        0 => POOL_ECO.get_or_init(|| build_pool(3, "oryon-eco")),
        2 => POOL_MAX.get_or_init(|| build_pool(6, "oryon-max")),
        _ => POOL_BALANCED.get_or_init(|| build_pool(5, "oryon-bal")),
    }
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
