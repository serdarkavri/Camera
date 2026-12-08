package app.grapheneos.camera.isp

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.LensShadingMap
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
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
 * FAZ 41: Fiziksel Kamera ID 5 (23mm Main) 10-bit Bayer `RAW_SENSOR` HDR+ Gece Modu Motoru.
 * - Samsung YUV HAL'in NR ve `40ms / ISO 3997` ezmesini %100 baypas eder!
 * - `ID 5` üzerinde gerçek manuel AE (`AE_MODE_OFF`, `50–125ms` OIS + düşük ISO) ile
 *   6× uzun pozlama + 2× kısa (-2.0 EV) 10-bit Bayer RAW karesini yakalayıp
 *   Rust doğrusal foton uzayında birleştirir ve Malvar-He-Cutler 5×5 ile işler.
 * - Root olmayan cihazda `ID 5` gizliyse otomatik olarak `RAW_SENSOR` sunan ilk arka kameraya (`ID 0`) geçer.
 */
object RawNightCamera2Capture {
    private const val TAG = "RawNightCam2Faz41"

    // Exact XYZ (D50) -> Bradford D65 -> Linear sRGB 3x3 matrix
    private val XYZ_D50_TO_SRGB = floatArrayOf(
         3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f,  1.9161415f,  0.0334540f,
         0.0719453f, -0.2289914f,  1.4052427f
    )

    private fun mul3x3(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0..2) {
            for (c in 0..2) {
                out[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
            }
        }
        return out
    }

    private fun invert3x3(m: FloatArray): FloatArray? {
        val a = m[0].toDouble(); val b = m[1].toDouble(); val c = m[2].toDouble()
        val d = m[3].toDouble(); val e = m[4].toDouble(); val f = m[5].toDouble()
        val g = m[6].toDouble(); val h = m[7].toDouble(); val i = m[8].toDouble()
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (abs(det) < 1e-7) return null
        val inv = 1.0 / det
        return floatArrayOf(
            ((e * i - f * h) * inv).toFloat(), ((c * h - b * i) * inv).toFloat(), ((b * f - c * e) * inv).toFloat(),
            ((f * g - d * i) * inv).toFloat(), ((a * i - c * g) * inv).toFloat(), ((c * d - a * f) * inv).toFloat(),
            ((d * h - e * g) * inv).toFloat(), ((b * g - a * h) * inv).toFloat(), ((a * e - b * d) * inv).toFloat()
        )
    }

    private fun extractMatrix(cst: ColorSpaceTransform?): FloatArray? {
        if (cst == null) return null
        val out = FloatArray(9)
        for (r in 0..2) {
            for (c in 0..2) {
                val rat = cst.getElement(c, r)
                out[r * 3 + c] = rat.toFloat()
            }
        }
        return out
    }

    private fun isWarmIlluminant(illum: Int?): Boolean {
        return illum == CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A ||
            illum == CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN ||
            illum == CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1_ISO_STUDIO_TUNGSTEN
    }

