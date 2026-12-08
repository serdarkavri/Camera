package app.grapheneos.camera.isp

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * FAZ 42: %0 Halüsinasyonlu, 0-404 Otomatik Model Keşifli Gemini AI ISP & Yerel Sahne Yönetmeni (BYOK).
 * - Harici kütüphane kullanmaz (saf `HttpURLConnection` + `org.json`).
 * - `GET /v1beta/models` üzerinden kullanıcının API anahtarında açık olan en güncel Gemini 3 / 3.8 / 4
 *   modellerini canlı keşfeder; eski/kaldırılmış model (`HTTP 404`) seçiliyse otomatik güncel modele geçer!
 * - Gemini 3 Thinking modellerinde `thought: true` parçalarını ayıklar ve yeterli token bütçesi ayırır.
 * - AI kapalıyken veya çevrimdışıyken 64x48 doğrusal sRGB sahne histogramı + gri-dünya WB sapması ölçerek
 *   gerçek sahne-uyarlamalı yerel Pro ISP direktifleri üretir.
 */
object GeminiAiDirectorClient {
    private const val TAG = "GeminiAiDirectorFaz42"
    private const val MODELS_LIST_URL = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100"

    val RECOMMENDED_MODELS: List<Pair<String, String>> = listOf(
        "auto" to "Oto En Yeni (Önerilen)",
        "gemini-3.8-flash" to "3.8 Flash (Hızlı & Güncel)",
        "gemini-3.1-pro-preview" to "3.1 Pro (Derin Analiz)",
        "gemini-3.5-flash-lite" to "3.5 Lite (Ultra Hızlı)"
    )

    private val STATIC_MODERN_FALLBACKS: List<String> = listOf(
        "gemini-3.8-flash",
        "gemini-3.7-flash",
        "gemini-3-flash-preview",
        "gemini-3.5-flash-lite",
        "gemini-3.1-pro-preview",
        "gemini-flash-latest",
        "gemini-2.5-flash-lite"
    )

    @Volatile
    private var cachedKeyHash: Int = 0

    @Volatile
    private var cachedTimestampMs: Long = 0L

    @Volatile
    private var cachedModels: List<String> = emptyList()

    @Volatile
    var lastResolvedModel: String = ""
        private set

    private fun cleanModelId(model: String): String =
        model.trim().removePrefix("models/").ifEmpty { "auto" }

    private fun isLegacyDeprecatedModel(modelId: String): Boolean {
        val low = modelId.lowercase()
        return low.startsWith("gemini-1.0") ||
            low.startsWith("gemini-1.5") ||
            low.startsWith("gemini-2.0") ||
            low == "gemini-2.5-flash" ||
            low == "gemini-2.5-pro" ||
            low.startsWith("gemini-pro")
    }

    private fun buildGenerateEndpoint(model: String): String {
        val clean = cleanModelId(model)
        return "https://generativelanguage.googleapis.com/v1beta/models/$clean:generateContent"
    }

    private fun scoreVisionModel(id: String, preferPro: Boolean = false): Int {
        val low = id.lowercase()
        if (!low.startsWith("gemini-")) return -1
        // Exclude non-standard / non-vision-JSON endpoints
        val blockedTokens = listOf(
            "embedding", "imagen", "veo", "tts", "speech", "audio", "live",
            "aqa", "learnlm", "robotics", "-image", "computer-use", "thinking-exp",
            "gemini-1.0", "gemini-1.5", "gemini-2.0"
        )
        if (blockedTokens.any { low.contains(it) }) return -1

        val verRegex = Regex("^gemini-(\\d+)(?:\\.(\\d+))?")
        val m = verRegex.find(low)
        val major = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: if (low.contains("latest")) 3 else 2
        val minor = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: if (low.contains("latest")) 8 else 0
        if (major < 2) return -1

        var score = major * 1000 + minor * 100
        val isLite = low.contains("lite")
        val isFlash = low.contains("flash") && !isLite
        val isPro = low.contains("pro")

        score += if (preferPro) {
            when {
                isPro -> 80
                isFlash -> 60
                isLite -> 30
                else -> 10
            }
        } else {
            when {
                isFlash -> 90
                isPro -> 65
                isLite -> 50
                else -> 10
            }
        }
        if (!low.contains("exp")) score += 15
        if (!low.contains("preview")) score += 8
        if (low == "gemini-2.5-flash" || low == "gemini-2.5-pro") score -= 600
        return score
    }

