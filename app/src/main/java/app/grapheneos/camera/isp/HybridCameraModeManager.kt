package app.grapheneos.camera.isp

import android.content.Context
import android.util.Log
import android.view.Surface

enum class CameraEngineMode {
    /** GrapheneOS varsayılan donanım hızlandırmalı CameraX hattı (Auto / Night / Telefoto) */
    GRAPHENE_CAMERAX_AUTO,
    /** Özel sıfırdan Rust ile yazılmış doğrusal ISP motoru (Pro / Natural RAW) */
    RUST_ISP_NATURAL_RAW
}

/**
 * GrapheneOS/Camera'nın mevcut Activity/ViewModel katmanı ile yeni Camera2 RAW ISP
 * motoru arasındaki yaşam döngüsü ve mod geçiş yöneticisi.
 */
class HybridCameraModeManager(private val context: Context) {

    companion object {
        private const val TAG = "HybridCameraModeMgr"
    }

    private val diagnostics = CameraHardwareDiagnostics(context)
    private var activeController: Camera2RawCaptureController? = null

    var currentMode: CameraEngineMode = CameraEngineMode.GRAPHENE_CAMERAX_AUTO
        private set

    fun isNaturalRawIspSupported(): Boolean {
        return NativeIspBridge.isAvailable() && diagnostics.getPrimaryBackRawProfile() != null
    }

    /**
     * GrapheneOS CameraX oturumu kapatıldıktan sonra Natural RAW ISP motorunu başlatır.
     */
    suspend fun switchToNaturalRawMode(previewSurface: Surface): Result<RawSensorProfile> {
        if (!NativeIspBridge.isAvailable()) {
            return Result.failure(IllegalStateException("Native Rust ISP kutuphanesi yuklu degil."))
        }

        val profile = diagnostics.getPrimaryBackRawProfile()
            ?: return Result.failure(IllegalStateException("Cihazda RAW_SENSOR destekli arka kamera bulunamadi."))

        return try {
            activeController?.stopSession()
            val controller = Camera2RawCaptureController(context, profile)
            controller.startSession(previewSurface)
            activeController = controller
            currentMode = CameraEngineMode.RUST_ISP_NATURAL_RAW
            Log.i(TAG, "Hibrit Mod Gecisi: RUST_ISP_NATURAL_RAW aktif edildi.")
            Result.success(profile)
        } catch (e: Exception) {
            Log.e(TAG, "Natural RAW moduna gecis basarisiz", e)
            currentMode = CameraEngineMode.GRAPHENE_CAMERAX_AUTO
            Result.failure(e)
        }
    }

    /**
     * Camera2 RAW oturumunu serbest bırakır, böylece GrapheneOS CameraX tekrar kameraya bağlanabilir.
     */
    fun switchBackToCameraXMode() {
        activeController?.stopSession()
        activeController = null
        currentMode = CameraEngineMode.GRAPHENE_CAMERAX_AUTO
        Log.i(TAG, "Hibrit Mod Gecisi: GRAPHENE_CAMERAX_AUTO moduna donuldu.")
    }

    fun getController(): Camera2RawCaptureController? = activeController

    fun release() {
        switchBackToCameraXMode()
    }
}
