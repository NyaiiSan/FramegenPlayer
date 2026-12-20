#!/usr/bin/env bash
# Build both halves of the same GPL-3.0 LSFG revision. No DLL is distributed.
set -euo pipefail
clang-18 -std=c11 -D_POSIX_C_SOURCE=200809L -pthread -Wall -Werror -fsanitize=address,undefined \
    ci/test_lsfg_queue.c -o /tmp/test_lsfg_queue
/tmp/test_lsfg_queue
revision=984b772a1bc525eb90775a46e47ee87dd926b3db
src="$PWD/.local/ci/lsfg"
assets="$PWD/app/src/main/assets/lsfg"
mkdir -p "$src" "$assets"
git -C "$src" init -q
git -C "$src" fetch --depth 1 https://github.com/daniel-h-0/lsfg-hexagon.git "$revision"
git -C "$src" checkout -q --detach "$revision"
test "$(git -C "$src" rev-parse HEAD)" = "$revision"
CLANG=clang++-18 LLD=ld.lld-18 bash "$src/build_dsp.sh" "$assets"
cp "$src/LICENSE" "$src/THIRD_PARTY_NOTICES.md" "$assets/"
cp -R "$src/LICENSES" "$assets/"
cp anvil/lsfg_gpu/NOTICE.md "$assets/LSFG-Vulkan.md"
# Build the same parameter reader for the host probes and Android. Keep the
# pinned checkout intact for the upstream DSP and RPC tests below.
host="$PWD/.local/ci/lsfg-host"
python3 ci/prepare_lsfg.py "$src/host" "$host"
objects=()
for unit in "$host"/lsfg_npu_params_*.c; do
    obj="${unit%.c}.o"
    clang-18 -std=c11 -O2 -ffp-contract=off -c "$unit" -o "$obj"
    objects+=("$obj")
done
clang-18 -std=c11 -I"$host" ci/test_lsfg_npu.c "${objects[@]}" -lm -o "$host/test_npu"
"$host/test_npu"
# Standalone DXVK shader translator only. Never fetch any user DLL or shader data.
deck="$PWD/.local/ci/droiddeck"
deck_rev=ff0338b5d4eb738fe925afc6af5de2d9e447e3b9
git init -q "$deck"
git -C "$deck" sparse-checkout set --no-cone '/app/src/main/cpp/thirdparty/dxbc/'
git -C "$deck" config remote.origin.url https://github.com/Droid-Deck/DroidDeck.git
git -C "$deck" config remote.origin.promisor true
git -C "$deck" fetch --depth 1 --filter=blob:none origin "$deck_rev"
git -C "$deck" checkout -q --detach "$deck_rev"
test "$(git -C "$deck" rev-parse HEAD)" = "$deck_rev"
dxbc="$deck/app/src/main/cpp/thirdparty/dxbc"
cp "$dxbc/LICENSE.md" "$assets/DXVK-LICENSE.md"
clang++-18 -std=c++20 -Ianvil/lsfg_gpu -I"$dxbc/include/dxbc" -I"$dxbc/include/dxvk" \
    -I"$dxbc/include/spirv" -I"$dxbc/include/util" "$dxbc"/src/*/*.cpp \
    -I"$host" ci/test_lsfg.cpp anvil/lsfg_gpu/lsfg_dxbc.cpp "${objects[@]}" -o "$deck/test_lsfg"
"$deck/test_lsfg"
CC=clang-18 CXX=g++ bash "$src/tests/run.sh"
