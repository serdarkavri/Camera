package app.grapheneos.camera.isp

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import androidxc.exifinterface.media.ExifInterface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Hibrit Kamera Mimarisinin "Pro / Natural Mode (Rust ISP)" Motoru.
 * Camera2 API üzerinden:
 * - Canlı önizleme Surface'ine sıfır gecikmeli akış sağlar,
 * - Deklanşöre basıldığında tam çözünürlüklü 10/12-bit RAW_SENSOR karesi yakalar,
 * - Kareyi kopyalama yapmadan (zero-copy) Rust ISP motoruna gönderir ve kaydeder.
 */
class Camera2RawCaptureController(
    private val context: Context,
    private val sensorProfile: RawSensorProfile
) {
    companion object {
        private const val TAG = "Camera2RawController"
        private const val MAX_RAW_IMAGES = 2
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mediaSaver = NaturalRawMediaSaver(context)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private val ispExecutor = Executors.newSingleThreadExecutor()

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var rawImageReader: ImageReader? = null
    private var rgbaBufferPool: DirectBufferPool? = null

    private var pendingCaptureDeferred: CompletableDeferred<Pair<Image, TotalCaptureResult>>? = null
    private var latestRawImage: Image? = null
    private var latestCaptureResult: TotalCaptureResult? = null
    private val captureSyncLock = Any()

    // Kullanıcı ayarları (UI tarafından anlık güncellenebilir)
    @Volatile var denoiseStrength: Float = 0.35f
    @Volatile var exposureEv: Float = 0.0f
    @Volatile var enable3dLut: Boolean = true
    @Volatile var alsoSaveDng: Boolean = false
    @Volatile var stripExifMetadata: Boolean = true

    @SuppressLint("MissingPermission")
    suspend fun startSession(previewSurface: Surface) {
        stopSession()

        val rawSize = sensorProfile.bestRawSize()
            ?: throw IllegalStateException("Bu sensorde RAW_SENSOR desteklenmiyor: ${sensorProfile.cameraId}")

        val thread = HandlerThread("Camera2RawIspThread").apply { start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler

        // Çıkış RGBA DirectByteBuffer havuzunu bir kez ayır (Zero-allocation per shot)
        rgbaBufferPool = DirectBufferPool(
            capacityBytes = rawSize.width * rawSize.height * 4,
            poolSize = 2
        )

        val reader = ImageReader.newInstance(
            rawSize.width,
            rawSize.height,
            ImageFormat.RAW_SENSOR,
            MAX_RAW_IMAGES
        )
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            synchronized(captureSyncLock) {
                latestRawImage?.close()
                latestRawImage = img
                tryCompletePendingCapture()
            }
        }, handler)
        rawImageReader = reader

        val device = openCameraDevice(sensorProfile.cameraId, handler)
        cameraDevice = device

        val session = createCaptureSession(device, listOf(previewSurface, reader.surface))
        captureSession = session

        // Canlı önizleme isteğini başlat (Otomatik pozlama & odak aktif, yapay keskinleştirme kapalı)
        val previewRequest = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        }.build()

        session.setRepeatingRequest(previewRequest, null, handler)
        Log.i(TAG, "Camera2 Natural RAW Oturumu baslatildi: ID=${sensorProfile.cameraId}, RAW=${rawSize}")
    }

    /**
     * Tek kare RAW yakalar, Rust ISP motorunda işler ve diske kaydeder.
     */
    suspend fun captureNaturalRawPhoto(deviceRotationDegrees: Int = 0): Result<SavedRawCaptureResult> =
        withContext(Dispatchers.Default) {
            val device = cameraDevice
                ?: return@withContext Result.failure(IllegalStateException("Kamera acik degil."))
            val session = captureSession
                ?: return@withContext Result.failure(IllegalStateException("CaptureSession aktif degil."))
            val reader = rawImageReader
                ?: return@withContext Result.failure(IllegalStateException("RAW ImageReader hazir degil."))
            val handler = cameraHandler
                ?: return@withContext Result.failure(IllegalStateException("Kamera thread hazir degil."))
            val pool = rgbaBufferPool
                ?: return@withContext Result.failure(IllegalStateException("BufferPool hazir degil."))

            val deferred = CompletableDeferred<Pair<Image, TotalCaptureResult>>()
            synchronized(captureSyncLock) {
                latestRawImage?.close()
                latestRawImage = null
                latestCaptureResult = null
                pendingCaptureDeferred = deferred
            }

            try {
                val stillRequest = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    // Ham sensör verisi için donanım keskinleştirme/gürültü müdahalesini devre dışı bırak
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                    set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }.build()

                session.capture(
                    stillRequest,
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            synchronized(captureSyncLock) {
                                latestCaptureResult = result
                                tryCompletePendingCapture()
                            }
                        }
                    },
                    handler
                )

                val (rawImage, captureResult) = deferred.await()
                val outRgbaBuffer = pool.acquire()

                try {
                    val plane = rawImage.planes[0]
                    val rawDirectBuffer = plane.buffer
                    val rowStrideBytes = plane.rowStride
                    val width = rawImage.width
                    val height = rawImage.height

                    // CaptureResult içinden anlık sensör beyaz dengesi kazanımlarını (RggbChannelVector) oku
                    val wbGains = extractWbGainsFromResult(captureResult)
                    val params = IspProcessingParams(
                        cfaCode = sensorProfile.cfaCode,
                        whiteLevel = sensorProfile.whiteLevel,
                        blackLevelPattern = sensorProfile.blackLevelPattern,
                        colorCorrectionTransform = sensorProfile.colorCorrectionTransform,
                        wbGains = wbGains,
                        useAutoWb = wbGains.contentEquals(floatArrayOf(1.0f, 1.0f, 1.0f)),
                        denoiseStrength = denoiseStrength,
                        exposureEv = exposureEv,
                        enable3dLut = enable3dLut
                    )

                    val elapsedUs = NativeIspBridge.processRawToRgba(
                        rawBuffer = rawDirectBuffer,
                        outRgbaBuffer = outRgbaBuffer,
                        width = width,
                        height = height,
                        rowStrideBytes = rowStrideBytes,
                        params = params
                    ).getOrThrow()

                    val chars = cameraManager.getCameraCharacteristics(sensorProfile.cameraId)
                    val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    val totalRotation = (sensorOrientation + deviceRotationDegrees) % 360

                    val bitmap = NativeIspBridge.createBitmapFromRgbaBuffer(outRgbaBuffer, width, height)
                    val jpegUri = mediaSaver.saveProcessedJpeg(
                        bitmap = bitmap,
                        sensorOrientationDegrees = totalRotation,
                        stripExifMetadata = stripExifMetadata
                    )
                    bitmap.recycle()

                    val dngUri = if (alsoSaveDng) {
                        val exifOrientation = degreesToExifOrientation(totalRotation)
                        mediaSaver.saveRawDng(rawImage, chars, captureResult, exifOrientation)
                    } else {
                        null
                    }

                    Result.success(
                        SavedRawCaptureResult(
                            jpegUri = jpegUri,
                            dngUri = dngUri,
                            ispProcessingTimeMs = elapsedUs / 1000.0
                        )
                    )
                } finally {
                    pool.release(outRgbaBuffer)
                    rawImage.close()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Natural RAW cekim hatasi", e)
                Result.failure(e)
            }
        }

    private fun tryCompletePendingCapture() {
        val def = pendingCaptureDeferred ?: return
        val img = latestRawImage
        val res = latestCaptureResult
        if (img != null && res != null && !def.isCompleted) {
            latestRawImage = null
            latestCaptureResult = null
            pendingCaptureDeferred = null
            def.complete(Pair(img, res))
        }
    }

    private fun extractWbGainsFromResult(result: TotalCaptureResult): FloatArray {
        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: return floatArrayOf(1.0f, 1.0f, 1.0f)
        val gAvg = (gains.greenEven + gains.greenOdd) * 0.5f
        return if (gAvg > 0.01f) {
            floatArrayOf(gains.red / gAvg, 1.0f, gains.blue / gAvg)
        } else {
            floatArrayOf(1.0f, 1.0f, 1.0f)
        }
    }

    private fun degreesToExifOrientation(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCameraDevice(cameraId: String, handler: Handler): CameraDevice =
        suspendCancellableCoroutine { cont ->
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Kamera baglantisi kesildi."))
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Kamera acilis hatasi: $error"))
                }
            }, handler)
        }

    private suspend fun createCaptureSession(
        device: CameraDevice,
        surfaces: List<Surface>
    ): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (cont.isActive) cont.resume(session) else session.close()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException("CaptureSession yapilandirilamadi."))
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val outputConfigs = surfaces.map { OutputConfiguration(it) }
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputConfigs,
                ispExecutor,
                callback
            )
            device.createCaptureSession(sessionConfig)
        } else {
            @Suppress("DEPRECATION")
            device.createCaptureSession(surfaces, callback, cameraHandler)
        }
    }

    fun stopSession() {
        try {
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            rawImageReader?.close()
            rawImageReader = null
            synchronized(captureSyncLock) {
                latestRawImage?.close()
                latestRawImage = null
                latestCaptureResult = null
            }
            cameraThread?.quitSafely()
            cameraThread = null
            cameraHandler = null
        } catch (e: Exception) {
            Log.w(TAG, "Oturum kapatma uyarisi: ${e.message}")
        }
    }

    /**
     * 3 ardışık RAW_SENSOR karesini 16-bit piksel düzeyinde ortalayarak
     * sensör gürültüsünü düşürür ve detay keskinliğini artırır.
     */
    private fun averageRawPlanes(planes: List<ByteArray>): ByteArray {
        if (planes.size == 1) return planes[0]
        val base = planes[0]
        val totalPixels = base.size / 2

        // 4:3 sensör geometrisini tam bölenle tespit et (12MP / 50MP / 200MP u16 Bayer uyumlu)
        val estH = kotlin.math.sqrt(totalPixels.toDouble() * 3.0 / 4.0).toInt()
        val estW = if (estH > 0) totalPixels / estH else 0
        val exactGrid = (estW >= 32 && estH >= 32 && estW * estH == totalPixels && (estW and 1) == 0 && (estH and 1) == 0)

        if (exactGrid && RustComputationalBridge.isNativeReady) {
            var handle = 0L
            try {
                handle = RustComputationalBridge.rawHdrCreateSession(estW, estH)
                if (handle != 0L) {
                    val directBuf = java.nio.ByteBuffer.allocateDirect(base.size)
                    for (p in planes) {
                        if (p.size != base.size) continue
                        directBuf.rewind()
                        directBuf.put(p)
                        directBuf.rewind()
                        RustComputationalBridge.rawHdrAddFrame(handle, directBuf)
                    }
                    directBuf.rewind()
                    val ok = RustComputationalBridge.rawHdrMergeAndFree(handle, directBuf, 42.0f)
                    handle = 0L
                    if (ok) {
                        val merged = ByteArray(base.size)
                        directBuf.rewind()
                        directBuf.get(merged)
                        return merged
                    }
                }
            } catch (_: Throwable) {
                if (handle != 0L) {
                    RustComputationalBridge.rawHdrAbortSession(handle)
                }
            }
        }

        // Güvenli yedek: piksel düzeyinde deghosting ortalaması
        val out = ByteArray(base.size)
        var i = 0
        while (i + 1 < base.size) {
            val baseVal = ((base[i + 1].toInt() and 0xFF) shl 8) or (base[i].toInt() and 0xFF)
            var sum = baseVal * 2
            var w = 2
            for (k in 1 until planes.size) {
                val p = planes[k]
                val v = ((p[i + 1].toInt() and 0xFF) shl 8) or (p[i].toInt() and 0xFF)
                if (kotlin.math.abs(v - baseVal) < 64) {
                    sum += v
                    w += 1
                }
            }
            val avg = (sum / w) and 0xFFFF
            out[i] = (avg and 0xFF).toByte()
            out[i + 1] = ((avg ushr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

}
