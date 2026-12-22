# MobileThermo Architecture

## 1. Module Layout

- `com.mobilethermo.physics.FmcwChirpProcessor` — Clean-room pure-Kotlin AcuTe+ dual-mic FMCW chirp DSP engine + allocation-free iterative `Radix2Fft`: `SILENT` (`14.0–20.5 kHz` near-ultrasonic) and `WIDE` (`1.0–21.0 kHz` deterministic phase-whitened soft white noise) bands, carrier-free analytic-envelope `O(N log N)` matched-filter chirp alignment, regularized reciprocal channel equalization ($H'(f) = \gamma / (|H(f)| + c_\delta \gamma)$), zero-GC impulsive burst sub-window clamping, zero-phase-bias Hann-weighted complex DC notch against `0 Hz` structure-borne leakage, bidirectional midpoint-referenced Zoom-DFT with local-maximum polarity voting, multi-frame power-spectrum averaging, noise- and baseline-prior-guarded brother-peak MAP multipath selection (`WIDE` mode), concave-checked log-parabolic beat-frequency refinement, polarity-consistent isolated air-borne peak phase tracking, incoherent wind detection, and direct Cramer (1993) absolute $T_{\text{amb}}$ inversion.
- `com.mobilethermo.physics.CramerAcoustics` — Exact NaN-safe 16-coefficient Cramer (1993) moist-air sound speed model, Davis (1992) CIPM-81/91 saturation vapor pressure, exact nonlinear Newton-Raphson phase-to-$\Delta T$ and speed-to-$T$ inversion, `StereoSweepAnalyzer`, and pure-Kotlin `LockInDemodulator` (automatic mono-HAL fallback with monotonic `zeroGen` handoff).
- `com.mobilethermo.physics.ThermalRcModel` — `BatteryCurrentNormalizer` (OEM $\mu\text{A}$/$\text{mA}$ & sign normalization with sticky session unit latch), `BatteryEquilibriumTracker` (20–60 s sliding OLS $|dT_b/dt|$ slope driving `BATT SETTLE` → `BATT LOCKED` while unplugged, discharging, and flat/still), `ThermalRcKalmanEstimator` (Joseph-form ZOH 2-state KF), and `SensorFusionFilter` (fusing calibrated absolute FMCW $T_{\text{amb}}$, isolated air-borne phase $\Delta T$, Thermal-RC Kalman, and optional hardware ambient thermistor with motion/wind gating and honest uncertainty floors).
- `com.mobilethermo.physics.DriftCalibrator` — Stationary OLS drift estimator and countdown formatting helpers.
- `com.mobilethermo.physics.DeviceHardwareCatalog` — Offline built-in device presets, `Build.MODEL` auto-matching, and schema-validated JSON parser for `hardware/phone_profiles.json`.
- `com.mobilethermo.engine.AcousticInterferometerEngine` — Real-time full-duplex 48 / 44.1 kHz `AudioTrack`/`AudioRecord` engine at `THREAD_PRIORITY_URGENT_AUDIO`, stereo `LEFT_ONLY` speaker routing, volume-adaptive low-SPL TX scaling against `STREAM_MUSIC`, `CHANNEL_IN_STEREO` dual-mic probing (`UNPROCESSED` → `CAMCORDER` → `VOICE_RECOGNITION`) running dual-mic FMCW (`SILENT` default / `WIDE` opt-in) with RX-thread deferred band switching, engine-wide monotonic `zeroGenCounter`, deadlock-free `ReentrantLock` worker shutdown, automatic mono-CW fallback, `AudioDeviceCallback` headphone safety interlock, and `AudioFocus` lifecycle.
- `com.mobilethermo.engine.ThermalRcEngine` — Synchronized `ACTION_BATTERY_CHANGED` (range-guarded `-30..85°C`, distinguishing unplugged discharge from plugged-in `FULL`), `BATTERY_PROPERTY_CURRENT_NOW`, `BatteryEquilibriumTracker` (`SETTLE`/`LOCKED`), per-profile reference ambient bias offset, `PowerManager.currentThermalStatus` (API 29+), ADPF `getThermalHeadroom(0)` (API 30+, 15 s poll) & `getThermalHeadroomThresholds()` (API 35+), OEM-adaptive screen brightness scaling, and optional hardware `TYPE_AMBIENT_TEMPERATURE` / `TYPE_RELATIVE_HUMIDITY` / `TYPE_PRESSURE`.
- `com.mobilethermo.engine.MotionGateEngine` — Fail-closed, NaN-guarded rolling 25-sample variance on `TYPE_LINEAR_ACCELERATION` (falling back to high-pass `TYPE_ACCELEROMETER` only when linear acceleration is unavailable) + `TYPE_GYROSCOPE` with continuous 450 ms calm-dwell reopen hysteresis.
- `com.mobilethermo.engine.PhoneCatalogRepository` — Offline-first HTTPS catalog sync from GitHub with clock-skew-safe 24 h TTL, `ETag` / `If-None-Match` conditional caching, and 5 MB response cap.
- `com.mobilethermo.MobileThermoViewModel` & `com.mobilethermo.ui.*` — Zero-setup `BATT ON` default (`BATT SETTLE` → `BATT LOCKED` status chip), `SILENT` / `WIDE 20K` chirp band toggle, streamlined 1-point `d_STMDD` + `REF` calibration dialog (12 s stationary trimmed-mean FMCW beat calibration stored per chirp band per device), pure `Canvas` dual-trace oscilloscope, and scoped `FileProvider` CSV export.

## 2. Threading & Real-Time Safety

- TX and RX audio loops run on dedicated urgent-audio threads with pre-allocated `ShortArray`/`DoubleArray` buffers to eliminate GC pauses on the 48 kHz path.
- UI updates are throttled to 2 Hz in `Dispatchers.Default` and observed via `collectAsStateWithLifecycle()`.
- All hardware handles (`AudioTrack`, `AudioRecord`, `SensorEventListener`, `BroadcastReceiver`, `AudioDeviceCallback`, `AudioFocus`) are deterministically released in `onStop()` (when `!isChangingConfigurations`) and `ViewModel.onCleared()`.

## 3. Known OEM Quirks & Mitigations

| Quirk | Mitigation |
|---|---|
| OEM AGC / Noise Suppression attenuates >16 kHz | Probes `AudioSource.UNPROCESSED` → `CAMCORDER` → `VOICE_RECOGNITION` |
| Stereo HAL duplicates mono or swaps L/R mic order | Runtime stereo-separation check falls back to `MONO` if L≈R; 2-pass stepped-frequency group-delay slope auto-identifies far vs. near mic |
| High media volume excites multipath & diaphragm excursion | Digital TX amplitude scales inversely with `STREAM_MUSIC` volume to maintain low, consistent SPL |
| Dual-speaker destructive interference | Defaults to `LEFT_ONLY` stereo routing |
| Headphone / Bluetooth safety | `AudioDeviceCallback` immediately halts ultrasonic TX when wired/USB/BT audio or hearing aids connect |
| `BATTERY_PROPERTY_CURRENT_NOW` unit/sign variance | `≥ 4,500 → µA` conversion + sticky session µA latch + charge-state sign normalization |
| SoC thermal throttling / heat soak | Polls ADPF `PowerManager.getThermalHeadroom(0)` (API 30+, ≥15 s cadence) & `getThermalHeadroomThresholds()` (API 35+) |
| API 24–25 adaptive icon crash | Full legacy `mipmap-{mdpi..xxxhdpi}` PNG icons bundled alongside `mipmap-anydpi-v26` |
| Android 15 enforced edge-to-edge | `enableEdgeToEdge()` + `Modifier.safeDrawingPadding()` |
