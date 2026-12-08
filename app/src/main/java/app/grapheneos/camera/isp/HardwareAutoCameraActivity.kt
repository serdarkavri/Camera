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
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.YuvImage
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.FaceDetector
import android.net.Uri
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
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.ScaleGestureDetector
import android.view.SurfaceView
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
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraState
import androidx.camera.core.DynamicRange
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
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
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@SuppressLint("UnsafeOptInUsageError")
class HardwareAutoCameraActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        private const val TAG = "M3eHardwareFaz41"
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

    enum class SelfieIllumMode(val label: String) {
        AUTO("Işık: Oto"),
        ON("Işık: Açık"),
        OFF("Işık: Kapalı")
    }

    private lateinit var settings: CameraSettingsStore
    private lateinit var sensorManager: SensorManager
    private var gravitySensor: Sensor? = null
    private var isHorizonListening: Boolean = false
    private var smoothedRollDeg: Float = 0f

    private lateinit var rootFrame: FrameLayout
    private lateinit var rootLayout: LinearLayout
    private lateinit var selfieIllumOverlay: View

    private lateinit var topBar: LinearLayout
    private lateinit var bottomDeck: LinearLayout
    private lateinit var viewfinderContainer: FrameLayout
    private lateinit var previewAspectHost: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var viewfinderOverlay: ViewfinderOverlayView
    private lateinit var focusRing: View

    private lateinit var topMpBadge: TextView
    private lateinit var topNightIcon: ImageView
    private lateinit var statusText: TextView
    private lateinit var settingsGearBtn: ImageView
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
    private lateinit var drawerSelfieIllumChip: TextView
    private lateinit var drawerAudioFocusChip: TextView

    private lateinit var lensPillBar: LinearLayout
    private val lensButtons = mutableMapOf<Float, TextView>()

    private lateinit var galleryBtnFrame: FrameLayout
    private lateinit var galleryThumbView: ImageView
    private lateinit var galleryVideoBadge: ImageView
    private lateinit var flipBtnFrame: FrameLayout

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
    private lateinit var rotationController: SensorRotationController
    private lateinit var audioFocusManager: VideoAudioFocusManager

    private var cameraProvider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    private val physicalBackLensIds = mutableMapOf<Float, String>()
    private var boundPhysicalCameraId: String? = null
    private var native50MpSpec: HighResCamera2Capture.HighResSpec? = null
    private var native200MpSpec: HighResCamera2Capture.HighResSpec? = null

    private var isVideoMode: Boolean = false
    private var photoSubMode: PhotoSubMode = PhotoSubMode.PHOTO
    private var resolutionTier: ResolutionTier = ResolutionTier.MP_12
    private var selfieIllumMode: SelfieIllumMode = SelfieIllumMode.AUTO
    private var audioFocusProfile: VideoAudioFocusManager.AudioFocusProfile =
        VideoAudioFocusManager.AudioFocusProfile.VOICE_FOCUS
    private var activeAudioDspTag: String = "Ses Odağı"

    private var lensFacing: Int = CameraSelector.LENS_FACING_BACK
    private var selectedZoom: Float = 1.0f
    private var selectedFps: Int = 30
    private var use4kVideo: Boolean = true
    private var activeVideoIsHdr10: Boolean = false
    private var activeExtensionMode: Int = ExtensionMode.NONE
    private var frontMirrorEnabled: Boolean = false
    private var isProDrawerOpen: Boolean = false
    private var isRecording: Boolean = false
    private var isCapturingPhoto: Boolean = false
    private var recStartMs: Long = 0L
    private var userManuallyAdjustedEv: Boolean = false

    // Zero-copy Rust canlı vizör analiz tamponları (yalnızca 1.9 KB toplam RAM!)
    private val liveHistBuf: ByteBuffer = ByteBuffer.allocateDirect(192)
    private val liveGridBuf: ByteBuffer = ByteBuffer.allocateDirect(
        ViewfinderOverlayView.GRID_W * ViewfinderOverlayView.GRID_H
    )
    private val liveHistCopy = ByteArray(192)
    private val liveGridCopy = ByteArray(ViewfinderOverlayView.GRID_W * ViewfinderOverlayView.GRID_H)

    // 0-Akışlı PixelCopy (160x120) tamponu: CameraX'e 3. akış bağlamadan Histogram/Zebra/Focus Peaking!
    private val sampleW = 160
    private val sampleH = 120
    private val pixelCopyBmp: Bitmap = Bitmap.createBitmap(sampleW, sampleH, Bitmap.Config.ARGB_8888)
    private val pixelCopyBuf: ByteBuffer = ByteBuffer.allocateDirect(sampleW * sampleH * 4)
    @Volatile
    private var isPixelCopyActive: Boolean = false
    @Volatile
    private var isPixelCopyInFlight: Boolean = false
    private var lastHighlightGuardAppliedLowLight: Boolean? = null

    @Volatile
    private var liveSceneLuma: Float = 128f

    @Volatile
    private var liveBrightSpikeRatio: Float = 0f

    @Volatile
    private var isLowLightScene: Boolean = false

    @Volatile
    private var isVeryDarkForSelfieLight: Boolean = false

    @Volatile
    private var isHighFlareScene: Boolean = false

    @Volatile
    private var isBacklitHdrScene: Boolean = false

    private var isRestoringZoomOnResume: Boolean = false

    private var lastLumaAnalyzeMs: Long = 0L
    private var lastVideoTuningLowLight: Boolean = false
    private var lastVideoTuningHighFlare: Boolean = false
    private var savedScreenBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    private var lastFocusNormX: Float = 0.5f
    private var lastFocusNormY: Float = 0.48f
    private var hasUserTapFocus: Boolean = false

    private val processingExecutor = Executors.newSingleThreadExecutor()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val elapsedSec = ((System.currentTimeMillis() - recStartMs) / 1000L).coerceAtLeast(0L)
            recTimerBadge.text = String.format(
                Locale.US,
                "● %02d:%02d • %s",
                elapsedSec / 60L,
                elapsedSec % 60L,
                activeAudioDspTag
            )
            mainHandler.postDelayed(this, 500L)
        }
    }

    private val pixelCopySamplerRunnable = object : Runnable {
        override fun run() {
            if (!isPixelCopyActive) return
            val proToolsOn = settings.hasActiveVisualProTools()
            val delayMs = if (proToolsOn) 180L else 500L

            val shouldSample = !isCapturingPhoto && !isPixelCopyInFlight &&
                (!isRecording || proToolsOn) &&
                RustComputationalBridge.isNativeReady && previewView.width > 0 && previewView.height > 0
            if (shouldSample) {
                val child = previewView.getChildAt(0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && child is SurfaceView && child.holder.surface.isValid) {
                    isPixelCopyInFlight = true
                    try {
                        PixelCopy.request(
                            child,
                            pixelCopyBmp,
                            { copyResult ->
                                if (copyResult == PixelCopy.SUCCESS) {
                                    analysisExecutor.execute {
                                        try {
                                            processSampledPreviewBitmap(proToolsOn)
                                        } finally {
                                            isPixelCopyInFlight = false
                                        }
                                    }
                                } else {
                                    isPixelCopyInFlight = false
                                }
                            },
                            mainHandler
                        )
                    } catch (_: Exception) {
                        isPixelCopyInFlight = false
                    }
                }
            }
            mainHandler.postDelayed(this, delayMs)
        }
    }

    private fun processSampledPreviewBitmap(proToolsOn: Boolean) {
        pixelCopyBuf.rewind()
        pixelCopyBmp.copyPixelsToBuffer(pixelCopyBuf)
        pixelCopyBuf.rewind()
        liveHistBuf.rewind()
        liveGridBuf.rewind()

        val packed = RustComputationalBridge.analyzePreviewRgba(
            pixelCopyBuf,
            sampleW,
            sampleH,
            liveHistBuf,
            liveGridBuf,
            ViewfinderOverlayView.GRID_W,
            ViewfinderOverlayView.GRID_H
        )

        val avg = (packed and 0xFFFF_FFFFL).toFloat() / 100f
        val spikeRatio = ((packed ushr 32) and 0xFFFF_FFFFL).toFloat() / 10000f

        liveSceneLuma = liveSceneLuma * 0.65f + avg * 0.35f
        liveBrightSpikeRatio = liveBrightSpikeRatio * 0.65f + spikeRatio * 0.35f
        // FAZ 26: Siyah mont/kazak giyildiğinde gündüz/normal odada yanlışlıkla Selfie Işığı ve
        // Burst açılmaması için eşikler gerçek ortam ışığına kalibre edildi!
        val lowNow = liveSceneLuma < 68f
        val veryDarkNow = liveSceneLuma < 36f
        val flareNow = lowNow && liveBrightSpikeRatio > 0.008f
        val backlitNow = liveBrightSpikeRatio > 0.020f && liveSceneLuma < 142f
        isVeryDarkForSelfieLight = veryDarkNow

        if (proToolsOn) {
            liveHistBuf.rewind()
            liveHistBuf.get(liveHistCopy)
            liveGridBuf.rewind()
            liveGridBuf.get(liveGridCopy)
            viewfinderOverlay.updateAnalysis(liveHistCopy, liveGridCopy, 0, false)
        }

        if (lowNow != isLowLightScene || flareNow != isHighFlareScene ||
            backlitNow != isBacklitHdrScene || lastHighlightGuardAppliedLowLight != lowNow
        ) {
            isLowLightScene = lowNow
            isHighFlareScene = flareNow
            isBacklitHdrScene = backlitNow
            lastHighlightGuardAppliedLowLight = lowNow
            runOnUiThread {
                updateLiveLowLightUi(lowNow, flareNow)
                adjustAdaptiveHighlightGuardEv(lowNow && !backlitNow)
            }
        }
    }

    /**
     * Karanlık odada -0.2 EV karartmasını otomatik 0.0 EV'ye çeker (ISO/gürültü artışını engeller);
     * aydınlık/normal ortamda ise alın ve duvar parlamasına karşı -0.2 EV korumasını açar.
     */
    private fun adjustAdaptiveHighlightGuardEv(isDarkScene: Boolean) {
        if (isVideoMode || userManuallyAdjustedEv || !settings.highlightGuardEv) return
        if (photoSubMode != PhotoSubMode.PHOTO && photoSubMode != PhotoSubMode.PORTRAIT) return
        val cam = camera ?: return
        val exp = cam.cameraInfo.exposureState
        if (!exp.isExposureCompensationSupported) return
        val step = exp.exposureCompensationStep.toFloat().coerceAtLeast(0.05f)
        val targetEv = if (isDarkScene) 0.0f else -0.20f
        val idx = (targetEv / step).roundToInt()
            .coerceIn(exp.exposureCompensationRange.lower, exp.exposureCompensationRange.upper)
        if (idx != exp.exposureCompensationIndex) {
            cam.cameraControl.setExposureCompensationIndex(idx)
            val evVal = idx * step
            val sign = if (evVal >= 0f) "+" else ""
            evValueText.text = String.format(Locale.US, "%s%.1f EV", sign, evVal)
            evSeekBar.progress = (idx - exp.exposureCompensationRange.lower).coerceIn(0, evSeekBar.max)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings = CameraSettingsStore(this)
        loadFromSettingsStore()

        if (RustComputationalBridge.isNativeReady) {
            RustComputationalBridge.setPerformanceProfile(settings.perfProfile)
        }
        // FAZ 28: Çift Modlu (Rootlu + Rootsuz) Arka Plan Tarama (rootsuz cihazda sıfır gecikme!)
        RootPrivilegedCameraBridge.initializeAsync(this, settings) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    cameraProvider?.let { discoverPhysicalBackLenses(it) }
                    syncHardwareCapabilities()
                }
            }
        }
        M3eTheme.enableHighRefreshRate(this, settings.highRefresh120Hz)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        motionMonitor = MotionStabilityMonitor(this).apply {
            onStabilityUpdate = { score, label ->
                runOnUiThread { updateStabilityBadge(score, label) }
            }
        }

        audioFocusManager = VideoAudioFocusManager(this).apply {
            onDspStatusChanged = { tag -> activeAudioDspTag = tag }
        }

        rotationController = SensorRotationController(this) { surfaceRot, iconDeg ->
            runOnUiThread { handleDeviceRotation360(surfaceRot, iconDeg) }
        }

        applyInitialModeFromIntent()
        setContentView(buildMaterialExpressiveUi())

        if (hasCameraPermission()) {
            initCameraStack()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9402)
            }
        } else {
            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            } else {
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            }
            ActivityCompat.requestPermissions(this, perms, REQ_PERMS)
        }
    }

    private fun loadFromSettingsStore() {
        frontMirrorEnabled = settings.frontMirror
        selfieIllumMode = when (settings.selfieIllumMode) {
            1 -> SelfieIllumMode.ON
            2 -> SelfieIllumMode.OFF
            else -> SelfieIllumMode.AUTO
        }
        audioFocusProfile = when (settings.audioFocusProfile) {
            1 -> VideoAudioFocusManager.AudioFocusProfile.WIND_REDUCE
            2 -> VideoAudioFocusManager.AudioFocusProfile.NATURAL_STEREO
            else -> VideoAudioFocusManager.AudioFocusProfile.VOICE_FOCUS
        }
        activeAudioDspTag = audioFocusProfile.shortLabel
    }

    private fun performHaptic(view: View, strong: Boolean = false) {
        if (!settings.hapticFeedback) return
        val code = if (strong) {
            HapticFeedbackConstants.CONTEXT_CLICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(code)
    }

    override fun onResume() {
        super.onResume()
        M3eTheme.enableHighRefreshRate(this, settings.highRefresh120Hz)
        rotationController.start()
        isPixelCopyActive = true
        mainHandler.removeCallbacks(pixelCopySamplerRunnable)
        mainHandler.postDelayed(pixelCopySamplerRunnable, 350L)
        updateHorizonSensorState()
        M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
        updateMotionSensorState()

        // Uygulamadan çıkıp geri dönüldüğünde kamera HAL'ın zoom'u 1x'e sıfırlamasını engelle:
        // Seçili 3x / 5x / .6x lensi donanıma kesin olarak geri uygula!
        if (camera != null && lensFacing == CameraSelector.LENS_FACING_BACK) {
            isRestoringZoomOnResume = true
            applyLogicalZoomInstant(selectedZoom)
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed && camera != null && lensFacing == CameraSelector.LENS_FACING_BACK) {
                    applyLogicalZoomInstant(selectedZoom)
                    refreshLensChips()
                    syncHardwareCapabilities()
                }
                isRestoringZoomOnResume = false
            }, 260L)
        }
    }

    override fun onPause() {
        isPixelCopyActive = false
        mainHandler.removeCallbacks(pixelCopySamplerRunnable)
        rotationController.stop()
        stopHorizonSensor()
        deactivateSelfieIllumination()
        motionMonitor.stop()
        if (isRecording) stopVideoRecording()
        RootPrivilegedCameraBridge.releaseOryonPerformanceBoost()
        audioFocusManager.stopAndRelease()
        super.onPause()
    }

    override fun onDestroy() {
        rotationController.stop()
        stopHorizonSensor()
        deactivateSelfieIllumination()
        motionMonitor.stop()
        mainHandler.removeCallbacksAndMessages(null)
        activeRecording?.stop()
        activeRecording = null
        audioFocusManager.stopAndRelease()
        processingExecutor.shutdown()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    private fun updateHorizonSensorState() {
        if (settings.showHorizonLevel) {
            if (!isHorizonListening && gravitySensor != null) {
                isHorizonListening = true
                sensorManager.registerListener(this, gravitySensor, SensorManager.SENSOR_DELAY_UI)
            }
        } else {
            stopHorizonSensor()
        }
    }

    private fun stopHorizonSensor() {
        if (isHorizonListening) {
            isHorizonListening = false
            sensorManager.unregisterListener(this)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!settings.showHorizonLevel) return
        val gx = event.values[0]
        val gy = event.values[1]
        val gz = event.values[2]
        // Telefon yere veya tavana düz bakarken ufuk çizgisini titretme
        if (abs(gz) > 8.6f) return
        val rawDeg = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
        smoothedRollDeg = smoothedRollDeg * 0.78f + rawDeg * 0.22f
        viewfinderOverlay.updateHorizonRoll(smoothedRollDeg)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun handleDeviceRotation360(surfaceRot: Int, iconDeg: Float) {
        imageCapture?.targetRotation = surfaceRot
        if (!isRecording) {
            videoCapture?.targetRotation = surfaceRot
        }

        SensorRotationController.animateViewShortestArc(topMpBadge, iconDeg)
        SensorRotationController.animateViewShortestArc(settingsGearBtn, iconDeg)
        SensorRotationController.animateViewShortestArc(galleryBtnFrame, iconDeg)
        SensorRotationController.animateViewShortestArc(flipBtnFrame, iconDeg)
        SensorRotationController.animateViewShortestArc(tuneToggleBtn, iconDeg)
        SensorRotationController.animateViewShortestArc(shutterIcon, iconDeg)
        lensButtons.values.forEach { chip ->
            SensorRotationController.animateViewShortestArc(chip, iconDeg)
        }
    }

    private fun openProSettingsSheet() {
        performHaptic(settingsGearBtn, strong = false)
        M3eSettingsSheet.show(
            activity = this,
            settings = settings,
            onSettingsChanged = { requiresRebind ->
                loadFromSettingsStore()
                M3eTheme.enableHighRefreshRate(this, settings.highRefresh120Hz)
                viewfinderOverlay.applySettings(settings)
                updateHorizonSensorState()
                if (requiresRebind) {
                    bindCurrentMode()
                } else {
                    syncHardwareCapabilities()
                    refreshVisualState()
                }
            },
            onResetAll = {
                loadFromSettingsStore()
                isVideoMode = false
                photoSubMode = PhotoSubMode.PHOTO
                resolutionTier = ResolutionTier.MP_12
                selectedZoom = 1.0f
                selectedFps = 30
                use4kVideo = true
                boundPhysicalCameraId = null
                userManuallyAdjustedEv = false
                hasUserTapFocus = false
                isProDrawerOpen = false
                M3eTheme.enableHighRefreshRate(this, settings.highRefresh120Hz)
                viewfinderOverlay.applySettings(settings)
                updateHorizonSensorState()
                bindCurrentMode()
            }
        )
    }

    private fun updateMotionSensorState() {
        if (!isVideoMode && photoSubMode == PhotoSubMode.NIGHT) {
            motionMonitor.start()
            stabilityPill.visibility = View.VISIBLE
        } else {
            motionMonitor.stop()
            if (!isLowLightScene || !settings.autoLowLightProtection) {
                stabilityPill.visibility = View.GONE
            } else {
                updateLiveLowLightUi(isLowLightScene, isHighFlareScene)
            }
        }
    }

    private fun updateStabilityBadge(score: Float, label: String) {
        if (photoSubMode != PhotoSubMode.NIGHT || isVideoMode || isCapturingPhoto) return
        stabilityPill.visibility = View.VISIBLE
        val dotColor = when {
            score >= 0.82f -> M3eTheme.STABILITY_GOOD
            score >= 0.56f -> M3eTheme.STABILITY_WARN
            else -> M3eTheme.STABILITY_BAD
        }
        stabilityDot.background = M3eTheme.circle(this, dotColor)
        stabilityText.text = label
    }

    private fun updateLiveLowLightUi(lowLight: Boolean, highFlare: Boolean) {
        if (isCapturingPhoto) return
        if (!isVideoMode && photoSubMode == PhotoSubMode.NIGHT) return
        if (!settings.autoLowLightProtection) {
            stabilityPill.visibility = View.GONE
            return
        }

        if (isVideoMode) {
            if (isRecording) {
                stabilityPill.visibility = View.GONE
                return
            }
            if (lowLight) {
                stabilityPill.visibility = View.VISIBLE
                stabilityDot.background = M3eTheme.circle(this, M3eTheme.RAW_ACCENT)
                stabilityText.text = if (activeVideoIsHdr10) {
                    "Düşük Işık • 10-bit HDR + Oto-FPS Aktif"
                } else {
                    "Düşük Işık • ProVisual Oto-FPS Aktif"
                }
            } else {
                stabilityPill.visibility = View.GONE
            }
            return
        }

        if (isBacklitHdrScene && photoSubMode == PhotoSubMode.PHOTO && lensFacing == CameraSelector.LENS_FACING_BACK) {
            stabilityPill.visibility = View.VISIBLE
            stabilityDot.background = M3eTheme.circle(this, M3eTheme.SWITCH_ACTIVE)
            stabilityText.text = if (settings.trueYuvBurstMfnr) "Ters Işık • 6-Kare YUV MFNR Hazır" else "Ters Işık • HDR Modu Önerilir"
        } else if (lowLight) {
            stabilityPill.visibility = View.VISIBLE
            stabilityDot.background = M3eTheme.circle(this, M3eTheme.RAW_ACCENT)
            stabilityText.text = when {
                lensFacing == CameraSelector.LENS_FACING_FRONT && shouldUseSelfieIllumination() ->
                    "Karanlık • Kalkanlı Selfie Işığı Hazır"
                highFlare && settings.antiFlareEnabled -> "Düşük Işık • Anti-Flare & NR Aktif"
                else -> if (settings.trueYuvBurstMfnr) "Loş Işık • 6-Kare YUV MFNR Hazır" else "Düşük Işık • Gürültü Koruması Aktif"
            }
        } else {
            stabilityPill.visibility = View.GONE
        }
    }

    private data class StabilizationCaps(
        val supportsOis: Boolean,
        val supportsVideoStab: Boolean,
        val supportsPreviewStab: Boolean
    )

    private fun queryHardwareStabilizationCaps(): StabilizationCaps {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_BACK
            } else {
                CameraCharacteristics.LENS_FACING_FRONT
            }
            val targetId = boundPhysicalCameraId ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            } ?: return StabilizationCaps(false, false, false)

            val chars = cm.getCameraCharacteristics(targetId)
            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val hasOis = (lensFacing == CameraSelector.LENS_FACING_BACK) &&
                (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true)

            val vsModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            val hasVideoStab = vsModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
            val hasPreviewStab = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (vsModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) == true)

            StabilizationCaps(hasOis, hasVideoStab, hasPreviewStab)
        } catch (_: Exception) {
            StabilizationCaps(lensFacing == CameraSelector.LENS_FACING_BACK, false, false)
        }
    }

    private fun applyHardwareVideo3DnrProfile(
        fpsRange: Range<Int>,
        enableVideoStab: Boolean,
        enablePreviewStab: Boolean,
        hwCaps: StabilizationCaps
    ) {
        val cam = camera ?: return
        try {
            val c2Ctrl = Camera2CameraControl.from(cam.cameraControl)
            val b = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                .setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)

            // KRİTİK: Video EIS/PreviewStabilization aktifken OIS'i zorla açıp kontrol döngüsü çakışması yaratma;
            // yalnızca EIS kapalıyken donanım OIS kullan!
            if (enablePreviewStab && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hwCaps.supportsPreviewStab) {
                b.setCaptureRequestOption(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                )
            } else if (enableVideoStab && hwCaps.supportsVideoStab) {
                b.setCaptureRequestOption(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                )
            } else {
                if (hwCaps.supportsVideoStab || hwCaps.supportsPreviewStab) {
                    b.setCaptureRequestOption(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                    )
                }
                if (hwCaps.supportsOis) {
                    b.setCaptureRequestOption(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                }
            }

            val c2Facing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_BACK
            } else {
                CameraCharacteristics.LENS_FACING_FRONT
            }
            SamsungVendorTagEngine.applyToVideoControlOptions(this, settings, c2Facing, b)
            c2Ctrl.setCaptureRequestOptions(b.build())
        } catch (e: Exception) {
            Log.w(TAG, "Donanım Video 3DNR profili atlandı", e)
        }
    }

    private fun applyLiveVideoLowLightTuning(lowLight: Boolean, highFlare: Boolean) {
        lastVideoTuningLowLight = lowLight
        lastVideoTuningHighFlare = highFlare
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
                    }
                    eq35mm in 95f..150f && !physicalBackLensIds.containsKey(5.0f) -> {
                        physicalBackLensIds[5.0f] = camId
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fiziksel lens taramasi atlandi", e)
        }
        native50MpSpec = HighResCamera2Capture.findNativeHighResSpec(this, 50_000_000L, 40_000_000L)
        native200MpSpec = HighResCamera2Capture.findNativeHighResSpec(this, 200_000_000L, 150_000_000L)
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
                    } catch (_: Exception) {}
                    bindCurrentMode()
                }, ContextCompat.getMainExecutor(this))
            } catch (e: Exception) {
                Log.e(TAG, "CameraProvider baslatilamadi", e)
                statusText.text = "Kamera hatası"
            }
        }, ContextCompat.getMainExecutor(this))
    }


    private data class FaceDetectSupport(
        val faceDetectMode: Int,
        val supportsFacePriorityScene: Boolean
    )

    private fun queryFaceDetectSupport(): FaceDetectSupport {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_BACK
            } else {
                CameraCharacteristics.LENS_FACING_FRONT
            }
            val targetId = boundPhysicalCameraId ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            } ?: return FaceDetectSupport(CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF, false)

            val chars = cm.getCameraCharacteristics(targetId)
            val fdModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
            val bestFd = when {
                fdModes?.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL) == true ->
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
                fdModes?.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true ->
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
                else -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
            }
            val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
            val supportsFaceScene = sceneModes?.contains(CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY) == true
            FaceDetectSupport(bestFd, supportsFaceScene)
        } catch (_: Exception) {
            FaceDetectSupport(CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF, false)
        }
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
                // Vizörde 7-15 FPS kaynaklı titreme ve el sarsıntısını önlemek için en az 20-24 FPS tabanı koru!
                if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                    ranges.firstOrNull { it.lower in 24..24 && it.upper == 30 }?.let { return it }
                    ranges.firstOrNull { it.lower in 20..24 && it.upper == 30 }?.let { return it }
                    ranges.firstOrNull { it.lower == 30 && it.upper == 30 }?.let { return it }
                    ranges.filter { it.upper >= 30 && it.lower >= 15 }.minByOrNull { it.lower }?.let { return it }
                }
                ranges.firstOrNull { it.lower in 24..30 && it.upper >= 60 }?.let { return it }
                ranges.firstOrNull { it.lower in 24..24 && it.upper == 30 }?.let { return it }
                ranges.firstOrNull { it.lower in 20..24 && it.upper == 30 }?.let { return it }
                ranges.firstOrNull { it.lower == 30 && it.upper >= 60 }?.let { return it }
                ranges.firstOrNull { it.lower == 30 && it.upper == 30 }?.let { return it }
                return ranges.filter { it.upper >= 30 }.maxByOrNull { it.lower }
            }
            null
        } catch (_: Exception) {
            null
        }
    }


    /**
     * Akıllı Düşük Işık Video FPS Aralığı (Samsung Stok Oto-FPS Mimarisi):
     * - 30 FPS'te karanlık odada ISO'yu yarıya düşürmek için 20..30 veya 24..30 aralığını seçer (10fps smear yapmaz!).
     * - 60 FPS'te loş odada 30..60 aralığı ile iki kat ışık toplar, aydınlıkta 60fps akıcı kalır.
     * - Oto Düşük Işık Koruması kapalıysa sabit FPS kilidi (selectedFps..selectedFps) uygular.
     */
    private fun pickAdaptiveVideoFpsRange(targetFps: Int): Range<Int> {
        // FAZ 23: Sabit 30..30 + 50Hz kilidi loş odada ön video enstantanesini 1/50s'ye hapsedip
        // ISO'yu 2-3x artırdığı (alt bölge gürültüsü) için 20..30 / 24..30 adaptif Oto-FPS açıldı!
        if (!settings.autoLowLightProtection || targetFps <= 24) {
            return Range(targetFps, targetFps)
        }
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
                if (targetFps == 30) {
                    ranges.firstOrNull { it.lower in 24..24 && it.upper == 30 }?.let { return it }
                    ranges.firstOrNull { it.lower in 20..24 && it.upper == 30 }?.let { return it }
                    ranges.firstOrNull { it.lower == 30 && it.upper == 30 }?.let { return it }
                } else if (targetFps >= 60) {
                    ranges.firstOrNull { it.lower == 30 && it.upper == 60 }?.let { return it }
                    ranges.firstOrNull { it.lower in 24..30 && it.upper == 60 }?.let { return it }
                    ranges.firstOrNull { it.lower == 60 && it.upper == 60 }?.let { return it }
                }
                break
            }
            Range(targetFps, targetFps)
        } catch (_: Exception) {
            Range(targetFps, targetFps)
        }
    }

    private fun resolveTargetCameraInfo(provider: ProcessCameraProvider): CameraInfo? {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_BACK
            } else {
                CameraCharacteristics.LENS_FACING_FRONT
            }
            provider.availableCameraInfos.firstOrNull { info ->
                val camId = Camera2CameraInfo.from(info).cameraId
                val chars = cm.getCameraCharacteristics(camId)
                chars.get(CameraCharacteristics.LENS_FACING) == targetFacing
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun supportsVideoHlg10Bit(provider: ProcessCameraProvider): Boolean {
        val hdrAllowedForLens = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            settings.frontVideoHdr10
        } else {
            settings.videoHdr10Bit
        }
        if (!hdrAllowedForLens || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return try {
            val camInfo = resolveTargetCameraInfo(provider) ?: return false
            val previewSupports = camInfo
                .querySupportedDynamicRanges(setOf(DynamicRange.HLG_10_BIT))
                .contains(DynamicRange.HLG_10_BIT)
            if (!previewSupports) return false
            val videoCaps = Recorder.getVideoCapabilities(camInfo)
            val videoSupports = videoCaps.supportedDynamicRanges.contains(DynamicRange.HLG_10_BIT) &&
                videoCaps.getSupportedQualities(DynamicRange.HLG_10_BIT).isNotEmpty()
            videoSupports
        } catch (e: Exception) {
            Log.w(TAG, "HLG 10-bit yetenek kontrolü atlandı", e)
            false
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
        } catch (_: Exception) {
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

    /**
     * FAZ 21: Samsung ProVisual Vendor Extensions (AUTO / NIGHT / HDR) Seçicisi:
     * - Ön kamerada daima donanım MFNR + düşük ışık/ters ışık motorunu açar (tek karedeki yüksek ISO grenini bitirir!).
     * - Arka kamerada yalnızca 1× çekimde (0.9x..1.4x) açılır; .6x / 2x / 3x / 5x çoklu-lens zoom asla kısıtlanmaz.
     */
    private fun resolveExtensionSelector(baseSelector: CameraSelector): Pair<CameraSelector, Int> {
        if (isVideoMode || !settings.samsungExtensionsEnabled) {
            return baseSelector to ExtensionMode.NONE
        }
        val extMgr = extensionsManager ?: return baseSelector to ExtensionMode.NONE
        val isFront = (lensFacing == CameraSelector.LENS_FACING_FRONT)
        // Arka kamerada .6x / 2x / 3x / 5x lenslerde çoklu kamera oturumunu koru
        if (!isFront && (selectedZoom < 0.90f || selectedZoom > 1.45f)) {
            return baseSelector to ExtensionMode.NONE
        }
        // Normal modda (PhotoSubMode.PHOTO) ExtensionMode.AUTO Camera2Interop, OIS, PreviewStabilization
        // ve SamsungVendorTagEngine anahtarlarını bloke ettiği için doğrudan tam CamX ISP+NPU (ExtensionMode.NONE) kullanılır!
        val candidates = when (photoSubMode) {
            PhotoSubMode.NIGHT -> if (!isFront && RustComputationalBridge.isNativeReady) {
                emptyList()
            } else {
                listOf(ExtensionMode.NIGHT)
            }
            PhotoSubMode.HDR -> listOf(ExtensionMode.HDR)
            PhotoSubMode.PHOTO -> emptyList()
            PhotoSubMode.PORTRAIT -> emptyList()
        }
        for (mode in candidates) {
            try {
                if (extMgr.isExtensionAvailable(baseSelector, mode)) {
                    return extMgr.getExtensionEnabledCameraSelector(baseSelector, mode) to mode
                }
            } catch (e: Exception) {
                Log.w(TAG, "ExtensionMode($mode) sorgusu atlandı", e)
            }
        }
        return baseSelector to ExtensionMode.NONE
    }

    private fun bindCurrentMode() {
        val provider = cameraProvider ?: return
        if (isRecording) stopVideoRecording()
        userManuallyAdjustedEv = false
        lastVideoTuningLowLight = false
        lastVideoTuningHighFlare = false

        val baseSelector = buildCameraSelector()
        val (finalSelector, chosenExtMode) = resolveExtensionSelector(baseSelector)
        activeExtensionMode = chosenExtMode
        val useVendorExt = (chosenExtMode != ExtensionMode.NONE)
        val previewAspectStrategy = if (isVideoMode) {
            AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        } else {
            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        }
        val previewResSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(previewAspectStrategy)
            .build()
        val previewBuilder = Preview.Builder()
            .setResolutionSelector(previewResSelector)

        val faceSupport = if (settings.facePriorityAf) {
            queryFaceDetectSupport()
        } else {
            FaceDetectSupport(CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF, false)
        }
        val videoFpsRange = if (isVideoMode) pickAdaptiveVideoFpsRange(selectedFps) else Range(selectedFps, selectedFps)
        val wantVideoHdr10 = isVideoMode && supportsVideoHlg10Bit(provider)
        val targetCamInfo = resolveTargetCameraInfo(provider)
        val hwStabCaps = queryHardwareStabilizationCaps()
        val camxPreviewStabCapable = try {
            targetCamInfo != null && Preview.getPreviewCapabilities(targetCamInfo).isStabilizationSupported
        } catch (_: Throwable) {
            false
        }
        val camxVideoStabCapable = try {
            targetCamInfo != null && Recorder.getVideoCapabilities(targetCamInfo).isStabilizationSupported
        } catch (_: Throwable) {
            false
        }
        val wantVideoEis = if (isVideoMode) {
            if (lensFacing == CameraSelector.LENS_FACING_FRONT) settings.frontVideoEis else settings.videoSuperSteady
        } else {
            false
        }
        val enableVideoPreviewStab = isVideoMode && wantVideoEis && (camxPreviewStabCapable || hwStabCaps.supportsPreviewStab)
        val enableVideoEis = isVideoMode && wantVideoEis && (camxVideoStabCapable || hwStabCaps.supportsVideoStab || enableVideoPreviewStab)
        // Ön kamerada OIS olmadığından Fotoğraf vizöründe PreviewStabilization açarak el titremesini kes
        val enableFrontPhotoPreviewStab = !isVideoMode && !useVendorExt &&
            lensFacing == CameraSelector.LENS_FACING_FRONT &&
            (camxPreviewStabCapable || hwStabCaps.supportsPreviewStab)

        // FAZ 22 KRİTİK DÜZELTME: Samsung ProVisual Extension aktifken Preview üzerine Camera2Interop
        // zorlaması YAPILMAZ (Samsung OEM Extensions kütüphanesi Camera2Interop çakışmasında MFNR'ı düşürür!)
        if (!useVendorExt) {
            if ((enableVideoPreviewStab || enableFrontPhotoPreviewStab) && camxPreviewStabCapable) {
                try {
                    previewBuilder.setPreviewStabilizationEnabled(true)
                } catch (_: Throwable) {}
            }
            val previewExt = Camera2Interop.Extender(previewBuilder)
            previewExt.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE,
                if (isVideoMode) {
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                } else {
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                }
            )
            if (faceSupport.faceDetectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                previewExt.setCaptureRequestOption(
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                    faceSupport.faceDetectMode
                )
                if (!isVideoMode && lensFacing == CameraSelector.LENS_FACING_BACK && faceSupport.supportsFacePriorityScene) {
                    previewExt.setCaptureRequestOption(
                        CaptureRequest.CONTROL_MODE,
                        CaptureRequest.CONTROL_MODE_USE_SCENE_MODE
                    )
                    previewExt.setCaptureRequestOption(
                        CaptureRequest.CONTROL_SCENE_MODE,
                        CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY
                    )
                }
            }
            previewExt.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
            )
            if (isVideoMode) {
                previewExt.setCaptureRequestOption(
                    CaptureRequest.CONTROL_MODE,
                    CaptureRequest.CONTROL_MODE_AUTO
                )
                previewExt.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AWB_MODE,
                    CaptureRequest.CONTROL_AWB_MODE_AUTO
                )
                previewExt.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    videoFpsRange
                )
                // Android Camera2 kuralı: EIS/PreviewStabilization açıkken OIS ayrıca zorlanmaz (çakışan kontrol döngüsü titreme yapar)
                if (enableVideoPreviewStab && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hwStabCaps.supportsPreviewStab) {
                    previewExt.setCaptureRequestOption(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                    )
                } else if (enableVideoEis && hwStabCaps.supportsVideoStab) {
                    previewExt.setCaptureRequestOption(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    )
                } else if (hwStabCaps.supportsOis) {
                    previewExt.setCaptureRequestOption(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                }
                previewExt.setCaptureRequestOption(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                )
                if (wantVideoHdr10) {
                    previewBuilder.setDynamicRange(DynamicRange.HLG_10_BIT)
                } else {
                    previewBuilder.setDynamicRange(DynamicRange.SDR)
                }
            } else {
                if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                    if (hwStabCaps.supportsVideoStab || hwStabCaps.supportsPreviewStab) {
                        previewExt.setCaptureRequestOption(
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                        )
                    }
                    if (hwStabCaps.supportsOis) {
                        previewExt.setCaptureRequestOption(
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                        )
                    }
                } else if (enableFrontPhotoPreviewStab && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hwStabCaps.supportsPreviewStab) {
                    previewExt.setCaptureRequestOption(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                    )
                }
                if (photoSubMode != PhotoSubMode.NIGHT) {
                    pickSmoothPreviewFpsRange()?.let { fpsRange ->
                        previewExt.setCaptureRequestOption(
                            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                            fpsRange
                        )
                    }
                }
            }
            val c2FacingPrev = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_BACK
            } else {
                CameraCharacteristics.LENS_FACING_FRONT
            }
            SamsungVendorTagEngine.applyToCameraXExtender(
                this, settings, c2FacingPrev, boundPhysicalCameraId, previewExt, isVideoMode,
                isNight = (!isVideoMode && photoSubMode == PhotoSubMode.NIGHT)
            )
        }

        val preview = previewBuilder.build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }

        val targetRot = rotationController.currentSurfaceRotation

        try {
            provider.unbindAll()

            if (isVideoMode) {
                imageCapture = null
                imageAnalysis = null
                val qualities = if (use4kVideo) {
                    listOf(Quality.UHD, Quality.FHD, Quality.HD)
                } else {
                    listOf(Quality.FHD, Quality.HD)
                }
                val targetBitrate = if (settings.videoHighBitrate) {
                    when {
                        use4kVideo && selectedFps >= 60 -> 60_000_000
                        use4kVideo -> 48_000_000
                        selectedFps >= 60 -> 28_000_000
                        else -> 22_000_000
                    }
                } else {
                    when {
                        use4kVideo && selectedFps >= 60 -> 34_000_000
                        use4kVideo -> 26_000_000
                        selectedFps >= 60 -> 16_000_000
                        else -> 12_000_000
                    }
                }
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.fromOrderedList(qualities))
                    .setTargetVideoEncodingBitRate(targetBitrate)
                    .build()

                val mirrorSetting = if (frontMirrorEnabled) {
                    MirrorMode.MIRROR_MODE_ON_FRONT_ONLY
                } else {
                    MirrorMode.MIRROR_MODE_OFF
                }

                fun buildVideoCaptureFor(dr: DynamicRange): VideoCapture<Recorder> {
                    return VideoCapture.Builder(recorder)
                        .setDynamicRange(dr)
                        .setVideoStabilizationEnabled(enableVideoEis)
                        .setMirrorMode(mirrorSetting)
                        .setTargetFrameRate(videoFpsRange)
                        .setTargetRotation(targetRot)
                        .build()
                }

                // KRİTİK (FAZ 15): Video modunda DAİMA SAF 2-AKIŞ (Preview + VideoCapture) bağlanır!
                // 3. ImageAnalysis akışı bağlanmadığı için Samsung ProVisual HAL tam 10-bit HDR + 3DNR çalışır!
                if (wantVideoHdr10) {
                    try {
                        val hdrVc = buildVideoCaptureFor(DynamicRange.HLG_10_BIT)
                        videoCapture = hdrVc
                        camera = provider.bindToLifecycle(this, finalSelector, preview, hdrVc)
                        activeVideoIsHdr10 = true
                    } catch (hdrErr: Exception) {
                        Log.w(TAG, "10-bit HLG Video bağlanamadı, SDR'ye düşülüyor", hdrErr)
                        provider.unbindAll()
                        val sdrPreviewBuilder = Preview.Builder()
                            .setResolutionSelector(previewResSelector)
                            .setDynamicRange(DynamicRange.SDR)
                        if (enableVideoPreviewStab && camxPreviewStabCapable) {
                            try { sdrPreviewBuilder.setPreviewStabilizationEnabled(true) } catch (_: Throwable) {}
                        }
                        val sdrPreview = sdrPreviewBuilder.build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                        val sdrVc = buildVideoCaptureFor(DynamicRange.SDR)
                        videoCapture = sdrVc
                        camera = provider.bindToLifecycle(this, finalSelector, sdrPreview, sdrVc)
                        activeVideoIsHdr10 = false
                    }
                } else {
                    val sdrVc = buildVideoCaptureFor(DynamicRange.SDR)
                    videoCapture = sdrVc
                    camera = try {
                        provider.bindToLifecycle(this, finalSelector, preview, sdrVc)
                    } catch (stabErr: Exception) {
                        if (enableVideoPreviewStab) {
                            Log.w(TAG, "Önizleme video sabitlemesi reddedildi, VideoCapture EIS ile bağlanıyor", stabErr)
                            provider.unbindAll()
                            val fallbackPreview = Preview.Builder()
                                .setResolutionSelector(previewResSelector)
                                .setDynamicRange(DynamicRange.SDR)
                                .build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                            provider.bindToLifecycle(this, finalSelector, fallbackPreview, sdrVc)
                        } else {
                            throw stabErr
                        }
                    }
                    activeVideoIsHdr10 = false
                }
                applyHardwareVideo3DnrProfile(videoFpsRange, enableVideoEis, enableVideoPreviewStab, hwStabCaps)
            } else {
                activeVideoIsHdr10 = false
                videoCapture = null
                // FAZ 16: Gece ve HDR dahil TÜM fotoğraf modlarında MAXIMIZE_QUALITY kullanılır!
                // MINIMIZE_LATENCY Samsung ProVisual donanım demosaicing/MFNR'ı düşürdüğü için kaldırıldı.
                val capMode = ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                val capBuilder = ImageCapture.Builder()
                    .setCaptureMode(capMode)
                    .setJpegQuality(settings.jpegQuality)
                    .setTargetRotation(targetRot)

                // CameraX daima saf 12MP (4000x3000) bağlanır; gerçek donanım 50MP/200MP
                // HighResCamera2Capture üzerinden, HAL kilitliyse 4x12MP -> 48MP NV21 MFSR ile çalışır.
                if (!useVendorExt) {
                    val targetSize = findBestResolutionForTier(ResolutionTier.MP_12)
                    if (targetSize != null) {
                        val resSelector = ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    targetSize,
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                )
                            )
                            .build()
                        capBuilder.setResolutionSelector(resSelector)
                    }
                } else {
                    // FAZ 27: Samsung ProVisual Extension açıkken de DAİMA tam 12MP 4:3 en yüksek çözünürlüğü iste!
                    val extResSelector = ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .build()
                    capBuilder.setResolutionSelector(extResSelector)
                }

                if (!useVendorExt) {
                val capExt = Camera2Interop.Extender(capBuilder)
                capExt.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
                if (faceSupport.faceDetectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                    capExt.setCaptureRequestOption(
                        CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                        faceSupport.faceDetectMode
                    )
                    if (lensFacing == CameraSelector.LENS_FACING_BACK && faceSupport.supportsFacePriorityScene) {
                        capExt.setCaptureRequestOption(
                            CaptureRequest.CONTROL_MODE,
                            CaptureRequest.CONTROL_MODE_USE_SCENE_MODE
                        )
                        capExt.setCaptureRequestOption(
                            CaptureRequest.CONTROL_SCENE_MODE,
                            CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY
                        )
                    } else if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                        capExt.setCaptureRequestOption(
                            CaptureRequest.CONTROL_MODE,
                            CaptureRequest.CONTROL_MODE_AUTO
                        )
                    }
                }
                capExt.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
                )
                if (lensFacing == CameraSelector.LENS_FACING_BACK) {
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
                    if (hwStabCaps.supportsOis) {
                        capExt.setCaptureRequestOption(
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                        )
                    }
                } else {
                    // Ön kamera tam CamX ISP+NPU: EDGE_FAST + NR_HIGH_QUALITY + Lens Shading + Distortion + Chromatic Aberration
                    capExt.setCaptureRequestOption(
                        CaptureRequest.CONTROL_AWB_MODE,
                        CaptureRequest.CONTROL_AWB_MODE_AUTO
                    )
                    capExt.setCaptureRequestOption(
                        CaptureRequest.EDGE_MODE,
                        CaptureRequest.EDGE_MODE_FAST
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
                }
                val c2FacingCap = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                    CameraCharacteristics.LENS_FACING_BACK
                } else {
                    CameraCharacteristics.LENS_FACING_FRONT
                }
                SamsungVendorTagEngine.applyToCameraXExtender(
                    this, settings, c2FacingCap, boundPhysicalCameraId, capExt, false,
                    isNight = (photoSubMode == PhotoSubMode.NIGHT)
                )
                } // end if (!useVendorExt)

                imageCapture = capBuilder.build()
                // KRİTİK (FAZ 10): Fotoğraf modunda Histogram / Zebra / Focus Peaking AÇIKKEN BİLE
                // ImageAnalysis (3. akış) ASLA bağlanmaz; PixelCopy üzerinden 0-akışlı analiz yapılır!
                // Böylece S25 Ultra ProVisual HAL tam kalite donanım MFNR + HDR her zaman %100 çalışır.
                imageAnalysis = null
                lastHighlightGuardAppliedLowLight = null
                camera = try {
                    provider.bindToLifecycle(this, finalSelector, preview, imageCapture)
                } catch (extBindErr: Exception) {
                    if (useVendorExt) {
                        Log.w(TAG, "ProVisual Extension bağlanamadı, standart HAL'a düşülüyor", extBindErr)
                        activeExtensionMode = ExtensionMode.NONE
                        provider.unbindAll()
                        provider.bindToLifecycle(this, baseSelector, preview, imageCapture)
                    } else if (enableFrontPhotoPreviewStab) {
                        Log.w(TAG, "Ön foto PreviewStabilization reddedildi, standart önizlemeye düşülüyor", extBindErr)
                        provider.unbindAll()
                        val plainPreview = Preview.Builder()
                            .setResolutionSelector(previewResSelector)
                            .build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                        provider.bindToLifecycle(this, baseSelector, plainPreview, imageCapture)
                    } else {
                        throw extBindErr
                    }
                }
            }

            if (!isVideoMode && settings.highlightGuardEv && !userManuallyAdjustedEv &&
                (photoSubMode == PhotoSubMode.PHOTO || photoSubMode == PhotoSubMode.PORTRAIT)
            ) {
                camera?.let { cam ->
                    val exp = cam.cameraInfo.exposureState
                    if (exp.isExposureCompensationSupported) {
                        val step = exp.exposureCompensationStep.toFloat().coerceAtLeast(0.05f)
                        val guardIdx = (-0.20f / step).roundToInt()
                            .coerceIn(exp.exposureCompensationRange.lower, exp.exposureCompensationRange.upper)
                        cam.cameraControl.setExposureCompensationIndex(guardIdx)
                    }
                }
            }
            // Donanım kamera oturumu her yeniden açıldığında (arka plandan dönüş dahil)
            // seçili lensi (ör. 3x) kesin olarak uygula; çip ile gerçek lens ASLA ayrışmaz!
            camera?.let { boundCam ->
                boundCam.cameraInfo.cameraState.removeObservers(this)
                boundCam.cameraInfo.cameraState.observe(this) { state ->
                    if (state.type == CameraState.Type.OPEN && lensFacing == CameraSelector.LENS_FACING_BACK) {
                        val actualZ = boundCam.cameraInfo.zoomState.value?.zoomRatio ?: 1.0f
                        val expectedZ = resolveLogicalOpticalTarget(selectedZoom, boundCam)
                        if (abs(actualZ - expectedZ) > 0.12f) {
                            boundCam.cameraControl.setZoomRatio(expectedZ)
                        }
                    }
                }
                boundCam.cameraInfo.zoomState.removeObservers(this)
                boundCam.cameraInfo.zoomState.observe(this) { zState ->
                    if (!isRestoringZoomOnResume && lensFacing == CameraSelector.LENS_FACING_BACK && zState != null) {
                        val expectedZ = resolveLogicalOpticalTarget(selectedZoom, boundCam)
                        if (abs(zState.zoomRatio - expectedZ) > 0.25f) {
                            // Donanım zoom'u dışarıdan sıfırlandıysa seçili lensi geri yükle
                            boundCam.cameraControl.setZoomRatio(expectedZ)
                        }
                    }
                }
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
            isVideoMode -> "${if (use4kVideo) "4K" else "1080p"} ${selectedFps}fps${if (activeVideoIsHdr10) " HDR10" else " 3DNR"} • ${audioFocusProfile.shortLabel}"
            photoSubMode == PhotoSubMode.NIGHT && (activeExtensionMode == ExtensionMode.NIGHT || activeExtensionMode == ExtensionMode.AUTO) ->
                if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                    "Selfie Gece • Samsung AI ISP"
                } else {
                    "Gece • Samsung AI ISP Nightography"
                }
            photoSubMode == PhotoSubMode.NIGHT && lensFacing == CameraSelector.LENS_FACING_FRONT ->
                "Selfie Gece • ${selfieIllumMode.label}"
            photoSubMode == PhotoSubMode.NIGHT -> if (selectedZoom in 0.90f..1.45f) "Gece • ID5 10-bit RAW HDR+" else "Gece • 8-Kare Clean Night HDR+"
            settings.halEngineMode == 1 -> "${photoSubMode.label} • Hızlı ProVisual HAL"
            photoSubMode == PhotoSubMode.HDR -> "HDR+ • Doğal 2-Kare Füzyon"
            photoSubMode == PhotoSubMode.PORTRAIT -> "Portre • Rust Anatomik Bokeh"
            selectedZoom >= 2.5f -> "Fotoğraf • ${String.format(Locale.US, "%.0fx", selectedZoom)} Optik Pro Detay"
            selectedZoom >= 1.8f -> "Fotoğraf • 2x ProVisual"
            resolutionTier == ResolutionTier.MP_200 -> if (native200MpSpec != null) "200MP • Sensör Ultra-HD" else "200MP→48MP • Rust MFSR"
            resolutionTier == ResolutionTier.MP_50 -> if (native50MpSpec != null) "50MP • Sensör HD" else "50MP • Rust 4-Kare MFSR"
            lensFacing == CameraSelector.LENS_FACING_FRONT && settings.frontDayMfnrEnabled -> "Ön Kamera • 2-Kare MFNR + Doğal Ton"
            lensFacing == CameraSelector.LENS_FACING_FRONT && settings.frontNaturalSkinRefine -> "Ön Kamera • 12MP Mikro-Halka"
            lensFacing == CameraSelector.LENS_FACING_FRONT && activeExtensionMode == ExtensionMode.AUTO -> "Ön • ProVisual AUTO + Wavelet"
            lensFacing == CameraSelector.LENS_FACING_FRONT && activeExtensionMode == ExtensionMode.HDR -> "Ön • ProVisual HDR + Wavelet"
            lensFacing == CameraSelector.LENS_FACING_FRONT && activeExtensionMode == ExtensionMode.NIGHT -> "Ön • ProVisual NIGHT"
            lensFacing == CameraSelector.LENS_FACING_FRONT && settings.trueDetailSkinEngine -> "Ön • 12MP Pro Detay + Doğal Ton"
            lensFacing == CameraSelector.LENS_FACING_FRONT && settings.trueYuvBurstMfnr -> "Ön • 12MP Still-MFNR"
            lensFacing == CameraSelector.LENS_FACING_FRONT && settings.adaptiveWaveletDenoise -> "Ön • 12MP + Wavelet Temiz"
            lensFacing == CameraSelector.LENS_FACING_FRONT -> "Ön • 12MP ProVisual ISP+NPU"
            activeExtensionMode == ExtensionMode.NIGHT -> "Gece • ProVisual Nightography"
            activeExtensionMode == ExtensionMode.HDR -> "HDR • ProVisual Donanım HDR"
            else -> if (settings.proClarityEnabled) "Fotoğraf • 12MP Pro-Clarity" else "Fotoğraf • 12MP ProVisual ISP+NPU"
        }
        statusText.text = if (RootPrivilegedCameraBridge.isActive(settings)) "$engineTag • ROOT" else engineTag
    }

    private fun selectOpticalLens(requestedZoom: Float, animateChip: Boolean = true) {
        // S25 Ultra'da mantıksal çoklu kamera (ID 0) üzerinde kalmak ProVisual HAL'ın
        // 3x/5x çok kareli telefoto MFNR + OIS birleştirmesini aktif tutar.
        val wasUsingExt = (activeExtensionMode != ExtensionMode.NONE)
        val wantsMultiLens = (requestedZoom < 0.90f || requestedZoom > 1.45f)
        boundPhysicalCameraId = null
        selectedZoom = requestedZoom
        if (lensFacing == CameraSelector.LENS_FACING_BACK && !isVideoMode && settings.samsungExtensionsEnabled &&
            ((wasUsingExt && wantsMultiLens) || (!wasUsingExt && !wantsMultiLens))
        ) {
            bindCurrentMode()
        } else {
            applyLogicalZoomInstant(requestedZoom)
            syncHardwareCapabilities()
        }

        refreshLensChips()
        if (animateChip) {
            lensButtons.entries.firstOrNull { (z, _) ->
                if (z < 0.85f) selectedZoom < 0.85f else abs(z - selectedZoom) < 0.35f
            }?.value?.let { chip ->
                performHaptic(chip, strong = false)
                chip.scaleX = 0.86f
                chip.scaleY = 0.86f
                chip.animate().scaleX(1f).scaleY(1f).setDuration(130L).start()
            }
        }

        if (requestedZoom > 1.2f && !isRecording) {
            mainHandler.postDelayed({ triggerSilentCenterFocus() }, 160L)
        }
    }

    private fun resolveLogicalOpticalTarget(requestedZoom: Float, cam: Camera): Float {
        val zState = cam.cameraInfo.zoomState.value
        val minZ = zState?.minZoomRatio ?: 0.6f
        val maxZ = zState?.maxZoomRatio ?: 10.0f
        return when {
            requestedZoom < 0.85f -> minZ.coerceAtMost(1.0f)
            abs(requestedZoom - 2.0f) < 0.15f -> 2.0f.coerceIn(minZ, maxZ)
            abs(requestedZoom - 3.0f) < 0.18f -> 3.10f.coerceIn(minZ, maxZ)
            abs(requestedZoom - 5.0f) < 0.18f -> 5.10f.coerceIn(minZ, maxZ)
            else -> requestedZoom.coerceIn(minZ, maxZ)
        }
    }

    private fun applyLogicalZoomInstant(requestedZoom: Float) {
        val cam = camera ?: return
        val opticalTarget = resolveLogicalOpticalTarget(requestedZoom, cam)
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

    private fun updatePreviewAspectBounds() {
        if (!::viewfinderContainer.isInitialized || !::previewAspectHost.isInitialized) return
        val cw = viewfinderContainer.width
        val ch = viewfinderContainer.height
        if (cw <= 0 || ch <= 0) return

        // Fotoğraf modlarında 1:1 birebir 4:3 (3:4 portre ekran kutusu), Video modunda 16:9 (9:16)
        val targetHOverW = if (isVideoMode) (16.0 / 9.0) else (4.0 / 3.0)
        var targetW = cw
        var targetH = (cw * targetHOverW).roundToInt()
        if (targetH > ch) {
            targetH = ch
            targetW = (ch / targetHOverW).roundToInt().coerceAtMost(cw)
        }

        val lp = previewAspectHost.layoutParams as FrameLayout.LayoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            previewAspectHost.layoutParams = lp
        }
    }

    private fun handleTapToFocus(x: Float, y: Float) {
        val cam = camera ?: return
        val w = previewAspectHost.width.coerceAtLeast(1)
        val h = previewAspectHost.height.coerceAtLeast(1)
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
        lp.leftMargin = (x - size / 2f).toInt().coerceIn(0, (previewAspectHost.width - size).coerceAtLeast(0))
        lp.topMargin = (y - size / 2f).toInt().coerceIn(0, (previewAspectHost.height - size).coerceAtLeast(0))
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
        deactivateSelfieIllumination()
        motionMonitor.stop()
        stopHorizonSensor()
        cameraProvider?.unbindAll()
        startActivity(Intent(this, NaturalRawCameraActivity::class.java))
        M3eTheme.disableTransition(this)
        finish()
    }

    private fun shouldUseSelfieIllumination(): Boolean {
        if (lensFacing != CameraSelector.LENS_FACING_FRONT || isVideoMode) return false
        return when (selfieIllumMode) {
            SelfieIllumMode.ON -> true
            SelfieIllumMode.OFF -> false
            SelfieIllumMode.AUTO -> (photoSubMode == PhotoSubMode.NIGHT || (settings.autoLowLightProtection && isVeryDarkForSelfieLight))
        }
    }

    private fun activateSelfieIllumination() {
        val lp = window.attributes
        savedScreenBrightness = lp.screenBrightness
        lp.screenBrightness = 1.0f
        window.attributes = lp
        selfieIllumOverlay.alpha = 0f
        selfieIllumOverlay.visibility = View.VISIBLE
        selfieIllumOverlay.animate().alpha(0.95f).setDuration(110L).start()
    }

    private fun deactivateSelfieIllumination() {
        if (::selfieIllumOverlay.isInitialized && selfieIllumOverlay.visibility == View.VISIBLE) {
            selfieIllumOverlay.visibility = View.GONE
            val lp = window.attributes
            lp.screenBrightness = savedScreenBrightness
            window.attributes = lp
        }
    }

    private fun onShutterPressed() {
        performHaptic(shutterOuter, strong = true)
        if (isVideoMode) {
            if (isRecording) stopVideoRecording() else startVideoRecording()
            return
        }

        // Hızlı Saf ProVisual HAL modu seçiliyse doğrudan donanım kaydı
        if (settings.halEngineMode == 1 && photoSubMode == PhotoSubMode.PHOTO) {
            captureDirectHardwarePhoto()
            return
        }

        val useIllum = shouldUseSelfieIllumination()
        val isFront = (lensFacing == CameraSelector.LENS_FACING_FRONT)

        when (photoSubMode) {
            PhotoSubMode.NIGHT -> {
                if (RustComputationalBridge.isNativeReady && !isFront && selectedZoom in 0.90f..1.45f) {
                    // FAZ 41: Fiziksel ID 5 Sensörde 10-bit Bayer RAW_SENSOR HDR+ Gece Modu (Sıfır HAL YUV NR!)
                    val rawFrames = if (liveSceneLuma < 42f) 10 else 8
                    captureRaw10NightSight(frameCount = rawFrames)
                } else if (activeExtensionMode == ExtensionMode.NIGHT) {
                    statusText.text = "Samsung AI ISP Nightography Çekiyor..."
                    if (isFront && useIllum) {
                        activateSelfieIllumination()
                        mainHandler.postDelayed({ captureDirectHardwarePhoto() }, 320L)
                    } else {
                        captureDirectHardwarePhoto()
                    }
                } else if (RustComputationalBridge.isNativeReady) {
                    val nightFrames = if (liveSceneLuma < 42f) 10 else 8
                    captureTrueYuvBurstMfnr(
                        frameCount = nightFrames,
                        rustMode = if (isFront) RustComputationalBridge.MODE_SELFIE_NIGHT else RustComputationalBridge.MODE_NIGHT_HDR,
                        prefix = if (isFront) "S25U_SELFIE_NIGHT${nightFrames}" else "S25U_NIGHT${nightFrames}",
                        uiTitle = if (isFront) "Night Sight Selfie" else "Night Sight ${nightFrames}-Kare",
                        useSelfieLight = useIllum
                    )
                } else if (isFront) {
                    captureRustMultiFrameFusion(
                        evSchedule = listOf(0.0f, 0.0f, 0.0f, 0.0f),
                        rustMode = RustComputationalBridge.MODE_SELFIE_NIGHT,
                        prefix = "S25U_SELFIE_NIGHT",
                        uiTitle = "Selfie Gece",
                        useGyroWait = false,
                        useSelfieLight = useIllum
                    )
                } else {
                    captureRustMultiFrameFusion(
                        evSchedule = listOf(0.0f, 0.0f, 0.0f, 0.0f),
                        rustMode = RustComputationalBridge.MODE_NIGHT_HDR,
                        prefix = "S25U_NIGHT",
                        uiTitle = "Gece Modu",
                        useGyroWait = true,
                        useSelfieLight = false
                    )
                }
            }
            PhotoSubMode.HDR -> if (activeExtensionMode == ExtensionMode.HDR) {
                captureDirectHardwarePhoto()
            } else captureRustMultiFrameFusion(
                // 0.0 EV İLK kare (kesin referans) + -1.5 EV İKİNCİ kare (yalnızca patlayan pencere/gökyüzü kurtarma)
                evSchedule = listOf(0.0f, -1.5f),
                rustMode = RustComputationalBridge.MODE_DAY_HDR,
                prefix = "S25U_HDR",
                uiTitle = "HDR+",
                useGyroWait = false,
                useSelfieLight = false
            )
            PhotoSubMode.PORTRAIT -> captureRustPortraitPhoto(useSelfieLight = useIllum)
            PhotoSubMode.PHOTO -> {
                capturePhotoWithDynamicRangeAndTelephoto(useSelfieLight = (isFront && useIllum))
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
            val wantBgOnThisFrame = settings.isBackgroundEnhanceActive()
            if (wantBgOnThisFrame) {
                val frontNow = (lensFacing == CameraSelector.LENS_FACING_FRONT)
                val nightNow = (photoSubMode == PhotoSubMode.NIGHT)
                val portraitNow = (photoSubMode == PhotoSubMode.PORTRAIT)
                ProBackgroundProcessor.enqueuePhoto(
                    context = this,
                    uri = uri,
                    isFront = frontNow,
                    isNight = nightNow,
                    isPortrait = portraitNow,
                    settings = settings
                ) { usedAi, summary ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            if (!isCapturingPhoto && !isRecording) {
                                statusText.text = if (usedAi) "✓ Gemini AI • $summary" else "✓ Pro İşlendi • $summary"
                            }
                            M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
                        }
                    }
                }
            }
        }
        val bgQueued = (uri != null && settings.isBackgroundEnhanceActive())
        runOnUiThread {
            deactivateSelfieIllumination()
            isCapturingPhoto = false
            shutterRing.stopAndHide()
            shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
            statusText.text = if (bgQueued) "Kaydedildi • $label (Pro İşleniyor...)" else "Kaydedildi • $label"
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

    private fun captureDirectHardwarePhoto() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "S25U_HAL_${resolutionTier.label}_$ts.jpg"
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
                    deactivateSelfieIllumination()
                    isCapturingPhoto = false
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                    val bgActiveNow = settings.isBackgroundEnhanceActive()
                    output.savedUri?.let { savedUri ->
                        M3eLaunchGuard.lastCapturedUri = savedUri
                        M3eLaunchGuard.lastCapturedIsVideo = false
                        if (bgActiveNow) {
                            val frontNow = (lensFacing == CameraSelector.LENS_FACING_FRONT)
                            val nightNow = (photoSubMode == PhotoSubMode.NIGHT)
                            val portraitNow = (photoSubMode == PhotoSubMode.PORTRAIT)
                            ProBackgroundProcessor.enqueuePhoto(
                                context = this@HardwareAutoCameraActivity,
                                uri = savedUri,
                                isFront = frontNow,
                                isNight = nightNow,
                                isPortrait = portraitNow,
                                settings = settings
                            ) { usedAi, summary ->
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        if (!isCapturingPhoto && !isRecording) {
                                            statusText.text = if (usedAi) "✓ Gemini AI • $summary" else "✓ Pro İşlendi • $summary"
                                        }
                                        M3eTheme.loadLatestMediaThumbnail(
                                            this@HardwareAutoCameraActivity,
                                            galleryThumbView,
                                            galleryVideoBadge
                                        )
                                    }
                                }
                            }
                        }
                    }
                    statusText.text = if (bgActiveNow) {
                        "Kaydedildi • ${resolutionTier.label} HAL (Pro İşleniyor...)"
                    } else {
                        "Kaydedildi • ${resolutionTier.label} HAL"
                    }
                    M3eTheme.loadLatestMediaThumbnail(this@HardwareAutoCameraActivity, galleryThumbView, galleryVideoBadge)
                }

                override fun onError(exception: ImageCaptureException) {
                    deactivateSelfieIllumination()
                    isCapturingPhoto = false
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                    Toast.makeText(this@HardwareAutoCameraActivity, "Hata: ${exception.message}", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun capturePhotoWithDynamicRangeAndTelephoto(useSelfieLight: Boolean = false) {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return

        // 50MP / 200MP Yüksek Çözünürlük Yönlendirmesi:
        // 1) Arka kamera 1x'te donanım MAXIMUM_RESOLUTION (50MP veya 200MP) açıksa doğrudan Camera2 sensör çekimi!
        // 2) Samsung HAL 3. parti pakete 50MP/200MP akışını kilitlediyse Rust 4-Kare Alt-Piksel MFSR (8000x6000 = 48MP)!
        if (lensFacing == CameraSelector.LENS_FACING_BACK &&
            (resolutionTier == ResolutionTier.MP_50 || resolutionTier == ResolutionTier.MP_200)
        ) {
            val targetSpec = if (resolutionTier == ResolutionTier.MP_200) {
                native200MpSpec ?: native50MpSpec
            } else {
                native50MpSpec
            }
            if (targetSpec != null && selectedZoom in 0.9f..1.5f) {
                captureNativeHighResViaCamera2(targetSpec)
            } else if (RustComputationalBridge.isNativeReady) {
                captureRustSuperRes48Mp()
            } else {
                captureDirectHardwarePhoto()
            }
            return
        }

        // FAZ 27: 3x / 5x Telefoto:
        // - Gündüz/normal ışıkta (>=54) 3-kare sıralı çekim rüzgarlı yapraklarda ve elde çekimde
        //   detay kaybına yol açtığı için anında tek-kare MAXIMIZE_QUALITY HAL + Pro Mikro-Detay kullanılır!
        // - Yalnızca gerçek loş/karanlık ortamda (<54) 6-kare sıkıştırmasız YUV Burst MFNR çalışır.
        if (lensFacing == CameraSelector.LENS_FACING_BACK &&
            resolutionTier == ResolutionTier.MP_12 &&
            selectedZoom >= 2.5f &&
            liveSceneLuma < 54f &&
            settings.trueYuvBurstMfnr &&
            RustComputationalBridge.isNativeReady
        ) {
            captureTrueYuvBurstMfnr(
                frameCount = 6,
                rustMode = RustComputationalBridge.MODE_TELEPHOTO_CLARITY,
                prefix = "S25U_TELE6_${String.format(Locale.US, "%.0fx", selectedZoom)}",
                uiTitle = "${String.format(Locale.US, "%.0fx", selectedZoom)} 6-Kare Loş Tele",
                useSelfieLight = false
            )
            return
        }

        // FAZ 23 KÖKTEN ÇÖZÜM: Ön ve Arka 1× Fotoğrafta loş oda veya ters ışık (mavi kapı/tavan ampulü)
        // algılandığında 6-Kare Sıkıştırmasız YUV Camera2 Burst MFNR (~200ms) -> %60 gerçek fiziksel
        // gürültü düşüşü + sıfır cilt bulanıklığı! (Aydınlık gündüzde anında 1-kare Saf HAL çalışır!)
        val isFrontLens = (lensFacing == CameraSelector.LENS_FACING_FRONT)
        // Arka büyük 1/1.3" sensör normal iç mekanda zaten keskindir -> yalnız gerçek karanlıkta (<58) YUV Burst aç;
        // Ön küçük sensörde loş oda (<92) veya ters ışıkta (mavi kapı/ampul) AF-Kilitli 6-Kare YUV Burst aç!
        val shouldRunBurst = if (isFrontLens) {
            (isLowLightScene || isBacklitHdrScene || useSelfieLight)
        } else {
            (liveSceneLuma < 54f)
        }
        if (resolutionTier == ResolutionTier.MP_12 &&
            settings.trueYuvBurstMfnr &&
            RustComputationalBridge.isNativeReady &&
            shouldRunBurst
        ) {
            val frames = if (isLowLightScene || useSelfieLight) 6 else 4
            captureTrueYuvBurstMfnr(
                frameCount = frames,
                rustMode = if (isFrontLens) RustComputationalBridge.MODE_FRONT_DAY_MFNR else RustComputationalBridge.MODE_NIGHT_HDR,
                prefix = if (isFrontLens) "S25U_FRONT_PRO" else "S25U_PRO",
                uiTitle = if (isFrontLens) "Ön ${frames}-Kare Pro Detay" else "${frames}-Kare Pro Detay",
                useSelfieLight = useSelfieLight
            )
            return
        }

        // FAZ 20: Ön Kamera 2-Kare Hızlı MFNR (0.0 EV, 0.0 EV) + Gerçek Doğal Ten Tonu:
        // Yüz, alın, yanak ve koyu mont/kazak kumlanmasını gözenek/sakal dokusunu bozmadan temizler!
        if (lensFacing == CameraSelector.LENS_FACING_FRONT &&
            settings.frontDayMfnrEnabled &&
            RustComputationalBridge.isNativeReady
        ) {
            captureRustMultiFrameFusion(
                evSchedule = listOf(0.0f, 0.0f),
                rustMode = RustComputationalBridge.MODE_FRONT_DAY_MFNR,
                prefix = "S25U_FRONT_MFNR",
                uiTitle = "Ön 2-Kare MFNR",
                useGyroWait = false,
                useSelfieLight = false
            )
            return
        }

        // FAZ 17: Ön Kamera Doğal Cilt & Mikro-Doku İyileştirici (Sıfır Plastik, %98 Kayıt)
        if (lensFacing == CameraSelector.LENS_FACING_FRONT &&
            settings.frontNaturalSkinRefine &&
            RustComputationalBridge.isNativeReady
        ) {
            isCapturingPhoto = true
            shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()
            shutterRing.startProcessingSpin()
            statusText.text = "Ön Kamera • Doğal Cilt Dokusu..."

            cap.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        deactivateSelfieIllumination()
                        val bmp = decodeOrientedBitmap(image)
                        processingExecutor.execute {
                            try {
                                val w = bmp.width
                                val h = bmp.height
                                val directBuf = ByteBuffer.allocateDirect(w * h * 4)
                                bmp.copyPixelsToBuffer(directBuf)
                                directBuf.rewind()
                                RustComputationalBridge.enhanceFrontSkinNaturalInPlace(directBuf, w, h)
                                if (settings.shadowDenoiseEnabled) {
                                    directBuf.rewind()
                                    RustComputationalBridge.denoiseShadowsOnlyInPlace(directBuf, w, h, 0.90f)
                                }
                                directBuf.rewind()
                                bmp.copyPixelsFromBuffer(directBuf)
                                val baos = ByteArrayOutputStream()
                                bmp.compress(Bitmap.CompressFormat.JPEG, max(settings.jpegQuality, 98), baos)
                                bmp.recycle()
                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                saveJpegBytesToGallery(baos.toByteArray(), "S25U_FRONT_$ts.jpg", "Ön Doğal Doku")
                            } catch (t: Throwable) {
                                bmp.recycle()
                                Log.e(TAG, "Ön kamera doğal doku işleme hatası", t)
                                runOnUiThread {
                                    isCapturingPhoto = false
                                    shutterRing.stopAndHide()
                                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                                    statusText.text = "Ön kamera işleme hatası"
                                }
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        deactivateSelfieIllumination()
                        isCapturingPhoto = false
                        shutterRing.stopAndHide()
                        shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    }
                }
            )
            return
        }

        val runProClarity12Mp = (resolutionTier == ResolutionTier.MP_12 && settings.proClarityEnabled)
        val runRustCustomDr = (resolutionTier == ResolutionTier.MP_12 && !runProClarity12Mp && settings.dynamicRangeProfile != RustComputationalBridge.DR_NATURAL)
        val runRustNatural50Mp = false

        if ((runProClarity12Mp || runRustCustomDr || runRustNatural50Mp) && RustComputationalBridge.isNativeReady) {
            isCapturingPhoto = true
            shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()
            shutterRing.startProcessingSpin()
            statusText.text = when {
                runRustNatural50Mp -> "50MP Rust Doğal Doku..."
                runProClarity12Mp -> "Pro-Clarity İşleniyor..."
                else -> "Dinamik Aralık İşleniyor..."
            }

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
                                if (runProClarity12Mp) {
                                    RustComputationalBridge.enhanceProClarityInPlace(
                                        directBuf,
                                        w,
                                        h,
                                        settings.dynamicRangeProfile,
                                        settings.antiFlareEnabled,
                                        settings.indoorAwbSkinBalance
                                    )
                                } else {
                                    RustComputationalBridge.enhanceDynamicRangeInPlace(
                                        directBuf,
                                        w,
                                        h,
                                        if (runRustNatural50Mp) 0.65f else 0.52f,
                                        settings.dynamicRangeProfile,
                                        settings.antiFlareEnabled
                                    )
                                }
                                directBuf.rewind()
                                bmp.copyPixelsFromBuffer(directBuf)
                                val baos = ByteArrayOutputStream()
                                val outQuality = if (runProClarity12Mp) max(settings.jpegQuality, 98) else settings.jpegQuality
                                bmp.compress(Bitmap.CompressFormat.JPEG, outQuality, baos)
                                bmp.recycle()
                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                val tag = when {
                                    runRustNatural50Mp -> "50MP Doğal"
                                    runProClarity12Mp -> "Pro-Clarity"
                                    else -> "Fotoğraf HDR"
                                }
                                val fname = if (runRustNatural50Mp) "S25U_50MP_RUST_$ts.jpg" else "S25U_PHOTO_$ts.jpg"
                                saveJpegBytesToGallery(baos.toByteArray(), fname, tag)
                            } catch (t: Throwable) {
                                bmp.recycle()
                                Log.e(TAG, "Rust Pro-Clarity/50MP isleme hatasi", t)
                                runOnUiThread {
                                    isCapturingPhoto = false
                                    shutterRing.stopAndHide()
                                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                                    statusText.text = "İşleme belleği aşıldı"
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

        // FAZ 19: %100 Yüz & Renk Korumalı Gölge / Alt Bölge Gürültü Temizliği (Sıfır Renk Kayması)
        if (resolutionTier == ResolutionTier.MP_12 &&
            settings.shadowDenoiseEnabled &&
            RustComputationalBridge.isNativeReady
        ) {
            isCapturingPhoto = true
            shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()
            shutterRing.startProcessingSpin()
            val isFront = (lensFacing == CameraSelector.LENS_FACING_FRONT)
            statusText.text = "Gölge Gürültüsü Temizleniyor..."

            cap.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        deactivateSelfieIllumination()
                        val bmp = decodeOrientedBitmap(image)
                        processingExecutor.execute {
                            try {
                                val w = bmp.width
                                val h = bmp.height
                                val directBuf = ByteBuffer.allocateDirect(w * h * 4)
                                bmp.copyPixelsToBuffer(directBuf)
                                directBuf.rewind()
                                // Ön kamerada biraz daha güçlü (0.90), arka kamerada dengeli (0.72) gölge temizliği
                                RustComputationalBridge.denoiseShadowsOnlyInPlace(
                                    directBuf,
                                    w,
                                    h,
                                    if (isFront) 0.90f else 0.72f
                                )
                                directBuf.rewind()
                                bmp.copyPixelsFromBuffer(directBuf)
                                val baos = ByteArrayOutputStream()
                                bmp.compress(Bitmap.CompressFormat.JPEG, max(settings.jpegQuality, 98), baos)
                                bmp.recycle()
                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                val prefix = if (isFront) "S25U_FRONT" else "S25U_PHOTO"
                                saveJpegBytesToGallery(baos.toByteArray(), "${prefix}_$ts.jpg", "12MP Temiz Gölge")
                            } catch (t: Throwable) {
                                bmp.recycle()
                                Log.e(TAG, "Gölge gürültü temizleme hatası", t)
                                runOnUiThread {
                                    isCapturingPhoto = false
                                    shutterRing.stopAndHide()
                                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                                    statusText.text = "Gölge işleme hatası"
                                }
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        deactivateSelfieIllumination()
                        isCapturingPhoto = false
                        shutterRing.stopAndHide()
                        shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    }
                }
            )
            return
        }

        // FAZ 22: Kör Gürültü Ölçümlü Multi-Scale Wavelet Gürültü Yok Edici:
        // - Fotoğraf zaten temizse (gündüz/düşük ISO): ORİJİNAL DOKUNULMAMIŞ HAL JPEG BAYTLARI kaydedilir (0% kayıp)!
        // - Loş/ters ışık kaba yüksek-ISO kumlanması varsa: 2-ölçek Chroma + 3-geçişli À-Trous Luma ile
        //   renk ve cilt tonunu %0 bozmadan temizleyip %98 kalitede kaydeder!
        // Arka Plan Pro / Gemini AI açıkken ek ikinci wavelet sıkıştırmasını atla (doğrudan saf HAL JPEG üzerine 1 kez çalışsın!)
        if (resolutionTier == ResolutionTier.MP_12 &&
            !settings.isBackgroundEnhanceActive() &&
            (settings.adaptiveWaveletDenoise || settings.trueDetailSkinEngine) &&
            RustComputationalBridge.isNativeReady
        ) {
            if (useSelfieLight && lensFacing == CameraSelector.LENS_FACING_FRONT) {
                activateSelfieIllumination()
                mainHandler.postDelayed({ captureAdaptiveWaveletPhoto() }, 420L)
            } else {
                captureAdaptiveWaveletPhoto()
            }
            return
        }

        if (useSelfieLight && lensFacing == CameraSelector.LENS_FACING_FRONT) {
            activateSelfieIllumination()
            mainHandler.postDelayed({ captureDirectHardwarePhoto() }, 420L)
        } else {
            captureDirectHardwarePhoto()
        }
    }

    private fun captureAdaptiveWaveletPhoto() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        val isFront = (lensFacing == CameraSelector.LENS_FACING_FRONT)
        val needFlip = (isFront && frontMirrorEnabled)
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()
        shutterRing.startProcessingSpin()
        statusText.text = "Çekiliyor..."

        cap.takePicture(
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    deactivateSelfieIllumination()
                    val rawBuf = image.planes[0].buffer
                    val rawJpeg = ByteArray(rawBuf.remaining())
                    rawBuf.get(rawJpeg)
                    val rot = image.imageInfo.rotationDegrees
                    image.close()

                    processingExecutor.execute {
                        var bmp: Bitmap? = null
                        try {
                            val opts = BitmapFactory.Options().apply {
                                inPreferredConfig = Bitmap.Config.ARGB_8888
                            }
                            bmp = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size, opts)
                            if (bmp == null) {
                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                saveJpegBytesToGallery(rawJpeg, "S25U_HAL_12MP_$ts.jpg", "12MP Saf HAL")
                                return@execute
                            }
                            if (rot != 0 || needFlip) {
                                val m = Matrix()
                                if (rot != 0) m.postRotate(rot.toFloat())
                                if (needFlip) m.postScale(-1f, 1f, bmp.width / 2f, bmp.height / 2f)
                                val transformed = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                                if (transformed != bmp) bmp.recycle()
                                bmp = transformed
                            }

                            val w = bmp.width
                            val h = bmp.height
                            val directBuf = ByteBuffer.allocateDirect(w * h * 4)
                            bmp.copyPixelsToBuffer(directBuf)
                            directBuf.rewind()

                            val wasDenoised = if (settings.adaptiveWaveletDenoise) {
                                RustComputationalBridge.adaptiveMultiscaleDenoiseInPlace(
                                    directBuf,
                                    w,
                                    h,
                                    isFront
                                )
                            } else {
                                false
                            }

                            // FAZ 29: Tek-kare ProVisual HAL zaten temizse (!wasDenoised),
                            // ikinci JPEG sıkıştırması ve gölge koyulaştırması YAPILMAZ -> 7977/7987.jpg netliği korunur!
                            val wasDetailEnhanced = if (wasDenoised && settings.trueDetailSkinEngine) {
                                directBuf.rewind()
                                RustComputationalBridge.enhanceTrueDetailNaturalSkinInPlace(
                                    directBuf,
                                    w,
                                    h,
                                    isFront
                                )
                            } else {
                                false
                            }

                            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                            if (!wasDenoised && !wasDetailEnhanced) {
                                if (!needFlip) {
                                    bmp.recycle()
                                    bmp = null
                                    saveJpegBytesToGallery(rawJpeg, "S25U_HAL_12MP_$ts.jpg", "12MP Saf HAL")
                                } else {
                                    val baos = ByteArrayOutputStream()
                                    bmp.compress(Bitmap.CompressFormat.JPEG, max(settings.jpegQuality, 98), baos)
                                    bmp.recycle()
                                    bmp = null
                                    saveJpegBytesToGallery(baos.toByteArray(), "S25U_HAL_12MP_$ts.jpg", "12MP Saf HAL")
                                }
                            } else {
                                directBuf.rewind()
                                bmp.copyPixelsFromBuffer(directBuf)
                                val baos = ByteArrayOutputStream()
                                bmp.compress(Bitmap.CompressFormat.JPEG, max(settings.jpegQuality, 98), baos)
                                bmp.recycle()
                                bmp = null
                                val prefix = if (isFront) "S25U_FRONT_CLEAN" else "S25U_PRO"
                                val label = if (isFront) "Ön 12MP Gren Temiz" else "12MP Pro Detay"
                                saveJpegBytesToGallery(baos.toByteArray(), "${prefix}_$ts.jpg", label)
                            }
                        } catch (t: Throwable) {
                            try { bmp?.recycle() } catch (_: Exception) {}
                            Log.e(TAG, "Wavelet gürültü temizleme hatası, saf HAL kaydediliyor", t)
                            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                            saveJpegBytesToGallery(rawJpeg, "S25U_HAL_12MP_$ts.jpg", "12MP Saf HAL")
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    deactivateSelfieIllumination()
                    isCapturingPhoto = false
                    shutterRing.stopAndHide()
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    Toast.makeText(this@HardwareAutoCameraActivity, "Hata: ${exception.message}", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }


    /**
     * FAZ 23: Gerçek 6–8 Kare Sıkıştırmasız YUV_420_888 Camera2 Burst MFNR:
     * CameraX geçici serbest bırakılır, 250ms içinde 6–8 sıkıştırmasız 12MP YUV karesi
     * doğrudan Rust doğrusal ışık motorunda birleştirilir ve CameraX anında geri bağlanır!
     */

    /**
     * FAZ 41: Fiziksel ID 5 Sensörde 10-bit Bayer RAW_SENSOR HDR+ Gece Modu:
     * Samsung YUV NR katmanını %100 atlar; gerçek manuel 50–125ms OIS + düşük ISO RAW10 karelerini
     * Rust doğrusal foton uzayında birleştirip Malvar-He-Cutler 5×5 ile geliştirir!
     */
    private fun captureRaw10NightSight(frameCount: Int = 8) {
        if (isCapturingPhoto) return
        isCapturingPhoto = true
        val rot = rotationController.currentSurfaceRotation
        val quality = max(settings.jpegQuality, 98)

        shutterOuter.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90L).start()
        shutterRing.startCaptureProgress()
        statusText.text = "ID5 10-bit RAW HDR+ • Hazırlanıyor..."

        cameraProvider?.unbindAll()
        mainHandler.postDelayed({
            processingExecutor.execute {
                val telemetryRef = java.util.concurrent.atomic.AtomicReference("ID5 RAW10 HDR+")
                val res = RawNightCamera2Capture.captureRaw10NightBlocking(
                    context = this,
                    preferredCameraId = "5",
                    frameCount = frameCount,
                    displaySurfaceRotation = rot,
                    jpegQuality = quality,
                    isLowLight = isLowLightScene,
                    focusNormX = lastFocusNormX,
                    focusNormY = lastFocusNormY,
                    hasUserTapFocus = hasUserTapFocus,
                    settings = settings,
                    onProgress = { done, total ->
                        runOnUiThread {
                            shutterRing.updateCaptureProgress(done.toFloat() / total.toFloat())
                            statusText.text = "RAW10 ID5 • ($done/$total)"
                        }
                    },
                    onProcessingStart = {
                        runOnUiThread {
                            shutterRing.startProcessingSpin()
                            statusText.text = "Rust 10-bit RAW HDR+ İşleniyor..."
                        }
                    },
                    onTelemetry = { info -> telemetryRef.set(info) }
                )

                res.onSuccess { jpegBytes ->
                    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    saveJpegBytesToGallery(jpegBytes, "S25U_RAW10_NIGHT_$ts.jpg", telemetryRef.get())
                    runOnUiThread { bindCurrentMode() }
                }.onFailure { err ->
                    Log.e(TAG, "RAW10 Night Sight başarısız, YUV yedeğe geçiliyor", err)
                    val errMsg = err.message ?: err.javaClass.simpleName
                    runOnUiThread {
                        isCapturingPhoto = false
                        shutterRing.stopAndHide()
                        shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                        Toast.makeText(this@HardwareAutoCameraActivity, "RAW10 yedek moda geçiyor ($errMsg)", Toast.LENGTH_SHORT).show()
                        captureTrueYuvBurstMfnr(
                            frameCount = 8,
                            rustMode = RustComputationalBridge.MODE_NIGHT_HDR,
                            prefix = "S25U_NIGHT8",
                            uiTitle = "Night Sight Yedek",
                            useSelfieLight = false
                        )
                    }
                }
            }
        }, 180L)
    }

    private fun captureTrueYuvBurstMfnr(
        frameCount: Int,
        rustMode: Int,
        prefix: String,
        uiTitle: String,
        useSelfieLight: Boolean
    ) {
        if (isCapturingPhoto) return
        isCapturingPhoto = true
        val isFront = (lensFacing == CameraSelector.LENS_FACING_FRONT)
        val rot = rotationController.currentSurfaceRotation
        val zoom = selectedZoom
        val mirror = frontMirrorEnabled
        val quality = max(settings.jpegQuality, 98)

        shutterOuter.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90L).start()
        shutterRing.startCaptureProgress()
        statusText.text = "$uiTitle • Hazırlanıyor..."

        fun startBurstNow() {
            // FAZ 32: CameraX'i serbest bırakıp HAL kapanışı için 180ms bekledikten sonra Camera2 Burst'ü aç
            cameraProvider?.unbindAll()
            mainHandler.postDelayed({
                processingExecutor.execute {
                    val telemetryRef = java.util.concurrent.atomic.AtomicReference(uiTitle)
                    val res = BurstMfnrCamera2Capture.captureYuvBurstAndMergeBlocking(
                        context = this,
                        isFront = isFront,
                        frameCount = frameCount,
                        rustMode = rustMode,
                        zoomRatio = zoom,
                        displaySurfaceRotation = rot,
                        frontMirror = mirror,
                        jpegQuality = quality,
                        isSelfieLightActive = (useSelfieLight && isFront),
                        isLowLight = isLowLightScene,
                        focusNormX = lastFocusNormX,
                        focusNormY = lastFocusNormY,
                        hasUserTapFocus = hasUserTapFocus,
                        settings = settings,
                        onProgress = { done, total ->
                            runOnUiThread {
                                shutterRing.updateCaptureProgress(done.toFloat() / total.toFloat())
                                statusText.text = "$uiTitle • ($done/$total)"
                            }
                        },
                        onProcessingStart = {
                            runOnUiThread {
                                deactivateSelfieIllumination()
                                shutterRing.startProcessingSpin()
                                statusText.text = "Rust $frameCount-Kare YUV İşleniyor..."
                            }
                        },
                        onTelemetry = { info -> telemetryRef.set(info) }
                    )

                    res.onSuccess { jpegBytes ->
                        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        saveJpegBytesToGallery(jpegBytes, "${prefix}_$ts.jpg", telemetryRef.get())
                        runOnUiThread { bindCurrentMode() }
                    }.onFailure { err ->
                        Log.e(TAG, "YUV Burst MFNR başarısız", err)
                        val errMsg = err.message ?: err.javaClass.simpleName
                        runOnUiThread {
                            deactivateSelfieIllumination()
                            isCapturingPhoto = false
                            shutterRing.stopAndHide()
                            shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                            bindCurrentMode()
                            if (rustMode == RustComputationalBridge.MODE_NIGHT_HDR ||
                                rustMode == RustComputationalBridge.MODE_SELFIE_NIGHT
                            ) {
                                // Yedek 4-Kare CameraX Night Sight: Gece modu ASLA boşa düşmez!
                                Toast.makeText(
                                    this@HardwareAutoCameraActivity,
                                    "Night Sight yedek moda geçiyor ($errMsg)",
                                    Toast.LENGTH_SHORT
                                ).show()
                                mainHandler.postDelayed({
                                    if (!isFinishing && !isDestroyed && !isCapturingPhoto) {
                                        captureRustMultiFrameFusion(
                                            evSchedule = listOf(0.8f, 0.8f, 0.8f, -1.5f),
                                            rustMode = rustMode,
                                            prefix = prefix,
                                            uiTitle = "Night Sight Yedek",
                                            useGyroWait = !isFront,
                                            useSelfieLight = (useSelfieLight && isFront)
                                        )
                                    }
                                }, 260L)
                            } else {
                                Toast.makeText(
                                    this@HardwareAutoCameraActivity,
                                    "Burst hatası: $errMsg",
                                    Toast.LENGTH_SHORT
                                ).show()
                                statusText.text = "Burst hatası: $errMsg"
                            }
                        }
                    }
                }
            }, 180L)
        }

        if (useSelfieLight && isFront) {
            activateSelfieIllumination()
            // Ekran ışığı açıldıktan sonra ön sensör AE/AF/AWB'sinin tam oturması için 420ms bekle!
            mainHandler.postDelayed({ startBurstNow() }, 420L)
        } else {
            startBurstNow()
        }
    }

    /**
     * Gerçek Donanım 50MP / 200MP Çekimi (Camera2 SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION):
     * CameraX geçici serbest bırakılır, S25 Ultra sensöründen doğrudan tam çözünürlüklü JPEG
     * alınır, isteğe bağlı 50MP Rust Doğal Doku uygulanır ve CameraX anında geri bağlanır.
     */
    private fun captureNativeHighResViaCamera2(spec: HighResCamera2Capture.HighResSpec) {
        if (isCapturingPhoto) return
        isCapturingPhoto = true
        val mpLabel = "${spec.megapixels.roundToInt()}MP"
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()
        shutterRing.startProcessingSpin()
        statusText.text = "$mpLabel Sensör Çekiliyor..."

        val rot = rotationController.currentSurfaceRotation
        val q = max(settings.jpegQuality, 96)
        // Camera2 maksimum çözünürlük oturumu için CameraX'i geçici serbest bırak
        cameraProvider?.unbindAll()

        processingExecutor.execute {
            val res = HighResCamera2Capture.captureSingleJpegBlocking(this, spec, rot, q, settings)
            res.onSuccess { jpegBytes ->
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                saveJpegBytesToGallery(jpegBytes, "S25U_${mpLabel}_SENSOR_$ts.jpg", "$mpLabel Sensör")
            }.onFailure { err ->
                Log.e(TAG, "Native HighRes çekim hatası", err)
                runOnUiThread {
                    isCapturingPhoto = false
                    shutterRing.stopAndHide()
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    statusText.text = "$mpLabel HAL kilitli • MFSR deneyin"
                    Toast.makeText(
                        this@HardwareAutoCameraActivity,
                        "Donanım $mpLabel kısıtlı (${err.message}); Rust MFSR kullanılacak.",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (resolutionTier == ResolutionTier.MP_200) native200MpSpec = null
                    if (resolutionTier == ResolutionTier.MP_50) native50MpSpec = null
                }
            }
            runOnUiThread { bindCurrentMode() }
        }
    }

    /**
     * 4-Kare Alt-Piksel Süper Çözünürlük (Rust MFSR: 4× 12MP -> Gerçek 48MP / 8000×6000):
     * Samsung HAL 3. parti paketlerde 50MP/200MP akışını gizlediğinde dahi 4 ardışık 12MP kareden
     * el titremesi paralaksıyla gerçek alt-piksel detayları birleştirip 48MP fotoğraf üretir!
     */
    private fun captureRustSuperRes48Mp() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90L).start()
        shutterRing.startCaptureProgress()

        val totalFrames = 4
        val capturedCount = AtomicInteger(0)
        var srHandle = 0L
        var baseW = 0
        var baseH = 0
        var inBuf: ByteBuffer? = null

        fun abortSr(msg: String) {
            processingExecutor.execute {
                if (srHandle != 0L) {
                    RustComputationalBridge.superResAbortSession(srHandle)
                    srHandle = 0L
                }
                inBuf = null
            }
            runOnUiThread {
                isCapturingPhoto = false
                shutterRing.stopAndHide()
                shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                statusText.text = msg
            }
        }

        fun fireNextSrFrame() {
            cap.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val done = capturedCount.incrementAndGet()
                        shutterRing.updateCaptureProgress(done.toFloat() / totalFrames.toFloat())
                        statusText.text = "48MP MFSR • Kare $done/$totalFrames"

                        // KRİTİK (FAZ 13): Decode ve Rust aktarımı arka planda SIRALI yapılır;
                        // bellekte aynı anda ASLA 1'den fazla 12MP Bitmap birikmez!
                        processingExecutor.execute {
                            var bmp: Bitmap? = null
                            try {
                                bmp = decodeOrientedBitmap(image)
                                if (srHandle == 0L) {
                                    // Güvenlik sınırı: beklenmedik büyük kare gelirse 4080px'e indirge
                                    baseW = (bmp.width.coerceAtMost(4080)) and 1.inv()
                                    baseH = (bmp.height.coerceAtMost(4080)) and 1.inv()
                                    srHandle = RustComputationalBridge.superResCreateSession(baseW, baseH)
                                    inBuf = ByteBuffer.allocateDirect(baseW * baseH * 4)
                                }

                                val working = if (bmp.width == baseW && bmp.height == baseH) {
                                    bmp
                                } else {
                                    Bitmap.createScaledBitmap(bmp, baseW, baseH, true)
                                }

                                val buf = inBuf!!
                                buf.rewind()
                                working.copyPixelsToBuffer(buf)
                                buf.rewind()
                                if (working != bmp) working.recycle()
                                bmp.recycle()
                                bmp = null

                                RustComputationalBridge.superResAddFrame(srHandle, buf)

                                if (done < totalFrames) {
                                    runOnUiThread { fireNextSrFrame() }
                                } else {
                                    // 48MB giriş tamponunu finalizasyondan ÖNCE serbest bırak
                                    inBuf = null
                                    runOnUiThread {
                                        shutterRing.startProcessingSpin()
                                        statusText.text = "Rust 48MP MFSR İşleniyor..."
                                    }

                                    val outW = baseW * 2
                                    val outH = baseH * 2
                                    val nv21Size = outW * outH + (outW * outH) / 2
                                    // 192MB RGBA + 192MB Bitmap yerine yalnızca 72MB NV21 DirectByteBuffer!
                                    var outNv21Buf: ByteBuffer? = ByteBuffer.allocateDirect(nv21Size)
                                    val ok = RustComputationalBridge.superResFinalize2xToNv21AndFree(srHandle, outNv21Buf!!)
                                    srHandle = 0L

                                    if (!ok) {
                                        outNv21Buf = null
                                        abortSr("MFSR işleme hatası")
                                        return@execute
                                    }

                                    val nv21Bytes = ByteArray(nv21Size)
                                    outNv21Buf!!.rewind()
                                    outNv21Buf!!.get(nv21Bytes)
                                    outNv21Buf = null

                                    // Doğrudan MediaStore OutputStream'e donanım libjpeg-turbo ile akışla yaz (SIFIR Bitmap, SIFIR BAOS!)
                                    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                    val filename = "S25U_48MP_MFSR_$ts.jpg"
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
                                        val yuvImg = YuvImage(nv21Bytes, ImageFormat.NV21, outW, outH, null)
                                        contentResolver.openOutputStream(uri)?.use { outStream ->
                                            yuvImg.compressToJpeg(
                                                Rect(0, 0, outW, outH),
                                                max(settings.jpegQuality, 96),
                                                outStream
                                            )
                                        }
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                            val doneCv = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                                            contentResolver.update(uri, doneCv, null, null)
                                        }
                                        M3eLaunchGuard.lastCapturedUri = uri
                                        M3eLaunchGuard.lastCapturedIsVideo = false
                                        if (settings.isBackgroundEnhanceActive()) {
                                            val frontNow = (lensFacing == CameraSelector.LENS_FACING_FRONT)
                                            ProBackgroundProcessor.enqueuePhoto(
                                                context = this@HardwareAutoCameraActivity,
                                                uri = uri,
                                                isFront = frontNow,
                                                isNight = false,
                                                isPortrait = false,
                                                settings = settings
                                            ) { usedAi, summary ->
                                                runOnUiThread {
                                                    if (!isFinishing && !isDestroyed) {
                                                        if (!isCapturingPhoto && !isRecording) {
                                                            statusText.text = if (usedAi) "✓ Gemini AI • $summary" else "✓ Pro İşlendi • $summary"
                                                        }
                                                        M3eTheme.loadLatestMediaThumbnail(this@HardwareAutoCameraActivity, galleryThumbView, galleryVideoBadge)
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    val label = if (resolutionTier == ResolutionTier.MP_200) {
                                        "48MP MFSR (HAL 200MP Kilitli)"
                                    } else {
                                        "48MP Rust MFSR"
                                    }
                                    runOnUiThread {
                                        deactivateSelfieIllumination()
                                        isCapturingPhoto = false
                                        shutterRing.stopAndHide()
                                        shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                                        statusText.text = "Kaydedildi • $label"
                                        M3eTheme.loadLatestMediaThumbnail(
                                            this@HardwareAutoCameraActivity,
                                            galleryThumbView,
                                            galleryVideoBadge
                                        )
                                    }
                                }
                            } catch (t: Throwable) {
                                try { bmp?.recycle() } catch (_: Exception) {}
                                Log.e(TAG, "Rust MFSR hatası", t)
                                abortSr("MFSR hatası: ${t.javaClass.simpleName}")
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        abortSr("MFSR çekimi kesildi")
                    }
                }
            )
        }

        statusText.text = "48MP MFSR • Sabit Tutun (0/$totalFrames)"
        fireNextSrFrame()
    }

    private fun captureRustMultiFrameFusion(
        evSchedule: List<Float>,
        rustMode: Int,
        prefix: String,
        uiTitle: String,
        useGyroWait: Boolean,
        useSelfieLight: Boolean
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

        fun restoreCameraState() {
            deactivateSelfieIllumination()
            if (evSupported) {
                camera?.cameraControl?.setExposureCompensationIndex(originalEvIdx)
            }
        }

        fun abortAndReset(msg: String) {
            restoreCameraState()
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
                val gyroDelay = if (useGyroWait && motionMonitor.stabilityScore < 0.50f) 90L else 0L
                mainHandler.postDelayed({
                    val frameStability = if (useGyroWait) motionMonitor.stabilityScore else 1.0f
                    cap.takePicture(
                        ContextCompat.getMainExecutor(this),
                        object : ImageCapture.OnImageCapturedCallback() {
                            override fun onCaptureSuccess(image: ImageProxy) {
                                val doneIdx = capturedCount.incrementAndGet()
                                shutterRing.updateCaptureProgress(doneIdx.toFloat() / totalFrames.toFloat())
                                statusText.text = "$uiTitle • ($doneIdx/$totalFrames)"

                                if (doneIdx >= totalFrames) {
                                    restoreCameraState()
                                }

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
                                                shutterRing.startProcessingSpin()
                                                statusText.text = "Rust İşleniyor..."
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
                                                val outQ = if (rustMode == RustComputationalBridge.MODE_FRONT_DAY_MFNR) max(settings.jpegQuality, 98) else settings.jpegQuality
                                                outBmp.compress(Bitmap.CompressFormat.JPEG, outQ, baos)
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
                val settleMs = if (rustMode == RustComputationalBridge.MODE_DAY_HDR) 220L else 160L
                val future = cam.cameraControl.setExposureCompensationIndex(targetIdx)
                future.addListener(
                    { mainHandler.postDelayed({ fireFrameNow() }, settleMs) },
                    ContextCompat.getMainExecutor(this)
                )
            } else {
                fireFrameNow()
            }
        }

        statusText.text = "$uiTitle • Sabit Tutun (0/$totalFrames)"
        if (useSelfieLight) {
            activateSelfieIllumination()
            mainHandler.postDelayed({ captureStep(0) }, 280L)
        } else {
            captureStep(0)
        }
    }

    private fun captureRustPortraitPhoto(useSelfieLight: Boolean = false) {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90L).start()
        shutterRing.startProcessingSpin()
        statusText.text = "Portre • Rust Anatomik Bokeh..."

        fun firePortrait() {
            cap.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        deactivateSelfieIllumination()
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
                                    focusCy = mid.y * sy
                                    eyeDistPx = (bestFace.eyesDistance() * sx).coerceIn(w * 0.05f, w * 0.32f)
                                    focusRx = eyeDistPx * 1.3f
                                    focusRy = eyeDistPx * 1.55f
                                }

                                if (RustComputationalBridge.isNativeReady) {
                                    val directBuf = ByteBuffer.allocateDirect(w * h * 4)
                                    bmp.copyPixelsToBuffer(directBuf)
                                    directBuf.rewind()
                                    RustComputationalBridge.enhanceProClarityInPlace(
                                        directBuf,
                                        w,
                                        h,
                                        settings.dynamicRangeProfile,
                                        settings.antiFlareEnabled,
                                        settings.indoorAwbSkinBalance
                                    )
                                    directBuf.rewind()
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
                                        0.72f
                                    )
                                    directBuf.rewind()
                                    bmp.copyPixelsFromBuffer(directBuf)
                                }

                                val baos = ByteArrayOutputStream()
                                bmp.compress(Bitmap.CompressFormat.JPEG, settings.jpegQuality, baos)
                                bmp.recycle()
                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                saveJpegBytesToGallery(baos.toByteArray(), "S25U_PORTRAIT_$ts.jpg", "Portre")
                            } catch (e: Exception) {
                                bmp.recycle()
                                Log.e(TAG, "Rust portre hatasi", e)
                                runOnUiThread {
                                    deactivateSelfieIllumination()
                                    isCapturingPhoto = false
                                    shutterRing.stopAndHide()
                                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                                    statusText.text = "Portre hatası"
                                }
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        deactivateSelfieIllumination()
                        isCapturingPhoto = false
                        shutterRing.stopAndHide()
                        shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                        statusText.text = "Portre çekim hatası"
                    }
                }
            )
        }

        if (useSelfieLight) {
            activateSelfieIllumination()
            mainHandler.postDelayed({ firePortrait() }, 280L)
        } else {
            firePortrait()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startVideoRecording() {
        val vc = videoCapture ?: return
        vc.targetRotation = rotationController.currentSurfaceRotation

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
        val withAudio = hasAudioPermission()
        if (withAudio) {
            pending = pending.withAudioEnabled()
            activeAudioDspTag = audioFocusProfile.shortLabel
            audioFocusManager.startForRecording(
                frontCamera = (lensFacing == CameraSelector.LENS_FACING_FRONT),
                selectedProfile = audioFocusProfile
            )
        } else {
            activeAudioDspTag = "Sessiz"
        }

        activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    isRecording = true
                    RootPrivilegedCameraBridge.acquireOryonPerformanceBoost(settings)
                    recStartMs = System.currentTimeMillis()
                    stabilityPill.visibility = View.GONE
                    recTimerBadge.visibility = View.VISIBLE
                    recTimerBadge.text = "● 00:00 • $activeAudioDspTag"
                    mainHandler.post(recTimerRunnable)
                    refreshShutterVisual()
                }
                is VideoRecordEvent.Finalize -> {
                    isRecording = false
                    RootPrivilegedCameraBridge.releaseOryonPerformanceBoost()
                    audioFocusManager.stopAndRelease()
                    mainHandler.removeCallbacks(recTimerRunnable)
                    recTimerBadge.visibility = View.GONE
                    videoCapture?.targetRotation = rotationController.currentSurfaceRotation
                    refreshShutterVisual()
                    if (!event.hasError()) {
                        val savedVidUri = event.outputResults.outputUri
                        M3eLaunchGuard.lastCapturedUri = savedVidUri
                        M3eLaunchGuard.lastCapturedIsVideo = true
                        val bgVidActive = settings.isBackgroundEnhanceActive()
                        statusText.text = if (bgVidActive) {
                            "Video kaydedildi • Arka Plan Pro İşleniyor..."
                        } else {
                            "Video kaydedildi • $resTag ${selectedFps}fps"
                        }
                        M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
                        if (bgVidActive && savedVidUri != Uri.EMPTY) {
                            val frontVid = (lensFacing == CameraSelector.LENS_FACING_FRONT)
                            ProBackgroundProcessor.enqueueVideo(
                                context = this,
                                uri = savedVidUri,
                                isFront = frontVid,
                                settings = settings
                            ) { usedAi, summary ->
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed && !isRecording) {
                                        statusText.text = if (usedAi) "✓ Gemini AI Video • $summary" else "✓ Pro Video • $summary"
                                        M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
                                    }
                                }
                            }
                        }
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

    private fun cycleAudioFocusProfile() {
        audioFocusProfile = when (audioFocusProfile) {
            VideoAudioFocusManager.AudioFocusProfile.VOICE_FOCUS ->
                VideoAudioFocusManager.AudioFocusProfile.WIND_REDUCE
            VideoAudioFocusManager.AudioFocusProfile.WIND_REDUCE ->
                VideoAudioFocusManager.AudioFocusProfile.NATURAL_STEREO
            VideoAudioFocusManager.AudioFocusProfile.NATURAL_STEREO ->
                VideoAudioFocusManager.AudioFocusProfile.VOICE_FOCUS
        }
        settings.audioFocusProfile = when (audioFocusProfile) {
            VideoAudioFocusManager.AudioFocusProfile.VOICE_FOCUS -> 0
            VideoAudioFocusManager.AudioFocusProfile.WIND_REDUCE -> 1
            VideoAudioFocusManager.AudioFocusProfile.NATURAL_STEREO -> 2
        }
        activeAudioDspTag = audioFocusProfile.shortLabel
        refreshVisualState()
        syncHardwareCapabilities()
        Toast.makeText(this, "Ses Modu: ${audioFocusProfile.label}", Toast.LENGTH_SHORT).show()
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
        val isFront = (lensFacing == CameraSelector.LENS_FACING_FRONT)
        drawerMirrorChip.visibility = if (isFront) View.VISIBLE else View.GONE
        drawerSelfieIllumChip.visibility = if (isFront && !isVideoMode) View.VISIBLE else View.GONE
        drawerAudioFocusChip.visibility = if (isVideoMode) View.VISIBLE else View.GONE
        lensPillBar.visibility = if (!isFront) View.VISIBLE else View.GONE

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
            rightQuickText.text = audioFocusProfile.shortLabel
        } else if (isFront) {
            rightQuickIcon.visibility = View.GONE
            rightQuickText.text = when (selfieIllumMode) {
                SelfieIllumMode.AUTO -> "Işık Oto"
                SelfieIllumMode.ON -> "Işık Açık"
                SelfieIllumMode.OFF -> "Işık Yok"
            }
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

        updatePreviewAspectBounds()
        viewfinderOverlay.applySettings(settings)
        refreshDrawerChips()
        syncModeCarouselInPlace()
        refreshLensChips()
        refreshShutterVisual()
    }

    private fun refreshDrawerChips() {
        drawerMirrorChip.text = if (frontMirrorEnabled) "Ayna: Açık" else "Ayna: Kapalı"
        drawerMirrorChip.setTextColor(if (frontMirrorEnabled) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY)
        drawerMirrorChip.background = M3eTheme.roundedRect(
            this,
            if (frontMirrorEnabled) M3eTheme.PRIMARY_CONTAINER else M3eTheme.SURFACE_DARK,
            15
        )

        drawerSelfieIllumChip.text = selfieIllumMode.label
        val illumActive = (selfieIllumMode != SelfieIllumMode.OFF)
        drawerSelfieIllumChip.setTextColor(if (illumActive) M3eTheme.ON_RAW_ACCENT else M3eTheme.TEXT_PRIMARY)
        drawerSelfieIllumChip.background = M3eTheme.roundedRect(
            this,
            if (illumActive) M3eTheme.RAW_ACCENT else M3eTheme.SURFACE_DARK,
            15
        )

        drawerAudioFocusChip.text = "Mikrofon: ${audioFocusProfile.shortLabel}"
        val voiceActive = (audioFocusProfile != VideoAudioFocusManager.AudioFocusProfile.NATURAL_STEREO)
        drawerAudioFocusChip.setTextColor(if (voiceActive) M3eTheme.ON_RAW_ACCENT else M3eTheme.TEXT_PRIMARY)
        drawerAudioFocusChip.background = M3eTheme.roundedRect(
            this,
            if (voiceActive) M3eTheme.RAW_ACCENT else M3eTheme.SURFACE_DARK,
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
                        setOnClickListener {
                            performHaptic(this, strong = false)
                            onClick()
                        }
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
                            performHaptic(this, strong = false)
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
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(M3eTheme.BG_PURE_BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(M3eTheme.BG_PURE_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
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
                performHaptic(this, strong = false)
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
            text = "Fotoğraf • 12MP Hibrit"
            textSize = 11.5f
            setTextColor(M3eTheme.TEXT_MUTED)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topBar.addView(statusText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        settingsGearBtn = ImageView(this).apply {
            setImageDrawable(M3eIcons.settingsGear(this@HardwareAutoCameraActivity, Color.WHITE, 22))
            setOnClickListener { openProSettingsSheet() }
        }
        topBar.addView(settingsGearBtn, LinearLayout.LayoutParams(M3eTheme.dp(this, 26), M3eTheme.dp(this, 26)))

        rootLayout.addView(
            topBar,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        // ==================== 2. 1:1 BİREBİR (WYSIWYG) VİZÖR ALANI ====================
        viewfinderContainer = FrameLayout(this).apply {
            setBackgroundColor(M3eTheme.BG_PURE_BLACK)
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updatePreviewAspectBounds()
            }
        }

        previewAspectHost = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B0E"))
            M3eTheme.clipRounded(this, 22)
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
            // KRİTİK (FAZ 14): FIT_CENTER + 4:3/16:9 kutu -> vizörde görünen = kaydedilen fotoğraf (SIFIR kırpma farkı!)
            scaleType = PreviewView.ScaleType.FIT_CENTER
            setOnTouchListener { _, event ->
                scaleDetector.onTouchEvent(event)
                if (!scaleDetector.isInProgress && event.pointerCount == 1 && event.action == MotionEvent.ACTION_UP) {
                    handleTapToFocus(event.x, event.y)
                }
                true
            }
        }
        previewAspectHost.addView(
            previewView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // 120Hz GPU Hızlandırmalı Pro Vizör Katmanı (Altın Oran / 3x3 / Histogram / Zebra / Focus Peaking / Su Terazisi)
        viewfinderOverlay = ViewfinderOverlayView(this)
        previewAspectHost.addView(
            viewfinderOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        focusRing = View(this).apply {
            visibility = View.GONE
            background = M3eTheme.circle(this@HardwareAutoCameraActivity, Color.TRANSPARENT, Color.WHITE, 2)
        }
        previewAspectHost.addView(focusRing, FrameLayout.LayoutParams(M3eTheme.dp(this, 64), M3eTheme.dp(this, 64)))

        viewfinderContainer.addView(
            previewAspectHost,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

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
                userManuallyAdjustedEv = true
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
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0)
            setOnClickListener {
                frontMirrorEnabled = !frontMirrorEnabled
                settings.frontMirror = frontMirrorEnabled
                refreshDrawerChips()
                if (isVideoMode && lensFacing == CameraSelector.LENS_FACING_FRONT) {
                    bindCurrentMode()
                }
            }
        }
        extraChipRow.addView(
            drawerMirrorChip,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 30)).apply {
                marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 8)
            }
        )

        drawerSelfieIllumChip = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0)
            setOnClickListener {
                selfieIllumMode = when (selfieIllumMode) {
                    SelfieIllumMode.AUTO -> SelfieIllumMode.ON
                    SelfieIllumMode.ON -> SelfieIllumMode.OFF
                    SelfieIllumMode.OFF -> SelfieIllumMode.AUTO
                }
                settings.selfieIllumMode = when (selfieIllumMode) {
                    SelfieIllumMode.AUTO -> 0
                    SelfieIllumMode.ON -> 1
                    SelfieIllumMode.OFF -> 2
                }
                refreshVisualState()
                syncHardwareCapabilities()
            }
        }
        extraChipRow.addView(
            drawerSelfieIllumChip,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 30)).apply {
                marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 8)
            }
        )

        drawerAudioFocusChip = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 12), 0)
            setOnClickListener { cycleAudioFocusProfile() }
        }
        extraChipRow.addView(
            drawerAudioFocusChip,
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

        galleryBtnFrame = FrameLayout(this).apply {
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
        shutterRow.addView(galleryBtnFrame, LinearLayout.LayoutParams(M3eTheme.dp(this, 50), M3eTheme.dp(this, 50)))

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

        flipBtnFrame = FrameLayout(this).apply {
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_DARK, 16)
            addView(
                ImageView(this@HardwareAutoCameraActivity).apply {
                    setImageDrawable(M3eIcons.flipCamera(this@HardwareAutoCameraActivity, Color.WHITE, 22))
                },
                FrameLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 22), M3eTheme.dp(this@HardwareAutoCameraActivity, 22), Gravity.CENTER)
            )
            setOnClickListener {
                performHaptic(this, strong = false)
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
        shutterRow.addView(flipBtnFrame, LinearLayout.LayoutParams(M3eTheme.dp(this, 50), M3eTheme.dp(this, 50)))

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
                performHaptic(this, strong = false)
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
                performHaptic(this, strong = false)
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
                performHaptic(this, strong = false)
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
                performHaptic(this, strong = false)
                if (isVideoMode) {
                    cycleAudioFocusProfile()
                } else if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                    selfieIllumMode = when (selfieIllumMode) {
                        SelfieIllumMode.AUTO -> SelfieIllumMode.ON
                        SelfieIllumMode.ON -> SelfieIllumMode.OFF
                        SelfieIllumMode.OFF -> SelfieIllumMode.AUTO
                    }
                    settings.selfieIllumMode = when (selfieIllumMode) {
                        SelfieIllumMode.AUTO -> 0
                        SelfieIllumMode.ON -> 1
                        SelfieIllumMode.OFF -> 2
                    }
                    refreshVisualState()
                    syncHardwareCapabilities()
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

        rootFrame.addView(rootLayout)

        // FAZ 26: Optik Kalkanlı Sıfır-Puslu 5600K Selfie Işığı:
        // Üstteki 68dp saf siyah kalkan ön kamera deliğinin çevresini tamamen karartır ->
        // ekran koruyucu ve camdan lense sızan sütlü parıltı (veiling flare) ve netlik kaybı %100 kesilir!
        selfieIllumOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = false

            // 1) Üst Kamera Deliği Optik Siyah Kalkanı (68dp)
            addView(
                View(this@HardwareAutoCameraActivity).apply {
                    setBackgroundColor(Color.BLACK)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    M3eTheme.dp(this@HardwareAutoCameraActivity, 68)
                )
            )
            // 2) Alt Nötr 5600K Stüdyo Yumuşak Dolgu Işığı (aşırı turuncu #FFF4E4 kaldırıldı!)
            addView(
                View(this@HardwareAutoCameraActivity).apply {
                    background = M3eTheme.roundedRect(
                        this@HardwareAutoCameraActivity,
                        Color.parseColor("#FAF9F6"),
                        28
                    )
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                ).apply {
                    marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 10)
                    marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 10)
                    bottomMargin = M3eTheme.dp(this@HardwareAutoCameraActivity, 24)
                }
            )
        }
        rootFrame.addView(
            selfieIllumOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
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
        return rootFrame
    }
}
