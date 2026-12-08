package app.grapheneos.camera.isp

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.graphics.Rect
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.media.ExifInterface
import java.io.File
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * FAZ 26: Tam Çözünürlüklü `TEMPLATE_STILL_CAPTURE` Demosaicing + `NR_HIGH_QUALITY` + Aktif PDAF Kilidi
 * Üzerinden 12MP Sıkıştırmasız 4–8 Kare YUV_420_888 Burst MFNR Motoru.
 * - Isınma ve aktif PDAF kilidi hafif 640x480 önizleme akışında tamamlanır (0 gecikme),
 * - Ardından tam-hassasiyetli `TEMPLATE_STILL_CAPTURE` + `NR_HIGH_QUALITY` + `EDGE_MODE_FAST` ile
 *   4–8 sıkıştırmasız 12MP YUV karesi yakalanır (preview demosaicing yumuşaması ve NR_MINIMAL greni SIFIR!).
 * - Selfie Işığı aktifken otomatik `-0.20 EV` pozlama koruması ile yüz patlamasını önler.
 */
object BurstMfnrCamera2Capture {
    private const val TAG = "BurstMfnrCam2Faz40"

    @SuppressLint("MissingPermission")
    fun captureYuvBurstAndMergeBlocking(
        context: Context,
        isFront: Boolean,
        frameCount: Int,
        rustMode: Int,
        zoomRatio: Float,
        displaySurfaceRotation: Int,
        frontMirror: Boolean,
        jpegQuality: Int,
        isSelfieLightActive: Boolean = false,
        isLowLight: Boolean = false,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.48f,
        hasUserTapFocus: Boolean = false,
        settings: CameraSettingsStore? = null,
        onProgress: (done: Int, total: Int) -> Unit,
        onProcessingStart: () -> Unit,
        onTelemetry: ((String) -> Unit)? = null
    ): Result<ByteArray> {
        if (!RustComputationalBridge.isNativeReady) {
            return Result.failure(IllegalStateException("Rust ISP hazır değil"))
        }

        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val targetFacing = if (isFront) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }

        var cameraId: String? = null
        var sensorOrientation = if (isFront) 270 else 90
        var burstSize: Size? = null
        var bestFaceMode = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        var supportsFaceScene = false
        var supportsAf = false
        var bestFpsRange: Range<Int>? = null
        var supportsOis = false
        var minZoom = 1.0f
        var maxZoom = 1.0f
        var aeCompRange: Range<Int>? = null
        var aeCompStep = 0.1f
        var expTimeRange: Range<Long>? = null
        var isoRange: Range<Int>? = null
        var supportsManualAe = false
        var activeArrayRect: Rect? = null
        var maxAfRegions = 0
        var maxAeRegions = 0
        var focalLengthMm = 0f
        var nightNrMode = CaptureRequest.NOISE_REDUCTION_MODE_FAST
        var nightEdgeMode = CaptureRequest.EDGE_MODE_FAST
        val isNightMode = (rustMode == RustComputationalBridge.MODE_NIGHT_HDR ||
            rustMode == RustComputationalBridge.MODE_SELFIE_NIGHT)

