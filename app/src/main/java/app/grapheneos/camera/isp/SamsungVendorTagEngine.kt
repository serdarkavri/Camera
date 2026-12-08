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
 * FAZ 42.2: Tip-Güvenli Samsung ProVisual ISP / NPU & Qualcomm CamX Vendor Tag Enjeksiyon Motoru.
 * - Normal fotoğrafta tüm Samsung LiveHDR, DynamicShot/SWMFNR, SuperResolution, AI-ISP ve
 *   CamX `enableMCTFwithReferenceFrame` anahtarlarını eksiksiz toplar ve uygular.
 * - Video modunda sabit kare `dynamicShot` anahtarını hariç tutarak VDIS/EIS sabitlemesinin bozulmasını önler.
 */
@SuppressLint("UnsafeOptInUsageError")
object SamsungVendorTagEngine {
    private const val TAG = "VendorTagEngineFaz42"

    data class DiscoveredVendorKeys(
        val samsungLiveHdrKeys: List<CaptureRequest.Key<*>> = emptyList(),
        val samsungMfnrKeys: List<CaptureRequest.Key<*>> = emptyList(),
        val samsungShootingMode: CaptureRequest.Key<*>? = null,
        val samsungNightOrAiIspKeys: List<CaptureRequest.Key<*>> = emptyList(),
        val samsungSuperResKeys: List<CaptureRequest.Key<*>> = emptyList(),
        val qcomMctf3dnrKeys: List<CaptureRequest.Key<*>> = emptyList(),
        val sessionParameterKeys: List<CaptureRequest.Key<*>> = emptyList(),
        val allMatchedNames: List<String> = emptyList()
    ) {
        val count: Int get() = allMatchedNames.size
    }

    private val cache = ConcurrentHashMap<String, DiscoveredVendorKeys>()

    fun inspectSupportedVendorKeys(chars: CameraCharacteristics): List<String> =
        discoverFromCharacteristics(chars).allMatchedNames

    fun inspectSupportedSessionKeys(chars: CameraCharacteristics): List<String> =
        discoverFromCharacteristics(chars).sessionParameterKeys.map { it.name }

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

        val liveHdrList = mutableListOf<CaptureRequest.Key<*>>()
        val mfnrList = mutableListOf<CaptureRequest.Key<*>>()
        var shootingMode: CaptureRequest.Key<*>? = null
        val aiIspList = mutableListOf<CaptureRequest.Key<*>>()
        val superResList = mutableListOf<CaptureRequest.Key<*>>()
        val mctfList = mutableListOf<CaptureRequest.Key<*>>()
        val matched = mutableListOf<String>()
        val matchedSessionKeys = mutableListOf<CaptureRequest.Key<*>>()

