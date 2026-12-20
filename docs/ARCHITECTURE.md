# MobileThermo Architecture

## 1. Module Layout

- `com.mobilethermo.physics.CramerAcoustics` — Exact 16-coefficient Cramer (1993) moist-air sound speed model, Davis (1992) CIPM-81/91 saturation vapor pressure, phase sensitivity $(\partial\phi/\partial T)$, and pure-Kotlin `LockInDemodulator` with pre-allocated PCM work buffer and generation-stamped zero-baseline handoff.
- `com.mobilethermo.physics.ThermalRcModel` — `BatteryCurrentNormalizer` (OEM $\mu\text{A}$/$\text{mA}$ & sign normalization with sticky session unit latch), `ThermalRcKalmanEstimator` (Joseph-form ZOH 2-state KF with broadcast-correlation scaling), and `SensorFusionFilter` (motion-gated complementary/Kalman fusion with realistic uncertainty floors).
- `com.mobilethermo.physics.DriftCalibrator` — Stationary OLS drift estimator with exponentially tapered post-calibration compensation and low-sample rejection.
- `com.mobilethermo.physics.DeviceHardwareCatalog` — Offline built-in device presets, `Build.MODEL` auto-matching, and schema-validated JSON parser for `hardware/phone_profiles.json`.
- `com.mobilethermo.engine.AcousticInterferometerEngine` — Real-time full-duplex 48 / 44.1 kHz `AudioTrack`/`AudioRecord` threads at `THREAD_PRIORITY_URGENT_AUDIO`, stereo `LEFT_ONLY` routing on dual-speaker phones, `14.0–20.5 kHz` 11-bin auto-carrier sweep (200 ms settle + 100 ms probe), `AudioDeviceCallback` headphone safety interlock, and `AudioFocus` lifecycle.
- `com.mobilethermo.engine.ThermalRcEngine` — `ACTION_BATTERY_CHANGED`, `BATTERY_PROPERTY_CURRENT_NOW`, `PowerManager.currentThermalStatus` (API 29+), ADPF `getThermalHeadroom(0)` (API 30+, 15 s poll) & `getThermalHeadroomThresholds()` (API 35+), OEM-adaptive screen brightness scaling, and optional hardware `TYPE_AMBIENT_TEMPERATURE` / `TYPE_RELATIVE_HUMIDITY` / `TYPE_PRESSURE`.
- `com.mobilethermo.engine.MotionGateEngine` — Fail-closed rolling 25-sample variance on `TYPE_LINEAR_ACCELERATION` (falling back to high-pass `TYPE_ACCELEROMETER` only when linear acceleration is unavailable) + `TYPE_GYROSCOPE` with 450 ms calm-dwell reopen hysteresis.
- `com.mobilethermo.engine.PhoneCatalogRepository` — Offline-first HTTPS catalog sync from GitHub with 24 h TTL, `ETag` / `If-None-Match` conditional caching, and 5 MB response cap.
- `com.mobilethermo.MobileThermoViewModel` & `com.mobilethermo.ui.*` — Lifecycle-safe `StateFlow<ThermoUiState>`, minimalist obsidian Jetpack Compose HUD, pure `Canvas` dual-trace oscilloscope, and scoped `FileProvider` CSV export (retaining > 60 min of 2 Hz telemetry).

## 2. Threading & Real-Time Safety

- TX and RX audio loops run on dedicated urgent-audio threads with pre-allocated `ShortArray`/`DoubleArray` buffers to eliminate GC pauses on the 48 kHz path.
- UI updates are throttled to 2 Hz in `Dispatchers.Default` and observed via `collectAsStateWithLifecycle()`.
- All hardware handles (`AudioTrack`, `AudioRecord`, `SensorEventListener`, `BroadcastReceiver`, `AudioDeviceCallback`, `AudioFocus`) are deterministically released in `onStop()` (when `!isChangingConfigurations`) and `ViewModel.onCleared()`.

## 3. Known OEM Quirks & Mitigations

| Quirk | Mitigation |
|---|---|
| OEM AGC / Noise Suppression attenuates >16 kHz | Requests `AudioSource.UNPROCESSED` when supported; falls back to `VOICE_RECOGNITION` |
| Dual-speaker destructive interference | Defaults to `LEFT_ONLY` stereo routing |
| Headphone / Bluetooth safety | `AudioDeviceCallback` immediately halts ultrasonic TX when wired/USB/BT audio or hearing aids connect |
| `BATTERY_PROPERTY_CURRENT_NOW` unit/sign variance | `≥ 4,500 → µA` conversion + sticky session µA latch + charge-state sign normalization |
| SoC thermal throttling / heat soak | Polls ADPF `PowerManager.getThermalHeadroom(0)` (API 30+, ≥15 s cadence) & `getThermalHeadroomThresholds()` (API 35+) |
| API 24–25 adaptive icon crash | Full legacy `mipmap-{mdpi..xxxhdpi}` PNG icons bundled alongside `mipmap-anydpi-v26` |
| Android 15 enforced edge-to-edge | `enableEdgeToEdge()` + `Modifier.safeDrawingPadding()` |
