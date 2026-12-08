---
name: grapheneos-rustisp-s25u
description: Engineering skill, architectural invariants, line-number map, and Termux/GitHub Actions workflow for the GrapheneOS-Camera-RustISP (Galaxy S25 Ultra Edition) project up to Faz 41 (Physical ID 5 10-bit Bayer RAW_SENSOR HDR+ Night Sight).
---

# GrapheneOS-Camera-RustISP (Galaxy S25 Ultra Edition) — Agent Skill

Use this skill whenever inspecting, debugging, or modifying any Kotlin, Rust, JNI, or KernelSU/Magisk module file in **GrapheneOS-Camera-RustISP**.

## 1. Mandatory Startup Checklist
1. Read `AGENTS.md` and `MEMORY.md` before opening large files.
2. Check exact line ranges in `AGENTS.md` Section 4 (`HardwareAutoCameraActivity.kt` is 206 KB; `night.rs` is 110 KB; `portrait.rs` is 97 KB). Never dump entire large files into context.
3. Never read `gradle/verification-metadata.xml`, `ExifInterface.java`, `CamConfig.kt`, `build/`, or `target/`.

## 2. Core Pipeline Routing (Faz 41)
- **Standard Photo (`PhotoSubMode.PHOTO`, 1×):** Single-shot `CAPTURE_MODE_MAXIMIZE_QUALITY` HAL + blind Immerkaer noise gate (`adaptive_multiscale_denoise_in_place` returns `false` if clean -> saves untouched HAL JPEG bytes with 0% re-encoding loss).
- **Night Mode (`PhotoSubMode.NIGHT`, Rear 1×):** `HardwareAutoCameraActivity.captureRaw10NightSight()` -> `RawNightCamera2Capture.captureRaw10NightBlocking(preferredCameraId = "5")` -> Rust `RawNightSession` (`night.rs`) -> `jni_faz7.rs`. Automatic fallback to `captureTrueYuvBurstMfnr` if `RAW_SENSOR` fails.
- **Night Mode (Selfie or Ultrawide/Tele):** `BurstMfnrCamera2Capture.captureYuvBurstAndMergeBlocking` -> Rust `NightSession` (`12×12` patch Cauchy merge + 3-scale `1/8+1/4+1/2` chroma killer + 16-offset 5-point NLM + 3.8-sigma sharpening).
- **Video Mode:** Pure 2-stream (`Preview` + `VideoCapture`), `DynamicRange.HLG_10_BIT` (when supported), `org.codeaurora.qcamera3.sessionParameters.enableMCTFwithReferenceFrame = 1`.

## 3. Hard Regression Rules
- **Physical `ID 5` for Rear 1× Night:** Never revert Rear 1× Night to Logical `ID 0` YUV (HAL overrides manual AE to `40ms / ISO 3997` + `NR:FAST`).
- **Even Bayer Shifts:** All alignment offsets `(dx, dy)` in `RawNightSession` must be even (`& !1`) to preserve `2×2` CFA phase.
- **No 3rd Stream:** Never attach `ImageAnalysis` in Photo or Video mode; use 0-stream `PixelCopy`.
- **ExifInterface:** Use `ExifInterface.TAG_ISO_SPEED_RATINGS` (`@Suppress("DEPRECATION")`), never `TAG_PHOTOGRAPHIC_SENSITIVITY`.
- **JNI Parity:** Any change to `external fun` in `RustComputationalBridge.kt` must be mirrored identically in `isp_core/src/jni_faz7.rs`.

## 4. Verification & Deployment Workflow
Before committing or generating a Termux patch script:
1. Run `bash -n` on any shell script.
2. Verify balanced `{}` / `()` / `[]` across all modified `.kt` and `.rs` files.
3. Verify all `settings.<prop>` accesses exist in `CameraSettingsStore.kt`.
4. Verify JNI symbol names in `jni_faz7.rs` match `RustComputationalBridge.kt`.
5. Commit and push to `myfork rust-isp-s25ultra` (`$HOME/GrapheneOS-Camera-RustISP/GrapheneOS-Camera-RustISP/GrapheneOS-Camera-Fork`) so GitHub Actions builds and publishes the APK release.
