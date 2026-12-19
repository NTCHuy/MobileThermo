# MobileThermo — Brand Identity & Visual System

## Positioning
**Precision Acoustic & Thermal Physics Instrument** — *Ambient temperature change, measured from physics alone.*

## Color Tokens (Obsidian Instrument Palette)
| Token | Hex | Role |
|---|---|---|
| Obsidian | `#0B0F14` | Primary canvas background |
| Surface | `#131A22` | Telemetry cards & containers |
| Thermal Cyan | `#38BDF8` | Cooling (`ΔT < 0`) & active acoustic channel |
| Equilibrium Slate | `#94A3B8` | Neutral labels, zero-axis, reticle ticks |
| Warm Amber | `#F59E0B` | Warming (`ΔT > 0`) & motion/caution state |
| Thermal Coral | `#F43F5E` | Steep warming / low confidence |
| Signal Emerald | `#10B981` | Stationary lock / high confidence |

## Typography & UI Rule
- Monospace tabular numerals (`tnum`) for all live readouts (`ΔT`, `T_AMB`, `T_BATT`, `P_SELF`, `SNR`, `IMU VAR`) to prevent horizontal jitter.
- Strictly minimalist instrument interface: zero promotional copy, zero tutorial callouts, zero fake placeholder data.