        for (id in cm.cameraIdList) {
            val chars = try {
                cm.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }
            if (chars.get(CameraCharacteristics.LENS_FACING) != targetFacing) continue
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: continue

            var chosen: Size? = null
            var bestScore = Double.MAX_VALUE
            for (s in yuvSizes) {
                if (s.width > 4080 || s.height > 4080) continue
                val px = s.width.toLong() * s.height.toLong()
                if (px < 4_000_000L) continue
                val ratio = s.width.toDouble() / s.height.toDouble()
                val ratioPen = abs(ratio - (4.0 / 3.0)) * 25_000_000.0
                val score = abs(px - 12_200_000L).toDouble() + ratioPen
                if (score < bestScore) {
                    bestScore = score
                    chosen = s
                }
            }
            if (chosen == null) continue

            cameraId = id
            burstSize = chosen
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: sensorOrientation

            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            supportsAf = (minFocusDist > 0f && afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true)

            val fdModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
            bestFaceMode = when {
                fdModes?.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL) == true ->
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
                fdModes?.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true ->
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
                else -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
            }
            val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
            supportsFaceScene = (sceneModes?.contains(CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY) == true)

            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            if (fpsRanges != null) {
                bestFpsRange = if (isNightMode) {
                    // FAZ 31 Night Sight: 1/6s - 1/8s (125ms-166ms) uzun pozlama için en düşük alt FPS (5..30 / 7..30)
                    fpsRanges.filter { it.upper >= 24 && it.lower <= 10 }.minByOrNull { it.lower }
                        ?: fpsRanges.filter { it.upper >= 24 }.minByOrNull { it.lower }
                } else if (isFront) {
                    fpsRanges.firstOrNull { it.lower in 20..24 && it.upper == 30 }
                        ?: fpsRanges.firstOrNull { it.lower == 30 && it.upper == 30 }
                        ?: fpsRanges.filter { it.upper >= 30 && it.lower >= 15 }.minByOrNull { it.lower }
                        ?: fpsRanges.firstOrNull { it.upper >= 30 }
                } else {
                    fpsRanges.filter { it.upper == 30 && it.lower in 10..20 }.minByOrNull { it.lower }
                        ?: fpsRanges.filter { it.upper == 30 }.minByOrNull { it.lower }
                }
            }

            val aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
            expTimeRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            supportsManualAe = (aeModes?.contains(CaptureRequest.CONTROL_AE_MODE_OFF) == true &&
                expTimeRange != null && isoRange != null)

            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            supportsOis = (!isFront && oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true)

            aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            aeCompStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()?.coerceAtLeast(0.05f) ?: 0.1f

            activeArrayRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            focalLengthMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f

