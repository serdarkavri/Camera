package app.grapheneos.camera.isp

import android.util.Log
import java.nio.ByteBuffer

object RustComputationalBridge {
    private const val TAG = "RustCompBridge"

    const val MODE_NIGHT_HDR = 0
    const val MODE_DAY_HDR = 1
    const val MODE_TELEPHOTO_CLARITY = 2
    const val MODE_SELFIE_NIGHT = 3

    const val PERF_ECO_3 = 0
    const val PERF_BALANCED_5 = 1
    const val PERF_MAX_ORYON_6 = 2

    const val DR_NATURAL = 0
    const val DR_WIDE_HDR = 1
    const val DR_CINEMATIC = 2

    @Volatile
    var isNativeReady: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("isp_core")
            isNativeReady = true
        } catch (t: Throwable) {
            Log.e(TAG, "libisp_core.so yuklenemedi", t)
            isNativeReady = false
        }
    }

    external fun setPerformanceProfile(profile: Int)

    external fun analyzePreviewFrame(
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        outHistBuffer: ByteBuffer,
        outGridBuffer: ByteBuffer,
        gridW: Int,
        gridH: Int
    ): Long

    external fun nightCreateSession(width: Int, height: Int): Long
    external fun nightAddFrame(
        handle: Long,
        rgbaBuffer: ByteBuffer,
        gyroStability: Float,
        evOffset: Float
    ): Boolean

    external fun nightFinalizeAndFree(
        handle: Long,
        outRgbaBuffer: ByteBuffer,
        mode: Int
    ): Boolean

    external fun nightAbortSession(handle: Long)

    external fun portraitBokehInPlace(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        focusCx: Float,
        focusCy: Float,
        focusRx: Float,
        focusRy: Float,
        hasFace: Boolean,
        eyeDistPx: Float,
        blurStrength: Float
    ): Boolean

    external fun enhanceTelephotoInPlace(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        strength: Float
    ): Boolean

    external fun enhanceDynamicRangeInPlace(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        strength: Float,
        drProfile: Int,
        antiFlare: Boolean
    ): Boolean

    external fun enhanceProClarityInPlace(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        drProfile: Int,
        antiFlare: Boolean,
        awbSkinBalance: Boolean
    ): Boolean

    external fun analyzePreviewRgba(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        outHistBuffer: ByteBuffer,
        outGridBuffer: ByteBuffer,
        gridW: Int,
        gridH: Int
    ): Long
}
