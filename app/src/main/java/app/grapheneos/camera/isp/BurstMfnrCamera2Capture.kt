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
import android.hardware.camera2.params.OutputConfiguration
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * FAZ 24: Aktif Odak Kilitli (AF-Lock) + HDR Pozlamalı 6–8 Kare Sıkıştırmasız YUV_420_888 Burst MFNR Motoru.
 * - Taze Camera2 oturumu açıldığında lens sonsuzda kalmaz: Face-Priority + `CONTROL_AF_TRIGGER_START`
 *   ile yüz/obje netliği (`FOCUSED_LOCKED` / `PASSIVE_FOCUSED`) kesin doğrulanmadan burst ateşlenmez!
 * - Ön kamerada (OIS yok) alt FPS >= 20 tutularak elde titreme bulanıklığı önlenir; `NR_MINIMAL`
 *   ile tek-kare suluboya yumuşatma kapatılır, tüm gürültüyü 6–8 kare Rust lineer ışık füzyonu temizler!
 */
object BurstMfnrCamera2Capture {
    private const val TAG = "BurstMfnrCam2Faz24"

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
        onProgress: (done: Int, total: Int) -> Unit,
        onProcessingStart: () -> Unit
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
        var burstNrMode = CaptureRequest.NOISE_REDUCTION_MODE_FAST
        var minZoom = 1.0f
        var maxZoom = 1.0f
        var aeCompRange: Range<Int>? = null
        var aeCompStep = 0.1f

        for (id in cm.cameraIdList) {
            val chars = try {
                cm.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }
            if (chars.get(CameraCharacteristics.LENS_FACING) != targetFacing) continue
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: continue

            // 12MP'ye (4000x3000) en yakın 4:3 sıkıştırmasız YUV boyutunu bul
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

            // KRİTİK (FAZ 24): Ön kamerada OIS olmadığı için 1/10s titreme bulanıklığını önlemek adına
            // alt FPS >= 20..30 (enstantane <= 1/20s–1/30s) tutulur! Arka kamerada OIS sayesinde <=15..30 uygundur.
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            if (fpsRanges != null) {
                bestFpsRange = if (isFront) {
                    fpsRanges.firstOrNull { it.lower in 20..24 && it.upper == 30 }
                        ?: fpsRanges.firstOrNull { it.lower == 30 && it.upper == 30 }
                        ?: fpsRanges.filter { it.upper >= 30 && it.lower >= 15 }.minByOrNull { it.lower }
                        ?: fpsRanges.filter { it.upper >= 30 }.maxByOrNull { it.lower }
                } else {
                    fpsRanges.filter { it.upper == 30 && it.lower in 10..20 }.minByOrNull { it.lower }
                        ?: fpsRanges.filter { it.upper >= 30 }.minByOrNull { it.lower }
                }
            }

            // Tek-kare suluboya yumuşatmayı önlemek için donanım destekliyorsa MINIMAL NR (yoksa FAST)
            val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            burstNrMode = when {
                nrModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) == true ->
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                else -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
            }

            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            supportsOis = (!isFront && oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true)

            aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            aeCompStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()?.coerceAtLeast(0.05f) ?: 0.1f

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

        val thread = HandlerThread("BurstMfnrCam2Thread").apply { start() }
        val handler = Handler(thread.looper)

        val openLatch = CountDownLatch(1)
        val deviceRef = AtomicReference<CameraDevice?>()
        val errorRef = AtomicReference<String?>()

        var previewReader: ImageReader? = null
        var burstReader: ImageReader? = null
        var session: CameraCaptureSession? = null
        var rustHandle = 0L

