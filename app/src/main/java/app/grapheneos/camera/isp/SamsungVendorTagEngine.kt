package app.grapheneos.camera.isp

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.util.Log
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import java.util.concurrent.ConcurrentHashMap

/**
 * FAZ 28: Tip-Güvenli Samsung ProVisual & Qualcomm CamX Vendor Tag Keşif ve Enjeksiyon Motoru.
 * - Sadece cihazın HAL'ı tarafından `availableCaptureRequestKeys` içinde gerçekten ilan edilen
 *   anahtarları kullanır -> farklı One UI sürümlerinde veya rootsuz cihazlarda ASLA çökmez!
 */
@SuppressLint("UnsafeOptInUsageError")
object SamsungVendorTagEngine {
    private const val TAG = "VendorTagEngineFaz28"

    data class DiscoveredVendorKeys(
        val samsungLiveHdr: CaptureRequest.Key<*>? = null,
        val samsungMfnrOrDynamicShot: CaptureRequest.Key<*>? = null,
        val samsungShootingMode: CaptureRequest.Key<*>? = null,
        val qcomMctf3dnr: CaptureRequest.Key<*>? = null,
        val qcomSharpness: CaptureRequest.Key<*>? = null,
        val allMatchedNames: List<String> = emptyList()
    ) {
        val count: Int get() = allMatchedNames.size
    }

    private val cache = ConcurrentHashMap<String, DiscoveredVendorKeys>()

    fun inspectSupportedVendorKeys(chars: CameraCharacteristics): List<String> {
        return discoverFromCharacteristics(chars).allMatchedNames
    }

