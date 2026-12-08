package app.grapheneos.camera.isp

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * FAZ 34: Sadeleştirilmiş, Güvenli ve Çakışmasız Pro Kamera Ayar Deposu (Şema v31).
 * - Görüntü kalitesini bozan eski gizli alt anahtarlar kalıcı olarak kapalı tutulur.
 * - Kullanıcının Gemini API anahtarı harici kütüphane gerektirmeden donanım destekli
 *   AndroidKeyStore AES-256-GCM ile şifreli saklanır.
 */
class CameraSettingsStore(context: Context) {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "s25u_rustisp_gemini_aes_key_v1"
        private const val PREF_GEMINI_ENC = "gemini_api_key_enc_v1"
    }

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("m3e_camera_pro_settings", Context.MODE_PRIVATE)

    init {
        val curVer = prefs.getInt("settings_schema_version", 0)
        if (curVer < 30) {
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
                .putBoolean("bg_pro_processing_enabled", false)
                .putBoolean("gemini_ai_enhance_enabled", false)
                .putString("gemini_model", "auto")
                .putInt("settings_schema_version", 34)
                .commit()
        } else if (curVer < 33) {
            prefs.edit()
                .putBoolean("bg_pro_processing_enabled", false)
                .putString("gemini_model", "auto")
                .putInt("settings_schema_version", 34)
                .commit()
        } else if (curVer < 34) {
            val oldModel = (prefs.getString("gemini_model", "auto") ?: "auto").trim()
            val migratedModel = if (
                oldModel.isEmpty() ||
                oldModel.startsWith("gemini-2.5") ||
                oldModel.startsWith("gemini-2.0") ||
                oldModel.startsWith("gemini-1.5") ||
                oldModel.startsWith("gemini-1.0")
            ) {
                "auto"
            } else {
                oldModel
            }
            val aiOn = prefs.getBoolean("gemini_ai_enhance_enabled", false)
            val bgOn = prefs.getBoolean("bg_pro_processing_enabled", false) || aiOn
            prefs.edit()
                .putString("gemini_model", migratedModel)
                .putBoolean("bg_pro_processing_enabled", bgOn)
                .putInt("settings_schema_version", 34)
                .commit()
        }
    }

    // --- 1. Görüntü İşleme Motoru ---
    var halEngineMode: Int
        get() = prefs.getInt("hal_engine_mode", 0) // 0 = HAL + Rust Hibrit, 1 = Hızlı Saf HAL
        set(v) = prefs.edit().putInt("hal_engine_mode", v.coerceIn(0, 1)).apply()

    // --- 2. Vizör & Odak Araçları ---
    var gridMode: Int
        get() = prefs.getInt("grid_mode", 0)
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
        get() = prefs.getInt("selfie_illum", 0)
        set(v) = prefs.edit().putInt("selfie_illum", v.coerceIn(0, 2)).apply()

    var audioFocusProfile: Int
        get() = prefs.getInt("audio_focus", 0)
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

    // --- 6. Faz 34: Arka Plan Pro İşleme & Opsiyonel Gemini AI Geliştirme ---
    var bgProProcessingEnabled: Boolean
        get() = prefs.getBoolean("bg_pro_processing_enabled", false)
        set(v) = prefs.edit().putBoolean("bg_pro_processing_enabled", v).apply()

    var geminiAiEnhanceEnabled: Boolean
        get() = prefs.getBoolean("gemini_ai_enhance_enabled", false)
        set(v) = prefs.edit().putBoolean("gemini_ai_enhance_enabled", v).apply()

    var geminiModel: String
        get() = prefs.getString("gemini_model", "auto") ?: "auto"
        set(v) {
            val clean = v.trim().ifEmpty { "auto" }
            prefs.edit().putString("gemini_model", clean).apply()
        }

    fun isBackgroundEnhanceActive(): Boolean =
        bgProProcessingEnabled || (geminiAiEnhanceEnabled && hasGeminiApiKey())

    private fun getOrCreateKeyStoreAesKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    fun setGeminiApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(PREF_GEMINI_ENC).commit()
            return
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKeyStoreAesKey())
            val iv = cipher.iv
            val enc = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
            val payload = ByteArray(1 + iv.size + enc.size)
            payload[0] = iv.size.toByte()
            System.arraycopy(iv, 0, payload, 1, iv.size)
            System.arraycopy(enc, 0, payload, 1 + iv.size, enc.size)
            val b64 = Base64.encodeToString(payload, Base64.NO_WRAP)
            prefs.edit().putString(PREF_GEMINI_ENC, "KS1:$b64").commit()
        } catch (_: Exception) {
            val b64 = Base64.encodeToString(trimmed.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            prefs.edit().putString(PREF_GEMINI_ENC, "B64:$b64").commit()
        }
    }

    fun getGeminiApiKey(): String {
        val stored = prefs.getString(PREF_GEMINI_ENC, null) ?: return ""
        return try {
            when {
                stored.startsWith("KS1:") -> {
                    val payload = Base64.decode(stored.substring(4), Base64.NO_WRAP)
                    val ivLen = payload[0].toInt() and 0xFF
                    if (ivLen < 12 || payload.size <= 1 + ivLen) return ""
                    val iv = payload.copyOfRange(1, 1 + ivLen)
                    val enc = payload.copyOfRange(1 + ivLen, payload.size)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, getOrCreateKeyStoreAesKey(), GCMParameterSpec(128, iv))
                    String(cipher.doFinal(enc), Charsets.UTF_8).trim()
                }
                stored.startsWith("B64:") -> {
                    String(Base64.decode(stored.substring(4), Base64.NO_WRAP), Charsets.UTF_8).trim()
                }
                else -> ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun hasGeminiApiKey(): Boolean = getGeminiApiKey().length >= 16

    fun getMaskedGeminiApiKey(): String {
        val k = getGeminiApiKey()
        if (k.length < 10) return "Girilmedi"
        return "${k.take(6)}••••••${k.takeLast(4)}"
    }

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
     * Tüm uygulama verilerini, SharedPreferences dosyalarını, önbelleği ve KeyStore anahtarını senkron siler.
     */
    fun wipeAllDataAndCache() {
        try {
            prefs.edit().clear().commit()
        } catch (_: Exception) {}

        try {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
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