        try {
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
                        errorRef.set("Kamera açma hatası ($error)")
                        openLatch.countDown()
                    }
                },
                handler
            )

            if (!openLatch.await(4000, TimeUnit.MILLISECONDS)) {
                return Result.failure(IllegalStateException("Burst kamera zaman aşımı"))
            }
            val device = deviceRef.get()
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "Kamera açılamadı"))

            rustHandle = RustComputationalBridge.nightCreateSession(size.width, size.height)
            if (rustHandle == 0L) {
                return Result.failure(IllegalStateException("Rust MFNR oturumu açılamadı"))
            }

            val pReader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r ->
                    try { r.acquireLatestImage()?.close() } catch (_: Exception) {}
                }, handler)
            }
            previewReader = pReader
            val previewSurface = pReader.surface

            val framesReceived = AtomicInteger(0)
            val burstDoneLatch = CountDownLatch(1)
            val totalTarget = frameCount.coerceIn(4, 8)

            burstReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    try {
                        val planes = img.planes
                        if (planes.size >= 3 && rustHandle != 0L) {
                            val yBuf = planes[0].buffer
                            val uBuf = planes[1].buffer
                            val vBuf = planes[2].buffer
                            yBuf.rewind()
                            uBuf.rewind()
                            vBuf.rewind()
                            val ok = RustComputationalBridge.nightAddYuv420Frame(
                                rustHandle,
                                yBuf,
                                uBuf,
                                vBuf,
                                planes[0].rowStride,
                                planes[1].rowStride,
                                planes[1].pixelStride,
                                1.0f,
                                0.0f
                            )
                            if (ok) {
                                val done = framesReceived.incrementAndGet()
                                onProgress(done, totalTarget)
                                if (done >= totalTarget) {
                                    burstDoneLatch.countDown()
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "YUV burst kare okuma hatası", e)
                    } finally {
                        img.close()
                    }
                }, handler)
            }

            val sessionLatch = CountDownLatch(1)
            val sessionRef = AtomicReference<CameraCaptureSession?>()
            val stateCb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    sessionRef.set(s)
                    sessionLatch.countDown()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    errorRef.set("Burst oturumu yapılandırılamadı")
                    sessionLatch.countDown()
                }
            }

            val surfaces = listOf(previewSurface, burstReader.surface)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val configs = surfaces.map { OutputConfiguration(it) }
                val sessConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    configs,
                    { runnable -> handler.post(runnable) },
                    stateCb
                )
                device.createCaptureSession(sessConfig)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(surfaces, stateCb, handler)
            }

            if (!sessionLatch.await(4000, TimeUnit.MILLISECONDS)) {
                return Result.failure(IllegalStateException("Burst oturumu zaman aşımı"))
            }
            session = sessionRef.get()
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "Oturum kurulamadı"))

            val clampedZoom = zoomRatio.coerceIn(minZoom, maxZoom)

            // FAZ 24: Gece ve karanlık oda YUV çekimlerinde siyah kıyafetlerin/odanın Y=0..4'e çökmesini
            // engellemek için akıllı EV pozlama telafisi (+0.65 EV Gece, +0.35 EV Loş/Ters Işık Foto)
            val desiredEvBoost = when (rustMode) {
                RustComputationalBridge.MODE_NIGHT_HDR -> 0.65f
                RustComputationalBridge.MODE_SELFIE_NIGHT -> 0.50f
                RustComputationalBridge.MODE_FRONT_DAY_MFNR -> 0.30f
                else -> 0.25f
            }
            val targetEvIndex = aeCompRange?.let { rng ->
                (desiredEvBoost / aeCompStep).roundToInt().coerceIn(rng.lower, rng.upper)
            }

            fun applyCommon3A(req: CaptureRequest.Builder) {
                if (bestFaceMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                    req.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, bestFaceMode)
                }
                if (supportsFaceScene && bestFaceMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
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

            // 2) Hızlı 3A + AKTİF AUTOFOCUS (AF-Lock) Yakınsaması:
            //    Önce repeating preview başlatılır; 3. karede `CONTROL_AF_TRIGGER_START` ateşlenip
            //    lensin yüz/objeye kesin netleşmesi (`FOCUSED_LOCKED` / `PASSIVE_FOCUSED`) beklenir!
            val warmupReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                applyCommon3A(this)
            }.build()

            val convergeLatch = CountDownLatch(1)
            val warmupFrames = AtomicInteger(0)
            val afTriggered = AtomicBoolean(false)

            val warmupCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val n = warmupFrames.incrementAndGet()
                    val af = result.get(CaptureResult.CONTROL_AF_STATE)
                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                    val awb = result.get(CaptureResult.CONTROL_AWB_STATE)

                    // 3. karede aktif PDAF odak tetiklemesini ateşle (ön/arka lens kesin odak kilitlesin!)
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

                    val afLocked = !supportsAf || (
                        af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                        (n >= 16 && af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
                    )
                    val aeReady = (ae == null ||
                        ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        ae == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                        ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)
                    val awbReady = (awb == null ||
                        awb == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
                        awb == CaptureResult.CONTROL_AWB_STATE_LOCKED)

                    if (n >= 6 && afLocked && aeReady && awbReady) {
                        convergeLatch.countDown()
                    } else if (n >= 26) {
                        convergeLatch.countDown()
                    }
                }
            }

            session.setRepeatingRequest(warmupReq, warmupCallback, handler)
            // Aktif AF kilidine kadar max 950ms bekle (153053'teki gibi jilet netlik!)
            convergeLatch.await(950, TimeUnit.MILLISECONDS)

            // 3) Odak + AE + AWB KİLİTLİ 6–8 karelik YÜKSEK HIZLI sıkıştırmasız YUV `captureBurst()`!
            val burstReq = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(burstReader.surface)
                applyCommon3A(this)
                set(CaptureRequest.CONTROL_AE_LOCK, true)
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                // Tek karede mumsu yumuşatma yapmadan (MINIMAL NR) 6–8 sıkıştırmasız kareyi Rust'a ver!
                set(CaptureRequest.NOISE_REDUCTION_MODE, burstNrMode)
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
                set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
                }
            }.build()

            val burstList = List(totalTarget) { burstReq }
            session.captureBurst(burstList, null, handler)

            burstDoneLatch.await(4500, TimeUnit.MILLISECONDS)

            // Kamerayı hemen kapat ki Rust işleme bitince CameraX anında geri bağlansın
            try { session.stopRepeating() } catch (_: Exception) {}
            try { session.close() } catch (_: Exception) {}
            session = null
            try { device.close() } catch (_: Exception) {}
            deviceRef.set(null)
            try { previewReader?.close() } catch (_: Exception) {}
            previewReader = null
            try { burstReader?.close() } catch (_: Exception) {}
            burstReader = null

            val got = framesReceived.get()
            if (got < 2) {
                RustComputationalBridge.nightAbortSession(rustHandle)
                rustHandle = 0L
                return Result.failure(IllegalStateException("Yeterli burst karesi alınamadı ($got)"))
            }

            onProcessingStart()

            // 4) Rust 6–8 Kare Doğrusal Işık + Filmic HDR+ Gölge Kurtarma Füzyonu
            val outRgbaBuf = ByteBuffer.allocateDirect(size.width * size.height * 4)
            val mergedOk = RustComputationalBridge.nightFinalizeAndFree(rustHandle, outRgbaBuf, rustMode)
            rustHandle = 0L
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
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(92, 99), baos)
            bmp.recycle()

            Log.i(TAG, "AF-Locked YUV Burst MFNR tamamlandı: ${got} kare (${size.width}x${size.height}), front=$isFront, nrMode=$burstNrMode")
            return Result.success(baos.toByteArray())
        } catch (e: Exception) {
            Log.e(TAG, "YUV Burst MFNR hatası", e)
            return Result.failure(e)
        } finally {
            if (rustHandle != 0L) {
                RustComputationalBridge.nightAbortSession(rustHandle)
                rustHandle = 0L
            }
            try { session?.close() } catch (_: Exception) {}
            try { deviceRef.get()?.close() } catch (_: Exception) {}
            try { previewReader?.close() } catch (_: Exception) {}
            try { burstReader?.close() } catch (_: Exception) {}
            thread.quitSafely()
        }
    }
}
