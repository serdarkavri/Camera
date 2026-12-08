# MEMORY.md — Persistent Engineering Memory (Faz 1 → Faz 41)

This file preserves verified hardware measurements, solved bugs, and strict regression guards so moving between **Gemini**, **Antigravity**, **Claude Code**, and **OpenCode** never repeats past mistakes.

---

## 1. Verified Device & HAL Telemetry (Galaxy S25 Ultra, KernelSU + Module v29.0)

Captured via the in-app **S25 Ultra HAL & Root Teşhisi** dialog (`RootPrivilegedCameraBridge.buildDiagnosticReport`) and `dumpsys media.camera`:

- **Root Environment:** KernelSU (`s25u_rustisp_cambridge` module active)
- **Installed Package ID:** `app.grapheneos.camera.dev`
- **Discovered Sensors (ALL 7 have `RAW:VAR` unlocked!):**
  - `ID 0` — Rear Logical `23mm` (`STD: 12MP | RAW: VAR`) — *Note: overrides manual AE on YUV to `40ms / ISO 3997`!*
  - `ID 2` — Rear Physical `13mm` Ultrawide (`STD: 12MP | RAW: VAR`)
  - `ID 5` — Rear Physical `23mm` Main (`STD: 12MP | RAW: VAR`) — **Unlocked `AE_MODE_OFF` `[0 1 2 3]`, standard exposure `[43,219 ns .. 255,098,784 ns]` (up to 255ms), Samsung Pro exposure up to `30s`, true ISO `[12 .. 3200]`!**
  - `ID 6` — Rear Physical `63mm` 3× Tele (`STD: 12MP | RAW: VAR`)
  - `ID 7` — Rear Physical `117mm` 5× Tele (`STD: 12MP | RAW: VAR`)
  - `ID 1` — Front Physical `26mm` (`STD: 12MP | RAW: VAR`)
  - `ID 3` — Front Physical `31mm` (`STD: 8MP | RAW: VAR`)
- **Samsung AI ISP (`ExtensionMode.NIGHT`) Finding (Faz 40 Logcat):**
  - Samsung NPU Nightography is locked by platform-signature checks in Samsung's vendor extension library (`app.grapheneos.camera.dev` never enters `ExtensionMode.NIGHT` even with `SYSTEM_CAMERA` + `priv-app`).
  - Therefore, **10-bit Bayer `RAW_SENSOR` HDR+ on Physical `ID 5` (Faz 41)** is the definitive hardware-native solution to bypass Samsung's YUV HAL NR & `40ms / ISO 3997` cap.
- **Verified Qualcomm CamX Session Parameter Key:**
  - `org.codeaurora.qcamera3.sessionParameters.enableMCTFwithReferenceFrame`
  - Injected via `SessionConfiguration.setSessionParameters(CaptureRequest)` (Camera2) and `Preview.Builder` `Camera2Interop.Extender` (CameraX).

---

## 2. Phase Changelog (Key Milestones: Faz 23 → Faz 41)

