package app.grapheneos.camera.isp

import android.app.Activity
import android.app.Dialog
import android.content.Intent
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
import android.text.InputType
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

object M3eSettingsSheet {

    fun show(
        activity: Activity,
        settings: CameraSettingsStore,
        onSettingsChanged: (requiresRebind: Boolean) -> Unit,
        onResetAll: (() -> Unit)? = null
    ) {
        fun confirmWipeAndRestart(parentDialog: Dialog) {
            android.app.AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Tüm Verileri ve Önbelleği Sil")
                .setMessage("Uygulamanın tüm verileri ile önbelleği silinip kamera sıfırdan yeniden başlatılsın mı?")
                .setNegativeButton("İptal", null)
                .setPositiveButton("Sil ve Yeniden Başlat") { _, _ ->
                    parentDialog.dismiss()
                    settings.wipeAllDataAndCache()
                    val launchIntent = activity.packageManager
                        .getLaunchIntentForPackage(activity.packageName)
                        ?.apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        }
                    if (launchIntent != null) {
                        activity.startActivity(launchIntent)
                    }
                    activity.finishAffinity()
                    Runtime.getRuntime().exit(0)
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

        // Başlık satırı (Sadece Başlık + Kapat; solundaki Sıfırla kaldırıldı)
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

        // ==================== 1. GÖRÜNTÜ İŞLEME MOTORU ====================
        addSectionHeader("GÖRÜNTÜ İŞLEME MOTORU")

        addSegmentRow(
            title = "Görüntü İşleme Motoru",
            subtitle = "Samsung ProVisual HAL + Qualcomm Spectra + Rust ISP dengesi",
            options = listOf("HAL + Rust Hibrit", "Hızlı Saf HAL"),
            initialIdx = settings.halEngineMode
        ) { settings.halEngineMode = it }

        // ==================== 2. VİZÖR & ODAK ARAÇLARI ====================
        addSectionHeader("VİZÖR & ODAK ARAÇLARI")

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

        addSegmentRow(
            title = "Selfie Işığı (5600K Lens-Kalkanlı)",
            subtitle = "Kamera deliği çevresini siyah kalkanla koruyarak lens pusunu keser",
            options = listOf("Oto", "Açık", "Kapalı"),
            initialIdx = settings.selfieIllumMode
        ) { settings.selfieIllumMode = it }

        addSegmentRow(
            title = "Video Ses Odağı",
            subtitle = "Konuşurken insan sesine odaklanır, rüzgâr ve ortam gürültüsünü keser",
            options = listOf("Ses Odağı", "Rüzgâr Kes", "Stereo"),
            initialIdx = settings.audioFocusProfile
        ) { settings.audioFocusProfile = it }

        addToggleRow(
            title = "Arka Kamera 10-bit HDR Video",
            subtitle = "Arka kamerada Samsung ProVisual 10-bit HLG HDR video kaydı",
            initial = settings.videoHdr10Bit,
            requiresRebind = true
        ) { settings.videoHdr10Bit = it }

        addToggleRow(
            title = "Ön Kamera Video Sabitleme",
            subtitle = "Ön kamera video çekimlerinde titreşim azaltma ve 3DNR",
            initial = settings.frontVideoEis,
            requiresRebind = true
        ) { settings.frontVideoEis = it }

        addToggleRow(
            title = "Süper Sabit Video",
            subtitle = "360° elde çekimlerde optik OIS + EIS sabitlemesi",
            initial = settings.videoSuperSteady,
            requiresRebind = true
        ) { settings.videoSuperSteady = it }

        addToggleRow(
            title = "Ön Kamera Aynalama",
            subtitle = "Kapalıyken tişört ve tabela yazıları ters çıkmaz (Foto + Video)",
            initial = settings.frontMirror,
            requiresRebind = true
        ) { settings.frontMirror = it }

        // ==================== 4. SNAPDRAGON İŞLEMCİ PROFİLİ & SİSTEM ====================
        addSectionHeader("SNAPDRAGON İŞLEMCİ PROFİLİ & SİSTEM")

        addSegmentRow(
            title = "Snapdragon İşlemci Profili",
            subtitle = "Oryon V2 çekirdek dağılımı ve ısınma/hız dengesi",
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
            title = "Dokunsal Geri Bildirim",
            subtitle = "Deklanşör ve lens geçişlerinde hassas titreşim tepkisi",
            initial = settings.hapticFeedback
        ) { settings.hapticFeedback = it }

        // ==================== 5. ROOT PROVISUAL & CAMX ====================
        addSectionHeader("ROOT PROVISUAL & CAMX")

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
            subtitle = "Root varsa yardımcı lens beyaz listesi ve sistem optimizasyonlarını açar",
            initial = settings.rootProModeEnabled,
            requiresRebind = true
        ) { enabled ->
            settings.rootProModeEnabled = enabled
            RootPrivilegedCameraBridge.recheckAsync(activity, settings) {}
        }

        addToggleRow(
            title = "SessionParameters MCTF 3DNR & Vendor Tag",
            subtitle = "SessionConfiguration içine enableMCTFwithReferenceFrame=1 anahtarını enjekte eder",
            initial = settings.rootVendorTagInjection,
            requiresRebind = true
        ) { settings.rootVendorTagInjection = it }

        addToggleRow(
            title = "Oryon V2 İşlemci Önceliği",
            subtitle = "Root ile Burst ve 4K60 kaydında işlem önceliğini artırır",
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
                bottomMargin = M3eTheme.dp(activity, 8)
            }
        )


