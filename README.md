<p align="center">
<img src="docs/assets/banner.svg" alt="MobileThermo — Hardware-Free Ambient Temperature Change Sensing on Commodity Smartphones" width="100%" />
</p>

<p align="center">
<a href="https://github.com/NTCHuy/MobileThermo/actions/workflows/android-ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/NTCHuy/MobileThermo/android-ci.yml?style=flat-square&logo=githubactions&logoColor=white&label=Android%20CI" alt="Android CI" /></a>
<a href="https://github.com/NTCHuy/MobileThermo/releases"><img src="https://img.shields.io/github/v/release/NTCHuy/MobileThermo?style=flat-square&logo=github&color=38BDF8&label=Release" alt="Latest Release" /></a>
<a href="LICENSE"><img src="https://img.shields.io/github/license/NTCHuy/MobileThermo?style=flat-square&color=10B981&label=License" alt="MIT License" /></a>
<a href="https://doi.org/10.5281/zenodo.25453316"><img src="https://img.shields.io/badge/Paper%20DOI-10.5281%2Fzenodo.25453316-38BDF8?style=flat-square&logo=zenodo&logoColor=white" alt="Paper DOI 10.5281/zenodo.25453316" /></a>
<a href="https://doi.org/10.5281/zenodo.25453521"><img src="https://img.shields.io/badge/Software%20DOI-10.5281%2Fzenodo.25453521-10B981?style=flat-square&logo=zenodo&logoColor=white" alt="Software DOI 10.5281/zenodo.25453521" /></a>
<a href="https://orcid.org/0009-0007-5115-9272"><img src="https://img.shields.io/badge/ORCID-0009--0007--5115--9272-A6CE39?style=flat-square&logo=orcid&logoColor=white" alt="ORCID 0009-0007-5115-9272" /></a>
<img src="https://img.shields.io/badge/Android-API%2024%E2%80%9335-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android API 24-35" />
<img src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin and Jetpack Compose" />
</p>

<p align="center">
<a href="#why-mobilethermo">Overview</a> &bull;
<a href="#system-architecture">Architecture</a> &bull;
<a href="#quick-start--build">Quick Start</a> &bull;
<a href="#scientific-paper-embedded">Scientific Paper</a> &bull;
<a href="#verification--audit">Verification</a> &bull;
<a href="#citation">Citation</a>
</p>

**MobileThermo** is an open-source, offline-first Android physics instrument that detects surrounding ambient temperature changes ($\Delta T$) on commodity smartphones using **only built-in components** — loudspeaker, microphone, battery thermistor, power-management telemetry, and IMU. No external hardware, no cloud services, and zero fabricated telemetry.

## Why MobileThermo

| Pillar | Implementation | 
| ----- | ----- | 
| **Offline-First & Zero Telemetry** | Ships with a compact built-in list of popular phones (auto-matching your device via `Build.MODEL`, defaulting to **Redmi Note 13**) so it works out of the box offline. Uses `INTERNET` solely to fetch `hardware/phone_profiles.json` (4,937 Android phone geometry/material presets derived from GSMArena specs) from GitHub over HTTPS with 24 h TTL & ETag caching — zero analytics, zero cloud upload, and audio stays strictly transient in RAM. | 
| **Zero Fake Data** | Displays `--` whenever a sensor is unavailable and reports explicit hardware states (`HP LOCK`, `NO MIC`, `MUTED`, `SETTLE`, `SWEEP`, `ERR`, `OFF`). No hardcoded fallbacks or synthetic telemetry. | 
| **Universal Android Support** | Supports `minSdk 24` (Android 7.0) through `targetSdk 35` (Android 15) (pure Kotlin/Compose), with automatic bonuses when hardware `TYPE_AMBIENT_TEMPERATURE`, `TYPE_RELATIVE_HUMIDITY`, or `TYPE_PRESSURE` sensors are present. | 
| **Acoustic Safety Interlocks** | Emits volume-normalized, low-SPL ($\le -17\text{ to }-31\text{ dBFS}$) near-ultrasonic carriers (`14.0–20.5 kHz`), prefers dual-mic differential capture (`CHANNEL_IN_STEREO`) with automatic mono fallback, auto-mutes via `AudioDeviceCallback` when wired/USB/Bluetooth headphones or hearing aids connect, and hard-stops TX/RX in `onStop()`. | 

