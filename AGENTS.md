# AGENTS.md — GrapheneOS-Camera-RustISP (Galaxy S25 Ultra Edition)

Universal engineering guide for all AI coding agents (**Antigravity**, **Gemini CLI**, **Claude Code**, **OpenCode**, **Codex**, **Cursor**).
Read `MEMORY.md` and `GEMINI.md` before proposing architectural changes or touching camera pipelines.

---

## 1. Project Identity & Target Hardware

- **Project:** Custom fork of GrapheneOS Camera with a native **Rust ISP (`libisp_core.so`)** + **Material 3 Expressive** camera UI + **Dual-Mode (Root + Non-Root) Samsung ProVisual / Qualcomm CamX Bridge**.
- **Current Phase:** **Faz 41** (Physical Camera **ID 5** 10-bit Bayer `RAW_SENSOR` HDR+ Night Sight + Background Pro Master & Gemini AI ISP Director + Settings schema `v30` + KernelSU/Magisk module `v29.0`).
- **Target Device:** Samsung Galaxy S25 Ultra (`SM-S938B`), Snapdragon 8 Elite (`SM8750-AC`, Oryon V2), 120Hz display, rooted with **KernelSU** (must also stay 100% crash-free on non-rooted devices).
- **Installed Package ID:** `app.grapheneos.camera.dev` (plus `.camera`, `.play`, `.debug` supported in root module XML).
- **Git Repo / Branch / CI:**
  - Local Termux fork path: `$HOME/GrapheneOS-Camera-RustISP/GrapheneOS-Camera-RustISP/GrapheneOS-Camera-Fork`
  - Remote & Branch: `myfork` -> `rust-isp-s25ultra`
  - Builds & APK Releases: Automated via **GitHub Actions** (`https://github.com/serdarkavri/Camera/actions` & `/releases`). Do NOT assume local Gradle/NDK build tools exist on Termux unless verified.

---

## 2. Token & Quota Discipline (MANDATORY)

This repository contains several very large files that silently burn context quotas if read carelessly:

| File | Size | Rule |
| :--- | :---: | :--- |
| `gradle/verification-metadata.xml` | 547 KB | **FORBIDDEN.** Never read or search. |
| `androidx/.../ExifInterface.java` | 371 KB | **FORBIDDEN.** Vendored library; never read or modify. |
| `camera/CamConfig.kt` | 97 KB | **IGNORE** unless explicitly tasked with upstream legacy GrapheneOS camera code. |
| `isp/HardwareAutoCameraActivity.kt` | 206 KB | **TARGETED READS ONLY.** Use `rg -n` / `grep -n` and read 80–150 line windows using Section Index below. NEVER rewrite whole file. |
| `isp_core/src/pipeline/night.rs` | 110 KB | **TARGETED READS ONLY.** Read specific stages (`NightSession` vs `RawNightSession`) only. |
| `isp_core/src/pipeline/portrait.rs` | 97 KB | **TARGETED READS ONLY.** Use `rg -n "^pub fn"` and read only the target function. |

---

## 3. Core Architecture & File Map

