package app.grapheneos.camera.isp

import android.content.Context
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View

/**
 * 360° serbest dönüşlü kamera yönelim denetleyicisi:
 * - Activity'yi yeniden başlatmadan (video kaydını kesmeden / FPS düşürmeden)
 *   0°, 90°, 180° (ters dikey) ve 270° fiziksel açıyı 30° histerezis ile algılar.
 * - ImageCapture ve VideoCapture targetRotation değerlerini anlık günceller.
 * - Arayüz ikonlarını en kısa yay (shortest-arc) üzerinden GPU ile pürüzsüz döndürür.
 */
class SensorRotationController(
    context: Context,
    private val onRotationChanged: (surfaceRotation: Int, uiIconDegrees: Float) -> Unit
) {
    @Volatile
    var currentSurfaceRotation: Int = Surface.ROTATION_0
        private set

    @Volatile
    var currentUiDegrees: Float = 0f
        private set

    private val listener = object : OrientationEventListener(context.applicationContext) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return

            val nextSurfaceRot = when {
                orientation >= 330 || orientation <= 30 -> Surface.ROTATION_0
                orientation in 60..120 -> Surface.ROTATION_270
                orientation in 150..210 -> Surface.ROTATION_180
                orientation in 240..300 -> Surface.ROTATION_90
                else -> currentSurfaceRotation
            }

            if (nextSurfaceRot != currentSurfaceRotation) {
                currentSurfaceRotation = nextSurfaceRot
                currentUiDegrees = when (nextSurfaceRot) {
                    Surface.ROTATION_90 -> 90f
                    Surface.ROTATION_180 -> 180f
                    Surface.ROTATION_270 -> -90f
                    else -> 0f
                }
                onRotationChanged(currentSurfaceRotation, currentUiDegrees)
            }
        }
    }

    fun start() {
        if (listener.canDetectOrientation()) {
            listener.enable()
        }
    }

    fun stop() {
        listener.disable()
    }

    companion object {
        fun animateViewShortestArc(view: View, targetDegrees: Float, durationMs: Long = 220L) {
            val current = view.rotation
            var delta = (targetDegrees - current) % 360f
            if (delta > 180f) delta -= 360f
            if (delta < -180f) delta += 360f
            if (kotlin.math.abs(delta) < 0.5f) return
            view.animate()
                .rotation(current + delta)
                .setDuration(durationMs)
                .start()
        }
    }
}
