# Khronos OpenXR Android Runtime Broker

- Upstream: https://github.com/KhronosGroup/OpenXR-Android-Broker
- Imported ref: `release-1.0.0` (commit 7ff16ad8)
- Purpose: builds `Khronos-OpenXR-Runtime-Broker-1.0.0.apk` offline.
- Build task: `installable_runtime_broker:assembleOfficialRelease`
- Package: `org.khronos.openxr.runtime_broker`, versionName 1.0.0 (versionCode 6).
- Note: upstream release APK is signed by Khronos' release key, which is not
  distributed. Local/CI builds use a debug key, so the signature differs from
  the official APK even though the source is identical.
