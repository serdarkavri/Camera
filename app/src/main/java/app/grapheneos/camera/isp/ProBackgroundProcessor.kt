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
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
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

    private fun notifyMediaUpdated(appCtx: Context, uri: Uri) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
                }
                try { appCtx.contentResolver.update(uri, cv, null, null) } catch (_: Exception) {}
            }
            appCtx.contentResolver.notifyChange(uri, null)
            var filePath: String? = null
            appCtx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    filePath = c.getString(0)
                }
            }
            if (!filePath.isNullOrBlank()) {
                MediaScannerConnection.scanFile(appCtx, arrayOf(filePath), null, null)
            }
        } catch (_: Throwable) {}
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
        if (!settings.isBackgroundEnhanceActive() || !RustComputationalBridge.isNativeReady) return
        val appCtx = context.applicationContext
        val useAi = settings.geminiAiEnhanceEnabled && settings.hasGeminiApiKey()
        val apiKey = if (useAi) settings.getGeminiApiKey() else ""
        val modelId = settings.geminiModel
        val jpegQ = settings.jpegQuality.coerceIn(98, 99)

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

                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(origBytes, 0, origBytes.size, boundsOpts)
                val totalPx = boundsOpts.outWidth.toLong() * boundsOpts.outHeight.toLong()
                if (totalPx > 52_000_000L) {
                    Log.i(TAG, "Ultra yüksek çözünürlük (${boundsOpts.outWidth}x${boundsOpts.outHeight}) OOM koruması nedeniyle saf korunuyor")
                    onCompleted(false, "${(totalPx / 1_000_000L)}MP Orijinal Korundu")
                    return@execute
                }

                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                bmp = BitmapFactory.decodeByteArray(origBytes, 0, origBytes.size, opts) ?: return@execute

                // EXIF yönlendirmesini (döndürme + yatay/dikey aynalama) piksele kayıpsız (filter=false) uygula
                val rotDeg = when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270f
                    else -> 0f
                }
                val flipH = (orientation == ExifInterface.ORIENTATION_FLIP_HORIZONTAL ||
                    orientation == ExifInterface.ORIENTATION_FLIP_VERTICAL ||
                    orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                    orientation == ExifInterface.ORIENTATION_TRANSVERSE)
                if (rotDeg != 0f || flipH) {
                    val m = Matrix().apply {
                        if (flipH) postScale(-1f, 1f, bmp.width / 2f, bmp.height / 2f)
                        if (rotDeg != 0f) postRotate(rotDeg)
                    }
                    val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false)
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

                val rawD = aiDirectives ?: GeminiAiDirectorClient.analyzeLocalPhotoSceneDirectives(
                    bmp = bmp,
                    isFront = isFront,
                    isNight = isNight,
                    isPortrait = isPortrait
                )
                val d = if (isPortrait) {
                    rawD.copy(
                        deconvStrength = rawD.deconvStrength.coerceAtMost(0.32f),
                        microClarity = rawD.microClarity.coerceAtMost(0.14f)
                    )
                } else {
                    rawD
                }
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
                val outBytes = preserveExifMetadata(
                    appCtx = appCtx,
                    origJpeg = origBytes,
                    newJpeg = baos.toByteArray(),
                    stripPrivacy = settings.stripExifPrivacy,
                    proNote = if (actuallyUsedAi) "GeminiAI:${d.note}" else "RustPro:${d.note}"
                )

                // Atomik MediaStore güncellemesi:
                // 1) Önce doğrudan "wt" ile yaz (yayınlanmış öğede IS_PENDING=1 Android 11+ üzerinde hata fırlatabildiği için!)
                // 2) Başarısız olursa IS_PENDING=1 -> "wt" -> IS_PENDING=0 dene
                // 3) O da engellenirse yeni _PRO kaydı açıp M3eLaunchGuard.lastCapturedUri'yi güncelle!
                var finalUri: Uri = uri
                var overwritten = false
                try {
                    appCtx.contentResolver.openOutputStream(uri, "wt")?.use { os ->
                        os.write(outBytes)
                        os.flush()
                        overwritten = true
                    }
                } catch (_: Exception) {}

                if (!overwritten) {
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
                }

                if (!overwritten) {
                    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "S25U_PRO_${ts}.jpg")
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                    }
                    appCtx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)?.let { newUri ->
                        appCtx.contentResolver.openOutputStream(newUri)?.use { os ->
                            os.write(outBytes)
                            os.flush()
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            appCtx.contentResolver.update(
                                newUri,
                                ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                                null,
                                null
                            )
                        }
                        finalUri = newUri
                    }
                }

                if (M3eLaunchGuard.lastCapturedUri == uri) {
                    M3eLaunchGuard.lastCapturedUri = finalUri
                }
                notifyMediaUpdated(appCtx, finalUri)

                val summaryText = if (useAi && !actuallyUsedAi) {
                    "${d.note} (AI çevrimdışı -> Yerel Pro)"
                } else {
                    d.note
                }
                Log.i(TAG, "Arka plan Pro fotoğraf tamamlandı (AI=$actuallyUsedAi, uri=$finalUri, note=$summaryText)")
                onCompleted(actuallyUsedAi, summaryText)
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
        if (!settings.isBackgroundEnhanceActive()) return
        val appCtx = context.applicationContext
        val useAi = settings.geminiAiEnhanceEnabled && settings.hasGeminiApiKey()
        val apiKey = if (useAi) settings.getGeminiApiKey() else ""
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

                // Hem AI hem Yerel Sahne-Uyarlamalı Pro Video için anahtar kare çıkar
                val ret = MediaMetadataRetriever()
                try {
                    ret.setDataSource(appCtx, uri)
                    val durMs = ret.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    val t1 = (durMs * 250L).coerceAtLeast(0L)
                    val t2 = (durMs * 700L).coerceAtLeast(0L)
                    ret.getFrameAtTime(t1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { keyframes.add(it) }
                    if (useAi && durMs > 1500L) {
                        ret.getFrameAtTime(t2, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { keyframes.add(it) }
                    }
                } catch (_: Exception) {
                } finally {
                    try { ret.release() } catch (_: Exception) {}
                }

                val aiGrade = if (useAi && apiKey.isNotEmpty() && keyframes.isNotEmpty()) {
                    GeminiAiDirectorClient.analyzeVideoKeyframesForGrade(apiKey, modelId, keyframes, isFront)
                } else {
                    null
                }
                val grade = aiGrade ?: GeminiAiDirectorClient.analyzeLocalVideoKeyframesForGrade(keyframes, isFront)
                val actuallyUsedAi = (aiGrade != null)
                keyframes.forEach { try { it.recycle() } catch (_: Exception) {} }
                keyframes.clear()

                when (val res = ProVideoGpuEnhancer.enhanceVideoWithStatus(appCtx, uri, grade)) {
                    is ProVideoGpuEnhancer.VideoEnhanceResult.SkippedHdr10Bit -> {
                        Log.i(TAG, "10-bit HLG HDR video kayıpsız korundu.")
                        onCompleted(false, "10-bit HLG HDR Kayıpsız Korundu")
                        return@execute
                    }
                    is ProVideoGpuEnhancer.VideoEnhanceResult.SkippedTooLong -> {
                        onCompleted(false, ">90sn Orijinal Korundu")
                        return@execute
                    }
                    is ProVideoGpuEnhancer.VideoEnhanceResult.Failed -> {
                        onCompleted(false, "Orijinal Video Korundu")
                        return@execute
                    }
                    is ProVideoGpuEnhancer.VideoEnhanceResult.Success -> {
                        val tmpOut = res.file
                        val hdrTag = if (res.wasHdr10) " 10-bit HDR" else ""
                        try {
                            var finalUri: Uri = uri
                            var overwritten = false
                            try {
                                appCtx.contentResolver.openOutputStream(uri, "wt")?.use { os ->
                                    FileInputStream(tmpOut).use { fis -> fis.copyTo(os, 65536) }
                                    os.flush()
                                    overwritten = true
                                }
                            } catch (_: Exception) {}

                            if (!overwritten) {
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
                            }

                            if (!overwritten) {
                                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                val cv = ContentValues().apply {
                                    put(MediaStore.MediaColumns.DISPLAY_NAME, "S25U_VID_PRO_${ts}.mp4")
                                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                        put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
                                        put(MediaStore.Video.Media.IS_PENDING, 1)
                                    }
                                }
                                appCtx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)?.let { newUri ->
                                    appCtx.contentResolver.openOutputStream(newUri)?.use { os ->
                                        FileInputStream(tmpOut).use { fis -> fis.copyTo(os, 65536) }
                                        os.flush()
                                    }
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                        appCtx.contentResolver.update(
                                            newUri,
                                            ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                                            null,
                                            null
                                        )
                                    }
                                    finalUri = newUri
                                }
                            }

                            if (M3eLaunchGuard.lastCapturedUri == uri) {
                                M3eLaunchGuard.lastCapturedUri = finalUri
                            }
                            notifyMediaUpdated(appCtx, finalUri)

                            val summaryText = if (useAi && !actuallyUsedAi) {
                                "${grade.note}$hdrTag (AI çevrimdışı -> Yerel Pro)"
                            } else {
                                "${grade.note}$hdrTag"
                            }
                            Log.i(TAG, "Arka plan Pro video tamamlandı (AI=$actuallyUsedAi, uri=$finalUri, note=$summaryText)")
                            onCompleted(actuallyUsedAi, summaryText)
                        } finally {
                            try { tmpOut.delete() } catch (_: Exception) {}
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Arka plan video işleme hatası (orijinal korundu)", t)
                onCompleted(false, "Orijinal Video Korundu")
            } finally {
                keyframes.forEach { try { it.recycle() } catch (_: Exception) {} }
                pendingCount.decrementAndGet().coerceAtLeast(0)
                clearNotificationIfIdle(appCtx)
            }
        }
    }

    private fun preserveExifMetadata(
        appCtx: Context,
        origJpeg: ByteArray,
        newJpeg: ByteArray,
        stripPrivacy: Boolean,
        proNote: String
    ): ByteArray {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return newJpeg
        val tmpFile = File(appCtx.cacheDir, "pro_bg_exif_${System.nanoTime()}.jpg")
        return try {
            val srcExif = ExifInterface(ByteArrayInputStream(origJpeg))
            tmpFile.writeBytes(newJpeg)
            val dstExif = ExifInterface(tmpFile.absolutePath)
            @Suppress("DEPRECATION")
            val tagsToCopy = mutableListOf(
                ExifInterface.TAG_MAKE,
                ExifInterface.TAG_MODEL,
                ExifInterface.TAG_DATETIME,
                ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_DATETIME_DIGITIZED,
                ExifInterface.TAG_SUBSEC_TIME,
                ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
                ExifInterface.TAG_EXPOSURE_TIME,
                ExifInterface.TAG_F_NUMBER,
                ExifInterface.TAG_APERTURE_VALUE,
                ExifInterface.TAG_SHUTTER_SPEED_VALUE,
                ExifInterface.TAG_ISO_SPEED_RATINGS,
                ExifInterface.TAG_FOCAL_LENGTH,
                ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                ExifInterface.TAG_WHITE_BALANCE,
                ExifInterface.TAG_FLASH,
                ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
                ExifInterface.TAG_METERING_MODE,
                ExifInterface.TAG_COLOR_SPACE
            )
            if (!stripPrivacy) {
                tagsToCopy.addAll(
                    listOf(
                        ExifInterface.TAG_GPS_LATITUDE,
                        ExifInterface.TAG_GPS_LATITUDE_REF,
                        ExifInterface.TAG_GPS_LONGITUDE,
                        ExifInterface.TAG_GPS_LONGITUDE_REF,
                        ExifInterface.TAG_GPS_ALTITUDE,
                        ExifInterface.TAG_GPS_ALTITUDE_REF,
                        ExifInterface.TAG_GPS_TIMESTAMP,
                        ExifInterface.TAG_GPS_DATESTAMP
                    )
                )
            }
            for (tag in tagsToCopy) {
                srcExif.getAttribute(tag)?.let { valStr ->
                    if (valStr.isNotEmpty()) dstExif.setAttribute(tag, valStr)
                }
            }
            val prevDesc = srcExif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)
            val mergedDesc = if (!prevDesc.isNullOrBlank()) "$prevDesc | $proNote" else proNote
            dstExif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, mergedDesc)
            dstExif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            dstExif.saveAttributes()
            tmpFile.readBytes()
        } catch (e: Exception) {
            Log.w(TAG, "Arka plan EXIF koruma atlandı", e)
            newJpeg
        } finally {
            try { tmpFile.delete() } catch (_: Exception) {}
        }
    }
}
