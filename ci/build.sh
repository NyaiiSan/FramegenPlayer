#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
: "${QAIRT_SDK_ROOT:?Run ci/prepare.sh first}"
cd buildscripts
source include/depinfo.sh
mkdir -p sdk
sdkmanager "platforms;android-$v_sdk_platform" "build-tools;$v_sdk_build_tools" "ndk;$v_ndk_n"
ln -sfn "$ANDROID_HOME" sdk/android-sdk-linux
ln -sfn "$ANDROID_HOME/ndk/$v_ndk_n" "sdk/android-ndk-$v_ndk"
IN_CI=1 ./include/download-deps.sh
DONT_BUILD_RELEASE=1 ./buildall.sh --arch arm64
cd ..
apk=app/build/outputs/apk/default/debug/app-default-arm64-v8a-debug.apk
"$ANDROID_HOME/build-tools/$v_sdk_build_tools/apksigner" verify "$apk"
python3 ci/check_apk.py "$apk"
mkdir -p build/out
cp "$apk" build/out/FrameGen-Elite-debug.apk
(cd build/out && sha256sum *.apk > SHA256SUMS)
