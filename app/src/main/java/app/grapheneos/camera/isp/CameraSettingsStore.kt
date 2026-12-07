package app.grapheneos.camera.isp

import android.content.Context
import android.content.SharedPreferences

/**
 * Tüm profesyonel kamera, vizör, Samsung ProVisual HAL / Rust ISP ve
 * Snapdragon 8 Elite (SM8750-AC) performans tercihlerini kalıcı saklar.
 * Faz 16: Kusursuz doğal netlik varsayılanları + tek seferlik temiz profil geçişi.
 */
class CameraSettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("m3e_camera_pro_settings", Context.MODE_PRIVATE)

    init {
        val curVer = prefs.getInt("settings_schema_version", 0)
        if (curVer < 23) {
            prefs.edit()
                .clear()
                .putInt("settings_schema_version", 29)
                .apply()
        } else if (curVer < 29) {
            // Faz 25 yükseltmesi: kişisel tercihleri koruyarak Vizör-3DNR Burst + Wavelet'i aktif et
            prefs.edit()
                .putBoolean("true_yuv_burst_mfnr", true)
                .putBoolean("adaptive_wavelet_denoise", true)
                .putBoolean("shadow_denoise_enabled", false)
                .putBoolean("front_day_mfnr_enabled", false)
                .putBoolean("pro_clarity", false)
                .putInt("settings_schema_version", 29)
                .apply()
        }
    }

    // --- 1. Görüntü, Renk & HAL / Rust İş Birliği ---
    var halEngineMode: Int
        get() = prefs.getInt("hal_engine_mode", 0) // 0 = ProVisual HAL + Rust Hibrit, 1 = Saf Hızlı HAL
        set(v) = prefs.edit().putInt("hal_engine_mode", v.coerceIn(0, 1)).apply()

    var dynamicRangeProfile: Int
        get() = prefs.getInt("dr_profile", RustComputationalBridge.DR_NATURAL) // 0=Doğal (Varsayılan), 1=Geniş HDR, 2=Sinematik
        set(v) = prefs.edit().putInt("dr_profile", v.coerceIn(0, 2)).apply()

    var antiFlareEnabled: Boolean
        get() = prefs.getBoolean("anti_flare", false) // Varsayılan KAPALI (gündüz pencere önü saç pusunu önler)
        set(v) = prefs.edit().putBoolean("anti_flare", v).apply()

    var rust50MpNaturalEnabled: Boolean
        get() = prefs.getBoolean("rust_50mp_natural", true)
        set(v) = prefs.edit().putBoolean("rust_50mp_natural", v).apply()

    var jpegQuality: Int
        get() = prefs.getInt("jpeg_quality", 98) // 92, 96, 98 (Varsayılan: %98 en yüksek detay)
        set(v) = prefs.edit().putInt("jpeg_quality", v.coerceIn(85, 100)).apply()

    var stripExifPrivacy: Boolean
        get() = prefs.getBoolean("strip_exif", true)
        set(v) = prefs.edit().putBoolean("strip_exif", v).apply()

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
    var autoLowLightProtection: Boolean
        get() = prefs.getBoolean("auto_low_light", true)
        set(v) = prefs.edit().putBoolean("auto_low_light", v).apply()

    var selfieIllumMode: Int
        get() = prefs.getInt("selfie_illum", 0) // 0 = Oto, 1 = Açık, 2 = Kapalı
        set(v) = prefs.edit().putInt("selfie_illum", v.coerceIn(0, 2)).apply()

    var audioFocusProfile: Int
        get() = prefs.getInt("audio_focus", 0) // 0 = Ses Odağı, 1 = Rüzgâr Kes, 2 = Doğal Stereo
        set(v) = prefs.edit().putInt("audio_focus", v.coerceIn(0, 2)).apply()

    var videoHighBitrate: Boolean
        get() = prefs.getBoolean("video_high_bitrate", true)
        set(v) = prefs.edit().putBoolean("video_high_bitrate", v).apply()

    var videoSuperSteady: Boolean
        get() = prefs.getBoolean("video_super_steady", true)
        set(v) = prefs.edit().putBoolean("video_super_steady", v).apply()

    var frontMirror: Boolean
        get() = prefs.getBoolean("front_mirror", false)
        set(v) = prefs.edit().putBoolean("front_mirror", v).apply()

    // --- 4. Snapdragon 8 Elite (SM8750-AC) Donanım & Sistem ---
    var perfProfile: Int
        get() = prefs.getInt("perf_profile", RustComputationalBridge.PERF_BALANCED_5)
        set(v) = prefs.edit().putInt("perf_profile", v.coerceIn(0, 2)).apply()

    var highRefresh120Hz: Boolean
        get() = prefs.getBoolean("high_refresh_120hz", true)
        set(v) = prefs.edit().putBoolean("high_refresh_120hz", v).apply()

    var hapticFeedback: Boolean
        get() = prefs.getBoolean("haptic_feedback", true)
        set(v) = prefs.edit().putBoolean("haptic_feedback", v).apply()

    // --- 5. Pro-Clarity & Yüz Odak İnce Ayarları (Kusursuz Doğal Varsayılanlar) ---
    var proClarityEnabled: Boolean
        get() = prefs.getBoolean("pro_clarity", false) // Varsayılan KAPALI: 1x'te saf 2-akış ProVisual HAL sıfır çift-JPEG!
        set(v) = prefs.edit().putBoolean("pro_clarity", v).apply()

    var facePriorityAf: Boolean
        get() = prefs.getBoolean("face_priority_af", true) // Varsayılan AÇIK: ön ve arka kamerada göz/yüz netliği
        set(v) = prefs.edit().putBoolean("face_priority_af", v).apply()

    var highlightGuardEv: Boolean
        get() = prefs.getBoolean("highlight_guard_ev", false) // Varsayılan KAPALI: yüzü karartıp detay kaybı yapmaz
        set(v) = prefs.edit().putBoolean("highlight_guard_ev", v).apply()

    var indoorAwbSkinBalance: Boolean
        get() = prefs.getBoolean("indoor_awb_skin", false) // Varsayılan KAPALI: gün ışığı renk doğruluğunu korur
        set(v) = prefs.edit().putBoolean("indoor_awb_skin", v).apply()

    // --- 6. Faz 15 ProVisual 10-bit Video & Ön Kamera Netlik Ayarları ---
    var videoHdr10Bit: Boolean
        get() = prefs.getBoolean("video_hdr_10bit", true)
        set(v) = prefs.edit().putBoolean("video_hdr_10bit", v).apply()

    var frontVideoEis: Boolean
        get() = prefs.getBoolean("front_video_eis", true)
        set(v) = prefs.edit().putBoolean("front_video_eis", v).apply()


    // --- 7. Faz 17 Ön Kamera Doğal Cilt Dokusu & Zengin SDR Video ---
    var frontNaturalSkinRefine: Boolean
        get() = prefs.getBoolean("front_natural_skin", false) // Varsayılan KAPALI: vizörle 1:1 birebir ProVisual renk & sıfır çift-JPEG!
        set(v) = prefs.edit().putBoolean("front_natural_skin", v).apply()

    var frontVideoHdr10: Boolean
        get() = prefs.getBoolean("front_video_hdr10", false) // Varsayılan KAPALI: ön kamerada soluk yeşilimsi HLG yerine zengin doğal SDR!
        set(v) = prefs.edit().putBoolean("front_video_hdr10", v).apply()


    // --- 8. Faz 19 Gölge & Alt Bölge Akıllı Gürültü Temizliği (Sıfır Renk Kayması) ---
    var shadowDenoiseEnabled: Boolean
        get() = prefs.getBoolean("shadow_denoise_enabled", false)
        set(v) = prefs.edit().putBoolean("shadow_denoise_enabled", v).apply()

    // --- 9. Faz 20 Ön Kamera 2-Kare Hızlı MFNR & Gerçek Doğal Ten Tonu ---
    var frontDayMfnrEnabled: Boolean
        get() = prefs.getBoolean("front_day_mfnr_enabled", false)
        set(v) = prefs.edit().putBoolean("front_day_mfnr_enabled", v).apply()


    // --- 10. Faz 21 Samsung ProVisual Vendor Extensions (Donanım MFNR + Düşük Işık HDR) ---
    var samsungExtensionsEnabled: Boolean
        get() = prefs.getBoolean("samsung_extensions_enabled", true)
        set(v) = prefs.edit().putBoolean("samsung_extensions_enabled", v).apply()


    // --- 11. Faz 22 Kör Gürültü Ölçümlü Multi-Scale Wavelet Gürültü Yok Edici ---
    var adaptiveWaveletDenoise: Boolean
        get() = prefs.getBoolean("adaptive_wavelet_denoise", true)
        set(v) = prefs.edit().putBoolean("adaptive_wavelet_denoise", v).apply()


    // --- 12. Faz 23 Gerçek 6–8 Kare Sıkıştırmasız YUV Camera2 Burst MFNR ---
    var trueYuvBurstMfnr: Boolean
        get() = prefs.getBoolean("true_yuv_burst_mfnr", true)
        set(v) = prefs.edit().putBoolean("true_yuv_burst_mfnr", v).apply()


    // --- 13. Faz 26 Samsung Stok Üstü Gerçek Mikro-Detay & Doğal Ten Motoru ---
    var trueDetailSkinEngine: Boolean
        get() = prefs.getBoolean("true_detail_skin_engine", true)
        set(v) = prefs.edit().putBoolean("true_detail_skin_engine", v).apply()


    // --- 14. Faz 28 Çift Modlu Root ProVisual & Qualcomm CamX Ayarları ---
    var rootProModeEnabled: Boolean
        get() = prefs.getBoolean("root_pro_mode_enabled", true) // Root yoksa otomatik pas geçilir
        set(v) = prefs.edit().putBoolean("root_pro_mode_enabled", v).apply()

    var rootVendorTagInjection: Boolean
        get() = prefs.getBoolean("root_vendor_tag_injection", true)
        set(v) = prefs.edit().putBoolean("root_vendor_tag_injection", v).apply()

    var rootOryonBoost: Boolean
        get() = prefs.getBoolean("root_oryon_boost", true)
        set(v) = prefs.edit().putBoolean("root_oryon_boost", v).apply()

    fun hasActiveVisualProTools(): Boolean = showHistogram || showZebra || showFocusPeaking

    fun resetToDefaults() {
        prefs.edit()
            .clear()
            .putInt("settings_schema_version", 29)
            .apply()
    }
}
