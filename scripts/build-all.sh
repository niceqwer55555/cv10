#!/usr/bin/env bash
# SPDX-License-Identifier: BSL-1.0
# Offline build of all Monado CV10 artifacts that can be built on Linux:
#   - outOfProcess release APK, arm64-v8a and armeabi-v7a
#   - outOfProcess "full" release APK (arm64-v8a, bundles vendor/cv10-kit-sdk
#     and vendor/cv10-models recovered by tools/extract-assets/)
#   - Khronos OpenXR Runtime Broker 1.0.0 APK (from vendor/)
# The Windows-only gamepad zip is built by scripts/build-gamepad.ps1.
#
# Usage:
#   ./scripts/build-all.sh                       # build everything Linux can build
#   OUT_DIR=... TAG=... ./scripts/build-all.sh   # customize output/tag
#   GAMEPAD_ZIP=/path/to.zip ./scripts/build-all.sh  # include prebuilt gamepad zip
#   ./scripts/build-all.sh --checksums-only      # only (re)generate SHA256SUMS
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

OUT_DIR="${OUT_DIR:-$ROOT/build/dist}"
TAG="${TAG:-cv10-$(date -u +%Y%m%d-%H%M%S)}"
mkdir -p "$OUT_DIR"

sha() {
    if command -v sha256sum >/dev/null 2>&1; then sha256sum "$@"
    elif command -v shasum >/dev/null 2>&1; then shasum -a 256 "$@"
    else echo "ERROR: need sha256sum or shasum" >&2; exit 1; fi
}

if [ "${1:-}" = "--checksums-only" ]; then
    (cd "$OUT_DIR" && sha *.apk *.zip *.tar.gz > SHA256SUMS 2>/dev/null || sha *.apk > SHA256SUMS)
    echo "Wrote $OUT_DIR/SHA256SUMS"
    cat "$OUT_DIR/SHA256SUMS"
    exit 0
fi

: "${ANDROID_HOME:=${ANDROID_SDK_ROOT:-}}"
if [ -z "$ANDROID_HOME" ]; then
    echo "ERROR: set ANDROID_HOME (or ANDROID_SDK_ROOT) to an Android SDK" >&2
    exit 1
fi
if ! command -v python3 >/dev/null 2>&1; then echo "ERROR: python3 required" >&2; exit 1; fi
if ! command -v glslangValidator >/dev/null 2>&1; then
    echo "ERROR: glslangValidator required (apt install glslang-tools)" >&2
    exit 1
fi

BT="$ANDROID_HOME/build-tools/36.0.0"
if [ ! -x "$BT/zipalign" ] || [ ! -x "$BT/apksigner" ]; then
    echo "ERROR: build-tools 36.0.0 missing at $BT (sdkmanager 'build-tools;36.0.0')" >&2
    exit 1
fi
EIGEN_DIR="${EIGEN_DIR:-/usr/share/eigen3/cmake}"
if [ ! -f "$EIGEN_DIR/Eigen3Config.cmake" ]; then
    echo "ERROR: Eigen3Config.cmake not found at $EIGEN_DIR (apt install libeigen3-dev)" >&2
    exit 1
fi

# ---------- signing key: official cert from env, else ephemeral debug key ----------
SIGN_KEY="$ROOT/build/signing.jks"
mkdir -p "$(dirname "$SIGN_KEY")"
if [ -n "${CV10_KEYSTORE_BASE64:-}" ]; then
    echo "$CV10_KEYSTORE_BASE64" | base64 -d > "$SIGN_KEY"
    KS_PASS="pass:${CV10_KEYSTORE_PASSWORD}"
    KS_ALIAS="${CV10_KEY_ALIAS:-androiddebugkey}"
    KEY_PASS="pass:${CV10_KEY_PASSWORD:-$CV10_KEYSTORE_PASSWORD}"
    echo "[sign] using official keystore from environment"
else
    keytool -genkeypair -keystore "$SIGN_KEY" -alias androiddebugkey \
        -storepass android -keypass android -keyalg RSA -keysize 2048 \
        -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
    KS_PASS="pass:android"; KS_ALIAS="androiddebugkey"; KEY_PASS="pass:android"
    echo "[sign] no certificate configured; using temporary debug key"
fi

align_and_sign() {
    local unsigned="$1" out="$2" tmp="$OUT_DIR/.aligned.tmp.apk"
    "$BT/zipalign" -f -P 16 4 "$unsigned" "$tmp"
    "$BT/apksigner" sign --ks "$SIGN_KEY" --ks-key-alias "$KS_ALIAS" \
        --ks-pass "$KS_PASS" --key-pass "$KEY_PASS" --v4-signing-enabled false \
        --out "$out" "$tmp"
    "$BT/apksigner" verify --verbose --print-certs "$out" > "${out}.signature.txt"
    "$BT/zipalign" -c -P 16 4 "$out"
    rm -f "$tmp"
}

printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$ROOT/local.properties"
chmod +x "$ROOT/gradlew"