        // ==================== 6. ARKA PLAN PRO İŞLEME & GEMINI AI ====================
        addSectionHeader("ARKA PLAN PRO İŞLEME & GEMINI AI")

        var syncBgToggleVisual: ((Boolean) -> Unit)? = null
        run {
            var state = settings.bgProProcessingEnabled
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = M3eTheme.roundedRect(activity, Color.parseColor("#1D2026"), 14)
                setPadding(M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 12), M3eTheme.dp(activity, 10))
            }
            val textCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(TextView(activity).apply {
                text = "Arka Planda Pro İşleme (Foto + Video)"
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(M3eTheme.TEXT_PRIMARY)
            })
            textCol.addView(TextView(activity).apply {
                text = "Sahne-uyarlamalı Rust PSF optik dekonvolüsyon, renk dengesi ve SDR GPU video netlik motoru"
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
            fun renderBg() {
                pill.text = if (state) "AÇIK" else "KAPALI"
                pill.setTextColor(if (state) M3eTheme.ON_PRIMARY_CONTAINER else M3eTheme.TEXT_SECONDARY)
                pill.background = M3eTheme.roundedRect(
                    activity,
                    if (state) M3eTheme.PRIMARY_CONTAINER else M3eTheme.SURFACE_DARK,
                    14
                )
            }
            renderBg()
            syncBgToggleVisual = { newVal ->
                state = newVal
                renderBg()
            }
            row.addView(pill)
            row.setOnClickListener {
                state = !state
                renderBg()
                settings.bgProProcessingEnabled = state
                if (!state && settings.geminiAiEnhanceEnabled) {
                    settings.geminiAiEnhanceEnabled = false
                }
                onSettingsChanged(false)
            }
            content.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = M3eTheme.dp(activity, 7)
                }
            )
        }

        fun formatModelLabel(m: String): String =
            if (m == "auto") "Oto En Yeni (Gemini 3/4)" else m

        val apiStatusSubtitle = TextView(activity).apply {
            text = if (settings.hasGeminiApiKey()) {
                "${formatModelLabel(settings.geminiModel)} • ${settings.getMaskedGeminiApiKey()}"
            } else {
                "Model: ${formatModelLabel(settings.geminiModel)} • Anahtar girilmedi (yerel Sahne-Uyarlamalı Rust + GPU aktif)"
            }
            textSize = 10.8f
            setTextColor(if (settings.hasGeminiApiKey()) M3eTheme.STABILITY_GOOD else M3eTheme.TEXT_MUTED)
        }

        fun openGeminiApiKeyDialog() {
            val pad = M3eTheme.dp(activity, 18)
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, M3eTheme.dp(activity, 10), pad, M3eTheme.dp(activity, 6))
            }
            val modelLabelTv = TextView(activity).apply {
                text = "Gemini Modeli (Oto En Yeni 404 Korumalı veya Özel):"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(M3eTheme.SWITCH_ACTIVE)
                setPadding(0, 0, 0, M3eTheme.dp(activity, 6))
            }
            box.addView(modelLabelTv)

            val modelInput = EditText(activity).apply {
                hint = "auto (veya gemini-3.8-flash)"
                setText(settings.geminiModel)
                inputType = InputType.TYPE_CLASS_TEXT
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#88FFFFFF"))
                setSingleLine(true)
            }

            val chipsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, M3eTheme.dp(activity, 6), 0, M3eTheme.dp(activity, 10))
            }
            GeminiAiDirectorClient.RECOMMENDED_MODELS.forEachIndexed { idx, (mId, mShort) ->
                val chip = TextView(activity).apply {
                    text = mShort.substringBefore(" (")
                    textSize = 10.0f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(M3eTheme.ON_PRIMARY_CONTAINER)
                    background = M3eTheme.roundedRect(activity, M3eTheme.PRIMARY_CONTAINER, 12)
                    setPadding(M3eTheme.dp(activity, 5), M3eTheme.dp(activity, 5), M3eTheme.dp(activity, 5), M3eTheme.dp(activity, 5))
                    setOnClickListener { modelInput.setText(mId) }
                }
                chipsRow.addView(
                    chip,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = M3eTheme.dp(activity, 4)
                    }
                )
            }
            box.addView(modelInput)
            box.addView(chipsRow)

            val keyLabelTv = TextView(activity).apply {
                text = "Gemini API Anahtarı:"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(M3eTheme.SWITCH_ACTIVE)
                setPadding(0, 0, 0, M3eTheme.dp(activity, 4))
            }
            val input = EditText(activity).apply {
                hint = "AIzaSy..."
                setText(settings.getGeminiApiKey())
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#88FFFFFF"))
                setSingleLine(true)
            }
            val hintTv = TextView(activity).apply {
                text = "'auto' seçiliyken 404 veya ücretsiz katmanda 'limit:0 (429)' veren önizleme/pro modelleri otomatik atlayıp kotası açık en yeni Flash modelini bulur."
                textSize = 11f
                setTextColor(M3eTheme.TEXT_MUTED)
                setPadding(0, M3eTheme.dp(activity, 8), 0, 0)
            }
            val livePickBtn = TextView(activity).apply {
                text = "Hesaptaki Tüm Açık Modelleri Listele & Seç"
                textSize = 11.2f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(M3eTheme.ON_PRIMARY_CONTAINER)
                background = M3eTheme.roundedRect(activity, M3eTheme.PRIMARY_CONTAINER, 12)
                setPadding(M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 7), M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 7))
                setOnClickListener {
                    val candidateKey = input.text.toString().trim()
                    if (candidateKey.length < 16) {
                        Toast.makeText(activity, "Önce API anahtarınızı kutuya girin.", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    Toast.makeText(activity, "Hesabınızdaki modeller getiriliyor...", Toast.LENGTH_SHORT).show()
                    Thread {
                        val models = GeminiAiDirectorClient.discoverAvailableVisionModels(
                            apiKey = candidateKey,
                            preferPro = false,
                            forceRefresh = true
                        )
                        activity.runOnUiThread {
                            if (models.isEmpty()) {
                                Toast.makeText(activity, "Model listesi alınamadı (anahtar veya interneti kontrol edin).", Toast.LENGTH_LONG).show()
                            } else {
                                val items = (listOf("auto (Otomatik Kotası Açık En Yeni)") + models).toTypedArray()
                                android.app.AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                    .setTitle("Hesabınızdaki Modeller (${models.size})")
                                    .setItems(items) { _, which ->
                                        val picked = if (which == 0) "auto" else models[which - 1]
                                        modelInput.setText(picked)
                                    }
                                    .setNegativeButton("İptal", null)
                                    .show()
                            }
                        }
                    }.start()
                }
            }
            box.addView(keyLabelTv)
            box.addView(input)
            box.addView(
                livePickBtn,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = M3eTheme.dp(activity, 10)
                }
            )
            box.addView(hintTv)

            val keyDialog = android.app.AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Gemini API Anahtarı (BYOK)")
                .setView(box)
                .setNegativeButton("Temizle") { _, _ ->
                    settings.setGeminiApiKey("")
                    settings.geminiAiEnhanceEnabled = false
                    apiStatusSubtitle.text = "Anahtar silindi — yerel Sahne-Uyarlamalı Rust + GPU Pro motoru aktif"
                    apiStatusSubtitle.setTextColor(M3eTheme.TEXT_MUTED)
                    Toast.makeText(activity, "Gemini API anahtarı temizlendi.", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Test Et & Keşfet", null)
                .setPositiveButton("Kaydet") { _, _ ->
                    val chosenModel = modelInput.text.toString().trim().ifEmpty { "auto" }
                    settings.geminiModel = chosenModel
                    val entered = input.text.toString().trim()
                    settings.setGeminiApiKey(entered)
                    if (settings.hasGeminiApiKey()) {
                        settings.geminiAiEnhanceEnabled = true
                        settings.bgProProcessingEnabled = true
                        syncBgToggleVisual?.invoke(true)
                        apiStatusSubtitle.text = "${formatModelLabel(chosenModel)} • ${settings.getMaskedGeminiApiKey()} (Aktif)"
                        apiStatusSubtitle.setTextColor(M3eTheme.STABILITY_GOOD)
                        Toast.makeText(activity, "Gemini AI ve Arka Plan Pro aktif edildi.", Toast.LENGTH_SHORT).show()
                    } else {
                        settings.geminiAiEnhanceEnabled = false
                        apiStatusSubtitle.text = "Geçersiz/boş anahtar — yerel Sahne-Uyarlamalı Rust + GPU aktif"
                        apiStatusSubtitle.setTextColor(M3eTheme.TEXT_MUTED)
                    }
                }
                .create()

            keyDialog.show()
            keyDialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                val candidate = input.text.toString().trim()
                val testModel = modelInput.text.toString().trim().ifEmpty { "auto" }
                hintTv.text = "Kotası açık en yeni model test ediliyor..."
                hintTv.setTextColor(M3eTheme.SWITCH_ACTIVE)
                Thread {
                    val (ok, msg, resolvedModel) = GeminiAiDirectorClient.testApiKey(candidate, testModel)
                    activity.runOnUiThread {
                        if (ok && resolvedModel.isNotEmpty()) {
                            // Çalıştığı ve kotası açık olduğu doğrulanan modeli doğrudan kutuya yaz
                            modelInput.setText(resolvedModel)
                            hintTv.text = "✓ Doğrulandı: $msg (Kaydet'e basarak etkinleştirin)"
                            hintTv.setTextColor(M3eTheme.STABILITY_GOOD)
                        } else {
                            hintTv.text = "✕ $msg"
                            hintTv.setTextColor(M3eTheme.VIDEO_RED)
                        }
                        Toast.makeText(activity, if (ok) "✓ $msg" else "✕ $msg", Toast.LENGTH_LONG).show()
                    }
                }.start()
            }
        }

        addToggleRow(
            title = "Gemini AI Görüntü & Video Geliştirme",
            subtitle = "Güncel Gemini 3/4 modelleriyle sahneyi analiz edip Rust ISP & GPU video parametrelerini yönetir",
            initial = settings.geminiAiEnhanceEnabled
        ) { enabled ->
            settings.geminiAiEnhanceEnabled = enabled
            if (enabled) {
                settings.bgProProcessingEnabled = true
                syncBgToggleVisual?.invoke(true)
                if (!settings.hasGeminiApiKey()) {
                    Toast.makeText(activity, "Önce Gemini API anahtarınızı girin.", Toast.LENGTH_SHORT).show()
                    openGeminiApiKeyDialog()
                }
            }
        }

        val apiKeyCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = M3eTheme.roundedRect(activity, Color.parseColor("#1D2026"), 14)
            setPadding(M3eTheme.dp(activity, 14), M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 12), M3eTheme.dp(activity, 10))
            setOnClickListener { openGeminiApiKeyDialog() }
        }
        val apiTextCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        apiTextCol.addView(TextView(activity).apply {
            text = "Gemini API Anahtarı (Gir / Test Et)"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(M3eTheme.TEXT_PRIMARY)
        })
        apiTextCol.addView(apiStatusSubtitle)
        apiKeyCard.addView(apiTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = M3eTheme.dp(activity, 10)
        })
        apiKeyCard.addView(TextView(activity).apply {
            text = "Ayarla"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(M3eTheme.ON_PRIMARY_CONTAINER)
            gravity = Gravity.CENTER
            background = M3eTheme.roundedRect(activity, M3eTheme.PRIMARY_CONTAINER, 14)
            setPadding(M3eTheme.dp(activity, 12), M3eTheme.dp(activity, 5), M3eTheme.dp(activity, 12), M3eTheme.dp(activity, 5))
        })
        content.addView(
            apiKeyCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = M3eTheme.dp(activity, 8)
            }
        )

        // ==================== EN ALT: TÜM VERİLERİ VE ÖNBELLEĞİ SİL & YENİDEN BAŞLAT ====================
        val wipeRestartBtn = TextView(activity).apply {
            text = "Tüm Verileri ve Önbelleği Sil & Uygulamayı Yeniden Başlat"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(M3eTheme.VIDEO_RED)
            gravity = Gravity.CENTER
            background = M3eTheme.roundedRect(activity, Color.parseColor("#22FF453A"), 14, Color.parseColor("#44FF453A"), 1)
            setPadding(M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 12), M3eTheme.dp(activity, 10), M3eTheme.dp(activity, 12))
            setOnClickListener { confirmWipeAndRestart(dialog) }
        }
        content.addView(
            wipeRestartBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = M3eTheme.dp(activity, 10)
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
