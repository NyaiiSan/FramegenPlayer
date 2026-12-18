#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
: "${QAIRT_SDK_ROOT:?Run ci/prepare.sh first}"
target="${FRAMEGEN_GROUP:-elite}"
case "$target" in elite|gen6) ;; *) exit 2 ;; esac
export FRAMEGEN_GROUP="$target"
mode=debug
if [[ -n "${ANDROID_KEYSTORE:-}" || "${REQUIRE_RELEASE_SIGNING:-0}" == 1 ]]; then
    mode=sign
    : "${ANDROID_KEYSTORE:?Set ANDROID_KEYSTORE to the release keystore}"
    : "${ANDROID_KEY_ALIAS:?Set ANDROID_KEY_ALIAS}"
    : "${ANDROID_KEY_PASSWORD:?Set ANDROID_KEY_PASSWORD}"
    : "${ANDROID_KEYSTORE_PASSWORD:?Set ANDROID_KEYSTORE_PASSWORD}"
    test -s "$ANDROID_KEYSTORE"
elif [[ "${BUILD_UNSIGNED_RELEASE:-0}" == 1 ]]; then
    mode=unsigned
fi

# Actions builds without signing secrets. Keep local signing variables out of
# SDK, native dependency and Gradle processes too.
(
    unset ANDROID_KEYSTORE ANDROID_KEYSTORE_BASE64 ANDROID_KEY_ALIAS ANDROID_KEY_PASSWORD ANDROID_KEYSTORE_PASSWORD
    bash ci/android-sdk.sh
    cd buildscripts
    source include/depinfo.sh
    mkdir -p sdk
    ln -sfn "$ANDROID_HOME" sdk/android-sdk-linux
    ln -sfn "$ANDROID_HOME/ndk/$v_ndk_n" "sdk/android-ndk-$v_ndk"
    IN_CI=1 ./include/download-deps.sh
    if [[ "$mode" == debug ]]; then
        DONT_BUILD_RELEASE=1 ./buildall.sh --arch arm64
    else
        env -u DONT_BUILD_RELEASE ./buildall.sh --arch arm64
    fi
)

if [[ "$mode" != debug ]]; then
    unsigned=app/build/outputs/apk/default/release/app-default-arm64-v8a-release-unsigned.apk
    test -s "$unsigned"
    if [[ "$mode" == sign ]]; then
        bash ci/sign-release.sh "$unsigned"
    else
        python3 ci/check_apk.py "$unsigned"
    fi
    exit 0
fi

source buildscripts/include/depinfo.sh
apk=app/build/outputs/apk/default/debug/app-default-arm64-v8a-debug.apk
"$ANDROID_HOME/build-tools/$v_sdk_build_tools/apksigner" verify "$apk"
python3 ci/check_apk.py "$apk"
mkdir -p build/out
cp "$apk" "build/out/FrameGen-$target-debug.apk"
(cd build/out && sha256sum "FrameGen-$target-debug.apk" > SHA256SUMS)
