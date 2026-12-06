package app.grapheneos.camera.isp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class ViewfinderOverlayView(context: Context) : View(context) {

    companion object {
        const val GRID_W = 48
        const val GRID_H = 36
    }

    var gridMode: Int = 0 // 0=Kapalı, 1=3x3, 2=Altın Oran (Phi 1.618)
    var showHistogram: Boolean = false
    var showZebra: Boolean = false
    var showFocusPeaking: Boolean = false
    var showHorizonLevel: Boolean = false

    private var histData = ByteArray(192)
    private var gridData = ByteArray(GRID_W * GRID_H)
    private var hasAnalysisData: Boolean = false
    private var sourceRotationDeg: Int = 90
    private var isFrontCamera: Boolean = false
    private var rollDegrees: Float = 0f

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = M3eTheme.dpF(context, 0.9f)
    }

    private val goldenAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66FFD996")
        style = Paint.Style.STROKE
        strokeWidth = M3eTheme.dpF(context, 1.0f)
    }

    private val histBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99101216")
        style = Paint.Style.FILL
    }

    private val histBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = M3eTheme.dpF(context, 1.0f)
    }

    private val histRedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AAFF453A")
        style = Paint.Style.FILL
    }

    private val histGreenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AA32D74B")
        style = Paint.Style.FILL
    }

    private val histBluePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AA5BB5F8")
        style = Paint.Style.FILL
    }

    private val zebraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#BBFF453A")
        style = Paint.Style.STROKE
        strokeWidth = M3eTheme.dpF(context, 1.6f)
    }

    private val peakingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B532F0FF")
        style = Paint.Style.STROKE
        strokeWidth = M3eTheme.dpF(context, 1.8f)
    }

    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = M3eTheme.dpF(context, 1.8f)
        strokeCap = Paint.Cap.ROUND
    }

    private val levelRefPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = M3eTheme.dpF(context, 1.2f)
        strokeCap = Paint.Cap.ROUND
    }

    private val histRect = RectF()
    private val pathR = Path()
    private val pathG = Path()
    private val pathB = Path()

    init {
        isClickable = false
        isFocusable = false
    }

    fun applySettings(settings: CameraSettingsStore) {
        gridMode = settings.gridMode
        showHistogram = settings.showHistogram
        showZebra = settings.showZebra
        showFocusPeaking = settings.showFocusPeaking
        showHorizonLevel = settings.showHorizonLevel
        invalidate()
    }

    fun updateAnalysis(
        histBytes: ByteArray,
        gridBytes: ByteArray,
        rotationDeg: Int,
        frontCam: Boolean
    ) {
        if (histBytes.size >= 192) {
            System.arraycopy(histBytes, 0, histData, 0, 192)
        }
        if (gridBytes.size >= GRID_W * GRID_H) {
            System.arraycopy(gridBytes, 0, gridData, 0, GRID_W * GRID_H)
        }
        sourceRotationDeg = rotationDeg
        isFrontCamera = frontCam
        hasAnalysisData = true
        postInvalidateOnAnimation()
    }

    fun updateHorizonRoll(degrees: Float) {
        if (!showHorizonLevel) return
        rollDegrees = degrees
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 10f || h < 10f) return

        // 1. Zebra & Focus Peaking (analiz verisi varsa)
        if (hasAnalysisData && (showZebra || showFocusPeaking)) {
            drawGridAnalysisOverlays(canvas, w, h)
        }

        // 2. Kılavuz Izgara (3x3 veya Altın Oran Phi = 1.618)
        if (gridMode == 1) {
            drawRuleOfThirds(canvas, w, h)
        } else if (gridMode == 2) {
            drawGoldenRatioGrid(canvas, w, h)
        }

        // 3. Su Terazisi / Ufuk Çizgisi
        if (showHorizonLevel) {
            drawHorizonLevel(canvas, w, h)
        }

        // 4. Canlı RGB Histogram (üst sağ cam hap)
        if (showHistogram && hasAnalysisData) {
            drawRgbHistogram(canvas, w)
        }
    }

    private fun drawRuleOfThirds(canvas: Canvas, w: Float, h: Float) {
        val x1 = w / 3f
        val x2 = (2f * w) / 3f
        val y1 = h / 3f
        val y2 = (2f * h) / 3f
        canvas.drawLine(x1, 0f, x1, h, gridPaint)
        canvas.drawLine(x2, 0f, x2, h, gridPaint)
        canvas.drawLine(0f, y1, w, y1, gridPaint)
        canvas.drawLine(0f, y2, w, y2, gridPaint)
    }

    private fun drawGoldenRatioGrid(canvas: Canvas, w: Float, h: Float) {
        // Altın Oran (Phi 1.618): 0.382 ve 0.618 kesim çizgileri + altın kesişim noktaları
        val x1 = w * 0.382f
        val x2 = w * 0.618f
        val y1 = h * 0.382f
        val y2 = h * 0.618f
        canvas.drawLine(x1, 0f, x1, h, goldenAccentPaint)
        canvas.drawLine(x2, 0f, x2, h, goldenAccentPaint)
        canvas.drawLine(0f, y1, w, y1, goldenAccentPaint)
        canvas.drawLine(0f, y2, w, y2, goldenAccentPaint)

        val r = M3eTheme.dpF(context, 3.2f)
        canvas.drawCircle(x1, y1, r, goldenAccentPaint)
        canvas.drawCircle(x2, y1, r, goldenAccentPaint)
        canvas.drawCircle(x1, y2, r, goldenAccentPaint)
        canvas.drawCircle(x2, y2, r, goldenAccentPaint)
    }

    private fun drawHorizonLevel(canvas: Canvas, w: Float, h: Float) {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val refLen = M3eTheme.dpF(context, 56f)
        val innerGap = M3eTheme.dpF(context, 18f)

        // Sabit referans ufuk çentikleri
        canvas.drawLine(cx - refLen, cy, cx - innerGap, cy, levelRefPaint)
        canvas.drawLine(cx + innerGap, cy, cx + refLen, cy, levelRefPaint)

        // En yakın 90 dereceye olan sapma (dikey, yatay veya baş aşağı hepsinde çalışır)
        val mod90 = ((rollDegrees % 90f) + 90f) % 90f
        val delta = if (mod90 > 45f) mod90 - 90f else mod90
        val isLevel = abs(delta) <= 1.6f

        levelPaint.color = if (isLevel) M3eTheme.STABILITY_GOOD else Color.WHITE
        val rad = Math.toRadians((-delta).toDouble())
        val barHalf = M3eTheme.dpF(context, 34f)
        val dx = (cos(rad) * barHalf).toFloat()
        val dy = (sin(rad) * barHalf).toFloat()
        canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, levelPaint)
    }

    private fun drawGridAnalysisOverlays(canvas: Canvas, w: Float, h: Float) {
        val cellScreenW = w / (if (sourceRotationDeg == 90 || sourceRotationDeg == 270) GRID_H else GRID_W).toFloat()
        val cellScreenH = h / (if (sourceRotationDeg == 90 || sourceRotationDeg == 270) GRID_W else GRID_H).toFloat()

        for (gy in 0 until GRID_H) {
            val rowOff = gy * GRID_W
            for (gx in 0 until GRID_W) {
                val flags = gridData[rowOff + gx].toInt() and 0xFF
                if (flags == 0) continue

                val nx = (gx + 0.5f) / GRID_W.toFloat()
                val ny = (gy + 0.5f) / GRID_H.toFloat()

                // Sensör koordinatını ekran yönelimine çevir
                var sxNorm: Float
                var syNorm: Float
                when (sourceRotationDeg) {
                    90 -> {
                        sxNorm = 1f - ny
                        syNorm = nx
                    }
                    270 -> {
                        sxNorm = ny
                        syNorm = 1f - nx
                    }
                    180 -> {
                        sxNorm = 1f - nx
                        syNorm = 1f - ny
                    }
                    else -> {
                        sxNorm = nx
                        syNorm = ny
                    }
                }
                if (isFrontCamera) {
                    sxNorm = 1f - sxNorm
                }

                val cx = sxNorm * w
                val cy = syNorm * h
                val hw = cellScreenW * 0.45f
                val hh = cellScreenH * 0.45f

                // Bit 0: Zebra (diyagonal patlama çizgisi)
                if (showZebra && (flags and 1) != 0) {
                    canvas.drawLine(cx - hw, cy + hh, cx + hw, cy - hh, zebraPaint)
                }

                // Bit 1: Focus Peaking (keskin odak kenar parlaması)
                if (showFocusPeaking && (flags and 2) != 0) {
                    canvas.drawPoint(cx, cy, peakingPaint)
                    canvas.drawLine(cx - hw * 0.45f, cy, cx + hw * 0.45f, cy, peakingPaint)
                }
            }
        }
    }

    private fun drawRgbHistogram(canvas: Canvas, w: Float) {
        val boxW = M3eTheme.dpF(context, 128f)
        val boxH = M3eTheme.dpF(context, 52f)
        val padRight = M3eTheme.dpF(context, 12f)
        val padTop = M3eTheme.dpF(context, 46f)
        val radius = M3eTheme.dpF(context, 10f)

        histRect.set(w - padRight - boxW, padTop, w - padRight, padTop + boxH)
        canvas.drawRoundRect(histRect, radius, radius, histBgPaint)
        canvas.drawRoundRect(histRect, radius, radius, histBorderPaint)

        val innerL = histRect.left + M3eTheme.dpF(context, 6f)
        val innerR = histRect.right - M3eTheme.dpF(context, 6f)
        val innerB = histRect.bottom - M3eTheme.dpF(context, 5f)
        val innerH = boxH - M3eTheme.dpF(context, 12f)
        val stepX = (innerR - innerL) / 63f

        fun buildChannelPath(path: Path, offset: Int) {
            path.reset()
            path.moveTo(innerL, innerB)
            for (i in 0 until 64) {
                val mag = (histData[offset + i].toInt() and 0xFF) / 255f
                val px = innerL + i * stepX
                val py = innerB - mag * innerH
                path.lineTo(px, py)
            }
            path.lineTo(innerR, innerB)
            path.close()
        }

        buildChannelPath(pathR, 0)
        buildChannelPath(pathG, 64)
        buildChannelPath(pathB, 128)

        canvas.drawPath(pathR, histRedPaint)
        canvas.drawPath(pathG, histGreenPaint)
        canvas.drawPath(pathB, histBluePaint)
    }
}
