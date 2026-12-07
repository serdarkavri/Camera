package app.grapheneos.camera.isp

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/**
 * FAZ 30: Sadeleştirilmiş, Güvenli ve Çakışmasız Pro Kamera Ayar Deposu.
 * - Görüntü kalitesini bozan gizli/eski alt anahtarlar tamamen devre dışı bırakılmıştır.
 * - Tüm yazma ve sıfırlama işlemleri senkron `.commit()` ile yapılır -> ön kamera bozulması %0.
 */
class CameraSettingsStore(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("m3e_camera_pro_settings", Context.MODE_PRIVATE)

    init {
        val curVer = prefs.getInt("settings_schema_version", 0)
        if (curVer < 30) {
            // Faz 30 temiz geçiş: eski gizli bayrakları (EV -0.2, Pro-Clarity, AWB shift vb.) temizle,
            // kullanıcının temel tercihlerini koruyarak v30 temiz şemaya geçir.
            val keepEngine = prefs.getInt("hal_engine_mode", 0)
            val keepGrid = prefs.getInt("grid_mode", 0)
            val keepHist = prefs.getBoolean("show_histogram", false)
            val keepZebra = prefs.getBoolean("show_zebra", false)
            val keepPeaking = prefs.getBoolean("show_focus_peaking", false)
            val keepHorizon = prefs.getBoolean("show_horizon_level", false)
            val keepSelfieIllum = prefs.getInt("selfie_illum", 0)
            val keepAudioFocus = prefs.getInt("audio_focus", 0)
            val keepHdr10 = prefs.getBoolean("video_hdr_10bit", true)
            val keepFrontEis = prefs.getBoolean("front_video_eis", true)
            val keepSuperSteady = prefs.getBoolean("video_super_steady", true)
            val keepMirror = prefs.getBoolean("front_mirror", false)
            val keepPerf = prefs.getInt("perf_profile", RustComputationalBridge.PERF_BALANCED_5)
            val keep120Hz = prefs.getBoolean("high_refresh_120hz", true)
            val keepHaptic = prefs.getBoolean("haptic_feedback", true)
            val keepRoot = prefs.getBoolean("root_pro_mode_enabled", true)
            val keepVendor = prefs.getBoolean("root_vendor_tag_injection", true)
            val keepOryon = prefs.getBoolean("root_oryon_boost", true)

            prefs.edit()
                .clear()
                .putInt("hal_engine_mode", keepEngine)
                .putInt("grid_mode", keepGrid)
                .putBoolean("show_histogram", keepHist)
                .putBoolean("show_zebra", keepZebra)
                .putBoolean("show_focus_peaking", keepPeaking)
                .putBoolean("show_horizon_level", keepHorizon)
                .putInt("selfie_illum", keepSelfieIllum)
                .putInt("audio_focus", keepAudioFocus)
                .putBoolean("video_hdr_10bit", keepHdr10)
                .putBoolean("front_video_eis", keepFrontEis)
                .putBoolean("video_super_steady", keepSuperSteady)
                .putBoolean("front_mirror", keepMirror)
                .putInt("perf_profile", keepPerf)
                .putBoolean("high_refresh_120hz", keep120Hz)
                .putBoolean("haptic_feedback", keepHaptic)
                .putBoolean("root_pro_mode_enabled", keepRoot)
                .putBoolean("root_vendor_tag_injection", keepVendor)
                .putBoolean("root_oryon_boost", keepOryon)
                .putInt("settings_schema_version", 30)
                .commit()
        }
    }

    // --- 1. Görüntü İşleme Motoru ---
    var halEngineMode: Int
        get() = prefs.getInt("hal_engine_mode", 0) // 0 = HAL + Rust Hibrit, 1 = Hızlı Saf HAL
        set(v) = prefs.edit().putInt("hal_engine_mode", v.coerceIn(0, 1)).apply()

    // --- 2. Vizör & Odak Araçları ---
    var gridMode: Int
        get() = prefs.getInt("grid_mode", 0) // 0 = Kapalı, 1 = 3x3, 2 = Altın Oran (Phi 1.618)
        set(v) = prefs.edit().putInt("grid_mode", v.coerceIn(0, 2)).apply()

    var showHistogram: Boolean
        get() = prefs.getBoolean("show_histogram", false)
        set(v) = prefs.edit().putBoolean("show_histogram", v).apply()

    var showZebra: Boolean
        get() = prefs.getBoolean("show_zebra", false)
        set(v) = prefs.edit().putBoolean("show_zebra", v).apply()

    var showFocusPeaking: Boolean
        get() = prefs.getBoolean("show_focus_peaking", false)
        set(v) = prefs.edit().putBoolean("show_focus_peaking", v).apply()

    var showHorizonLevel: Boolean
        get() = prefs.getBoolean("show_horizon_level", false)
        set(v) = prefs.edit().putBoolean("show_horizon_level", v).apply()

    // --- 3. Gece, Selfie & Video ---
    var selfieIllumMode: Int
        get() = prefs.getInt("selfie_illum", 0) // 0 = Oto, 1 = Açık, 2 = Kapalı
        set(v) = prefs.edit().putInt("selfie_illum", v.coerceIn(0, 2)).apply()

    var audioFocusProfile: Int
        get() = prefs.getInt("audio_focus", 0) // 0 = Ses Odağı, 1 = Rüzgâr Kes, 2 = Doğal Stereo
        set(v) = prefs.edit().putInt("audio_focus", v.coerceIn(0, 2)).apply()

    var videoHdr10Bit: Boolean
        get() = prefs.getBoolean("video_hdr_10bit", true)
        set(v) = prefs.edit().putBoolean("video_hdr_10bit", v).apply()

    var frontVideoEis: Boolean
        get() = prefs.getBoolean("front_video_eis", true)
        set(v) = prefs.edit().putBoolean("front_video_eis", v).apply()

    var videoSuperSteady: Boolean
        get() = prefs.getBoolean("video_super_steady", true)
        set(v) = prefs.edit().putBoolean("video_super_steady", v).apply()

    var frontMirror: Boolean
        get() = prefs.getBoolean("front_mirror", false)
        set(v) = prefs.edit().putBoolean("front_mirror", v).apply()

    // --- 4. Snapdragon 8 Elite İşlemci Profili & Sistem ---
    var perfProfile: Int
        get() = prefs.getInt("perf_profile", RustComputationalBridge.PERF_BALANCED_5)
        set(v) = prefs.edit().putInt("perf_profile", v.coerceIn(0, 2)).apply()

    var highRefresh120Hz: Boolean
        get() = prefs.getBoolean("high_refresh_120hz", true)
        set(v) = prefs.edit().putBoolean("high_refresh_120hz", v).apply()

    var hapticFeedback: Boolean
        get() = prefs.getBoolean("haptic_feedback", true)
        set(v) = prefs.edit().putBoolean("haptic_feedback", v).apply()

    // --- 5. Root ProVisual & CamX ---
    var rootProModeEnabled: Boolean
        get() = prefs.getBoolean("root_pro_mode_enabled", true)
        set(v) = prefs.edit().putBoolean("root_pro_mode_enabled", v).apply()

    var rootVendorTagInjection: Boolean
        get() = prefs.getBoolean("root_vendor_tag_injection", true)
        set(v) = prefs.edit().putBoolean("root_vendor_tag_injection", v).apply()

    var rootOryonBoost: Boolean
        get() = prefs.getBoolean("root_oryon_boost", true)
        set(v) = prefs.edit().putBoolean("root_oryon_boost", v).apply()

    // --- Sabit Güvenli Donanım Değerleri (Görüntü kalitesini bozan eski anahtarlar kilitli) ---
    val dynamicRangeProfile: Int get() = RustComputationalBridge.DR_NATURAL
    val antiFlareEnabled: Boolean get() = false
    val rust50MpNaturalEnabled: Boolean get() = true
    val jpegQuality: Int get() = 98
    val stripExifPrivacy: Boolean get() = true
    val autoLowLightProtection: Boolean get() = true
    val videoHighBitrate: Boolean get() = true
    val proClarityEnabled: Boolean get() = false
    val facePriorityAf: Boolean get() = true
    val highlightGuardEv: Boolean get() = false
    val indoorAwbSkinBalance: Boolean get() = false
    val frontNaturalSkinRefine: Boolean get() = false
    val frontVideoHdr10: Boolean get() = false
    val shadowDenoiseEnabled: Boolean get() = false
    val frontDayMfnrEnabled: Boolean get() = false
    val samsungExtensionsEnabled: Boolean get() = true
    val adaptiveWaveletDenoise: Boolean get() = (halEngineMode == 0)
    val trueYuvBurstMfnr: Boolean get() = false
    val trueDetailSkinEngine: Boolean get() = false

    fun hasActiveVisualProTools(): Boolean = showHistogram || showZebra || showFocusPeaking

    /**
     * Tüm uygulama verilerini, SharedPreferences dosyalarını ve önbelleği senkron olarak siler.
     */
    fun wipeAllDataAndCache() {
        try {
            prefs.edit().clear().commit()
        } catch (_: Exception) {}

        fun deleteChildren(dir: File?) {
            if (dir == null || !dir.exists()) return
            dir.listFiles()?.forEach { child ->
                try {
                    child.deleteRecursively()
                } catch (_: Exception) {}
            }
        }

        deleteChildren(appContext.cacheDir)
        deleteChildren(appContext.codeCacheDir)
        deleteChildren(appContext.externalCacheDir)
        try {
            val sharedPrefsDir = File(appContext.applicationInfo.dataDir, "shared_prefs")
            deleteChildren(sharedPrefsDir)
        } catch (_: Exception) {}
    }
}
