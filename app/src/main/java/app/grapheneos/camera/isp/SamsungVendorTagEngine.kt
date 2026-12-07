package app.grapheneos.camera.isp

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Log
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import java.util.concurrent.ConcurrentHashMap

/**
 * FAZ 29: Tip-Güvenli Samsung ProVisual & Qualcomm CamX `sessionParameters` MCTF 3DNR Enjeksiyon Motoru.
 * - `CameraCharacteristics.availableSessionKeys` ve `availableCaptureRequestKeys` listelerini tarar;
 *   `org.codeaurora.qcamera3.sessionParameters.enableMCTFwithReferenceFrame` anahtarını gerçek
 *   `SessionConfiguration.setSessionParameters(CaptureRequest)` paketine yerleştirir!
 */
@SuppressLint("UnsafeOptInUsageError")
object SamsungVendorTagEngine {
    private const val TAG = "VendorTagEngineFaz35"

    data class DiscoveredVendorKeys(
        val samsungLiveHdr: CaptureRequest.Key<*>? = null,
        val samsungMfnrOrDynamicShot: CaptureRequest.Key<*>? = null,
        val samsungShootingMode: CaptureRequest.Key<*>? = null,
        val samsungNightOrAiIsp: CaptureRequest.Key<*>? = null,
        val qcomMctf3dnr: CaptureRequest.Key<*>? = null,
        val qcomSharpness: CaptureRequest.Key<*>? = null,
        val sessionParameterKeys: List<CaptureRequest.Key<*>> = emptyList(),
        val allMatchedNames: List<String> = emptyList()
    ) {
        val count: Int get() = allMatchedNames.size
    }

    private val cache = ConcurrentHashMap<String, DiscoveredVendorKeys>()

    fun inspectSupportedVendorKeys(chars: CameraCharacteristics): List<String> {
        return discoverFromCharacteristics(chars).allMatchedNames
    }

    fun inspectSupportedSessionKeys(chars: CameraCharacteristics): List<String> {
        return discoverFromCharacteristics(chars).sessionParameterKeys.map { it.name }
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
        val reqKeys = try {
            chars.availableCaptureRequestKeys
        } catch (_: Exception) {
            null
        } ?: emptyList()

        val sessKeys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                chars.availableSessionKeys ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }

        val combined = LinkedHashMap<String, CaptureRequest.Key<*>>()
        for (k in sessKeys) combined[k.name] = k
        for (k in reqKeys) combined.putIfAbsent(k.name, k)

        val sessionKeyNames = sessKeys.map { it.name }.toSet()

        var liveHdr: CaptureRequest.Key<*>? = null
        var mfnr: CaptureRequest.Key<*>? = null
        var shootingMode: CaptureRequest.Key<*>? = null
        var nightOrAiIsp: CaptureRequest.Key<*>? = null
        var mctf: CaptureRequest.Key<*>? = null
        var sharpness: CaptureRequest.Key<*>? = null
        val matched = mutableListOf<String>()
        val matchedSessionKeys = mutableListOf<CaptureRequest.Key<*>>()

        for ((name, key) in combined) {
            val low = name.lowercase()
            val isSessionKey = sessionKeyNames.contains(name) || low.contains(".sessionparameters.")
            var used = false

            when {
                liveHdr == null && (low == "samsung.android.control.livehdrlevel" ||
                    low == "samsung.android.control.livehdrmode" ||
                    (low.contains("samsung") && low.contains("livehdr"))) -> {
                    liveHdr = key
                    used = true
                }
                mfnr == null && ((low.contains("samsung") && (low.contains("dynamicshot") || low.contains("multiframe"))) ||
                    (low.contains("org.quic.camera") && low.contains("mfnr"))) -> {
                    mfnr = key
                    used = true
                }
                shootingMode == null && (low == "samsung.android.control.shootingmode") -> {
                    shootingMode = key
                    used = true
                }
                nightOrAiIsp == null && (low.contains("samsung") &&
                    (low.contains("supernight") || low.contains("nightmode") || low.contains("aiisp") || low.contains("provisual"))) -> {
                    nightOrAiIsp = key
                    used = true
                }
                mctf == null && (low.contains("mctf") ||
                    (low.contains("qcamera3") && low.contains("temporal") && low.contains("nr"))) -> {
                    mctf = key
                    used = true
                }
                sharpness == null && (low == "org.codeaurora.qcamera3.sharpness.strength" ||
                    low == "samsung.android.control.sharpness") -> {
                    sharpness = key
                    used = true
                }
            }

            if (used) {
                matched.add(name)
                if (isSessionKey) {
                    matchedSessionKeys.add(key)
                }
            }
        }

