package app.grapheneos.camera.isp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.provider.MediaStore
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

/**
 * Klasik GrapheneOS arayüzüne bilinçli dönüş bayrağı.
 * Varsayılan olarak uygulama doğrudan Material 3 Expressive arayüzüyle açılır.
 */
object M3eLaunchGuard {
    @Volatile
    var preferLegacyUi: Boolean = false
}

/**
 * Material 3 Expressive (Pixel Camera M3E) ortak renk paleti, ölçüler,
 * hizalı kaydırıcı satırları ve vektör ikon çizimleri.
 */
object M3eTheme {
    val BG_PURE_BLACK = Color.parseColor("#000000")
    val SURFACE_DARK = Color.parseColor("#24262B")
    val SURFACE_CARD = Color.parseColor("#DE16181D")
    val SURFACE_PILL_GLASS = Color.parseColor("#BA121418")
    val SHUTTER_BEZEL = Color.parseColor("#2C2E34")

    val PRIMARY_CONTAINER = Color.parseColor("#B8D4FF")
    val ON_PRIMARY_CONTAINER = Color.parseColor("#062E6F")

    val SWITCH_ACTIVE = Color.parseColor("#5BB5F8")
    val ON_SWITCH_ACTIVE = Color.parseColor("#002B47")

    val RAW_ACCENT = Color.parseColor("#FFD996")
    val ON_RAW_ACCENT = Color.parseColor("#2E1900")

    val VIDEO_RED = Color.parseColor("#FF453A")
    val TEXT_PRIMARY = Color.parseColor("#F1F3F4")
    val TEXT_SECONDARY = Color.parseColor("#B8BDC4")
    val TEXT_MUTED = Color.parseColor("#8E949D")
    val TRACK_INACTIVE = Color.parseColor("#3E424B")
    val STROKE_SUBTLE = Color.parseColor("#24FFFFFF")

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    fun dpF(context: Context, value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        )

    fun roundedRect(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpF(context, radiusDp.toFloat())
        setColor(fillColor)
        if (strokeColor != null) {
            setStroke(dp(context, strokeWidthDp), strokeColor)
        }
    }

    fun circle(
        context: Context,
        fillColor: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fillColor)
        if (strokeColor != null) {
            setStroke(dp(context, strokeWidthDp), strokeColor)
        }
    }

    fun clipRounded(view: View, radiusDp: Int) {
        val radiusPx = dpF(view.context, radiusDp.toFloat())
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
            }
        }
        view.clipToOutline = true
    }

    fun styleSeekBar(seekBar: SeekBar, activeColor: Int = PRIMARY_CONTAINER) {
        val ctx = seekBar.context
        val trackHeight = dp(ctx, 4)
        val radius = dpF(ctx, 2f)

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(TRACK_INACTIVE)
            setSize(-1, trackHeight)
        }

        val prog = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(activeColor)
            setSize(-1, trackHeight)
        }

        val clipProg = ClipDrawable(prog, Gravity.START, ClipDrawable.HORIZONTAL)
        val layer = LayerDrawable(arrayOf(bg, clipProg)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }

        val thumbSize = dp(ctx, 18)
        val thumbDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(thumbSize, thumbSize)
            setColor(Color.WHITE)
            setStroke(dp(ctx, 2), Color.parseColor("#33000000"))
        }

        seekBar.progressDrawable = layer
        seekBar.thumb = thumbDrawable
        seekBar.splitTrack = false
        seekBar.setPadding(dp(ctx, 10), 0, dp(ctx, 10), 0)
    }

    data class SliderRowRefs(
        val container: LinearLayout,
        val seekBar: SeekBar,
        val valueText: TextView
    )

    /**
     * Kesin 3 sütunlu hizalı kaydırıcı satırı:
     * [Sabit 64dp Etiket] | [Esnek 1f M3E Kaydırıcı] | [Sabit 58dp Sağa Hizalı Değer]
     */
    fun createAlignedSliderRow(
        context: Context,
        label: String,
        initialValue: String,
        max: Int,
        progress: Int,
        activeColor: Int = PRIMARY_CONTAINER,
        onChange: (progress: Int, fromUser: Boolean) -> Unit
    ): SliderRowRefs {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 34)
            )
        }

        val labelView = TextView(context).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT_SECONDARY)
            maxLines = 1
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }

        val seekBar = SeekBar(context).apply {
            this.max = max
            this.progress = progress
            styleSeekBar(this, activeColor)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    onChange(p, fromUser)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val valueView = TextView(context).apply {
            text = initialValue
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(TEXT_PRIMARY)
            maxLines = 1
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        row.addView(labelView, LinearLayout.LayoutParams(dp(context, 62), LinearLayout.LayoutParams.MATCH_PARENT))
        row.addView(seekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(valueView, LinearLayout.LayoutParams(dp(context, 58), LinearLayout.LayoutParams.MATCH_PARENT))

        return SliderRowRefs(row, seekBar, valueView)
    }

    fun openSystemGallery(activity: Activity) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(activity, "Galeri uygulaması açılamadı.", Toast.LENGTH_SHORT).show()
        }
    }

    fun disableTransition(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(0, 0)
        }
    }
}

