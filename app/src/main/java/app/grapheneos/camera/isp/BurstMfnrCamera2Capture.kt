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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * FAZ 25: Gerçek Vizör 3DNR Boru Hattı (`TEMPLATE_PREVIEW` + `NR_HIGH_QUALITY` + `0.0 EV`) Üzerinden
 * 12MP Sıkıştırmasız 6–8 Kare YUV_420_888 MFNR Motoru.
 * - `TEMPLATE_STILL_CAPTURE` + `NR_MINIMAL` + `+0.30 EV` kaynaklı perde patlamasını, siyah kazak
 *   grileşmesini ve ağır ham kumlanmayı KÖKTEN giderir.
 * - Doğrudan 12MP yüzeyde 8+ karelik repeating `TEMPLATE_PREVIEW` çalıştırarak Qualcomm Spectra /
 *   Samsung ProVisual'ın canlı vizördeki zamansal 3DNR (MCTF) geçmişini ve 1:1 HDR pozlamasını
 *   tam 12MP'de inşa eder, ardından 6–8 temiz kareyi kesintisiz toplayıp Rust ile birleştirir!
 */
object BurstMfnrCamera2Capture {
    private const val TAG = "BurstMfnrCam2Faz25"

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

            // Vizörle özdeş akıcı FPS aralığı (12MP YUV için max 30fps; ön kamerada el titremesi önlenir)
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            if (fpsRanges != null) {
                bestFpsRange = if (isFront) {
                    fpsRanges.firstOrNull { it.lower in 15..24 && it.upper == 30 }
                        ?: fpsRanges.filter { it.upper == 30 && it.lower <= 24 }.minByOrNull { it.lower }
                        ?: fpsRanges.firstOrNull { it.upper == 30 }
                } else {
                    fpsRanges.filter { it.upper == 30 && it.lower in 10..20 }.minByOrNull { it.lower }
                        ?: fpsRanges.filter { it.upper == 30 }.minByOrNull { it.lower }
                }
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

        val camId = cameraId ?: return Result.failure(IllegalStateException("YUV 3DNR kamerası bulunamadı"))
        val size = burstSize ?: return Result.failure(IllegalStateException("12MP YUV boyutu bulunamadı"))

        val thread = HandlerThread("Burst3DnrCam2Thread").apply { start() }
        val handler = Handler(thread.looper)

        val openLatch = CountDownLatch(1)
        val deviceRef = AtomicReference<CameraDevice?>()
        val sessionRef = AtomicReference<CameraCaptureSession?>()
        val readerRef = AtomicReference<ImageReader?>()
        val errorRef = AtomicReference<String?>()
        val rustHandleRef = AtomicLong(0L)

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
                return Result.failure(IllegalStateException("Kamera açma zaman aşımı"))
            }
            val device = deviceRef.get()
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "Kamera açılamadı"))

            val initialHandle = RustComputationalBridge.nightCreateSession(size.width, size.height)
            if (initialHandle == 0L) {
                return Result.failure(IllegalStateException("Rust MFNR oturumu açılamadı"))
            }
            rustHandleRef.set(initialHandle)

            val totalTarget = frameCount.coerceIn(4, 8)
            val isHarvesting = AtomicBoolean(false)
            val framesReceived = AtomicInteger(0)
            val harvestDoneLatch = CountDownLatch(1)

            // Tek 12MP YUV_420_888 yüzeyi: Isınma süresince gelen kareler hemen kapatılır (donanım
            // zamansal 3DNR geçmişi ve HDR ton haritası doğrudan bu 12MP yüzeyde kurulur!),
            // ardından `isHarvesting == true` olunca 6–8 tertemiz kare sıfır kopuklukla Rust'a akar!
            val bReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
            readerRef.set(bReader)
            val burstSurface: Surface = bReader.surface

            bReader.setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (!isHarvesting.get()) {
                        return@setOnImageAvailableListener
                    }
                    if (framesReceived.get() >= totalTarget) {
                        return@setOnImageAvailableListener
                    }
                    val handle = rustHandleRef.get()
                    val planes = img.planes
                    if (handle != 0L && planes.size >= 3) {
                        val yBuf = planes[0].buffer
                        val uBuf = planes[1].buffer
                        val vBuf = planes[2].buffer
                        yBuf.rewind()
                        uBuf.rewind()
                        vBuf.rewind()
                        val ok = RustComputationalBridge.nightAddYuv420Frame(
                            handle,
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
                                isHarvesting.set(false)
                                harvestDoneLatch.countDown()
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "12MP 3DNR YUV kare okuma hatası", e)
                } finally {
                    img.close()
                }
            }, handler)

            val sessionLatch = CountDownLatch(1)
            val stateCb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    sessionRef.set(s)
                    sessionLatch.countDown()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    errorRef.set("3DNR oturumu yapılandırılamadı")
                    sessionLatch.countDown()
                }
            }

            val surfaces = listOf(burstSurface)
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
                return Result.failure(IllegalStateException("3DNR oturumu zaman aşımı"))
            }
            val session = sessionRef.get()
                ?: return Result.failure(IllegalStateException(errorRef.get() ?: "Oturum kurulamadı"))

            val clampedZoom = zoomRatio.coerceIn(minZoom, maxZoom)

            // FAZ 25 KRİTİK: Standart Fotoğraf ve Selfie'de KESİNLİKLE 0.0 EV (vizörle 1:1 aynı pozlama,
            // tül perde / pencere ASLA patlamaz!). Yalnızca zifiri karanlık Arka Gece'de hafif +0.20 EV!
            val desiredEvBoost = when (rustMode) {
                RustComputationalBridge.MODE_NIGHT_HDR -> 0.20f
                else -> 0.0f
            }
            val targetEvIndex = aeCompRange?.let { rng ->
                (desiredEvBoost / aeCompStep).roundToInt().coerceIn(rng.lower, rng.upper)
            }

            fun buildViewfinder3DnrRequest(lockAeAwb: Boolean, triggerAf: Boolean): CaptureRequest {
                return device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(burstSurface)
                    if (bestFaceMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                        set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, bestFaceMode)
                    }
                    // Vizörle birebir aynı kontrol modu: arka kamerada Face-Priority, ön kamerada CONTROL_MODE_AUTO!
                    if (!isFront && supportsFaceScene && bestFaceMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                        set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY)
                    } else {
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    }
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    if (triggerAf) {
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    }
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_LOCK, lockAeAwb)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_LOCK, lockAeAwb)
                    set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ)
                    targetEvIndex?.let { set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, it) }
                    bestFpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }

                    // FAZ 25 KÖKTEN ÇÖZÜM: NR_MINIMAL KALDIRILDI -> Vizördeki donanım Zamansal 3DNR +
                    // HDR Ton Haritalaması tam 12MP'de aktif!
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                    set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                    set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                    set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                    set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
                    }
                    if (supportsOis) {
                        set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    }
                    if (!isFront && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
                    }
                }.build()
            }

            // 1) 12MP yüzeyde kesintisiz TEMPLATE_PREVIEW ısınması (en az 8 kare -> tam donanım 3DNR geçmişi
            //    + aktif PDAF odak kilidi + AE/AWB yakınsaması!)
            val warmupReq = buildViewfinder3DnrRequest(lockAeAwb = false, triggerAf = false)
            val readyToHarvestLatch = CountDownLatch(1)
            val warmupFrames = AtomicInteger(0)
            val afTriggered = AtomicBoolean(false)

            session.setRepeatingRequest(
                warmupReq,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        s: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        val n = warmupFrames.incrementAndGet()
                        val af = result.get(CaptureResult.CONTROL_AF_STATE)
                        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                        val awb = result.get(CaptureResult.CONTROL_AWB_STATE)

                        if (supportsAf && n == 3 && afTriggered.compareAndSet(false, true)) {
                            try {
                                val afReq = buildViewfinder3DnrRequest(lockAeAwb = false, triggerAf = true)
                                s.capture(afReq, null, handler)
                            } catch (_: Exception) {}
                        }

                        val afLocked = !supportsAf || (
                            af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                            af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                            (n >= 14 && af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
                        )
                        val aeReady = (ae == null ||
                            ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                            ae == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                            ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)
                        val awbReady = (awb == null ||
                            awb == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
                            awb == CaptureResult.CONTROL_AWB_STATE_LOCKED)

                        // En az 8 karelik 12MP 3DNR geçmişi + AF + AE + AWB yakınsaması
                        if (n >= 8 && afLocked && aeReady && awbReady) {
                            readyToHarvestLatch.countDown()
                        } else if (n >= 22) {
                            readyToHarvestLatch.countDown()
                        }
                    }
                },
                handler
            )

            readyToHarvestLatch.await(1100, TimeUnit.MILLISECONDS)

            // 2) Aynı 12MP TEMPLATE_PREVIEW boru hattını HİÇ BOZMADAN AE/AWB kilitleyip
            //    6–8 ardışık donanım-3DNR temizlenmiş kareyi Rust MFNR havuzuna topla!
            val lockedPreviewReq = buildViewfinder3DnrRequest(lockAeAwb = true, triggerAf = false)
            session.setRepeatingRequest(lockedPreviewReq, null, handler)
            isHarvesting.set(true)

            harvestDoneLatch.await(3200, TimeUnit.MILLISECONDS)
            isHarvesting.set(false)

            // Kamerayı hemen kapat -> Rust işleme biter bitmez CameraX gecikmesiz geri bağlansın
            try { session.stopRepeating() } catch (_: Exception) {}
            try { session.close() } catch (_: Exception) {}
            sessionRef.set(null)
            try { device.close() } catch (_: Exception) {}
            deviceRef.set(null)
            try { bReader.close() } catch (_: Exception) {}
            readerRef.set(null)

            val got = framesReceived.get()
            val mergeHandle = rustHandleRef.getAndSet(0L)
            if (got < 2 || mergeHandle == 0L) {
                if (mergeHandle != 0L) {
                    RustComputationalBridge.nightAbortSession(mergeHandle)
                }
                return Result.failure(IllegalStateException("Yeterli 3DNR karesi alınamadı ($got)"))
            }

            onProcessingStart()

            // 3) Rust 6–8 Kare 1:1 Vizör Doğrusal Işık Füzyonu (sıfır patlama, sıfır siyah grileşmesi!)
            val outRgbaBuf = ByteBuffer.allocateDirect(size.width * size.height * 4)
            val mergedOk = RustComputationalBridge.nightFinalizeAndFree(mergeHandle, outRgbaBuf, rustMode)
            if (!mergedOk) {
                return Result.failure(IllegalStateException("Rust 3DNR füzyon hatası"))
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
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(94, 99), baos)
            bmp.recycle()

            Log.i(TAG, "12MP Viewfinder-3DNR Burst MFNR tamamlandı: $got kare (${size.width}x${size.height}), front=$isFront")
            return Result.success(baos.toByteArray())
        } catch (e: Exception) {
            Log.e(TAG, "12MP 3DNR Burst MFNR hatası", e)
            return Result.failure(e)
        } finally {
            val leftHandle = rustHandleRef.getAndSet(0L)
            if (leftHandle != 0L) {
                RustComputationalBridge.nightAbortSession(leftHandle)
            }
            try { sessionRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { deviceRef.getAndSet(null)?.close() } catch (_: Exception) {}
            try { readerRef.getAndSet(null)?.close() } catch (_: Exception) {}
            thread.quitSafely()
        }
    }
}
