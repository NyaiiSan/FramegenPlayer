#!/usr/bin/env bash
set -euo pipefail
source buildscripts/include/depinfo.sh
tools="$ANDROID_HOME/build-tools/$v_sdk_build_tools"
apk="${1:?Provide an unsigned APK}"
test -x "$tools/apksigner"
"$tools/zipalign" -c 4 "$apk"
badging=$("$tools/aapt" dump badging "$apk")
if [[ "$badging" != "package: name='dev.framegen.player' "* || "$badging" == *application-debuggable* ]]; then
    echo "Expected a non-debuggable FrameGen APK" >&2
    exit 1
fi
if "$tools/apksigner" verify "$apk" >/dev/null 2>&1; then
    echo "APK is already signed" >&2
    exit 1
fi
python3 ci/check_apk.py "$apk"
