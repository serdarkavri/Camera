package app.grapheneos.camera.isp

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * FAZ 29: Çift Modlu (Rootlu + Rootsuz) Samsung S25 Ultra / Snapdragon 8 Elite Kamera Köprüsü.
 * - `app.grapheneos.camera.dev` (ve diğer varyantlar) için `/system/priv-app` systemless
 *   senkronizasyonu yaparak `android.permission.SYSTEM_CAMERA` ayrıcalığını açar.
 * - Rootsuz cihazlarda sıfır gecikme ile pas geçilir.
 */
object RootPrivilegedCameraBridge {
    private const val TAG = "RootCamBridgeFaz29"

    @Volatile
    var isProbeComplete: Boolean = false
        private set

    @Volatile
    var isRootGranted: Boolean = false
        private set

    @Volatile
    var isSystemCameraPrivileged: Boolean = false
        private set

    @Volatile
    var isRootModuleInstalled: Boolean = false
        private set

    @Volatile
    var isPrivAppApkStaged: Boolean = false
        private set

    @Volatile
    var rootBackendLabel: String = "Rootsuz Standart"
        private set

    private val probeStarted = AtomicBoolean(false)
    private val boostActive = AtomicBoolean(false)
    private val rootExecutor = Executors.newSingleThreadExecutor()

    fun isActive(settings: CameraSettingsStore): Boolean =
        isRootGranted && settings.rootProModeEnabled