### Kotlin Layer (`app/src/main/java/app/grapheneos/camera/isp/`)
- `HardwareAutoCameraActivity.kt` (~4,282 lines, ~206 KB) — Main CameraX + Camera2 hybrid controller & M3E UI. Dispatches Rear `1×` Night Mode to `captureRaw10NightSight()` (**Faz 41**) with automatic fallback to `captureTrueYuvBurstMfnr()`.
- `RawNightCamera2Capture.kt` (~35 KB, **Faz 41**) — Direct Camera2 10-bit Bayer `RAW_SENSOR` HDR+ Night Sight capture on **Physical Camera ID 5 (`23mm Main`)**, bypassing Samsung YUV HAL NR & `40ms / ISO 3997` override. Uses real manual OIS exposure (`50–125 ms`) + lowered ISO (`6×` long + `2×` `-2.0 EV` highlight protection), reads `SENSOR_DYNAMIC_BLACK_LEVEL`, `SENSOR_DYNAMIC_WHITE_LEVEL`, `SENSOR_NEUTRAL_COLOR_POINT`, and `SENSOR_FORWARD_MATRIX1`.
- `BurstMfnrCamera2Capture.kt` (~45 KB, **Faz 40**) — Direct Camera2 `YUV_420_888` 4–10 frame Burst MFNR (used for Selfie Night, Telephoto low-light, and RAW10 fallback). Uses `NR_FAST + EDGE_OFF`, `<= 33 ms` handheld shutter (`<= 50 ms` pitch-dark), and embeds full EXIF telemetry.
- `HighResCamera2Capture.kt` (~13 KB) — Direct Camera2 `MAXIMUM_RESOLUTION` (50MP/200MP) capture with `SessionParameters` & Vendor Tags.
- `ProBackgroundProcessor.kt` & `GeminiAiDirectorClient.kt` (**Faz 34**) — Asynchronous post-capture background pipeline (2-scale PSF optical deconvolution + optional Gemini AI ISP Director parameter tuning). Skipped on Night Mode unless Gemini AI Director is explicitly enabled with an API key (**Faz 36**).
- `ProVideoGpuEnhancer.kt` (**Faz 34**) — Background video color/clarity processor.
- `CameraSettingsStore.kt` (~11 KB, **Schema v30**) — Streamlined settings store; legacy/image-degrading toggles are permanently locked off as `val` properties; synchronous `.commit()` on schema migration and `wipeAllDataAndCache()`.
- `M3eSettingsSheet.kt` (~25 KB) — Clean bottom sheet containing ONLY the user-approved settings + `Tüm Verileri ve Önbelleği Sil & Uygulamayı Yeniden Başlat` (no top/bottom reset-to-defaults buttons).
- `RootPrivilegedCameraBridge.kt` (~15 KB) — Dual-mode (Root + Non-Root) bridge: async `su` detection (KernelSU/Magisk/APatch), dynamic Aux camera whitelist, `/system/priv-app/GrapheneOSCameraDev/` APK sync for `SYSTEM_CAMERA`, Oryon V2 `renice -n -10` burst/4K60 boost, and hardware diagnostic dialog.
- `SamsungVendorTagEngine.kt` (~12 KB) — Runtime-verified, type-safe `availableSessionKeys` + `availableCaptureRequestKeys` injector (injects `org.codeaurora.qcamera3.sessionParameters.enableMCTFwithReferenceFrame = 1` via `SessionConfiguration.setSessionParameters` and CameraX `Camera2Interop`).
- `RustComputationalBridge.kt` (~6.3 KB) — JNI declarations to `libisp_core.so` (30 external methods, including `rawNightCreateSession`, `rawNightAddFrame`, `rawNightFinalizeToRgbaAndFree`, `rawNightAbortSession`).

### Rust Native ISP (`isp_core/src/`)
- `jni_faz7.rs` (~26 KB) — JNI entry points matching `RustComputationalBridge.kt` exact signatures.
- `pipeline/night.rs` (~2,444 lines, ~110 KB) — Contains BOTH:
  - `NightSession` (`L608–L1756`): YUV multi-frame alignment + 1/4-scale `12×12` patch Cauchy rejection (**Faz 38**) + 3-scale `1/8 + 1/4 + 1/2` luma-guided chroma blotch killer + 16-offset 5-point cross-patch NLM + 3.8-sigma noise-gated sharpening (**Faz 40**).
  - `RawNightSession` (`L1758–L2444`, **Faz 41**): 10/12-bit Bayer `RAW_SENSOR` linear photon merge with `2×2` Bayer-phase-preserving alignment (strictly even shifts), `12×12` patch Cauchy motion rejection, **Malvar-He-Cutler 5×5** gradient-corrected demosaic, row-normalized 3×3 Linear sRGB CCM, filmic Night Sight tone mapping + 1/8 local 3D clarity + 3-scale chroma/NLM polish.
- `pipeline/portrait.rs` (~2,203 lines, ~97 KB) — Portrait bokeh, Pro-Clarity, `adaptive_multiscale_denoise_in_place` (**Faz 30** front luma grain cleaner + rear zero-luma-blur guard), `clean_chroma_only_in_place`, `enhance_true_detail_natural_skin_in_place`, `enhance_pro_master_in_place` (**Faz 34**).

### KernelSU / Magisk / APatch Systemless Module (`S25U-RustISP-RootBridge-Module-v29.zip`)
- Grants `SYSTEM_CAMERA` priv-app permissions for `app.grapheneos.camera.dev` (and `.camera`, `.play`, `.debug`).
- Auto-stages installed APK into `system/priv-app/GrapheneOSCameraDev/GrapheneOSCameraDev.apk` with `u:object_r:system_file:s0`.
- Appends package IDs to `vendor.camera.aux.packagelist`, `camera.aux.packagelist`, `persist.vendor.camera.privapp.list`, sets `persist.vendor.camera.exposeAuxCameras=1`.

---

## 4. Fast Section Index (Save Context!)

