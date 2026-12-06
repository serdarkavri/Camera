package app.grapheneos.camera.isp

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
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
import android.view.animation.DecelerateInterpolator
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

@SuppressLint("UnsafeOptInUsageError")
class HardwareAutoCameraActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "M3eHardwareUltimate"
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
    private lateinit var shutterInner: FrameLayout
    private lateinit var shutterIcon: ImageView

    private lateinit var modeCarouselRow: LinearLayout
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

    private var cameraProvider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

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
    private var zoomAnimator: ValueAnimator? = null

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
        M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
    }

    override fun onDestroy() {
        zoomAnimator?.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        activeRecording?.stop()
        activeRecording = null
        processingExecutor.shutdown()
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
        statusText.text = "S25 Ultra HAL başlatılıyor..."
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
                        Log.w(TAG, "ExtensionsManager yüklenemedi, dahili hesaplamalı motor aktif", e)
                    }
                    bindCurrentMode()
                }, ContextCompat.getMainExecutor(this))
            } catch (e: Exception) {
                Log.e(TAG, "CameraProvider başlatılamadı", e)
                statusText.text = "Kamera hatası"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * S25 Ultra sensörünün desteklediği en yakın 12MP / 50MP / 200MP JPEG çıkış boyutunu bulur.
     */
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
            Log.w(TAG, "Çözünürlük sorgusu başarısız", e)
            null
        }
    }

    private fun bindCurrentMode() {
        val provider = cameraProvider ?: return
        if (isRecording) stopVideoRecording()

        val baseSelector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()

        // Sadece 12MP standart modda donanım extension dene; aksi halde bizim gerçek çok kareli / bokeh motorumuz çalışır
        val desiredExt = if (isVideoMode || resolutionTier != ResolutionTier.MP_12) {
            ExtensionMode.NONE
        } else {
            when (photoSubMode) {
                PhotoSubMode.NIGHT -> ExtensionMode.NIGHT
                PhotoSubMode.PORTRAIT -> ExtensionMode.BOKEH
                PhotoSubMode.HDR -> ExtensionMode.HDR
                PhotoSubMode.PHOTO -> ExtensionMode.NONE
            }
        }

        val usingHalExt = desiredExt != ExtensionMode.NONE &&
            extensionsManager?.isExtensionAvailable(baseSelector, desiredExt) == true

        val finalSelector = if (usingHalExt) {
            extensionsManager!!.getExtensionEnabledCameraSelector(baseSelector, desiredExt)
        } else {
            baseSelector
        }

        val previewBuilder = Preview.Builder()
        val previewExt = Camera2Interop.Extender(previewBuilder)

        if (!usingHalExt) {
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
                // Süper Sabit (Preview + Record OIS+EIS) video sabitleme
                val stabMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                } else {
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                }
                previewExt.setCaptureRequestOption(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    stabMode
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

                // Video ön kamera ayna kilidi: frontMirrorEnabled=false ise yazılar asla ters kaydolmaz!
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
                val capBuilder = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setJpegQuality(97)

                val targetSize = findBestResolutionForTier(resolutionTier)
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

                if (!usingHalExt) {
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
                    if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                        capExt.setCaptureRequestOption(
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                        )
                    }
                }

                imageCapture = capBuilder.build()
                camera = provider.bindToLifecycle(this, finalSelector, preview, imageCapture)
            }

            syncHardwareCapabilities(usingHalExt)
            applyZoomSmoothly(selectedZoom, animate = false)
            refreshVisualState()
        } catch (e: Exception) {
            Log.e(TAG, "Kamera bağlama hatası", e)
            statusText.text = "Mod başlatılamadı"
            Toast.makeText(this, "Mod başlatılamadı: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncHardwareCapabilities(usingHalExt: Boolean) {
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
            usingHalExt -> "${photoSubMode.label} • HAL"
            photoSubMode == PhotoSubMode.NIGHT -> "Gece • 4-Kare HDR+"
            photoSubMode == PhotoSubMode.PORTRAIT -> "Portre • Alan Derinliği"
            else -> "${photoSubMode.label} • ${resolutionTier.label}"
        }
        statusText.text = engineTag
    }

    /**
     * Lensler arası pürüzsüz ve kararlı geçiş (.6x • 1x • 3x • 5x).
     * Sensörün gerçek minZoomRatio / maxZoomRatio sınırlarına kilitlenerek atlama veya donma yapmaz.
     */
    private fun applyZoomSmoothly(requestedZoom: Float, animate: Boolean = true) {
        val cam = camera ?: return
        val zState = cam.cameraInfo.zoomState.value
        val minZ = zState?.minZoomRatio ?: 0.6f
        val maxZ = zState?.maxZoomRatio ?: 10.0f

        val resolvedTarget = if (requestedZoom < 0.85f) {
            minZ.coerceAtMost(1.0f)
        } else {
            requestedZoom.coerceIn(minZ, maxZ)
        }

        val startZoom = zState?.zoomRatio ?: selectedZoom
        selectedZoom = resolvedTarget
        refreshLensChips()

        zoomAnimator?.cancel()
        if (!animate || abs(startZoom - resolvedTarget) < 0.02f) {
            cam.cameraControl.setZoomRatio(resolvedTarget)
            return
        }

        zoomAnimator = ValueAnimator.ofFloat(startZoom, resolvedTarget).apply {
            duration = 210L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val v = (anim.animatedValue as Float).coerceIn(minZ, maxZ)
                camera?.cameraControl?.setZoomRatio(v)
            }
            start()
        }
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

    private fun onShutterPressed() {
        if (isVideoMode) {
            if (isRecording) stopVideoRecording() else startVideoRecording()
        } else {
            when (photoSubMode) {
                PhotoSubMode.NIGHT -> captureComputationalNightPhoto()
                PhotoSubMode.PORTRAIT -> captureComputationalPortraitPhoto()
                else -> captureStandardHardwarePhoto()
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

        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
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
     * Standart / HDR / Yüksek Çözünürlük (12MP / 50MP / 200MP) Fotoğraf Çekimi
     */
    private fun captureStandardHardwarePhoto() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90L).start()

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "S25U_${photoSubMode.name}_${resolutionTier.label}_$ts.jpg"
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
                    output.savedUri?.let {
                        M3eLaunchGuard.lastCapturedUri = it
                        M3eLaunchGuard.lastCapturedIsVideo = false
                    }
                    statusText.text = "Kaydedildi • ${photoSubMode.label} (${resolutionTier.label})"
                    M3eTheme.loadLatestMediaThumbnail(this@HardwareAutoCameraActivity, galleryThumbView, galleryVideoBadge)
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

    /**
     * Gerçek Çok Kareli Gece Modu (4-Frame Computational Night Stacking + Shadow Lift):
     * Samsung HAL custom paket adına Night uzantısını kapatsa bile 4 kare yakalayıp
     * piksel düzeyinde birleştirir, düşük ışık gürültüsünü temizler ve gölgeleri aydınlatır.
     */
    private fun captureComputationalNightPhoto() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90L).start()
        statusText.text = "Gece Modu • 4 Kare Birleştiriliyor..."

        val frameCount = 4
        val frames = mutableListOf<Bitmap>()
        val completed = AtomicInteger(0)

        fun captureNextFrame() {
            cap.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val bmp = decodeOrientedBitmap(image)
                        frames.add(bmp)
                        val done = completed.incrementAndGet()
                        statusText.text = "Gece Modu • Kare $done/$frameCount"
                        if (done < frameCount) {
                            captureNextFrame()
                        } else {
                            processingExecutor.execute {
                                val merged = mergeNightFrames(frames)
                                val baos = ByteArrayOutputStream()
                                merged.compress(Bitmap.CompressFormat.JPEG, 96, baos)
                                merged.recycle()
                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                saveJpegBytesToGallery(baos.toByteArray(), "S25U_NIGHT_$ts.jpg", "Gece Modu")
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        frames.forEach { it.recycle() }
                        isCapturingPhoto = false
                        shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                        statusText.text = "Gece çekimi hatası"
                    }
                }
            )
        }

        captureNextFrame()
    }

    private fun estimateFrameShift(base: Bitmap, target: Bitmap): Pair<Int, Int> {
        val sw = 160
        val sh = max(90, (sw * base.height) / max(1, base.width))
        val bSmall = Bitmap.createScaledBitmap(base, sw, sh, true)
        val tSmall = Bitmap.createScaledBitmap(target, sw, sh, true)
        val bPx = IntArray(sw * sh)
        val tPx = IntArray(sw * sh)
        bSmall.getPixels(bPx, 0, sw, 0, 0, sw, sh)
        tSmall.getPixels(tPx, 0, sw, 0, 0, sw, sh)
        bSmall.recycle()
        tSmall.recycle()

        val margin = 12
        var bestDx = 0
        var bestDy = 0
        var bestSad = Long.MAX_VALUE

        for (dy in -8..8 step 2) {
            for (dx in -8..8 step 2) {
                var sad = 0L
                var y = margin
                while (y < sh - margin) {
                    val bRow = y * sw
                    val tRow = (y + dy) * sw
                    var x = margin
                    while (x < sw - margin) {
                        val bc = bPx[bRow + x]
                        val tc = tPx[tRow + x + dx]
                        val bl = ((bc shr 16) and 0xFF) + ((bc shr 8) and 0xFF) + (bc and 0xFF)
                        val tl = ((tc shr 16) and 0xFF) + ((tc shr 8) and 0xFF) + (tc and 0xFF)
                        sad += abs(bl - tl)
                        x += 2
                    }
                    y += 2
                }
                if (sad < bestSad) {
                    bestSad = sad
                    bestDx = dx
                    bestDy = dy
                }
            }
        }

        val scaleX = base.width.toFloat() / sw.toFloat()
        val scaleY = base.height.toFloat() / sh.toFloat()
        return Pair((bestDx * scaleX).toInt(), (bestDy * scaleY).toInt())
    }

    private fun mergeNightFrames(frames: List<Bitmap>): Bitmap {
        val base = frames[0]
        val w = base.width
        val h = base.height
        val total = w * h

        val basePx = IntArray(total)
        base.getPixels(basePx, 0, w, 0, 0, w, h)

        val accR = IntArray(total)
        val accG = IntArray(total)
        val accB = IntArray(total)
        val wSum = IntArray(total)

        for (i in 0 until total) {
            val c = basePx[i]
            accR[i] = ((c shr 16) and 0xFF) * 2
            accG[i] = ((c shr 8) and 0xFF) * 2
            accB[i] = (c and 0xFF) * 2
            wSum[i] = 2
        }

        val curPx = IntArray(total)
        for (fIdx in 1 until frames.size) {
            val bmp = frames[fIdx]
            val scaled = if (bmp.width == w && bmp.height == h) bmp else Bitmap.createScaledBitmap(bmp, w, h, true)
            val (dx, dy) = estimateFrameShift(base, scaled)
            scaled.getPixels(curPx, 0, w, 0, 0, w, h)

            for (y in 0 until h) {
                val ty = y + dy
                if (ty < 0 || ty >= h) continue
                val bRow = y * w
                val tRow = ty * w
                for (x in 0 until w) {
                    val tx = x + dx
                    if (tx < 0 || tx >= w) continue
                    val bc = basePx[bRow + x]
                    val tc = curPx[tRow + tx]
                    val br = (bc shr 16) and 0xFF
                    val bg = (bc shr 8) and 0xFF
                    val bb = bc and 0xFF
                    val tr = (tc shr 16) and 0xFF
                    val tg = (tc shr 8) and 0xFF
                    val tb = tc and 0xFF

                    val diff = abs(tr - br) + abs(tg - bg) + abs(tb - bb)
                    if (diff < 54) {
                        val idx = bRow + x
                        accR[idx] += tr
                        accG[idx] += tg
                        accB[idx] += tb
                        wSum[idx] += 1
                    }
                }
            }
            if (scaled != bmp) scaled.recycle()
            bmp.recycle()
        }
        base.recycle()

        val nightLut = IntArray(256) { i ->
            val v = (i / 255.0).pow(0.84)
            val lifted = v + 0.08 * v * (1.0 - v) * (1.0 - v)
            (lifted * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }

        val mergedPx = IntArray(total)
        for (i in 0 until total) {
            val denom = wSum[i]
            val r = nightLut[(accR[i] / denom).coerceIn(0, 255)]
            val g = nightLut[(accG[i] / denom).coerceIn(0, 255)]
            val b = nightLut[(accB[i] / denom).coerceIn(0, 255)]
            mergedPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val outPx = mergedPx.copyOf()
        for (y in 1 until (h - 1)) {
            val row = y * w
            for (x in 1 until (w - 1)) {
                val idx = row + x
                val c = mergedPx[idx]
                val n = mergedPx[idx - w]
                val s = mergedPx[idx + w]
                val l = mergedPx[idx - 1]
                val rP = mergedPx[idx + 1]

                fun sharpenChan(shift: Int): Int {
                    val cv = (c shr shift) and 0xFF
                    val avg = (((n shr shift) and 0xFF) + ((s shr shift) and 0xFF) +
                               ((l shr shift) and 0xFF) + ((rP shr shift) and 0xFF)) shr 2
                    val diff = cv - avg
                    return if (abs(diff) > 3) {
                        (cv + (diff * 0.45f).toInt()).coerceIn(0, 255)
                    } else {
                        cv
                    }
                }
                val sr = sharpenChan(16)
                val sg = sharpenChan(8)
                val sb = sharpenChan(0)
                outPx[idx] = (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(outPx, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * Gerçek Portre Modu (Yüz Algılama + Optik Alan Derinliği Bokeh Simülasyonu):
     * Ön ve arka kamerada yüzü/özneyi tam çözünürlükte keskin tutup arka planı
     * kademeli optik bokeh bulanıklığıyla ayırır.
     */
    private fun captureComputationalPortraitPhoto() {
        if (isCapturingPhoto) return
        val cap = imageCapture ?: return
        isCapturingPhoto = true
        shutterOuter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90L).start()
        statusText.text = "Portre • Alan Derinliği İşleniyor..."

        cap.takePicture(
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val sharpBmp = decodeOrientedBitmap(image)
                    processingExecutor.execute {
                        val portraitBmp = applyPortraitDepthBokeh(sharpBmp)
                        val baos = ByteArrayOutputStream()
                        portraitBmp.compress(Bitmap.CompressFormat.JPEG, 96, baos)
                        if (portraitBmp != sharpBmp) portraitBmp.recycle()
                        sharpBmp.recycle()
                        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        saveJpegBytesToGallery(baos.toByteArray(), "S25U_PORTRAIT_$ts.jpg", "Portre")
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturingPhoto = false
                    shutterOuter.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    statusText.text = "Portre çekim hatası"
                }
            }
        )
    }

    private fun applyPortraitDepthBokeh(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height

        // 1. Yüz algılama için RGB_565 kopya (even width zorunlu)
        val detW = (min(w, 640) / 2) * 2
        val detH = max(2, (detW * h) / w)
        val detBmp = Bitmap.createScaledBitmap(src, detW, detH, true)
            .copy(Bitmap.Config.RGB_565, false)

        val faces = arrayOfNulls<FaceDetector.Face>(3)
        val count = FaceDetector(detW, detH, 3).findFaces(detBmp, faces)
        detBmp.recycle()

        var focusCx = w * 0.5f
        var focusCy = h * 0.44f
        var focusRx = w * 0.34f
        var focusRy = h * 0.42f

        if (count > 0 && faces[0] != null) {
            val mid = PointF()
            faces[0]!!.getMidPoint(mid)
            val eyeDist = faces[0]!!.eyesDistance()
            val scaleX = w.toFloat() / detW.toFloat()
            val scaleY = h.toFloat() / detH.toFloat()
            focusCx = mid.x * scaleX
            focusCy = (mid.y + eyeDist * 0.65f) * scaleY
            focusRx = (eyeDist * 2.55f * scaleX).coerceIn(w * 0.22f, w * 0.48f)
            focusRy = (eyeDist * 3.60f * scaleY).coerceIn(h * 0.28f, h * 0.56f)
        }

        // 2. Arka plan için çok geçişli hızlı optik bokeh bulanıklığı
        val smallW = max(16, w / 14)
        val smallH = max(16, h / 14)
        val down = Bitmap.createScaledBitmap(src, smallW, smallH, true)
        val blurredBg = Bitmap.createScaledBitmap(down, w, h, true)
        down.recycle()

        // 3. Özne maskesi oluştur (merkez/yüz tamamen keskin, çevreye yumuşak geçiş)
        val mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val maskCanvas = Canvas(mask)
        val radius = max(focusRx, focusRy)
        val grad = RadialGradient(
            focusCx,
            focusCy,
            radius,
            intArrayOf(Color.WHITE, Color.WHITE, Color.TRANSPARENT),
            floatArrayOf(0.0f, 0.58f, 1.0f),
            Shader.TileMode.CLAMP
        )
        val gradMatrix = Matrix().apply {
            setScale(focusRx / radius, focusRy / radius, focusCx, focusCy)
        }
        grad.setLocalMatrix(gradMatrix)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = grad }
        maskCanvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), maskPaint)

        // Keskin özneyi maskeyle kes ve bulanık arka planın üzerine oturt
        val sharpMasked = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val smCanvas = Canvas(sharpMasked)
        smCanvas.drawBitmap(src, 0f, 0f, null)
        val xferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        smCanvas.drawBitmap(mask, 0f, 0f, xferPaint)
        mask.recycle()

        val result = blurredBg.copy(Bitmap.Config.ARGB_8888, true)
        blurredBg.recycle()
        val resCanvas = Canvas(result)
        resCanvas.drawBitmap(sharpMasked, 0f, 0f, null)
        sharpMasked.recycle()

        return result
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
            5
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
        rebuildModeCarousel()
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
            val active = if (z < 0.85f) {
                selectedZoom < 0.85f
            } else {
                abs(z - selectedZoom) < 0.35f
            }
            val baseLabel = when {
                z < 0.85f -> if (active) ".6×" else ".6"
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
            addModePill("RAW ISP", false) {
                switchToRawIspMode()
            }
            photoModeChips[PhotoSubMode.HDR] = addModePill(PhotoSubMode.HDR.label, photoSubMode == PhotoSubMode.HDR) {
                if (photoSubMode != PhotoSubMode.HDR) {
                    photoSubMode = PhotoSubMode.HDR
                    bindCurrentMode()
                }
            }
        } else {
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

        // ==================== 1. ÜST ÇUBUK (12MP / 50MP / 200MP SEÇİCİ) ====================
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
            text = "Fotoğraf • 12MP"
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
                    "Sol üstten 12MP/50MP/200MP seçin • İki parmakla yakınlaştırın • Ekrana dokunup odaklayın.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        topBar.addView(infoBtn, LinearLayout.LayoutParams(M3eTheme.dp(this, 24), M3eTheme.dp(this, 24)))

        rootLayout.addView(
            topBar,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        // ==================== 2. YUVARLATILMIŞ VİZÖR ALANI + PINCH-TO-ZOOM ====================
        viewfinderContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B0E"))
            M3eTheme.clipRounded(this, 26)
        }

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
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

        // Katlanabilir & Tam Hizalı Pro Ayar Kartı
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

        // Simetrik Lens Seçici Hap (.6 • 1× • 3 • 5)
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
                setOnClickListener { applyZoomSmoothly(z, animate = true) }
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

        // ==================== 3. ALT KONTROL PANELİ ====================
        bottomDeck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(M3eTheme.BG_PURE_BLACK)
            setPadding(0, M3eTheme.dp(this@HardwareAutoCameraActivity, 14), 0, M3eTheme.dp(this@HardwareAutoCameraActivity, 12))
        }

        // Satır 1: Canlı Galeri Önizleme Butonu | Deklanşör | Kamera Çevir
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

        // Satır 2: Mod Şeridi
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

        // Satır 3: Yardımcı Çubuk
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
