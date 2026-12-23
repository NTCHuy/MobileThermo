# MobileThermo v1.0.4 — Audit Remediation & Verification Report

## v1.0.4 Audit Remediation Summary (Claude Sonnet 5.6 Audit + User Feedback)

### High-Priority Fixes
1. **Multipath Echoes, 60 °C Rail Clamping & Overconfident Fusion**
   - `CramerAcoustics.kt`: `tempFromSpeedOfSoundC` and `tempFromSpeedOfSoundAtFixedXwC` now enforce exact `[-20, 60] °C` domain bounds and post-convergence residual `<= 0.05 m/s`, returning `Double.NaN` instead of rail-clamping.
   - `FmcwChirpProcessor.kt`: Restricted direct beat-frequency `absoluteTempC` strictly to clean, multipath-free `WIDE` (`1–21 kHz`) frames inside `(-19.5, 55.0) °C` (`SILENT` `17–21 kHz` is relative-only carrier-phase `ΔT`). Added a joint split-half (`±18 Hz`) + zero-O(N) Hann-mainlobe residual multipath detector (`WIDE_MULTIPATH_SPLIT_HZ = 1.50`, `WIDE_MULTIPATH_JOINT_SPLIT_HZ = 0.65`, `WIDE_MULTIPATH_MAINLOBE_RES = 0.105`), tightened `MAX_PHASE_STEP_RAD = 0.65`, added 40% peak-amplitude jump glitch gating, and added a `SILENT` polarity-voting low-frequency floor to reject DC-notch rebound skirts.
   - `ThermalRcModel.kt`: Added railed-value, battery/HW cross-check, and prior Mahalanobis innovation gates; tightened `acousticDeltaStepC` clamp to `±1.6`; moderated `acousticTrustScale` with pullback beyond `4 °C` from RC; added `sigmaHumidity = 0.25 K` (when no hardware hygrometer), `sigmaMultipath = 1.50 K`, and `sigmaConflict`; capped confidence `<= 45` on conflict/multipath.
2. **Phone Auto-Detection & Honest Fallback**
   - `DeviceHardwareCatalog.kt`: Switched `DEFAULT_PROFILE_ID` from `redmi_note_13` to `generic_stereo` (with amber `SET MODEL` badge in UI when unmatched). Added popular mono-speaker & flagship built-in profiles and 122 `Build.MODEL` / Pixel `Build.DEVICE` prefix mappings (all validated against `hardware/phone_profiles.json`).
3. **Mic/TX Thread Infinite Spin Guard**
   - `AcousticInterferometerEngine.kt`: Added testable `ReadAction` / `evaluateReadResult(count, consecutiveZeros)` (`MAX_CONSECUTIVE_ZERO_READS = 20`) and fixed `runRxLoop`, `performMonoCarrierSweep`, and `runTxLoop` to stop cleanly with `Status.ERROR` instead of spinning on read/write errors.
4. **Release Signing & Checksums**
   - `app/build.gradle.kts` (`versionCode = 5`, `versionName = "1.0.4"`, V1/V2/V3 signing enabled) and `.github/workflows/release.yml`: fails fast unless all 4 persistent keystore secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) are configured, verifies signatures via `apksigner verify --verbose --print-certs`, enforces strict permission allowlist, and publishes signed release APK + paper PDF + matching `SHA256SUMS.txt`. Deleted stale `apk/SHA256SUMS.txt`.
5. **Paper Citations**
   - Fixed Ref [5] (`breda2019hotornot`) to remove fabricated author "A. S. Iyer" and list all 7 true authors (J. Breda, A. Trivedi, C. Wijesundara, P. Bovornkeeratiroj, D. Irwin, P. Shenoy, J. Taneja) with DOI `10.1145/3360322.3360856`.
   - Fixed Ref [4] (`yun2017strata`) DOI from `10.1145/3117811.3117824` to `10.1145/3081333.3081356`.

