#!/usr/bin/env bash
# Run from the repository root. Also used by standalone native builds.
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
source buildscripts/include/depinfo.sh

missing_packages() {
    missing=()
    [[ -f "$ANDROID_HOME/platforms/android-$v_sdk_platform/android.jar" ]] ||
        missing+=("platforms;android-$v_sdk_platform")
    [[ -x "$ANDROID_HOME/build-tools/$v_sdk_build_tools/apksigner" ]] ||
        missing+=("build-tools;$v_sdk_build_tools")
    [[ -x "$ANDROID_HOME/ndk/$v_ndk_n/ndk-build" ]] ||
        missing+=("ndk;$v_ndk_n")
}

missing_packages
if (( ${#missing[@]} == 0 )); then
    echo "Android SDK $v_sdk_platform, Build Tools $v_sdk_build_tools and NDK $v_ndk_n are installed."
    exit 0
fi

# Hosted runners can have the command-line tools installed outside PATH.
manager=$(command -v sdkmanager || true)
for candidate in "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
                 "$ANDROID_HOME"/cmdline-tools/*/bin/sdkmanager; do
    if [[ -x "$candidate" ]]; then
        manager=$candidate
        break
    fi
done
if [[ -z "$manager" ]]; then
    echo "Cannot install ${missing[*]}: sdkmanager not found under $ANDROID_HOME/cmdline-tools or on PATH." >&2
    exit 1
fi
echo "Installing ${missing[*]} with $manager"
"$manager" --sdk_root="$ANDROID_HOME" "${missing[@]}"
missing_packages
if (( ${#missing[@]} )); then
    echo "Android packages still missing under $ANDROID_HOME: ${missing[*]}" >&2
    exit 1
fi
