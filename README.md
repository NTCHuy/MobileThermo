# MobileThermo

**Hardware-free ambient temperature change ($\Delta T$) sensing on commodity Android smartphones** using only built-in components (speaker, microphone, battery thermistor, power telemetry, and IMU).

- **100% Offline & Private:** Zero `INTERNET` permission (enforced via `tools:node="remove"`), `allowBackup="false"`, and Android 12–15 `dataExtractionRules` disabling cloud backup and device-to-device transfer.
- **Zero Fake Data:** Displays `--` when a sensor is unavailable and reports explicit instrument states (`HP LOCK`, `NO MIC`, `MUTED`, `SETTLE`, `SWEEP`, `ERR`, `OFF`).
- **Universal Android Support:** `minSdk 24` (Android 7.0) → `targetSdk 35` (Android 15), with optional hardware environmental sensor bonuses (`TYPE_AMBIENT_TEMPERATURE`, `TYPE_RELATIVE_HUMIDITY`, `TYPE_PRESSURE`) when present.

## Physics & Architecture

1. **Ultrasonic CW Phase Interferometry (`CramerAcoustics.kt`, `AcousticInterferometerEngine.kt`)**
   - Emits a low-amplitude ($\le -20\text{ dBFS}$) CW carrier in `14.0–20.5 kHz` using a continuous wrapped `Double` phase accumulator and Hann-windowed coherent I/Q lock-in demodulation over 100 ms blocks (48 / 44.1 kHz).
   - Evaluates the exact 16-term **Cramer (1993)** moist-air sound-speed equation and **Davis (1992)** CIPM-81/91 water-vapor model: at $20^\circ\text{C}$, $50\%$ RH, $101{,}325\text{ Pa}$, $c_0 = 343.985\text{ m/s}$ and $(\partial c/\partial T)_{x_w} = 0.5858\text{ m/(s}\cdot\text{K)}$.
   - For $L = 14\text{ cm}$ and $f_0 = 18.0\text{ kHz}$: phase sensitivity $S_\phi = 0.0784\text{ rad/K}$ ($4.49^\circ/\text{K}$) and unambiguous $2\pi$ span $= 80.2\text{ K}$.
   - Analytical indoor $1\sigma$ RSS uncertainty at 30 dB post-integration SNR: **$0.44\text{ K}$** (combining CRLB phase noise, $\pm 20\%$ RH uncertainty, residual multipath, micro-airflow, and aluminum chassis thermal expansion).
   - Auto-mutes when wired/USB/Bluetooth headphones or hearing aids connect, and hard-stops TX/RX in `onStop()`.

2. **Joseph-Form ZOH Thermal-RC Kalman Filter (`ThermalRcModel.kt`, `ThermalRcEngine.kt`)**
   - Deconvolves electrical self-heating ($R_{\mathrm{th}} = 4.2\text{ K/W}$, $\tau = 900\text{ s}$) from battery thermistor readings using an exact zero-order-hold 2-state Kalman filter with Joseph-form covariance updates and OEM-agnostic $\mu\text{A}$/$\text{mA}$ current normalization.

3. **IMU Motion & Posture Gating (`MotionGateEngine.kt`)**
   - Uses rolling 25-sample linear acceleration variance and gyroscope norm with 450 ms calm-dwell hysteresis to gate Doppler artifacts, plus relock re-anchoring and smooth variance blending in `SensorFusionFilter`.

## Build & Test

```bash
# Run deterministic JVM physics & RK4 thermal unit tests
./gradlew testDebugUnitTest

# Run Android Lint (strict abortOnError = true)
./gradlew lintDebug

# Build debug & R8-minified release APKs
./gradlew assembleDebug assembleRelease
```

## Repository Structure

- `app/src/main/java/com/mobilethermo/physics/` — Pure-Kotlin Cramer acoustics, Hann-windowed lock-in DSP, Joseph-form Thermal-RC Kalman, and complementary sensor fusion.
- `app/src/main/java/com/mobilethermo/engine/` — Android AudioTrack/AudioRecord interferometer, Thermal-RC battery/sensor engine, and IMU motion gate.
- `app/src/main/java/com/mobilethermo/ui/` — Minimalist obsidian Jetpack Compose telemetry dashboard and dual-trace Canvas waveform.
- `app/src/test/java/com/mobilethermo/physics/` — Pure-JVM JUnit4 verification suite (16 tests including 10M+ sample phase precision and RK4 thermal plant).
- `paper/` — Scientific paper (`MobileThermo_Paper.tex` and compiled `MobileThermo_Paper.pdf`).
- `docs/` — Architecture & branding documentation.
- `fastlane/metadata/android/en-US/` — Play Store / F-Droid metadata.

## License

Apache License 2.0 — see [LICENSE](LICENSE).
# MobileThermo
