use crate::pipeline::night::NightSession;
use crate::pipeline::portrait::{apply_edge_aware_portrait_bokeh, enhance_telephoto_clarity};
use jni::objects::{JByteBuffer, JClass};
use jni::sys::{jboolean, jfloat, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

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
