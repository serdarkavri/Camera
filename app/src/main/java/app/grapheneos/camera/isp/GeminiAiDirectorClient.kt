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

/**
 * FAZ 34: %0 Halüsinasyonlu Gemini AI ISP & Video Renk Yönetmeni İstemcisi (BYOK).
 * - Harici kütüphane kullanmaz (saf `HttpURLConnection` + `org.json`).
 * - API anahtarı URL yerine `x-goog-api-key` HTTP başlığında gönderilir.
 * - Pikselleri baştan sentezlemez; yalnızca sahneyi analiz edip yerel Rust ISP ve Adreno GPU
 *   video shader'ı için güvenli fiziksel sınırlara kırpılmış JSON parametreleri üretir!
 */
object GeminiAiDirectorClient {
    private const val TAG = "GeminiAiDirectorFaz34"
    val RECOMMENDED_MODELS: List<Pair<String, String>> = listOf(
        "gemini-2.5-flash" to "2.5 Flash (Hızlı & Dengeli)",
        "gemini-2.5-pro" to "2.5 Pro (Derin Analiz)",
        "gemini-2.5-flash-lite" to "2.5 Flash-Lite (Ultra Hızlı)"
    )

    private fun buildEndpoint(model: String): String {
        val clean = model.trim().removePrefix("models/").ifEmpty { "gemini-2.5-flash" }
        return "https://generativelanguage.googleapis.com/v1beta/models/$clean:generateContent"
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
            deconvStrength = deconvStrength.coerceIn(0.18f, 0.78f),
            microClarity = microClarity.coerceIn(0.04f, 0.24f),
            shadowLift = shadowLift.coerceIn(0.0f, 0.30f),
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
            exposureGain = exposureGain.coerceIn(0.92f, 1.14f),
            contrast = contrast.coerceIn(0.96f, 1.12f),
            clarity = clarity.coerceIn(0.08f, 0.42f),
            highlightRolloff = highlightRolloff.coerceIn(0.10f, 0.65f),
            saturation = saturation.coerceIn(0.94f, 1.12f),
            wbR = wbR.coerceIn(0.93f, 1.08f),
            wbG = wbG.coerceIn(0.94f, 1.05f),
            wbB = wbB.coerceIn(0.93f, 1.08f)
        )
    }

    fun defaultLocalPhotoPreset(isFront: Boolean, isNight: Boolean, isPortrait: Boolean): PhotoIspDirectives {
        return when {
            isNight && !isFront -> PhotoIspDirectives(
                wbR = 1.00f, wbG = 0.99f, wbB = 1.00f,
                deconvStrength = 0.56f, microClarity = 0.15f,
                shadowLift = 0.08f, highlightRolloff = 0.55f,
                highlightDesat = 0.44f, chromaClean = 0.72f,
                note = "Yerel Night Pro"
            )
            isFront -> PhotoIspDirectives(
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                deconvStrength = 0.34f, microClarity = 0.09f,
                shadowLift = 0.05f, highlightRolloff = 0.45f,
                highlightDesat = 0.25f, chromaClean = 0.62f,
                note = "Yerel Ön Pro"
            )
            isPortrait -> PhotoIspDirectives(
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                deconvStrength = 0.38f, microClarity = 0.11f,
                shadowLift = 0.06f, highlightRolloff = 0.50f,
                highlightDesat = 0.28f, chromaClean = 0.52f,
                note = "Yerel Portre Pro"
            )
            else -> PhotoIspDirectives(
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                deconvStrength = 0.46f, microClarity = 0.12f,
                shadowLift = 0.05f, highlightRolloff = 0.45f,
                highlightDesat = 0.32f, chromaClean = 0.55f,
                note = "Yerel Arka Pro"
            )
        }
    }

    fun defaultLocalVideoPreset(isFront: Boolean): VideoGradeDirectives {
        return if (isFront) {
            VideoGradeDirectives(
                exposureGain = 1.01f, contrast = 1.03f, clarity = 0.18f,
                highlightRolloff = 0.28f, saturation = 1.02f,
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                note = "Yerel Ön Video Pro"
            )
        } else {
            VideoGradeDirectives(
                exposureGain = 1.01f, contrast = 1.04f, clarity = 0.24f,
                highlightRolloff = 0.32f, saturation = 1.03f,
                wbR = 1.00f, wbG = 1.00f, wbB = 1.00f,
                note = "Yerel Arka Video Pro"
            )
        }
    }

    private fun postJson(apiKey: String, model: String, body: JSONObject, timeoutMs: Int = 9000): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(buildEndpoint(model)).openConnection() as HttpURLConnection).apply {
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

    fun testApiKey(apiKey: String, model: String = "gemini-2.5-flash"): Pair<Boolean, String> {
        val trimmed = apiKey.trim()
        if (trimmed.length < 16) return false to "Geçersiz anahtar formatı"
        val req = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK")))
            }))
            put("generationConfig", JSONObject().apply {
                put("maxOutputTokens", 8)
                put("temperature", 0.0)
            })
        }
        val (code, resp) = postJson(trimmed, model, req, 8500)
        return when {
            code in 200..299 -> true to "Gemini API Bağlantısı Başarılı"
            code == 400 || code == 403 -> false to "API Anahtarı geçersiz veya yetkisiz (HTTP $code)"
            code == 429 -> false to "Kota sınırı aşıldı (HTTP 429)"
            code == -1 -> false to "Ağ hatası: $resp"
            else -> false to "HTTP $code hatası"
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
                parts.optJSONObject(i)?.optString("text")?.let { sb.append(it) }
            }
            val raw = sb.toString().trim()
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
  "deconvStrength": 0.18..0.78,
  "microClarity": 0.04..0.24,
  "shadowLift": 0.00..0.30,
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
                    put("maxOutputTokens", 220)
                    put("responseMimeType", "application/json")
                })
            }

            val (code, resp) = postJson(apiKey, model, body, 10500)
            if (code !in 200..299) {
                Log.w(TAG, "Gemini photo analysis HTTP $code")
                return null
            }
            val jsonStr = extractResponseText(resp) ?: return null
            val obj = JSONObject(jsonStr)
            val def = defaultLocalPhotoPreset(isFront, isNight, isPortrait)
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
                note = obj.optString("note", "Gemini AI Pro").take(28)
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
  "exposureGain": 0.92..1.14,
  "contrast": 0.96..1.12,
  "clarity": 0.08..0.42,
  "highlightRolloff": 0.10..0.65,
  "saturation": 0.94..1.12,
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
                    put("maxOutputTokens", 200)
                    put("responseMimeType", "application/json")
                })
            }

            val (code, resp) = postJson(apiKey, model, body, 10500)
            if (code !in 200..299) {
                Log.w(TAG, "Gemini video analysis HTTP $code")
                return null
            }
            val jsonStr = extractResponseText(resp) ?: return null
            val obj = JSONObject(jsonStr)
            val def = defaultLocalVideoPreset(isFront)
            VideoGradeDirectives(
                exposureGain = obj.optDouble("exposureGain", def.exposureGain.toDouble()).toFloat(),
                contrast = obj.optDouble("contrast", def.contrast.toDouble()).toFloat(),
                clarity = obj.optDouble("clarity", def.clarity.toDouble()).toFloat(),
                highlightRolloff = obj.optDouble("highlightRolloff", def.highlightRolloff.toDouble()).toFloat(),
                saturation = obj.optDouble("saturation", def.saturation.toDouble()).toFloat(),
                wbR = obj.optDouble("wbR", def.wbR.toDouble()).toFloat(),
                wbG = obj.optDouble("wbG", def.wbG.toDouble()).toFloat(),
                wbB = obj.optDouble("wbB", def.wbB.toDouble()).toFloat(),
                note = obj.optString("note", "Gemini AI Video").take(28)
            ).clamped()
        } catch (e: Exception) {
            Log.w(TAG, "Gemini video directives fallback", e)
            null
        }
    }
}
