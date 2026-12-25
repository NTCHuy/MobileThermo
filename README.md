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
| **Offline-First & Zero Telemetry** | Ships with a built-in list of popular stereo & mono-speaker phones (146 `Build.MODEL` / `Build.DEVICE` mappings; falls back honestly to **Generic Stereo** with a `SET MODEL` badge when unmatched). Uses `INTERNET` solely to fetch `hardware/phone_profiles.json` (4,947 Android phone geometry/material presets across 86 brands derived from GSMArena specs) from GitHub over HTTPS with 24 h TTL & ETag caching — zero analytics, zero cloud upload, and audio stays in RAM unless you press `REC`. A recording keeps at most 60 s of `14–21 kHz` sound (speech frequencies are removed before anything is stored) and leaves the phone only if you share it. | 
| **Honest Uncertainty & Provenance** | Displays `--` whenever a sensor is unavailable and reports explicit hardware states (`HP LOCK`, `NO MIC`, `MUTED`, `SETTLE`, `SWEEP`, `CAL ERR`, `CONFLICT`, `ECHO`, `ERR`, `OFF`). When hardware humidity or pressure sensors are absent, Cramer (1993) assumes standard indoor ISO defaults (`50% RH`, `1013.25 hPa`, `420 ppm CO2`), adds $\sigma_{\mathrm{RH}} = 0.25\text{ K}$ to $U_{95}$, and records sensor provenance in CSV exports. | 
| **Universal Android Support** | Supports `minSdk 24` (Android 7.0) through `targetSdk 35` (Android 15) (pure Kotlin/Compose), keeps the screen awake in-app, auto-disables `T_batt` when a user inputs a reference temperature, and uses hardware `TYPE_AMBIENT_TEMPERATURE`, `TYPE_RELATIVE_HUMIDITY`, or `TYPE_PRESSURE` sensors when present. | 
| **Acoustic Safety Interlocks** | Emits volume-normalized, low-SPL chirps (`HIGH` `14.0–21.0 kHz` by default at $\le -11\text{ to }-25\text{ dBFS}$, audible as a faint hiss; `SILENT` `17.0–21.0 kHz` at $\le -17\text{ to }-31\text{ dBFS}$, inaudible to most adults though children and pets may hear high frequencies), keeps `HIGH` and `SILENT` relative-only while restricting absolute $T_{\mathrm{amb}}$ and atomic 12 s $d_{\mathrm{STMDD}}$ calibration to multipath-gated `WIDE` (`1–21 kHz`), auto-mutes via `AudioDeviceCallback` on external audio devices, stops cleanly with `Status.ERROR` on repeated RX/TX errors, and hard-stops TX/RX in `onStop()`. | 

## System Architecture

