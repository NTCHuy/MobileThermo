# Contributing to MobileThermo

1. **Offline-First & Zero Telemetry:** Never add analytics, crash-reporting, ad, or telemetry SDKs; `android.permission.INTERNET` is restricted strictly to optional read-only HTTPS sync of `hardware/phone_profiles.json`.
2. **No Persistent Audio:** Microphone buffers must remain strictly transient in RAM.
3. **API Compatibility:** Maintain `minSdk 24` through `targetSdk 35`.
4. **Verification:** Run `./gradlew testDebugUnitTest lintDebug assembleDebug` before opening a Pull Request.
