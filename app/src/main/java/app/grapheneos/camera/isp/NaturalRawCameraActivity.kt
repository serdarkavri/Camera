package app.grapheneos.camera.isp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class NaturalRawCameraActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        private const val TAG = "M3eNaturalRaw"
        private const val REQ_CAMERA_PERM = 4001
    }

    private lateinit var hybridManager: HybridCameraModeManager
    private lateinit var rootLayout: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomDeck: LinearLayout
    private lateinit var surfaceView: SurfaceView

    private lateinit var statusText: TextView
    private lateinit var proDrawerCard: LinearLayout
    private lateinit var evValueText: TextView
    private lateinit var denoiseValueText: TextView

    private lateinit var pillDngChip: TextView
    private lateinit var pillLensChip: TextView
    private lateinit var pillLutChip: TextView

    private lateinit var galleryThumbView: ImageView
    private lateinit var galleryVideoBadge: ImageView

    private lateinit var shutterOuter: FrameLayout
    private lateinit var shutterInner: FrameLayout
    private lateinit var shutterIcon: ImageView
    private lateinit var captureProgress: ProgressBar

    private lateinit var tuneToggleBtn: FrameLayout
    private lateinit var tuneToggleIcon: ImageView
    private lateinit var rightQuickText: TextView

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var isSurfaceReady = false
    private var isCapturing = false
    private var isProDrawerOpen = true

    private var currentEv: Float = 0.0f
    private var currentDenoise: Float = 0.45f
    private var saveDngEnabled: Boolean = true
    private var lut3dEnabled: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hybridManager = HybridCameraModeManager(this)
        setContentView(buildMaterialExpressiveRawUi())

        if (!hasCameraPermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                REQ_CAMERA_PERM
            )
        }
    }

    override fun onResume() {
        super.onResume()
        M3eTheme.loadLatestMediaThumbnail(this, galleryThumbView, galleryVideoBadge)
        if (isSurfaceReady && hasCameraPermission()) {
            startRawPreview(surfaceView.holder.surface)
        }
    }

    override fun onPause() {
        hybridManager.release()
        super.onPause()
    }

    override fun onDestroy() {
        uiScope.cancel()
        hybridManager.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERM &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            if (isSurfaceReady) startRawPreview(surfaceView.holder.surface)
        } else if (requestCode == REQ_CAMERA_PERM) {
            Toast.makeText(this, "Kamera izni gerekli.", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        isSurfaceReady = true
        if (hasCameraPermission()) {
            startRawPreview(holder.surface)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        isSurfaceReady = false
        hybridManager.release()
    }

    private fun startRawPreview(surface: Surface) {
        statusText.text = "Rust ISP v2.0 başlatılıyor..."
        uiScope.launch {
            val result = hybridManager.switchToNaturalRawMode(surface)
            result.onSuccess { profile ->
                syncControllerParams()
                val rawSize = profile.bestRawSize()
                statusText.text = "RUST ISP • ${profile.colorFilterArrangement} • ${rawSize?.width ?: 0}×${rawSize?.height ?: 0}"
            }.onFailure { err ->
                Log.e(TAG, "Natural RAW başlatılamadı", err)
                statusText.text = "RAW hatası: ${err.message}"
                Toast.makeText(this@NaturalRawCameraActivity, "RAW ISP hatası: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun syncControllerParams() {
        hybridManager.getController()?.let { ctrl ->
            ctrl.exposureEv = currentEv
            ctrl.denoiseStrength = currentDenoise
            ctrl.alsoSaveDng = saveDngEnabled
            ctrl.enable3dLut = lut3dEnabled
            ctrl.stripExifMetadata = true
        }
    }

    private fun triggerRawCapture() {
        if (isCapturing) return
        val controller = hybridManager.getController()
        if (controller == null) {
            Toast.makeText(this, "RAW sensör henüz hazır değil.", Toast.LENGTH_SHORT).show()
            return
        }

        syncControllerParams()
        isCapturing = true
        shutterOuter.isEnabled = false
        shutterInner.alpha = 0.5f
        shutterIcon.visibility = View.GONE
        captureProgress.visibility = View.VISIBLE
        statusText.text = "3-Kare RAW Burst işleniyor..."

        val rotDeg = getDisplayRotationDegrees()
        uiScope.launch {
            val result = controller.captureNaturalRawPhoto(rotDeg)
            isCapturing = false
            shutterOuter.isEnabled = true
            shutterInner.alpha = 1.0f
            shutterIcon.visibility = View.VISIBLE
            captureProgress.visibility = View.GONE

            result.onSuccess { saved ->
                M3eLaunchGuard.lastCapturedUri = saved.jpegUri
                M3eLaunchGuard.lastCapturedIsVideo = false
                M3eTheme.loadLatestMediaThumbnail(this@NaturalRawCameraActivity, galleryThumbView, galleryVideoBadge)
                val fmt = if (saved.dngUri != null) "JPEG + DNG" else "JPEG"
                val msStr = String.format(Locale.US, "%.0f", saved.ispProcessingTimeMs)
                statusText.text = "Kaydedildi • $fmt • ${msStr} ms"
            }.onFailure { err ->
                Log.e(TAG, "RAW çekim hatası", err)
                statusText.text = "Çekim hatası"
                Toast.makeText(this@NaturalRawCameraActivity, "Hata: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun switchToHardwareMode(initialMode: String) {
        hybridManager.release()
        val intent = Intent(this, HardwareAutoCameraActivity::class.java).apply {
            putExtra(HardwareAutoCameraActivity.EXTRA_INITIAL_MODE, initialMode)
        }
        startActivity(intent)
        M3eTheme.disableTransition(this)
        finish()
    }

    private fun getDisplayRotationDegrees(): Int {
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun refreshVisualState() {
        proDrawerCard.visibility = if (isProDrawerOpen) View.VISIBLE else View.GONE

        if (isProDrawerOpen) {
            tuneToggleBtn.background = M3eTheme.circle(this, M3eTheme.PRIMARY_CONTAINER)
            tuneToggleIcon.setImageDrawable(M3eIcons.tuneSettings(this, M3eTheme.ON_PRIMARY_CONTAINER, 20))
        } else {
            tuneToggleBtn.background = M3eTheme.circle(this, M3eTheme.SURFACE_DARK)
            tuneToggleIcon.setImageDrawable(M3eIcons.tuneSettings(this, M3eTheme.TEXT_PRIMARY, 20))
        }

        pillDngChip.text = "DNG"
        pillDngChip.setTextColor(if (saveDngEnabled) M3eTheme.ON_RAW_ACCENT else M3eTheme.TEXT_SECONDARY)
        pillDngChip.background = if (saveDngEnabled) M3eTheme.roundedRect(this, M3eTheme.RAW_ACCENT, 18) else null

        pillLensChip.text = "1×"
        pillLensChip.setTextColor(M3eTheme.ON_PRIMARY_CONTAINER)
        pillLensChip.background = M3eTheme.circle(this, M3eTheme.PRIMARY_CONTAINER)

        pillLutChip.text = "LUT"
        pillLutChip.setTextColor(if (lut3dEnabled) M3eTheme.ON_RAW_ACCENT else M3eTheme.TEXT_SECONDARY)
        pillLutChip.background = if (lut3dEnabled) M3eTheme.roundedRect(this, M3eTheme.RAW_ACCENT, 18) else null

        rightQuickText.text = if (saveDngEnabled) "DNG+" else "JPG"
    }

    private fun buildMaterialExpressiveRawUi(): View {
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
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 18), M3eTheme.dp(this@NaturalRawCameraActivity, 8), M3eTheme.dp(this@NaturalRawCameraActivity, 18), M3eTheme.dp(this@NaturalRawCameraActivity, 8))
        }

        val rawBadge = TextView(this).apply {
            text = "RAW"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(M3eTheme.ON_RAW_ACCENT)
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 8), M3eTheme.dp(this@NaturalRawCameraActivity, 4), M3eTheme.dp(this@NaturalRawCameraActivity, 8), M3eTheme.dp(this@NaturalRawCameraActivity, 4))
            background = M3eTheme.roundedRect(this@NaturalRawCameraActivity, M3eTheme.RAW_ACCENT, 7)
        }
        topBar.addView(rawBadge)

        statusText = TextView(this).apply {
            text = "RUST ISP • 12-bit RAW"
            textSize = 11.5f
            setTextColor(M3eTheme.TEXT_MUTED)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topBar.addView(statusText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val infoBtn = ImageView(this).apply {
            setImageDrawable(M3eIcons.infoBadge(this@NaturalRawCameraActivity, Color.WHITE, 22))
            setOnClickListener {
                Toast.makeText(
                    this@NaturalRawCameraActivity,
                    "Rust ISP v2.0 • Gr/Gb Eşitlemeli MHC Demosaic + Çift Ölçekli Chroma Denoise + İnsan Gözü Renk Bilimi.",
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
        val viewfinderContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0B0E"))
            M3eTheme.clipRounded(this, 26)
        }

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@NaturalRawCameraActivity)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                M3eTheme.clipRounded(this, 26)
            }
        }
        val screenW = resources.displayMetrics.widthPixels
        val previewH = (screenW * 4) / 3
        viewfinderContainer.addView(
            surfaceView,
            FrameLayout.LayoutParams(screenW, previewH, Gravity.CENTER)
        )

        proDrawerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = M3eTheme.roundedRect(this@NaturalRawCameraActivity, M3eTheme.SURFACE_CARD, 20, M3eTheme.STROKE_SUBTLE, 1)
            setPadding(
                M3eTheme.dp(this@NaturalRawCameraActivity, 16),
                M3eTheme.dp(this@NaturalRawCameraActivity, 10),
                M3eTheme.dp(this@NaturalRawCameraActivity, 16),
                M3eTheme.dp(this@NaturalRawCameraActivity, 10)
            )
        }

        val evRefs = M3eTheme.createAlignedSliderRow(
            context = this,
            label = "EV",
            initialValue = "+0.0 EV",
            max = 40,
            progress = 20,
            activeColor = M3eTheme.RAW_ACCENT
        ) { progress, _ ->
            currentEv = (progress - 20) * 0.1f
            val sign = if (currentEv >= 0f) "+" else ""
            evValueText.text = String.format(Locale.US, "%s%.1f EV", sign, currentEv)
            syncControllerParams()
        }
        evValueText = evRefs.valueText
        proDrawerCard.addView(evRefs.container)

        val dnRefs = M3eTheme.createAlignedSliderRow(
            context = this,
            label = "DENOISE",
            initialValue = "0.45",
            max = 100,
            progress = 45,
            activeColor = M3eTheme.PRIMARY_CONTAINER
        ) { progress, _ ->
            currentDenoise = progress / 100f
            denoiseValueText.text = String.format(Locale.US, "%.2f", currentDenoise)
            syncControllerParams()
        }
        denoiseValueText = dnRefs.valueText
        proDrawerCard.addView(
            dnRefs.container,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, M3eTheme.dp(this, 34)).apply {
                topMargin = M3eTheme.dp(this@NaturalRawCameraActivity, 4)
            }
        )

        viewfinderContainer.addView(
            proDrawerCard,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                marginStart = M3eTheme.dp(this@NaturalRawCameraActivity, 14)
                marginEnd = M3eTheme.dp(this@NaturalRawCameraActivity, 14)
                bottomMargin = M3eTheme.dp(this@NaturalRawCameraActivity, 64)
            }
        )

        val rawPillBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = M3eTheme.roundedRect(this@NaturalRawCameraActivity, M3eTheme.SURFACE_PILL_GLASS, 22, M3eTheme.STROKE_SUBTLE, 1)
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 5), M3eTheme.dp(this@NaturalRawCameraActivity, 4), M3eTheme.dp(this@NaturalRawCameraActivity, 5), M3eTheme.dp(this@NaturalRawCameraActivity, 4))
        }

        pillDngChip = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 12), 0, M3eTheme.dp(this@NaturalRawCameraActivity, 12), 0)
            setOnClickListener {
                saveDngEnabled = !saveDngEnabled
                syncControllerParams()
                refreshVisualState()
            }
        }
        pillLensChip = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        pillLutChip = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 12), 0, M3eTheme.dp(this@NaturalRawCameraActivity, 12), 0)
            setOnClickListener {
                lut3dEnabled = !lut3dEnabled
                syncControllerParams()
                refreshVisualState()
            }
        }

        rawPillBar.addView(
            pillDngChip,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 36)).apply {
                marginEnd = M3eTheme.dp(this@NaturalRawCameraActivity, 4)
            }
        )
        rawPillBar.addView(
            pillLensChip,
            LinearLayout.LayoutParams(M3eTheme.dp(this, 36), M3eTheme.dp(this, 36)).apply {
                marginStart = M3eTheme.dp(this@NaturalRawCameraActivity, 2)
                marginEnd = M3eTheme.dp(this@NaturalRawCameraActivity, 2)
            }
        )
        rawPillBar.addView(
            pillLutChip,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 36)).apply {
                marginStart = M3eTheme.dp(this@NaturalRawCameraActivity, 4)
            }
        )

        viewfinderContainer.addView(
            rawPillBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                M3eTheme.dp(this, 44),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = M3eTheme.dp(this@NaturalRawCameraActivity, 12) }
        )

        rootLayout.addView(
            viewfinderContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                marginStart = M3eTheme.dp(this@NaturalRawCameraActivity, 4)
                marginEnd = M3eTheme.dp(this@NaturalRawCameraActivity, 4)
            }
        )

        // ==================== 3. ALT KONTROL PANELİ ====================
        bottomDeck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(M3eTheme.BG_PURE_BLACK)
            setPadding(0, M3eTheme.dp(this@NaturalRawCameraActivity, 14), 0, M3eTheme.dp(this@NaturalRawCameraActivity, 12))
        }

        val shutterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 36), 0, M3eTheme.dp(this@NaturalRawCameraActivity, 36), 0)
        }

        val galleryBtn = FrameLayout(this).apply {
            background = M3eTheme.roundedRect(this@NaturalRawCameraActivity, M3eTheme.SURFACE_DARK, 16, M3eTheme.STROKE_SUBTLE, 1)
            M3eTheme.clipRounded(this, 16)

            galleryThumbView = ImageView(this@NaturalRawCameraActivity).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(M3eIcons.gallery(this@NaturalRawCameraActivity, Color.WHITE, 22))
            }
            addView(
                galleryThumbView,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            )

            galleryVideoBadge = ImageView(this@NaturalRawCameraActivity).apply {
                setImageDrawable(M3eIcons.playTriangle(this@NaturalRawCameraActivity, Color.WHITE, 20))
                visibility = View.GONE
            }
            addView(
                galleryVideoBadge,
                FrameLayout.LayoutParams(M3eTheme.dp(this@NaturalRawCameraActivity, 20), M3eTheme.dp(this@NaturalRawCameraActivity, 20), Gravity.CENTER)
            )

            setOnClickListener { M3eTheme.openLatestOrGallery(this@NaturalRawCameraActivity) }
        }
        shutterRow.addView(galleryBtn, LinearLayout.LayoutParams(M3eTheme.dp(this, 50), M3eTheme.dp(this, 50)))

        shutterRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        shutterOuter = FrameLayout(this).apply {
            background = M3eTheme.circle(this@NaturalRawCameraActivity, M3eTheme.SHUTTER_BEZEL)
            shutterInner = FrameLayout(this@NaturalRawCameraActivity).apply {
                background = M3eTheme.circle(this@NaturalRawCameraActivity, Color.WHITE)
                shutterIcon = ImageView(this@NaturalRawCameraActivity).apply {
                    setImageDrawable(M3eIcons.rawAperture(this@NaturalRawCameraActivity, M3eTheme.ON_PRIMARY_CONTAINER, 24))
                }
                addView(
                    shutterIcon,
                    FrameLayout.LayoutParams(M3eTheme.dp(this@NaturalRawCameraActivity, 24), M3eTheme.dp(this@NaturalRawCameraActivity, 24), Gravity.CENTER)
                )
            }
            addView(
                shutterInner,
                FrameLayout.LayoutParams(M3eTheme.dp(this@NaturalRawCameraActivity, 60), M3eTheme.dp(this@NaturalRawCameraActivity, 60), Gravity.CENTER)
            )
            captureProgress = ProgressBar(this@NaturalRawCameraActivity).apply {
                visibility = View.GONE
            }
            addView(
                captureProgress,
                FrameLayout.LayoutParams(M3eTheme.dp(this@NaturalRawCameraActivity, 30), M3eTheme.dp(this@NaturalRawCameraActivity, 30), Gravity.CENTER)
            )
            setOnClickListener { triggerRawCapture() }
        }
        shutterRow.addView(shutterOuter, LinearLayout.LayoutParams(M3eTheme.dp(this, 76), M3eTheme.dp(this, 76)))

        shutterRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        val flipBtn = FrameLayout(this).apply {
            background = M3eTheme.roundedRect(this@NaturalRawCameraActivity, M3eTheme.SURFACE_DARK, 16)
            addView(
                ImageView(this@NaturalRawCameraActivity).apply {
                    setImageDrawable(M3eIcons.flipCamera(this@NaturalRawCameraActivity, Color.WHITE, 22))
                },
                FrameLayout.LayoutParams(M3eTheme.dp(this@NaturalRawCameraActivity, 22), M3eTheme.dp(this@NaturalRawCameraActivity, 22), Gravity.CENTER)
            )
            setOnClickListener { switchToHardwareMode("PHOTO") }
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
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 16), 0, M3eTheme.dp(this@NaturalRawCameraActivity, 16), 0)
        }
        fun addModeTab(label: String, active: Boolean, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (active) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY)
                setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 16), 0, M3eTheme.dp(this@NaturalRawCameraActivity, 16), 0)
                background = if (active) M3eTheme.roundedRect(this@NaturalRawCameraActivity, M3eTheme.PRIMARY_CONTAINER, 17) else null
                setOnClickListener { onClick() }
            }
            modeRow.addView(
                tv,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 34)).apply {
                    marginStart = M3eTheme.dp(this@NaturalRawCameraActivity, 3)
                    marginEnd = M3eTheme.dp(this@NaturalRawCameraActivity, 3)
                }
            )
        }
        addModeTab("Portre", false) { switchToHardwareMode("PORTRAIT") }
        addModeTab("Fotoğraf", false) { switchToHardwareMode("PHOTO") }
        addModeTab("Gece", false) { switchToHardwareMode("NIGHT") }
        addModeTab("RAW ISP", true) {}
        addModeTab("HDR", false) { switchToHardwareMode("HDR") }

        modeScroll.addView(
            modeRow,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        bottomDeck.addView(
            modeScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, M3eTheme.dp(this, 46)).apply {
                topMargin = M3eTheme.dp(this@NaturalRawCameraActivity, 10)
            }
        )

        val utilityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 22), 0, M3eTheme.dp(this@NaturalRawCameraActivity, 22), 0)
        }

        tuneToggleBtn = FrameLayout(this).apply {
            tuneToggleIcon = ImageView(this@NaturalRawCameraActivity)
            addView(
                tuneToggleIcon,
                FrameLayout.LayoutParams(M3eTheme.dp(this@NaturalRawCameraActivity, 20), M3eTheme.dp(this@NaturalRawCameraActivity, 20), Gravity.CENTER)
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
            background = M3eTheme.roundedRect(this@NaturalRawCameraActivity, M3eTheme.SURFACE_DARK, 22)
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 3), M3eTheme.dp(this@NaturalRawCameraActivity, 3), M3eTheme.dp(this@NaturalRawCameraActivity, 3), M3eTheme.dp(this@NaturalRawCameraActivity, 3))
        }
        val photoTab = FrameLayout(this).apply {
            background = M3eTheme.roundedRect(this@NaturalRawCameraActivity, M3eTheme.SWITCH_ACTIVE, 19)
            addView(
                ImageView(this@NaturalRawCameraActivity).apply {
                    setImageDrawable(M3eIcons.cameraPhoto(this@NaturalRawCameraActivity, M3eTheme.ON_SWITCH_ACTIVE, 19))
                },
                FrameLayout.LayoutParams(M3eTheme.dp(this@NaturalRawCameraActivity, 19), M3eTheme.dp(this@NaturalRawCameraActivity, 19), Gravity.CENTER)
            )
        }
        val videoTab = FrameLayout(this).apply {
            addView(
                ImageView(this@NaturalRawCameraActivity).apply {
                    setImageDrawable(M3eIcons.videoCam(this@NaturalRawCameraActivity, M3eTheme.TEXT_PRIMARY, 19))
                },
                FrameLayout.LayoutParams(M3eTheme.dp(this@NaturalRawCameraActivity, 19), M3eTheme.dp(this@NaturalRawCameraActivity, 19), Gravity.CENTER)
            )
            setOnClickListener { switchToHardwareMode("VIDEO") }
        }
        switchPill.addView(photoTab, LinearLayout.LayoutParams(M3eTheme.dp(this, 48), M3eTheme.dp(this, 38)))
        switchPill.addView(videoTab, LinearLayout.LayoutParams(M3eTheme.dp(this, 48), M3eTheme.dp(this, 38)))
        utilityRow.addView(switchPill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 44)))

        utilityRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        val rightQuickPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = M3eTheme.roundedRect(this@NaturalRawCameraActivity, M3eTheme.SURFACE_DARK, 22)
            setPadding(M3eTheme.dp(this@NaturalRawCameraActivity, 15), 0, M3eTheme.dp(this@NaturalRawCameraActivity, 15), 0)
            rightQuickText = TextView(this@NaturalRawCameraActivity).apply {
                text = "DNG+"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(M3eTheme.RAW_ACCENT)
            }
            addView(rightQuickText)
            setOnClickListener {
                saveDngEnabled = !saveDngEnabled
                syncControllerParams()
                refreshVisualState()
            }
        }
        utilityRow.addView(
            rightQuickPill,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, M3eTheme.dp(this, 44))
        )

        bottomDeck.addView(
            utilityRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, M3eTheme.dp(this, 52)).apply {
                topMargin = M3eTheme.dp(this@NaturalRawCameraActivity, 6)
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