```mermaid
flowchart LR
    A["Hybrid FMCW / CW Engine<br/>HIGH 14–21 · SILENT 17–21 · WIDE 1–21 kHz<br/>Cramer (1993) + CIPM-81/91"] --> F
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
| [app/src/main/java/com/mobilethermo/physics/](app/src/main/java/com/mobilethermo/physics/) | Pure-Kotlin AcuTe+ dual-mic FMCW chirp processor (`CrossSpectrumDelayTracker` for relative ΔT, `HIGH`/`SILENT` relative-only & phase-whitened `WIDE` with Bluestein CZT and multipath gating), `Radix2Fft`, Cramer (1993) moist-air acoustics with NaN out-of-range inversion, mono CW fallback lock-in DSP, `BatteryEquilibriumTracker` (`SETTLE` → `LOCKED`), Joseph-form Thermal-RC Kalman filter with cross-checks, and 146-entry hardware catalog matcher | 
| [app/src/main/java/com/mobilethermo/engine/](app/src/main/java/com/mobilethermo/engine/) | Full-duplex 48 / 44.1 kHz `AudioTrack`/`AudioRecord` hybrid FMCW/CW engine (`CHANNEL_IN_STEREO` dual-mic with mono-CW fallback, `LEFT_ONLY` speaker routing, volume-adaptive low-SPL TX, off-main-thread lifecycle, fail-closed RX/TX error handling), battery/ADPF thermal engine, IMU motion gate, and ETag-cached GitHub catalog sync | 
| [app/src/main/java/com/mobilethermo/ui/](app/src/main/java/com/mobilethermo/ui/) | Minimalist obsidian Jetpack Compose telemetry dashboard, `SET REF` / atomic `CAL d` dialog, and dual-trace `Canvas` oscilloscope | 
| [app/src/test/java/com/mobilethermo/](app/src/test/java/com/mobilethermo/) | Deterministic 99-test JVM JUnit4 & Robolectric verification suite (physics, FMCW multipath, silence vs. mono-duplication & glitch recovery, async audio lifecycle, catalog redirects & token matching, Thermal-RC engine stale-snapshot hygiene & RK4 plant, RX/TX error guards, atomic calibration rollback, input/CSV/TTL helpers, and zero-sensor UI checks) | 
| [paper/](paper/) | Typeset 3-page scientific paper ([MobileThermo_Paper.pdf](paper/MobileThermo_Paper.pdf) & [MobileThermo_Paper.tex](paper/MobileThermo_Paper.tex)) | 
| [docs/](docs/) | [Architecture](docs/ARCHITECTURE.md), [Branding](docs/BRANDING.md), and visual assets | 
| [AUDIT_REPORT.md](AUDIT_REPORT.md) | v1.0.8–v1.0.4 audit remediation & verification report (with historical v1.0.0 summary) | 

## Quick Start & Build

### Download Prebuilt APK

Grab the latest signed R8-minified release APK from [GitHub Releases](https://github.com/NTCHuy/MobileThermo/releases).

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

Commodity smartphones rarely include dedicated ambient temperature sensors, yet nearly all devices possess a loudspeaker, microphone, battery thermistor, power-management telemetry, and an inertial measurement unit (IMU). We present **MobileThermo**, an open-source, offline-first Android application (API 24–35; on-device sensing with optional read-only HTTPS device-catalog sync and zero telemetry upload) that detects surrounding ambient temperature changes ($\Delta T$) using only ordinary smartphone components. MobileThermo fuses two physically complementary sensing channels: (1) near-ultrasonic dual-mic FMCW / CW acoustic phase interferometry (`HIGH` 14.0–21.0 kHz default and `SILENT` 17.0–21.0 kHz, relative-only; opt-in `WIDE` 1.0–21.0 kHz for absolute $d_{\mathrm{STMDD}}$ calibration and multipath-gated $T_{\mathrm{amb}}$) governed by the exact Cramer (1993) moist-air sound-speed equation and Davis (1992) CIPM-81/91 water-vapor model, yielding $S_\phi = 0.0784\text{ rad/K}$ ($4.49^\circ/\text{K}$) and an unambiguous $2\pi$ span of $80.2\text{ K}$ at $L = 14\text{ cm}, f_0 = 18\text{ kHz}, T_0 = 20^\circ\text{C}$; and (2) a Joseph-form zero-order-hold (ZOH) two-state Thermal-RC Kalman filter that deconvolves electrical self-heating from battery thermistor readings to anchor slow thermal drift. An IMU motion and posture gate with 450 ms calm-dwell hysteresis, multipath/out-of-range rejection, and battery cross-checks protect the acoustic channel. Under an explicit analytical error budget at 30 dB post-integration SNR, the combined $1\sigma$ indoor relative uncertainty is $0.44\text{ K}$. We detail the exact thermodynamic derivation, Android audio/sensor architecture, deterministic pure-JVM and Robolectric verification suite (99 tests), and physical confounders (humidity, airflow, multipath). No fabricated laboratory data are reported; physical chamber validation remains future work.

#### 1. Introduction

Ambient air temperature is among the most fundamental physical variables for human comfort, building HVAC feedback, microclimate mapping, and thermal safety, yet fewer than 1% of modern smartphones include an exposed ambient thermistor. Internal battery and SoC thermistors sit inside thermally insulated chassis where CPU, display, radio, and battery-charging dissipation elevate sensor readings by $2\text{–}15^\circ\text{C}$ above ambient air [\[2\]](#ref-2), [\[5\]](#ref-5), [\[7\]](#ref-7). Conversely, acoustic sensing exploits the strong dependence of the speed of sound in air on absolute temperature [\[1\]](#ref-1), enabling near-instantaneous response to air-temperature transients using only the built-in speaker and microphone [\[8\]](#ref-8), [\[9\]](#ref-9).

MobileThermo unifies these two modalities in a transparent, reproducible, offline-first Android instrument built in Kotlin and Jetpack Compose. Its core contributions are:

1. **Exact Moist-Air Acoustic Phase Interferometry:** Dual-mic FMCW processing with mono Hann-windowed I/Q CW fallback and wrapped double-precision phase accumulators (immune to long-run precision loss over $10^7+$ samples) coupled to Cramer's 16-term equation [\[1\]](#ref-1) with NaN out-of-range inversion guards.

2. **Joseph-Form ZOH Thermal-RC Kalman Anchor:** A two-state Kalman filter with OEM-agnostic battery current normalization ($`\mu\text{A}/\text{mA}`$), continuous plug/unplug self-heating power modeling, and guaranteed positive semi-definite covariance updates.

3. **IMU Posture Gating & Honest Uncertainty:** A 450 ms calm-dwell motion gate, relock re-anchoring, multipath and battery cross-checks, and real-time 95% expanded uncertainty ($U_{95}$) that explicitly penalizes charging, hand-holding, wind, assumed humidity, multipath, and sensor conflict.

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

where $`a_0 \dots a_{15}`$ are Cramer's 16 empirical coefficients (implemented verbatim in `CramerAcoustics.kt`) and $`x_w = \mathrm{RH}\cdot f(p,T)\cdot p_{\mathrm{sv}}(T)/p`$ is computed via the Davis (1992) CIPM-81/91 saturation vapor pressure and enhancement factor. When hardware hygrometer or barometer sensors are absent, standard indoor ISO atmosphere assumptions ($`50\%`$ RH, $`1013.25\text{ hPa}`$, $`420\text{ ppm CO}_2`$) are disclosed and penalized by $`\sigma_{\mathrm{RH}} = 0.25\text{ K}`$ in $`U_{95}`$. At $`T_0 = 20^\circ\text{C}`$, Eq. (1) yields $`c_0 = 343.985\text{ m/s}`$ and $`(\partial c / \partial T)_{x_w} = 0.5858\text{ m/(s}\cdot\text{K)}`$ (vs. $`(\partial c/\partial T)_{\mathrm{RH}} = 0.625\text{ m/(s}\cdot\text{K)}`$ at constant RH).

##### 2.2 Near-Ultrasonic Phase Interferometry

For a speaker-to-microphone acoustic propagation path of length $L$ (typically $0.10\text{–}0.15\text{ m}$ across a stereo chassis), a temperature change of $\Delta T = 0.1\text{ K}$ alters time-of-flight by only $\Delta\tau \approx 69.3\text{ ns}$ — requiring $>14.4\text{ MHz}$ sampling for direct pulse ToF. Instead, MobileThermo radiates a low-amplitude chirp in `14.0–21.0 kHz` (`HIGH`, $\le -11\text{ to }-25\text{ dBFS}$, faintly audible; `SILENT` `17.0–21.0 kHz` at $\le -17\text{ to }-31\text{ dBFS}$ is inaudible to most adults, though children and pets may still perceive it) and tracks the inter-microphone delay over ~170 ms windows at $48\text{ kHz}$ [\[3\]](#ref-3), [\[4\]](#ref-4):

```math
\Delta\phi = 2\pi f_0 L \left(\frac{1}{c_0} - \frac{1}{c(T)}\right) \approx \underbrace{\frac{2\pi f_0 L}{c_0^2}\left(\frac{\partial c}{\partial T}\right)_{x_w}}_{S_\phi} \Delta T
```

The delay change is a weighted fit of the $\text{far}\times\text{conj}(\text{near})$ cross-spectrum against a stored reference, so it needs neither chirp synchronization nor phase unwrapping. Because 7 kHz and 4 kHz bandwidth cannot resolve close reflections ($c/B = 4.9$ and $8.6\text{ cm}$), `HIGH` and `SILENT` output relative $\Delta T$ only; direct beat-frequency $T_{\mathrm{amb}}$ and atomic $d_{\mathrm{STMDD}}$ calibration are restricted strictly to multipath-gated `WIDE` (1–21 kHz, $B = 20\text{ kHz}$).

**Table I — Exact Acoustic Phase Sensitivity (**$T_0 = 20^\circ\text{C}$**,** $50\%$ **RH,** $c_0 = 343.985\text{ m/s}$**):**

| $L$ (cm) | $f_0$ (kHz) | $S_\phi$ (rad/K) | $S_\phi$ ($^\circ$/K) | $2\pi$ Span (K) | 
| ----- | ----- | ----- | ----- | ----- | 
| 10 | 18.0 | 0.0560 | 3.21 | 112.2 | 
| 12 | 18.0 | 0.0672 | 3.85 | 93.5 | 
| **14** | **18.0** | **0.0784** | **4.49** | **80.2** | 
| 14 | 19.0 | 0.0827 | 4.74 | 75.9 | 

##### 2.3 Joseph-Form ZOH Thermal-RC Kalman Estimator

Acoustic phase interferometry measures relative $\Delta T$ with sub-second responsiveness but must be gated during device motion. Following Overeem et al. [\[2\]](#ref-2), Chau [\[6\]](#ref-6), and He et al. [\[7\]](#ref-7), MobileThermo models battery temperature $T_b(t)$ via a lumped first-order thermal RC network (nominal $R_{\mathrm{th}} = 4.2\text{ K/W}$, $\tau = R_{\mathrm{th}} C_{\mathrm{th}} = 900\text{ s}$):

```math
C_{\mathrm{th}}\frac{dT_b}{dt} = -\frac{T_b - T_{\mathrm{amb}}}{R_{\mathrm{th}}} + P_{\mathrm{self}}(t)
```

Discretizing with exact zero-order hold over $`\Delta t`$ ($`\alpha = e^{-\Delta t/\tau}`$) yields the 2-state Kalman model $`\mathbf{x}_k = [T_{b,k},\, T_{\mathrm{amb},k}]^\top`$ with scalar battery-thermistor observation $`y_k = [1,\,0]\mathbf{x}_k + v_k`$:

```math
\mathbf{x}_k = \begin{bmatrix} \alpha & 1-\alpha \\ 0 & 1 \end{bmatrix}\mathbf{x}_{k-1} + \begin{bmatrix} (1-\alpha)R_{\mathrm{th}} \\ 0 \end{bmatrix} P_{\mathrm{self},k-1} + \mathbf{w}_k
```

Self-heating power $`P_{\mathrm{self}}`$ combines continuous display/SoC baseline power, Joule dissipation ($`I^2 R_{\mathrm{int}}`$), and charger conversion loss across plug/unplug transitions. Measurement noise $`R_{\mathrm{meas}}`$ inflates $`6\times`$ during charging and $`4\times`$ when hand-held. Covariance updates use the numerically stable Joseph form $`\mathbf{P}_k = (\mathbf{I}-\mathbf{K}\mathbf{H})\mathbf{P}_k^-(\mathbf{I}-\mathbf{K}\mathbf{H})^\top + \mathbf{K}R_{\mathrm{meas}}\mathbf{K}^\top`$ with positive semi-definite clamping.

#### 3. System Architecture & Motion Gating

* **Audio Pipeline:** Probes `UNPROCESSED` → `CAMCORDER` → `VOICE_RECOGNITION` with `CHANNEL_IN_STEREO` dual-mic **FMCW chirp** capture (`HIGH` `14.0–21.0 kHz` default and `SILENT` `17.0–21.0 kHz`, relative $\Delta T$ only; opt-in `WIDE` `1.0–21.0 kHz`). Relative $\Delta T$ is fitted from the far/near cross-spectrum against a stored reference, weighted by the in-band noise of each frame (`CrossSpectrumDelayTracker`), so it needs no chirp sync or phase unwrapping and recovers changes that happened while the gate was closed. While something close to the phone disturbs the early echoes (excluding lag-0 chassis leakage), $\Delta T$ is held and `ECHO · HOLD` is shown. Absolute beat analysis uses analytic-envelope FFT chirp sync, regularized reciprocal EQ, impulsive sub-window clamping, Hann DC notch, bidirectional midpoint Bluestein CZT Zoom-DFT with `SILENT` low-frequency polarity-voting floor, brother-peak MAP selection (`WIDE`), joint two-tone chassis-leak fitting plus split-half ($\pm 18\text{ Hz}$) and Hann-mainlobe residual gating against a per-phone echo fingerprint (`WIDE`), NaN out-of-range Cramer inversion, atomic 12 s `WIDE` $d_{\text{STMDD}}$ calibration (rollback on cancel/mono/error; `SET REF` offline anchor disables `T_batt`), mono `14.0–20.5 kHz` (`SILENT`: `17.0 kHz` and up, re-sweeping automatically on `SILENT` transitions) CW fallback, transient glitch hold with 5-frame / underrun re-anchor, and fail-closed `Status.ERROR` handling on repeated RX/TX read/write errors. An optional `REC` button (`UltrasonicRecorder`) keeps up to 60 s of the microphone signal after a symmetric-tap linear-phase `14–21 kHz` band-pass (90 dB down below `12.5 kHz`) and shares it as a WAV together with the telemetry CSV. Keeps screen awake in-app, auto-mutes via `AudioDeviceCallback` on external audio devices (including wired/USB/BT/HDMI/line outputs as a safety-first interlock), serializes start/stop off the main thread (`MT-AudioLifecycle`) with a `released` shutdown guard, and hard-stops TX/RX/IMU in `onStop()`.

* **Motion Gating & Cross-Checks:** Rolling 25-sample linear acceleration variance ($`\sigma_a^2`$) and gyroscope norm ($`\|\boldsymbol{\omega}\|`$) close the acoustic gate when moving ($`\sigma_a^2 > 0.08`$ or $`\|\boldsymbol{\omega}\| > 0.28\text{ rad/s}`$) and require 450 ms calm dwell to reopen. Fusion preserves learned battery-level offsets across acoustic dropouts, cross-checks acoustic $T_{\mathrm{amb}}$ against battery/HW estimates and prior innovation, and caps confidence $\le 45$ on multipath or conflict.

* **Honest Uncertainty:** Expanded uncertainty is

```math
U_{95} = 1.96\sqrt{P_{\mathrm{amb}} + \sigma_{\mathrm{ac}}^2 + \sigma_{\mathrm{chg}}^2 + \sigma_{\mathrm{hand}}^2 + \sigma_{\mathrm{wind}}^2 + \sigma_{\mathrm{RH}}^2 + \sigma_{\mathrm{mp}}^2 + \sigma_{\mathrm{conf}}^2 + \sigma_{\mathrm{cal}}^2}
```

with $`\sigma_{\mathrm{ac}}^2 = \sigma_{\Delta T}^2 + (0.10\,\Delta T)^2`$ (drift-free dual-mic tracker plus uncalibrated path-gain uncertainty), $`\sigma_{\mathrm{chg}} = 0.90\text{ K}`$, $`\sigma_{\mathrm{hand}} = 0.85\text{ K}`$ ($`0.35\text{ K}`$ calibrated `WIDE`, $`0.60\text{ K}`$ moving), $`\sigma_{\mathrm{wind}} = 1.20\text{ K}`$, $`\sigma_{\mathrm{RH}} = 0.25\text{ K}`$ (absent hygrometer), $`\sigma_{\mathrm{mp}} = 1.50\text{ K}`$ (multipath), $`\sigma_{\mathrm{conf}} = \mathrm{clip}(0.35|\Delta T_{\mathrm{conf}}|, 1.5, 6.0)\text{ K}`$, and $`\sigma_{\mathrm{cal}}`$ ($`\le 0.35\text{ K}`$ dual-mic, $`\le 0.80\text{ K}`$ mono).

#### 4. Analytical Error Budget & Verification

Because physical thermal-chamber validation is outside the scope of this software release, Table II reports a transparent, formula-derived indoor relative $`\Delta T`$ error budget ($`L = 14\text{ cm}, f_0 = 18\text{ kHz}, S_\phi = 0.0784\text{ rad/K}`$). Software correctness is verified via 99 deterministic JVM & Robolectric JUnit tests: Cramer sound-speed/humidity, NaN out-of-range inversion checks, Radix-2 FFT and dual-mic `HIGH`/`SILENT`/`WIDE` FMCW beat-frequency, Bluestein CZT, heavy-leakage polarity voting and close-echo hold, silence vs. mono-duplication discrimination, 30% $+3\text{ cm}$ echo multipath flagging/rejection, amplitude-jump gating, unlocked-frame underrun flag preservation, wind discrimination, $`d_{\text{STMDD}}`$ calibration, mono CW lock-in and $`10.08\times 10^6`$-sample wrapped-phase precision, `AcousticReadGuardTest` RX/TX error-stop logic, `AcousticLifecycleTest` released-engine and mono `SILENT` guards, `UltrasonicRecorderTest` 90 dB speech rejection, OEM $`\mu\text{A}/\text{mA}`$ battery current (`CURRENT_AVERAGE` disambiguation) and `SETTLE` → `LOCKED` checks, `ThermalRcEngineTest` stale-snapshot reset hygiene, RK4 thermal-plant convergence, 146-entry catalog auto-matching (defaulting honestly to `Generic Stereo`), `PhoneCatalogRepositoryTest` redirect validation, fail-closed IMU/stop/zero-sensor checks, atomic calibration rollback, input/CSV/TTL helpers, and sensor-fusion dropout/conflict gating.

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

Acoustic thermometry is fundamentally subject to three physical confounders: (1) *airflow*, where a $0.586\text{ m/s}$ parallel breeze mimics a $1\text{ K}$ temperature shift; (2) *humidity*, where a $47\%$ RH jump at $20^\circ\text{C}$ shifts $c$ by $\sim 0.59\text{ m/s}$ ($\approx 1\text{ K}$ apparent error unless compensated); and (3) *dynamic multipath* from nearby moving objects [\[8\]](#ref-8), [\[9\]](#ref-9). Thermal-RC absolute accuracy degrades during fast charging, pocket/hand contact, or strong HVAC transients. A face within about 20 cm shifts the acoustic reading by several kelvin, so $\Delta T$ is held meanwhile and a breath at close range cannot be measured. Echo tests use synthetic dual-mic waveforms; the hold was also checked against one recording from a Redmi Note 13. MobileThermo mitigates these risks through IMU gating, multipath/conflict rejection, and honest real-time uncertainty disclosure.

#### References

1. <a id="ref-1"></a>O. Cramer, *"The variation of the specific heat ratio and the speed of sound in air with temperature, pressure, humidity, and* $\text{CO}_2$ *concentration,"* J. Acoust. Soc. Am., vol. 93, no. 5, pp. 2510–2516, 1993. [doi:10.1121/1.405827](https://doi.org/10.1121/1.405827)

2. <a id="ref-2"></a>A. Overeem, J. C. R. Robinson, H. Leijnse, G. J. Steeneveld, B. K. P. Horn, and R. Uijlenhoet, *"Crowdsourcing urban air temperatures from smartphone battery temperatures,"* Geophys. Res. Lett., vol. 40, no. 15, pp. 4081–4085, 2013. [doi:10.1002/grl.50786](https://doi.org/10.1002/grl.50786)

3. <a id="ref-3"></a>W. Wang, A. X. Liu, and K. Sun, *"Device-free gesture tracking using acoustic signals,"* in Proc. ACM MobiCom, 2016, pp. 82–94. [doi:10.1145/2973750.2973764](https://doi.org/10.1145/2973750.2973764)

4. <a id="ref-4"></a>S. Yun, Y.-C. Chen, H. Zheng, L. Qiu, and W. Mao, *"Strata: Fine-grained acoustic-based device-free tracking,"* in Proc. ACM MobiSys, 2017, pp. 15–28. [doi:10.1145/3081333.3081356](https://doi.org/10.1145/3081333.3081356)

5. <a id="ref-5"></a>J. Breda, A. Trivedi, C. Wijesundara, P. Bovornkeeratiroj, D. Irwin, P. Shenoy, and J. Taneja, *"Hot or Not: Leveraging Mobile Devices for Ubiquitous Temperature Sensing,"* in Proc. ACM BuildSys, 2019, pp. 41–50. [doi:10.1145/3360322.3360856](https://doi.org/10.1145/3360322.3360856)

6. <a id="ref-6"></a>N. H. Chau, *"Estimation of air temperature using smartphones in different contexts,"* J. Inf. Telecommun., vol. 3, no. 4, pp. 494–507, 2019. [doi:10.1080/24751839.2019.1634869](https://doi.org/10.1080/24751839.2019.1634869)

7. <a id="ref-7"></a>L. He, Y. Lee, and K. G. Shin, *"Mobile device batteries as thermometers,"* Proc. ACM IMWUT, vol. 4, no. 1, Art. 12, 2020. [doi:10.1145/3381015](https://doi.org/10.1145/3381015)

8. <a id="ref-8"></a>C. Cai, Z. Chen, H. Pu, L. Ye, M. Hu, and J. Luo, *"AcuTe: Acoustic thermometer empowered by a single smartphone,"* in Proc. ACM SenSys, 2020, pp. 28–41. [doi:10.1145/3384419.3430714](https://doi.org/10.1145/3384419.3430714)

9. <a id="ref-9"></a>C. Cai, H. Pu, L. Ye, H. Jiang, and J. Luo, *"Active acoustic sensing for 'hearing' temperature under acoustic interference,"* IEEE Trans. Mobile Comput., vol. 22, no. 2, pp. 661–673, 2023. [doi:10.1109/TMC.2021.3096792](https://doi.org/10.1109/TMC.2021.3096792)

</details>

## Verification & Audit

* **JVM Physics, Catalog & Robolectric Suite (99 tests):** Deterministic unit tests covering `AcousticPhysicsTest`, `FmcwChirpProcessorTest`, `AcousticReadGuardTest`, `AcousticLifecycleTest`, `UltrasonicRecorderTest`, `RecordingControlsTest`, `ThermalRcModelTest`, `ThermalRcEngineTest`, `SensorFusionTest`, `DeviceHardwareCatalogTest`, `PhoneCatalogRepositoryTest`, `MotionGateEngineTest`, and `ZeroSensorDriftScreenshotTest`.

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
  version   = {1.0.8},
  publisher = {Zenodo},
  doi       = {10.5281/zenodo.25453521},
  url       = {https://github.com/NTCHuy/MobileThermo},
  license   = {MIT}
}
```

## License

Released under the **MIT License** — see [LICENSE](LICENSE).