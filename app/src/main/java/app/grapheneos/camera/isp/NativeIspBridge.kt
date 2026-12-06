package app.grapheneos.camera.isp

import android.graphics.Bitmap
import android.util.Log
import java.nio.ByteBuffer

data class IspProcessingParams(
    val cfaCode: Int,
    val whiteLevel: Int,
    val blackLevelPattern: IntArray,
    val colorCorrectionTransform: FloatArray? = null,
    val wbGains: FloatArray = floatArrayOf(1.0f, 1.0f, 1.0f),
    val useAutoWb: Boolean = true,
    val denoiseStrength: Float = 0.35f,
    val exposureEv: Float = 0.0f,
    val enable3dLut: Boolean = true
)

object NativeIspBridge {
    private const val TAG = "NativeIspBridge"
    private var isLibraryLoaded = false

    init {
        try {
            System.loadLibrary("isp_core")
            isLibraryLoaded = true
            Log.i(TAG, "libisp_core.so basariyla yuklendi: ${getEngineInfo()}")
        } catch (e: UnsatisfiedLinkError) {
            isLibraryLoaded = false
            Log.e(TAG, "libisp_core.so yuklenemedi!", e)
        }
    }

    fun isAvailable(): Boolean = isLibraryLoaded

    fun getEngineInfo(): String {
        return if (isLibraryLoaded) {
            nativeGetEngineInfo()
        } else {
            "Rust ISP Engine Unavailable"
        }
    }

    fun processRawToRgba(
        rawBuffer: ByteBuffer,
        outRgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        params: IspProcessingParams
    ): Result<Long> {
        if (!isLibraryLoaded) {
            return Result.failure(IllegalStateException("Native ISP kutuphanesi yuklu degil."))
        }
        if (!rawBuffer.isDirect || !outRgbaBuffer.isDirect) {
            return Result.failure(IllegalArgumentException("Giris ve cikis tamponlari DirectByteBuffer olmalidir."))
        }

        val elapsedUs = nativeProcessRawToRgba(
            rawBuffer = rawBuffer,
            outRgbaBuffer = outRgbaBuffer,
            width = width,
            height = height,
            rowStrideBytes = rowStrideBytes,
            cfaCode = params.cfaCode,
            whiteLevel = params.whiteLevel,
            blackLevels = params.blackLevelPattern,
            ccmMatrix = params.colorCorrectionTransform,
            wbGains = params.wbGains,
            useAutoWb = params.useAutoWb,
            denoiseStrength = params.denoiseStrength,
            exposureEv = params.exposureEv,
            enable3dLut = params.enable3dLut
        )

        return if (elapsedUs >= 0) {
            Result.success(elapsedUs)
        } else {
            Result.failure(RuntimeException("Rust ISP isleme hatasi. Kod: $elapsedUs"))
        }
    }

    fun createBitmapFromRgbaBuffer(
        rgbaBuffer: ByteBuffer,
        width: Int,
        height: Int
    ): Bitmap {
        rgbaBuffer.rewind()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(rgbaBuffer)
        return bitmap
    }

    @JvmStatic
    private external fun nativeGetEngineInfo(): String

    @JvmStatic
    private external fun nativeVerifyZeroCopyBuffer(
        rawBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int
    ): Long

    @JvmStatic
    private external fun nativeProcessRawToRgba(
        rawBuffer: ByteBuffer,
        outRgbaBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        cfaCode: Int,
        whiteLevel: Int,
        blackLevels: IntArray,
        ccmMatrix: FloatArray?,
        wbGains: FloatArray,
        useAutoWb: Boolean,
        denoiseStrength: Float,
        exposureEv: Float,
        enable3dLut: Boolean
    ): Long
}
