#!/usr/bin/env bash
# Run from the repository root on Ubuntu x86_64, with Android SDK preinstalled.
set -euo pipefail
export GITHUB_WORKSPACE="${GITHUB_WORKSPACE:-$PWD}"
scratch="$GITHUB_WORKSPACE/.local/ci"
export FRAMEGEN_GROUP="${FRAMEGEN_GROUP:-elite}"
case "$FRAMEGEN_GROUP" in
    elite) version=2.42.0.251225 ;;
    gen6) version=2.51.1.261002 ;;
    *) exit 2 ;;
esac
sdk="$scratch/qairt/$version"
mkdir -p "$scratch"
cd "$scratch"
download() {
    if [[ -n ${FRAMEGEN_SOURCE_CACHE:-} ]]; then
        python3 "$GITHUB_WORKSPACE/ci/source_cache.py" file "$@"
        return
    fi
    curl --retry 3 --fail --location --silent --show-error --output "$2" "$1"
    if [[ -n "${3:-}" ]]; then
        echo "$3  $2" | sha256sum -c -
    fi
}
download "https://softwarecenter.qualcomm.com/api/download/software/sdks/Qualcomm_AI_Runtime_Community/All/$version/v$version.zip" qairt.zip
unzip -oq qairt.zip "qairt/$version/include/*" "qairt/$version/bin/x86_64-linux-clang/*" \
    "qairt/$version/lib/python/*" "qairt/$version/lib/x86_64-linux-clang/*" \
    "qairt/$version/lib/aarch64-android/*" "qairt/$version/lib/hexagon-v*/unsigned/libQnnHtpV*Skel.so" \
    "qairt/$version/share/*"
test -f "$sdk/include/QNN/QnnInterface.h"
download "https://huggingface.co/NihilDigit/anvil/resolve/main/onnx/D_unet_v3bs_nomv_1080p.onnx" \
    D_unet_v3bs_nomv_1080p.onnx 65e871aed25b331e3a3747cf9019942121a94af71997476f5804a24b768cd0d8
base=https://raw.githubusercontent.com/NihilDigit/mpv-android-anvil/1efc82739f6f7034cd63e7ee8b3ec5431df27467/app/src/main/assets/anvil/demo
download "$base/crowd_run.mp4" crowd_run.mp4 157a2eee7e0954d7c5439a19219c8473b445af6a13edfd58032581aa35883a37
download "$base/old_town_cross.mp4" old_town_cross.mp4 ab91c7455cae1735bca69dd71b9e93407a832978b0a1d97aee9de9b7ff5964cf

# Match the converter's Python ABI independently of the Android build host.
if [[ "${1:-}" == --inside-converter ]]; then
    QAIRT_SDK_ROOT="$sdk" bash "$GITHUB_WORKSPACE/ci/convert.sh"
else
    docker build -t framegen-convert - < "$GITHUB_WORKSPACE/ci/Dockerfile"
    docker run --rm -e FRAMEGEN_GROUP --user "$(id -u):$(id -g)" -e HOME=/tmp -e GITHUB_WORKSPACE \
        -e QAIRT_SDK_ROOT="$sdk" -v "$GITHUB_WORKSPACE:$GITHUB_WORKSPACE" -w "$scratch" \
        framegen-convert bash "$GITHUB_WORKSPACE/ci/convert.sh"
fi
if [[ -n "${GITHUB_ENV:-}" ]]; then
    echo "QAIRT_SDK_ROOT=$sdk" >> "$GITHUB_ENV"
fi
