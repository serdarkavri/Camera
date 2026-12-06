package app.grapheneos.camera.isp

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.media.Image
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidxc.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedRawCaptureResult(
    val jpegUri: Uri?,
    val dngUri: Uri?,
    val ispProcessingTimeMs: Double
)

/**
 * GrapheneOS gizlilik ilkelerine (sıfır ağ izni, GPS/cihaz parmak izi EXIF temizliği)
 * tam uyumlu şekilde işlenmiş JPEG ve isteğe bağlı ham DNG dosyalarını MediaStore'a yazar.
 */
class NaturalRawMediaSaver(private val context: Context) {

    companion object {
        private const val TAG = "NaturalRawMediaSaver"
        private const val RELATIVE_PATH = "DCIM/Camera"
    }

    fun saveProcessedJpeg(
        bitmap: Bitmap,
        sensorOrientationDegrees: Int,
        stripExifMetadata: Boolean = true
    ): Uri? {
        val rotatedBitmap = rotateBitmapIfNeeded(bitmap, sensorOrientationDegrees)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val displayName = "IMG_${timestamp}_RAWISP.jpg"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null

        try {
            val jpegStream = ByteArrayOutputStream()
            // Aşırı sıkıştırma artefaktlarını önlemek için %98 kalite
            rotatedBitmap.compress(Bitmap.CompressFormat.JPEG, 98, jpegStream)
            val jpegBytes = jpegStream.toByteArray()

            resolver.openOutputStream(uri)?.use { outStream ->
                outStream.write(jpegBytes)
                outStream.flush()
            }

            if (stripExifMetadata) {
                sanitizeExifOnUri(uri)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val publishValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, publishValues, null, null)
            }

            Log.i(TAG, "Natural RAW ISP JPEG kaydedildi: $displayName")
            return uri
        } catch (e: Exception) {
            Log.e(TAG, "JPEG kaydetme hatasi", e)
            resolver.delete(uri, null, null)
            return null
        } finally {
            if (rotatedBitmap !== bitmap) {
                rotatedBitmap.recycle()
            }
        }
    }

    fun saveRawDng(
        rawImage: Image,
        characteristics: CameraCharacteristics,
        captureResult: CaptureResult,
        orientationExif: Int
    ): Uri? {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val displayName = "RAW_${timestamp}.dng"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null

        try {
            DngCreator(characteristics, captureResult).use { dngCreator ->
                dngCreator.setOrientation(orientationExif)
                // Gizlilik: Konum (GPS) veya açıklama etiketi yazılmaz
                resolver.openOutputStream(uri)?.use { outStream ->
                    dngCreator.writeImage(outStream, rawImage)
                    outStream.flush()
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val publishValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, publishValues, null, null)
            }

            Log.i(TAG, "Adobe DNG kaydedildi: $displayName")
            return uri
        } catch (e: Exception) {
            Log.e(TAG, "DNG kaydetme hatasi", e)
            resolver.delete(uri, null, null)
            return null
        }
    }

    private fun rotateBitmapIfNeeded(source: Bitmap, degrees: Int): Bitmap {
        val normalized = ((degrees % 360) + 360) % 360
        if (normalized == 0) return source
        val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    /**
     * GrapheneOS gizlilik standardı: GPS, kamera seri numarası ve yazılım parmak izi
     * etiketlerini temizler, yalnızca yön (Orientation) bilgisini korur.
     */
    private fun sanitizeExifOnUri(uri: Uri) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                val orientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
                val sensitiveTags = listOf(
                    ExifInterface.TAG_GPS_LATITUDE,
                    ExifInterface.TAG_GPS_LONGITUDE,
                    ExifInterface.TAG_GPS_ALTITUDE,
                    ExifInterface.TAG_GPS_TIMESTAMP,
                    ExifInterface.TAG_GPS_DATESTAMP,
                    ExifInterface.TAG_MAKE,
                    ExifInterface.TAG_MODEL,
                    ExifInterface.TAG_SOFTWARE,
                    ExifInterface.TAG_BODY_SERIAL_NUMBER,
                    ExifInterface.TAG_LENS_SERIAL_NUMBER,
                    ExifInterface.TAG_USER_COMMENT
                )
                for (tag in sensitiveTags) {
                    exif.setAttribute(tag, null)
                }
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                exif.saveAttributes()
            }
        } catch (e: Exception) {
            Log.w(TAG, "EXIF temizleme uyarisi: ${e.message}")
        }
    }
}
