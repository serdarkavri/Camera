use crate::pipeline::analyzer::{analyze_rgba_preview, analyze_yuv_preview};
use crate::pipeline::night::{NightSession, RawNightSession};
use crate::pipeline::raw_hdr_merge::RawHdrSession;
use crate::pipeline::super_res::SuperResSession;
use crate::pipeline::perf::set_performance_profile;
use crate::pipeline::portrait::{
    adaptive_multiscale_denoise_in_place, apply_edge_aware_portrait_bokeh,
    denoise_shadows_only_in_place, enhance_dynamic_range_pro, enhance_front_skin_natural_in_place,
    enhance_pro_clarity_in_place, enhance_telephoto_clarity,
    enhance_pro_master_in_place, enhance_true_detail_natural_skin_in_place,
};
use jni::objects::{JByteBuffer, JClass};
use jni::sys::{jboolean, jfloat, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_setPerformanceProfile(
    _env: JNIEnv,
    _class: JClass,
    profile: jint,
) {
    set_performance_profile(profile.clamp(0, 2) as u8);
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_analyzePreviewFrame(
    env: JNIEnv,
    _class: JClass,
    y_buf: JByteBuffer,
    u_buf: JByteBuffer,
    v_buf: JByteBuffer,
    width: jint,
    height: jint,
    y_row_stride: jint,
    uv_row_stride: jint,
    uv_pixel_stride: jint,
    out_hist_buf: JByteBuffer,
    out_grid_buf: JByteBuffer,
    grid_w: jint,
    grid_h: jint,
) -> jlong {
    if width < 16 || height < 16 || y_row_stride < width {
        return 12800;
    }
    let y_ptr = match env.get_direct_buffer_address(&y_buf) {
        Ok(p) => p,
        Err(_) => return 12800,
    };
    let y_cap = match env.get_direct_buffer_capacity(&y_buf) {
        Ok(c) => c,
        Err(_) => return 12800,
    };
    let u_ptr = match env.get_direct_buffer_address(&u_buf) {
        Ok(p) => p,
        Err(_) => return 12800,
    };
    let u_cap = match env.get_direct_buffer_capacity(&u_buf) {
        Ok(c) => c,
        Err(_) => return 12800,
    };
    let v_ptr = match env.get_direct_buffer_address(&v_buf) {
        Ok(p) => p,
        Err(_) => return 12800,
    };
    let v_cap = match env.get_direct_buffer_capacity(&v_buf) {
        Ok(c) => c,
        Err(_) => return 12800,
    };
    let hist_ptr = match env.get_direct_buffer_address(&out_hist_buf) {
        Ok(p) => p,
        Err(_) => return 12800,
    };
    let hist_cap = match env.get_direct_buffer_capacity(&out_hist_buf) {
        Ok(c) => c,
        Err(_) => return 12800,
    };
    let grid_ptr = match env.get_direct_buffer_address(&out_grid_buf) {
        Ok(p) => p,
        Err(_) => return 12800,
    };
    let grid_cap = match env.get_direct_buffer_capacity(&out_grid_buf) {
        Ok(c) => c,
        Err(_) => return 12800,
    };

    let y_slice = unsafe { std::slice::from_raw_parts(y_ptr, y_cap) };
    let u_slice = unsafe { std::slice::from_raw_parts(u_ptr, u_cap) };
    let v_slice = unsafe { std::slice::from_raw_parts(v_ptr, v_cap) };
    let hist_slice = unsafe { std::slice::from_raw_parts_mut(hist_ptr, hist_cap) };
    let grid_slice = unsafe { std::slice::from_raw_parts_mut(grid_ptr, grid_cap) };

    analyze_yuv_preview(
        y_slice,
        u_slice,
        v_slice,
        width as usize,
        height as usize,
        y_row_stride as usize,
        uv_row_stride.max(1) as usize,
        uv_pixel_stride.max(1) as usize,
        hist_slice,
        grid_slice,
        grid_w.max(4) as usize,
        grid_h.max(4) as usize,
    )
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_nightCreateSession(
    _env: JNIEnv,
    _class: JClass,
    width: jint,
    height: jint,
) -> jlong {
    if width < 32 || height < 32 {
        return 0;
    }
    let session = Box::new(NightSession::new(width as usize, height as usize));
    Box::into_raw(session) as jlong
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_nightAddFrame(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    rgba_buf: JByteBuffer,
    gyro_stability: jfloat,
    ev_offset: jfloat,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };

    let session = unsafe { &mut *(handle as *mut NightSession) };
    let slice = unsafe { std::slice::from_raw_parts(ptr, cap) };
    if session.add_rgba_frame(slice, gyro_stability, ev_offset) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_nightFinalizeAndFree(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    out_rgba_buf: JByteBuffer,
    mode: jint,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let session = unsafe { Box::from_raw(handle as *mut NightSession) };
    let ptr = match env.get_direct_buffer_address(&out_rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&out_rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };

    let out_slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if session.finalize_to_rgba(out_slice, mode) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_nightAbortSession(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            let _ = Box::from_raw(handle as *mut NightSession);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_portraitBokehInPlace(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
    focus_cx: jfloat,
    focus_cy: jfloat,
    focus_rx: jfloat,
    focus_ry: jfloat,
    has_face: jboolean,
    eye_dist_px: jfloat,
    blur_strength: jfloat,
) -> jboolean {
    if width < 32 || height < 32 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };

    let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if apply_edge_aware_portrait_bokeh(
        slice,
        width as usize,
        height as usize,
        focus_cx,
        focus_cy,
        focus_rx,
        focus_ry,
        has_face != 0,
        eye_dist_px,
        blur_strength,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_enhanceTelephotoInPlace(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
    strength: jfloat,
) -> jboolean {
    if width < 16 || height < 16 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };

    let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if enhance_telephoto_clarity(slice, width as usize, height as usize, strength) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_enhanceDynamicRangeInPlace(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
    strength: jfloat,
    dr_profile: jint,
    anti_flare: jboolean,
) -> jboolean {
    if width < 16 || height < 16 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };

    let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if enhance_dynamic_range_pro(
        slice,
        width as usize,
        height as usize,
        strength,
        dr_profile,
        anti_flare != 0,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_enhanceProClarityInPlace(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
    dr_profile: jint,
    anti_flare: jboolean,
    awb_skin_balance: jboolean,
) -> jboolean {
    if width < 32 || height < 32 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };

    let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if enhance_pro_clarity_in_place(
        slice,
        width as usize,
        height as usize,
        dr_profile,
        anti_flare != 0,
        awb_skin_balance != 0,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_analyzePreviewRgba(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
    out_hist_buf: JByteBuffer,
    out_grid_buf: JByteBuffer,
    grid_w: jint,
    grid_h: jint,
) -> jlong {
    if width < 16 || height < 16 {
        return 12800;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return 12800,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return 12800,
    };
    let hist_ptr = match env.get_direct_buffer_address(&out_hist_buf) {
        Ok(p) => p,
        Err(_) => return 12800,
    };
    let hist_cap = match env.get_direct_buffer_capacity(&out_hist_buf) {
        Ok(c) => c,
        Err(_) => return 12800,
    };
    let grid_ptr = match env.get_direct_buffer_address(&out_grid_buf) {
        Ok(p) => p,
        Err(_) => return 12800,
    };
    let grid_cap = match env.get_direct_buffer_capacity(&out_grid_buf) {
        Ok(c) => c,
        Err(_) => return 12800,
    };

    let slice = unsafe { std::slice::from_raw_parts(ptr, cap) };
    let hist_slice = unsafe { std::slice::from_raw_parts_mut(hist_ptr, hist_cap) };
    let grid_slice = unsafe { std::slice::from_raw_parts_mut(grid_ptr, grid_cap) };

    analyze_rgba_preview(
        slice,
        width as usize,
        height as usize,
        hist_slice,
        grid_slice,
        grid_w.max(4) as usize,
        grid_h.max(4) as usize,
    )
}

// ==================== FAZ 11: GOOGLE HDR+ BAYER RAW u16 MERGE ====================
#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_rawHdrCreateSession(
    _env: JNIEnv,
    _class: JClass,
    width: jint,
    height: jint,
) -> jlong {
    if width < 32 || height < 32 {
        return 0;
    }
    let session = Box::new(RawHdrSession::new(width as usize, height as usize));
    Box::into_raw(session) as jlong
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_rawHdrAddFrame(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    raw_u16_le_buf: JByteBuffer,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&raw_u16_le_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&raw_u16_le_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let session = unsafe { &mut *(handle as *mut RawHdrSession) };
    let slice = unsafe { std::slice::from_raw_parts(ptr, cap) };
    if session.add_raw_u16_le_frame(slice) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_rawHdrMergeAndFree(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    out_raw_u16_le_buf: JByteBuffer,
    noise_threshold: jfloat,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let session = unsafe { Box::from_raw(handle as *mut RawHdrSession) };
    let ptr = match env.get_direct_buffer_address(&out_raw_u16_le_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&out_raw_u16_le_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let out_slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if session.merge_to_u16_le(out_slice, noise_threshold) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_rawHdrAbortSession(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            let _ = Box::from_raw(handle as *mut RawHdrSession);
        }
    }
}

// ==================== FAZ 11: MULTI-FRAME SUPER-RESOLUTION (50MP MFSR) ====================
#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_superResCreateSession(
    _env: JNIEnv,
    _class: JClass,
    width: jint,
    height: jint,
) -> jlong {
    if width < 32 || height < 32 {
        return 0;
    }
    let session = Box::new(SuperResSession::new(width as usize, height as usize));
    Box::into_raw(session) as jlong
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_superResAddFrame(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    rgba_buf: JByteBuffer,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let session = unsafe { &mut *(handle as *mut SuperResSession) };
    let slice = unsafe { std::slice::from_raw_parts(ptr, cap) };
    if session.add_rgba_frame(slice) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_superResFinalize2xAndFree(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    out_rgba_2x_buf: JByteBuffer,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let session = unsafe { Box::from_raw(handle as *mut SuperResSession) };
    let ptr = match env.get_direct_buffer_address(&out_rgba_2x_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&out_rgba_2x_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let out_slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if session.finalize_2x_to_rgba(out_slice) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_superResAbortSession(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            let _ = Box::from_raw(handle as *mut SuperResSession);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_superResFinalize2xToNv21AndFree(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    out_nv21_2x_buf: JByteBuffer,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let session = unsafe { Box::from_raw(handle as *mut SuperResSession) };
    let ptr = match env.get_direct_buffer_address(&out_nv21_2x_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&out_nv21_2x_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let out_slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    let ok = session.finalize_2x_to_nv21(out_slice);
    drop(session);
    if ok {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

// ==================== FAZ 17: FRONT CAMERA NATURAL SKIN & MICRO-TEXTURE ====================
#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_enhanceFrontSkinNaturalInPlace(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
) -> jboolean {
    if width < 32 || height < 32 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if enhance_front_skin_natural_in_place(slice, width as usize, height as usize) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

// ==================== FAZ 19: SHADOW-ONLY ZERO-COLOR-SHIFT DENOISE ====================
#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_denoiseShadowsOnlyInPlace(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
    strength: jfloat,
) -> jboolean {
    if width < 32 || height < 32 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if denoise_shadows_only_in_place(slice, width as usize, height as usize, strength) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

// ==================== FAZ 22: BLIND MULTI-SCALE WAVELET DENOISER ====================
#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_adaptiveMultiscaleDenoiseInPlace(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
    is_front: jboolean,
) -> jboolean {
    if width < 64 || height < 64 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if adaptive_multiscale_denoise_in_place(slice, width as usize, height as usize, is_front != 0) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

// ==================== FAZ 23: ZERO-COPY YUV_420_888 BURST MFNR ====================
#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_nightAddYuv420Frame(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    y_buf: JByteBuffer,
    u_buf: JByteBuffer,
    v_buf: JByteBuffer,
    y_row_stride: jint,
    uv_row_stride: jint,
    uv_pixel_stride: jint,
    gyro_stability: jfloat,
    ev_offset: jfloat,
) -> jboolean {
    if handle == 0 || y_row_stride <= 0 || uv_row_stride <= 0 || uv_pixel_stride <= 0 {
        return JNI_FALSE;
    }
    let y_ptr = match env.get_direct_buffer_address(&y_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let y_cap = match env.get_direct_buffer_capacity(&y_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let u_ptr = match env.get_direct_buffer_address(&u_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let u_cap = match env.get_direct_buffer_capacity(&u_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let v_ptr = match env.get_direct_buffer_address(&v_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let v_cap = match env.get_direct_buffer_capacity(&v_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };

    let session = unsafe { &mut *(handle as *mut NightSession) };
    let y_slice = unsafe { std::slice::from_raw_parts(y_ptr, y_cap) };
    let u_slice = unsafe { std::slice::from_raw_parts(u_ptr, u_cap) };
    let v_slice = unsafe { std::slice::from_raw_parts(v_ptr, v_cap) };

    if session.add_yuv420_frame(
        y_slice,
        u_slice,
        v_slice,
        y_row_stride as usize,
        uv_row_stride as usize,
        uv_pixel_stride as usize,
        gyro_stability,
        ev_offset,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

// ==================== FAZ 26: TRUE MICRO-DETAIL & NATURAL SKIN ENGINE ====================
#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_enhanceTrueDetailNaturalSkinInPlace(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
    is_front: jboolean,
) -> jboolean {
    if width < 64 || height < 64 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if enhance_true_detail_natural_skin_in_place(slice, width as usize, height as usize, is_front != 0) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}


// ==================== FAZ 34: BACKGROUND PRO MASTER + GEMINI AI ISP DIRECTOR ====================
#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_enhanceProMasterInPlace(
    env: JNIEnv,
    _class: JClass,
    rgba_buf: JByteBuffer,
    width: jint,
    height: jint,
    is_front: jboolean,
    wb_r: jfloat,
    wb_g: jfloat,
    wb_b: jfloat,
    deconv_strength: jfloat,
    micro_clarity: jfloat,
    shadow_lift: jfloat,
    highlight_rolloff: jfloat,
    highlight_desat: jfloat,
    chroma_clean: jfloat,
) -> jboolean {
    if width < 64 || height < 64 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };
    if enhance_pro_master_in_place(
        slice,
        width as usize,
        height as usize,
        is_front != 0,
        wb_r,
        wb_g,
        wb_b,
        deconv_strength,
        micro_clarity,
        shadow_lift,
        highlight_rolloff,
        highlight_desat,
        chroma_clean,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}


// ==================== FAZ 41: 10/12-BIT BAYER RAW_SENSOR NIGHT SIGHT HDR+ ====================
#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_rawNightCreateSession(
    _env: JNIEnv,
    _class: JClass,
    width: jint,
    height: jint,
) -> jlong {
    if width < 64 || height < 64 {
        return 0;
    }
    let session = Box::new(RawNightSession::new(width as usize, height as usize));
    Box::into_raw(session) as jlong
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_rawNightAddFrame(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    raw_u16_le_buf: JByteBuffer,
    row_stride_bytes: jint,
    ev_offset: jfloat,
) -> jboolean {
    if handle == 0 || row_stride_bytes <= 0 {
        return JNI_FALSE;
    }
    let ptr = match env.get_direct_buffer_address(&raw_u16_le_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&raw_u16_le_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let session = unsafe { &mut *(handle as *mut RawNightSession) };
    let slice = unsafe { std::slice::from_raw_parts(ptr, cap) };
    if session.add_raw16_frame(slice, row_stride_bytes as usize, ev_offset) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_rawNightFinalizeToRgbaAndFree(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    out_rgba_buf: JByteBuffer,
    cfa_pattern: jint,
    bl0: jfloat,
    bl1: jfloat,
    bl2: jfloat,
    bl3: jfloat,
    white_level: jfloat,
    wb_r: jfloat,
    wb_g: jfloat,
    wb_b: jfloat,
    c00: jfloat,
    c01: jfloat,
    c02: jfloat,
    c10: jfloat,
    c11: jfloat,
    c12: jfloat,
    c20: jfloat,
    c21: jfloat,
    c22: jfloat,
    lsc_buf: JByteBuffer,
    lsc_cols: jint,
    lsc_rows: jint,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let session = unsafe { Box::from_raw(handle as *mut RawNightSession) };
    let ptr = match env.get_direct_buffer_address(&out_rgba_buf) {
        Ok(p) => p,
        Err(_) => return JNI_FALSE,
    };
    let cap = match env.get_direct_buffer_capacity(&out_rgba_buf) {
        Ok(c) => c,
        Err(_) => return JNI_FALSE,
    };
    let out_slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };

    let mut lsc_vec: Vec<f32> = Vec::new();
    let cols_u = lsc_cols.max(0) as usize;
    let rows_u = lsc_rows.max(0) as usize;
    if cols_u >= 2 && rows_u >= 2 {
        if let (Ok(lptr), Ok(lcap)) = (
            env.get_direct_buffer_address(&lsc_buf),
            env.get_direct_buffer_capacity(&lsc_buf),
        ) {
            let need_floats = cols_u * rows_u * 4;
            if lcap >= need_floats * 4 {
                let raw_bytes = unsafe { std::slice::from_raw_parts(lptr, need_floats * 4) };
                lsc_vec.reserve_exact(need_floats);
                for chunk in raw_bytes.chunks_exact(4) {
                    let g = f32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
                    lsc_vec.push(if g.is_finite() { g.clamp(1.0, 4.5) } else { 1.0 });
                }
            }
        }
    }
    let lsc_opt = if !lsc_vec.is_empty() {
        Some((lsc_vec.as_slice(), cols_u, rows_u))
    } else {
        None
    };

    if session.finalize_to_rgba(
        out_slice,
        cfa_pattern,
        [bl0, bl1, bl2, bl3],
        white_level,
        [wb_r, wb_g, wb_b],
        [c00, c01, c02, c10, c11, c12, c20, c21, c22],
        lsc_opt,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_app_grapheneos_camera_isp_RustComputationalBridge_rawNightAbortSession(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            let _ = Box::from_raw(handle as *mut RawNightSession);
        }
    }
}
