package app.grapheneos.camera.isp

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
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

/**
 * Faz 4: GrapheneOS Camera + Rust ISP (Natural RAW) tam ekran çekim arayüzü.
 * - Canlı Camera2 önizleme (EDGE_MODE_OFF, NOISE_REDUCTION_MODE_OFF)
 * - EV Pozlama kaydırıcısı (-2.0 EV .. +2.0 EV)
 * - Kenar Korumalı YCbCr Denoise kaydırıcısı (0.00 .. 1.00)
 * - Ham Adobe DNG kayıt anahtarı (ON / OFF)
 * - 3D Tetrahedral LUT renk profili anahtarı (ON / OFF)
 */
class NaturalRawCameraActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        private const val TAG = "NaturalRawActivity"
        private const val REQ_CAMERA_PERM = 4001
    }

    private lateinit var hybridManager: HybridCameraModeManager
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusBadge: TextView
    private lateinit var evValueText: TextView
    private lateinit var denoiseValueText: TextView
    private lateinit var dngToggleBtn: TextView
    private lateinit var lutToggleBtn: TextView
    private lateinit var shutterButton: FrameLayout
    private lateinit var captureProgress: ProgressBar

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var isSurfaceReady = false
    private var isCapturing = false

    // Kullanıcı kontrol durumları
    private var currentEv: Float = 0.0f
    private var currentDenoise: Float = 0.35f
    private var saveDngEnabled: Boolean = true
    private var lut3dEnabled: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        hybridManager = HybridCameraModeManager(this)
        setContentView(buildUiLayout())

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
            if (isSurfaceReady) {
                startRawPreview(surfaceView.holder.surface)
            }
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

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Oturum aktifse devam eder
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        isSurfaceReady = false
        hybridManager.release()
    }

    private fun startRawPreview(surface: Surface) {
        statusBadge.text = "Rust ISP başlatılıyor..."
        uiScope.launch {
            val result = hybridManager.switchToNaturalRawMode(surface)
            result.onSuccess { profile ->
                syncControllerParams()
                val rawSize = profile.bestRawSize()
                statusBadge.text = "RUST ISP • ${profile.colorFilterArrangement} • ${rawSize?.width ?: 0}x${rawSize?.height ?: 0}"
            }.onFailure { err ->
                Log.e(TAG, "Natural RAW başlatılamadı", err)
                statusBadge.text = "Hata: ${err.message}"
                Toast.makeText(
                    this@NaturalRawCameraActivity,
                    "RAW ISP başlatılamadı: ${err.message}",
                    Toast.LENGTH_LONG
                ).show()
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
            Toast.makeText(this, "RAW sensör oturumu henüz hazır değil.", Toast.LENGTH_SHORT).show()
            return
        }

        syncControllerParams()
        isCapturing = true
        shutterButton.isEnabled = false
        shutterButton.alpha = 0.45f
        captureProgress.visibility = View.VISIBLE
        statusBadge.text = "Rust ISP işleniyor (Linear f32)..."

        val rotationDegrees = getDisplayRotationDegrees()
        uiScope.launch {
            val result = controller.captureNaturalRawPhoto(rotationDegrees)
            isCapturing = false
            shutterButton.isEnabled = true
            shutterButton.alpha = 1.0f
            captureProgress.visibility = View.GONE

            result.onSuccess { saved ->
                val formatLabel = if (saved.dngUri != null) "JPEG + DNG" else "JPEG"
                val msStr = String.format(Locale.US, "%.1f", saved.ispProcessingTimeMs)
                statusBadge.text = "Kaydedildi • $formatLabel • ${msStr} ms"
                Toast.makeText(
                    this@NaturalRawCameraActivity,
                    "Natural RAW kaydedildi ($formatLabel • ${msStr} ms)",
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { err ->
                Log.e(TAG, "Çekim hatası", err)
                statusBadge.text = "Çekim hatası"
                Toast.makeText(
                    this@NaturalRawCameraActivity,
                    "Çekim başarısız: ${err.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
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

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun makePillBackground(fillColor: Int, strokeColor: Int, radiusDp: Int = 20): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun updateToggleChip(view: TextView, label: String, active: Boolean) {
        view.text = if (active) "$label: ON" else "$label: OFF"
        if (active) {
            view.setTextColor(Color.parseColor("#0D1117"))
            view.background = makePillBackground(
                Color.parseColor("#FFB300"),
                Color.parseColor("#FFD54F"),
                16
            )
        } else {
            view.setTextColor(Color.parseColor("#E0E0E0"))
            view.background = makePillBackground(
                Color.parseColor("#AA1C1F26"),
                Color.parseColor("#66FFFFFF"),
                16
            )
        }
    }

    private fun buildUiLayout(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Canlı Camera2 Önizleme Yüzeyi (4:3 sensör oranı korunarak ortalanır)
        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@NaturalRawCameraActivity)
        }
        val screenW = resources.displayMetrics.widthPixels
        val previewH = (screenW * 4) / 3
        val previewParams = FrameLayout.LayoutParams(screenW, previewH, Gravity.CENTER)
        root.addView(surfaceView, previewParams)

        // 2. Üst Kontrol Çubuğu (AUTO Dönüş, Durum Rozeti, DNG & LUT Anahtarları)
        val topContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(10))
            setBackgroundColor(Color.parseColor("#99000000"))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val backToAutoBtn = TextView(this).apply {
            text = "← AUTO"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = makePillBackground(
                Color.parseColor("#CC22262E"),
                Color.parseColor("#88FFFFFF"),
                16
            )
            setOnClickListener { finish() }
        }
        topRow.addView(backToAutoBtn)

        val spacer = View(this)
        topRow.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))

        dngToggleBtn = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener {
                saveDngEnabled = !saveDngEnabled
                updateToggleChip(this, "DNG", saveDngEnabled)
                syncControllerParams()
            }
        }
        updateToggleChip(dngToggleBtn, "DNG", saveDngEnabled)
        topRow.addView(dngToggleBtn)

        lutToggleBtn = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener {
                lut3dEnabled = !lut3dEnabled
                updateToggleChip(this, "3D LUT", lut3dEnabled)
                syncControllerParams()
            }
        }
        updateToggleChip(lutToggleBtn, "3D LUT", lut3dEnabled)
        val lutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) }
        topRow.addView(lutToggleBtn, lutParams)

        topContainer.addView(topRow)

        statusBadge = TextView(this).apply {
            text = "Natural RAW (Rust ISP v0.3.0)"
            textSize = 12f
            setTextColor(Color.parseColor("#B0BEC5"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        topContainer.addView(statusBadge)

        root.addView(
            topContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        // 3. Alt Kontrol Paneli (EV Pozlama, Denoise Kaydırıcıları + Deklanşör)
        val bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(22))
            setBackgroundColor(Color.parseColor("#CC0A0C10"))
        }

        // EV Pozlama Satırı (-2.0 .. +2.0 EV, 40 adım = 0.1 EV)
        val evRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val evLabel = TextView(this).apply {
            text = "EV"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFD54F"))
            width = dp(64)
        }
        evValueText = TextView(this).apply {
            text = "+0.0 EV"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.END
            width = dp(60)
        }
        val evSeekBar = SeekBar(this).apply {
            max = 40
            progress = 20 // 0.0 EV
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    currentEv = (progress - 20) * 0.1f
                    val sign = if (currentEv >= 0f) "+" else ""
                    evValueText.text = String.format(Locale.US, "%s%.1f EV", sign, currentEv)
                    syncControllerParams()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        evRow.addView(evLabel)
        evRow.addView(evSeekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        evRow.addView(evValueText)
        bottomPanel.addView(evRow)

        // Denoise Satırı (0.00 .. 1.00)
        val dnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(14))
        }
        val dnLabel = TextView(this).apply {
            text = "DENOISE"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#90CAF9"))
            width = dp(64)
        }
        denoiseValueText = TextView(this).apply {
            text = "0.35"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.END
            width = dp(60)
        }
        val dnSeekBar = SeekBar(this).apply {
            max = 100
            progress = 35
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    currentDenoise = progress / 100f
                    denoiseValueText.text = String.format(Locale.US, "%.2f", currentDenoise)
                    syncControllerParams()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        dnRow.addView(dnLabel)
        dnRow.addView(dnSeekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        dnRow.addView(denoiseValueText)
        bottomPanel.addView(dnRow)

        // Deklanşör ve İşlem Göstergesi
        val shutterRow = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(80)
            )
        }

        shutterButton = FrameLayout(this).apply {
            val size = dp(72)
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(4), Color.WHITE)
            }
            val innerDot = View(this@NaturalRawCameraActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#FFB300"))
                }
            }
            addView(innerDot, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
            setOnClickListener { triggerRawCapture() }
        }
        shutterRow.addView(shutterButton)

        captureProgress = ProgressBar(this).apply {
            visibility = View.GONE
        }
        shutterRow.addView(
            captureProgress,
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER)
        )

        bottomPanel.addView(shutterRow)

        root.addView(
            bottomPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        // Çentik ve navigasyon çubuğu güvenli alan boşlukları (System Bar Insets)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topContainer.setPadding(dp(14), bars.top + dp(10), dp(14), dp(10))
            bottomPanel.setPadding(dp(18), dp(14), dp(18), bars.bottom + dp(18))
            insets
        }

        return root
    }
}
