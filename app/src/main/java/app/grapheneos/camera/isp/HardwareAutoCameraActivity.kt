package app.grapheneos.camera.isp

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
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

/**
 * Faz 5A: Samsung Galaxy S25 Ultra Tam Donanım (HAL + CameraX Vendor Extensions) Modu.
 * - Lens Geçişi: 0.6x (Geniş) • 1x (Ana) • 3x (Tele) • 5x (Periskop)
 * - Donanım Uzantıları: AUTO (OIS) • GECE (NIGHT) • PORTRE (BOKEH) • HDR • VİDEO
 * - Video FPS & Kalite: 24 / 30 / 60 FPS + 4K UHD / 1080p FHD + OIS/EIS Sabitleme
 * - Dokunarak Odaklama & Işık Ölçümü (Tap-to-Focus AF/AE/AWB) + Canlı Donanım EV
 * - Ön Kamera Aynalama (Mirror) Kontrolü (varsayılan: OFF — yazılar düz kaydedilir)
 */
@SuppressLint("UnsafeOptInUsageError")
class HardwareAutoCameraActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "HardwareAutoActivity"
        private const val REQ_PERMS = 5001
    }

    enum class CaptureMode(val label: String) {
        AUTO("AUTO"),
        NIGHT("GECE"),
        PORTRAIT("PORTRE"),
        HDR("HDR"),
        VIDEO("VİDEO")
    }

    private lateinit var previewView: PreviewView
    private lateinit var focusRing: View
    private lateinit var statusBadge: TextView
    private lateinit var mirrorToggleBtn: TextView
    private lateinit var flipCameraBtn: TextView
    private lateinit var videoControlsRow: LinearLayout
    private lateinit var lensRow: LinearLayout
    private lateinit var evRow: LinearLayout
    private lateinit var evSeekBar: SeekBar
    private lateinit var evValueText: TextView
    private lateinit var recTimerBadge: TextView
    private lateinit var shutterOuter: FrameLayout
    private lateinit var shutterInner: View

    private val modeButtons = mutableMapOf<CaptureMode, TextView>()
    private val lensButtons = mutableMapOf<Float, TextView>()
    private val fpsButtons = mutableMapOf<Int, TextView>()
    private lateinit var resToggleBtn: TextView

    private var cameraProvider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    private var activeMode: CaptureMode = CaptureMode.AUTO
    private var lensFacing: Int = CameraSelector.LENS_FACING_BACK
    private var selectedZoom: Float = 1.0f
    private var selectedFps: Int = 30
    private var use4kVideo: Boolean = true
    private var frontMirrorEnabled: Boolean = false
    private var isRecording: Boolean = false
    private var isCapturingPhoto: Boolean = false
    private var recStartMs: Long = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val elapsedSec = ((System.currentTimeMillis() - recStartMs) / 1000L).coerceAtLeast(0L)
            val mins = elapsedSec / 60L
            val secs = elapsedSec % 60L
            recTimerBadge.text = String.format(Locale.US, "● %02d:%02d", mins, secs)
            mainHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUiLayout())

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
        statusBadge.text = "S25 Ultra HAL başlatılıyor..."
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
                        Log.w(TAG, "ExtensionsManager kullanılamadı, standart HAL ile devam ediliyor", e)
                    }
                    bindCurrentMode()
                }, ContextCompat.getMainExecutor(this))
            } catch (e: Exception) {
                Log.e(TAG, "CameraProvider başlatılamadı", e)
                statusBadge.text = "Kamera hatası: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCurrentMode() {
        val provider = cameraProvider ?: return
        if (isRecording) {
            stopVideoRecording()
        }

        val baseSelector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()

        val desiredExt = when (activeMode) {
            CaptureMode.NIGHT -> ExtensionMode.NIGHT
            CaptureMode.PORTRAIT -> ExtensionMode.BOKEH
            CaptureMode.HDR -> ExtensionMode.HDR
            else -> ExtensionMode.NONE
        }

        var usedExtLabel = activeMode.label
        val finalSelector = if (desiredExt != ExtensionMode.NONE &&
            extensionsManager?.isExtensionAvailable(baseSelector, desiredExt) == true
        ) {
            usedExtLabel = "${activeMode.label} (HAL)"
            extensionsManager!!.getExtensionEnabledCameraSelector(baseSelector, desiredExt)
        } else {
            if (desiredExt != ExtensionMode.NONE) {
                usedExtLabel = "${activeMode.label} → AUTO"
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

        if (activeMode == CaptureMode.VIDEO) {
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

            if (activeMode == CaptureMode.VIDEO) {
                imageCapture = null
                val qualityList = if (use4kVideo) {
                    listOf(Quality.UHD, Quality.FHD, Quality.HD)
                } else {
                    listOf(Quality.FHD, Quality.HD)
                }
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.fromOrderedList(qualityList))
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

            syncHardwareCapabilities(usedExtLabel)
            applyZoomRatio(selectedZoom)
            updateUiVisibility()
        } catch (e: Exception) {
            Log.e(TAG, "Kamera bağlama hatası ($activeMode)", e)
            statusBadge.text = "Bağlantı hatası: ${e.message}"
            Toast.makeText(this, "Mod başlatılamadı: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncHardwareCapabilities(modeLabel: String) {
        val cam = camera ?: return
        val expState = cam.cameraInfo.exposureState
        if (expState.isExposureCompensationSupported) {
            evRow.visibility = View.VISIBLE
            val range = expState.exposureCompensationRange
            evSeekBar.max = (range.upper - range.lower).coerceAtLeast(1)
            val currentIdx = expState.exposureCompensationIndex
            evSeekBar.progress = (currentIdx - range.lower).coerceIn(0, evSeekBar.max)
            val evVal = currentIdx * expState.exposureCompensationStep.toFloat()
            val sign = if (evVal >= 0f) "+" else ""
            evValueText.text = String.format(Locale.US, "%s%.1f EV", sign, evVal)
        } else {
            evRow.visibility = View.GONE
        }

        val zoomState = cam.cameraInfo.zoomState.value
        val minZ = zoomState?.minZoomRatio ?: 1.0f
        val maxZ = zoomState?.maxZoomRatio ?: 10.0f
        val camLabel = if (lensFacing == CameraSelector.LENS_FACING_BACK) "ARKA" else "ÖN"
        val resTag = if (activeMode == CaptureMode.VIDEO) {
            " • ${if (use4kVideo) "4K" else "1080p"} ${selectedFps}fps"
        } else {
            " • OIS"
        }
        statusBadge.text = "$modeLabel • $camLabel$resTag • ${String.format(Locale.US, "%.1fx", selectedZoom.coerceIn(minZ, maxZ))}"
    }

    private fun applyZoomRatio(targetZoom: Float) {
        val cam = camera ?: return
        val zoomState = cam.cameraInfo.zoomState.value
        val minZ = zoomState?.minZoomRatio ?: 1.0f
        val maxZ = zoomState?.maxZoomRatio ?: 10.0f
        val clamped = targetZoom.coerceIn(minZ, maxZ)
        selectedZoom = clamped
        cam.cameraControl.setZoomRatio(clamped)
        highlightLensChip(targetZoom)
    }

    private fun handleTapToFocus(x: Float, y: Float) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        ).setAutoCancelDuration(4, TimeUnit.SECONDS).build()

        cam.cameraControl.startFocusAndMetering(action)
        showFocusRingAt(x, y)
    }

    private fun showFocusRingAt(x: Float, y: Float) {
        val size = dp(72)
        val lp = focusRing.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = (x - size / 2f).toInt().coerceAtLeast(0)
        lp.topMargin = (y - size / 2f).toInt().coerceAtLeast(0)
        focusRing.layoutParams = lp
        focusRing.visibility = View.VISIBLE
        focusRing.scaleX = 1.25f
        focusRing.scaleY = 1.25f
        focusRing.alpha = 1.0f
        focusRing.animate()
            .scaleX(1.0f)
            .scaleY(1.0f)
            .setDuration(180L)
            .withEndAction {
                focusRing.animate()
                    .alpha(0f)
                    .setStartDelay(900L)
                    .setDuration(300L)
                    .withEndAction { focusRing.visibility = View.GONE }
                    .start()
            }
            .start()
    }

    private fun onShutterPressed() {
        if (activeMode == CaptureMode.VIDEO) {
            if (isRecording) {
                stopVideoRecording()
            } else {
                startVideoRecording()
            }
        } else {
            capturePhoto()
        }
    }

    private fun capturePhoto() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        shutterOuter.alpha = 0.5f

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "S25U_${activeMode.name}_$timestamp.jpg"
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
            }
        }

        val metadata = ImageCapture.Metadata().apply {
            isReversedHorizontal =
                (lensFacing == CameraSelector.LENS_FACING_FRONT && frontMirrorEnabled)
        }

        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            contentValues
        ).setMetadata(metadata).build()

        cap.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    isCapturingPhoto = false
                    shutterOuter.alpha = 1.0f
                    statusBadge.text = "Kaydedildi • $filename"
                    Toast.makeText(
                        this@HardwareAutoCameraActivity,
                        "Fotoğraf kaydedildi (${activeMode.label})",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturingPhoto = false
                    shutterOuter.alpha = 1.0f
                    Log.e(TAG, "Fotoğraf kayıt hatası", exception)
                    Toast.makeText(
                        this@HardwareAutoCameraActivity,
                        "Çekim hatası: ${exception.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        )
    }

    @SuppressLint("MissingPermission")
    private fun startVideoRecording() {
        val vc = videoCapture ?: return
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val resTag = if (use4kVideo) "4K" else "1080p"
        val filename = "S25U_VID_${resTag}_${selectedFps}FPS_$timestamp.mp4"

        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
            }
        }

        val mediaStoreOptions = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(contentValues).build()

        var pending = vc.output.prepareRecording(this, mediaStoreOptions)
        if (hasAudioPermission()) {
            pending = pending.withAudioEnabled()
        }

        activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    isRecording = true
                    recStartMs = System.currentTimeMillis()
                    recTimerBadge.visibility = View.VISIBLE
                    recTimerBadge.text = "● 00:00"
                    mainHandler.post(recTimerRunnable)
                    updateShutterAppearance()
                }
                is VideoRecordEvent.Finalize -> {
                    isRecording = false
                    mainHandler.removeCallbacks(recTimerRunnable)
                    recTimerBadge.visibility = View.GONE
                    updateShutterAppearance()
                    if (!event.hasError()) {
                        statusBadge.text = "Video kaydedildi • ${resTag} ${selectedFps}fps"
                        Toast.makeText(
                            this,
                            "Video kaydedildi ($resTag • ${selectedFps}fps)",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Log.e(TAG, "Video kayıt hatası: ${event.error}")
                        Toast.makeText(
                            this,
                            "Video hatası (kod: ${event.error})",
                            Toast.LENGTH_LONG
                        ).show()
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

    private fun updateUiVisibility() {
        videoControlsRow.visibility = if (activeMode == CaptureMode.VIDEO) View.VISIBLE else View.GONE
        lensRow.visibility = if (lensFacing == CameraSelector.LENS_FACING_BACK) View.VISIBLE else View.GONE
        mirrorToggleBtn.visibility = if (lensFacing == CameraSelector.LENS_FACING_FRONT) View.VISIBLE else View.GONE
        updateShutterAppearance()
        highlightModeChip(activeMode)
        highlightFpsChip(selectedFps)
        updateResChip()
    }

    private fun updateShutterAppearance() {
        if (activeMode == CaptureMode.VIDEO) {
            if (isRecording) {
                shutterInner.layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
                shutterInner.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(6).toFloat()
                    setColor(Color.parseColor("#FF3B30"))
                }
            } else {
                shutterInner.layoutParams = FrameLayout.LayoutParams(dp(54), dp(54), Gravity.CENTER)
                shutterInner.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#FF3B30"))
                }
            }
        } else {
            shutterInner.layoutParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER)
            shutterInner.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
        }
    }

    private fun highlightModeChip(mode: CaptureMode) {
        modeButtons.forEach { (m, tv) ->
            val active = (m == mode)
            tv.setTextColor(if (active) Color.parseColor("#0D1117") else Color.parseColor("#E0E0E0"))
            tv.background = makePill(
                if (active) Color.parseColor("#4FC3F7") else Color.parseColor("#881C1F26"),
                if (active) Color.parseColor("#B3E5FC") else Color.parseColor("#44FFFFFF"),
                14
            )
        }
    }

    private fun highlightLensChip(zoom: Float) {
        lensButtons.forEach { (z, tv) ->
            val active = kotlin.math.abs(z - zoom) < 0.25f
            tv.setTextColor(if (active) Color.parseColor("#0D1117") else Color.WHITE)
            tv.background = makePill(
                if (active) Color.parseColor("#FFB300") else Color.parseColor("#AA1C1F26"),
                if (active) Color.parseColor("#FFE082") else Color.parseColor("#66FFFFFF"),
                18
            )
        }
    }

    private fun highlightFpsChip(fps: Int) {
        fpsButtons.forEach { (f, tv) ->
            val active = (f == fps)
            tv.setTextColor(if (active) Color.parseColor("#0D1117") else Color.WHITE)
            tv.background = makePill(
                if (active) Color.parseColor("#FF5252") else Color.parseColor("#AA1C1F26"),
                if (active) Color.parseColor("#FF8A80") else Color.parseColor("#66FFFFFF"),
                14
            )
        }
    }

    private fun updateResChip() {
        resToggleBtn.text = if (use4kVideo) "4K UHD" else "1080p"
        resToggleBtn.setTextColor(Color.parseColor("#0D1117"))
        resToggleBtn.background = makePill(
            Color.parseColor("#80CBC4"),
            Color.parseColor("#E0F2F1"),
            14
        )
    }

    private fun updateMirrorChip() {
        mirrorToggleBtn.text = if (frontMirrorEnabled) "AYNA: ON" else "AYNA: OFF"
        mirrorToggleBtn.setTextColor(if (frontMirrorEnabled) Color.parseColor("#0D1117") else Color.WHITE)
        mirrorToggleBtn.background = makePill(
            if (frontMirrorEnabled) Color.parseColor("#FFB300") else Color.parseColor("#AA1C1F26"),
            Color.parseColor("#66FFFFFF"),
            14
        )
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun makePill(fillColor: Int, strokeColor: Int, radiusDp: Int = 18): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUiLayout(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Canlı CameraX Önizleme + Dokunarak Odaklama (Tap-to-Focus)
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FIT_CENTER
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    handleTapToFocus(event.x, event.y)
                }
                true
            }
        }
        root.addView(
            previewView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Odak halkası
        focusRing = View(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), Color.parseColor("#FFD54F"))
            }
        }
        root.addView(focusRing, FrameLayout.LayoutParams(dp(72), dp(72)))

        // 2. Üst Kontrol Çubuğu
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#99000000"))
            setPadding(dp(12), dp(12), dp(12), dp(8))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val backBtn = TextView(this).apply {
            text = "← STD"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = makePill(Color.parseColor("#CC22262E"), Color.parseColor("#88FFFFFF"), 14)
            setOnClickListener { finish() }
        }
        topRow.addView(backBtn)

        val rawJumpBtn = TextView(this).apply {
            text = "RAW ISP"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0D1117"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = makePill(Color.parseColor("#FFB300"), Color.parseColor("#FFE082"), 14)
            setOnClickListener {
                startActivity(Intent(this@HardwareAutoCameraActivity, NaturalRawCameraActivity::class.java))
                finish()
            }
        }
        topRow.addView(
            rawJumpBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        )

        topRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        mirrorToggleBtn = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                frontMirrorEnabled = !frontMirrorEnabled
                updateMirrorChip()
            }
        }
        updateMirrorChip()
        topRow.addView(mirrorToggleBtn)

        flipCameraBtn = TextView(this).apply {
            text = "↻ ÖN/ARKA"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = makePill(Color.parseColor("#CC22262E"), Color.parseColor("#88FFFFFF"), 14)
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
        topRow.addView(
            flipCameraBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        )

        topBar.addView(topRow)

        statusBadge = TextView(this).apply {
            text = "S25 Ultra Donanım Modu"
            textSize = 12f
            setTextColor(Color.parseColor("#CFD8DC"))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        topBar.addView(statusBadge)

        recTimerBadge = TextView(this).apply {
            text = "● 00:00"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF5252"))
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }
        topBar.addView(recTimerBadge)

        root.addView(
            topBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        // 3. Alt Kontrol Paneli (Video FPS, Lensler, EV, Modlar, Deklanşör)
        val bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC0A0C10"))
            setPadding(dp(14), dp(10), dp(14), dp(18))
        }

        // Video FPS & Çözünürlük Satırı (sadece VİDEO modunda görünür)
        videoControlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        listOf(24, 30, 60).forEach { fps ->
            val btn = TextView(this).apply {
                text = "${fps} FPS"
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener {
                    if (selectedFps != fps) {
                        selectedFps = fps
                        bindCurrentMode()
                    }
                }
            }
            fpsButtons[fps] = btn
            videoControlsRow.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            )
        }
        resToggleBtn = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                use4kVideo = !use4kVideo
                bindCurrentMode()
            }
        }
        videoControlsRow.addView(resToggleBtn)
        bottomPanel.addView(videoControlsRow)

        // Optik Lens Seçici (0.6x • 1x • 3x • 5x)
        lensRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        listOf(0.6f to "0.6x", 1.0f to "1x", 3.0f to "3x", 5.0f to "5x").forEach { (z, lbl) ->
            val btn = TextView(this).apply {
                text = lbl
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minWidth = dp(48)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener {
                    applyZoomRatio(z)
                    syncHardwareCapabilities(activeMode.label)
                }
            }
            lensButtons[z] = btn
            lensRow.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
            )
        }
        bottomPanel.addView(lensRow)

        // Donanım EV Kaydırıcısı
        evRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        val evLbl = TextView(this).apply {
            text = "EV"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFD54F"))
            width = dp(32)
        }
        evValueText = TextView(this).apply {
            text = "+0.0 EV"
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.END
            width = dp(56)
        }
        evSeekBar = SeekBar(this).apply {
            max = 20
            progress = 10
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val cam = camera ?: return
                    val state = cam.cameraInfo.exposureState
                    if (!state.isExposureCompensationSupported) return
                    val idx = state.exposureCompensationRange.lower + progress
                    cam.cameraControl.setExposureCompensationIndex(idx)
                    val evVal = idx * state.exposureCompensationStep.toFloat()
                    val sign = if (evVal >= 0f) "+" else ""
                    evValueText.text = String.format(Locale.US, "%s%.1f EV", sign, evVal)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        evRow.addView(evLbl)
        evRow.addView(evSeekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        evRow.addView(evValueText)
        bottomPanel.addView(evRow)

        // Mod Seçici (AUTO • GECE • PORTRE • HDR • VİDEO)
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }
        CaptureMode.values().forEach { mode ->
            val btn = TextView(this).apply {
                text = mode.label
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(9), dp(6), dp(9), dp(6))
                setOnClickListener {
                    if (activeMode != mode) {
                        activeMode = mode
                        bindCurrentMode()
                    }
                }
            }
            modeButtons[mode] = btn
            modeRow.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
            )
        }
        bottomPanel.addView(modeRow)

        // Deklanşör
        val shutterRow = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(76)
            )
        }
        shutterOuter = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(70), dp(70), Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(4), Color.WHITE)
            }
            shutterInner = View(this@HardwareAutoCameraActivity)
            addView(shutterInner, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
            setOnClickListener { onShutterPressed() }
        }
        shutterRow.addView(shutterOuter)
        bottomPanel.addView(shutterRow)

        root.addView(
            bottomPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(12), bars.top + dp(8), dp(12), dp(8))
            bottomPanel.setPadding(dp(14), dp(10), dp(14), bars.bottom + dp(14))
            insets
        }

        updateUiVisibility()
        return root
    }
}