### `HardwareAutoCameraActivity.kt` (Faz 41 — 4,282 lines)
- `L341–L414`: 0-stream `PixelCopy` preview analyzer (`processSampledPreviewBitmap`) — NO 3rd `ImageAnalysis` stream!
- `L416–L545`: Lifecycle (`onCreate`, `onResume`, `onPause`, `onDestroy`) + `RootPrivilegedCameraBridge.initializeAsync`
- `L704–L730`: `applyHardwareVideo3DnrProfile` (Camera2 MCTF 3DNR + Vendor Tags)
- `L773–L808`: `discoverPhysicalBackLenses` + `HighResCamera2Capture` spec discovery
- `L1045–L1078`: `resolveExtensionSelector` (Samsung Vendor Extensions AUTO/NIGHT/HDR)
- `L1164–L1568`: `bindCurrentMode` (Video 2-stream & Photo 2-stream binding + `HIGHEST_AVAILABLE` 4:3 selector)
- `L1570–L1690`: `syncHardwareCapabilities`, `selectOpticalLens`, `resolveLogicalOpticalTarget`
- `L1790–L1868`: `onShutterPressed` (Rear `1×` Night -> `captureRaw10NightSight`; Selfie/Tele Night -> `captureTrueYuvBurstMfnr`)
- `L2021–L2333`: `capturePhotoWithDynamicRangeAndTelephoto`
- `L2335–L2460`: `captureAdaptiveWaveletPhoto` (passes untouched HAL JPEG bytes when clean!)
- `L2464–L2527`: `captureRaw10NightSight` (**Faz 41** Physical ID 5 RAW10 HDR+ dispatcher + YUV fallback)
- `L2529–L2645`: `captureTrueYuvBurstMfnr`
- `L2647–L2852`: `captureNativeHighResViaCamera2` & `captureRustSuperRes48Mp`
- `L3159–L3230`: `startVideoRecording` & `stopVideoRecording`
- `L3554–L4282`: `buildMaterialExpressiveUi` + 68dp Black Optical Shield Selfie Illumination Overlay

### `isp_core/src/pipeline/night.rs` (Faz 41 — 2,444 lines)
- `L209–L303`: `build_patch_linear_q` & `sample_patch_q_bilinear` (1/4-scale `12×12` patch motion map)
- `L305–L606`: `polish_night_merged_chroma_and_nlm` (`1/8+1/4+1/2` chroma killer + 16-offset 5-point NLM + 3.8-sigma sharpening)
- `L608–L1756`: `impl NightSession` (`add_yuv420_frame` at `L719`, `estimate_tile_grid` at `L947`, `finalize_to_rgba` at `L1103`)
- `L1758–L2444`: `RawNightSession` (**Faz 41** 10-bit Bayer RAW_SENSOR HDR+ merge + Malvar-He-Cutler 5×5 demosaic)

### `isp_core/src/pipeline/portrait.rs` (Faz 34 — 2,203 lines)
- `L100`: `apply_edge_aware_portrait_bokeh`
- `L1241`: `adaptive_multiscale_denoise_in_place`
- `L1592`: `clean_chroma_only_in_place`
- `L1747`: `enhance_true_detail_natural_skin_in_place`
- `L1977`: `enhance_pro_master_in_place`

---

## 5. Non-Negotiable Engineering Invariants

1. **NEVER bind a 3rd `ImageAnalysis` stream** in Photo or Video mode — it degrades Samsung ProVisual HAL MFNR & 10-bit HDR. Always use 0-stream `PixelCopy` for live histogram/zebra/peaking/luma.
2. **NEVER use Logical Camera `ID 0` for manual-AE Night Sight:** Samsung HAL overrides `CONTROL_AE_MODE_OFF` on `ID 0` to `40ms / ISO 3997` + `NR:FAST` watercolor. Always use **Physical Camera `ID 5`** (`RAW_SENSOR`) for Rear `1×` Night Mode.
3. **NEVER break 2×2 Bayer CFA parity in `RawNightSession`:** Every global/tile shift `(dx, dy)` in `RawNightSession` MUST be strictly EVEN (`& !1`) so `R / Gr / Gb / B` phase never swaps.
4. **NEVER use `ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY`:** Project uses `android.media.ExifInterface` (not `androidx.exifinterface`); always use `@Suppress("DEPRECATION") ExifInterface.TAG_ISO_SPEED_RATINGS`.
5. **NEVER apply spatial luma blur on Rear Standard Photo (`is_front == false`)** and NEVER re-encode clean single-shot ProVisual HAL JPEGs when `!wasDenoised`.
6. **ALWAYS keep Dual-Mode Root Safety:** Every root/su/VendorTag call MUST fail silently with zero latency or crash on non-rooted devices.
7. **Kotlin Smart-Cast Hygiene:** Never rely on smart-casts of mutable `var` references across lambdas/closures (especially `CameraDevice`, `CameraCaptureSession`, `ImageReader`). Use `AtomicReference` + local `val`.
8. **JNI ABI Lock:** Every `external fun` in `RustComputationalBridge.kt` MUST match `isp_core/src/jni_faz7.rs` identically.