    private fun hasSuBinary(): Boolean {
        val paths = arrayOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/magisk/magisk",
            "/data/adb/ap/bin/su"
        )
        return paths.any { File(it).exists() }
    }

    private fun runSuCommandBlocking(command: String, timeoutMs: Long = 2000L): Pair<Boolean, String> {
        var proc: java.lang.Process? = null
        return try {
            proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return false to "timeout"
            }
            val output = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText().trim() }
            (proc.exitValue() == 0) to output
        } catch (e: Exception) {
            false to (e.message ?: "err")
        } finally {
            try { proc?.destroy() } catch (_: Exception) {}
        }
    }

    fun initializeAsync(context: Context, settings: CameraSettingsStore, onReady: () -> Unit) {
        val appCtx = context.applicationContext
        isSystemCameraPrivileged = try {
            ContextCompat.checkSelfPermission(appCtx, "android.permission.SYSTEM_CAMERA") ==
                PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }

        if (!settings.rootProModeEnabled) {
            isProbeComplete = true
            isRootGranted = false
            rootBackendLabel = if (hasSuBinary()) "Root (Ayarlarda Kapalı)" else "Rootsuz Standart"
            onReady()
            return
        }

        if (!probeStarted.compareAndSet(false, true)) {
            onReady()
            return
        }

        rootExecutor.execute {
            try {
                val (ok, idOut) = runSuCommandBlocking("id", 1800L)
                val granted = ok && idOut.contains("uid=0")
                isRootGranted = granted

                if (granted) {
                    val (_, envOut) = runSuCommandBlocking(
                        "if [ -d /data/adb/ksu ]; then echo KSU; " +
                            "elif [ -d /data/adb/ap ]; then echo APATCH; " +
                            "elif [ -d /data/adb/magisk ]; then echo MAGISK; " +
                            "else echo SU; fi; " +
                            "if [ -d /data/adb/modules/s25u_rustisp_cambridge ]; then echo MOD_OK; else echo MOD_NONE; fi; " +
                            "if [ -f /data/adb/modules/s25u_rustisp_cambridge/system/priv-app/GrapheneOSCameraDev/GrapheneOSCameraDev.apk ]; then echo PRIV_STAGED; fi",
                        1600L
                    )
                    val backend = when {
                        envOut.contains("KSU") -> "KernelSU"
                        envOut.contains("APATCH") -> "APatch"
                        envOut.contains("MAGISK") -> "Magisk"
                        else -> "Root SU"
                    }
                    isRootModuleInstalled = envOut.contains("MOD_OK")
                    isPrivAppApkStaged = envOut.contains("PRIV_STAGED")

                    // Modül kuruluysa kurulu APK'yı `/system/priv-app/GrapheneOSCameraDev/` içine senkronize et
                    if (isRootModuleInstalled) {
                        syncPrivilegedApkAndGrant(appCtx)
                    }

                    rootBackendLabel = when {
                        isSystemCameraPrivileged -> "$backend • SYSTEM_CAMERA"
                        isRootModuleInstalled && isPrivAppApkStaged -> "$backend • Modül + PrivApp Hazır"
                        isRootModuleInstalled -> "$backend • Modül Aktif"
                        else -> "$backend • Aktif"
                    }

                    applyAuxCameraWhitelistIfNeeded(appCtx.packageName)
                } else {
                    rootBackendLabel = "Rootsuz Standart"
                }
            } catch (e: Exception) {
                Log.w(TAG, "Root taraması atlandı (rootsuz modda devam)", e)
                isRootGranted = false
                rootBackendLabel = "Rootsuz Standart"
            } finally {
                isProbeComplete = true
                onReady()
            }
        }
    }

    fun recheckAsync(context: Context, settings: CameraSettingsStore, onReady: () -> Unit) {
        probeStarted.set(false)
        initializeAsync(context, settings, onReady)
    }

    /**
     * Kurulu `app.grapheneos.camera.dev` APK'sını modülün `system/priv-app/GrapheneOSCameraDev/`
     * dizinine kopyalar ve SELinux bağlamını `u:object_r:system_file:s0` olarak ayarlar.
     * Böylece imza uyuşmazlığı olmadan yeniden başlatma sonrası `SYSTEM_CAMERA` izni açılır!
     */
    private fun syncPrivilegedApkAndGrant(appCtx: Context) {
        val srcApk = appCtx.applicationInfo?.sourceDir ?: return
        if (!srcApk.startsWith("/data/app/")) return
        val pkg = appCtx.packageName.replace(Regex("[^a-zA-Z0-9._]"), "")
        val modDir = "/data/adb/modules/s25u_rustisp_cambridge"
        val dstDir = "$modDir/system/priv-app/GrapheneOSCameraDev"
        val dstApk = "$dstDir/GrapheneOSCameraDev.apk"

        val cmd = """
            export PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:${'$'}PATH"
            if [ -f "$srcApk" ] && [ -d "$modDir" ]; then
                mkdir -p "$dstDir"
                NEED_SYNC=0
                if [ ! -f "$dstApk" ]; then
                    NEED_SYNC=1
                elif command -v cmp >/dev/null 2>&1; then
                    cmp -s "$srcApk" "$dstApk" || NEED_SYNC=1
                else
                    SRC_SZ=$(stat -c %s "$srcApk" 2>/dev/null || wc -c < "$srcApk")
                    DST_SZ=$(stat -c %s "$dstApk" 2>/dev/null || echo 0)
                    [ "${'$'}SRC_SZ" != "${'$'}DST_SZ" ] && NEED_SYNC=1
                fi
                if [ "${'$'}NEED_SYNC" = "1" ]; then
                    cp -f "$srcApk" "$dstApk"
                    chmod 0644 "$dstApk"
                    chown 0:0 "$dstApk" 2>/dev/null || true
                    chcon -R u:object_r:system_file:s0 "$modDir/system/priv-app" 2>/dev/null || true
                    chcon -R u:object_r:system_file:s0 "$modDir/system/etc" 2>/dev/null || true
                fi
            fi
            pm grant "$pkg" android.permission.SYSTEM_CAMERA 2>/dev/null || true
            pm grant "$pkg" android.permission.CAMERA_OPEN_CLOSE_LISTENER 2>/dev/null || true
        """.trimIndent()
        val (ok, _) = runSuCommandBlocking(cmd, 2500L)
        if (ok) {
            isPrivAppApkStaged = true
        }
    }

    private fun applyAuxCameraWhitelistIfNeeded(pkgName: String) {
        if (!isRootGranted) return
        val safePkg = pkgName.replace(Regex("[^a-zA-Z0-9._]"), "")
        if (safePkg.isEmpty()) return

        val cmd = """
            export PATH="/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:${'$'}PATH"
            PROP_TOOL="setprop"
            if command -v resetprop >/dev/null 2>&1; then PROP_TOOL="resetprop"; fi
            for K in vendor.camera.aux.packagelist camera.aux.packagelist persist.vendor.camera.privapp.list; do
                CUR=$(getprop "${'$'}K" 2>/dev/null)
                case ",${'$'}CUR," in
                    *",$safePkg,"*) ;;
                    *)
                        if [ -z "${'$'}CUR" ]; then
                            ${'$'}PROP_TOOL "${'$'}K" "$safePkg" 2>/dev/null || true
                        else
                            ${'$'}PROP_TOOL "${'$'}K" "${'$'}CUR,$safePkg" 2>/dev/null || true
                        fi
                        ;;
                esac
            done
            ${'$'}PROP_TOOL persist.vendor.camera.exposeAuxCameras 1 2>/dev/null || true
        """.trimIndent()
        runSuCommandBlocking(cmd, 1800L)
    }

    fun acquireOryonPerformanceBoost(settings: CameraSettingsStore) {
        if (!isActive(settings) || !settings.rootOryonBoost) return
        if (!boostActive.compareAndSet(false, true)) return
        val pid = Process.myPid()
        rootExecutor.execute {
            runSuCommandBlocking("renice -n -10 -p $pid 2>/dev/null || true", 900L)
        }
    }

    fun releaseOryonPerformanceBoost() {
        if (!boostActive.compareAndSet(true, false)) return
        val pid = Process.myPid()
        rootExecutor.execute {
            runSuCommandBlocking("renice -n 0 -p $pid 2>/dev/null || true", 900L)
        }
    }

    fun buildDiagnosticReport(context: Context, settings: CameraSettingsStore): String {
        val sb = StringBuilder()
        sb.appendLine("• Çalışma Modu: ${if (isActive(settings)) "ROOT PROVISUAL AKTİF" else "ROOTSUZ / STANDART"}")
        sb.appendLine("• Root Altyapısı: $rootBackendLabel")
        val sysCamStatus = when {
            isSystemCameraPrivileged -> "AÇIK (Sistem Ayrıcalıklı)"
            isRootModuleInstalled && isPrivAppApkStaged -> "HAZIR (Yeniden başlatınca aktifleşir)"
            else -> "Kapalı (v29 modülü flaşlayıp yeniden başlatın)"
        }
        sb.appendLine("• SYSTEM_CAMERA İzni: $sysCamStatus")
        sb.appendLine("• KernelSU/Magisk Modülü: ${if (isRootModuleInstalled) "Kurulu (s25u_rustisp_cambridge)" else "Kurulu Değil"}")
        sb.appendLine("• Paket Kimliği: ${context.packageName}")
        sb.appendLine()

        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val allIds = LinkedHashSet<String>()
            for (id in cm.cameraIdList) {
                allIds.add(id)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        allIds.addAll(cm.getCameraCharacteristics(id).physicalCameraIds)
                    } catch (_: Exception) {}
                }
            }
            sb.appendLine("─── TESPİT EDİLEN SENSÖRLER (${allIds.size}) ───")
            var totalVendorTags = 0
            val sampleTags = LinkedHashSet<String>()
            val sessionTags = LinkedHashSet<String>()

            for (id in allIds) {
                val chars = try {
                    cm.getCameraCharacteristics(id)
                } catch (_: Exception) {
                    continue
                }
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "ÖN"
                    CameraCharacteristics.LENS_FACING_BACK -> "ARKA"
                    else -> "DİĞER"
                }
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                val hasRaw = caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
                val isLogical = caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
                val stdMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val maxStdPx = stdMap?.getOutputSizes(ImageFormat.JPEG)
                    ?.maxOfOrNull { it.width.toLong() * it.height.toLong() } ?: 0L
                var maxHiResPx = 0L
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val hiMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                    maxHiResPx = hiMap?.getOutputSizes(ImageFormat.JPEG)
                        ?.maxOfOrNull { it.width.toLong() * it.height.toLong() } ?: 0L
                }
                val fls = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                val sSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val eqStr = if (fls != null && fls.isNotEmpty() && sSize != null && sSize.width > 0f) {
                    "${(fls[0] * (36f / sSize.width)).toInt()}mm"
                } else {
                    "?"
                }

                val hiStr = if (maxHiResPx > maxStdPx) " | MAX:${(maxHiResPx / 1_000_000L)}MP" else ""
                sb.appendLine(
                    "ID $id [$facing${if (isLogical) " Mantıksal" else " Fiziksel"} $eqStr] " +
                        "STD:${(maxStdPx / 1_000_000L)}MP$hiStr | RAW:${if (hasRaw) "VAR" else "YOK"}"
                )

                val vTags = SamsungVendorTagEngine.inspectSupportedVendorKeys(chars)
                val sTags = SamsungVendorTagEngine.inspectSupportedSessionKeys(chars)
                totalVendorTags += vTags.size
                vTags.forEach { sampleTags.add(it) }
                sTags.forEach { sessionTags.add(it) }
            }

            sb.appendLine()
            sb.appendLine("─── SESSION PARAMETERS & VENDOR TAGS ───")
            sb.appendLine("• Session MCTF / CamX Anahtarı: ${sessionTags.size}")
            sessionTags.forEach { sb.appendLine("  [SESSION] $it") }
            sb.appendLine("• Toplam Eşleşen Vendor Anahtarı: $totalVendorTags")
            sampleTags.filterNot { sessionTags.contains(it) }.take(8).forEach {
                sb.appendLine("  - $it")
            }
        } catch (e: Exception) {
            sb.appendLine("Sensör tarama hatası: ${e.message}")
        }

        return sb.toString().trim()
    }
}
