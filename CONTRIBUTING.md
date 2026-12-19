# Contributing to MobileThermo

1. **Zero Internet Permission:** Never add `android.permission.INTERNET` or any network/analytics SDK.
2. **No Persistent Audio:** Microphone buffers must remain strictly transient in RAM.
3. **API Compatibility:** Maintain `minSdk 24` through `targetSdk 35`.
4. **Verification:** Run `./gradlew testDebugUnitTest lintDebug assembleDebug` before opening a Pull Request.