- **Faz 23–25:** Direct Camera2 `YUV_420_888` 6–8 frame zero-copy Burst MFNR (`BurstMfnrCamera2Capture.kt` + `nightAddYuv420Frame`), Video MCTF 3DNR profile, adaptive video FPS (`20..30`/`24..30`).
- **Faz 26:** 68dp pure-black top optical shield on Selfie Illumination Overlay (eliminates screen-protector veiling flare) + neutral 5600K fill (`#FAF9F6`).
- **Faz 27:** Removed broken 16×16 block-`std` noise detector in `portrait.rs`; locked Rear standard photo spatial luma blur to **0%**.
- **Faz 28–29:** Dual-mode Root + Non-Root (`RootPrivilegedCameraBridge.kt`, `SamsungVendorTagEngine.kt`), KernelSU/Magisk module `v29.0` (`SYSTEM_CAMERA` priv-app staging + `SessionConfiguration.setSessionParameters` MCTF 3DNR).
- **Faz 30:** Streamlined Settings UI (Schema `v30`), synchronous `.commit()` wipe & restart, front-camera midtone luma grain cleaner.
- **Faz 31–33:** Night Sight 8-frame YUV burst + adaptive multi-scale Night Sight tone mapping + deep shadow purple cast neutralizer.
- **Faz 34–36:** Background Pro Master (`ProBackgroundProcessor.kt`, `enhance_pro_master_in_place` 2-scale PSF deconvolution) + optional Gemini AI ISP Director (`GeminiAiDirectorClient.kt`). Disabled double-processing on Night Mode unless Gemini AI is active.
- **Faz 37–39:** Replaced per-pixel Cauchy motion rejection (which threw away 72% of noisy frames) with 1/4-scale `12×12` patch Cauchy rejection (`build_patch_linear_q`), added `1/8` local 3D micro-clarity (`y / local_y`), and fixed `android.media.ExifInterface` (`TAG_ISO_SPEED_RATINGS`).
- **Faz 40:** Fixed inverted blue-gray highlight solarization on white surfaces (`hi_lo = 0.92`, `cur_lr.max(ref_lr)`), added 3-scale `1/8 + 1/4 + 1/2` luma-guided chroma blotch killer (`polish_night_merged_chroma_and_nlm`), and widened global shift search to `64 px`.
- **Faz 41 (10-Bit Bayer `RAW_SENSOR` HDR+ Night Sight on Physical ID 5):**
  - Logcat on Faz 40 (`9093.jpg`) proved Logical `ID 0` YUV ignored `CONTROL_AE_MODE_OFF` and forced `40ms / ISO 3997 NR:FAST`.
  - Added `RawNightCamera2Capture.kt` + Rust `RawNightSession` (`night.rs` + `jni_faz7.rs` + `RustComputationalBridge.kt`).
  - Rear `1×` Night Mode now opens **Physical Camera `ID 5`** with `ImageFormat.RAW_SENSOR`, captures `6×` OIS-stabilized long frames (`50–125 ms`, lowered ISO) + `2×` `-2.0 EV` highlight protection frames, merges them in linear photon space with strictly EVEN (`2×2` Bayer-phase-preserving) shifts, demosaics with **Malvar-He-Cutler 5×5**, applies dynamic black/white level + `SENSOR_NEUTRAL_COLOR_POINT` WB + `SENSOR_FORWARD_MATRIX1` Linear sRGB CCM, and finishes with filmic Night Sight tone mapping + 3-scale chroma/NLM polish.

---

## 3. Regression Guards ("NEVER DO THIS AGAIN")

- **NEVER** route Rear `1×` Night Mode back to Logical `ID 0` YUV as primary path — `ID 0` overrides manual AE to `40ms / ISO 3997` and smears textures. Keep `ID 0` YUV strictly as fallback (`captureTrueYuvBurstMfnr`).
- **NEVER** allow odd `(dx, dy)` pixel shifts in `RawNightSession` — odd shifts invert `R / Gr / Gb / B` CFA phase and produce checkerboard color artifacts.
- **NEVER** blend short `-EV` highlight frames without `emp_gain` calibration and `cur.max(ref)` clamping — unscaled short frames invert white surfaces into blue-gray blotches (`9085.jpg`).
- **NEVER** use `ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY` — use `ExifInterface.TAG_ISO_SPEED_RATINGS` with `@Suppress("DEPRECATION")`.
- **NEVER** re-enable `trueYuvBurstMfnr` for standard daytime `PhotoSubMode.PHOTO`.
- **NEVER** add a 3rd `ImageAnalysis` stream alongside Preview + ImageCapture / VideoCapture.
- **NEVER** use `apply()` when wiping preferences prior to app restart — always use synchronous `.commit()`.

---

## 4. Planned Next Frontier (Faz 42+)

- **Multi-Lens 10-bit RAW HDR+ Expansion:** Extend `RawNightCamera2Capture` from Physical `ID 5` (`1×`) to all 7 RAW-capable physical sensors: Ultrawide `0.6×` (`ID 2`), `3×` Tele (`ID 6`), `5×` Tele (`ID 7`), and Front `1×` (`ID 1` 12MP).
- **Optional DNG + JPEG Dual Output:** Expose a toggle in Settings to optionally save the merged 16-bit linear Bayer frame as an uncompressed `.dng` (`DngCreator`) alongside the developed JPEG.
