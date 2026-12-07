package app.grapheneos.camera.isp

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

object M3eSettingsSheet {

    fun show(
        activity: Activity,
        settings: CameraSettingsStore,
        onSettingsChanged: (requiresRebind: Boolean) -> Unit,
        onResetAll: (() -> Unit)? = null
    ) {
        fun confirmAndReset(parentDialog: Dialog) {
            android.app.AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Varsayılana Sıfırla")
                .setMessage("Tüm kamera ayarları, odak/EV ve mod tercihleri fabrika varsayılanına döndürülsün mü?")
                .setNegativeButton("İptal", null)
                .setPositiveButton("Sıfırla") { _, _ ->
                    settings.resetToDefaults()
                    if (RustComputationalBridge.isNativeReady) {
                        RustComputationalBridge.setPerformanceProfile(settings.perfProfile)
                    }
                    if (onResetAll != null) {
                        onResetAll()
                    } else {
                        onSettingsChanged(true)
                    }
                    Toast.makeText(activity, "Tüm kamera ayarları varsayılana sıfırlandı.", Toast.LENGTH_SHORT).show()
                    parentDialog.dismiss()
                }
                .show()
        }
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = M3eTheme.roundedRect(activity, Color.parseColor("#F514161B"), 26, M3eTheme.STROKE_SUBTLE, 1)
            setPadding(
                M3eTheme.dp(activity, 18),
                M3eTheme.dp(activity, 14),
                M3eTheme.dp(activity, 18),
                M3eTheme.dp(activity, 18)
            )
        }

        // Üst tutamak
        val handle = View(activity).apply {
            background = M3eTheme.roundedRect(activity, Color.parseColor("#55FFFFFF"), 3)
        }
        root.addView(
            handle,
            LinearLayout.LayoutParams(M3eTheme.dp(activity, 38), M3eTheme.dp(activity, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = M3eTheme.dp(activity, 12)
            }
        )

        // Başlık satırı
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleCol.addView(TextView(activity).apply {
            text = "Pro Kamera Ayarları"
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(M3eTheme.TEXT_PRIMARY)
        })
        titleCol.addView(TextView(activity).apply {
            text = "Snapdragon 8 Elite (SM8750-AC) • ProVisual HAL + Rust ISP"
            textSize = 11f
            setTextColor(M3eTheme.RAW_ACCENT)
        })
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val headerResetBtn = TextView(activity).apply {
            text = "Sıfırla"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(M3eTheme.VIDEO_RED)
            gravity = Gravity.CENTER
            background = M3eTheme.roundedRect(activity, Color.parseColor("#24FF453A"), 16, Color.parseColor("#55FF453A"), 1)
            setPadding(M3eTheme.dp(activity, 12), M3eTheme.dp(activity, 6), M3eTheme.dp(activity, 12), M3eTheme.dp(activity, 6))
            setOnClickListener { confirmAndReset(dialog) }
        }
        headerRow.addView(
            headerResetBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = M3eTheme.dp(activity, 8)
            }
        )

