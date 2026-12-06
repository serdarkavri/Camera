use thiserror::Error;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BayerPattern {
    Rggb = 0,
    Grbg = 1,
    Gbrg = 2,
    Bggr = 3,
}

impl BayerPattern {
    pub fn from_android_cfa(code: i32) -> Option<Self> {
        match code {
            0 => Some(Self::Rggb),
            1 => Some(Self::Grbg),
            2 => Some(Self::Gbrg),
            3 => Some(Self::Bggr),
            _ => None,
        }
    }

    #[inline(always)]
    pub fn color_at(self, x: usize, y: usize) -> usize {
        let phase = ((y & 1) << 1) | (x & 1);
        match self {
            BayerPattern::Rggb => match phase {
                0 => 0,
                1 => 1,
                2 => 2,
                _ => 3,
            },
            BayerPattern::Grbg => match phase {
                0 => 1,
                1 => 0,
                2 => 3,
                _ => 2,
            },
            BayerPattern::Gbrg => match phase {
                0 => 2,
                1 => 3,
                2 => 0,
                _ => 1,
            },
            BayerPattern::Bggr => match phase {
                0 => 3,
                1 => 2,
                2 => 1,
                _ => 0,
            },
        }
    }
}

#[derive(Debug, Clone, Copy, Default)]
pub struct RgbPixel {
    pub r: f32,
    pub g: f32,
    pub b: f32,
}

#[derive(Debug, Clone)]
pub struct IspConfig {
    pub cfa: BayerPattern,
    pub black_level: [f32; 4],
    pub white_level: f32,
    pub wb_gains: [f32; 3],
    pub use_auto_wb: bool,
    pub ccm: [f32; 9],
    pub lens_shading_strength: f32,
    pub denoise_strength: f32,
    pub exposure_ev: f32,
}

impl Default for IspConfig {
    fn default() -> Self {
        Self {
            cfa: BayerPattern::Rggb,
            black_level: [64.0, 64.0, 64.0, 64.0],
            white_level: 1023.0,
            wb_gains: [1.0, 1.0, 1.0],
            use_auto_wb: true,
            ccm: [
                1.0, 0.0, 0.0,
                0.0, 1.0, 0.0,
                0.0, 0.0, 1.0,
            ],
            lens_shading_strength: 0.28,
            denoise_strength: 0.35,
            exposure_ev: 0.0,
        }
    }
}

#[derive(Error, Debug)]
pub enum IspError {
    #[error("Gecersiz goruntu boyutlari: {width}x{height}")]
    InvalidDimensions { width: usize, height: usize },
    #[error("Gecersiz satir adimi (stride): {stride}, genislik: {width}")]
    InvalidStride { stride: usize, width: usize },
    #[error("Tampon bellek boyutu yetersiz. Beklenen: {expected}, Mevcut: {actual}")]
    BufferTooSmall { expected: usize, actual: usize },
    #[error("Desteklenmeyen Bayer CFA dizilimi: {0}")]
    UnsupportedCfa(i32),
}
