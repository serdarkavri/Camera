pub mod pipeline;

use android_logger::Config;
use jni::objects::{JByteBuffer, JClass, JFloatArray, JIntArray};
use jni::sys::{jboolean, jfloat, jint, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;
use log::{error, info, LevelFilter};
use pipeline::lut::Lut3D;
use pipeline::process_raw_frame_into;
use pipeline::types::{BayerPattern, IspConfig};
use std::slice;
use std::sync::OnceLock;
use std::time::Instant;

static DEFAULT_LUT: OnceLock<Lut3D> = OnceLock::new();

#[no_mangle]
pub extern "system" fn JNI_OnLoad(_vm: jni::JavaVM, _: *mut std::ffi::c_void) -> jint {
    android_logger::init_once(
        Config::default()
            .with_max_level(LevelFilter::Debug)
            .with_tag("RustISP_Core"),
    );
    let _ = DEFAULT_LUT.get_or_init(|| Lut3D::cinematic_natural(33));
    info!("Rust ISP Core v0.3.0 (Faz 3 - Zero-Copy Direct Output) yuklendi.");
    jni::sys::JNI_VERSION_1_6
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_NativeIspBridge_nativeGetEngineInfo<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let neon = std::arch::is_aarch64_feature_detected!("neon");
    let fp16 = std::arch::is_aarch64_feature_detected!("fp16");
    let info_str = format!(
        "Rust ISP Engine v0.3.0 | Arch: aarch64 | NEON: {} | FP16: {} | Camera2 RAW + DNG Ready",
        neon, fp16
    );
    match env.new_string(info_str) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_NativeIspBridge_nativeVerifyZeroCopyBuffer<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw_buffer: JByteBuffer<'local>,
    width: jint,
    height: jint,
    row_stride: jint,
) -> jlong {
    if width <= 0 || height <= 0 || row_stride < width * 2 {
        return -2;
    }
    let ptr = match env.get_direct_buffer_address(&raw_buffer) {
        Ok(p) => p,
        Err(_) => return -1,
    };
    let capacity = match env.get_direct_buffer_capacity(&raw_buffer) {
        Ok(c) => c,
        Err(_) => return -1,
    };
    let required_bytes = (row_stride as usize) * (height as usize);
    if capacity < required_bytes {
        return -2;
    }
    if (ptr as usize) % std::mem::align_of::<u16>() != 0 {
        return -3;
    }
    (width as jlong) * (height as jlong)
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_NativeIspBridge_nativeProcessRawToRgba<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw_buffer: JByteBuffer<'local>,
    out_rgba_buffer: JByteBuffer<'local>,
    width: jint,
    height: jint,
    row_stride_bytes: jint,
    cfa_code: jint,
    white_level: jint,
    black_levels: JIntArray<'local>,
    ccm_matrix: JFloatArray<'local>,
    wb_gains: JFloatArray<'local>,
    use_auto_wb: jboolean,
    denoise_strength: jfloat,
    exposure_ev: jfloat,
    enable_3d_lut: jboolean,
) -> jlong {
    let start = Instant::now();

    if width <= 0 || height <= 0 || row_stride_bytes < width * 2 {
        return -2;
    }

    let w = width as usize;
    let h = height as usize;
    let stride_u16 = (row_stride_bytes as usize) / 2;

    let cfa = match BayerPattern::from_android_cfa(cfa_code) {
        Some(c) => c,
        None => return -4,
    };

    let raw_ptr = match env.get_direct_buffer_address(&raw_buffer) {
        Ok(p) => p,
        Err(_) => return -1,
    };
    let raw_cap = match env.get_direct_buffer_capacity(&raw_buffer) {
        Ok(c) => c,
        Err(_) => return -1,
    };
    if (raw_ptr as usize) % std::mem::align_of::<u16>() != 0 {
        return -3;
    }
    let required_raw_bytes = (h - 1) * (row_stride_bytes as usize) + w * 2;
    if raw_cap < required_raw_bytes {
        return -2;
    }

    let out_ptr = match env.get_direct_buffer_address(&out_rgba_buffer) {
        Ok(p) => p,
        Err(_) => return -5,
    };
    let out_cap = match env.get_direct_buffer_capacity(&out_rgba_buffer) {
        Ok(c) => c,
        Err(_) => return -5,
    };
    let required_out_bytes = w * h * 4;
    if out_cap < required_out_bytes {
        return -6;
    }

    let mut bl_arr = [64i32; 4];
    if env.get_int_array_region(&black_levels, 0, &mut bl_arr).is_err() {
        return -7;
    }

    let mut ccm_arr = [1.0f32, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0];
    if !ccm_matrix.is_null() {
        let _ = env.get_float_array_region(&ccm_matrix, 0, &mut ccm_arr);
    }

    let mut wb_arr = [1.0f32, 1.0, 1.0];
    if !wb_gains.is_null() {
        let _ = env.get_float_array_region(&wb_gains, 0, &mut wb_arr);
    }

    let config = IspConfig {
        cfa,
        black_level: [
            bl_arr[0] as f32,
            bl_arr[1] as f32,
            bl_arr[2] as f32,
            bl_arr[3] as f32,
        ],
        white_level: (white_level.max(1)) as f32,
        wb_gains: wb_arr,
        use_auto_wb: use_auto_wb == JNI_TRUE,
        ccm: ccm_arr,
        lens_shading_strength: 0.28,
        denoise_strength: denoise_strength.clamp(0.0, 2.0),
        exposure_ev: exposure_ev.clamp(-4.0, 4.0),
    };

    let raw_u16_slice: &[u16] =
        unsafe { slice::from_raw_parts(raw_ptr as *const u16, raw_cap / 2) };
    let out_slice: &mut [u8] =
        unsafe { slice::from_raw_parts_mut(out_ptr, required_out_bytes) };

    let lut_ref = if enable_3d_lut == JNI_TRUE {
        Some(DEFAULT_LUT.get_or_init(|| Lut3D::cinematic_natural(33)))
    } else {
        None
    };

    match process_raw_frame_into(raw_u16_slice, out_slice, w, h, stride_u16, &config, lut_ref) {
        Ok(()) => {
            let elapsed_us = start.elapsed().as_micros() as jlong;
            info!(
                "Zero-Copy RAW ISP Tamamlandi: {}x{} | Sure: {} us ({:.2} ms)",
                w,
                h,
                elapsed_us,
                elapsed_us as f64 / 1000.0
            );
            elapsed_us
        }
        Err(e) => {
            error!("ISP Pipeline Hatasi: {:?}", e);
            -10
        }
    }
}

mod jni_faz7;