        return DiscoveredVendorKeys(
            samsungLiveHdr = liveHdr,
            samsungMfnrOrDynamicShot = mfnr,
            samsungShootingMode = shootingMode,
            samsungNightOrAiIsp = nightOrAiIsp,
            qcomMctf3dnr = mctf,
            qcomSharpness = sharpness,
            sessionParameterKeys = matchedSessionKeys,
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

    /**
     * FAZ 29: `SessionConfiguration.setSessionParameters(CaptureRequest)` için oturum düzeyinde
     * Qualcomm `enableMCTFwithReferenceFrame = 1` ve Samsung oturum anahtarlarını oluşturur!
     */
    fun buildSessionParameters(
        context: Context,
        settings: CameraSettingsStore,
        device: CameraDevice,
        cameraId: String,
        isVideo: Boolean,
        isNight: Boolean
    ): CaptureRequest? {
        if (!settings.rootVendorTagInjection) return null
        val keys = getKeysForCamera(context, cameraId)
        if (keys.sessionParameterKeys.isEmpty() && keys.qcomMctf3dnr == null && keys.samsungShootingMode == null) return null

        return try {
            val template = if (isVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val reqBuilder = device.createCaptureRequest(template)
            for (sKey in keys.sessionParameterKeys) {
                setIntKeySafe(reqBuilder, sKey, 1)
            }
            setIntKeySafe(reqBuilder, keys.qcomMctf3dnr, 1)
            // FAZ 35: Samsung AI ISP ShootingMode Sinyali (1 = Photo/Auto, 3 = Video, 16 = Night)
            val shootVal = when {
                isVideo -> 3
                isNight -> 16
                else -> 1
            }
            setIntKeySafe(reqBuilder, keys.samsungShootingMode, shootVal)
            if (isNight) {
                setIntKeySafe(reqBuilder, keys.samsungNightOrAiIsp, 1)
            }
            if (isNight || isVideo) {
                setIntKeySafe(reqBuilder, keys.samsungLiveHdr, 1)
            }
            reqBuilder.build()
        } catch (e: Exception) {
            Log.w(TAG, "SessionParameters oluşturma atlandı", e)
            null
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
            val shootVal = when {
                isVideo -> 3
                isNight -> 16
                else -> 1
            }
            setIntKeySafe(builder, keys.samsungShootingMode, shootVal)
            setIntKeySafe(builder, keys.samsungLiveHdr, 1)
            setIntKeySafe(builder, keys.qcomMctf3dnr, 1)
            setIntKeySafe(builder, keys.samsungMfnrOrDynamicShot, 1)
            if (isNight) {
                setIntKeySafe(builder, keys.samsungNightOrAiIsp, 1)
            }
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
        isVideo: Boolean,
        isNight: Boolean = false
    ) {
        if (!settings.rootVendorTagInjection) return
        val keys = getKeysForLensFacing(context, lensFacingCamera2, physicalId)
        if (keys.count == 0) return
        try {
            val shootVal = when {
                isVideo -> 3
                isNight -> 16
                else -> 1
            }
            setIntKeyInteropSafe(ext, keys.samsungShootingMode, shootVal)
            setIntKeyInteropSafe(ext, keys.samsungLiveHdr, 1)
            // CameraX `Preview.Builder` üzerinden `SessionConfiguration.setSessionParameters` içine
            // `enableMCTFwithReferenceFrame = 1` + Samsung AI ISP sinyali aktarılır!
            setIntKeyInteropSafe(ext, keys.qcomMctf3dnr, 1)
            for (sKey in keys.sessionParameterKeys) {
                setIntKeyInteropSafe(ext, sKey, 1)
            }
            setIntKeyInteropSafe(ext, keys.samsungMfnrOrDynamicShot, 1)
            if (isNight) {
                setIntKeyInteropSafe(ext, keys.samsungNightOrAiIsp, 1)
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
            setIntKeyOptionsSafe(opts, keys.samsungShootingMode, 3)
            setIntKeyOptionsSafe(opts, keys.qcomMctf3dnr, 1)
            setIntKeyOptionsSafe(opts, keys.samsungLiveHdr, 1)
            setIntKeyOptionsSafe(opts, keys.samsungMfnrOrDynamicShot, 1)
        } catch (_: Exception) {}
    }
}
