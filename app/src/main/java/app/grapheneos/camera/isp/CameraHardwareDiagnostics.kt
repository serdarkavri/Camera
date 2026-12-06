package app.grapheneos.camera.isp

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Log
import android.util.Size

data class RawSensorProfile(
    val cameraId: String,
    val isPhysicalSubCamera: Boolean,
    val lensFacing: String,
    val focalLengthsMm: List<Float>,
    val sensorPixelArraySize: Size?,
    val supportsRawSensor: Boolean,
    val rawOutputSizes: List<Size>,
    val colorFilterArrangement: String,
    val cfaCode: Int,
    val whiteLevel: Int,
    val blackLevelPattern: IntArray,
    val colorCorrectionTransform: FloatArray?
) {
    fun bestRawSize(): Size? = rawOutputSizes.maxByOrNull { it.width * it.height }
}

class CameraHardwareDiagnostics(private val context: Context) {

    companion object {
        private const val TAG = "S25U_ISP_Diagnostics"
    }

    fun analyzeAllCameras(): List<RawSensorProfile> {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val profiles = mutableListOf<RawSensorProfile>()
        val inspectedIds = mutableSetOf<String>()

        try {
            for (logicalId in cameraManager.cameraIdList) {
                if (inspectedIds.add(logicalId)) {
                    val chars = cameraManager.getCameraCharacteristics(logicalId)
                    profiles.add(extractProfile(logicalId, isPhysical = false, chars))

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        for (physicalId in chars.physicalCameraIds) {
                            if (inspectedIds.add(physicalId)) {
                                val physChars = cameraManager.getCameraCharacteristics(physicalId)
                                profiles.add(extractProfile(physicalId, isPhysical = true, physChars))
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Kamera donanim analizi sirasinda hata olustu", e)
        }

        return profiles
    }

    fun getPrimaryBackRawProfile(): RawSensorProfile? {
        val all = analyzeAllCameras()
        return all.firstOrNull { it.lensFacing == "BACK" && !it.isPhysicalSubCamera && it.supportsRawSensor }
            ?: all.firstOrNull { it.lensFacing == "BACK" && it.supportsRawSensor }
    }

    private fun extractProfile(
        cameraId: String,
        isPhysical: Boolean,
        chars: CameraCharacteristics
    ): RawSensorProfile {
        val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> "BACK"
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }

        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.toList() ?: emptyList()

        val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?: IntArray(0)
        val hasRawCapability = capabilities.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW
        )

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = if (hasRawCapability && map != null) {
            map.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList() ?: emptyList()
        } else {
            emptyList()
        }

        val cfaInt = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: -1
        val cfaName = when (cfaInt) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB -> "RGB"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO -> "MONO"
            else -> "UNKNOWN ($cfaInt)"
        }

        val whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023

        val blackLevelObj = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val blackLevels = IntArray(4) { 64 }
        if (blackLevelObj != null) {
            blackLevelObj.copyTo(blackLevels, 0)
        }

        val colorTransform = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        val ccmFloats = colorTransform?.let { matrix ->
            FloatArray(9) { idx ->
                val row = idx / 3
                val col = idx % 3
                matrix.getElement(col, row).toFloat()
            }
        }

        val pixelArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)

        return RawSensorProfile(
            cameraId = cameraId,
            isPhysicalSubCamera = isPhysical,
            lensFacing = facing,
            focalLengthsMm = focalLengths,
            sensorPixelArraySize = pixelArraySize,
            supportsRawSensor = hasRawCapability && rawSizes.isNotEmpty(),
            rawOutputSizes = rawSizes,
            colorFilterArrangement = cfaName,
            cfaCode = cfaInt,
            whiteLevel = whiteLevel,
            blackLevelPattern = blackLevels,
            colorCorrectionTransform = ccmFloats
        )
    }
}