## System Architecture

```mermaid
flowchart LR
    A["Hybrid FMCW / CW Engine<br/>SILENT 14–20.5 kHz · WIDE 1–21 kHz<br/>Cramer (1993) + CIPM-81/91"] --> F
    B["IMU Motion Gate<br/>25-Sample Linear Accel Var<br/>+ Gyro + 450 ms Calm Dwell"] --> F
    C["Thermal-RC Kalman Filter<br/>Battery T_b, I, V, Brightness<br/>ADPF Headroom (API 30+/35)"] --> F
    F["Complementary Sensor Fusion<br/>ΔT, T_amb, Confidence & U_95"] --> U["Minimalist Obsidian HUD<br/>Jetpack Compose + Dual-Trace<br/>Canvas Oscilloscope + CSV"]

    style A fill:#131A22,stroke:#38BDF8,color:#F8FAFC
    style B fill:#131A22,stroke:#F59E0B,color:#F8FAFC
    style C fill:#131A22,stroke:#10B981,color:#F8FAFC
    style F fill:#0B0F14,stroke:#38BDF8,stroke-width:2px,color:#F8FAFC
    style U fill:#131A22,stroke:#94A3B8,color:#F8FAFC
```

### Repository Structure

| Path | Role | 
| ----- | ----- | 
| [app/src/main/java/com/mobilethermo/physics/](app/src/main/java/com/mobilethermo/physics/) | Pure-Kotlin AcuTe+ dual-mic FMCW chirp processor (`SILENT` & phase-whitened `WIDE`), `Radix2Fft`, Cramer (1993) moist-air acoustics with exact nonlinear inversion, mono CW fallback lock-in DSP, `BatteryEquilibriumTracker` (`SETTLE` → `LOCKED`), Joseph-form Thermal-RC Kalman filter, and hardware catalog | 
| [app/src/main/java/com/mobilethermo/engine/](app/src/main/java/com/mobilethermo/engine/) | Full-duplex 48 / 44.1 kHz `AudioTrack`/`AudioRecord` hybrid FMCW/CW engine (`CHANNEL_IN_STEREO` dual-mic with mono-CW fallback, `LEFT_ONLY` speaker routing, volume-adaptive low-SPL TX), battery/ADPF thermal engine, IMU motion gate, and ETag-cached GitHub catalog sync | 
| [app/src/main/java/com/mobilethermo/ui/](app/src/main/java/com/mobilethermo/ui/) | Minimalist obsidian Jetpack Compose telemetry dashboard and dual-trace `Canvas` oscilloscope | 
| [app/src/test/java/com/mobilethermo/](app/src/test/java/com/mobilethermo/) | Deterministic JVM JUnit4 & Robolectric verification suite (physics, RK4 thermal plant, drift calibrator, catalog matching, and zero-sensor UI checks) | 
| [paper/](paper/) | Typeset 3-page scientific paper ([MobileThermo_Paper.pdf](paper/MobileThermo_Paper.pdf) & [MobileThermo_Paper.tex](paper/MobileThermo_Paper.tex)) | 
| [docs/](docs/) | [Architecture](docs/ARCHITECTURE.md), [Branding](docs/BRANDING.md), and visual assets | 
| [AUDIT_REPORT.md](AUDIT_REPORT.md) | Historical v1.0.0 multi-generation engineering & physics audit log | 

## Quick Start & Build

### Download Prebuilt APK

