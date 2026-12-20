# Security Policy

MobileThermo processes all acoustic, IMU, and thermal sensor data 100% on-device with zero telemetry upload and `android:allowBackup="false"`. The `INTERNET` permission is used solely for optional read-only HTTPS downloads of `hardware/phone_profiles.json` from GitHub with local caching.
Report security or privacy issues privately via GitHub Security Advisories rather than public issues.
