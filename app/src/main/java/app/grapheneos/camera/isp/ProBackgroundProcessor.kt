package app.grapheneos.camera.isp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * FAZ 34: Arka Plan Profesyonel Fotoğraf & Video İşleme Kuyruğu.
 * - Deklanşörü ve 120Hz vizörü ASLA bloklamaz (`Thread.MIN_PRIORITY + 1`).
 * - Gemini AI aktifse ve geçerli API anahtarı varsa AI ISP Yönetmeni parametrelerini alır;
 *   değilse veya internet yoksa sıfır hata ile yerel Rust/GPU Pro motoruyla işler.
 */
object ProBackgroundProcessor {
    private const val TAG = "ProBgProcessorFaz34"
    private const val CHANNEL_ID = "s25u_rustisp_bg_pro"
    private const val NOTIF_ID = 3401

    private val pendingCount = AtomicInteger(0)
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "S25U-ProBgISP").apply {
            priority = (Thread.MIN_PRIORITY + 1).coerceAtMost(Thread.NORM_PRIORITY)
            isDaemon = true
        }
    }

    private fun updateNotification(context: Context, title: String, text: String, ongoing: Boolean) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Arka Plan Pro ISP İşleme",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            val notif = builder
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .build()
            nm.notify(NOTIF_ID, notif)
        } catch (_: Throwable) {
            // Android 13+ bildirim izni verilmemişse sessizce devam et
        }
    }

    private fun clearNotificationIfIdle(context: Context) {
        if (pendingCount.get() <= 0) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIF_ID)
            } catch (_: Throwable) {}
        }
    }

    fun enqueuePhoto(
        context: Context,
        uri: Uri,
        isFront: Boolean,
        isNight: Boolean,
        isPortrait: Boolean,
        settings: CameraSettingsStore,
        onCompleted: (usedAi: Boolean, summary: String) -> Unit
    ) {
        if (!settings.bgProProcessingEnabled || !RustComputationalBridge.isNativeReady) return
        val appCtx = context.applicationContext
        val useAi = settings.geminiAiEnhanceEnabled && settings.hasGeminiApiKey()
        val apiKey = if (useAi) settings.getGeminiApiKey() else ""
        val modelId = settings.geminiModel
        val modelId = settings.geminiModel
        val jpegQ = settings.jpegQuality.coerceIn(95, 99)

        pendingCount.incrementAndGet()
        bgExecutor.execute {
            var bmp: Bitmap? = null
            try {
                val qNow = pendingCount.get()
                updateNotification(
                    appCtx,
                    if (useAi) "Gemini AI + Rust Pro İşleniyor" else "Arka Plan Rust Pro İşleniyor",
                    "Fotoğraf mikro-detay & renk optimizasyonu ($qNow kuyrukta)",
                    ongoing = true
                )

                val origBytes = appCtx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@execute
                if (origBytes.size < 4096) return@execute

                // EXIF yönünü koru (dönme bozulması %0!)
                var orientation = ExifInterface.ORIENTATION_NORMAL
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    try {
                        appCtx.contentResolver.openInputStream(uri)?.use { ins ->
                            orientation = ExifInterface(ins).getAttributeInt(
                                ExifInterface.TAG_ORIENTATION,
                                ExifInterface.ORIENTATION_NORMAL
                            )
                        }
                    } catch (_: Exception) {}
                }

                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                bmp = BitmapFactory.decodeByteArray(origBytes, 0, origBytes.size, opts) ?: return@execute

                // EXIF yönlendirmesini piksele uygula
                val rotDeg = when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
                if (rotDeg != 0f) {
                    val m = Matrix().apply { postRotate(rotDeg) }
                    val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    if (rotated != bmp) bmp.recycle()
                    bmp = rotated
                }

                val aiDirectives = if (useAi && apiKey.isNotEmpty()) {
                    GeminiAiDirectorClient.analyzePhotoForIspDirectives(
                        apiKey = apiKey,
                        model = modelId,
                        previewBmp = bmp,
                        isFront = isFront,
                        isNight = isNight,
                        isPortrait = isPortrait
                    )
                } else {
                    null
                }

                val d = aiDirectives ?: GeminiAiDirectorClient.defaultLocalPhotoPreset(
                    isFront = isFront,
                    isNight = isNight,
                    isPortrait = isPortrait
                )
                val actuallyUsedAi = (aiDirectives != null)

                val w = bmp.width
                val h = bmp.height
                val directBuf = ByteBuffer.allocateDirect(w * h * 4)
                bmp.copyPixelsToBuffer(directBuf)
                directBuf.rewind()

                val ok = RustComputationalBridge.enhanceProMasterInPlace(
                    rgbaBuffer = directBuf,
                    width = w,
                    height = h,
                    isFront = isFront,
                    wbR = d.wbR,
                    wbG = d.wbG,
                    wbB = d.wbB,
                    deconvStrength = d.deconvStrength,
                    microClarity = d.microClarity,
                    shadowLift = d.shadowLift,
                    highlightRolloff = d.highlightRolloff,
                    highlightDesat = d.highlightDesat,
                    chromaClean = d.chromaClean
                )
                if (!ok) return@execute

                directBuf.rewind()
                bmp.copyPixelsFromBuffer(directBuf)
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, jpegQ, baos)
                bmp.recycle()
                bmp = null
                val outBytes = baos.toByteArray()

                // Atomik güncelleme: aynı MediaStore kaydını güncelle (galeride çift kopya birikmez!)
                var overwritten = false
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        appCtx.contentResolver.update(
                            uri,
                            ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 1) },
                            null,
                            null
                        )
                    }
                    appCtx.contentResolver.openOutputStream(uri, "wt")?.use { os ->
                        os.write(outBytes)
                        os.flush()
                        overwritten = true
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        appCtx.contentResolver.update(
                            uri,
                            ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                            null,
                            null
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Yerinde güncelleme engellendi, _PRO kopya kaydediliyor", e)
                }

                if (!overwritten) {
                    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "S25U_PRO_${ts}.jpg")
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
                        }
                    }
                    appCtx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)?.let { newUri ->
                        appCtx.contentResolver.openOutputStream(newUri)?.use { it.write(outBytes) }
                    }
                }

                Log.i(TAG, "Arka plan Pro fotoğraf tamamlandı (AI=$actuallyUsedAi, note=${d.note})")
                onCompleted(actuallyUsedAi, d.note)
            } catch (t: Throwable) {
                Log.e(TAG, "Arka plan fotoğraf işleme hatası (orijinal korundu)", t)
            } finally {
                try { bmp?.recycle() } catch (_: Exception) {}
                pendingCount.decrementAndGet().coerceAtLeast(0)
                clearNotificationIfIdle(appCtx)
            }
        }
    }

    fun enqueueVideo(
        context: Context,
        uri: Uri,
        isFront: Boolean,
        settings: CameraSettingsStore,
        onCompleted: (usedAi: Boolean, summary: String) -> Unit
    ) {
        if (!settings.bgProProcessingEnabled) return
        val appCtx = context.applicationContext
        val useAi = settings.geminiAiEnhanceEnabled && settings.hasGeminiApiKey()
        val apiKey = if (useAi) settings.getGeminiApiKey() else ""
        val modelId = settings.geminiModel
        val modelId = settings.geminiModel

        pendingCount.incrementAndGet()
        bgExecutor.execute {
            val keyframes = mutableListOf<Bitmap>()
            try {
                updateNotification(
                    appCtx,
                    if (useAi) "Gemini AI + GPU Pro Video" else "Arka Plan GPU Pro Video",
                    "Video renk, netlik ve dinamik aralık işleniyor...",
                    ongoing = true
                )

                if (useAi && apiKey.isNotEmpty()) {
                    val ret = MediaMetadataRetriever()
                    try {
                        ret.setDataSource(appCtx, uri)
                        val durMs = ret.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                        val t1 = (durMs * 250L).coerceAtLeast(0L) // ~%25 (us)
                        val t2 = (durMs * 700L).coerceAtLeast(0L) // ~%70 (us)
                        ret.getFrameAtTime(t1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { keyframes.add(it) }
                        if (durMs > 1500L) {
                            ret.getFrameAtTime(t2, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { keyframes.add(it) }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { ret.release() } catch (_: Exception) {}
                    }
                }

                val aiGrade = if (useAi && keyframes.isNotEmpty()) {
                    GeminiAiDirectorClient.analyzeVideoKeyframesForGrade(apiKey, modelId, keyframes, isFront)
                } else {
                    null
                }
                keyframes.forEach { try { it.recycle() } catch (_: Exception) {} }
                keyframes.clear()

                val grade = aiGrade ?: GeminiAiDirectorClient.defaultLocalVideoPreset(isFront)
                val actuallyUsedAi = (aiGrade != null)

                val tmpOut = ProVideoGpuEnhancer.enhanceVideoToTempFile(appCtx, uri, grade) ?: return@execute
                try {
                    var overwritten = false
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            appCtx.contentResolver.update(
                                uri,
                                ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 1) },
                                null,
                                null
                            )
                        }
                        appCtx.contentResolver.openOutputStream(uri, "wt")?.use { os ->
                            FileInputStream(tmpOut).use { fis -> fis.copyTo(os, 65536) }
                            os.flush()
                            overwritten = true
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            appCtx.contentResolver.update(
                                uri,
                                ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                                null,
                                null
                            )
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Video yerinde güncellenemedi, _PRO.mp4 kaydediliyor", e)
                    }

                    if (!overwritten) {
                        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        val cv = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, "S25U_VID_PRO_${ts}.mp4")
                            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
                            }
                        }
                        appCtx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)?.let { newUri ->
                            appCtx.contentResolver.openOutputStream(newUri)?.use { os ->
                                FileInputStream(tmpOut).use { fis -> fis.copyTo(os, 65536) }
                            }
                        }
                    }

                    Log.i(TAG, "Arka plan Pro video tamamlandı (AI=$actuallyUsedAi, note=${grade.note})")
                    onCompleted(actuallyUsedAi, grade.note)
                } finally {
                    try { tmpOut.delete() } catch (_: Exception) {}
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Arka plan video işleme hatası (orijinal korundu)", t)
            } finally {
                keyframes.forEach { try { it.recycle() } catch (_: Exception) {} }
                pendingCount.decrementAndGet().coerceAtLeast(0)
                clearNotificationIfIdle(appCtx)
            }
        }
    }
}