        val closeBtn = TextView(activity).apply {
            text = "Kapat"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(M3eTheme.ON_PRIMARY_CONTAINER)
            gravity = Gravity.CENTER
            background = M3eTheme.roundedRect(activity, M3eTheme.PRIMARY_CONTAINER, 16)
            setPadding(M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 6), M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 6))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(closeBtn)
        root.addView(
            headerRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = M3eTheme.dp(activity, 12)
            }
        )

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun addSectionHeader(title: String) {
            val tv = TextView(activity).apply {
                text = title
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(M3eTheme.SWITCH_ACTIVE)
                setPadding(0, M3eTheme.dp(activity, 14), 0, M3eTheme.dp(activity, 6))
            }
            content.addView(tv)
        }

        fun addToggleRow(
            title: String,
            subtitle: String,
            initial: Boolean,
            requiresRebind: Boolean = false,
            onToggle: (Boolean) -> Unit
        ) {
            var state = initial
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = M3eTheme.roundedRect(activity, Color.parseColor("#1D2026"), 14)
                setPadding(M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 12), M3eTheme.dp(activity, 10))
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            textCol.addView(TextView(activity).apply {
                text = title
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(M3eTheme.TEXT_PRIMARY)
            })
            textCol.addView(TextView(activity).apply {
                text = subtitle
                textSize = 10.8f
                setTextColor(M3eTheme.TEXT_MUTED)
            })
            row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = M3eTheme.dp(activity, 10)
            })

            val pill = TextView(activity).apply {
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minWidth = M3eTheme.dp(activity, 56)
                setPadding(M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 5), M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 5))
            }

            fun render() {
                pill.text = if (state) "AÇIK" else "KAPALI"
                pill.setTextColor(if (state) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_SECONDARY)
                pill.background = M3eTheme.roundedRect(
                    activity,
                    if (state) M3eTheme.PRIMARY_CONTAINER else M3eTheme.SURFACE_DARK,
                    14
                )
            }
            render()

            row.addView(pill)
            row.setOnClickListener {
                state = !state
                render()
                onToggle(state)
                onSettingsChanged(requiresRebind)
            }
            content.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = M3eTheme.dp(activity, 7)
                }
            )
        }

        fun addSegmentRow(
            title: String,
            subtitle: String,
            options: List<String>,
            initialIdx: Int,
            requiresRebind: Boolean = false,
            onSelect: (Int) -> Unit
        ) {
            var current = initialIdx.coerceIn(0, options.size - 1)
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = M3eTheme.roundedRect(activity, Color.parseColor("#1D2026"), 14)
                setPadding(M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 10))
            }
            card.addView(TextView(activity).apply {
                text = title
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(M3eTheme.TEXT_PRIMARY)
            })
            card.addView(TextView(activity).apply {
                text = subtitle
                textSize = 10.8f
                setTextColor(M3eTheme.TEXT_MUTED)
            })

            val segRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, M3eTheme.dp(activity, 8), 0, 0)
            }
            val buttons = mutableListOf<TextView>()

            fun render() {
                buttons.forEachIndexed { idx, tv ->
                    val active = (idx == current)
                    tv.setTextColor(if (active) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_PRIMARY)
                    tv.background = M3eTheme.roundedRect(
                        activity,
                        if (active) M3eTheme.PRIMARY_CONTAINER else M3eTheme.SURFACE_DARK,
                        13
                    )
                }
            }

            options.forEachIndexed { idx, label ->
                val tv = TextView(activity).apply {
                    text = label
                    textSize = 11.2f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(M3eTheme.dp(activity, 8), M3eTheme.dp(activity, 7), M3eTheme.dp(activity, 8), M3eTheme.dp(activity, 7))
                    setOnClickListener {
                        if (current != idx) {
                            current = idx
                            render()
                            onSelect(idx)
                            onSettingsChanged(requiresRebind)
                        }
                    }
                }
                buttons.add(tv)
                segRow.addView(
                    tv,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = M3eTheme.dp(activity, 6)
                    }
                )
            }
            render()
            card.addView(segRow)
            content.addView(
                card,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = M3eTheme.dp(activity, 7)
                }
            )
        }

        // ==================== 1. GÖRÜNTÜ, RENK & HAL İŞ BİRLİĞİ ====================
        addSectionHeader("GÖRÜNTÜ, RENK & PROVISUAL HAL")

        addSegmentRow(
            title = "Görüntü İşleme Motoru",
            subtitle = "Samsung ProVisual HAL + Qualcomm Spectra + Rust ISP dengesi",
            options = listOf("HAL + Rust Hibrit", "Hızlı Saf HAL"),
            initialIdx = settings.halEngineMode
        ) { settings.halEngineMode = it }

        addSegmentRow(
            title = "Dinamik Aralık Profili",
            subtitle = "Gölge açma, parlama koruması ve doğal renk eğrisi",
            options = listOf("Doğal", "Geniş HDR", "Sinematik"),
            initialIdx = settings.dynamicRangeProfile
        ) { settings.dynamicRangeProfile = it }

        addToggleRow(
            title = "Samsung ProVisual Extensions (Donanım MFNR)",
            subtitle = "Ön ve arka kamerada Samsung'un gerçek çok-kareli düşük ışık ve HDR motorunu açar",
            initial = settings.samsungExtensionsEnabled,
            requiresRebind = true
        ) { settings.samsungExtensionsEnabled = it }

        addToggleRow(
            title = "Pro Mikro-Detay & Gerçek Cilt Tonu (Rust)",
            subtitle = "Sakal, göz, saç ve kumaş detaylarını bozmadan güçlendirir; sütlü pusu ve turuncu cilt kaymasını siler",
            initial = settings.trueDetailSkinEngine
        ) { settings.trueDetailSkinEngine = it }

        addToggleRow(
            title = "6–8 Kare Sıkıştırmasız YUV Burst MFNR (Ön + Arka)",
            subtitle = "Loş/ters ışık ve Gece'de 250ms'de 6–8 ham YUV karesini birleştirip sıfır detay kaybıyla greni siler",
            initial = settings.trueYuvBurstMfnr
        ) { settings.trueYuvBurstMfnr = it }

        addToggleRow(
            title = "Akıllı Multi-Scale Gürültü Yok Edici (Wavelet)",
            subtitle = "Temiz gündüz karesine hiç dokunmaz (0% kayıp); loş/ters ışık kaba grenini renk bozmadan siler",
            initial = settings.adaptiveWaveletDenoise
        ) { settings.adaptiveWaveletDenoise = it }

        addToggleRow(
            title = "Gölge & Alt Bölge Gürültü Temizliği (Rust)",
            subtitle = "Yüz ve ten rengine hiç dokunmadan koyu kıyafet ve gölgelerdeki kumlanmayı siler",
            initial = settings.shadowDenoiseEnabled
        ) { settings.shadowDenoiseEnabled = it }

        addToggleRow(
            title = "Pro-Clarity (Siyah Nokta & 3D Netlik)",
            subtitle = "Sıfır bulanıklıkla siyah derinliği, yumuşak parlama omuzu ve %98 kayıt",
            initial = settings.proClarityEnabled
        ) { settings.proClarityEnabled = it }

        addToggleRow(
            title = "Yüz / Göz Öncelikli Odak (Face AF)",
            subtitle = "Donanım yüz algılama ile odağı el/telefon yerine yüz ve gözlere kilitler",
            initial = settings.facePriorityAf,
            requiresRebind = true
        ) { settings.facePriorityAf = it }

        addToggleRow(
            title = "Parlama Korumalı Pozlama (-0.2 EV)",
            subtitle = "Tepe ışığı altında alın ve açık renk duvarların patlamasını önler",
            initial = settings.highlightGuardEv,
            requiresRebind = true
        ) { settings.highlightGuardEv = it }

        addToggleRow(
            title = "İç Mekan AWB & Cilt Kızarıklık Dengesi",
            subtitle = "Sıcak ampul sarılığını yumuşatır, kulak/boyun kızarıklığını dengeler",
            initial = settings.indoorAwbSkinBalance
        ) { settings.indoorAwbSkinBalance = it }

        addToggleRow(
            title = "Anti-Flare (Parlama Bastırma)",
            subtitle = "Sokak lambası ve güçlü ışıkların lens yansıma pusunu temizler",
            initial = settings.antiFlareEnabled
        ) { settings.antiFlareEnabled = it }

        addToggleRow(
            title = "50MP Rust Doğal Doku",
            subtitle = "50MP çekimlerde yapay keskinleştirmeyi yumuşatıp doğal doku korur",
            initial = settings.rust50MpNaturalEnabled
        ) { settings.rust50MpNaturalEnabled = it }

        val qOptions = listOf(92, 96, 98)
        val qIdx = qOptions.indexOf(settings.jpegQuality).coerceAtLeast(1)
        addSegmentRow(
            title = "JPEG Kayıt Kalitesi",
            subtitle = "Yüksek kalite daha fazla detay, düşük kalite daha küçük dosya",
            options = listOf("%92", "%96", "%98"),
            initialIdx = qIdx,
            requiresRebind = true
        ) { settings.jpegQuality = qOptions[it] }

        addToggleRow(
            title = "Gizlilik: EXIF Temizleme",
            subtitle = "Konum, cihaz kimliği ve lens seri bilgilerini RAW/JPEG'den temizler",
            initial = settings.stripExifPrivacy
        ) { settings.stripExifPrivacy = it }

        // ==================== 2. VİZÖR & ODAK ARAÇLARI ====================
        addSectionHeader("VİZÖR & ODAK ARAÇLARI (ZERO-COST RUST)")

        addSegmentRow(
            title = "Kılavuz Izgara",
            subtitle = "Kompozisyon ve insan yüzü için Üçler Kuralı veya Altın Oran (φ 1.618)",
            options = listOf("Kapalı", "3×3 Izgara", "Altın Oran φ"),
            initialIdx = settings.gridMode
        ) { settings.gridMode = it }

        addToggleRow(
            title = "Canlı RGB Histogram",
            subtitle = "Pozlama ve renk dengesini vizörde gerçek zamanlı gösterir",
            initial = settings.showHistogram
        ) { settings.showHistogram = it }

        addToggleRow(
            title = "Zebra (Patlama Uyarısı)",
            subtitle = "Aşırı parlayan beyaz alanları kırmızı çizgilerle işaretler",
            initial = settings.showZebra
        ) { settings.showZebra = it }

        addToggleRow(
            title = "Focus Peaking (Odak Zirvesi)",
            subtitle = "Netleşen kenar ve yüz hatlarını canlı turkuaz vurgularla gösterir",
            initial = settings.showFocusPeaking
        ) { settings.showFocusPeaking = it }

        addToggleRow(
            title = "Su Terazisi (Ufuk Çizgisi)",
            subtitle = "360° tam düz ufuk hizalaması (hizalanınca yeşil yanar)",
            initial = settings.showHorizonLevel
        ) { settings.showHorizonLevel = it }

        // ==================== 3. GECE, SELFIE & VİDEO ====================
        addSectionHeader("GECE, SELFIE & VİDEO")

        addToggleRow(
            title = "Otomatik Düşük Işık Koruması",
            subtitle = "Karanlık ortamı algılayıp fotoğraf ve videoda gürültüyü azaltır",
            initial = settings.autoLowLightProtection
        ) { settings.autoLowLightProtection = it }

        addSegmentRow(
            title = "Selfie Işığı (5600K Lens-Kalkanlı)",
            subtitle = "Kamera deliği çevresini siyah kalkanla koruyarak lens pusunu keser; Oto yalnız gerçek karanlıkta açılır",
            options = listOf("Oto", "Açık", "Kapalı"),
            initialIdx = settings.selfieIllumMode
        ) { settings.selfieIllumMode = it }

        addSegmentRow(
            title = "Video Ses Odağı (DSP)",
            subtitle = "Konuşurken insan sesine odaklanır, rüzgâr ve ortam gürültüsünü keser",
            options = listOf("Ses Odağı", "Rüzgâr Kes", "Stereo"),
            initialIdx = settings.audioFocusProfile
        ) { settings.audioFocusProfile = it }

        addToggleRow(
            title = "Ön Kamera 2-Kare Hızlı MFNR & Gerçek Ton (Rust)",
            subtitle = "2 ardışık kareyi birleştirip yüz ve koyu kıyafet kumlanmasını doku bozmadan siler, gerçek ten tonu verir",
            initial = settings.frontDayMfnrEnabled
        ) { settings.frontDayMfnrEnabled = it }

        addToggleRow(
            title = "Ön Kamera Mikro-Halka Yumuşatma (Rust)",
            subtitle = "Kapalıyken vizörle 1:1 aynı ProVisual renk ve sıfır çift-JPEG; açıksa yalnız sert 1px halkaları yumuşatır",
            initial = settings.frontNaturalSkinRefine
        ) { settings.frontNaturalSkinRefine = it }

        addToggleRow(
            title = "Arka Kamera 10-bit HDR Video (HLG)",
            subtitle = "Arka kamerada Samsung ProVisual 10-bit HDR (ön kamera zengin doğal SDR kalır)",
            initial = settings.videoHdr10Bit,
            requiresRebind = true
        ) { settings.videoHdr10Bit = it }

        addToggleRow(
            title = "Ön Kamera 10-bit HLG Video",
            subtitle = "Kapalıyken ön video soluk/yeşilimsi HLG yerine canlı doğal ten ve yüksek kontrast verir",
            initial = settings.frontVideoHdr10,
            requiresRebind = true
        ) { settings.frontVideoHdr10 = it }

        addToggleRow(
            title = "Ön Kamera Video Sabitleme + 3DNR (MCTF)",
            subtitle = "Açıkken Samsung/Qualcomm zamansal 3D gürültü azaltma aktif olur; koyu kıyafet kumlanmasını siler",
            initial = settings.frontVideoEis,
            requiresRebind = true
        ) { settings.frontVideoEis = it }

        addToggleRow(
            title = "Yüksek Video Bit Hızı (60 Mbps)",
            subtitle = "4K60 için 60Mbps, 4K30 için 44Mbps; karanlık duvar ve siyah geçişlerde sıfır bloklanma",
            initial = settings.videoHighBitrate,
            requiresRebind = true
        ) { settings.videoHighBitrate = it }

        addToggleRow(
            title = "Süper Sabit Video (OIS + EIS)",
            subtitle = "360° elde çekimlerde önizleme ve kayıt sabitlemesi",
            initial = settings.videoSuperSteady,
            requiresRebind = true
        ) { settings.videoSuperSteady = it }

        addToggleRow(
            title = "Ön Kamera Aynalama",
            subtitle = "Kapalıyken tişört/tabela yazıları ters çıkmaz (Foto + Video)",
            initial = settings.frontMirror,
            requiresRebind = true
        ) { settings.frontMirror = it }

        // ==================== 4. SNAPDRAGON 8 ELITE & SİSTEM ====================
        addSectionHeader("SNAPDRAGON 8 ELITE (SM8750-AC) & SİSTEM")

        addSegmentRow(
            title = "Oryon V2 İşlemci & Pil Profili",
            subtitle = "2 çekirdek daima 120Hz arayüze ayrılır; işleme hızını ve ısınmayı dengeler",
            options = listOf("Pil (3 Çek.)", "Dengeli (5)", "Oryon Max (6)"),
            initialIdx = settings.perfProfile
        ) {
            settings.perfProfile = it
            if (RustComputationalBridge.isNativeReady) {
                RustComputationalBridge.setPerformanceProfile(it)
            }
        }

        addToggleRow(
            title = "120Hz Akıcı Arayüz Kilidi",
            subtitle = "Kamera penceresinde S25 Ultra 120Hz tazeleme hızını korur",
            initial = settings.highRefresh120Hz
        ) { settings.highRefresh120Hz = it }

        addToggleRow(
            title = "Dokunsal Geri Bildirim (Haptic)",
            subtitle = "Deklanşör ve lens geçişlerinde hassas titreşim tepkisi",
            initial = settings.hapticFeedback
        ) { settings.hapticFeedback = it }


        // ==================== 5. ROOT PROVISUAL & QUALCOMM CAMX (ÇİFT MODLU) ====================
        addSectionHeader("ROOT PROVISUAL & CAMX (MAGISK / KERNELSU)")

        val rootStatusCard = TextView(activity).apply {
            val activeNow = RootPrivilegedCameraBridge.isActive(settings)
            text = if (activeNow) {
                "● ${RootPrivilegedCameraBridge.rootBackendLabel} — Root ProVisual & Aux Beyaz Listesi Aktif"
            } else {
                "○ ${RootPrivilegedCameraBridge.rootBackendLabel} — Rootsuz Uyumlu Modda Çalışıyor"
            }
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (activeNow) M3eTheme.STABILITY_GOOD else M3eTheme.TEXT_SECONDARY)
            background = M3eTheme.roundedRect(
                activity,
                if (activeNow) Color.parseColor("#1A34C759") else Color.parseColor("#1D2026"),
                14,
                if (activeNow) Color.parseColor("#4434C759") else M3eTheme.STROKE_SUBTLE,
                1
            )
            setPadding(M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 10))
        }
        content.addView(
            rootStatusCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = M3eTheme.dp(activity, 7)
            }
        )

        addToggleRow(
            title = "Root ProVisual & Aux Lens Kilidi Açıcı",
            subtitle = "Root varsa yardımcı lens beyaz listesi & sistem optimizasyonlarını açar; rootsuzda sessizce pas geçer",
            initial = settings.rootProModeEnabled,
            requiresRebind = true
        ) { enabled ->
            settings.rootProModeEnabled = enabled
            RootPrivilegedCameraBridge.recheckAsync(activity, settings) {}
        }

        addToggleRow(
            title = "SessionParameters MCTF 3DNR & Vendor Tag",
            subtitle = "SessionConfiguration içine enableMCTFwithReferenceFrame=1 ve Samsung Live HDR anahtarlarını enjekte eder",
            initial = settings.rootVendorTagInjection,
            requiresRebind = true
        ) { settings.rootVendorTagInjection = it }

        addToggleRow(
            title = "Oryon V2 İşlemci Önceliği (Burst & 4K60)",
            subtitle = "Root ile Burst MFNR ve 4K60 kaydında işlem önceliğini artırır; kare düşüşünü ve gecikmeyi azaltır",
            initial = settings.rootOryonBoost
        ) { settings.rootOryonBoost = it }

        val diagBtn = TextView(activity).apply {
            text = "Root HAL, Gizli Lens & Vendor Tag Raporunu Gör"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(M3eTheme.ON_PRIMARY_CONTAINER)
            gravity = Gravity.CENTER
            background = M3eTheme.roundedRect(activity, M3eTheme.PRIMARY_CONTAINER, 14)
            setPadding(0, M3eTheme.dp(activity, 10), 0, M3eTheme.dp(activity, 10))
            setOnClickListener {
                val report = RootPrivilegedCameraBridge.buildDiagnosticReport(activity, settings)
                android.app.AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("S25 Ultra HAL & Root Teşhisi")
                    .setMessage(report)
                    .setPositiveButton("Tamam", null)
                    .show()
            }
        }
        content.addView(
            diagBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = M3eTheme.dp(activity, 4)
                bottomMargin = M3eTheme.dp(activity, 6)
            }
        )

        // Sıfırlama düğmesi
        val resetBtn = TextView(activity).apply {
            text = "Tüm Ayarları Varsayılana Sıfırla"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(M3eTheme.VIDEO_RED)
            gravity = Gravity.CENTER
            background = M3eTheme.roundedRect(activity, Color.parseColor("#22FF453A"), 14, Color.parseColor("#44FF453A"), 1)
            setPadding(0, M3eTheme.dp(activity, 11), 0, M3eTheme.dp(activity, 11))
            setOnClickListener { confirmAndReset(dialog) }
        }
        content.addView(
            resetBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = M3eTheme.dp(activity, 12)
                bottomMargin = M3eTheme.dp(activity, 6)
            }
        )

        scroll.addView(content)
        val maxH = (activity.resources.displayMetrics.heightPixels * 0.72f).toInt()
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxH))

        val container = FrameLayout(activity).apply {
            setPadding(M3eTheme.dp(activity, 8), 0, M3eTheme.dp(activity, 8), M3eTheme.dp(activity, 8))
            addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }

        dialog.setContentView(container)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }
}