### Additional Fixes & User Feedback
6. **Atomic Distance Calibration & `SET REF` vs `CAL d` Split:** `MobileThermoViewModel.kt` and `ThermoDashboardScreen.kt` split offline reference anchoring (`SET REF`, works on mono capture) from atomic 12 s `WIDE` `d_STMDD` calibration (`CAL d`, snapshots state, aborts on mono/error/cancel, requires `>= 8` beats with IQR `<= 3%`, writes `SharedPreferences` only on success, full rollback on failure/cancel/background, scoped `CAL ERR` badge).
7. **Audible `SILENT` Band Raised:** Raised `ChirpBand.SILENT` from `14.0–20.5 kHz` to `17.0–21.0 kHz` (renamed UI pill to `17-21K`) and disclosed that children and pets may still perceive high frequencies.
8. **Humidity & Pressure Defaults Disclosed:** Removed contradictory "no hardcoded fallbacks" claims; disclosed standard indoor ISO assumptions (`50% RH`, `1013.25 hPa`, `420 ppm CO2`) when hardware sensors are absent, penalized `U95` with `sigmaHumidity = 0.25 K`, and recorded RH/P provenance plus `multipath_detected` / `sensor_conflict` columns in CSV exports.
9. **Dead Code Removal:** Removed unused `StereoSweepAnalyzer` / `StereoBinProbe` / `StereoSweepSummary` / stereo CW helpers, `DriftCalibrator` + `DriftCalibratorTest`, and `SensorFusionFilter.seedFromAutoThermalRc`.
10. **Keep Screen Always On In-App:** Unconditional `FLAG_KEEP_SCREEN_ON` in `MainActivity.onCreate` (verified by `ZeroSensorDriftScreenshotTest`).
11. **Auto-Disable `T_batt` on User Reference Input:** Both `SET REF` and active `CAL d` automatically disable `thermalRcEnabled`.
12. **AC-Induced `T_amb` Drift Mitigation:** Removed `acoustic.absoluteTempC` feedback from `refTemp` environmental context and added battery/HW/prior cross-check and conflict warnings in fusion and UI (plus honest disclosure in paper/README regarding strong HVAC transients).

### Post-v1.0.4 Hardening Pass
13. **Transient Glitch Recovery (Zero Rebound Bias) & Bluestein CZT:** Fixed `FmcwChirpProcessor` and `LockInDemodulator` so transient amplitude/phase glitches hold `lastWrappedPhase` and EMA state instead of baking a permanent rebound bias on the next clean frame (while re-anchoring after 5 consecutive shifted frames or immediately on `AudioTrack` underruns in both FMCW and mono CW paths). Replaced brute-force `O(M*N)` Zoom-DFT with exact `O(L log L)` Bluestein Chirp-Z Transform.
14. **Fusion Cross-Check, `CAL d` Re-Calibration & State Machine:** Prevented disabled charging/unsettled `BATT` estimates from falsely conflicting with clean `WIDE` FMCW, persisted `rcBiasC` only when `BATT` is `LOCKED`/unplugged, cleared prior `calibratedPathLengthM` and reset FMCW when starting `CAL d` from `WIDE`, required `STATIONARY_FLAT` during `CAL d`, reset `fusionFilter` on `CLEAR`, reset `ThermalRcEngine` after >10 s background idle, tracked `sessionReferenceAnchored` separately from saved calibration metadata, and fixed startup/sync profile overwrite races.
15. **Off-Main-Thread Audio Lifecycle, Motion & UI Polish:** Serialized `AudioTrack`/`AudioRecord` start/stop off the UI thread (`MT-AudioLifecycle`), guarded late RX writes after `stop()`, expanded external-output mute list (`LINE`/`AUX`/`HDMI`/`USB_ACCESSORY`), reported `NaN` gyro on gyro-less phones + added mean-square motion gating, added `±` negative-temperature input & disabled states to `CalibrationDialog`, fixed `ModifierParameter` / `DiscouragedApi` lint warnings and TalkBack band switch semantics, switched `WaveformCanvas` to monotonic timestamps with proper `NaN` gap breaks.
16. **Release CI, Security & Phone Catalog Integrity:** Eliminated `inputs.tag` shell injection in `release.yml`, enforced `v${versionName} == ${TAG}` matching and temporary keystore cleanup, set `android:usesCleartextTraffic="false"` and `enableV1Signing = false`, enforced HTTPS/GitHub redirect host validation in `PhoneCatalogRepository`, fixed `+` slug/key collisions and brand casing in `scripts/build_phone_catalog.py` & `hardware/phone_profiles.json` (`4,947` presets across `86` brands; `146` mappings validated, separating compact `S21–S25` from `+` models), synced `.zenodo.json`, and updated test suite to 59 tests (deterministic `waitUntil` polling in Robolectric).

