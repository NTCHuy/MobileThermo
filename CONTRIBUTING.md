# Contributing to MobileThermo

1. **Offline-First & Zero Telemetry:** Never add analytics, crash-reporting, ad, or telemetry SDKs; `android.permission.INTERNET` is restricted strictly to optional read-only HTTPS sync of `hardware/phone_profiles.json`.
2. **No Persistent Speech Audio:** Raw microphone buffers must remain strictly transient in RAM. Optional user-triggered `REC` captures may store at most 60 s of `14–21 kHz` band-limited audio (90 dB down below `12.5 kHz`) in RAM and write a shareable ZIP to scoped `cacheDir/exports/` (24 h auto-cleanup) only when exporting.
3. **API Compatibility:** Maintain `minSdk 24` through `targetSdk 35`.
4. **Verification:** Run `./gradlew testDebugUnitTest lintDebug assembleDebug` before opening a Pull Request.
5. **Release Signing:** Tagged GitHub Releases require a single persistent signing keystore stored in Actions secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) so updates install in place without uninstalling:
   ```bash
   keytool -genkeypair -v -keystore release.keystore -alias mobilethermo \
     -keyalg RSA -keysize 4096 -validity 10000
   base64 -w0 release.keystore | gh secret set ANDROID_KEYSTORE_BASE64
   gh secret set ANDROID_KEYSTORE_PASSWORD
   gh secret set ANDROID_KEY_ALIAS
   gh secret set ANDROID_KEY_PASSWORD
   ```
   Never commit `release.keystore` or passwords to git.
