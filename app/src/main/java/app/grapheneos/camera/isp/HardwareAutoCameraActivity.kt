package app.grapheneos.camera.isp

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Log
import android.util.Range
import android.view.Gravity
import android.view.MotionEvent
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
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Material 3 Expressive (Pixel Camera M3E) Birleşik Kamera Arayüzü.
 * - S25 Ultra Tam Donanım HAL + CameraX Vendor Extensions (Fotoğraf, Portre, Gece, HDR, Video)
 * - Simetrik & Orantılı 0.6x • 1x • 3x • 5x Lens Barı
 * - Katlanabilir, 3 Sütunlu Hizalı Pro Kontrol Kartı (EV, Video FPS, 4K/1080p, Ön Kamera Aynalama)
 * - Tek Dokunuşla Rust ISP (RAW ISP) ve Fotoğraf/Video Geçişi
 */
@SuppressLint("UnsafeOptInUsageError")
class HardwareAutoCameraActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "M3eHardwareAuto"
        private const val REQ_PERMS = 5001
        const val EXTRA_INITIAL_MODE = "extra_initial_mode"
    }

    enum class PhotoSubMode(val label: String) {
        PORTRAIT("Portre"),
        PHOTO("Fotoğraf"),
        NIGHT("Gece"),
        HDR("HDR")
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

    private lateinit var proDrawerCard: LinearLayout
    private lateinit var evRowContainer: LinearLayout
    private lateinit var evSeekBar: SeekBar
    private lateinit var evValueText: TextView
    private lateinit var videoDrawerRow: LinearLayout
    private lateinit var drawerMirrorChip: TextView
    private lateinit var drawerLegacyChip: TextView

    private lateinit var lensPillBar: LinearLayout
    private val lensButtons = mutableMapOf<Float, TextView>()

    private lateinit var shutterOuter: FrameLayout
    private lateinit var shutterInner: FrameLayout
    private lateinit var shutterIcon: ImageView

    private lateinit var modeCarouselRow: LinearLayout
    private val photoModeChips = mutableMapOf<PhotoSubMode, TextView>()
    private lateinit var rawIspCarouselChip: TextView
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

    private var cameraProvider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    private var isVideoMode: Boolean = false
    private var photoSubMode: PhotoSubMode = PhotoSubMode.PHOTO
    private var lensFacing: Int = CameraSelector.LENS_FACING_BACK
    private var selectedZoom: Float = 1.0f
    private var selectedFps: Int = 30
    private var use4kVideo: Boolean = true
    private var frontMirrorEnabled: Boolean = false
    private var isProDrawerOpen: Boolean = false
    private var isRecording: Boolean = false
    private var isCapturingPhoto: Boolean = false
    private var recStartMs: Long = 0L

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

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        activeRecording?.stop()
        activeRecording = null
        super.onDestroy()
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

    private fun initCameraStack() {
        statusText.text = "S25 Ultra HAL hazırlanıyor..."
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                val extFuture = ExtensionsManager.getInstanceAsync(this, provider)
                extFuture.addListener({
                    try {
                        extensionsManager = extFuture.get()
                    } catch (e: Exception) {
                        Log.w(TAG, "ExtensionsManager kullanılamadı", e)
                    }
                    bindCurrentMode()
                }, ContextCompat.getMainExecutor(this))
            } catch (e: Exception) {
                Log.e(TAG, "CameraProvider başlatılamadı", e)
                statusText.text = "Kamera hatası"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCurrentMode() {
        val provider = cameraProvider ?: return
        if (isRecording) stopVideoRecording()

        val baseSelector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()

        val desiredExt = if (isVideoMode) {
            ExtensionMode.NONE
        } else {
            when (photoSubMode) {
                PhotoSubMode.NIGHT -> ExtensionMode.NIGHT
                PhotoSubMode.PORTRAIT -> ExtensionMode.BOKEH
                PhotoSubMode.HDR -> ExtensionMode.HDR
                PhotoSubMode.PHOTO -> ExtensionMode.NONE
            }
        }

        val activeLabel: String
        val finalSelector = if (desiredExt != ExtensionMode.NONE &&
            extensionsManager?.isExtensionAvailable(baseSelector, desiredExt) == true
        ) {
            activeLabel = "${photoSubMode.label} HAL"
            extensionsManager!!.getExtensionEnabledCameraSelector(baseSelector, desiredExt)
        } else {
            activeLabel = if (isVideoMode) {
                "${if (use4kVideo) "4K" else "1080p"} ${selectedFps}fps"
            } else {
                photoSubMode.label
            }
            baseSelector
        }

        val previewBuilder = Preview.Builder()
        val previewExt = Camera2Interop.Extender(previewBuilder)

        if (lensFacing == CameraSelector.LENS_FACING_BACK && desiredExt == ExtensionMode.NONE) {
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
            previewExt.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            )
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
                videoCapture = VideoCapture.withOutput(recorder)
                camera = provider.bindToLifecycle(this, finalSelector, preview, videoCapture)
            } else {
                videoCapture = null
                val capBuilder = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setJpegQuality(96)
                if (lensFacing == CameraSelector.LENS_FACING_BACK && desiredExt == ExtensionMode.NONE) {
                    val capExt = Camera2Interop.Extender(capBuilder)
                    capExt.setCaptureRequestOption(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                }
                imageCapture = capBuilder.build()
                camera = provider.bindToLifecycle(this, finalSelector, preview, imageCapture)
            }

            syncHardwareCapabilities(activeLabel)
            applyZoomRatio(selectedZoom)
            refreshVisualState()
        } catch (e: Exception) {
            Log.e(TAG, "Kamera bağlama hatası", e)
            statusText.text = "Mod başlatılamadı"
            Toast.makeText(this, "Mod başlatılamadı: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncHardwareCapabilities(modeLabel: String) {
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

        val camSide = if (lensFacing == CameraSelector.LENS_FACING_BACK) "OIS" else "ÖN"
        statusText.text = "$modeLabel • $camSide"
    }

    private fun applyZoomRatio(targetZoom: Float) {
        val cam = camera ?: return
        val zState = cam.cameraInfo.zoomState.value
        val minZ = zState?.minZoomRatio ?: 1.0f
        val maxZ = zState?.maxZoomRatio ?: 10.0f
        selectedZoom = targetZoom.coerceIn(minZ, maxZ)
        cam.cameraControl.setZoomRatio(selectedZoom)
        refreshLensChips()
    }

    private fun handleTapToFocus(x: Float, y: Float) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        ).setAutoCancelDuration(4, TimeUnit.SECONDS).build()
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
            .setDuration(160L)
            .withEndAction {
                focusRing.animate()
                    .alpha(0f)
                    .setStartDelay(850L)
                    .setDuration(260L)
                    .withEndAction { focusRing.visibility = View.GONE }
                    .start()
            }
            .start()
    }

    private fun switchToRawIspMode() {
        if (isRecording) stopVideoRecording()
        cameraProvider?.unbindAll()
        startActivity(Intent(this, NaturalRawCameraActivity::class.java))
        M3eTheme.disableTransition(this)
        finish()
    }

    private fun switchToLegacyGrapheneUi() {
        if (isRecording) stopVideoRecording()
        cameraProvider?.unbindAll()
        M3eLaunchGuard.preferLegacyUi = true
        try {
            val mainCls = Class.forName("app.grapheneos.camera.ui.activities.MainActivity")
            startActivity(Intent(this, mainCls))
            finish()
        } catch (e: Exception) {
            Toast.makeText(this, "Klasik arayüz başlatılamadı.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onShutterPressed() {
        if (isVideoMode) {
            if (isRecording) stopVideoRecording() else startVideoRecording()
        } else {
            capturePhoto()
        }
    }

    private fun capturePhoto() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90L).start()

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "S25U_${photoSubMode.name}_$ts.jpg"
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
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    statusText.text = "Kaydedildi • ${photoSubMode.label}"
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturingPhoto = false
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    Log.e(TAG, "Fotoğraf çekim hatası", exception)
                    Toast.makeText(this@HardwareAutoCameraActivity, "Hata: ${exception.message}", Toast.LENGTH_SHORT).show()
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
                        statusText.text = "Video kaydedildi • $resTag ${selectedFps}fps"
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
            "12MP"
        }
        topNightIcon.visibility = if (!isVideoMode && photoSubMode == PhotoSubMode.NIGHT) View.VISIBLE else View.INVISIBLE

        proDrawerCard.visibility = if (isProDrawerOpen) View.VISIBLE else View.GONE
        videoDrawerRow.visibility = if (isVideoMode) View.VISIBLE else View.GONE
        drawerMirrorChip.visibility = if (lensFacing == CameraSelector.LENS_FACING_FRONT) View.VISIBLE else View.GONE
        lensPillBar.visibility = if (lensFacing == CameraSelector.LENS_FACING_BACK) View.VISIBLE else View.GONE

        // Sol alt Ayarlar / Pro Drawer butonu durumu
        if (isProDrawerOpen) {
            tuneToggleBtn.background = M3eTheme.circle(this, M3eTheme.PRIMARY_CONTAINER)
            tuneToggleIcon.setImageDrawable(M3eIcons.tuneSettings(this, M3eTheme.ON_PRIMARY_CONTAINER, 20))
        } else {
            tuneToggleBtn.background = M3eTheme.circle(this, M3eTheme.SURFACE_DARK)
            tuneToggleIcon.setImageDrawable(M3eIcons.tuneSettings(this, M3eTheme.TEXT_PRIMARY, 20))
        }

        // Alt orta Fotoğraf / Video geçiş anahtarı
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

        // Sağ alt hızlı aksiyon hapı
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
        rebuildModeCarousel()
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
            val active = abs(z - selectedZoom) < 0.25f
            val baseLabel = when {
                z < 0.8f -> ".6"
                z < 1.5f -> if (active) "1×" else "1"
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

    private fun rebuildModeCarousel() {
        modeCarouselRow.removeAllViews()
        photoModeChips.clear()
        videoFpsChips.clear()

        if (!isVideoMode) {
            fun addModePill(label: String, active: Boolean, onClick: () -> Unit): TextView {
                val tv = TextView(this).apply {
                    text = label
                    textSize = 13f
                    gravity = Gravity.CENTER
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(if (active) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY)
                    setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0)
                    background = if (active) M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.PRIMARY_CONTAINER, 17) else null
                    setOnClickListener { onClick() }
                }
                modeCarouselRow.addView(
                    tv,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        M3eTheme.dp(this, 34)
                    ).apply {
                        marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 3)
                        marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 3)
                    }
                )
                return tv
            }

            // Sıralama: Portre • Fotoğraf • Gece • RAW ISP • HDR
            photoModeChips[PhotoSubMode.PORTRAIT] = addModePill(PhotoSubMode.PORTRAIT.label, photoSubMode == PhotoSubMode.PORTRAIT) {
                if (photoSubMode != PhotoSubMode.PORTRAIT) {
                    photoSubMode = PhotoSubMode.PORTRAIT
                    bindCurrentMode()
                }
            }
            photoModeChips[PhotoSubMode.PHOTO] = addModePill(PhotoSubMode.PHOTO.label, photoSubMode == PhotoSubMode.PHOTO) {
                if (photoSubMode != PhotoSubMode.PHOTO) {
                    photoSubMode = PhotoSubMode.PHOTO
                    bindCurrentMode()
                }
            }
            photoModeChips[PhotoSubMode.NIGHT] = addModePill(PhotoSubMode.NIGHT.label, photoSubMode == PhotoSubMode.NIGHT) {
                if (photoSubMode != PhotoSubMode.NIGHT) {
                    photoSubMode = PhotoSubMode.NIGHT
                    bindCurrentMode()
                }
            }
            rawIspCarouselChip = addModePill("RAW ISP", false) {
                switchToRawIspMode()
            }
            photoModeChips[PhotoSubMode.HDR] = addModePill(PhotoSubMode.HDR.label, photoSubMode == PhotoSubMode.HDR) {
                if (photoSubMode != PhotoSubMode.HDR) {
                    photoSubMode = PhotoSubMode.HDR
                    bindCurrentMode()
                }
            }
        } else {
            // Video modunda alt mod şeridi temiz FPS seçici olarak çalışır
            listOf(24, 30, 60).forEach { fps ->
                val active = (fps == selectedFps)
                val tv = TextView(this).apply {
                    text = "$fps FPS"
                    textSize = 13f
                    gravity = Gravity.CENTER
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(if (active) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY)
                    setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 16), 0)
                    background = if (active) M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.PRIMARY_CONTAINER, 17) else null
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
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        M3eTheme.dp(this, 34)
                    ).apply {
                        marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 4)
                        marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 4)
                    }
                )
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

        // ==================== 1. ÜST ÇUBUK (HİZALI 48dp) ====================
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 18), M3eTheme.dp(this@HardwareAutoCameraActivity, 8), M3eTheme.dp(this@HardwareAutoCameraActivity, 18), M3eTheme.dp(this@HardwareAutoCameraActivity, 8))
        }

        topMpBadge = TextView(this).apply {
            text = "12MP"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 6), M3eTheme.dp(this@HardwareAutoCameraActivity, 3), M3eTheme.dp(this@HardwareAutoCameraActivity, 6), M3eTheme.dp(this@HardwareAutoCameraActivity, 3))
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, Color.WHITE, 5)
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
            text = "Fotoğraf • OIS"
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
                    "S25 Ultra M3E • Ekrana dokunup odaklayın, sol alttan EV/Video ayarlarını açın.",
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

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) {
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

        // Odak halkası
        focusRing = View(this).apply {
            visibility = View.GONE
            background = M3eTheme.circle(this@HardwareAutoCameraActivity, Color.TRANSPARENT, Color.WHITE, 2)
        }
        viewfinderContainer.addView(focusRing, FrameLayout.LayoutParams(M3eTheme.dp(this, 64), M3eTheme.dp(this, 64)))

        // Video kayıt sayacı (üst orta, vizör içinde)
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

        // Katlanabilir & Tam Hizalı Pro Ayar Kartı (Lens çubuğunun tam üstünde)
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

        // Video FPS/Çözünürlük alt satırı (drawer içinde)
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

        // Ekstra Hızlı Seçenekler Satırı (Ön Ayna + Klasik Arayüz)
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
            }
        }
        extraChipRow.addView(
            drawerMirrorChip,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 30)).apply {
                marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 8)
            }
        )

        drawerLegacyChip = TextView(this).apply {
            text = "Klasik GrapheneOS"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(M3eTheme.TEXT_SECONDARY)
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 14), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 14), 0)
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_DARK, 15)
            setOnClickListener { switchToLegacyGrapheneUi() }
        }
        extraChipRow.addView(
            drawerLegacyChip,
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

        // Simetrik Lens Seçici Hap (.6 • 1× • 3 • 5) — tam ortada, 44dp yükseklik
        lensPillBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_PILL_GLASS, 22, M3eTheme.STROKE_SUBTLE, 1)
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 5), M3eTheme.dp(this@HardwareAutoCameraActivity, 4), M3eTheme.dp(this@HardwareAutoCameraActivity, 5), M3eTheme.dp(this@HardwareAutoCameraActivity, 4))
        }
        listOf(0.6f, 1.0f, 3.0f, 5.0f).forEach { z ->
            val tv = TextView(this).apply {
                textSize = 12f
                gravity = Gravity.CENTER
                setOnClickListener { applyZoomRatio(z) }
            }
            lensButtons[z] = tv
            lensPillBar.addView(
                tv,
                LinearLayout.LayoutParams(M3eTheme.dp(this, 36), M3eTheme.dp(this, 36)).apply {
                    marginStart = M3eTheme.dp(this@HardwareAutoCameraActivity, 3)
                    marginEnd = M3eTheme.dp(this@HardwareAutoCameraActivity, 3)
                }
            )
        }
        viewfinderContainer.addView(
            lensPillBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                M3eTheme.dp(this, 44),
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

        // ==================== 3. ALT KONTROL PANELİ (PIXEL M3E 3 SATIR) ====================
        bottomDeck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(M3eTheme.BG_PURE_BLACK)
            setPadding(0, M3eTheme.dp(this@HardwareAutoCameraActivity, 14), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 12))
        }

        // Satır 1: Galeri Squircle | Deklanşör | Kamera Çevir Squircle
        val shutterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(M3eTheme.dp(this@HardwareAutoCameraActivity, 36), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 36), 0)
        }

        val galleryBtn = FrameLayout(this).apply {
            background = M3eTheme.roundedRect(this@HardwareAutoCameraActivity, M3eTheme.SURFACE_DARK, 16)
            addView(
                ImageView(this@HardwareAutoCameraActivity).apply {
                    setImageDrawable(M3eIcons.gallery(this@HardwareAutoCameraActivity, Color.WHITE, 22))
                },
                FrameLayout.LayoutParams(M3eTheme.dp(this@HardwareAutoCameraActivity, 22), M3eTheme.dp(this@HardwareAutoCameraActivity, 22), Gravity.CENTER)
            )
            setOnClickListener { M3eTheme.openSystemGallery(this@HardwareAutoCameraActivity) }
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
                bindCurrentMode()
            }
        }
        shutterRow.addView(flipBtn, LinearLayout.LayoutParams(M3eTheme.dp(this, 50), M3eTheme.dp(this, 50)))

        bottomDeck.addView(
            shutterRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, M3eTheme.dp(this, 80))
        )

        // Satır 2: Yatay Ortalanmış Mod Şeridi (Portre • Fotoğraf • Gece • RAW ISP • HDR)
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

        // Satır 3: Alt Yardımcı Çubuk (Ayarlar/Pro | Fotoğraf/Video Geçişi | Hızlı Mod Hapı)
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

        // Fotoğraf / Video İkili Anahtar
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

        // Sistem çubukları güvenli boşlukları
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
        return rootLayout
    }
}