/**
 * Sıfır XML bağımlılığı ile Material 3 Expressive keskin vektör ikonlar.
 */
object M3eIcons {

    private abstract class VectorIcon(
        private val sizePx: Int,
        protected val color: Int
    ) : Drawable() {
        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        protected fun strokePaint(w: Float): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = this@VectorIcon.color
            style = Paint.Style.STROKE
            strokeWidth = w
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        protected fun fillPaint(): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = this@VectorIcon.color
            style = Paint.Style.FILL
        }
    }

    fun gallery(ctx: Context, color: Int = Color.WHITE, sizeDp: Int = 22): Drawable {
        val sz = M3eTheme.dp(ctx, sizeDp)
        return object : VectorIcon(sz, color) {
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                val sw = w * 0.085f
                val p = strokePaint(sw)
                // Ön çerçeve
                val r = RectF(w * 0.24f, h * 0.14f, w * 0.88f, h * 0.74f)
                canvas.drawRoundRect(r, w * 0.12f, w * 0.12f, p)
                // Arka katman köşesi
                val back = Path().apply {
                    moveTo(w * 0.12f, h * 0.34f)
                    lineTo(w * 0.12f, h * 0.80f)
                    quadTo(w * 0.12f, h * 0.88f, w * 0.20f, h * 0.88f)
                    lineTo(w * 0.72f, h * 0.88f)
                }
                canvas.drawPath(back, p)
                // Dağ silüeti
                val mt = Path().apply {
                    moveTo(w * 0.32f, h * 0.62f)
                    lineTo(w * 0.48f, h * 0.44f)
                    lineTo(w * 0.60f, h * 0.56f)
                    lineTo(w * 0.70f, h * 0.46f)
                    lineTo(w * 0.80f, h * 0.62f)
                }
                canvas.drawPath(mt, p)
            }
        }
    }

    fun flipCamera(ctx: Context, color: Int = Color.WHITE, sizeDp: Int = 22): Drawable {
        val sz = M3eTheme.dp(ctx, sizeDp)
        return object : VectorIcon(sz, color) {
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                val sw = w * 0.09f
                val p = strokePaint(sw)
                val oval = RectF(w * 0.18f, h * 0.18f, w * 0.82f, h * 0.82f)
                // Üst yay
                canvas.drawArc(oval, -155f, 130f, false, p)
                // Alt yay
                canvas.drawArc(oval, 25f, 130f, false, p)
                // Sağ üst ok başı
                val a1 = Path().apply {
                    moveTo(w * 0.69f, h * 0.17f)
                    lineTo(w * 0.81f, h * 0.32f)
                    lineTo(w * 0.65f, h * 0.36f)
                }
                canvas.drawPath(a1, p)
                // Sol alt ok başı
                val a2 = Path().apply {
                    moveTo(w * 0.31f, h * 0.83f)
                    lineTo(w * 0.19f, h * 0.68f)
                    lineTo(w * 0.35f, h * 0.64f)
                }
                canvas.drawPath(a2, p)
            }
        }
    }

    fun cameraPhoto(ctx: Context, color: Int = Color.WHITE, sizeDp: Int = 20): Drawable {
        val sz = M3eTheme.dp(ctx, sizeDp)
        return object : VectorIcon(sz, color) {
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                val fp = fillPaint()
                val body = RectF(w * 0.10f, h * 0.27f, w * 0.90f, h * 0.84f)
                canvas.drawRoundRect(body, w * 0.13f, w * 0.13f, fp)
                val bump = Path().apply {
                    moveTo(w * 0.32f, h * 0.29f)
                    lineTo(w * 0.39f, h * 0.16f)
                    lineTo(w * 0.61f, h * 0.16f)
                    lineTo(w * 0.68f, h * 0.29f)
                    close()
                }
                canvas.drawPath(bump, fp)
                // Lens boşluğu
                val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = if (color == Color.WHITE) Color.parseColor("#24262B") else Color.parseColor("#5BB5F8")
                    style = Paint.Style.STROKE
                    strokeWidth = w * 0.09f
                }
                canvas.drawCircle(w * 0.50f, h * 0.55f, w * 0.17f, hole)
            }
        }
    }

    fun videoCam(ctx: Context, color: Int = Color.WHITE, sizeDp: Int = 20): Drawable {
        val sz = M3eTheme.dp(ctx, sizeDp)
        return object : VectorIcon(sz, color) {
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                val fp = fillPaint()
                val body = RectF(w * 0.10f, h * 0.26f, w * 0.66f, h * 0.74f)
                canvas.drawRoundRect(body, w * 0.11f, w * 0.11f, fp)
                val cone = Path().apply {
                    moveTo(w * 0.68f, h * 0.44f)
                    lineTo(w * 0.90f, h * 0.29f)
                    lineTo(w * 0.90f, h * 0.71f)
                    lineTo(w * 0.68f, h * 0.56f)
                    close()
                }
                canvas.drawPath(cone, fp)
            }
        }
    }

    fun tuneSettings(ctx: Context, color: Int = Color.WHITE, sizeDp: Int = 20): Drawable {
        val sz = M3eTheme.dp(ctx, sizeDp)
        return object : VectorIcon(sz, color) {
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                val sw = w * 0.095f
                val sp = strokePaint(sw)
                val fp = fillPaint()
                // 3 hizalı ayar çizgisi + sürgü noktaları
                val ys = floatArrayOf(h * 0.25f, h * 0.50f, h * 0.75f)
                val xs = floatArrayOf(w * 0.66f, w * 0.34f, w * 0.58f)
                for (i in 0..2) {
                    canvas.drawLine(w * 0.14f, ys[i], w * 0.86f, ys[i], sp)
                    canvas.drawCircle(xs[i], ys[i], w * 0.10f, fp)
                }
            }
        }
    }

    fun crescentMoon(ctx: Context, color: Int = Color.WHITE, sizeDp: Int = 20): Drawable {
        val sz = M3eTheme.dp(ctx, sizeDp)
        return object : VectorIcon(sz, color) {
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                val fp = fillPaint()
                val path = Path().apply {
                    val outer = RectF(w * 0.16f, h * 0.16f, w * 0.84f, h * 0.84f)
                    arcTo(outer, 45f, 255f, true)
                    quadTo(w * 0.46f, h * 0.54f, w * 0.74f, h * 0.74f)
                    close()
                }
                canvas.drawPath(path, fp)
            }
        }
    }

    fun rawAperture(ctx: Context, color: Int = Color.parseColor("#062E6F"), sizeDp: Int = 22): Drawable {
        val sz = M3eTheme.dp(ctx, sizeDp)
        return object : VectorIcon(sz, color) {
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                val sw = w * 0.09f
                val p = strokePaint(sw)
                canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.36f, p)
                canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.13f, fillPaint())
            }
        }
    }

    fun infoBadge(ctx: Context, color: Int = Color.WHITE, sizeDp: Int = 20): Drawable {
        val sz = M3eTheme.dp(ctx, sizeDp)
        return object : VectorIcon(sz, color) {
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                val sw = w * 0.09f
                val p = strokePaint(sw)
                canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.40f, p)
                val iconColor = color
                val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = iconColor
                    textSize = h * 0.54f
                    typeface = Typeface.DEFAULT_BOLD
                    textAlign = Paint.Align.CENTER
                }
                val fm = tp.fontMetrics
                val cy = h * 0.5f - (fm.ascent + fm.descent) / 2f
                canvas.drawText("?", w * 0.5f, cy, tp)
            }
        }
    }
}
