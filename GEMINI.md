# GEMINI.md — Antigravity & Gemini CLI Instructions (Faz 41)

Read `AGENTS.md`, `MEMORY.md`, and `SKILL.md` at session start before inspecting source files.

## Language & Style
- Communicate with the user in **Turkish** (concise, direct, engineering-first; no filler or fluff).
- Always provide exact verification steps and, when producing patches for Termux, include a copy-pasteable bash command.

## Antigravity / Gemini Context-Budget Rules
1. **Respect `.geminiignore` strictly.** Never open `gradle/verification-metadata.xml`, `ExifInterface.java`, `CamConfig.kt`, `build/`, or `target/`.
2. **Zero-Waste File Inspection:**
   - Before opening `HardwareAutoCameraActivity.kt`, `night.rs`, or `portrait.rs`, check the line-number index in `AGENTS.md` or run a targeted `grep -n` / `rg -n` query.
   - Read only the relevant 60–150 line window; never dump whole 97–206 KB files into context.
3. **Minimal Surgical Diffs:**
   - Apply targeted patches rather than regenerating entire files whenever editing inside Antigravity.
   - Keep `Settings` schema migrations backward-safe using `.commit()` (never async `.apply()` on destructive wipes).
4. **Validation Before Commit/Push:**
   - Verify balanced `{}` / `()` / `[]` on modified `.kt` and `.rs` files.
   - Verify every `settings.<prop>` referenced in Kotlin exists in `CameraSettingsStore.kt`.
   - Verify `RustComputationalBridge.kt` `external fun` signatures match `isp_core/src/jni_faz7.rs` 1:1.
   - Ensure `android.media.ExifInterface` never references `TAG_PHOTOGRAPHIC_SENSITIVITY`.
   - Check Kotlin nullable `var` smart-cast safety inside Camera2 callbacks.
   - Run `bash -n` on any modified `.sh` script.
   - Push to `myfork rust-isp-s25ultra` so GitHub Actions builds the APK & Release.