    fun getKeysForCamera(context: Context, cameraId: String): DiscoveredVendorKeys {
        cache[cameraId]?.let { return it }
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val chars = cm.getCameraCharacteristics(cameraId)
            val discovered = discoverFromCharacteristics(chars)
            cache[cameraId] = discovered
            discovered
        } catch (_: Exception) {
            DiscoveredVendorKeys()
        }
    }

    fun getKeysForLensFacing(context: Context, lensFacingCamera2: Int, physicalId: String? = null): DiscoveredVendorKeys {
        if (physicalId != null) {
            return getKeysForCamera(context, physicalId)
        }
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val targetId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == lensFacingCamera2
            } ?: return DiscoveredVendorKeys()
            getKeysForCamera(context, targetId)
        } catch (_: Exception) {
            DiscoveredVendorKeys()
        }
    }

    private fun discoverFromCharacteristics(chars: CameraCharacteristics): DiscoveredVendorKeys {
        val avail = try {
            chars.availableCaptureRequestKeys
        } catch (_: Exception) {
            null
        } ?: return DiscoveredVendorKeys()

        var liveHdr: CaptureRequest.Key<*>? = null
        var mfnr: CaptureRequest.Key<*>? = null
        var shootingMode: CaptureRequest.Key<*>? = null
        var mctf: CaptureRequest.Key<*>? = null
        var sharpness: CaptureRequest.Key<*>? = null
        val matched = mutableListOf<String>()

        for (key in avail) {
            val name = key.name
            val low = name.lowercase()
            when {
                liveHdr == null && (low == "samsung.android.control.livehdrlevel" ||
                    low == "samsung.android.control.livehdrmode" ||
                    (low.contains("samsung") && low.contains("livehdr"))) -> {
                    liveHdr = key
                    matched.add(name)
                }
                mfnr == null && ((low.contains("samsung") && (low.contains("dynamicshot") || low.contains("multiframe"))) ||
                    (low.contains("org.quic.camera") && low.contains("mfnr"))) -> {
                    mfnr = key
                    matched.add(name)
                }
                shootingMode == null && (low == "samsung.android.control.shootingmode") -> {
                    shootingMode = key
                    matched.add(name)
                }
                mctf == null && (low.contains("mctf") ||
                    (low.contains("qcamera3") && low.contains("temporal") && low.contains("nr"))) -> {
                    mctf = key
                    matched.add(name)
                }
                sharpness == null && (low == "org.codeaurora.qcamera3.sharpness.strength" ||
                    low == "samsung.android.control.sharpness") -> {
                    sharpness = key
                    matched.add(name)
                }
            }
        }
        return DiscoveredVendorKeys(
            samsungLiveHdr = liveHdr,
            samsungMfnrOrDynamicShot = mfnr,
            samsungShootingMode = shootingMode,
            qcomMctf3dnr = mctf,
            qcomSharpness = sharpness,
            allMatchedNames = matched
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun setIntKeySafe(builder: CaptureRequest.Builder, key: CaptureRequest.Key<*>?, value: Int) {
        if (key == null) return
        try {
            builder.set(key as CaptureRequest.Key<Int>, value)
        } catch (_: Throwable) {
            try {
                builder.set(key as CaptureRequest.Key<Byte>, value.toByte())
            } catch (_: Throwable) {}
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> setIntKeyInteropSafe(ext: Camera2Interop.Extender<T>, key: CaptureRequest.Key<*>?, value: Int) {
        if (key == null) return
        try {
            ext.setCaptureRequestOption(key as CaptureRequest.Key<Int>, value)
        } catch (_: Throwable) {
            try {
                ext.setCaptureRequestOption(key as CaptureRequest.Key<Byte>, value.toByte())
            } catch (_: Throwable) {}
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun setIntKeyOptionsSafe(opts: CaptureRequestOptions.Builder, key: CaptureRequest.Key<*>?, value: Int) {
        if (key == null) return
        try {
            opts.setCaptureRequestOption(key as CaptureRequest.Key<Int>, value)
        } catch (_: Throwable) {
            try {
                opts.setCaptureRequestOption(key as CaptureRequest.Key<Byte>, value.toByte())
            } catch (_: Throwable) {}
        }
    }

    fun applyToCamera2Builder(
        context: Context,
        settings: CameraSettingsStore,
        cameraId: String,
        builder: CaptureRequest.Builder,
        isVideo: Boolean,
        isNight: Boolean
    ) {
        if (!settings.rootVendorTagInjection) return
        val keys = getKeysForCamera(context, cameraId)
        if (keys.count == 0) return
        try {
            setIntKeySafe(builder, keys.samsungLiveHdr, 1)
            if (isVideo || isNight) {
                setIntKeySafe(builder, keys.qcomMctf3dnr, 1)
            }
            setIntKeySafe(builder, keys.samsungMfnrOrDynamicShot, 1)
        } catch (e: Exception) {
            Log.w(TAG, "Camera2 vendor tag enjeksiyonu atlandı", e)
        }
    }

    fun <T> applyToCameraXExtender(
        context: Context,
        settings: CameraSettingsStore,
        lensFacingCamera2: Int,
        physicalId: String?,
        ext: Camera2Interop.Extender<T>,
        isVideo: Boolean
    ) {
        if (!settings.rootVendorTagInjection) return
        val keys = getKeysForLensFacing(context, lensFacingCamera2, physicalId)
        if (keys.count == 0) return
        try {
            setIntKeyInteropSafe(ext, keys.samsungLiveHdr, 1)
            if (isVideo) {
                setIntKeyInteropSafe(ext, keys.qcomMctf3dnr, 1)
            }
        } catch (e: Exception) {
            Log.w(TAG, "CameraX vendor tag enjeksiyonu atlandı", e)
        }
    }

    fun applyToVideoControlOptions(
        context: Context,
        settings: CameraSettingsStore,
        lensFacingCamera2: Int,
        opts: CaptureRequestOptions.Builder
    ) {
        if (!settings.rootVendorTagInjection) return
        val keys = getKeysForLensFacing(context, lensFacingCamera2, null)
        if (keys.count == 0) return
        try {
            setIntKeyOptionsSafe(opts, keys.qcomMctf3dnr, 1)
            setIntKeyOptionsSafe(opts, keys.samsungLiveHdr, 1)
        } catch (_: Exception) {}
    }
}