## Final v1.0.4 Verification Results
- **Unit & Robolectric Tests (`./gradlew testDebugUnitTest --rerun-tasks`):** **57 / 57 PASSED** (`0` failures, `0` errors, `0` skipped)
  - `AcousticPhysicsTest`: 15/15 (Cramer speed/humidity, NaN out-of-range guards, mono CW lock-in, `±π` unwrap, 10.08M-sample wrapped-phase precision)
  - `FmcwChirpProcessorTest`: 13/13 (Radix-2 FFT, `SILENT` relative-only & heavy-leakage polarity voting, `WIDE` 16 °C/25 °C echo & brother-peak MAP rejection, 30% `+3 cm` echo multipath flagging/rejection, amplitude-jump gating, wind detection)
  - `SensorFusionTest`: 12/12 (fast transient bounds, relock continuity, railed-value/conflict/multipath cross-checks, confidence caps, `zeroDeltaT()`)
  - `ThermalRcModelTest`: 6/6 (`5,000 µA` idle + OEM units, RK4 plant convergence, `BatteryEquilibriumTracker`, charging variance inflation, NaN & reset)
  - `DeviceHardwareCatalogTest`: 5/5 (`generic_stereo` default, JSON parsing, 4,900+ phone catalog load, 122-prefix `Build.MODEL` / `Build.DEVICE` auto-matching)
  - `ZeroSensorDriftScreenshotTest`: 3/3 (zero-sensor fail-closed, `FLAG_KEEP_SCREEN_ON`, static battery stability, atomic `CAL d` rollback & `SET REF` auto-`T_batt` off)
  - `AcousticReadGuardTest`: 2/2 (RX/TX fatal error & consecutive zero-read stop guard)
  - `MotionGateEngineTest`: 1/1 (fail-closed without IMU sensors)
- **Android Lint (`./gradlew lintDebug lintVitalRelease`, `abortOnError = true`):** **PASSED (0 errors)**
- **APK Builds (`assembleDebug` & R8-minified `assembleRelease`):**
  - `app/build/outputs/apk/debug/app-debug.apk`: `9.4 MB` (`com.mobilethermo.app.debug`, `versionCode 5`, `versionName 1.0.4-debug`, `targetSdk 35`)
  - `app/build/outputs/apk/release/app-release-unsigned.apk`: `1.1 MB` (`com.mobilethermo.app`, `versionCode 5`, `versionName 1.0.4`, `targetSdk 35`; signed in GitHub Actions release workflow using persistent keystore secrets)
  - `aapt2 dump badging` (both APKs): **ONLY** `android.permission.RECORD_AUDIO`, `android.permission.INTERNET` (read-only GitHub catalog sync), and `com.mobilethermo.app(.debug).DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`; ABIs `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`.
- **Scientific Paper (`paper/MobileThermo_Paper.pdf`):** 3-page two-column LaTeX PDF compiled cleanly via `pdflatex` with corrected Refs [4] & [5] and updated v1.0.4 methodology/test count.
  - SHA-256 (`SHA256SUMS.txt`): `ba6de8cded0bbcebebf0cba7465816600c942ecb37cd89ae375d51d13a3662fc`
- **Physical Testing Note:** Echo rejection results are validated on synthetic dual-mic waveforms rather than physical phones; laboratory thermal-chamber validation remains future work.

## Historical v1.0.0 Summary
MobileThermo v1.0.0 established the initial Cramer (1993) / Davis (1992) acoustic phase model, Joseph-form ZOH Thermal-RC Kalman filter, IMU 450 ms calm-dwell motion gate, Compose HUD, ADPF headroom integration, `minSdk 24`–`targetSdk 35` strict lint baseline, and initial 16-test pure-JVM suite (without `INTERNET` permission prior to optional GitHub catalog sync added in later v1.0.x releases).