            // FAZ 40: `NR_FAST` + `EDGE_OFF` dengesi (NR_MINIMAL'in 9083/9085'teki ham gürültü patlamasını
            // ve NR_HIGH_QUALITY'nin suluboyasını aynı anda önler!)
            val availNr = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            nightNrMode = when {
                availNr?.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) == true ->
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST
                availNr?.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) == true ->
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                else -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
            }
            val availEdge = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            nightEdgeMode = when {
                availEdge?.contains(CaptureRequest.EDGE_MODE_OFF) == true ->
                    CaptureRequest.EDGE_MODE_OFF
                else -> CaptureRequest.EDGE_MODE_FAST
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val zRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (zRange != null) {
                    minZoom = zRange.lower
                    maxZoom = zRange.upper
                }
            }
            break
        }

        val camId = cameraId ?: return Result.failure(IllegalStateException("YUV Burst kamerası bulunamadı"))
        val size = burstSize ?: return Result.failure(IllegalStateException("12MP YUV boyutu bulunamadı"))

        val thread = HandlerThread("BurstStillCam2Thread").apply { start() }
        val handler = Handler(thread.looper)

        val deviceRef = AtomicReference<CameraDevice?>()
        val sessionRef = AtomicReference<CameraCaptureSession?>()
        val prevReaderRef = AtomicReference<ImageReader?>()
        val burstReaderRef = AtomicReference<ImageReader?>()
        val errorRef = AtomicReference<String?>()
        val openErrCodeRef = AtomicInteger(0)
        val rustHandleRef = AtomicLong(0L)

        try {
            settings?.let { RootPrivilegedCameraBridge.acquireOryonPerformanceBoost(it) }

            // FAZ 32: CameraX unbindAll() asenkron kapanış yarışını önlemek için 3 denemeli güvenli openCamera
            var openedDevice: CameraDevice? = null
            for (attempt in 0 until 3) {
                if (attempt > 0) {
                    try { Thread.sleep(240L * attempt) } catch (_: InterruptedException) {}
                }
                errorRef.set(null)
                openErrCodeRef.set(0)
                val openLatch = CountDownLatch(1)
                cm.openCamera(
                    camId,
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
                            openErrCodeRef.set(error)
                            errorRef.set("Kamera açma hatası ($error)")
                            openLatch.countDown()
                        }
                    },
                    handler
                )

                if (!openLatch.await(3500, TimeUnit.MILLISECONDS)) {
                    errorRef.set("Burst kamera zaman aşımı")
                    break
                }
                openedDevice = deviceRef.get()
                if (openedDevice != null) break
                val errCode = openErrCodeRef.get()
                if (errCode != CameraDevice.StateCallback.ERROR_CAMERA_IN_USE &&
                    errCode != CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE
                ) {
                    break
                }
                Log.w(TAG, "openCamera meşgul ($errCode), yeniden deneniyor (${attempt + 1}/3)")
            }

            val device = openedDevice
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "Kamera açılamadı"))

            val initialHandle = RustComputationalBridge.nightCreateSession(size.width, size.height)
            if (initialHandle == 0L) {
                return Result.failure(IllegalStateException("Rust MFNR oturumu açılamadı"))
            }
            rustHandleRef.set(initialHandle)

            val pReader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r ->
                    try { r.acquireLatestImage()?.close() } catch (_: Exception) {}
                }, handler)
            }
            prevReaderRef.set(pReader)
            val previewSurface: Surface = pReader.surface

            val totalTarget = frameCount.coerceIn(4, 12)
            val framesReceived = AtomicInteger(0)
            val burstFailCount = AtomicInteger(0)
            val shortCountRef = AtomicInteger(if (totalTarget >= 6) 2 else 1)
            val tsEvMap = ConcurrentHashMap<Long, Float>()
            val burstDoneLatchRef = AtomicReference(CountDownLatch(1))
            val activeTargetRef = AtomicInteger(totalTarget)
            val manualBracketActive = AtomicBoolean(false)

            val bReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 14)
            burstReaderRef.set(bReader)
            val burstSurface: Surface = bReader.surface

            bReader.setOnImageAvailableListener({ reader ->
                val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                try {
                    val handle = rustHandleRef.get()
                    val planes = img.planes
                    if (handle != 0L && planes.size >= 3) {
                        val yBuf = planes[0].buffer
                        val uBuf = planes[1].buffer
                        val vBuf = planes[2].buffer
                        yBuf.rewind()
                        uBuf.rewind()
                        vBuf.rewind()
                        val frameIdx = framesReceived.get()
                        val curTarget = activeTargetRef.get()
                        val frameEvTag = tsEvMap[img.timestamp] ?: if (
                            manualBracketActive.get() && isNightMode && curTarget >= 6 && frameIdx >= curTarget - shortCountRef.get()
                        ) {
                            -2.5f
                        } else {
                            0.0f
                        }
                        val ok = RustComputationalBridge.nightAddYuv420Frame(
                            handle,
                            yBuf,
                            uBuf,
                            vBuf,
                            planes[0].rowStride,
                            planes[1].rowStride,
                            planes[1].pixelStride,
                            1.0f,
                            frameEvTag
                        )
                        if (ok) {
                            val done = framesReceived.incrementAndGet()
                            onProgress(done, curTarget)
                            if (done + burstFailCount.get() >= curTarget) {
                                burstDoneLatchRef.get()?.countDown()
                            }
                        } else {
                            if (framesReceived.get() + burstFailCount.incrementAndGet() >= curTarget) {
                                burstDoneLatchRef.get()?.countDown()
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "12MP Still YUV kare okuma hatası", e)
                    if (framesReceived.get() + burstFailCount.incrementAndGet() >= activeTargetRef.get()) {
                        burstDoneLatchRef.get()?.countDown()
                    }
                } finally {
                    img.close()
                }
            }, handler)

            val surfaces = listOf(previewSurface, burstSurface)

            fun openBurstSession(withSessionParams: Boolean): CameraCaptureSession? {
                sessionRef.set(null)
                errorRef.set(null)
                val latch = CountDownLatch(1)
                val cb = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        sessionRef.set(s)
                        latch.countDown()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        errorRef.set("Burst oturumu yapılandırılamadı")
                        latch.countDown()
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val configs = surfaces.map { OutputConfiguration(it) }
                    val sessConfig = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        configs,
                        { runnable -> handler.post(runnable) },
                        cb
                    )
                    if (withSessionParams) {
                        settings?.let { st ->
                            SamsungVendorTagEngine.buildSessionParameters(
                                context = context,
                                settings = st,
                                device = device,
                                cameraId = camId,
                                isVideo = false,
                                isNight = (rustMode == RustComputationalBridge.MODE_NIGHT_HDR ||
                                    rustMode == RustComputationalBridge.MODE_SELFIE_NIGHT ||
                                    isLowLight)
                            )?.let { sessionParams ->
                                sessConfig.setSessionParameters(sessionParams)
                            }
                        }
                    }
                    device.createCaptureSession(sessConfig)
                } else {
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(surfaces, cb, handler)
                }
                if (!latch.await(4000, TimeUnit.MILLISECONDS)) {
                    errorRef.set("Burst oturumu zaman aşımı")
                    return null
                }
                return sessionRef.get()
            }

            // FAZ 32: Önce Faz 29 sessionParameters (MCTF 3DNR) ile dene; HAL reddederse temiz oturumla anında yeniden kur!
            val session = openBurstSession(withSessionParams = true)
                ?: run {
                    Log.w(TAG, "sessionParameters ile oturum reddedildi, standart oturuma geçiliyor")
                    openBurstSession(withSessionParams = false)
                }
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "Oturum kurulamadı"))

            val zLo = minOf(minZoom, maxZoom)
            val zHi = maxOf(minZoom, maxZoom)
            val clampedZoom = zoomRatio.coerceIn(zLo, zHi)

            // FAZ 36: Gece ısınmasında 0.0 EV ile gerçek sahne ışığını bozmadan ölç (monitör/pencere patlamaz!)
            val desiredEvBoost = when {
                isSelfieLightActive && isFront -> -0.20f
                isNightMode -> 0.0f
                isLowLight -> 0.20f
                else -> 0.0f
            }
            val targetEvIndex = aeCompRange?.let { rng ->
                val rLo = minOf(rng.lower, rng.upper)
                val rHi = maxOf(rng.lower, rng.upper)
                (desiredEvBoost / aeCompStep).roundToInt().coerceIn(rLo, rHi)
            }

            val afRegionArray: Array<MeteringRectangle>? = activeArrayRect?.takeIf { maxAfRegions > 0 }?.let { ar ->
                // Ekran (portre) dokunma koordinatını sensör dizisine eşle; dokunulmadıysa merkeze (%32 kutu) odaklan!
                val sxNorm = if (hasUserTapFocus) {
                    when (sensorOrientation) {
                        90 -> focusNormY
                        270 -> 1.0f - focusNormY
                        180 -> 1.0f - focusNormX
                        else -> focusNormX
                    }
                } else {
                    0.5f
                }
                val syNorm = if (hasUserTapFocus) {
                    when (sensorOrientation) {
                        90 -> 1.0f - focusNormX
                        270 -> focusNormX
                        180 -> 1.0f - focusNormY
                        else -> focusNormY
                    }
                } else {
                    0.5f
                }
                val boxFrac = if (hasUserTapFocus) 0.18f else 0.28f
                val halfW = (ar.width() * boxFrac * 0.5f).roundToInt().coerceAtLeast(32)
                val halfH = (ar.height() * boxFrac * 0.5f).roundToInt().coerceAtLeast(32)
                val cx = (ar.left + ar.width() * sxNorm.coerceIn(0.15f, 0.85f)).roundToInt()
                val cy = (ar.top + ar.height() * syNorm.coerceIn(0.15f, 0.85f)).roundToInt()
                val l = (cx - halfW).coerceIn(ar.left, ar.right - 2)
                val t = (cy - halfH).coerceIn(ar.top, ar.bottom - 2)
                val r = (cx + halfW).coerceIn(l + 1, ar.right)
                val b = (cy + halfH).coerceIn(t + 1, ar.bottom)
                arrayOf(MeteringRectangle(l, t, r - l, b - t, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            }

            fun applyCommon3A(req: CaptureRequest.Builder) {
                if (bestFaceMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                    req.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, bestFaceMode)
                }
                afRegionArray?.let { req.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
                if (!isFront && supportsFaceScene && bestFaceMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                    req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                    req.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY)
                } else {
                    req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                }
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                req.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                req.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                targetEvIndex?.let { req.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, it) }
                bestFpsRange?.let { req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                if (supportsOis) {
                    req.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }
                if (!isFront && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    req.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
                }
            }

            // 1) Hızlı 3A + Aktif PDAF Kilidi (`CONTROL_AF_TRIGGER_START`)
            val warmupReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                applyCommon3A(this)
            }.build()

            val convergeLatch = CountDownLatch(1)
            val warmupFrames = AtomicInteger(0)
            val afTriggered = AtomicBoolean(false)
            val lastExpNsRef = AtomicLong(0L)
            val lastIsoRef = AtomicInteger(0)
            val lastFocusDistRef = AtomicReference<Float?>(null)

            session.setRepeatingRequest(
                warmupReq,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        s: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        val n = warmupFrames.incrementAndGet()
                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0L) lastExpNsRef.set(it) }
                        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) lastIsoRef.set(it) }
                        result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDistRef.set(it) }
                        val af = result.get(CaptureResult.CONTROL_AF_STATE)
                        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                        val awb = result.get(CaptureResult.CONTROL_AWB_STATE)

                        if (supportsAf && n == 3 && afTriggered.compareAndSet(false, true)) {
                            try {
                                val afTriggerReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(previewSurface)
                                    applyCommon3A(this)
                                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                                }.build()
                                s.capture(afTriggerReq, null, handler)
                            } catch (_: Exception) {}
                        }

                        // FAZ 37: AF tetiği sonrası gerçek donanım FOCUSED_LOCKED beklenir (erken/yanlış odak kilidi biter!)
                        val afLocked = !supportsAf || (
                            af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                            (n >= 12 && af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED) ||
                            (n >= 16 && af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
                        )
                        val aeReady = (ae == null ||
                            ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                            ae == CaptureResult.CONTROL_AE_STATE_LOCKED)
                        val awbReady = (awb == null ||
                            awb == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
                            awb == CaptureResult.CONTROL_AWB_STATE_LOCKED)

                        val minWarmup = if (isSelfieLightActive) 9 else 7
                        if (n >= minWarmup && afLocked && aeReady && awbReady) {
                            convergeLatch.countDown()
                        } else if (n >= 26) {
                            convergeLatch.countDown()
                        }
                    }
                },
                handler
            )

            convergeLatch.await(1000, TimeUnit.MILLISECONDS)

            // 2) TAM-HASSASİYETLİ `TEMPLATE_STILL_CAPTURE` + `NR_HIGH_QUALITY` + `EDGE_MODE_FAST` Burst!
            //    Preview demosaicing bulanıklığı YOK; NR_MINIMAL ham kumu YOK; tam 12MP keskinlik!
            val burstReq = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(burstSurface)
                applyCommon3A(this)
                set(CaptureRequest.CONTROL_AE_LOCK, true)
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                // FAZ 37: Samsung HAL suluboya NR'sini engelle -> MINIMAL/OFF + EDGE_OFF
                set(CaptureRequest.NOISE_REDUCTION_MODE, if (isNightMode) nightNrMode else CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                set(CaptureRequest.EDGE_MODE, if (isNightMode) nightEdgeMode else CaptureRequest.EDGE_MODE_FAST)
                set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
                }
                settings?.let { st ->
                    SamsungVendorTagEngine.applyToCamera2Builder(
                        context = context,
                        settings = st,
                        cameraId = camId,
                        builder = this,
                        isVideo = false,
                        isNight = (rustMode == RustComputationalBridge.MODE_NIGHT_HDR ||
                            rustMode == RustComputationalBridge.MODE_SELFIE_NIGHT)
                    )
                }
            }.build()

            // FAZ 32 KRİTİK: Önizleme repeating akışını burst öncesi durdur (AE/AF döngüsü uzun pozlamayla çakışmasın!)
            try { session.stopRepeating() } catch (_: Exception) {}

            val eRange = expTimeRange
            val iRange = isoRange
            val useNightLongExposure = (isNightMode &&
                !(isSelfieLightActive && isFront) &&
                supportsManualAe &&
                eRange != null &&
                iRange != null)

            val actualExpNsRef = AtomicLong(0L)
            val actualIsoRef = AtomicInteger(0)
            val burstCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    timestamp: Long,
                    frameNumber: Long
                ) {
                    tsEvMap[timestamp] = if (request.tag == "SHORT") -2.5f else 0.0f
                }

                override fun onCaptureCompleted(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (request.tag != "SHORT") {
                        if (actualExpNsRef.get() == 0L) {
                            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0L) actualExpNsRef.compareAndSet(0L, it) }
                        }
                        if (actualIsoRef.get() == 0) {
                            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) actualIsoRef.compareAndSet(0, it) }
                        }
                    }
                }

                override fun onCaptureFailed(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: android.hardware.camera2.CaptureFailure
                ) {
                    val f = burstFailCount.incrementAndGet()
                    Log.w(TAG, "Burst kare hatası #$f: reason=${failure.reason}")
                    if (framesReceived.get() + f >= activeTargetRef.get()) {
                        burstDoneLatchRef.get()?.countDown()
                    }
                }

                override fun onCaptureBufferLost(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    target: Surface,
                    frameNumber: Long
                ) {
                    if (target == burstSurface) {
                        val f = burstFailCount.incrementAndGet()
                        Log.w(TAG, "Burst arabellek kaybı #$f (frame=$frameNumber)")
                        if (framesReceived.get() + f >= activeTargetRef.get()) {
                            burstDoneLatchRef.get()?.countDown()
                        }
                    }
                }
            }

            val nrTag = when (nightNrMode) {
                CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL -> "MIN"
                CaptureRequest.NOISE_REDUCTION_MODE_OFF -> "OFF"
                else -> "FAST"
            }
            val edgeTag = if (nightEdgeMode == CaptureRequest.EDGE_MODE_OFF) "OFF" else "FAST"

            if (useNightLongExposure && eRange != null && iRange != null) {
                manualBracketActive.set(true)

                fun safeClampLong(v: Long, a: Long, b: Long): Long {
                    val lo = minOf(a, b)
                    val hi = maxOf(a, b)
                    return v.coerceIn(lo, hi)
                }

                fun safeClampInt(v: Int, a: Int, b: Int): Int {
                    val lo = minOf(a, b)
                    val hi = maxOf(a, b)
                    return v.coerceIn(lo, hi)
                }

                val eLo = minOf(eRange.lower, eRange.upper)
                val eHi = maxOf(eRange.lower, eRange.upper)
                val iLo = minOf(iRange.lower, iRange.upper)
                val iHi = maxOf(iRange.lower, iRange.upper)

                val rawBaseExp = lastExpNsRef.get().takeIf { it > 0L } ?: 33_000_000L
                val rawBaseIso = lastIsoRef.get().takeIf { it > 0 } ?: 800
                val baseExp = safeClampLong(rawBaseExp, eLo, eHi)
                val baseIso = safeClampInt(rawBaseIso, iLo, iHi)

                // FAZ 40: Sıfır Sarsıntı Bulanıklığı (9083/9084 fix) + Temiz -2.0 EV Parlama Koruması:
                // - Normal/loş odada enstantane KESİNLİKLE <= 33ms (1/30s); zifiri karanlıkta max 50ms (1/20s)!
                val evProxy = (baseExp / 1_000_000.0) * (baseIso / 100.0)
                val isPitchDark = (baseIso >= 1600 && evProxy >= 420.0) || (isLowLight && baseIso >= 1800)
                val isDimIndoor = !isPitchDark && (baseIso >= 400 || isLowLight || evProxy >= 90.0)

                val targetLongExp = when {
                    isPitchDark -> safeClampLong((baseExp * 1.5).toLong(), 33_333_333L, 50_000_000L)
                    isDimIndoor -> safeClampLong((baseExp * 1.2).toLong(), 20_000_000L, 33_333_333L)
                    else -> safeClampLong(baseExp, 8_000_000L, 25_000_000L)
                }.let { safeClampLong(it, eLo, eHi) }

                val isoCap = when {
                    isPitchDark -> safeClampInt(if (isFront) 2000 else 2400, iLo, iHi)
                    isDimIndoor -> safeClampInt(if (isFront) 1200 else 1600, iLo, iHi)
                    else -> safeClampInt(if (isFront) 800 else 1000, iLo, iHi)
                }
                val targetLongIso = safeClampInt(baseIso, iLo, isoCap)

                // 2 Temiz -2.0 EV Kısa Parlama Koruması (0.25x süre, aynı ISO -> gürültüsüz doğru kalibrasyon!)
                val desiredShortExp = safeClampLong((targetLongExp * 0.25).toLong(), 2_000_000L, 12_000_000L)
                val targetShortExp = safeClampLong(desiredShortExp, eLo, eHi)
                val targetShortIso = targetLongIso

                // FAZ 37: NR_MINIMAL/OFF + EDGE_OFF + Gerçek PDAF Kilidi (CONTROL_AF_MODE_OFF / LENS_FOCUS_DISTANCE KALDIRILDI!)
                fun buildNightBracketReq(expNs: Long, isoVal: Int, reqTag: String): CaptureRequest {
                    return device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(burstSurface)
                        setTag(reqTag)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                        set(CaptureRequest.SENSOR_SENSITIVITY, isoVal)
                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                        // Isınmada kilitlenen donanım PDAF VCM konumunu kaydırmadan koru (yaklaşık diyoptri kayması SIFIR!)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                        afRegionArray?.let { set(CaptureRequest.CONTROL_AF_REGIONS, it) }
                        if (supportsOis) {
                            set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                        }
                        if (!isFront && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
                        }
                        set(CaptureRequest.NOISE_REDUCTION_MODE, nightNrMode)
                        set(CaptureRequest.EDGE_MODE, nightEdgeMode)
                        set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                        set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                        set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                        set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
                        }
                    }.build()
                }

                val longReq = buildNightBracketReq(targetLongExp, targetLongIso, "LONG")
                val shortReq = buildNightBracketReq(targetShortExp, targetShortIso, "SHORT")
                val shortCount = if (totalTarget >= 6) 2 else 1
                shortCountRef.set(shortCount)
                val longCount = (totalTarget - shortCount).coerceAtLeast(2)
                Log.i(TAG, "Night Sight Bracket: ${longCount}x (${targetLongExp / 1_000_000L}ms ISO $targetLongIso, NR:$nrTag EDGE:$edgeTag, base=${baseExp / 1_000_000L}ms ISO $baseIso) + ${shortCount}x (${targetShortExp / 1_000_000L}ms ISO $targetShortIso)")
                val manualList = List(longCount) { longReq } + List(shortCount) { shortReq }

                try {
                    session.captureBurst(manualList, burstCallback, handler)
                    burstDoneLatchRef.get().await(9500, TimeUnit.MILLISECONDS)
                } catch (manualErr: Exception) {
                    Log.w(TAG, "Manuel Night Sight burst reddedildi, Auto-AE +2EV yedeğe geçiliyor", manualErr)
                }

                // Manuel uzun pozlama HAL tarafından reddedildiyse (< 2 kare) aynı oturumda anında Auto-AE +2.0 EV burst!
                if (framesReceived.get() < 2) {
                    Log.w(TAG, "Manuel burst ${framesReceived.get()} kare döndürdü, Auto-AE +2.0 EV burst başlatılıyor")
                    manualBracketActive.set(false)
                    burstFailCount.set(0)
                    val remaining = 6
                    activeTargetRef.set(framesReceived.get() + remaining)
                    burstDoneLatchRef.set(CountDownLatch(1))
                    session.captureBurst(List(remaining) { burstReq }, burstCallback, handler)
                    burstDoneLatchRef.get().await(6000, TimeUnit.MILLISECONDS)
                }
            } else {
                manualBracketActive.set(false)
                session.captureBurst(List(totalTarget) { burstReq }, burstCallback, handler)
                burstDoneLatchRef.get().await(6500, TimeUnit.MILLISECONDS)
            }

            try { session.stopRepeating() } catch (_: Exception) {}
            try { session.close() } catch (_: Exception) {}
            sessionRef.set(null)
            try { device.close() } catch (_: Exception) {}
            deviceRef.set(null)
            try { pReader.close() } catch (_: Exception) {}
            prevReaderRef.set(null)
            try { bReader.close() } catch (_: Exception) {}
            burstReaderRef.set(null)

            val got = framesReceived.get()
            val mergeHandle = rustHandleRef.getAndSet(0L)
            if (got < 2 || mergeHandle == 0L) {
                if (mergeHandle != 0L) {
                    RustComputationalBridge.nightAbortSession(mergeHandle)
                }
                return Result.failure(IllegalStateException("Yeterli burst karesi alınamadı ($got)"))
            }

            onProcessingStart()

            val outRgbaBuf = ByteBuffer.allocateDirect(size.width * size.height * 4)
            val mergedOk = RustComputationalBridge.nightFinalizeAndFree(mergeHandle, outRgbaBuf, rustMode)
            if (!mergedOk) {
                return Result.failure(IllegalStateException("Rust burst füzyon hatası"))
            }

            outRgbaBuf.rewind()
            var bmp = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(outRgbaBuf)

            val deviceDeg = when (displaySurfaceRotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val uprightRot = if (isFront) {
                (sensorOrientation + deviceDeg) % 360
            } else {
                (sensorOrientation - deviceDeg + 360) % 360
            }
            val needFlip = (isFront && frontMirror)
            if (uprightRot != 0 || needFlip) {
                val m = Matrix()
                if (uprightRot != 0) m.postRotate(uprightRot.toFloat())
                if (needFlip) m.postScale(-1f, 1f, bmp.width / 2f, bmp.height / 2f)
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (rotated != bmp) bmp.recycle()
                bmp = rotated
            }

            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(95, 99), baos)
            bmp.recycle()
            var finalJpeg = baos.toByteArray()

            val repExpNs = actualExpNsRef.get().takeIf { it > 0L } ?: lastExpNsRef.get().takeIf { it > 0L } ?: 33_000_000L
            val repIso = actualIsoRef.get().takeIf { it > 0 } ?: lastIsoRef.get().takeIf { it > 0 } ?: 800
            val repExpMs = (repExpNs / 1_000_000.0)
            val telemetryStr = String.format(
                java.util.Locale.US,
                "%dx %.0fms ISO%d NR:%s",
                got,
                repExpMs,
                repIso,
                nrTag
            )
            onTelemetry?.invoke(telemetryStr)

            // FAZ 37: Gerçek EXIF (Pozlama, ISO, Odak Uzaklığı, Bracket Telemetrisi) JPEG dosyasına gömülür!
            val tmpExifFile = File(context.cacheDir, "burst_exif_${System.currentTimeMillis()}.jpg")
            try {
                tmpExifFile.writeBytes(finalJpeg)
                val exif = ExifInterface(tmpExifFile.absolutePath)
                exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                exif.setAttribute(
                    ExifInterface.TAG_EXPOSURE_TIME,
                    String.format(java.util.Locale.US, "%.6f", repExpNs / 1_000_000_000.0)
                )
                @Suppress("DEPRECATION")
                exif.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, repIso.toString())
                if (focalLengthMm > 0f) {
                    val f100 = (focalLengthMm * 100f).roundToInt()
                    exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "$f100/100")
                }
                exif.setAttribute(
                    ExifInterface.TAG_IMAGE_DESCRIPTION,
                    "RustISP Faz40 CleanNightFix | $telemetryStr EDGE:$edgeTag"
                )
                exif.saveAttributes()
                finalJpeg = tmpExifFile.readBytes()
            } catch (exifErr: Exception) {
                Log.w(TAG, "EXIF yazma atlandı", exifErr)
            } finally {
                try { tmpExifFile.delete() } catch (_: Exception) {}
            }

            Log.i(TAG, "12MP Still-Demosaic YUV Burst MFNR tamamlandı: $telemetryStr (${size.width}x${size.height}), front=$isFront")
            return Result.success(finalJpeg)
        } catch (e: Exception) {
            Log.e(TAG, "12MP Still-Demosaic Burst MFNR hatası", e)
            return Result.failure(e)
        } finally {
            RootPrivilegedCameraBridge.releaseOryonPerformanceBoost()
            val leftHandle = rustHandleRef.getAndSet(0L)
            if (leftHandle != 0L) {
                RustComputationalBridge.nightAbortSession(leftHandle)
            }
            try { sessionRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { deviceRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { prevReaderRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { burstReaderRef.getAndSet(null)?.close() } catch (_: Exception) {}
            thread.quitSafely()
        }
    }
}
