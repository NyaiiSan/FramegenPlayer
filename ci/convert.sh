#!/usr/bin/env bash
# Run on Ubuntu 22.04 (Python 3.10) from a writable scratch directory.
set -euo pipefail
sdk=${QAIRT_SDK_ROOT:?}
export PATH="$sdk/bin/x86_64-linux-clang:$PATH"
export LD_LIBRARY_PATH="$sdk/lib/x86_64-linux-clang:${LD_LIBRARY_PATH:-}"
export PYTHONPATH="$sdk/lib/python:${PYTHONPATH:-}"
stem=D_unet_v3bs_nomv_1080p
python3 "$GITHUB_WORKSPACE/ci/model.py"
python3 "$sdk/bin/x86_64-linux-clang/qnn-onnx-converter" \
    --input_network "$PWD/$stem.onnx" --output_path "$PWD/$stem.cpp" \
    --input_list "$PWD/input_list.txt" --input_layout input NCHW \
    --act_bitwidth 8 --weights_bitwidth 8 --bias_bitwidth 32 \
    --act_quantizer_calibration percentile --percentile_calibration_value 99.99 \
    --act_quantizer_schema asymmetric --param_quantizer_schema symmetric \
    --use_per_channel_quantization
python3 "$sdk/bin/x86_64-linux-clang/qnn-model-lib-generator" \
    -c "$PWD/$stem.cpp" -b "$PWD/$stem.bin" -o "$PWD" -t x86_64-linux-clang
app="$GITHUB_WORKSPACE/app/src/main"
libs="$app/qnnLibs/arm64-v8a"
mkdir -p "$libs"
for name in QnnSystem QnnHtp QnnHtpPrepare; do
    cp "$sdk/lib/aarch64-android/lib$name.so" "$libs/"
done
while read -r model arch; do
    assets="$app/assets/anvil/$model"
    mkdir -p "$assets"
    qnn-context-binary-generator --model "$PWD/x86_64-linux-clang/lib$stem.so" \
        --backend "$sdk/lib/x86_64-linux-clang/libQnnHtp.so" \
        --binary_file context.serialized --output_dir "$assets" --config_file "$PWD/$model/convert.json"
    test -s "$assets/context.serialized.bin"
    cp "$sdk/lib/aarch64-android/libQnnHtp${arch}Stub.so" "$libs/"
    cp "$sdk/lib/hexagon-${arch,,}/unsigned/libQnnHtp${arch}Skel.so" "$assets/"
done < targets.txt