    /**
     * Kullanıcının API anahtarı için `GET /v1beta/models` uç noktasından `generateContent`
     * destekleyen en yeni aktif Gemini modellerini canlı olarak listeler ve 30 dk önbelleğe alır.
     */
    fun discoverAvailableVisionModels(
        apiKey: String,
        preferPro: Boolean = false,
        forceRefresh: Boolean = false
    ): List<String> {
        val trimmed = apiKey.trim()
        if (trimmed.length < 16) return emptyList()
        val keyHash = trimmed.hashCode()
        val now = System.currentTimeMillis()
        if (!forceRefresh && keyHash == cachedKeyHash && cachedModels.isNotEmpty() && (now - cachedTimestampMs) < 1_800_000L) {
            return cachedModels.sortedByDescending { scoreVisionModel(it, preferPro) }
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(MODELS_LIST_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6500
                readTimeout = 6500
                setRequestProperty("x-goog-api-key", trimmed)
            }
            val code = conn.responseCode
            if (code !in 200..299) return emptyList()
            val text = conn.inputStream?.let { ins ->
                BufferedReader(InputStreamReader(ins, Charsets.UTF_8)).use { it.readText() }
            } ?: return emptyList()

            val root = JSONObject(text)
            val arr = root.optJSONArray("models") ?: return emptyList()
            val scored = mutableListOf<Pair<String, Int>>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawName = obj.optString("name", "").removePrefix("models/").trim()
                if (rawName.isEmpty()) continue
                val methods = obj.optJSONArray("supportedGenerationMethods")
                var supportsGen = false
                if (methods != null) {
                    for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "generateContent") {
                            supportsGen = true
                            break
                        }
                    }
                }
                if (!supportsGen) continue
                val sc = scoreVisionModel(rawName, preferPro)
                if (sc > 0) {
                    scored.add(rawName to sc)
                }
            }
            val ordered = scored.sortedByDescending { it.second }.map { it.first }.distinct()
            if (ordered.isNotEmpty()) {
                cachedKeyHash = keyHash
                cachedTimestampMs = now
                cachedModels = ordered
            }
            ordered
        } catch (e: Exception) {
            Log.w(TAG, "Canlı model listesi alınamadı, statik güncel listeye geçiliyor", e)
            emptyList()
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    data class PhotoIspDirectives(
        val wbR: Float,
        val wbG: Float,
        val wbB: Float,
        val deconvStrength: Float,
        val microClarity: Float,
        val shadowLift: Float,
        val highlightRolloff: Float,
        val highlightDesat: Float,
        val chromaClean: Float,
        val note: String
    ) {
        fun clamped(): PhotoIspDirectives = copy(
            wbR = wbR.coerceIn(0.92f, 1.10f),
            wbG = wbG.coerceIn(0.93f, 1.06f),
            wbB = wbB.coerceIn(0.92f, 1.10f),
            deconvStrength = deconvStrength.coerceIn(0.18f, 0.82f),
            microClarity = microClarity.coerceIn(0.06f, 0.26f),
            shadowLift = shadowLift.coerceIn(0.0f, 0.32f),
            highlightRolloff = highlightRolloff.coerceIn(0.10f, 0.90f),
            highlightDesat = highlightDesat.coerceIn(0.10f, 0.52f),
            chromaClean = chromaClean.coerceIn(0.20f, 0.85f)
        )
    }

    data class VideoGradeDirectives(
        val exposureGain: Float,
        val contrast: Float,
        val clarity: Float,
        val highlightRolloff: Float,
        val saturation: Float,
        val wbR: Float,
        val wbG: Float,
        val wbB: Float,
        val note: String
    ) {
        fun clamped(): VideoGradeDirectives = copy(
            exposureGain = exposureGain.coerceIn(0.93f, 1.15f),
            contrast = contrast.coerceIn(0.97f, 1.13f),
            clarity = clarity.coerceIn(0.10f, 0.44f),
            highlightRolloff = highlightRolloff.coerceIn(0.12f, 0.65f),
            saturation = saturation.coerceIn(0.95f, 1.13f),
            wbR = wbR.coerceIn(0.93f, 1.08f),
            wbG = wbG.coerceIn(0.94f, 1.05f),
            wbB = wbB.coerceIn(0.93f, 1.08f)
        )
    }

    private fun srgbU8ToLinear(v: Int): Float {
        val s = (v.coerceIn(0, 255)) / 255.0f
        return if (s <= 0.04045f) s / 12.92f else ((s + 0.055f) / 1.055f).pow(2.4f)
    }

    /**
     * AI kapalıyken veya çevrimdışıyken 64x48 doğrusal sRGB sahne analizi (<3 ms CPU) ile
     * gerçek sahne-uyarlamalı yerel Pro fotoğraf parametreleri üretir.
     */
    fun analyzeLocalPhotoSceneDirectives(
        bmp: Bitmap?,
        isFront: Boolean,
        isNight: Boolean,
        isPortrait: Boolean
    ): PhotoIspDirectives {
        if (bmp == null || bmp.width < 16 || bmp.height < 16) {
            return defaultLocalPhotoPreset(isFront, isNight, isPortrait)
        }
        return try {
            val gw = 64
            val gh = 48
            val stepX = (bmp.width.toFloat() / gw).coerceAtLeast(1f)
            val stepY = (bmp.height.toFloat() / gh).coerceAtLeast(1f)
            val lumas = FloatArray(gw * gh)
            var idx = 0
            var neutralR = 0.0
            var neutralG = 0.0
            var neutralB = 0.0
            var neutralCnt = 0
            var clipCnt = 0

            for (gy in 0 until gh) {
                val py = min(bmp.height - 1, (gy * stepY).toInt())
                for (gx in 0 until gw) {
                    val px = min(bmp.width - 1, (gx * stepX).toInt())
                    val argb = bmp.getPixel(px, py)
                    val r8 = (argb ushr 16) and 0xFF
                    val g8 = (argb ushr 8) and 0xFF
                    val b8 = argb and 0xFF
                    if (r8 >= 246 || g8 >= 246 || b8 >= 246) clipCnt++

                    val lr = srgbU8ToLinear(r8)
                    val lg = srgbU8ToLinear(g8)
                    val lb = srgbU8ToLinear(b8)
                    val y = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                    lumas[idx++] = y

                    val maxC = max(lr, max(lg, lb))
                    val minC = min(lr, min(lg, lb))
                    val sat = if (maxC > 1e-4f) (maxC - minC) / maxC else 0f
                    // Yalnızca nötr orta tonlardan (cilt tonunu bozmadan) ortam renk sapmasını ölç
                    if (y in 0.08f..0.78f && sat < 0.20f) {
                        neutralR += lr.toDouble()
                        neutralG += lg.toDouble()
                        neutralB += lb.toDouble()
                        neutralCnt++
                    }
                }
            }

            lumas.sort()
            val p10 = lumas[(lumas.size * 0.10f).toInt().coerceIn(0, lumas.size - 1)]
            val p50 = lumas[lumas.size / 2]
            val p92 = lumas[(lumas.size * 0.92f).toInt().coerceIn(0, lumas.size - 1)]
            val clipRatio = clipCnt.toFloat() / lumas.size.toFloat()
            val dynSpan = (p92 - p10).coerceAtLeast(0.02f)

            // Nazik %42 gri-dünya sapma düzeltmesi (pencere yeşilini / iç mekan sarılığını dengeler)
            var wbR = 1.0f
            var wbG = 1.0f
            var wbB = 1.0f
            var fixedCast = false
            if (neutralCnt >= 90) {
                val mr = (neutralR / neutralCnt).toFloat().coerceAtLeast(0.02f)
                val mg = (neutralG / neutralCnt).toFloat().coerceAtLeast(0.02f)
                val mb = (neutralB / neutralCnt).toFloat().coerceAtLeast(0.02f)
                val avg = (mr + mg + mb) / 3.0f
                val rawR = (avg / mr).coerceIn(0.88f, 1.14f)
                val rawG = (avg / mg).coerceIn(0.90f, 1.08f)
                val rawB = (avg / mb).coerceIn(0.88f, 1.14f)
                wbR = (1.0f + (rawR - 1.0f) * 0.42f).coerceIn(0.95f, 1.06f)
                wbG = (1.0f + (rawG - 1.0f) * 0.42f).coerceIn(0.96f, 1.04f)
                wbB = (1.0f + (rawB - 1.0f) * 0.42f).coerceIn(0.95f, 1.06f)
                if (kotlin.math.abs(wbR - 1.0f) > 0.018f || kotlin.math.abs(wbB - 1.0f) > 0.018f || wbG < 0.985f) {
                    fixedCast = true
                }
            }

            val darkScene = p50 < 0.14f || p10 < 0.022f
            val backlit = p10 < 0.028f && (p92 > 0.58f || clipRatio > 0.015f)
            val flatContrast = dynSpan < 0.34f && !isNight

            val shLift = when {
                isNight -> if (p50 < 0.09f) 0.14f else 0.08f
                backlit -> 0.21f
                darkScene -> 0.15f
                else -> 0.08f
            }
            val hiRoll = when {
                clipRatio > 0.03f || backlit -> 0.68f
                p92 > 0.65f -> 0.54f
                else -> 0.44f
            }
            val hiDesat = if (clipRatio > 0.02f || isNight) 0.42f else 0.30f
            val deconv = when {
                isNight -> 0.32f
                isFront -> 0.46f
                isPortrait -> 0.50f
                flatContrast -> 0.68f
                else -> 0.60f
            }
            val clarity = when {
                isNight -> 0.14f
                isFront -> 0.14f
                isPortrait -> 0.16f
                flatContrast -> 0.22f
                else -> 0.19f
            }
            val chClean = when {
                isNight -> 0.78f
                darkScene -> 0.68f
                isFront -> 0.64f
                else -> 0.56f
            }

            val note = when {
                isNight -> "Pro Gece Berraklık"
                backlit -> "Pro Ters Işık HDR"
                fixedCast -> "Pro Renk + Optik Netlik"
                isPortrait -> "Pro Portre Mikro-Doku"
                isFront -> "Pro Selfie Doğal Netlik"
                flatContrast -> "Pro Kontrast + PSF Detay"
                else -> "Pro Optik PSF + Ton"
            }

            PhotoIspDirectives(
                wbR = wbR,
                wbG = wbG,
                wbB = wbB,
                deconvStrength = deconv,
                microClarity = clarity,
                shadowLift = shLift,
                highlightRolloff = hiRoll,
                highlightDesat = hiDesat,
                chromaClean = chClean,
                note = note
            ).clamped()
        } catch (_: Exception) {
            defaultLocalPhotoPreset(isFront, isNight, isPortrait)
        }
    }

    fun analyzeLocalVideoKeyframesForGrade(keyframes: List<Bitmap>, isFront: Boolean): VideoGradeDirectives {
        val kf = keyframes.firstOrNull() ?: return defaultLocalVideoPreset(isFront)
        val p = analyzeLocalPhotoSceneDirectives(kf, isFront = isFront, isNight = false, isPortrait = false)
        val expGain = (1.0f + p.shadowLift * 0.35f).coerceIn(1.0f, 1.09f)
        val contrast = if (p.microClarity >= 0.20f) 1.07f else 1.05f
        val clarity = if (isFront) 0.24f else 0.32f
        return VideoGradeDirectives(
            exposureGain = expGain,
            contrast = contrast,
            clarity = clarity,
            highlightRolloff = (p.highlightRolloff * 0.65f).coerceIn(0.24f, 0.52f),
            saturation = if (isFront) 1.04f else 1.06f,
            wbR = p.wbR,
            wbG = p.wbG,
            wbB = p.wbB,
            note = if (isFront) "Pro Ön Video + Netlik" else "Pro GPU Video + Ton"
        ).clamped()
    }

    fun defaultLocalPhotoPreset(isFront: Boolean, isNight: Boolean, isPortrait: Boolean): PhotoIspDirectives {
        return when {
            isNight && !isFront -> PhotoIspDirectives(
                wbR = 1.00f, wbG = 0.99f, wbB = 1.00f,
                deconvStrength = 0.32f, microClarity = 0.14f,
                shadowLift = 0.09f, highlightRolloff = 0.56f,
                highlightDesat = 0.42f, chromaClean = 0.78f,
                note = "Pro Gece Berraklık"
            )
            isFront -> PhotoIspDirectives(
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                deconvStrength = 0.46f, microClarity = 0.14f,
                shadowLift = 0.08f, highlightRolloff = 0.46f,
                highlightDesat = 0.28f, chromaClean = 0.64f,
                note = "Pro Selfie Doğal Netlik"
            )
            isPortrait -> PhotoIspDirectives(
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                deconvStrength = 0.50f, microClarity = 0.16f,
                shadowLift = 0.08f, highlightRolloff = 0.50f,
                highlightDesat = 0.30f, chromaClean = 0.56f,
                note = "Pro Portre Mikro-Doku"
            )
            else -> PhotoIspDirectives(
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                deconvStrength = 0.60f, microClarity = 0.19f,
                shadowLift = 0.08f, highlightRolloff = 0.46f,
                highlightDesat = 0.32f, chromaClean = 0.56f,
                note = "Pro Optik PSF + Ton"
            )
        }
    }

    fun defaultLocalVideoPreset(isFront: Boolean): VideoGradeDirectives {
        return if (isFront) {
            VideoGradeDirectives(
                exposureGain = 1.03f, contrast = 1.04f, clarity = 0.24f,
                highlightRolloff = 0.30f, saturation = 1.04f,
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                note = "Pro Ön Video + Netlik"
            )
        } else {
            VideoGradeDirectives(
                exposureGain = 1.03f, contrast = 1.06f, clarity = 0.32f,
                highlightRolloff = 0.34f, saturation = 1.06f,
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                note = "Pro GPU Video + Ton"
            )
        }
    }

    private fun postJsonSingleModel(
        apiKey: String,
        model: String,
        body: JSONObject,
        timeoutMs: Int = 10000
    ): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(buildGenerateEndpoint(model)).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey.trim())
            }
            conn.outputStream.use { os ->
                os.write(body.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            code to text
        } catch (e: Exception) {
            -1 to (e.message ?: e.javaClass.simpleName)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun isModelNotFoundOrUnsupported(code: Int, respBody: String): Boolean {
        if (code == 404) return true
        if (code == 400) {
            val low = respBody.lowercase()
            return low.contains("not found") ||
                low.contains("not supported") ||
                low.contains("no longer available") ||
                low.contains("deprecated") ||
                low.contains("invalid model")
        }
        return false
    }

    /**
     * Seçili model `404` / `kaldırılmış` dönerse veya `"auto"` seçiliyse `/v1beta/models` üzerinden
     * hesaptaki en yeni aktif Gemini 3 / 3.8 / 4 modelini bulup otomatik yeniden dener.
     */
    private fun postJsonWithAutoFallback(
        apiKey: String,
        requestedModel: String,
        body: JSONObject,
        timeoutMs: Int = 11000
    ): Triple<Int, String, String> {
        val cleanReq = cleanModelId(requestedModel)
        val preferPro = cleanReq.contains("pro")
        val candidates = LinkedHashSet<String>()

        if (cleanReq != "auto" && !isLegacyDeprecatedModel(cleanReq)) {
            candidates.add(cleanReq)
        }
        if (cleanReq == "auto" && lastResolvedModel.isNotEmpty() && cachedKeyHash == apiKey.trim().hashCode()) {
            candidates.add(lastResolvedModel)
        }

        // İlk aday yoksa veya 404 alırsak canlı model keşfini devreye sok
        if (candidates.isEmpty()) {
            discoverAvailableVisionModels(apiKey, preferPro = preferPro).take(4).forEach { candidates.add(it) }
            STATIC_MODERN_FALLBACKS.forEach { candidates.add(it) }
        }

        var firstTryDone = false
        var lastCode = 404
        var lastResp = ""
        var lastModel = cleanReq

        val queue = ArrayDeque(candidates)
        val tried = HashSet<String>()
        var expandedWithLiveDiscovery = (cleanReq == "auto" || isLegacyDeprecatedModel(cleanReq))

        while (queue.isNotEmpty() && tried.size < 5) {
            val candidate = queue.removeFirst()
            if (!tried.add(candidate)) continue
            lastModel = candidate
            val (code, resp) = postJsonSingleModel(apiKey, candidate, body, timeoutMs)
            lastCode = code
            lastResp = resp
            firstTryDone = true

            if (code in 200..299) {
                lastResolvedModel = candidate
                return Triple(code, resp, candidate)
            }

            if (isModelNotFoundOrUnsupported(code, resp)) {
                Log.w(TAG, "Gemini model '$candidate' HTTP $code döndürdü, güncel modele geçiliyor...")
                if (!expandedWithLiveDiscovery) {
                    expandedWithLiveDiscovery = true
                    discoverAvailableVisionModels(apiKey, preferPro = preferPro, forceRefresh = true)
                        .take(4)
                        .forEach { if (!tried.contains(it)) queue.addLast(it) }
                    STATIC_MODERN_FALLBACKS.forEach { if (!tried.contains(it)) queue.addLast(it) }
                }
                continue
            }

            // 401/403 (geçersiz anahtar), 429 (kota) veya -1 (ağ yok) -> anında döndür
            return Triple(code, resp, candidate)
        }

        if (!firstTryDone) {
            val fallback = STATIC_MODERN_FALLBACKS.first()
            val (code, resp) = postJsonSingleModel(apiKey, fallback, body, timeoutMs)
            return Triple(code, resp, fallback)
        }
        return Triple(lastCode, lastResp, lastModel)
    }

    fun shortModelBadge(modelId: String): String {
        val clean = cleanModelId(modelId).removePrefix("gemini-")
        return clean.removeSuffix("-preview").take(16)
    }

    fun testApiKey(apiKey: String, model: String = "auto"): Triple<Boolean, String, String> {
        val trimmed = apiKey.trim()
        if (trimmed.length < 16) return Triple(false, "Geçersiz anahtar formatı", "")
        val discovered = discoverAvailableVisionModels(trimmed, preferPro = model.contains("pro"), forceRefresh = true)
        val req = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK")))
            }))
            put("generationConfig", JSONObject().apply {
                put("maxOutputTokens", 128)
                put("temperature", 0.0)
            })
        }
        val (code, resp, usedModel) = postJsonWithAutoFallback(trimmed, model, req, 9500)
        val countNote = if (discovered.isNotEmpty()) " (${discovered.size} güncel model açık)" else ""
        return when {
            code in 200..299 -> Triple(true, "Aktif Model: $usedModel$countNote", usedModel)
            code == 401 || code == 403 -> Triple(false, "API Anahtarı geçersiz veya yetkisiz (HTTP $code)", "")
            code == 404 -> Triple(false, "Model bulunamadı ($usedModel - HTTP 404)", "")
            code == 429 -> Triple(false, "Kota sınırı aşıldı (HTTP 429 • $usedModel)", usedModel)
            code == -1 -> Triple(false, "Ağ hatası: $resp", "")
            else -> Triple(false, "HTTP $code hatası ($usedModel)", "")
        }
    }

    private fun bitmapToBase64Jpeg(bmp: Bitmap, maxDim: Int = 512): String {
        val scale = minOf(1.0f, maxDim.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1).toFloat())
        val target = if (scale < 0.98f) {
            Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(32),
                (bmp.height * scale).toInt().coerceAtLeast(32),
                true
            )
        } else {
            bmp
        }
        val baos = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        if (target != bmp) target.recycle()
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private fun extractResponseText(rawJson: String): String? {
        return try {
            val root = JSONObject(rawJson)
            val cand = root.optJSONArray("candidates")?.optJSONObject(0) ?: return null
            val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: return null
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                // Gemini 3 / 2.5 Thinking modellerinde içsel düşünme (`thought: true`) parçasını atla
                if (part.optBoolean("thought", false)) continue
                part.optString("text", "").let { if (it.isNotEmpty()) sb.append(it) }
            }
            var raw = sb.toString().trim()
            if (raw.isEmpty()) {
                for (i in 0 until parts.length()) {
                    parts.optJSONObject(i)?.optString("text", "")?.let { sb.append(it) }
                }
                raw = sb.toString().trim()
            }
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start >= 0 && end > start) raw.substring(start, end + 1) else null
        } catch (_: Exception) {
            null
        }
    }

    fun analyzePhotoForIspDirectives(
        apiKey: String,
        model: String,
        previewBmp: Bitmap,
        isFront: Boolean,
        isNight: Boolean,
        isPortrait: Boolean
    ): PhotoIspDirectives? {
        if (apiKey.trim().length < 16) return null
        return try {
            val b64 = bitmapToBase64Jpeg(previewBmp, 512)
            val ctxHint = "camera=${if (isFront) "front_selfie" else "rear"}, night=$isNight, portrait=$isPortrait"
            val prompt = """
You are a computational photography ISP engineer tuning a native Rust ISP on Galaxy S25 Ultra ($ctxHint).
Analyze this preview photo for softness/blur, white balance cast (e.g. green window tint or magenta shadows), shadow crush, and highlight clipping.
Return ONLY a strict JSON object with numeric tuning fields within these safe ranges:
{
  "wbR": 0.92..1.10,
  "wbG": 0.93..1.06,
  "wbB": 0.92..1.10,
  "deconvStrength": 0.18..0.82,
  "microClarity": 0.06..0.26,
  "shadowLift": 0.00..0.32,
  "highlightRolloff": 0.10..0.90,
  "highlightDesat": 0.10..0.52,
  "chromaClean": 0.20..0.85,
  "note": "short 2-3 word Turkish summary"
}
Keep skin tones natural; neutralize green window casts; increase deconvStrength when fine text/textures look soft.
            """.trimIndent()

            val parts = JSONArray()
                .put(JSONObject().put("text", prompt))
                .put(JSONObject().put("inline_data", JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("data", b64)
                }))

            val body = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.1)
                    // Gemini 3 Thinking modelleri düşünme tokenlarını bütçeden kullandığı için 1024 şarttır
                    put("maxOutputTokens", 1024)
                    put("responseMimeType", "application/json")
                })
            }

            val (code, resp, usedModel) = postJsonWithAutoFallback(apiKey, model, body, 12500)
            if (code !in 200..299) {
                Log.w(TAG, "Gemini photo analysis HTTP $code (model=$usedModel)")
                return null
            }
            val jsonStr = extractResponseText(resp) ?: return null
            val obj = JSONObject(jsonStr)
            val def = analyzeLocalPhotoSceneDirectives(previewBmp, isFront, isNight, isPortrait)
            val rawNote = obj.optString("note", "AI Optimize").take(22)
            PhotoIspDirectives(
                wbR = obj.optDouble("wbR", def.wbR.toDouble()).toFloat(),
                wbG = obj.optDouble("wbG", def.wbG.toDouble()).toFloat(),
                wbB = obj.optDouble("wbB", def.wbB.toDouble()).toFloat(),
                deconvStrength = obj.optDouble("deconvStrength", def.deconvStrength.toDouble()).toFloat(),
                microClarity = obj.optDouble("microClarity", def.microClarity.toDouble()).toFloat(),
                shadowLift = obj.optDouble("shadowLift", def.shadowLift.toDouble()).toFloat(),
                highlightRolloff = obj.optDouble("highlightRolloff", def.highlightRolloff.toDouble()).toFloat(),
                highlightDesat = obj.optDouble("highlightDesat", def.highlightDesat.toDouble()).toFloat(),
                chromaClean = obj.optDouble("chromaClean", def.chromaClean.toDouble()).toFloat(),
                note = "${shortModelBadge(usedModel)} • $rawNote"
            ).clamped()
        } catch (e: Exception) {
            Log.w(TAG, "Gemini photo directives fallback", e)
            null
        }
    }

    fun analyzeVideoKeyframesForGrade(
        apiKey: String,
        model: String,
        keyframes: List<Bitmap>,
        isFront: Boolean
    ): VideoGradeDirectives? {
        if (apiKey.trim().length < 16 || keyframes.isEmpty()) return null
        return try {
            val prompt = """
You are a professional mobile colorist tuning a real-time GLSL video shader on Galaxy S25 Ultra (front=$isFront).
Analyze these video keyframes for exposure, contrast, sharpness/clarity, highlight roll-off, saturation, and white balance.
Return ONLY a strict JSON object with numeric fields in these safe ranges:
{
  "exposureGain": 0.93..1.15,
  "contrast": 0.97..1.13,
  "clarity": 0.10..0.44,
  "highlightRolloff": 0.12..0.65,
  "saturation": 0.95..1.13,
  "wbR": 0.93..1.08,
  "wbG": 0.94..1.05,
  "wbB": 0.93..1.08,
  "note": "short 2-3 word Turkish summary"
}
            """.trimIndent()

            val parts = JSONArray().put(JSONObject().put("text", prompt))
            keyframes.take(2).forEach { kf ->
                parts.put(JSONObject().put("inline_data", JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("data", bitmapToBase64Jpeg(kf, 448))
                }))
            }

            val body = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.1)
                    put("maxOutputTokens", 1024)
                    put("responseMimeType", "application/json")
                })
            }

            val (code, resp, usedModel) = postJsonWithAutoFallback(apiKey, model, body, 12500)
            if (code !in 200..299) {
                Log.w(TAG, "Gemini video analysis HTTP $code (model=$usedModel)")
                return null
            }
            val jsonStr = extractResponseText(resp) ?: return null
            val obj = JSONObject(jsonStr)
            val def = analyzeLocalVideoKeyframesForGrade(keyframes, isFront)
            val rawNote = obj.optString("note", "AI Video").take(20)
            VideoGradeDirectives(
                exposureGain = obj.optDouble("exposureGain", def.exposureGain.toDouble()).toFloat(),
                contrast = obj.optDouble("contrast", def.contrast.toDouble()).toFloat(),
                clarity = obj.optDouble("clarity", def.clarity.toDouble()).toFloat(),
                highlightRolloff = obj.optDouble("highlightRolloff", def.highlightRolloff.toDouble()).toFloat(),
                saturation = obj.optDouble("saturation", def.saturation.toDouble()).toFloat(),
                wbR = obj.optDouble("wbR", def.wbR.toDouble()).toFloat(),
                wbG = obj.optDouble("wbG", def.wbG.toDouble()).toFloat(),
                wbB = obj.optDouble("wbB", def.wbB.toDouble()).toFloat(),
                note = "${shortModelBadge(usedModel)} • $rawNote"
            ).clamped()
        } catch (e: Exception) {
            Log.w(TAG, "Gemini video directives fallback", e)
            null
        }
    }
}
