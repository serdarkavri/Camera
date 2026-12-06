package app.grapheneos.camera.isp

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * GrapheneOS'un mevcut MainActivity / XML kaynak kodlarını bozmadan (sıfır merge çakışması)
 * kamera ekranının üst köşesine "RAW ISP" geçiş düğmesi ekler.
 */
class NaturalRawUiInjectorProvider : ContentProvider() {

    companion object {
        private const val BUTTON_TAG = "graphene_rust_isp_launcher_pill"
    }

    override fun onCreate(): Boolean {
        val app = context?.applicationContext as? Application ?: return true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                val simpleName = activity.javaClass.simpleName
                if (simpleName == "MainActivity" || simpleName == "CaptureActivity") {
                    attachNaturalRawPill(activity)
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        return true
    }

    private fun attachNaturalRawPill(activity: Activity) {
        val contentRoot = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (contentRoot.findViewWithTag<TextView>(BUTTON_TAG) != null) return

        val dm = activity.resources.displayMetrics
        fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), dm).toInt()

        val pill = TextView(activity).apply {
            tag = BUTTON_TAG
            text = "RAW ISP"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0D1117"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            elevation = dp(12).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#E6FFB300"))
                setStroke(dp(1), Color.parseColor("#FFFFFFFF"))
            }
            setOnClickListener {
                val intent = Intent(activity, NaturalRawCameraActivity::class.java)
                activity.startActivity(intent)
            }
        }

        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            topMargin = dp(56)
            marginEnd = dp(14)
        }

        contentRoot.addView(pill, params)

        ViewCompat.setOnApplyWindowInsetsListener(pill) { v, insets ->
            val topInset = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val lp = v.layoutParams as? FrameLayout.LayoutParams
            if (lp != null) {
                lp.topMargin = topInset + dp(12)
                v.layoutParams = lp
            }
            insets
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