# Keep libopenxr_monado.so on c++_static: with a DT_NEEDED on libc++_shared.so the
# OpenXR loader's dlopen namespace cannot resolve it and ALVR fails to load the
# runtime. The stock OpenCV AAR's Prefab target forces c++_shared ([CXX1212]), so
# use the Prefab-stripped AAR below and ship libc++_shared.so only as a standalone
# library for OpenCV's JNI layer. The LED template is bundled separately so 6DoF
# tracking starts even without the full (20 MB) kit SDK.
GRADLE_COMMON=(
    --no-daemon --max-workers 4
    "-PpythonBinary=$(command -v python3)"
    "-PeigenCMakeDir=$EIGEN_DIR"
    "-Pcv10LauncherPreview=true"
    "-Pcv10UvcSrc=$ROOT/vendor/UVCCamera"
    "-Pcv10OpencvAar=$ROOT/vendor/opencv/opencv-4.12.0-noprefab.aar"
    "-Pcv10OpencvSharedStl=$ROOT/vendor/opencv/libcxx"
    "-Pcv10KitLedTemplate=$ROOT/vendor/cv10-kit-sdk/hand-config.bin"
)

UNSIGNED="src/xrt/targets/openxr_android/build/outputs/apk/outOfProcess/release/openxr_android-outOfProcess-release-unsigned.apk"

build_cv10() {
    local abi="$1" name="$2"; shift 2
    echo "==> Building $name ($abi)"
    ./gradlew "${GRADLE_COMMON[@]}" "$@" "-Pcv10Abi=$abi" \
        :src:xrt:targets:openxr_android:packageOutOfProcessRelease >/dev/null
    align_and_sign "$UNSIGNED" "$OUT_DIR/$name"
    rm -f "$UNSIGNED"
}

# ---------- 1) normal build, both ABIs ----------
build_cv10 arm64-v8a   "Monado-CV10-$TAG-arm64-v8a.apk"
build_cv10 armeabi-v7a "Monado-CV10-$TAG-armeabi-v7a.apk"

# ---------- 2) full build: bundle recovered kit assets + controller models ----------
if [ -d "$ROOT/vendor/cv10-kit-sdk" ] && [ -d "$ROOT/vendor/cv10-models" ]; then
    build_cv10 arm64-v8a "Monado-CV10-$TAG-full-arm64-v8a.apk" \
        "-Pcv10KitSdkAssets=$ROOT/vendor" \
        "-Pcv10KitControllerModelDir=$ROOT/vendor/cv10-models" \
        "-Pcv10ControllerModel=$ROOT/vendor/cv10-models/cf20.glb"
else
    echo "WARNING: vendor kit assets/models missing; skipping full build" >&2
fi

# ---------- 3) Khronos Broker (offline source in vendor/) ----------
BROKER="$ROOT/vendor/Khronos-OpenXR-Android-Broker"
if [ -f "$BROKER/gradlew" ]; then
    echo "==> Building Khronos OpenXR Runtime Broker 1.0.0"
    printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$BROKER/local.properties"
    chmod +x "$BROKER/gradlew"
    (cd "$BROKER" && ./gradlew --no-daemon --max-workers 4 \
        installable_runtime_broker:assembleOfficialRelease >/dev/null)
    B_UNSIGNED=$(find "$BROKER/installable_runtime_broker/build/outputs/apk/official/release" \
        -name '*-unsigned.apk' | head -1)
    if [ -z "$B_UNSIGNED" ]; then echo "ERROR: broker unsigned APK not found" >&2; exit 1; fi
    align_and_sign "$B_UNSIGNED" "$OUT_DIR/Khronos-OpenXR-Runtime-Broker-1.0.0.apk"
else
    echo "WARNING: broker source missing at $BROKER; skipping" >&2
fi

# ---------- 4) optional prebuilt Windows gamepad zip ----------
if [ -n "${GAMEPAD_ZIP:-}" ] && [ -f "$GAMEPAD_ZIP" ]; then
    cp "$GAMEPAD_ZIP" "$OUT_DIR/Monado-CV10-Gamepad-Windows-x64.zip"
    echo "==> Included gamepad zip from $GAMEPAD_ZIP"
fi

rm -f "$SIGN_KEY"

# ---------- 5) source snapshot (tracked source + vendored offline assets) ----------
SRC_NAME="Monado-CV10-$TAG-source"
SRC_STAGE="$OUT_DIR/.source-stage"
rm -rf "$SRC_STAGE" && mkdir -p "$SRC_STAGE/$SRC_NAME"
if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    # Exact snapshot of the commit being built; tracked vendor/ assets included.
    # apk/archive/ holds old release APKs (~265 MB), not source — excluded.
    git ls-tree -r -z --name-only HEAD | grep -zv '^apk/archive/' | tar --null -T - -cf - | tar -xf - -C "$SRC_STAGE/$SRC_NAME"
    echo "$TAG (HEAD $(git rev-parse HEAD))" > "$SRC_STAGE/$SRC_NAME/BUILD_INFO.txt"
else
    echo "WARNING: not a git repo; archiving working tree (excluding build artifacts)" >&2
    tar --exclude=.git --exclude=build -cf - . | tar -xf - -C "$SRC_STAGE/$SRC_NAME"
fi
tar -czf "$OUT_DIR/$SRC_NAME.tar.gz" -C "$SRC_STAGE" "$SRC_NAME"
rm -rf "$SRC_STAGE"
echo "==> Packed source snapshot: $SRC_NAME.tar.gz"

# ---------- checksums ----------
(cd "$OUT_DIR" && sha *.apk *.zip *.tar.gz > SHA256SUMS 2>/dev/null || sha *.apk > SHA256SUMS)
echo "==> Done. Artifacts in $OUT_DIR (tag $TAG):"
ls -lh "$OUT_DIR"
echo "==> SHA256SUMS:"
cat "$OUT_DIR/SHA256SUMS"