    private fun computeSensorToLinearSrgbCcm(chars: CameraCharacteristics, wbR: Float = 2.0f, wbB: Float = 1.6f): FloatArray {
        // 1) Dual-illuminant ForwardMatrix1 + ForwardMatrix2 interpolation based on scene WB (StdA 2856K <-> D65 6500K)
        val fm1 = extractMatrix(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))
        val fm2 = extractMatrix(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2))
        if (fm1 != null && fm2 != null) {
            val il1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)
            val il2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()
            val (fmWarm, fmCool) = when {
                isWarmIlluminant(il1) && !isWarmIlluminant(il2) -> fm1 to fm2
                isWarmIlluminant(il2) && !isWarmIlluminant(il1) -> fm2 to fm1
                else -> fm1 to fm2
            }
            // Under warm 2856K light wbR/wbB ~ 0.70..0.90; under 5500-6500K daylight wbR/wbB ~ 1.35..1.65
            val rbRatio = wbR / wbB.coerceAtLeast(0.1f)
            val tCool = ((rbRatio - 0.82f) / 0.72f).coerceIn(0.0f, 1.0f)
            val blended = FloatArray(9) { idx -> fmWarm[idx] * (1.0f - tCool) + fmCool[idx] * tCool }
            return mul3x3(XYZ_D50_TO_SRGB, blended)
        }
        if (fm1 != null) {
            return mul3x3(XYZ_D50_TO_SRGB, fm1)
        }
        if (fm2 != null) {
            return mul3x3(XYZ_D50_TO_SRGB, fm2)
        }
        // 2) Fallback: ColorTransform1 (XYZ_D50 -> CameraRGB) inverted
        val ct1 = extractMatrix(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
        if (ct1 != null) {
            val invCt = invert3x3(ct1)
            if (invCt != null) {
                return mul3x3(XYZ_D50_TO_SRGB, invCt)
            }
        }
        return floatArrayOf(
            1.45f, -0.35f, -0.10f,
            -0.18f, 1.32f, -0.14f,
            -0.04f, -0.34f, 1.38f
        )
    }

    @SuppressLint("MissingPermission")
    fun captureRaw10NightBlocking(
        context: Context,
        preferredCameraId: String = "5",
        frameCount: Int = 8,
        displaySurfaceRotation: Int = Surface.ROTATION_0,
        jpegQuality: Int = 98,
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
        val discoveredIds = LinkedHashSet<String>()
        for (id in cm.cameraIdList) {
            discoveredIds.add(id)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    discoveredIds.addAll(cm.getCameraCharacteristics(id).physicalCameraIds)
                } catch (_: Exception) {}
            }
        }

        // Prioritize Physical Camera ID 5 (S25 Ultra 23mm Main with unlocked 255ms manual AE + RAW10!),
        // then physical ~23mm main sensors, then logical ~23mm RAW sensors (never 13mm UW or Tele by accident).
        data class RawCandidate(
            val id: String,
            val chars: CameraCharacteristics,
            val rawSize: Size,
            val score: Double
        )
        val validCandidates = mutableListOf<RawCandidate>()

        for (id in discoveredIds) {
            val chars = try {
                cm.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }
            if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) continue
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR) ?: continue
            val bestRaw = rawSizes
                .filter { it.width <= 4200 && it.height <= 4200 && it.width.toLong() * it.height.toLong() >= 8_000_000L }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: rawSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: continue

            val isLogical = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            val fl = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
            val physSz = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val eqMm = if (fl > 0f && physSz != null && physSz.width > 0f) fl * (36f / physSz.width) else 24f
            val score = when {
                id == preferredCameraId -> 10_000.0
                else -> 1_000.0 - abs(eqMm - 23.5f) * 20.0 + (if (!isLogical) 150.0 else 0.0)
            }
            validCandidates.add(RawCandidate(id, chars, bestRaw, score))
        }

        val bestCandidate = validCandidates.maxByOrNull { it.score }
        val camId = bestCandidate?.id ?: return Result.failure(IllegalStateException("RAW_SENSOR arka kamera bulunamadı"))
        val chars = bestCandidate.chars
        val rawSize = bestCandidate.rawSize

        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val cfaPattern = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        val staticWhiteLevel = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val staticBlPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val staticBl = FloatArray(4) { i ->
            staticBlPattern?.getOffsetForIndex(i % 2, i / 2)?.toFloat() ?: 64f
        }
        val focalLengthMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f

        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val supportsAf = (minFocusDist > 0f && afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true)
        val activeArrayRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0

        val aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val supportsManualAe = (aeModes?.contains(CaptureRequest.CONTROL_AE_MODE_OFF) == true &&
            expRange != null && isoRange != null)
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        val supportsOis = (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true)
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val bestFpsRange = fpsRanges?.filter { it.upper >= 24 && it.lower <= 15 }?.minByOrNull { it.lower }
            ?: fpsRanges?.filter { it.upper >= 24 }?.minByOrNull { it.lower }

        val thread = HandlerThread("Raw10NightCam2Thread").apply { start() }
        val handler = Handler(thread.looper)

        val deviceRef = AtomicReference<CameraDevice?>()
        val sessionRef = AtomicReference<CameraCaptureSession?>()
        val prevReaderRef = AtomicReference<ImageReader?>()
        val rawReaderRef = AtomicReference<ImageReader?>()
        val errorRef = AtomicReference<String?>()
        val openErrCodeRef = AtomicInteger(0)
        val rustHandleRef = AtomicLong(0L)

        try {
            settings?.let { RootPrivilegedCameraBridge.acquireOryonPerformanceBoost(it) }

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
                            errorRef.set("RAW kamera bağlantısı kesildi")
                            openLatch.countDown()
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                            openErrCodeRef.set(error)
                            errorRef.set("RAW kamera açma hatası ($error)")
                            openLatch.countDown()
                        }
                    },
                    handler
                )
                if (!openLatch.await(3500, TimeUnit.MILLISECONDS)) {
                    errorRef.set("RAW kamera zaman aşımı")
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
            }

            val device = openedDevice
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "RAW kamera açılamadı"))

            val initialHandle = RustComputationalBridge.rawNightCreateSession(rawSize.width, rawSize.height)
            if (initialHandle == 0L) {
                return Result.failure(IllegalStateException("Rust RAW10 oturumu açılamadı"))
            }
            rustHandleRef.set(initialHandle)

            val pReader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r ->
                    try { r.acquireLatestImage()?.close() } catch (_: Exception) {}
                }, handler)
            }
            prevReaderRef.set(pReader)
            val previewSurface: Surface = pReader.surface

            val totalTarget = frameCount.coerceIn(4, 10)
            val framesReceived = AtomicInteger(0)
            val burstFailCount = AtomicInteger(0)
            val shortCountRef = AtomicInteger(if (totalTarget >= 6) 2 else 1)
            val tsEvMap = ConcurrentHashMap<Long, Float>()
            val burstDoneLatch = CountDownLatch(1)
            val manualBracketActive = AtomicBoolean(false)

            val rReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 12)
            rawReaderRef.set(rReader)
            val rawSurface: Surface = rReader.surface

            rReader.setOnImageAvailableListener({ reader ->
                val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                try {
                    val handle = rustHandleRef.get()
                    val plane = img.planes.firstOrNull()
                    if (handle != 0L && plane != null) {
                        val buf = plane.buffer
                        buf.rewind()
                        val idx = framesReceived.get()
                        val evTag = tsEvMap[img.timestamp] ?: if (
                            manualBracketActive.get() && totalTarget >= 6 && idx >= totalTarget - shortCountRef.get()
                        ) {
                            -2.0f
                        } else {
                            0.0f
                        }
                        val ok = RustComputationalBridge.rawNightAddFrame(handle, buf, plane.rowStride, evTag)
                        if (ok) {
                            val done = framesReceived.incrementAndGet()
                            onProgress(done, totalTarget)
                            if (done + burstFailCount.get() >= totalTarget) {
                                burstDoneLatch.countDown()
                            }
                        } else {
                            if (framesReceived.get() + burstFailCount.incrementAndGet() >= totalTarget) {
                                burstDoneLatch.countDown()
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "RAW10 kare okuma hatası", e)
                    if (framesReceived.get() + burstFailCount.incrementAndGet() >= totalTarget) {
                        burstDoneLatch.countDown()
                    }
                } finally {
                    img.close()
                }
            }, handler)

            val surfaces = listOf(previewSurface, rawSurface)
            val sessLatch = CountDownLatch(1)
            val sessCb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    sessionRef.set(s)
                    sessLatch.countDown()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    errorRef.set("RAW10 oturumu yapılandırılamadı")
                    sessLatch.countDown()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val configs = surfaces.map { OutputConfiguration(it) }
                val sessConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    configs,
                    { r -> handler.post(r) },
                    sessCb
                )
                device.createCaptureSession(sessConfig)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(surfaces, sessCb, handler)
            }

            if (!sessLatch.await(4000, TimeUnit.MILLISECONDS)) {
                return Result.failure(IllegalStateException("RAW10 oturum zaman aşımı"))
            }
            val session = sessionRef.get()
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "RAW10 oturumu kurulamadı"))

            val afRegionArray: Array<MeteringRectangle>? = activeArrayRect?.takeIf { maxAfRegions > 0 }?.let { ar ->
                val sxNorm = if (hasUserTapFocus) {
                    when (sensorOrientation) {
                        90 -> focusNormY
                        270 -> 1.0f - focusNormY
                        180 -> 1.0f - focusNormX
                        else -> focusNormX
                    }
                } else 0.5f
                val syNorm = if (hasUserTapFocus) {
                    when (sensorOrientation) {
                        90 -> 1.0f - focusNormX
                        270 -> focusNormX
                        180 -> 1.0f - focusNormY
                        else -> focusNormY
                    }
                } else 0.5f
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

            fun applyWarmup3A(req: CaptureRequest.Builder) {
                req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                if (supportsAf) {
                    req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    afRegionArray?.let { req.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
                }
                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                req.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                req.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                bestFpsRange?.let { req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                if (supportsOis) {
                    req.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }
                req.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }

            // 1) Preview Warmup: Lock PDAF + measure real exposure, ISO, neutral point WB!
            val warmupReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                applyWarmup3A(this)
            }.build()

            val convergeLatch = CountDownLatch(1)
            val warmupFrames = AtomicInteger(0)
            val afTriggered = AtomicBoolean(false)
            val lastExpNsRef = AtomicLong(0L)
            val lastIsoRef = AtomicInteger(0)
            val wbGainsRef = AtomicReference(floatArrayOf(2.0f, 1.0f, 1.6f))
            val dynBlRef = AtomicReference(staticBl.copyOf())
            val dynWhiteRef = AtomicReference(staticWhiteLevel)
            val lscRef = AtomicReference<Triple<Int, Int, FloatArray>?>(null)

            fun updateColorMetaFromResult(result: TotalCaptureResult) {
                // Exact DNG Neutral Color Point -> Sensor AWB gains (1/R_n, 1/G_n, 1/B_n)
                val neutral: Array<Rational>? = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
                if (neutral != null && neutral.size >= 3) {
                    val nr = neutral[0].toFloat()
                    val ng = neutral[1].toFloat()
                    val nb = neutral[2].toFloat()
                    if (nr > 0.05f && ng > 0.05f && nb > 0.05f) {
                        wbGainsRef.set(floatArrayOf(ng / nr, 1.0f, ng / nb))
                    }
                } else {
                    result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { rggb ->
                        val g = 0.5f * (rggb.greenEven + rggb.greenOdd)
                        if (g > 0.05f && rggb.red > 0.05f && rggb.blue > 0.05f) {
                            wbGainsRef.set(floatArrayOf(rggb.red / g, 1.0f, rggb.blue / g))
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.let { dbl ->
                        if (dbl.size >= 4) dynBlRef.set(floatArrayOf(dbl[0], dbl[1], dbl[2], dbl[3]))
                    }
                    result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)?.let { dwl ->
                        if (dwl > 255) dynWhiteRef.set(dwl.toFloat())
                    }
                }
                result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { lsc: LensShadingMap ->
                    val cols = lsc.columnCount
                    val rows = lsc.rowCount
                    if (cols >= 2 && rows >= 2 && lsc.gainFactorCount == cols * rows * 4) {
                        val arr = FloatArray(lsc.gainFactorCount)
                        lsc.copyGainFactors(arr, 0)
                        lscRef.set(Triple(cols, rows, arr))
                    }
                }
            }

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
                        updateColorMetaFromResult(result)

                        if (supportsAf && n == 3 && afTriggered.compareAndSet(false, true)) {
                            try {
                                val afReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(previewSurface)
                                    applyWarmup3A(this)
                                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                                }.build()
                                s.capture(afReq, null, handler)
                            } catch (_: Exception) {}
                        }

                        val af = result.get(CaptureResult.CONTROL_AF_STATE)
                        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                        val awb = result.get(CaptureResult.CONTROL_AWB_STATE)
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

                        if (n >= 7 && afLocked && aeReady && awbReady) {
                            convergeLatch.countDown()
                        } else if (n >= 24) {
                            convergeLatch.countDown()
                        }
                    }
                },
                handler
            )

            convergeLatch.await(1100, TimeUnit.MILLISECONDS)
            try { session.stopRepeating() } catch (_: Exception) {}

            // 2) Fire 8-frame 10-bit RAW_SENSOR Burst on Physical ID 5 (TRUE Manual OIS Exposure + Low ISO!)
            val actualExpNsRef = AtomicLong(0L)
            val actualIsoRef = AtomicInteger(0)
            val burstCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    timestamp: Long,
                    frameNumber: Long
                ) {
                    tsEvMap[timestamp] = if (request.tag == "SHORT") -2.0f else 0.0f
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
                    updateColorMetaFromResult(result)
                }

                override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    val f = burstFailCount.incrementAndGet()
                    Log.w(TAG, "RAW10 kare hatası #$f: reason=${failure.reason}")
                    if (framesReceived.get() + f >= totalTarget) {
                        burstDoneLatch.countDown()
                    }
                }

                override fun onCaptureBufferLost(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    target: Surface,
                    frameNumber: Long
                ) {
                    if (target == rawSurface) {
                        val f = burstFailCount.incrementAndGet()
                        Log.w(TAG, "RAW10 arabellek kaybı #$f (frame=$frameNumber)")
                        if (framesReceived.get() + f >= totalTarget) {
                            burstDoneLatch.countDown()
                        }
                    }
                }
            }

            if (supportsManualAe && expRange != null && isoRange != null) {
                manualBracketActive.set(true)
                val eLo = minOf(expRange.lower, expRange.upper)
                val eHi = maxOf(expRange.lower, expRange.upper)
                val iLo = minOf(isoRange.lower, isoRange.upper)
                val iHi = maxOf(isoRange.lower, isoRange.upper)

                val baseExp = (lastExpNsRef.get().takeIf { it > 0L } ?: 33_000_000L).coerceIn(eLo, eHi)
                val baseIso = (lastIsoRef.get().takeIf { it > 0 } ?: 800).coerceIn(iLo, iHi)

                // True Optical Photon-Trade on Physical ID 5 (255ms unlocked!):
                // Extend OIS-stabilized shutter to 55–110ms and DROP ISO for 2–3x cleaner raw photons!
                val evProxy = (baseExp / 1_000_000.0) * (baseIso / 100.0)
                val isPitchDark = (baseIso >= 1200 && evProxy >= 300.0) || (isLowLight && baseIso >= 1400)
                val isDimIndoor = !isPitchDark && (baseIso >= 300 || isLowLight || evProxy >= 60.0)

                val targetLongExp = when {
                    isPitchDark -> (baseExp * 2.6).toLong().coerceIn(80_000_000L, 125_000_000L)
                    isDimIndoor -> (baseExp * 1.8).toLong().coerceIn(50_000_000L, 75_000_000L)
                    else -> baseExp.coerceIn(10_000_000L, 33_333_333L)
                }.coerceIn(eLo, eHi)

                val isoCap = when {
                    isPitchDark -> 2000.coerceIn(iLo, iHi)
                    isDimIndoor -> 1200.coerceIn(iLo, iHi)
                    else -> baseIso.coerceIn(iLo, iHi)
                }
                val targetLongIso = when {
                    isPitchDark -> (baseIso * 0.90f).roundToInt()
                    isDimIndoor -> (baseIso * 0.72f).roundToInt()
                    else -> baseIso
                }.coerceIn(iLo, isoCap)

                val targetShortExp = (targetLongExp * 0.25).toLong().coerceIn(2_000_000L, 32_000_000L).coerceIn(eLo, eHi)
                val targetShortIso = targetLongIso

                fun buildRawReq(expNs: Long, isoVal: Int, reqTag: String): CaptureRequest {
                    return device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rawSurface)
                        setTag(reqTag)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                        set(CaptureRequest.SENSOR_SENSITIVITY, isoVal)
                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                        if (supportsAf) {
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                            afRegionArray?.let { set(CaptureRequest.CONTROL_AF_REGIONS, it) }
                        }
                        if (supportsOis) {
                            set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                        }
                        set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                        set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    }.build()
                }

                val longReq = buildRawReq(targetLongExp, targetLongIso, "LONG")
                val shortReq = buildRawReq(targetShortExp, targetShortIso, "SHORT")
                val shortCount = if (totalTarget >= 6) 2 else 1
                shortCountRef.set(shortCount)
                val longCount = (totalTarget - shortCount).coerceAtLeast(2)
                Log.i(TAG, "RAW10 Night Bracket (ID $camId): ${longCount}x (${targetLongExp / 1_000_000L}ms ISO $targetLongIso, base=${baseExp / 1_000_000L}ms ISO $baseIso) + ${shortCount}x (${targetShortExp / 1_000_000L}ms ISO $targetShortIso)")
                val reqList = List(longCount) { longReq } + List(shortCount) { shortReq }
                session.captureBurst(reqList, burstCallback, handler)
                burstDoneLatch.await(9500, TimeUnit.MILLISECONDS)
            } else {
                manualBracketActive.set(false)
                val autoReq = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rawSurface)
                    applyWarmup3A(this)
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }.build()
                session.captureBurst(List(totalTarget) { autoReq }, burstCallback, handler)
                burstDoneLatch.await(8000, TimeUnit.MILLISECONDS)
            }

            try { session.close() } catch (_: Exception) {}
            sessionRef.set(null)
            try { device.close() } catch (_: Exception) {}
            deviceRef.set(null)
            try { pReader.close() } catch (_: Exception) {}
            prevReaderRef.set(null)
            try { rReader.close() } catch (_: Exception) {}
            rawReaderRef.set(null)

            val got = framesReceived.get()
            val mergeHandle = rustHandleRef.getAndSet(0L)
            if (got < 2 || mergeHandle == 0L) {
                if (mergeHandle != 0L) RustComputationalBridge.rawNightAbortSession(mergeHandle)
                return Result.failure(IllegalStateException("Yeterli RAW10 karesi alınamadı ($got)"))
            }

            onProcessingStart()

            val outW = rawSize.width and 1.inv()
            val outH = rawSize.height and 1.inv()
            val outRgbaBuf = ByteBuffer.allocateDirect(outW * outH * 4)
            val bl = dynBlRef.get()
            val wl = dynWhiteRef.get()
            val wb = wbGainsRef.get()
            val ccm = computeSensorToLinearSrgbCcm(chars, wb[0], wb[2])
            val lscData = lscRef.get()
            val (lscCols, lscRows, lscBuf) = if (lscData != null) {
                val arr = lscData.third
                val bb = ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                bb.asFloatBuffer().put(arr)
                bb.rewind()
                Triple(lscData.first, lscData.second, bb)
            } else {
                Triple(0, 0, ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN))
            }

            val mergedOk = RustComputationalBridge.rawNightFinalizeToRgbaAndFree(
                mergeHandle,
                outRgbaBuf,
                cfaPattern,
                bl[0], bl[1], bl[2], bl[3],
                wl,
                wb[0], wb[1], wb[2],
                ccm[0], ccm[1], ccm[2],
                ccm[3], ccm[4], ccm[5],
                ccm[6], ccm[7], ccm[8],
                lscBuf,
                lscCols,
                lscRows
            )
            if (!mergedOk) {
                return Result.failure(IllegalStateException("Rust RAW10 HDR+ füzyon hatası"))
            }

            outRgbaBuf.rewind()
            var bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(outRgbaBuf)

            val deviceDeg = when (displaySurfaceRotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val uprightRot = (sensorOrientation - deviceDeg + 360) % 360
            if (uprightRot != 0) {
                val m = Matrix().apply { postRotate(uprightRot.toFloat()) }
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (rotated != bmp) bmp.recycle()
                bmp = rotated
            }

            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(95, 99), baos)
            bmp.recycle()
            var finalJpeg = baos.toByteArray()

            val repExpNs = actualExpNsRef.get().takeIf { it > 0L } ?: lastExpNsRef.get().takeIf { it > 0L } ?: 50_000_000L
            val repIso = actualIsoRef.get().takeIf { it > 0 } ?: lastIsoRef.get().takeIf { it > 0 } ?: 800
            val telemetryStr = String.format(
                Locale.US,
                "RAW10 ID%s %dx %.0fms ISO%d",
                camId,
                got,
                repExpNs / 1_000_000.0,
                repIso
            )
            onTelemetry?.invoke(telemetryStr)

            val tmpExifFile = File(context.cacheDir, "raw_night_exif_${System.currentTimeMillis()}.jpg")
            try {
                tmpExifFile.writeBytes(finalJpeg)
                val exif = ExifInterface(tmpExifFile.absolutePath)
                exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                exif.setAttribute(
                    ExifInterface.TAG_EXPOSURE_TIME,
                    String.format(Locale.US, "%.6f", repExpNs / 1_000_000_000.0)
                )
                @Suppress("DEPRECATION")
                exif.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, repIso.toString())
                if (focalLengthMm > 0f) {
                    val f100 = (focalLengthMm * 100f).roundToInt()
                    exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "$f100/100")
                }
                exif.setAttribute(
                    ExifInterface.TAG_IMAGE_DESCRIPTION,
                    "RustISP Faz41 RAW10 NightSight | $telemetryStr CFA:$cfaPattern WL:${wl.toInt()}"
                )
                exif.saveAttributes()
                finalJpeg = tmpExifFile.readBytes()
            } catch (e: Exception) {
                Log.w(TAG, "RAW10 EXIF yazma atlandı", e)
            } finally {
                try { tmpExifFile.delete() } catch (_: Exception) {}
            }

            Log.i(TAG, "RAW10 Night Sight tamamlandı: $telemetryStr (${outW}x${outH}) WB=(${wb[0]},${wb[1]},${wb[2]})")
            return Result.success(finalJpeg)
        } catch (e: Exception) {
            Log.e(TAG, "RAW10 Night Sight hatası", e)
            return Result.failure(e)
        } finally {
            RootPrivilegedCameraBridge.releaseOryonPerformanceBoost()
            val leftHandle = rustHandleRef.getAndSet(0L)
            if (leftHandle != 0L) {
                RustComputationalBridge.rawNightAbortSession(leftHandle)
            }
            try { sessionRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { deviceRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { prevReaderRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { rawReaderRef.getAndSet(null)?.close() } catch (_: Exception) {}
            thread.quitSafely()
        }
    }
}
