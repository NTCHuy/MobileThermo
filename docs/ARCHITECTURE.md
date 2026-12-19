# MobileThermo Architecture

## 1. Module Layout

- `com.mobilethermo.physics.CramerAcoustics` — Exact 16-coefficient Cramer (1993) moist-air sound speed model, Davis (1992) saturation vapor pressure, phase sensitivity $\partial\phi/\partial T$, and pure-Kotlin `LockInDemodulator`.
- `com.mobilethermo.physics.ThermalRcModel` — `BatteryCurrentNormalizer` (OEM $\mu$A/mA & sign normalization), `ThermalRcKalmanEstimator` (ZOH 2-state KF), and `SensorFusionFilter` (motion-gated complementary/Kalman fusion with deterministic confidence & $U_{95}$ uncertainty).
- `com.mobilethermo.engine.AcousticInterferometerEngine` — Real-time full-duplex 48 kHz `AudioTrack`/`AudioRecord` threads at `THREAD_PRIORITY_URGENT_AUDIO`, 14.0–19.5 kHz auto-carrier sweep, `AudioDeviceCallback` headphone safety interlock, and `AudioFocus` lifecycle.
- `com.mobilethermo.engine.ThermalRcEngine` — `ACTION_BATTERY_CHANGED`, `BATTERY_PROPERTY_CURRENT_NOW`, `PowerManager.currentThermalStatus` (API 29+), screen brightness, and optional hardware `TYPE_AMBIENT_TEMPERATURE` / `TYPE_RELATIVE_HUMIDITY` / `TYPE_PRESSURE`.
- `com.mobilethermo.engine.MotionGateEngine` — Rolling variance on `TYPE_LINEAR_ACCELERATION` (with high-pass `TYPE_ACCELEROMETER` fallback) + `TYPE_GYROSCOPE` with 450 ms reopen hysteresis.
- `com.mobilethermo.MobileThermoViewModel` & `com.mobilethermo.ui.*` — Lifecycle-safe `StateFlow<ThermoUiState>`, minimalist OLED dark Compose HUD, pure `Canvas` dual-trace oscilloscope, and scoped `FileProvider` CSV export.

## 2. Threading & Real-Time Safety

- TX and RX audio loops run on dedicated urgent-audio threads with pre-allocated `ShortArray`/`DoubleArray` buffers to eliminate GC pauses on the 48 kHz path.
- UI updates are throttled to 2 Hz in `Dispatchers.Default` and observed via `collectAsStateWithLifecycle()`.
- All hardware handles (`AudioTrack`, `AudioRecord`, `SensorEventListener`, `BroadcastReceiver`, `AudioDeviceCallback`) are deterministically released in `ViewModel.onCleared()`.

## 3. Known OEM Quirks & Mitigations

| Quirk | Mitigation |
|---|---|
| OEM AGC / Noise Suppression attenuates >16 kHz | Requests `AudioSource.UNPROCESSED` when supported; falls back to `VOICE_RECOGNITION` |
| Dual-speaker destructive interference | Defaults to `LEFT_ONLY` stereo routing |
| Headphone / Bluetooth safety | `AudioDeviceCallback` immediately halts ultrasonic TX when wired/USB/BT audio connects |
| `BATTERY_PROPERTY_CURRENT_NOW` unit/sign variance | Heuristic $\ge 10{,}000 ightarrow \mu	ext{A}$ conversion + charge-state sign normalization |
| API 24–25 adaptive icon crash | Full legacy `mipmap-{mdpi..xxxhdpi}` PNG icons bundled alongside `mipmap-anydpi-v26` |
| Android 15 enforced edge-to-edge | `enableEdgeToEdge()` + `Modifier.safeDrawingPadding()` |
