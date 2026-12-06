package app.grapheneos.camera.isp

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Upstream MainActivity.kt dosyasına dokunmadan:
 * 1) Uygulama simgesinden açıldığında doğrudan Material 3 Expressive kamera arayüzünü başlatır.
 * 2) Kullanıcı "Klasik GrapheneOS" seçerse sağ üst köşeye M3E arayüzüne tek dokunuşla dönüş hapı ekler.
 */
class NaturalRawUiInjectorProvider : ContentProvider() {

    companion object {
        private const val RETURN_PILL_TAG = "m3e_return_launcher_pill"
    }

    override fun onCreate(): Boolean {
        val app = context?.applicationContext as? Application ?: return true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity.javaClass.simpleName == "MainActivity" && !M3eLaunchGuard.preferLegacyUi) {
                    val intent = Intent(activity, HardwareAutoCameraActivity::class.java)
                    activity.startActivity(intent)
                    M3eTheme.disableTransition(activity)
                    activity.finish()
                }
            }

            override fun onActivityResumed(activity: Activity) {
                val simpleName = activity.javaClass.simpleName
                if (simpleName == "MainActivity" || simpleName == "CaptureActivity") {
                    attachReturnPill(activity)
                }
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        return true
    }

    private fun attachReturnPill(activity: Activity) {
        val contentRoot = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (contentRoot.findViewWithTag<TextView>(RETURN_PILL_TAG) != null) return

        val pill = TextView(activity).apply {
            tag = RETURN_PILL_TAG
            text = "M3E Kamera"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(M3eTheme.ON_PRIMARY_CONTAINER)
            setPadding(M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 7), M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 7))
            elevation = M3eTheme.dp(activity, 12).toFloat()
            background = M3eTheme.roundedRect(activity, M3eTheme.PRIMARY_CONTAINER, 18)
            setOnClickListener {
                M3eLaunchGuard.preferLegacyUi = false
                activity.startActivity(Intent(activity, HardwareAutoCameraActivity::class.java))
                M3eTheme.disableTransition(activity)
                activity.finish()
            }
        }

        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            topMargin = M3eTheme.dp(activity, 52)
            marginEnd = M3eTheme.dp(activity, 14)
        }

        contentRoot.addView(pill, params)

        ViewCompat.setOnApplyWindowInsetsListener(pill) { v, insets ->
            val topInset = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val lp = v.layoutParams as? FrameLayout.LayoutParams
            if (lp != null) {
                lp.topMargin = topInset + M3eTheme.dp(activity, 10)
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
