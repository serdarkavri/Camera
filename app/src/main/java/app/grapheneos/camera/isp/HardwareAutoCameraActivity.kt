package app.grapheneos.camera.isp

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.FaceDetector
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@SuppressLint("UnsafeOptInUsageError")
class HardwareAutoCameraActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "M3eHardwareProApex"
        private const val REQ_PERMS = 5001
        const val EXTRA_INITIAL_MODE = "extra_initial_mode"
    }

    enum class PhotoSubMode(val label: String) {
        PORTRAIT("Portre"),
        PHOTO("Fotoğraf"),
        NIGHT("Gece"),
        HDR("HDR")
    }

    enum class ResolutionTier(val label: String, val targetPixels: Long) {
        MP_12("12MP", 12_500_000L),
        MP_50("50MP", 50_000_000L),
        MP_200("200MP", 200_000_000L)
    }

    private lateinit var rootLayout: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomDeck: LinearLayout
    private lateinit var viewfinderContainer: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var focusRing: View

    private lateinit var topMpBadge: TextView
    private lateinit var topNightIcon: ImageView
    private lateinit var statusText: TextView
    private lateinit var recTimerBadge: TextView

    private lateinit var stabilityPill: LinearLayout
    private lateinit var stabilityDot: View
    private lateinit var stabilityText: TextView

    private lateinit var proDrawerCard: LinearLayout
    private lateinit var evRowContainer: LinearLayout
    private lateinit var evSeekBar: SeekBar
    private lateinit var evValueText: TextView
    private lateinit var videoDrawerRow: LinearLayout
    private lateinit var drawerMirrorChip: TextView

    private lateinit var lensPillBar: LinearLayout
    private val lensButtons = mutableMapOf<Float, TextView>()

    private lateinit var galleryThumbView: ImageView
    private lateinit var galleryVideoBadge: ImageView

    private lateinit var shutterOuter: FrameLayout
    private lateinit var shutterRing: M3eShutterRingView
    private lateinit var shutterInner: FrameLayout
    private lateinit var shutterIcon: ImageView

    private lateinit var modeCarouselRow: LinearLayout
    private var carouselBuiltForVideo: Boolean? = null
    private val photoModeChips = mutableMapOf<PhotoSubMode, TextView>()
    private val videoFpsChips = mutableMapOf<Int, TextView>()
    private val drawerFpsChips = mutableMapOf<Int, TextView>()
    private lateinit var drawerResChip: TextView

    private lateinit var tuneToggleBtn: FrameLayout
    private lateinit var tuneToggleIcon: ImageView
    private lateinit var photoSwitchTab: FrameLayout
    private lateinit var photoSwitchIcon: ImageView
    private lateinit var videoSwitchTab: FrameLayout
    private lateinit var videoSwitchIcon: ImageView
    private lateinit var rightQuickPill: LinearLayout
    private lateinit var rightQuickIcon: ImageView
    private lateinit var rightQuickText: TextView

    private lateinit var motionMonitor: MotionStabilityMonitor

    private var cameraProvider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    // Fiziksel lens haritası (Samsung HAL ayrı fiziksel kamera ID'si açıyorsa doğrudan bağlanır)
    private val physicalBackLensIds = mutableMapOf<Float, String>()
    private var boundPhysicalCameraId: String? = null

    private var isVideoMode: Boolean = false
    private var photoSubMode: PhotoSubMode = PhotoSubMode.PHOTO
    private var resolutionTier: ResolutionTier = ResolutionTier.MP_12
    private var lensFacing: Int = CameraSelector.LENS_FACING_BACK
    private var selectedZoom: Float = 1.0f
    private var selectedFps: Int = 30
    private var use4kVideo: Boolean = true
    private var frontMirrorEnabled: Boolean = false
    private var isProDrawerOpen: Boolean = false
    private var isRecording: Boolean = false
    private var isCapturingPhoto: Boolean = false
    private var recStartMs: Long = 0L

    private var lastFocusNormX: Float = 0.5f
    private var lastFocusNormY: Float = 0.48f
    private var hasUserTapFocus: Boolean = false

    private val processingExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val elapsedSec = ((System.currentTimeMillis() - recStartMs) / 1000L).coerceAtLeast(0L)
            recTimerBadge.text = String.format(Locale.US, "● %02d:%02d", elapsedSec / 60L, elapsedSec % 60L)
            mainHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        M3eTheme.enableHighRefreshRate(this)
        motionMonitor = MotionStabilityMonitor(this).apply {
            onStabilityUpdate = { score, label ->
                runOnUiThread { updateStabilityBadge(score, label) }
            }
        }
        applyInitialModeFromIntent()
        setContentView(buildMaterialExpressiveUi())

        if (hasCameraPermission()) {
            initCameraStack()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                REQ_PERMS
            )
        }
    }

    override fun onResume() {
        super.onResume()
        M3eTheme.enableHighRefreshRate(this)
        M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
        updateMotionSensorState()
    }

    override fun onPause() {
        motionMonitor.stop()
        super.onPause()
    }

    override fun onDestroy() {
        motionMonitor.stop()
        mainHandler.removeCallbacksAndMessages(null)
        activeRecording?.stop()
        activeRecording = null
        processingExecutor.shutdown()
        super.onDestroy()
    }

    private fun updateMotionSensorState() {
        if (!isVideoMode && photoSubMode == PhotoSubMode.NIGHT) {
            motionMonitor.start()
            stabilityPill.visibility = View.VISIBLE
        } else {
            motionMonitor.stop()
            stabilityPill.visibility = View.GONE
        }
    }

    private fun updateStabilityBadge(score: Float, label: String) {
        if (stabilityPill.visibility != View.VISIBLE || isCapturingPhoto) return
        val dotColor = when {
            score >= 0.82f -> M3eTheme.STABILITY_GOOD
            score >= 0.56f -> M3eTheme.STABILITY_WARN
            else -> M3eTheme.STABILITY_BAD
        }
        stabilityDot.background = M3eTheme.circle(this, dotColor)
        stabilityText.text = label
    }

    private fun applyInitialModeFromIntent() {
        when (intent.getStringExtra(EXTRA_INITIAL_MODE)) {
            "VIDEO" -> isVideoMode = true
            "PORTRAIT" -> {
                isVideoMode = false
                photoSubMode = PhotoSubMode.PORTRAIT
            }
            "NIGHT" -> {
                isVideoMode = false
                photoSubMode = PhotoSubMode.NIGHT
            }
            "HDR" -> {
                isVideoMode = false
                photoSubMode = PhotoSubMode.HDR
            }
            else -> {
                isVideoMode = false
                photoSubMode = PhotoSubMode.PHOTO
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && hasCameraPermission()) {
            initCameraStack()
        } else if (requestCode == REQ_PERMS) {
            Toast.makeText(this, "Kamera izni gerekli.", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun discoverPhysicalBackLenses(provider: ProcessCameraProvider) {
        physicalBackLensIds.clear()
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (info in provider.availableCameraInfos) {
                val c2Info = Camera2CameraInfo.from(info)
                val camId = c2Info.cameraId
                val chars = cm.getCameraCharacteristics(camId)
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                // Mantıksal çoklu kamerayı atla, sadece ayrı fiziksel telefoto sensörleri haritala
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                val isLogical = caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
                if (isLogical) continue

                val fls = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: continue
                val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: continue
                if (fls.isEmpty() || sensorSize.width <= 0f) continue

                val eq35mm = fls[0] * (36.0f / sensorSize.width)
                when {
                    eq35mm in 55f..88f && !physicalBackLensIds.containsKey(3.0f) -> {
                        physicalBackLensIds[3.0f] = camId
                        Log.i(TAG, "Fiziksel 3x Telefoto bulundu: ID=$camId (~${eq35mm.toInt()}mm)")
                    }
                    eq35mm in 95f..150f && !physicalBackLensIds.containsKey(5.0f) -> {
                        physicalBackLensIds[5.0f] = camId
                        Log.i(TAG, "Fiziksel 5x Periskop bulundu: ID=$camId (~${eq35mm.toInt()}mm)")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fiziksel lens taramasi atlandi", e)
        }
    }

    private fun initCameraStack() {
        statusText.text = "S25 Ultra HAL hazırlanıyor..."
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                discoverPhysicalBackLenses(provider)
                val extFuture = ExtensionsManager.getInstanceAsync(this, provider)
                extFuture.addListener({
                    try {
                        extensionsManager = extFuture.get()
                    } catch (e: Exception) {
                        Log.w(TAG, "ExtensionsManager kullanilamadi, Rust motoru aktif", e)
                    }
                    bindCurrentMode()
                }, ContextCompat.getMainExecutor(this))
            } catch (e: Exception) {
                Log.e(TAG, "CameraProvider baslatilamadi", e)
                statusText.text = "Kamera hatası"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun pickSmoothPreviewFpsRange(): Range<Int>? {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_BACK
            } else {
                CameraCharacteristics.LENS_FACING_FRONT
            }
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) != targetFacing) continue
                val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: continue
                ranges.firstOrNull { it.lower == 30 && it.upper >= 60 }?.let { return it }
                ranges.firstOrNull { it.lower == 30 && it.upper == 30 }?.let { return it }
                return ranges.filter { it.upper >= 30 }.maxByOrNull { it.lower * 100 + it.upper }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun findBestResolutionForTier(tier: ResolutionTier): Size? {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_BACK
            } else {
                CameraCharacteristics.LENS_FACING_FRONT
            }
            var bestSize: Size? = null
            var bestDiff = Long.MAX_VALUE
            var maxAvailable: Size? = null
            var maxPixels = 0L

            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) != targetFacing) continue
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                val sizes = map.getOutputSizes(android.graphics.ImageFormat.JPEG) ?: continue
                for (s in sizes) {
                    val px = s.width.toLong() * s.height.toLong()
                    if (px > maxPixels) {
                        maxPixels = px
                        maxAvailable = s
                    }
                    val diff = abs(px - tier.targetPixels)
                    if (diff < bestDiff) {
                        bestDiff = diff
                        bestSize = s
                    }
                }
                break
            }
            if (tier == ResolutionTier.MP_200 || tier == ResolutionTier.MP_50) {
                if (bestSize != null && bestSize.width.toLong() * bestSize.height >= tier.targetPixels / 2) {
                    bestSize
                } else {
                    maxAvailable
                }
            } else {
                bestSize
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cozunurluk sorgusu basarisiz", e)
            null
        }
    }

    private fun buildCameraSelector(): CameraSelector {
        val targetPhysId = if (lensFacing == CameraSelector.LENS_FACING_BACK && !isVideoMode) {
            boundPhysicalCameraId
        } else {
            null
        }

        if (targetPhysId != null) {
            return CameraSelector.Builder()
                .addCameraFilter { infos ->
                    infos.filter { Camera2CameraInfo.from(it).cameraId == targetPhysId }
                }
                .build()
        }

        return CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()
    }

    private fun bindCurrentMode() {
        val provider = cameraProvider ?: return
        if (isRecording) stopVideoRecording()

        val finalSelector = buildCameraSelector()
        val previewBuilder = Preview.Builder()
        val previewExt = Camera2Interop.Extender(previewBuilder)

        previewExt.setCaptureRequestOption(
            CaptureRequest.CONTROL_AF_MODE,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        )
        if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            previewExt.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }
        if (isVideoMode) {
            previewExt.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(selectedFps, selectedFps)
            )
            val stabMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            } else {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            }
            previewExt.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                stabMode
            )
        } else if (photoSubMode != PhotoSubMode.NIGHT) {
            pickSmoothPreviewFpsRange()?.let { fpsRange ->
                previewExt.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    fpsRange
                )
            }
        }

        val preview = previewBuilder.build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }

        try {
            provider.unbindAll()

            if (isVideoMode) {
                imageCapture = null
                val qualities = if (use4kVideo) {
                    listOf(Quality.UHD, Quality.FHD, Quality.HD)
                } else {
                    listOf(Quality.FHD, Quality.HD)
                }
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.fromOrderedList(qualities))
                    .build()

                val mirrorSetting = if (frontMirrorEnabled) {
                    MirrorMode.MIRROR_MODE_ON_FRONT_ONLY
                } else {
                    MirrorMode.MIRROR_MODE_OFF
                }

                videoCapture = VideoCapture.Builder(recorder)
                    .setVideoStabilizationEnabled(true)
                    .setMirrorMode(mirrorSetting)
                    .build()

                camera = provider.bindToLifecycle(this, finalSelector, preview, videoCapture)
            } else {
                videoCapture = null
                val capMode = if (photoSubMode == PhotoSubMode.NIGHT || photoSubMode == PhotoSubMode.HDR) {
                    ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                } else {
                    ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                }
                val capBuilder = ImageCapture.Builder()
                    .setCaptureMode(capMode)
                    .setJpegQuality(97)

                val useBase12Mp = photoSubMode != PhotoSubMode.PHOTO || boundPhysicalCameraId != null
                val targetSize = findBestResolutionForTier(if (useBase12Mp) ResolutionTier.MP_12 else resolutionTier)
                if (targetSize != null) {
                    val resSelector = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                targetSize,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()
                    capBuilder.setResolutionSelector(resSelector)
                }

                val capExt = Camera2Interop.Extender(capBuilder)
                capExt.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
                capExt.setCaptureRequestOption(
                    CaptureRequest.EDGE_MODE,
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY
                )
                capExt.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                )
                capExt.setCaptureRequestOption(
                    CaptureRequest.SHADING_MODE,
                    CaptureRequest.SHADING_MODE_HIGH_QUALITY
                )
                capExt.setCaptureRequestOption(
                    CaptureRequest.HOT_PIXEL_MODE,
                    CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY
                )
                capExt.setCaptureRequestOption(
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    capExt.setCaptureRequestOption(
                        CaptureRequest.DISTORTION_CORRECTION_MODE,
                        CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY
                    )
                }
                if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                    capExt.setCaptureRequestOption(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                }

                imageCapture = capBuilder.build()
                camera = provider.bindToLifecycle(this, finalSelector, preview, imageCapture)
            }

            syncHardwareCapabilities()
            if (boundPhysicalCameraId == null) {
                applyLogicalZoomInstant(selectedZoom)
            }
            updateMotionSensorState()
            refreshVisualState()
        } catch (e: Exception) {
            Log.e(TAG, "Kamera baglama hatasi", e)
            if (boundPhysicalCameraId != null) {
                boundPhysicalCameraId = null
                bindCurrentMode()
            } else {
                statusText.text = "Mod başlatılamadı"
            }
        }
    }

    private fun syncHardwareCapabilities() {
        val cam = camera ?: return
        val expState = cam.cameraInfo.exposureState
        if (expState.isExposureCompensationSupported) {
            evRowContainer.visibility = View.VISIBLE
            val range = expState.exposureCompensationRange
            evSeekBar.max = (range.upper - range.lower).coerceAtLeast(1)
            val currentIdx = expState.exposureCompensationIndex
            evSeekBar.progress = (currentIdx - range.lower).coerceIn(0, evSeekBar.max)
            val evVal = currentIdx * expState.exposureCompensationStep.toFloat()
            val sign = if (evVal >= 0f) "+" else ""
            evValueText.text = String.format(Locale.US, "%s%.1f EV", sign, evVal)
        } else {
            evRowContainer.visibility = View.GONE
        }

        val engineTag = when {
            isVideoMode -> "${if (use4kVideo) "4K" else "1080p"} ${selectedFps}fps • OIS+EIS"
            photoSubMode == PhotoSubMode.NIGHT -> "Gece • Rust HDR+ 5-Kare"
            photoSubMode == PhotoSubMode.HDR -> "HDR • Rust 3-Kare Dinamik Aralık"
            photoSubMode == PhotoSubMode.PORTRAIT -> "Portre • Rust Anatomik Bokeh"
            selectedZoom >= 1.8f -> "Fotoğraf • ${String.format(Locale.US, "%.0fx", selectedZoom)} Optik Füzyon"
            else -> "Fotoğraf • ${resolutionTier.label} HDR"
        }
        statusText.text = engineTag
    }

    /**
     * Lens geçişi (.6x • 1x • 2x • 3x • 5x):
     * - Fiziksel 3x/5x kamera ID'si erişilebilirse doğrudan o donanım sensörüne geçer (sıfır dijital kırpma!).
     * - Aksi halde mantıksal kamerada optik eşiği geçip (3.05x / 5.05x) anında net AF odaklaması tetikler.
     */
    private fun selectOpticalLens(requestedZoom: Float, animateChip: Boolean = true) {
        val desiredPhysId = if (!isVideoMode && lensFacing == CameraSelector.LENS_FACING_BACK) {
            when {
                abs(requestedZoom - 3.0f) < 0.2f -> physicalBackLensIds[3.0f]
                abs(requestedZoom - 5.0f) < 0.2f -> physicalBackLensIds[5.0f]
                else -> null
            }
        } else {
            null
        }

        selectedZoom = requestedZoom
        if (desiredPhysId != boundPhysicalCameraId) {
            boundPhysicalCameraId = desiredPhysId
            bindCurrentMode()
        } else if (boundPhysicalCameraId == null) {
            applyLogicalZoomInstant(requestedZoom)
            syncHardwareCapabilities()
        }

        refreshLensChips()
        if (animateChip) {
            lensButtons.entries.firstOrNull { (z, _) ->
                if (z < 0.85f) selectedZoom < 0.85f else abs(z - selectedZoom) < 0.35f
            }?.value?.let { chip ->
                chip.scaleX = 0.86f
                chip.scaleY = 0.86f
                chip.animate().scaleX(1f).scaleY(1f).setDuration(130L).start()
            }
        }

        // 1x sonrası lens geçişlerinde lensin anında keskin kilitlenmesi için kısa merkez AF tetikle
        if (requestedZoom > 1.2f) {
            mainHandler.postDelayed({ triggerSilentCenterFocus() }, 160L)
        }
    }

    private fun applyLogicalZoomInstant(requestedZoom: Float) {
        val cam = camera ?: return
        val zState = cam.cameraInfo.zoomState.value
        val minZ = zState?.minZoomRatio ?: 0.6f
        val maxZ = zState?.maxZoomRatio ?: 10.0f

        val opticalTarget = when {
            requestedZoom < 0.85f -> minZ.coerceAtMost(1.0f)
            abs(requestedZoom - 2.0f) < 0.12f -> 2.0f.coerceIn(minZ, maxZ)
            abs(requestedZoom - 3.0f) < 0.12f -> 3.05f.coerceIn(minZ, maxZ)
            abs(requestedZoom - 5.0f) < 0.12f -> 5.05f.coerceIn(minZ, maxZ)
            else -> requestedZoom.coerceIn(minZ, maxZ)
        }
        cam.cameraControl.setZoomRatio(opticalTarget)
    }

    private fun triggerSilentCenterFocus() {
        val cam = camera ?: return
        val w = previewView.width
        val h = previewView.height
        if (w <= 0 || h <= 0) return
        val pt = previewView.meteringPointFactory.createPoint(w * 0.5f, h * 0.5f)
        val action = FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    private fun handleTapToFocus(x: Float, y: Float) {
        val cam = camera ?: return
        val w = viewfinderContainer.width.coerceAtLeast(1)
        val h = viewfinderContainer.height.coerceAtLeast(1)
        lastFocusNormX = (x / w.toFloat()).coerceIn(0.10f, 0.90f)
        lastFocusNormY = (y / h.toFloat()).coerceIn(0.10f, 0.90f)
        hasUserTapFocus = true

        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        ).setAutoCancelDuration(5, TimeUnit.SECONDS).build()
        cam.cameraControl.startFocusAndMetering(action)
        showFocusRing(x, y)
    }

    private fun showFocusRing(x: Float, y: Float) {
        val size = M3eTheme.dp(this, 64)
        val lp = focusRing.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = (x - size / 2f).toInt().coerceIn(0, (viewfinderContainer.width - size).coerceAtLeast(0))
        lp.topMargin = (y - size / 2f).toInt().coerceIn(0, (viewfinderContainer.height - size).coerceAtLeast(0))
        focusRing.layoutParams = lp
        focusRing.visibility = View.VISIBLE
        focusRing.scaleX = 1.22f
        focusRing.scaleY = 1.22f
        focusRing.alpha = 1f
        focusRing.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(150L)
            .withEndAction {
                focusRing.animate()
                    .alpha(0f)
                    .setStartDelay(850L)
                    .setDuration(240L)
                    .withEndAction { focusRing.visibility = View.GONE }
                    .start()
            }
            .start()
    }

    private fun switchToRawIspMode() {
        if (isRecording) stopVideoRecording()
        motionMonitor.stop()
        cameraProvider?.unbindAll()
        startActivity(Intent(this, NaturalRawCameraActivity::class.java))
        M3eTheme.disableTransition(this)
        finish()
    }

    private fun onShutterPressed() {
        if (isVideoMode) {
            if (isRecording) stopVideoRecording() else startVideoRecording()
        } else {
            when (photoSubMode) {
                PhotoSubMode.NIGHT -> captureBracketedRustFusion(
                    evSchedule = listOf(-1.6f, -1.6f, -0.2f, -0.2f, -0.2f),
                    rustMode = RustComputationalBridge.MODE_NIGHT_HDR,
                    prefix = "S25U_NIGHT",
                    uiTitle = "Gece Modu",
                    useGyroWait = true
                )
                PhotoSubMode.HDR -> captureBracketedRustFusion(
                    evSchedule = listOf(-1.8f, 0.0f, 1.1f),
                    rustMode = RustComputationalBridge.MODE_DAY_HDR,
                    prefix = "S25U_HDR",
                    uiTitle = "HDR+",
                    useGyroWait = false
                )
                PhotoSubMode.PORTRAIT -> captureRustPortraitPhoto()
                PhotoSubMode.PHOTO -> capturePhotoWithDynamicRangeAndTelephoto()
            }
        }
    }

    private fun saveJpegBytesToGallery(jpegBytes: ByteArray, filename: String, label: String) {
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { it.write(jpegBytes) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                contentResolver.update(uri, done, null, null)
            }
            M3eLaunchGuard.lastCapturedUri = uri
            M3eLaunchGuard.lastCapturedIsVideo = false
        }
        runOnUiThread {
            isCapturingPhoto = false
            shutterRing.stopAndHide()
            shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
            statusText.text = "Kaydedildi • $label"
            M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
        }
    }

    private fun decodeOrientedBitmap(image: ImageProxy): Bitmap {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        val rot = image.imageInfo.rotationDegrees
        image.close()

        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val needFlip = (lensFacing == CameraSelector.LENS_FACING_FRONT && frontMirrorEnabled)
        if (rot != 0 || needFlip) {
            val m = Matrix()
            if (rot != 0) m.postRotate(rot.toFloat())
            if (needFlip) m.postScale(-1f, 1f, bmp.width / 2f, bmp.height / 2f)
            val transformed = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (transformed != bmp) bmp.recycle()
            bmp = transformed
        }
        return bmp
    }

    /**
     * Fotoğraf Modu:
     * - 1x üstü lenslerde (2x/3x/5x) 2-kare Rust hizalamalı optik füzyon -> yüksek ISO grenini ve dijital
     *   yumuşaklığı yok edip cam gibi keskinlik ve geniş dinamik aralık verir.
     * - 0.6x / 1x (12MP): Hızlı Rust Dinamik Aralık + Kenar Netliği optimizasyonu uygular.
     * - 50MP / 200MP: Doğrudan yüksek çözünürlüklü donanım kaydı.
     */
    private fun capturePhotoWithDynamicRangeAndTelephoto() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return

        val isTelephoto = (lensFacing == CameraSelector.LENS_FACING_BACK && selectedZoom >= 1.8f && resolutionTier == ResolutionTier.MP_12)
        if (isTelephoto && RustComputationalBridge.isNativeReady) {
            // 1x sonrası zoomlarda 2 kare (-0.5 EV + 0.0 EV) hizalamalı gürültüsüz optik füzyon!
            captureBracketedRustFusion(
                evSchedule = listOf(-0.4f, 0.0f),
                rustMode = RustComputationalBridge.MODE_TELEPHOTO_CLARITY,
                prefix = "S25U_TELE_${String.format(Locale.US, "%.0fx", selectedZoom)}",
                uiTitle = "${String.format(Locale.US, "%.0fx", selectedZoom)} Optik Net",
                useGyroWait = false
            )
            return
        }

        if (resolutionTier == ResolutionTier.MP_12 && RustComputationalBridge.isNativeReady) {
            isCapturingPhoto = true
            shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()
            shutterRing.startProcessingSpin()
            statusText.text = "Dinamik Aralık İşleniyor..."

            cap.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val bmp = decodeOrientedBitmap(image)
                        processingExecutor.execute {
                            try {
                                val w = bmp.width
                                val h = bmp.height
                                val directBuf = ByteBuffer.allocateDirect(w * h * 4)
                                bmp.copyPixelsToBuffer(directBuf)
                                directBuf.rewind()
                                RustComputationalBridge.enhanceTelephotoInPlace(directBuf, w, h, 0.58f)
                                directBuf.rewind()
                                bmp.copyPixelsFromBuffer(directBuf)
                                val baos = ByteArrayOutputStream()
                                bmp.compress(Bitmap.CompressFormat.JPEG, 97, baos)
                                bmp.recycle()
                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                saveJpegBytesToGallery(baos.toByteArray(), "S25U_PHOTO_$ts.jpg", "Fotoğraf HDR")
                            } catch (e: Exception) {
                                bmp.recycle()
                                runOnUiThread {
                                    isCapturingPhoto = false
                                    shutterRing.stopAndHide()
                                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                                }
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        isCapturingPhoto = false
                        shutterRing.stopAndHide()
                        shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    }
                }
            )
            return
        }

        // 50MP / 200MP doğrudan yüksek çözünürlüklü donanım kaydı
        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "S25U_${resolutionTier.label}_$ts.jpg"
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
            }
        }
        val meta = ImageCapture.Metadata().apply {
            isReversedHorizontal = (lensFacing == CameraSelector.LENS_FACING_FRONT && frontMirrorEnabled)
        }
        val opts = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            cv
        ).setMetadata(meta).build()

        cap.takePicture(
            opts,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    isCapturingPhoto = false
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                    output.savedUri?.let {
                        M3eLaunchGuard.lastCapturedUri = it
                        M3eLaunchGuard.lastCapturedIsVideo = false
                    }
                    statusText.text = "Kaydedildi • ${resolutionTier.label}"
                    M3eTheme.loadLatestMediaThumbnail(this@HardwareAutoCameraActivity, galleryThumbView, galleryVideoBadge)
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturingPhoto = false
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                    Toast.makeText(this@HardwareAutoCameraActivity, "Hata: ${exception.message}", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    /**
     * Ortak EV-Bracketed Rust Lineer HDR+ Füzyon Motoru:
     * - Gece Modu: 2x (-1.6 EV parlama korumalı) + 3x (-0.2 EV gölge detaylı) -> Sıfır parlama, doğal renkler!
     * - HDR Modu: -1.8 EV + 0.0 EV + +1.1 EV -> Geniş dinamik aralık!
     * - Telefoto 2x/3x/5x: -0.4 EV + 0.0 EV -> Gürültüsüz, cam gibi optik keskinlik!
     */
    private fun captureBracketedRustFusion(
        evSchedule: List<Float>,
        rustMode: Int,
        prefix: String,
        uiTitle: String,
        useGyroWait: Boolean
    ) {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        val cam = camera ?: return
        if (!RustComputationalBridge.isNativeReady) return

        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90L).start()
        shutterRing.startCaptureProgress()

        val expState = cam.cameraInfo.exposureState
        val evSupported = expState.isExposureCompensationSupported
        val originalEvIdx = if (evSupported) expState.exposureCompensationIndex else 0
        val evStep = if (evSupported) expState.exposureCompensationStep.toFloat().coerceAtLeast(0.05f) else 0.1f
        val evRange = if (evSupported) expState.exposureCompensationRange else Range(0, 0)

        val totalFrames = evSchedule.size
        val capturedCount = AtomicInteger(0)
        var sessionHandle = 0L
        var sessionW = 0
        var sessionH = 0
        var reusableBuf: ByteBuffer? = null
        var lastAppliedIdx = originalEvIdx

        fun restoreExposure() {
            if (evSupported) {
                camera?.cameraControl?.setExposureCompensationIndex(originalEvIdx)
            }
        }

        fun abortAndReset(msg: String) {
            restoreExposure()
            processingExecutor.execute {
                if (sessionHandle != 0L) {
                    RustComputationalBridge.nightAbortSession(sessionHandle)
                    sessionHandle = 0L
                }
            }
            runOnUiThread {
                isCapturingPhoto = false
                shutterRing.stopAndHide()
                shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                statusText.text = msg
            }
        }

        fun captureStep(stepIndex: Int) {
            val desiredEvOffset = evSchedule[stepIndex]
            val targetIdx = if (evSupported) {
                (originalEvIdx + (desiredEvOffset / evStep).roundToInt())
                    .coerceIn(evRange.lower, evRange.upper)
            } else {
                0
            }
            val actualEvOffset = if (evSupported) (targetIdx - originalEvIdx) * evStep else 0f

            fun fireFrameNow() {
                val gyroDelay = if (useGyroWait && motionMonitor.stabilityScore < 0.50f) 100L else 0L
                mainHandler.postDelayed({
                    val frameStability = if (useGyroWait) motionMonitor.stabilityScore else 1.0f
                    cap.takePicture(
                        ContextCompat.getMainExecutor(this),
                        object : ImageCapture.OnImageCapturedCallback() {
                            override fun onCaptureSuccess(image: ImageProxy) {
                                val doneIdx = capturedCount.incrementAndGet()
                                shutterRing.updateCaptureProgress(doneIdx.toFloat() / totalFrames.toFloat())
                                statusText.text = "$uiTitle • ($doneIdx/$totalFrames)"

                                val bmp = decodeOrientedBitmap(image)
                                processingExecutor.execute {
                                    try {
                                        if (sessionHandle == 0L) {
                                            sessionW = bmp.width
                                            sessionH = bmp.height
                                            sessionHandle = RustComputationalBridge.nightCreateSession(sessionW, sessionH)
                                            reusableBuf = ByteBuffer.allocateDirect(sessionW * sessionH * 4)
                                        }

                                        val workingBmp = if (bmp.width == sessionW && bmp.height == sessionH) {
                                            bmp
                                        } else {
                                            Bitmap.createScaledBitmap(bmp, sessionW, sessionH, true)
                                        }

                                        val buf = reusableBuf!!
                                        buf.rewind()
                                        workingBmp.copyPixelsToBuffer(buf)
                                        buf.rewind()
                                        if (workingBmp != bmp) workingBmp.recycle()
                                        bmp.recycle()

                                        RustComputationalBridge.nightAddFrame(
                                            sessionHandle,
                                            buf,
                                            frameStability,
                                            actualEvOffset
                                        )

                                        if (doneIdx >= totalFrames) {
                                            runOnUiThread {
                                                restoreExposure()
                                                shutterRing.startProcessingSpin()
                                                statusText.text = "Rust HDR+ İşleniyor..."
                                            }
                                            buf.rewind()
                                            val ok = RustComputationalBridge.nightFinalizeAndFree(
                                                sessionHandle,
                                                buf,
                                                rustMode
                                            )
                                            sessionHandle = 0L
                                            if (ok) {
                                                buf.rewind()
                                                val outBmp = Bitmap.createBitmap(sessionW, sessionH, Bitmap.Config.ARGB_8888)
                                                outBmp.copyPixelsFromBuffer(buf)
                                                val baos = ByteArrayOutputStream()
                                                outBmp.compress(Bitmap.CompressFormat.JPEG, 96, baos)
                                                outBmp.recycle()
                                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                                saveJpegBytesToGallery(baos.toByteArray(), "${prefix}_$ts.jpg", uiTitle)
                                            } else {
                                                abortAndReset("$uiTitle işleme hatası")
                                            }
                                        }
                                    } catch (e: Exception) {
                                        bmp.recycle()
                                        Log.e(TAG, "Rust fusion hatasi", e)
                                        abortAndReset("$uiTitle hatası")
                                    }
                                }

                                if (doneIdx < totalFrames) {
                                    captureStep(doneIdx)
                                }
                            }

                            override fun onError(exception: ImageCaptureException) {
                                abortAndReset("$uiTitle çekimi kesildi")
                            }
                        }
                    )
                }, gyroDelay)
            }

            if (evSupported && targetIdx != lastAppliedIdx) {
                lastAppliedIdx = targetIdx
                val future = cam.cameraControl.setExposureCompensationIndex(targetIdx)
                future.addListener(
                    { mainHandler.postDelayed({ fireFrameNow() }, 135L) },
                    ContextCompat.getMainExecutor(this)
                )
            } else {
                fireFrameNow()
            }
        }

        statusText.text = "$uiTitle • Sabit Tutun (0/$totalFrames)"
        captureStep(0)
    }

    /**
     * Stabil Anatomik Portre Modu (v2.0):
     * - Yüzü bulduğunda göz mesafesini (eyeDistPx) doğrudan Rust'a aktarır; Rust baş tepesinin üstünü
     *   kesin arka plan, boyun+omuz+gövde+kolları ise kesin ön plan olarak Guided Filter ile ayırır.
     * - Yüzün ve ön planın dinamik aralığını da temizleyip doğal tonlu cam gibi portre üretir.
     */
    private fun captureRustPortraitPhoto() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90L).start()
        shutterRing.startProcessingSpin()
        statusText.text = "Portre • Rust Anatomik Bokeh..."

        cap.takePicture(
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bmp = decodeOrientedBitmap(image)
                    processingExecutor.execute {
                        try {
                            val w = bmp.width
                            val h = bmp.height

                            val detW = (min(w, 640) / 2) * 2
                            val detH = max(2, (detW * h) / w)
                            val detBmp = Bitmap.createScaledBitmap(bmp, detW, detH, true)
                                .copy(Bitmap.Config.RGB_565, false)
                            val faces = arrayOfNulls<FaceDetector.Face>(3)
                            val count = FaceDetector(detW, detH, 3).findFaces(detBmp, faces)
                            detBmp.recycle()

                            var hasFace = false
                            var eyeDistPx = w * 0.10f
                            var focusCx = if (hasUserTapFocus) w * lastFocusNormX else w * 0.5f
                            var focusCy = if (hasUserTapFocus) h * lastFocusNormY else h * 0.45f
                            var focusRx = w * 0.28f
                            var focusRy = h * 0.34f

                            // En yüksek güven skorlu ve en büyük yüzü seç
                            var bestFace: FaceDetector.Face? = null
                            var bestScore = -1f
                            for (i in 0 until count) {
                                val f = faces[i] ?: continue
                                val sc = f.confidence() * f.eyesDistance()
                                if (sc > bestScore) {
                                    bestScore = sc
                                    bestFace = f
                                }
                            }

                            if (bestFace != null && bestFace.confidence() >= 0.32f) {
                                val mid = PointF()
                                bestFace.getMidPoint(mid)
                                val sx = w.toFloat() / detW.toFloat()
                                val sy = h.toFloat() / detH.toFloat()
                                hasFace = true
                                focusCx = mid.x * sx
                                focusCy = mid.y * sy // Gözler arası tam orta nokta!
                                eyeDistPx = (bestFace.eyesDistance() * sx).coerceIn(w * 0.05f, w * 0.32f)
                                focusRx = eyeDistPx * 1.3f
                                focusRy = eyeDistPx * 1.55f
                            }

                            if (RustComputationalBridge.isNativeReady) {
                                val directBuf = ByteBuffer.allocateDirect(w * h * 4)
                                bmp.copyPixelsToBuffer(directBuf)
                                directBuf.rewind()
                                // 1) Önce dinamik aralık ve cilt/detay netliğini optimize et
                                RustComputationalBridge.enhanceTelephotoInPlace(directBuf, w, h, 0.45f)
                                directBuf.rewind()
                                // 2) Anatomik Guided-Filter Halo'suz Optik Bokeh uygula
                                RustComputationalBridge.portraitBokehInPlace(
                                    directBuf,
                                    w,
                                    h,
                                    focusCx,
                                    focusCy,
                                    focusRx,
                                    focusRy,
                                    hasFace,
                                    eyeDistPx,
                                    0.74f
                                )
                                directBuf.rewind()
                                bmp.copyPixelsFromBuffer(directBuf)
                            }

                            val baos = ByteArrayOutputStream()
                            bmp.compress(Bitmap.CompressFormat.JPEG, 96, baos)
                            bmp.recycle()
                            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                            saveJpegBytesToGallery(baos.toByteArray(), "S25U_PORTRAIT_$ts.jpg", "Portre")
                        } catch (e: Exception) {
                            bmp.recycle()
                            Log.e(TAG, "Rust portre hatasi", e)
                            runOnUiThread {
                                isCapturingPhoto = false
                                shutterRing.stopAndHide()
                                shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                                statusText.text = "Portre hatası"
                            }
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturingPhoto = false
                    shutterRing.stopAndHide()
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    statusText.text = "Portre çekim hatası"
                }
            }
        )
    }

    @SuppressLint("MissingPermission")
    private fun startVideoRecording() {
        val vc = videoCapture ?: return
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val resTag = if (use4kVideo) "4K" else "1080p"
        val filename = "S25U_VID_${resTag}_${selectedFps}FPS_$ts.mp4"
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
            }
        }
        val opts = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(cv).build()

        var pending = vc.output.prepareRecording(this, opts)
        if (hasAudioPermission()) pending = pending.withAudioEnabled()

        activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    isRecording = true
                    recStartMs = System.currentTimeMillis()
                    recTimerBadge.visibility = View.VISIBLE
                    recTimerBadge.text = "● 00:00"
                    mainHandler.post(recTimerRunnable)
                    refreshShutterVisual()
                }
                is VideoRecordEvent.Finalize -> {
                    isRecording = false
                    mainHandler.removeCallbacks(recTimerRunnable)
                    recTimerBadge.visibility = View.GONE
                    refreshShutterVisual()
                    if (!event.hasError()) {
                        M3eLaunchGuard.lastCapturedUri = event.outputResults.outputUri
                        M3eLaunchGuard.lastCapturedIsVideo = true
                        statusText.text = "Video kaydedildi • $resTag ${selectedFps}fps"
                        M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
                    } else {
                        Toast.makeText(this, "Video hatası (kod: ${event.error})", Toast.LENGTH_SHORT).show()
                    }
                    activeRecording = null
                }
            }
        }
    }

    private fun stopVideoRecording() {
        activeRecording?.stop()
        activeRecording = null
    }

    private fun refreshVisualState() {
        topMpBadge.text = if (isVideoMode) {
            if (use4kVideo) "4K" else "HD"
        } else {
            resolutionTier.label
        }
        topMpBadge.setTextColor(
            if (!isVideoMode && resolutionTier != ResolutionTier.MP_12) M3eTheme.ON_RAW_ACCENT else Color.BLACK
        )
        topMpBadge.background = M3eTheme.roundedRect(
            this,
            if (!isVideoMode && resolutionTier != ResolutionTier.MP_12) M3eTheme.RAW_ACCENT else Color.WHITE,
            7
        )

        topNightIcon.visibility = if (!isVideoMode && photoSubMode == PhotoSubMode.NIGHT) View.VISIBLE else View.INVISIBLE

        proDrawerCard.visibility = if (isProDrawerOpen) View.VISIBLE else View.GONE
        videoDrawerRow.visibility = if (isVideoMode) View.VISIBLE else View.GONE
        drawerMirrorChip.visibility = if (lensFacing == CameraSelector.LENS_FACING_FRONT) View.VISIBLE else View.GONE
        lensPillBar.visibility = if (lensFacing == CameraSelector.LENS_FACING_BACK) View.VISIBLE else View.GONE

        if (isProDrawerOpen) {
            tuneToggleBtn.background = M3eTheme.circle(this, M3eTheme.PRIMARY_CONTAINER)
            tuneToggleIcon.setImageDrawable(M3eIcons.tuneSettings(this, M3eTheme.ON_PRIMARY_CONTAINER, 20))
        } else {
            tuneToggleBtn.background = M3eTheme.circle(this, M3eTheme.SURFACE_DARK)
            tuneToggleIcon.setImageDrawable(M3eIcons.tuneSettings(this, M3eTheme.TEXT_PRIMARY, 20))
        }

        if (!isVideoMode) {
            photoSwitchTab.background = M3eTheme.roundedRect(this, M3eTheme.SWITCH_ACTIVE, 19)
            photoSwitchIcon.setImageDrawable(M3eIcons.cameraPhoto(this, M3eTheme.ON_SWITCH_ACTIVE, 19))
            videoSwitchTab.background = null
            videoSwitchIcon.setImageDrawable(M3eIcons.videoCam(this, M3eTheme.TEXT_PRIMARY, 19))
        } else {
            photoSwitchTab.background = null
            photoSwitchIcon.setImageDrawable(M3eIcons.cameraPhoto(this, M3eTheme.TEXT_PRIMARY, 19))
            videoSwitchTab.background = M3eTheme.roundedRect(this, M3eTheme.SWITCH_ACTIVE, 19)
            videoSwitchIcon.setImageDrawable(M3eIcons.videoCam(this, M3eTheme.ON_SWITCH_ACTIVE, 19))
        }

        if (isVideoMode) {
            rightQuickIcon.visibility = View.GONE
            rightQuickText.text = if (use4kVideo) "4K • ${selectedFps}" else "FHD • ${selectedFps}"
        } else {
            rightQuickIcon.visibility = View.VISIBLE
            val nightOn = (photoSubMode == PhotoSubMode.NIGHT)
            rightQuickIcon.setImageDrawable(
                M3eIcons.crescentMoon(
                    this,
                    if (nightOn) M3eTheme.PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY,
                    16
                )
            )
            rightQuickText.text = if (nightOn) "Açık" else "Oto"
        }

        refreshDrawerChips()
        syncModeCarouselInPlace()
        refreshLensChips()
        refreshShutterVisual()
    }

    private fun refreshDrawerChips() {
        drawerMirrorChip.text = if (frontMirrorEnabled) "Ayna: Açık (Foto/Video)" else "Ayna: Kapalı (Foto/Video)"
        drawerMirrorChip.setTextColor(if (frontMirrorEnabled) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY)
        drawerMirrorChip.background = M3eTheme.roundedRect(
            this,
            if (frontMirrorEnabled) M3eTheme.PRIMARY_CONTAINER else M3eTheme.SURFACE_DARK,
            15
        )

        drawerResChip.text = if (use4kVideo) "4K UHD" else "1080p FHD"
        drawerResChip.setTextColor(M3eTheme.ON_PRIMARY_CONTAINER)
        drawerResChip.background = M3eTheme.roundedRect(this, M3eTheme.PRIMARY_CONTAINER, 15)

        drawerFpsChips.forEach { (fps, tv) ->
            val active = (fps == selectedFps)
            tv.setTextColor(if (active) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY)
            tv.background = M3eTheme.roundedRect(
                this,
                if (active) M3eTheme.PRIMARY_CONTAINER else M3eTheme.SURFACE_DARK,
                15
            )
        }
    }

    private fun refreshLensChips() {
        lensButtons.forEach { (z, tv) ->
            val active = when {
                z < 0.85f -> selectedZoom < 0.85f
                z < 1.5f -> selectedZoom in 0.85f..1.55f
                z < 2.5f -> selectedZoom in 1.55f..2.55f
                z < 4.0f -> selectedZoom in 2.55f..4.10f
                else -> selectedZoom >= 4.10f
            }
            val baseLabel = when {
                z < 0.85f -> if (active) ".6×" else ".6"
                z < 1.5f -> if (active) "1×" else "1"
                z < 2.5f -> if (active) "2×" else "2"
                z < 4.0f -> if (active) "3×" else "3"
                else -> if (active) "5×" else "5"
            }
            tv.text = baseLabel
            if (active) {
                tv.setTextColor(M3eTheme.ON_PRIMARY_CONTAINER)
                tv.typeface = Typeface.DEFAULT_BOLD
                tv.background = M3eTheme.circle(this, M3eTheme.PRIMARY_CONTAINER)
            } else {
                tv.setTextColor(M3eTheme.TEXT_PRIMARY)
                tv.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                tv.background = null
            }
        }
    }

    private fun refreshShutterVisual() {
        if (isVideoMode) {
            shutterIcon.visibility = View.GONE
            if (isRecording) {
                shutterInner.layoutParams = FrameLayout.LayoutParams(
                    M3eTheme.dp(this, 26),
                    M3eTheme.dp(this, 26),
                    Gravity.CENTER
                )
                shutterInner.background = M3eTheme.roundedRect(this, M3eTheme.VIDEO_RED, 7)
            } else {
                shutterInner.layoutParams = FrameLayout.LayoutParams(
                    M3eTheme.dp(this, 60),
                    M3eTheme.dp(this, 60),
                    Gravity.CENTER
                )
                shutterInner.background = M3eTheme.circle(this, M3eTheme.VIDEO_RED)
            }
        } else {
            shutterInner.layoutParams = FrameLayout.LayoutParams(
                M3eTheme.dp(this, 60),
                M3eTheme.dp(this, 60),
                Gravity.CENTER
            )
            shutterInner.background = M3eTheme.circle(this, Color.WHITE)
            if (photoSubMode == PhotoSubMode.NIGHT) {
                shutterIcon.visibility = View.VISIBLE
                shutterIcon.setImageDrawable(M3eIcons.crescentMoon(this, Color.parseColor("#185E9C"), 22))
            } else {
                shutterIcon.visibility = View.GONE
            }
        }
    }

    private fun syncModeCarouselInPlace() {
        if (carouselBuiltForVideo != isVideoMode) {
            carouselBuiltForVideo = isVideoMode
            modeCarouselRow.removeAllViews()
            photoModeChips.clear()
            videoFpsChips.clear()

            if (!isVideoMode) {
                fun makeChip(label: String, onClick: () -> Unit): TextView {
                    val tv = TextView(this).apply {
                        text = label
                        textSize = 13f
                        gravity = Gravity.CENTER
                        setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0)
                        setOnClickListener { onClick() }
                    }
                    modeCarouselRow.addView(
                        tv,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 34)).apply {
                            marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 3)
                            marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 3)
                        }
                    )
                    return tv
                }

                photoModeChips[PhotoSubMode.PORTRAIT] = makeChip(PhotoSubMode.PORTRAIT.label) {
                    if (photoSubMode != PhotoSubMode.PORTRAIT) {
                        photoSubMode = PhotoSubMode.PORTRAIT
                        bindCurrentMode()
                    }
                }
                photoModeChips[PhotoSubMode.PHOTO] = makeChip(PhotoSubMode.PHOTO.label) {
                    if (photoSubMode != PhotoSubMode.PHOTO) {
                        photoSubMode = PhotoSubMode.PHOTO
                        bindCurrentMode()
                    }
                }
                photoModeChips[PhotoSubMode.NIGHT] = makeChip(PhotoSubMode.NIGHT.label) {
                    if (photoSubMode != PhotoSubMode.NIGHT) {
                        photoSubMode = PhotoSubMode.NIGHT
                        bindCurrentMode()
                    }
                }
                makeChip("RAW ISP") { switchToRawIspMode() }.apply {
                    setTextColor(M3eTheme.TEXT_PRIMARY)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                }
                photoModeChips[PhotoSubMode.HDR] = makeChip(PhotoSubMode.HDR.label) {
                    if (photoSubMode != PhotoSubMode.HDR) {
                        photoSubMode = PhotoSubMode.HDR
                        bindCurrentMode()
                    }
                }
            } else {
                listOf(24, 30, 60).forEach { fps ->
                    val tv = TextView(this).apply {
                        text = "$fps FPS"
                        textSize = 13f
                        gravity = Gravity.CENTER
                        setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0)
                        setOnClickListener {
                            if (selectedFps != fps) {
                                selectedFps = fps
                                bindCurrentMode()
                            }
                        }
                    }
                    videoFpsChips[fps] = tv
                    modeCarouselRow.addView(
                        tv,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 34)).apply {
                            marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 4)
                            marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 4)
                        }
                    )
                }
            }
        }

        if (!isVideoMode) {
            photoModeChips.forEach { (mode, tv) ->
                val active = (mode == photoSubMode)
                tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                tv.setTextColor(if (active) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY)
                tv.background = if (active) M3eTheme.roundedRect(this, M3eTheme.PRIMARY_CONTAINER, 17) else null
            }
        } else {
            videoFpsChips.forEach { (fps, tv) ->
                val active = (fps == selectedFps)
                tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                tv.setTextColor(if (active) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY)
                tv.background = if (active) M3eTheme.roundedRect(this, M3eTheme.PRIMARY_CONTAINER, 17) else null
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildMaterialExpressiveUi(): View {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(M3eTheme.BG_PURE_BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // ==================== 1. ÜST ÇUBUK ====================
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 18), M3eTheme.dp(this@HardwareAutoCameraActivity, 8), M3eTheme.dp(this@HardwareAutoCameraActivity, 18), M3eTheme.dp(this@HardwareAutoCameraActivity, 8))
        }

        topMpBadge = TextView(this).apply {
            text = "12MP"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
            minWidth = M3eTheme.dp(this@HardwareAutoCameraActivity, 44)
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 8), M3eTheme.dp(this@HardwareAutoCameraActivity, 4), M3eTheme.dp(this@HardwareAutoCameraActivity, 8), M3eTheme.dp(this@HardwareAutoCameraActivity, 4))
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, Color.WHITE, 7)
            setOnClickListener {
                if (isVideoMode) {
                    use4kVideo = !use4kVideo
                    bindCurrentMode()
                } else {
                    resolutionTier = when (resolutionTier) {
                        ResolutionTier.MP_12 -> ResolutionTier.MP_50
                        ResolutionTier.MP_50 -> ResolutionTier.MP_200
                        ResolutionTier.MP_200 -> ResolutionTier.MP_12
                    }
                    Toast.makeText(
                        this@HardwareAutoCameraActivity,
                        "Çözünürlük: ${resolutionTier.label}",
                        Toast.LENGTH_SHORT
                    ).show()
                    bindCurrentMode()
                }
            }
        }
        topBar.addView(topMpBadge)

        topNightIcon = ImageView(this).apply {
            setImageDrawable(M3eIcons.crescentMoon(this@HardwareAutoCameraActivity, Color.WHITE, 18))
            visibility = View.INVISIBLE
        }
        topBar.addView(
            topNightIcon,
            LinearLayout.LayoutParams(M3eTheme.dp(this, 20), M3eTheme.dp(this, 20)).apply {
                marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 12)
            }
        )

        statusText = TextView(this).apply {
            text = "Fotoğraf • 12MP HDR"
            textSize = 11.5f
            setTextColor(M3eTheme.TEXT_MUTED)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topBar.addView(statusText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val infoBtn = ImageView(this).apply {
            setImageDrawable(M3eIcons.infoBadge(this@HardwareAutoCameraActivity, Color.WHITE, 22))
            setOnClickListener {
                Toast.makeText(
                    this@HardwareAutoCameraActivity,
                    "Pro-Apex • EV-Bracketed Gece & HDR+ • Anatomik Portre • 2x/3x/5x Optik Füzyon.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        topBar.addView(infoBtn, LinearLayout.LayoutParams(M3eTheme.dp(this, 24), M3eTheme.dp(this, 24)))

        rootLayout.addView(
            topBar,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        // ==================== 2. YUVARLATILMIŞ VİZÖR ALANI ====================
        viewfinderContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B0E"))
            M3eTheme.clipRounded(this, 26)
        }

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (boundPhysicalCameraId != null) {
                        boundPhysicalCameraId = null
                        bindCurrentMode()
                        return true
                    }
                    val cam = camera ?: return false
                    val zState = cam.cameraInfo.zoomState.value ?: return false
                    val nextZoom = (zState.zoomRatio * detector.scaleFactor)
                        .coerceIn(zState.minZoomRatio, zState.maxZoomRatio)
                    selectedZoom = nextZoom
                    cam.cameraControl.setZoomRatio(nextZoom)
                    refreshLensChips()
                    return true
                }
            }
        )

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setOnTouchListener { _, event ->
                scaleDetector.onTouchEvent(event)
                if (!scaleDetector.isInProgress && event.pointerCount == 1 && event.action == MotionEvent.ACTION_UP) {
                    handleTapToFocus(event.x, event.y)
                }
                true
            }
        }
        viewfinderContainer.addView(
            previewView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        focusRing = View(this).apply {
            visibility = View.GONE
            background = M3eTheme.circle(this@HardwareAutoCameraActivity, Color.TRANSPARENT, Color.WHITE, 2)
        }
        viewfinderContainer.addView(focusRing, FrameLayout.LayoutParams(M3eTheme.dp(this, 64), M3eTheme.dp(this, 64)))

        stabilityPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_PILL_GLASS, 14, M3eTheme.STROKE_SUBTLE, 1)
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 10), M3eTheme.dp(this@HardwareAutoCameraActivity, 4), M3eTheme.dp(this@HardwareAutoCameraActivity, 10), M3eTheme.dp(this@HardwareAutoCameraActivity, 4))
            visibility = View.GONE
        }
        stabilityDot = View(this).apply {
            background = M3eTheme.circle(this@HardwareAutoCameraActivity, M3eTheme.STABILITY_GOOD)
        }
        stabilityText = TextView(this).apply {
            text = "Sabit • En İyi Netlik"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(M3eTheme.TEXT_PRIMARY)
        }
        stabilityPill.addView(
            stabilityDot,
            LinearLayout.LayoutParams(M3eTheme.dp(this, 8), M3eTheme.dp(this, 8)).apply {
                marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 6)
            }
        )
        stabilityPill.addView(stabilityText)
        viewfinderContainer.addView(
            stabilityPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = M3eTheme.dp(this@HardwareAutoCameraActivity, 12) }
        )

        recTimerBadge = TextView(this).apply {
            text = "● 00:00"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 12), M3eTheme.dp(this@HardwareAutoCameraActivity, 5), M3eTheme.dp(this@HardwareAutoCameraActivity, 12), M3eTheme.dp(this@HardwareAutoCameraActivity, 5))
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, Color.parseColor("#CCFF3B30"), 14)
            visibility = View.GONE
        }
        viewfinderContainer.addView(
            recTimerBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = M3eTheme.dp(this@HardwareAutoCameraActivity, 12) }
        )

        proDrawerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_CARD, 20, M3eTheme.STROKE_SUBTLE, 1)
            setPadding(
                M3eTheme.dp(this@HardwareAutoCameraActivity, 16),
                M3eTheme.dp(this@HardwareAutoCameraActivity, 12),
                M3eTheme.dp(this@HardwareAutoCameraActivity, 16),
                M3eTheme.dp(this@HardwareAutoCameraActivity, 12)
            )
            visibility = View.GONE
        }

        val evRefs = M3eTheme.createAlignedSliderRow(
            context = this,
            label = "EV",
            initialValue = "+0.0 EV",
            max = 20,
            progress = 10,
            activeColor = M3eTheme.PRIMARY_CONTAINER
        ) { progress, fromUser ->
            if (fromUser) {
                val cam = camera
                val state = cam?.cameraInfo?.exposureState
                if (cam != null && state != null && state.isExposureCompensationSupported) {
                    val idx = state.exposureCompensationRange.lower + progress
                    cam.cameraControl.setExposureCompensationIndex(idx)
                    val evVal = idx * state.exposureCompensationStep.toFloat()
                    val sign = if (evVal >= 0f) "+" else ""
                    evValueText.text = String.format(Locale.US, "%s%.1f EV", sign, evVal)
                }
            }
        }
        evRowContainer = evRefs.container
        evSeekBar = evRefs.seekBar
        evValueText = evRefs.valueText
        proDrawerCard.addView(evRowContainer)

        videoDrawerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, M3eTheme.dp(this@HardwareAutoCameraActivity, 8), 0, 0)
            visibility = View.GONE
        }
        listOf(24, 30, 60).forEach { fps ->
            val tv = TextView(this).apply {
                text = "${fps}fps"
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0)
                setOnClickListener {
                    if (selectedFps != fps) {
                        selectedFps = fps
                        bindCurrentMode()
                    }
                }
            }
            drawerFpsChips[fps] = tv
            videoDrawerRow.addView(
                tv,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 30)).apply {
                    marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 6)
                }
            )
        }
        drawerResChip = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0)
            setOnClickListener {
                use4kVideo = !use4kVideo
                bindCurrentMode()
            }
        }
        videoDrawerRow.addView(
            drawerResChip,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 30))
        )
        proDrawerCard.addView(videoDrawerRow)

        val extraChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, M3eTheme.dp(this@HardwareAutoCameraActivity, 8), 0, 0)
        }
        drawerMirrorChip = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 14), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 14), 0)
            setOnClickListener {
                frontMirrorEnabled = !frontMirrorEnabled
                refreshDrawerChips()
                if (isVideoMode && lensFacing == CameraSelector.LENS_FACING_FRONT) {
                    bindCurrentMode()
                }
            }
        }
        extraChipRow.addView(
            drawerMirrorChip,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 30))
        )
        proDrawerCard.addView(extraChipRow)

        viewfinderContainer.addView(
            proDrawerCard,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 14)
                marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 14)
                bottomMargin = M3eTheme.dp(this@HardwareAutoCameraActivity, 64)
            }
        )

        // Simetrik 5-Yuvalı Lens Çubuğu (.6 • 1× • 2 • 3 • 5)
        lensPillBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_PILL_GLASS, 22, M3eTheme.STROKE_SUBTLE, 1)
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 5), M3eTheme.dp(this@HardwareAutoCameraActivity, 4), M3eTheme.dp(this@HardwareAutoCameraActivity, 5), M3eTheme.dp(this@HardwareAutoCameraActivity, 4))
        }
        listOf(0.6f, 1.0f, 2.0f, 3.0f, 5.0f).forEach { z ->
            val tv = TextView(this).apply {
                textSize = 12f
                gravity = Gravity.CENTER
                setOnClickListener { selectOpticalLens(z, animateChip = true) }
            }
            lensButtons[z] = tv
            lensPillBar.addView(
                tv,
                LinearLayout.LayoutParams(M3eTheme.dp(this, 34), M3eTheme.dp(this, 34)).apply {
                    marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 2)
                    marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 2)
                }
            )
        }
        viewfinderContainer.addView(
            lensPillBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                M3eTheme.dp(this, 42),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = M3eTheme.dp(this@HardwareAutoCameraActivity, 12) }
        )

        rootLayout.addView(
            viewfinderContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 4)
                marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 4)
            }
        )

        // ==================== 3. ALT KONTROL PANELİ ====================
        bottomDeck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(M3eTheme.BG_PURE_BLACK)
            setPadding(0, M3eTheme.dp(this@HardwareAutoCameraActivity, 14), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 12))
        }

        val shutterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 36), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 36), 0)
        }

        val galleryBtn = FrameLayout(this).apply {
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_DARK, 16, M3eTheme.STROKE_SUBTLE, 1)
            M3eTheme.clipRounded(this, 16)

            galleryThumbView = ImageView(this@HardwareAutoCameraActivity).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(M3eIcons.gallery(this@HardwareAutoCameraActivity, Color.WHITE, 22))
            }
            addView(
                galleryThumbView,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            )

            galleryVideoBadge = ImageView(this@HardwareAutoCameraActivity).apply {
                setImageDrawable(M3eIcons.playTriangle(this@HardwareAutoCameraActivity, Color.WHITE, 20))
                visibility = View.GONE
            }
            addView(
                galleryVideoBadge,
                FrameLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 20), M3eTheme.dp(this@HardwareAutoCameraActivity, 20), Gravity.CENTER)
            )

            setOnClickListener { M3eTheme.openLatestOrGallery(this@HardwareAutoCameraActivity) }
        }
        shutterRow.addView(galleryBtn, LinearLayout.LayoutParams(M3eTheme.dp(this, 50), M3eTheme.dp(this, 50)))

        shutterRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        shutterOuter = FrameLayout(this).apply {
            background = M3eTheme.circle(this@HardwareAutoCameraActivity, M3eTheme.SHUTTER_BEZEL)
            shutterInner = FrameLayout(this@HardwareAutoCameraActivity).apply {
                shutterIcon = ImageView(this@HardwareAutoCameraActivity).apply {
                    visibility = View.GONE
                }
                addView(
                    shutterIcon,
                    FrameLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 24), M3eTheme.dp(this@HardwareAutoCameraActivity, 24), Gravity.CENTER)
                )
            }
            addView(
                shutterInner,
                FrameLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 60), M3eTheme.dp(this@HardwareAutoCameraActivity, 60), Gravity.CENTER)
            )
            shutterRing = M3eShutterRingView(this@HardwareAutoCameraActivity)
            addView(
                shutterRing,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            )
            setOnClickListener { onShutterPressed() }
        }
        shutterRow.addView(shutterOuter, LinearLayout.LayoutParams(M3eTheme.dp(this, 76), M3eTheme.dp(this, 76)))

        shutterRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        val flipBtn = FrameLayout(this).apply {
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_DARK, 16)
            addView(
                ImageView(this@HardwareAutoCameraActivity).apply {
                    setImageDrawable(M3eIcons.flipCamera(this@HardwareAutoCameraActivity, Color.WHITE, 22))
                },
                FrameLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 22), M3eTheme.dp(this@HardwareAutoCameraActivity, 22), Gravity.CENTER)
            )
            setOnClickListener {
                lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                    CameraSelector.LENS_FACING_FRONT
                } else {
                    CameraSelector.LENS_FACING_BACK
                }
                selectedZoom = 1.0f
                boundPhysicalCameraId = null
                hasUserTapFocus = false
                bindCurrentMode()
            }
        }
        shutterRow.addView(flipBtn, LinearLayout.LayoutParams(M3eTheme.dp(this, 50), M3eTheme.dp(this, 50)))

        bottomDeck.addView(
            shutterRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, M3eTheme.dp(this, 80))
        )

        val modeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
        }
        modeCarouselRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0)
        }
        modeScroll.addView(
            modeCarouselRow,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        bottomDeck.addView(
            modeScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, M3eTheme.dp(this, 46)).apply {
                topMargin = M3eTheme.dp(this@HardwareAutoCameraActivity, 10)
            }
        )

        val utilityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 22), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 22), 0)
        }

        tuneToggleBtn = FrameLayout(this).apply {
            background = M3eTheme.circle(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_DARK)
            tuneToggleIcon = ImageView(this@HardwareAutoCameraActivity).apply {
                setImageDrawable(M3eIcons.tuneSettings(this@HardwareAutoCameraActivity, Color.WHITE, 20))
            }
            addView(
                tuneToggleIcon,
                FrameLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 20), M3eTheme.dp(this@HardwareAutoCameraActivity, 20), Gravity.CENTER)
            )
            setOnClickListener {
                isProDrawerOpen = !isProDrawerOpen
                refreshVisualState()
            }
        }
        utilityRow.addView(tuneToggleBtn, LinearLayout.LayoutParams(M3eTheme.dp(this, 44), M3eTheme.dp(this, 44)))

        utilityRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        val switchPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_DARK, 22)
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 3), M3eTheme.dp(this@HardwareAutoCameraActivity, 3), M3eTheme.dp(this@HardwareAutoCameraActivity, 3), M3eTheme.dp(this@HardwareAutoCameraActivity, 3))
        }

        photoSwitchTab = FrameLayout(this).apply {
            photoSwitchIcon = ImageView(this@HardwareAutoCameraActivity)
            addView(
                photoSwitchIcon,
                FrameLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 19), M3eTheme.dp(this@HardwareAutoCameraActivity, 19), Gravity.CENTER)
            )
            setOnClickListener {
                if (isVideoMode) {
                    isVideoMode = false
                    bindCurrentMode()
                }
            }
        }
        videoSwitchTab = FrameLayout(this).apply {
            videoSwitchIcon = ImageView(this@HardwareAutoCameraActivity)
            addView(
                videoSwitchIcon,
                FrameLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 19), M3eTheme.dp(this@HardwareAutoCameraActivity, 19), Gravity.CENTER)
            )
            setOnClickListener {
                if (!isVideoMode) {
                    isVideoMode = true
                    boundPhysicalCameraId = null
                    bindCurrentMode()
                }
            }
        }
        switchPill.addView(photoSwitchTab, LinearLayout.LayoutParams(M3eTheme.dp(this, 48), M3eTheme.dp(this, 38)))
        switchPill.addView(videoSwitchTab, LinearLayout.LayoutParams(M3eTheme.dp(this, 48), M3eTheme.dp(this, 38)))
        utilityRow.addView(switchPill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 44)))

        utilityRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        rightQuickPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_DARK, 22)
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 13), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 13), 0)
            rightQuickIcon = ImageView(this@HardwareAutoCameraActivity)
            addView(
                rightQuickIcon,
                LinearLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 16), M3eTheme.dp(this@HardwareAutoCameraActivity, 16)).apply {
                    marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 5)
                }
            )
            rightQuickText = TextView(this@HardwareAutoCameraActivity).apply {
                text = "Oto"
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(M3eTheme.TEXT_PRIMARY)
            }
            addView(rightQuickText)
            setOnClickListener {
                if (isVideoMode) {
                    use4kVideo = !use4kVideo
                    bindCurrentMode()
                } else {
                    photoSubMode = if (photoSubMode == PhotoSubMode.NIGHT) PhotoSubMode.PHOTO else PhotoSubMode.NIGHT
                    bindCurrentMode()
                }
            }
        }
        utilityRow.addView(
            rightQuickPill,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 44))
        )

        bottomDeck.addView(
            utilityRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, M3eTheme.dp(this, 52)).apply {
                topMargin = M3eTheme.dp(this@HardwareAutoCameraActivity, 6)
            }
        )

        rootLayout.addView(
            bottomDeck,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(
                M3eTheme.dp(this, 18),
                bars.top + M3eTheme.dp(this, 6),
                M3eTheme.dp(this, 18),
                M3eTheme.dp(this, 6)
            )
            bottomDeck.setPadding(
                0,
                M3eTheme.dp(this, 14),
                0,
                bars.bottom + M3eTheme.dp(this, 10)
            )
            insets
        }

        refreshVisualState()
        M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
        return rootLayout
    }
}
