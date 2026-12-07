import pathlib
import re


def patch_rust_mods() -> None:
    mod_path = pathlib.Path("isp_core/src/pipeline/mod.rs")
    mod_code = mod_path.read_text(encoding="utf-8")

    additions = []
    for mod_name in ["perf", "analyzer", "night", "portrait", "raw_hdr_merge", "super_res"]:
        if f"mod {mod_name};" not in mod_code:
            additions.append(f"pub mod {mod_name};")

    if additions:
        mod_code = "\n".join(additions) + "\n" + mod_code
        mod_path.write_text(mod_code, encoding="utf-8")
        print(f"[OK] isp_core/src/pipeline/mod.rs guncellendi: {', '.join(additions)}")
    else:
        print("[BILGI] isp_core/src/pipeline/mod.rs zaten tum Faz 11 modullerini iceriyor.")


def patch_raw_controller_hdr_merge() -> None:
    ctrl_path = pathlib.Path("app/src/main/java/app/grapheneos/camera/isp/Camera2RawCaptureController.kt")
    if not ctrl_path.exists():
        print("[UYARI] Camera2RawCaptureController.kt bulunamadi, atlandi.")
        return

    code = ctrl_path.read_text(encoding="utf-8")
    if "RustComputationalBridge.rawHdrCreateSession" in code:
        print("[BILGI] Camera2RawCaptureController.kt zaten Rust Google HDR+ u16 merge kullaniyor.")
        return

    # averageRawPlanes(planes: List<ByteArray>): ByteArray fonksiyonunu bul ve guvenle degistir
    fn_start_re = re.compile(r'([ \t]*private\s+fun\s+averageRawPlanes\s*\([^)]*\)\s*:\s*ByteArray\s*\{)')
    m = fn_start_re.search(code)
    if not m:
        print("[UYARI] averageRawPlanes fonksiyonu Camera2RawCaptureController.kt icinde bulunamadi.")
        return

    # Dengeli suslu parantezlerle fonksiyon sonunu bul
    start_idx = m.start()
    brace_start = code.index("{", m.start())
    depth = 0
    end_idx = -1
    for i in range(brace_start, len(code)):
        ch = code[i]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                end_idx = i + 1
                break

    if end_idx == -1:
        print("[UYARI] averageRawPlanes kapanis parantezi bulunamadi.")
        return

    new_fn = """    private fun averageRawPlanes(planes: List<ByteArray>): ByteArray {
        if (planes.size == 1) return planes[0]
        val base = planes[0]
        val totalPixels = base.size / 2

        // 4:3 sensör geometrisini tam bölenle tespit et (12MP / 50MP / 200MP u16 Bayer uyumlu)
        val estH = kotlin.math.sqrt(totalPixels.toDouble() * 3.0 / 4.0).toInt()
        val estW = if (estH > 0) totalPixels / estH else 0
        val exactGrid = (estW >= 32 && estH >= 32 && estW * estH == totalPixels && (estW and 1) == 0 && (estH and 1) == 0)

        if (exactGrid && RustComputationalBridge.isNativeReady) {
            var handle = 0L
            try {
                handle = RustComputationalBridge.rawHdrCreateSession(estW, estH)
                if (handle != 0L) {
                    val directBuf = java.nio.ByteBuffer.allocateDirect(base.size)
                    for (p in planes) {
                        if (p.size != base.size) continue
                        directBuf.rewind()
                        directBuf.put(p)
                        directBuf.rewind()
                        RustComputationalBridge.rawHdrAddFrame(handle, directBuf)
                    }
                    directBuf.rewind()
                    val ok = RustComputationalBridge.rawHdrMergeAndFree(handle, directBuf, 42.0f)
                    handle = 0L
                    if (ok) {
                        val merged = ByteArray(base.size)
                        directBuf.rewind()
                        directBuf.get(merged)
                        return merged
                    }
                }
            } catch (_: Throwable) {
                if (handle != 0L) {
                    RustComputationalBridge.rawHdrAbortSession(handle)
                }
            }
        }

        // Güvenli yedek: piksel düzeyinde deghosting ortalaması
        val out = ByteArray(base.size)
        var i = 0
        while (i + 1 < base.size) {
            val baseVal = ((base[i + 1].toInt() and 0xFF) shl 8) or (base[i].toInt() and 0xFF)
            var sum = baseVal * 2
            var w = 2
            for (k in 1 until planes.size) {
                val p = planes[k]
                val v = ((p[i + 1].toInt() and 0xFF) shl 8) or (p[i].toInt() and 0xFF)
                if (kotlin.math.abs(v - baseVal) < 64) {
                    sum += v
                    w += 1
                }
            }
            val avg = (sum / w) and 0xFFFF
            out[i] = (avg and 0xFF).toByte()
            out[i + 1] = ((avg ushr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }"""

    updated = code[:start_idx] + new_fn + code[end_idx:]
    ctrl_path.write_text(updated, encoding="utf-8")
    print("[OK] Camera2RawCaptureController.kt Rust Google HDR+ 16x16 Bayer u16 Merging motoruna baglandi.")


if __name__ == "__main__":
    patch_rust_mods()
    patch_raw_controller_hdr_merge()