        for ((name, key) in combined) {
            val low = name.lowercase()
            val isSessionKey = sessionKeyNames.contains(name) || low.contains(".sessionparameters.")
            var used = false

            when {
                low == "samsung.android.control.livehdrlevel" ||
                    low == "samsung.android.control.livehdrmode" ||
                    (low.contains("samsung") && low.contains("livehdr")) -> {
                    liveHdrList.add(key)
                    used = true
                }
                (low.contains("samsung") && (low.contains("dynamicshot") || low.contains("multiframe") || low.contains("swmfnr"))) ||
                    (low.contains("org.quic.camera") && low.contains("mfnr")) -> {
                    mfnrList.add(key)
                    used = true
                }
                shootingMode == null && (low == "samsung.android.control.shootingmode") -> {
                    shootingMode = key
                    used = true
                }
                low.contains("samsung") &&
                    (low.contains("supernight") || low.contains("nightmode") || low.contains("aiisp") || low.contains("provisual")) -> {
                    aiIspList.add(key)
                    used = true
                }
                low.contains("samsung") && (low.contains("superresolution") || low.contains("remosaic")) -> {
                    superResList.add(key)
                    used = true
                }
                low.contains("mctf") ||
                    (low.contains("qcamera3") && low.contains("temporal") && low.contains("nr")) -> {
                    mctfList.add(key)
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
            samsungLiveHdrKeys = liveHdrList,
            samsungMfnrKeys = mfnrList,
            samsungShootingMode = shootingMode,
            samsungNightOrAiIspKeys = aiIspList,
            samsungSuperResKeys = superResList,
            qcomMctf3dnrKeys = mctfList,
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

    private fun isGeneralAiOrProVisualKey(key: CaptureRequest.Key<*>): Boolean {
        val low = key.name.lowercase()
        return low.contains("aiisp") || low.contains("provisual")
    }

    /**
     * `SessionConfiguration.setSessionParameters(CaptureRequest)` için oturum düzeyinde
     * Qualcomm `enableMCTFwithReferenceFrame = 1` ve Samsung ISP/NPU oturum anahtarlarını oluşturur.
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
        if (keys.sessionParameterKeys.isEmpty() && keys.qcomMctf3dnrKeys.isEmpty() && keys.samsungShootingMode == null) {
            return null
        }

        return try {
            val template = if (isVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val reqBuilder = device.createCaptureRequest(template)
            for (sKey in keys.sessionParameterKeys) {
                if (isVideo && keys.samsungMfnrKeys.contains(sKey)) continue
                setIntKeySafe(reqBuilder, sKey, 1)
            }
            for (mKey in keys.qcomMctf3dnrKeys) {
                setIntKeySafe(reqBuilder, mKey, 1)
            }
            val shootVal = when {
                isVideo -> 3
                isNight -> 16
                else -> 1
            }
            setIntKeySafe(reqBuilder, keys.samsungShootingMode, shootVal)
            for (aKey in keys.samsungNightOrAiIspKeys) {
                if (isNight || isGeneralAiOrProVisualKey(aKey)) {
                    setIntKeySafe(reqBuilder, aKey, 1)
                }
            }
            for (hKey in keys.samsungLiveHdrKeys) {
                setIntKeySafe(reqBuilder, hKey, 1)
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
            for (hKey in keys.samsungLiveHdrKeys) {
                setIntKeySafe(builder, hKey, 1)
            }
            for (mKey in keys.qcomMctf3dnrKeys) {
                setIntKeySafe(builder, mKey, 1)
            }
            if (!isVideo) {
                for (mfKey in keys.samsungMfnrKeys) {
                    setIntKeySafe(builder, mfKey, 1)
                }
            }
            for (aKey in keys.samsungNightOrAiIspKeys) {
                if (isNight || isGeneralAiOrProVisualKey(aKey)) {
                    setIntKeySafe(builder, aKey, 1)
                }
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
            for (hKey in keys.samsungLiveHdrKeys) {
                setIntKeyInteropSafe(ext, hKey, 1)
            }
            for (mKey in keys.qcomMctf3dnrKeys) {
                setIntKeyInteropSafe(ext, mKey, 1)
            }
            for (sKey in keys.sessionParameterKeys) {
                if (isVideo && keys.samsungMfnrKeys.contains(sKey)) continue
                setIntKeyInteropSafe(ext, sKey, 1)
            }
            if (!isVideo) {
                for (mfKey in keys.samsungMfnrKeys) {
                    setIntKeyInteropSafe(ext, mfKey, 1)
                }
            }
            for (aKey in keys.samsungNightOrAiIspKeys) {
                if (isNight || isGeneralAiOrProVisualKey(aKey)) {
                    setIntKeyInteropSafe(ext, aKey, 1)
                }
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
            for (mKey in keys.qcomMctf3dnrKeys) {
                setIntKeyOptionsSafe(opts, mKey, 1)
            }
            for (hKey in keys.samsungLiveHdrKeys) {
                setIntKeyOptionsSafe(opts, hKey, 1)
            }
            for (aKey in keys.samsungNightOrAiIspKeys) {
                if (isGeneralAiOrProVisualKey(aKey)) {
                    setIntKeyOptionsSafe(opts, aKey, 1)
                }
            }
            // NOT: Still `samsungMfnrKeys` (`dynamicshot`) Video modunda kasıtlı olarak gönderilmez -> VDIS/EIS akıcılığı korunur!
        } catch (_: Exception) {}
    }

    fun applyStillControlOptions(
        context: Context,
        settings: CameraSettingsStore,
        lensFacingCamera2: Int,
        physicalId: String?,
        opts: CaptureRequestOptions.Builder,
        isNight: Boolean = false
    ) {
        if (!settings.rootVendorTagInjection) return
        val keys = getKeysForLensFacing(context, lensFacingCamera2, physicalId)
        if (keys.count == 0) return
        try {
            setIntKeyOptionsSafe(opts, keys.samsungShootingMode, if (isNight) 16 else 1)
            for (hKey in keys.samsungLiveHdrKeys) {
                setIntKeyOptionsSafe(opts, hKey, 1)
            }
            for (mKey in keys.qcomMctf3dnrKeys) {
                setIntKeyOptionsSafe(opts, mKey, 1)
            }
            for (mfKey in keys.samsungMfnrKeys) {
                setIntKeyOptionsSafe(opts, mfKey, 1)
            }
            for (aKey in keys.samsungNightOrAiIspKeys) {
                if (isNight || isGeneralAiOrProVisualKey(aKey)) {
                    setIntKeyOptionsSafe(opts, aKey, 1)
                }
            }
        } catch (_: Exception) {}
    }
}
