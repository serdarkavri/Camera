package app.grapheneos.camera.isp

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Samsung Galaxy S25 Ultra (ISOCELL HP2 200MP) üzerinde Android 12+ ULTRA_HIGH_RESOLUTION_SENSOR
 * (`SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION` + `SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION`)
 * yeteneklerini sorgular ve donanım izin veriyorsa gerçek 50MP / 200MP JPEG kare yakalar.
 * Faz 28: Root + Aux Whitelist ile açılan gizli fiziksel sensörleri tarar ve SamsungVendorTagEngine uygular.
 */
object HighResCamera2Capture {
    private const val TAG = "HighResCam2Faz29"

    data class HighResSpec(
        val cameraId: String,
        val size: Size,
        val requiresMaxPixelMode: Boolean,
        val sensorOrientation: Int
    ) {
        val megapixels: Double get() = (size.width.toLong() * size.height.toLong()) / 1_000_000.0
    }

    fun findNativeHighResSpec(
        context: Context,
        targetPixels: Long,
        minRequiredPixels: Long
    ): HighResSpec? {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var bestSpec: HighResSpec? = null
            var bestDiff = Long.MAX_VALUE

            val candidateIds = LinkedHashSet<String>()
            for (id in cm.cameraIdList) {
                candidateIds.add(id)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        val c = cm.getCameraCharacteristics(id)
                        candidateIds.addAll(c.physicalCameraIds)
                    } catch (_: Exception) {}
                }
            }

            for (id in candidateIds) {
                val chars = try {
                    cm.getCameraCharacteristics(id)
                } catch (_: Exception) {
                    continue
                }
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

                val stdMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                stdMap?.getOutputSizes(ImageFormat.JPEG)?.forEach { s ->
                    val px = s.width.toLong() * s.height.toLong()
                    if (px >= minRequiredPixels) {
                        val diff = abs(px - targetPixels)
                        if (diff < bestDiff) {
                            bestDiff = diff
                            bestSpec = HighResSpec(id, s, false, sensorOrient)
                        }
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val maxMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                    maxMap?.getOutputSizes(ImageFormat.JPEG)?.forEach { s ->
                        val px = s.width.toLong() * s.height.toLong()
                        if (px >= minRequiredPixels) {
                            val diff = abs(px - targetPixels)
                            if (diff < bestDiff) {
                                bestDiff = diff
                                bestSpec = HighResSpec(id, s, true, sensorOrient)
                            }
                        }
                    }
                }
            }

            bestSpec?.let {
                Log.i(
                    TAG,
                    "Native HighRes bulundu: ID=${it.cameraId}, ${it.size.width}x${it.size.height} (${String.format("%.1f", it.megapixels)}MP), maxPixelMode=${it.requiresMaxPixelMode}"
                )
            }
            bestSpec
        } catch (e: Exception) {
            Log.w(TAG, "HighRes sensör taraması başarısız", e)
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun captureSingleJpegBlocking(
        context: Context,
        spec: HighResSpec,
        displaySurfaceRotation: Int,
        jpegQuality: Int,
        settings: CameraSettingsStore? = null
    ): Result<ByteArray> {
        val thread = HandlerThread("HighResCam2Thread").apply { start() }
        val handler = Handler(thread.looper)

        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val openLatch = CountDownLatch(1)
        val deviceRef = AtomicReference<CameraDevice?>()
        val sessionRef = AtomicReference<CameraCaptureSession?>()
        val readerRef = AtomicReference<ImageReader?>()
        val errorRef = AtomicReference<String?>()

        try {
            settings?.let { RootPrivilegedCameraBridge.acquireOryonPerformanceBoost(it) }
            cm.openCamera(
                spec.cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        deviceRef.set(camera)
                        openLatch.countDown()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        errorRef.set("Kamera bağlantısı kesildi")
                        openLatch.countDown()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        errorRef.set("Kamera açma hatası ($error)")
                        openLatch.countDown()
                    }
                },
                handler
            )

            if (!openLatch.await(4500, TimeUnit.MILLISECONDS)) {
                return Result.failure(IllegalStateException("Yüksek çözünürlük kamera zaman aşımı"))
            }
            val device = deviceRef.get()
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "Kamera açılamadı"))

            val jpegBytesRef = AtomicReference<ByteArray?>()
            val imageLatch = CountDownLatch(1)

            val reader = ImageReader.newInstance(spec.size.width, spec.size.height, ImageFormat.JPEG, 2)
            readerRef.set(reader)
            val targetSurface: Surface = reader.surface

            reader.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val buf = img.planes[0].buffer
                    val data = ByteArray(buf.remaining())
                    buf.get(data)
                    jpegBytesRef.set(data)
                } finally {
                    img.close()
                    imageLatch.countDown()
                }
            }, handler)

            val sessionLatch = CountDownLatch(1)
            val stateCb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    sessionRef.set(s)
                    sessionLatch.countDown()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    errorRef.set("Yüksek çözünürlük oturumu yapılandırılamadı")
                    sessionLatch.countDown()
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outConfig = OutputConfiguration(targetSurface)
                val sessConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(outConfig),
                    { runnable -> handler.post(runnable) },
                    stateCb
                )
                settings?.let { st ->
                    SamsungVendorTagEngine.buildSessionParameters(
                        context = context,
                        settings = st,
                        device = device,
                        cameraId = spec.cameraId,
                        isVideo = false,
                        isNight = false
                    )?.let { sessionParams ->
                        sessConfig.setSessionParameters(sessionParams)
                    }
                }
                device.createCaptureSession(sessConfig)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(listOf(targetSurface), stateCb, handler)
            }

            if (!sessionLatch.await(4000, TimeUnit.MILLISECONDS)) {
                return Result.failure(IllegalStateException("Oturum zaman aşımı"))
            }
            val session = sessionRef.get()
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "Oturum kurulamadı"))

            val deviceDeg = when (displaySurfaceRotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val jpegOrientation = (spec.sensorOrientation - deviceDeg + 360) % 360

            val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(targetSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                set(CaptureRequest.JPEG_QUALITY, jpegQuality.coerceIn(90, 99).toByte())
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && spec.requiresMaxPixelMode) {
                    set(
                        CaptureRequest.SENSOR_PIXEL_MODE,
                        CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
                    )
                }
                settings?.let { st ->
                    SamsungVendorTagEngine.applyToCamera2Builder(
                        context = context,
                        settings = st,
                        cameraId = spec.cameraId,
                        builder = this,
                        isVideo = false,
                        isNight = false
                    )
                }
            }

            session.capture(
                reqBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        s: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        Log.i(TAG, "HighRes JPEG çekimi tamamlandı.")
                    }
                },
                handler
            )

            if (!imageLatch.await(8000, TimeUnit.MILLISECONDS)) {
                return Result.failure(IllegalStateException("Yüksek çözünürlük kare beklenirken zaman aşımı"))
            }
            val jpeg = jpegBytesRef.get()
                ?: return Result.failure(IllegalStateException("JPEG verisi alınamadı"))
            return Result.success(jpeg)
        } catch (e: Exception) {
            Log.e(TAG, "HighRes capture hatası", e)
            return Result.failure(e)
        } finally {
            RootPrivilegedCameraBridge.releaseOryonPerformanceBoost()
            try { sessionRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { deviceRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { readerRef.getAndSet(null)?.close() } catch (_: Exception) {}
            thread.quitSafely()
        }
    }
}