Grab the latest verified debug or R8-minified release APK from [GitHub Releases](https://github.com/NTCHuy/MobileThermo/releases).

### Build & Test from Source

```bash
git clone https://github.com/NTCHuy/MobileThermo.git
cd MobileThermo

# Run all JVM physics, RK4 thermal, catalog & Robolectric unit tests
./gradlew testDebugUnitTest

# Run strict Android Lint (abortOnError = true)
./gradlew lintDebug

# Build installable debug APK & R8-minified release APK
./gradlew assembleDebug assembleRelease
```

## Scientific Paper (Embedded)

> **Preprint & Source:** [Zenodo Preprint (DOI: 10.5281/zenodo.25453316)](https://doi.org/10.5281/zenodo.25453316) &nbsp;|&nbsp; [Download MobileThermo_Paper.pdf (3 pages)](paper/MobileThermo_Paper.pdf) &nbsp;|&nbsp; [View MobileThermo_Paper.tex](paper/MobileThermo_Paper.tex)

<table>
<tr>
<td align="center" width="33%">
<a href="paper/MobileThermo_Paper.pdf">
<img src="docs/assets/paper-page-1.png" alt="MobileThermo Paper — Page 1" width="100%" />
</a>
<sub><b>Page 1:</b> Abstract, Introduction &amp; Physical Principles</sub>
</td>
<td align="center" width="33%">
<a href="paper/MobileThermo_Paper.pdf">
<img src="docs/assets/paper-page-2.png" alt="MobileThermo Paper — Page 2" width="100%" />
</a>
<sub><b>Page 2:</b> Thermal-RC Kalman, Architecture &amp; Error Budget</sub>
</td>
<td align="center" width="33%">
<a href="paper/MobileThermo_Paper.pdf">
<img src="docs/assets/paper-page-3.png" alt="MobileThermo Paper — Page 3" width="100%" />
</a>
<sub><b>Page 3:</b> Verification, Limitations &amp; References</sub>
</td>
</tr>
</table>

<details open>
<summary><b>Read the Full Paper Inline (Native GitHub LaTeX Math)</b></summary>

### MobileThermo: Hardware-Free Ambient Temperature Change Sensing on Commodity Smartphones via Ultrasonic Phase Interferometry and Thermal-RC Kalman Fusion

*Nguyễn Trần Công Huy ([ORCID: 0009-0007-5115-9272](https://orcid.org/0009-0007-5115-9272)) — December 2026*

*Repository: [`https://github.com/NTCHuy/MobileThermo`](https://github.com/NTCHuy/MobileThermo) &bull; Paper DOI: [`10.5281/zenodo.25453316`](https://doi.org/10.5281/zenodo.25453316) &bull; Software DOI: [`10.5281/zenodo.25453521`](https://doi.org/10.5281/zenodo.25453521)*

#### Abstract

Commodity smartphones rarely include dedicated ambient temperature sensors, yet nearly all devices possess a loudspeaker, microphone, battery thermistor, power-management telemetry, and an inertial measurement unit (IMU). We present **MobileThermo**, an open-source, offline-first Android application (API 24–35; on-device sensing with optional read-only HTTPS device-catalog sync and zero telemetry upload) that detects surrounding ambient temperature changes ($\Delta T$) using only ordinary smartphone components. MobileThermo fuses two physically complementary sensing channels: (1) continuous-wave (CW) near-ultrasonic acoustic phase interferometry (14.0–20.5 kHz) governed by the exact Cramer (1993) moist-air sound-speed equation and Davis (1992) CIPM-81/91 water-vapor model, yielding $S_\phi = 0.0784\text{ rad/K}$ ($4.49^\circ/\text{K}$) and an unambiguous $2\pi$ span of $80.2\text{ K}$ at $L = 14\text{ cm}, f_0 = 18\text{ kHz}, T_0 = 20^\circ\text{C}$; and (2) a Joseph-form zero-order-hold (ZOH) two-state Thermal-RC Kalman filter that deconvolves electrical self-heating from battery thermistor readings to anchor slow thermal drift. An IMU motion and posture gate with 450 ms calm-dwell hysteresis and acoustic relock re-anchoring protects the phase channel from hand-motion Doppler artifacts. Under an explicit analytical error budget at 30 dB post-integration SNR, the combined $1\sigma$ indoor relative uncertainty is $0.44\text{ K}$. We detail the exact thermodynamic derivation, Android audio/sensor architecture, deterministic pure-JVM synthetic waveform and continuous-time RK4 verification suite, and physical confounders (humidity, airflow, multipath). No fabricated laboratory data are reported; physical chamber validation remains future work.

#### 1. Introduction

Ambient air temperature is among the most fundamental physical variables for human comfort, building HVAC feedback, microclimate mapping, and thermal safety, yet fewer than 1% of modern smartphones include an exposed ambient thermistor. Internal battery and SoC thermistors sit inside thermally insulated chassis where CPU, display, radio, and battery-charging dissipation elevate sensor readings by $2\text{–}15^\circ\text{C}$ above ambient air [\[2\]](#ref-2), [\[5\]](#ref-5), [\[7\]](#ref-7). Conversely, acoustic sensing exploits the strong dependence of the speed of sound in air on absolute temperature [\[1\]](#ref-1), enabling near-instantaneous response to air-temperature transients using only the built-in speaker and microphone [\[8\]](#ref-8), [\[9\]](#ref-9).

MobileThermo unifies these two modalities in a transparent, reproducible, offline-first Android instrument built in Kotlin and Jetpack Compose. Its core contributions are:

1. **Exact Moist-Air Acoustic Phase Interferometry:** A coherent Hann-windowed I/Q lock-in demodulator with wrapped double-precision phase accumulators (immune to long-run precision loss over $10^7+$ samples) coupled to Cramer's 16-term equation [\[1\]](#ref-1).

2. **Joseph-Form ZOH Thermal-RC Kalman Anchor:** A two-state Kalman filter with OEM-agnostic battery current normalization ($`\mu\text{A}/\text{mA}`$), continuous plug/unplug self-heating power modeling, and guaranteed positive semi-definite covariance updates.

3. **IMU Posture Gating & Honest Uncertainty:** A 450 ms calm-dwell motion gate, relock re-anchoring, and real-time 95% expanded uncertainty ($U_{95}$) that explicitly penalizes charging, hand-holding, and acoustic calibration drift.

#### 2. Physical Principles

##### 2.1 Speed of Sound in Moist Air (Cramer 1993)

Following Cramer [\[1\]](#ref-1) (Table I, Eqs. 1–5; valid $0\text{–}30^\circ\text{C}$, $75\text{–}102\text{ kPa}$), the speed of sound $c(T, p, x_w, x_c)$ in moist air as a function of temperature $T$ ($^\circ\text{C}$), pressure $p$ (Pa), water-vapor mole fraction $x_w$, and $\text{CO}_2$ mole fraction $x_c$ is:

```math
\begin{aligned}
c &= a_0 + a_1 T + a_2 T^2 + (a_3 + a_4 T + a_5 T^2)x_w \\
  &\quad + (a_6 + a_7 T + a_8 T^2)p + (a_9 + a_{10} T + a_{11} T^2)x_c \\
  &\quad + a_{12} x_w^2 + a_{13} p^2 + a_{14} x_c^2 + a_{15} x_w p x_c
\end{aligned}
```

where $`a_0 \dots a_{15}`$ are Cramer's 16 empirical coefficients (implemented verbatim in `CramerAcoustics.kt`) and $`x_w = \mathrm{RH}\cdot f(p,T)\cdot p_{\mathrm{sv}}(T)/p`$ is computed via the Davis (1992) CIPM-81/91 saturation vapor pressure and enhancement factor. At standard indoor conditions ($`T_0 = 20^\circ\text{C}`$, $`50\%`$ RH, $`p = 101{,}325\text{ Pa}`$, $`x_c = 420\text{ ppm}`$), Eq. (1) yields $`c_0 = 343.985\text{ m/s}`$ and constant-composition partial derivative $`(\partial c / \partial T)_{x_w} = 0.5858\text{ m/(s}\cdot\text{K)}`$ (compared to $`(\partial c/\partial T)_{\mathrm{RH}} = 0.625\text{ m/(s}\cdot\text{K)}`$ at constant relative humidity).

##### 2.2 CW Ultrasonic Phase Interferometry

For a speaker-to-microphone acoustic propagation path of length $L$ (typically $0.10\text{–}0.15\text{ m}$ across a smartphone chassis), a temperature change of $\Delta T = 0.1\text{ K}$ alters time-of-flight by only $\Delta\tau \approx 69.3\text{ ns}$ — requiring $>14.4\text{ MHz}$ sampling for direct pulse ToF. Instead, MobileThermo radiates a low-amplitude ($\le -20\text{ dBFS}$) CW carrier $f_0 \in [14.0, 20.5]\text{ kHz}$ and tracks carrier phase via Hann-windowed coherent I/Q demodulation over 100 ms blocks ($N = 4{,}800$ samples at $48\text{ kHz}$) [\[3\]](#ref-3), [\[4\]](#ref-4):

```math
\Delta\phi = 2\pi f_0 L \left(\frac{1}{c_0} - \frac{1}{c(T)}\right) \approx \underbrace{\frac{2\pi f_0 L}{c_0^2}\left(\frac{\partial c}{\partial T}\right)_{x_w}}_{S_\phi} \Delta T
```

**Table I — Exact Acoustic Phase Sensitivity (**$T_0 = 20^\circ\text{C}$**,** $50\%$ **RH,** $c_0 = 343.985\text{ m/s}$**):**

| $L$ (cm) | $f_0$ (kHz) | $S_\phi$ (rad/K) | $S_\phi$ ($^\circ$/K) | $2\pi$ Span (K) | 
| ----- | ----- | ----- | ----- | ----- | 
| 10 | 18.0 | 0.0560 | 3.21 | 112.2 | 
| 12 | 18.0 | 0.0672 | 3.85 | 93.5 | 
| **14** | **18.0** | **0.0784** | **4.49** | **80.2** | 
| 14 | 19.0 | 0.0827 | 4.74 | 75.9 | 

Because $80.2\text{ K}$ far exceeds indoor temperature swings, phase unwrapping ambiguity is eliminated for stationary devices.

##### 2.3 Joseph-Form ZOH Thermal-RC Kalman Estimator

Acoustic phase interferometry measures relative $\Delta T$ with sub-second responsiveness but cannot provide absolute $T_{\mathrm{amb}}$ and must be gated during device motion. Following Overeem et al. [\[2\]](#ref-2), Chau [\[6\]](#ref-6), and He et al. [\[7\]](#ref-7), MobileThermo models battery temperature $T_b(t)$ via a lumped first-order thermal RC network (nominal $R_{\mathrm{th}} = 4.2\text{ K/W}$, $\tau = R_{\mathrm{th}} C_{\mathrm{th}} = 900\text{ s}$):

```math
C_{\mathrm{th}}\frac{dT_b}{dt} = -\frac{T_b - T_{\mathrm{amb}}}{R_{\mathrm{th}}} + P_{\mathrm{self}}(t)
```

Discretizing with exact zero-order hold over $`\Delta t`$ ($`\alpha = e^{-\Delta t/\tau}`$) yields the 2-state Kalman model $`\mathbf{x}_k = [T_{b,k},\, T_{\mathrm{amb},k}]^\top`$ with scalar battery-thermistor observation $`y_k = [1,\,0]\mathbf{x}_k + v_k`$:

```math
\mathbf{x}_k = \begin{bmatrix} \alpha & 1-\alpha \\ 0 & 1 \end{bmatrix}\mathbf{x}_{k-1} + \begin{bmatrix} (1-\alpha)R_{\mathrm{th}} \\ 0 \end{bmatrix} P_{\mathrm{self},k-1} + \mathbf{w}_k
```

Self-heating power $`P_{\mathrm{self}}`$ combines continuous display/SoC baseline power, Joule dissipation ($`I^2 R_{\mathrm{int}}`$), and charger conversion loss across plug/unplug transitions. Measurement noise $`R_{\mathrm{meas}}`$ inflates $`6\times`$ during charging and $`4\times`$ when hand-held. Covariance updates use the numerically stable Joseph form $`\mathbf{P}_k = (\mathbf{I}-\mathbf{K}\mathbf{H})\mathbf{P}_k^-(\mathbf{I}-\mathbf{K}\mathbf{H})^\top + \mathbf{K}R_{\mathrm{meas}}\mathbf{K}^\top`$ with positive semi-definite clamping.

#### 3. System Architecture & Motion Gating

* **Audio Pipeline:** Probes `UNPROCESSED` → `CAMCORDER` → `VOICE_RECOGNITION` with `CHANNEL_IN_STEREO` dual-mic **FMCW chirp** capture (`SILENT` `14.0–20.5 kHz` default; opt-in `WIDE` `1.0–21.0 kHz` phase-whitened soft white noise) featuring analytic-envelope FFT chirp alignment, regularized reciprocal equalization, impulsive sub-window clamping, a zero-phase-bias Hann DC notch suppressing `0 Hz` chassis leakage, bidirectional midpoint Zoom-DFT with local-maximum polarity voting, multi-frame spectral averaging, noise- and prior-guarded brother-peak MAP multipath selection (`WIDE`), isolated air-borne peak phase tracking, direct Cramer (1993) absolute $T_{\text{amb}}$ via per-band trimmed-mean 1-point $d_{\text{STMDD}}$ calibration, and automatic single-mic CW fallback on mono/duplicated-mono HALs. Supports 48/44.1 kHz fallback, routes `LEFT_ONLY` stereo output on dual-speaker devices, scales digital TX amplitude inversely with `STREAM_MUSIC` volume, detects incoherent low-frequency wind buffeting, tracks unplugged `BATT` `SETTLE` → `LOCKED` equilibrium via sliding $|dT_b/dt|$, manages `AudioFocus`, detects muted media volume, and auto-mutes via `AudioDeviceCallback` whenever wired, USB, Bluetooth, or hearing-aid outputs connect. Audio TX/RX and IMU listeners hard-stop in `onStop()` (when not rotating) for Android 14/15 background-microphone compliance.

* **Motion Gating & Relock Continuity:** Computes rolling 25-sample linear acceleration variance ($`\sigma_a^2`$) and gyroscope norm ($`\|\boldsymbol{\omega}\|`$). Moving ($`\sigma_a^2 > 0.08`$ or $`\|\boldsymbol{\omega}\| > 0.28\text{ rad/s}`$) closes the acoustic gate immediately; reopening requires 450 ms of continuous calm ($`\sigma_a^2 < 0.025`$ and $`\|\boldsymbol{\omega}\| < 0.12`$). On relock, the fusion filter re-anchors with zero step discontinuity and smoothly blends measurement variance.

* **Honest Uncertainty:** Expanded uncertainty is computed as

```math
U_{95} = 1.96\sqrt{P_{\mathrm{amb}} + \sigma_{\mathrm{chg}}^2 + \sigma_{\mathrm{hand}}^2 + \sigma_{\mathrm{wind}}^2 + \sigma_{\mathrm{cal}}^2}
```

where $`\sigma_{\mathrm{chg}} = 0.90\text{ K}`$ when charging, $`\sigma_{\mathrm{hand}} = 0.85\text{ K}`$ when hand-held ($`0.60\text{ K}`$ in motion), $`\sigma_{\mathrm{wind}} = 1.20\text{ K}`$ during incoherent dual-mic wind buffeting, and $`\sigma_{\mathrm{cal}} = 0.015\text{ K/min}`$ (capped at $`0.80\text{ K}`$; reduced to $`0.006\text{ K/min}`$, capped at $`0.35\text{ K}`$, in dual-mic differential mode) tracks uncalibrated acoustic drift.

#### 4. Analytical Error Budget & Verification

Because physical thermal-chamber validation is outside the scope of this software release, Table II reports a transparent, formula-derived indoor relative $`\Delta T`$ error budget ($`L = 14\text{ cm}, f_0 = 18\text{ kHz}, S_\phi = 0.0784\text{ rad/K}`$). Software correctness is verified via 56 deterministic JVM & Robolectric JUnit tests: exact Cramer sound-speed/humidity, NaN-guard, and nonlinear inversion checks, pure-Kotlin Radix-2 FFT and dual-mic `SILENT`/`WIDE` phase-whitened FMCW beat-frequency, $`d_{\text{STMDD}}`$ calibration, brother-peak MAP multipath/strong-leakage rejection, subsample sync-jitter cancellation, and absolute $`T_{\text{amb}}`$ tests, Hann-windowed single-mic and dual-mic lock-in recovery (TX phase-jump cancellation, mono-duplicated HAL detection, incoherent wind discrimination, and 2-pass stepped-frequency group-delay orientation), $`\pm\pi`$ unwrapping, a $`10.08\times 10^6`$-sample wrapped-phase precision test, OEM $`\mu\text{A}/\text{mA}`$ battery current edge cases, `BatteryEquilibriumTracker` `SETTLE` → `LOCKED` checks, continuous-time 4th-order Runge-Kutta (RK4) thermal plant convergence, device catalog matching, and calibrated FMCW / Thermal-RC sensor fusion continuity.

**Table II — Analytical Indoor** $1\sigma$ **Error Budget for** $\Delta T$ **(**$L = 14\text{ cm}$**,** $f_0 = 18\text{ kHz}$**,** $S_\phi = 0.0784\text{ rad/K}$**):**

| Error Source | $1\sigma$ $\Delta T$ (K) | 
| ----- | ----- | 
| Acoustic phase CRLB ($1/\sqrt{2\,\mathrm{SNR}}$, 30 dB) | 0.29 | 
| Unmodeled humidity ($\pm 20\%$ RH, uniform $1/\sqrt{3}$) | 0.25 | 
| Residual multipath (static-canceled SIR $\approx 34\text{ dB}$) | 0.18 | 
| Micro-airflow ($v_\parallel = 0.05\text{ m/s}$, $v_\parallel / (\partial c/\partial T)$) | 0.09 | 
| Chassis thermal expansion (Al, $23\text{ ppm/K}$, $5\text{ K}$) | 0.07 | 
| **Total RSS (**$1\sigma$**)** | **0.44** | 

#### 5. Limitations & Conclusion

Acoustic thermometry is fundamentally subject to three physical confounders: (1) *airflow*, where a $0.586\text{ m/s}$ parallel breeze mimics a $1\text{ K}$ temperature shift; (2) *humidity*, where a $47\%$ RH jump at $20^\circ\text{C}$ shifts $c$ by $\sim 0.59\text{ m/s}$ ($\approx 1\text{ K}$ apparent error unless compensated); and (3) *dynamic multipath* from nearby moving objects [\[8\]](#ref-8), [\[9\]](#ref-9). Thermal-RC absolute accuracy degrades during fast charging or pocket/hand contact. MobileThermo mitigates these through IMU gating, relock continuity, and honest real-time uncertainty disclosure, delivering an open, privacy-preserving experimental platform for smartphone relative-$\Delta T$ sensing (requiring per-device reference-thermometer validation for absolute calibration).

#### References

1. <a id="ref-1"></a>O. Cramer, *"The variation of the specific heat ratio and the speed of sound in air with temperature, pressure, humidity, and* $\text{CO}_2$ *concentration,"* J. Acoust. Soc. Am., vol. 93, no. 5, pp. 2510–2516, 1993. [doi:10.1121/1.405827](https://doi.org/10.1121/1.405827)

2. <a id="ref-2"></a>A. Overeem, J. C. R. Robinson, H. Leijnse, G. J. Steeneveld, B. K. P. Horn, and R. Uijlenhoet, *"Crowdsourcing urban air temperatures from smartphone battery temperatures,"* Geophys. Res. Lett., vol. 40, no. 15, pp. 4081–4085, 2013. [doi:10.1002/grl.50786](https://doi.org/10.1002/grl.50786)

3. <a id="ref-3"></a>W. Wang, A. X. Liu, and K. Sun, *"Device-free gesture tracking using acoustic signals,"* in Proc. ACM MobiCom, 2016, pp. 82–94. [doi:10.1145/2973750.2973764](https://doi.org/10.1145/2973750.2973764)

4. <a id="ref-4"></a>S. Yun, Y.-C. Chen, H. Zheng, L. Qiu, and W. Mao, *"Strata: Fine-grained acoustic-based device-free tracking,"* in Proc. ACM MobiSys, 2017, pp. 15–28. [doi:10.1145/3117811.3117824](https://doi.org/10.1145/3117811.3117824)

5. <a id="ref-5"></a>J. Breda, A. S. Iyer, P. Shenoy, and D. Irwin, *"Hot or not: Leveraging mobile devices for ubiquitous temperature sensing,"* in Proc. ACM BuildSys, 2019, pp. 41–50.

6. <a id="ref-6"></a>N. H. Chau, *"Estimation of air temperature using smartphones in different contexts,"* J. Inf. Telecommun., vol. 3, no. 4, pp. 494–507, 2019. [doi:10.1080/24751839.2019.1634869](https://doi.org/10.1080/24751839.2019.1634869)

7. <a id="ref-7"></a>L. He, Y. Lee, and K. G. Shin, *"Mobile device batteries as thermometers,"* Proc. ACM IMWUT, vol. 4, no. 1, Art. 12, 2020. [doi:10.1145/3381015](https://doi.org/10.1145/3381015)

8. <a id="ref-8"></a>C. Cai, Z. Chen, H. Pu, L. Ye, M. Hu, and J. Luo, *"AcuTe: Acoustic thermometer empowered by a single smartphone,"* in Proc. ACM SenSys, 2020, pp. 28–41. [doi:10.1145/3384419.3430714](https://doi.org/10.1145/3384419.3430714)

9. <a id="ref-9"></a>C. Cai, H. Pu, L. Ye, H. Jiang, and J. Luo, *"Active acoustic sensing for 'hearing' temperature under acoustic interference,"* IEEE Trans. Mobile Comput., vol. 22, no. 2, pp. 661–673, 2023. [doi:10.1109/TMC.2021.3096792](https://doi.org/10.1109/TMC.2021.3096792)

</details>

## Verification & Audit

* **JVM Physics, Catalog & Robolectric Suite:** Deterministic unit tests covering `AcousticPhysicsTest`, `ThermalRcModelTest`, `SensorFusionTest`, `DriftCalibratorTest`, `DeviceHardwareCatalogTest`, `MotionGateEngineTest`, and `ZeroSensorDriftScreenshotTest`.

* **Strict Android Lint:** `0` errors on both `lintDebug` and `lintVitalRelease` (`abortOnError = true`).

* **Minimal-Permission Allowlist:** Verified by `aapt2 dump badging` in [.github/workflows/android-ci.yml](.github/workflows/android-ci.yml) on every push and pull request (`RECORD_AUDIO` and read-only catalog `INTERNET` only — zero location, camera, contacts, or storage permissions).

* **Audit & Policy Docs:** See [AUDIT_REPORT.md](AUDIT_REPORT.md), [SECURITY.md](SECURITY.md), and [CONTRIBUTING.md](CONTRIBUTING.md).

## Citation

```bibtex
@misc{nguyen2026mobilethermo_paper,
  title     = {MobileThermo: Hardware-Free Ambient Temperature Change Sensing on Commodity Smartphones via Ultrasonic Phase Interferometry and Thermal-RC Kalman Fusion},
  author    = {Nguy{\~{\^e}}n, Tr{\`{\^a}}n C{\^o}ng Huy},
  year      = {2026},
  publisher = {Zenodo},
  doi       = {10.5281/zenodo.25453316},
  url       = {https://doi.org/10.5281/zenodo.25453316}
}

@software{nguyen2026mobilethermo_software,
  title     = {MobileThermo: Hardware-Free Ambient Temperature Change Sensing on Commodity Smartphones},
  author    = {Nguy{\~{\^e}}n, Tr{\`{\^a}}n C{\^o}ng Huy},
  year      = {2026},
  version   = {1.0.3},
  publisher = {Zenodo},
  doi       = {10.5281/zenodo.25453521},
  url       = {https://github.com/NTCHuy/MobileThermo},
  license   = {MIT}
}
```

## License

Released under the **MIT License** — see [LICENSE](LICENSE).