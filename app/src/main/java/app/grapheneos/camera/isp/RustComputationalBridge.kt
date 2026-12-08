package app.grapheneos.camera.isp

import android.util.Log
import java.nio.ByteBuffer

object RustComputationalBridge {
    private const val TAG = "RustCompBridge"

    const val MODE_NIGHT_HDR = 0
    const val MODE_DAY_HDR = 1
    const val MODE_TELEPHOTO_CLARITY = 2
    const val MODE_SELFIE_NIGHT = 3
    const val MODE_FRONT_DAY_MFNR = 4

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

    // Google HDR+ 16-bit Bayer RAW Multi-Frame Tile Alignment & Robust Merging
    external fun rawHdrCreateSession(width: Int, height: Int): Long
    external fun rawHdrAddFrame(handle: Long, rawU16LeBuffer: ByteBuffer): Boolean
    external fun rawHdrMergeAndFree(handle: Long, outRawU16LeBuffer: ByteBuffer, noiseThreshold: Float): Boolean
    external fun rawHdrAbortSession(handle: Long)

    // 4-Frame Sub-Pixel Super-Resolution (12MP -> 48MP/50MP)
    external fun superResCreateSession(width: Int, height: Int): Long
    external fun superResAddFrame(handle: Long, rgbaBuffer: ByteBuffer): Boolean
    external fun superResFinalize2xAndFree(handle: Long, outRgba2xBuffer: ByteBuffer): Boolean
    external fun superResAbortSession(handle: Long)
    external fun superResFinalize2xToNv21AndFree(handle: Long, outNv212xBuffer: ByteBuffer): Boolean

    // Faz 17: Front Camera Natural Skin & Oversharpen-Halo Taming (Zero Plastic Blur)
    external fun enhanceFrontSkinNaturalInPlace(rgbaBuffer: ByteBuffer, width: Int, height: Int): Boolean

    // Faz 19: Zero-Color-Shift Shadow-Only Bilateral Luma & Chroma Denoiser (Face/Skin 100% Untouched)
    external fun denoiseShadowsOnlyInPlace(rgbaBuffer: ByteBuffer, width: Int, height: Int, strength: Float): Boolean

    // Faz 22: Blind Noise-Adaptive Multi-Scale À-Trous Wavelet Denoiser (returns false if already clean -> 0 re-encode!)
    external fun adaptiveMultiscaleDenoiseInPlace(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        isFront: Boolean
    ): Boolean

    // Faz 23: Zero-Copy Camera2 YUV_420_888 High-Speed 6/8-Frame Burst MFNR
    external fun nightAddYuv420Frame(
        handle: Long,
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        gyroStability: Float,
        evOffset: Float
    ): Boolean

    // Faz 26: Pro Micro-Detail, Veiling-Haze Black Depth & True Natural Skin Tone Engine
    external fun enhanceTrueDetailNaturalSkinInPlace(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        isFront: Boolean
    ): Boolean

    // Faz 34: Background Pro Master & Gemini AI ISP Director (2-Scale PSF Deconvolution + Color Balance)
    external fun enhanceProMasterInPlace(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        isFront: Boolean,
        wbR: Float,
        wbG: Float,
        wbB: Float,
        deconvStrength: Float,
        microClarity: Float,
        shadowLift: Float,
        highlightRolloff: Float,
        highlightDesat: Float,
        chromaClean: Float
    ): Boolean

    // Faz 41: 10/12-Bit Bayer RAW_SENSOR Night Sight HDR+ (Physical ID 5 -> Zero HAL YUV NR!)
    external fun rawNightCreateSession(width: Int, height: Int): Long
    external fun rawNightAddFrame(
        handle: Long,
        rawU16LeBuffer: ByteBuffer,
        rowStrideBytes: Int,
        evOffset: Float
    ): Boolean
    external fun rawNightFinalizeToRgbaAndFree(
        handle: Long,
        outRgbaBuffer: ByteBuffer,
        cfaPattern: Int,
        bl0: Float,
        bl1: Float,
        bl2: Float,
        bl3: Float,
        whiteLevel: Float,
        wbR: Float,
        wbG: Float,
        wbB: Float,
        c00: Float,
        c01: Float,
        c02: Float,
        c10: Float,
        c11: Float,
        c12: Float,
        c20: Float,
        c21: Float,
        c22: Float,
        lscBuffer: ByteBuffer,
        lscCols: Int,
        lscRows: Int
    ): Boolean
    external fun rawNightAbortSession(handle: Long)
}
