#!/usr/bin/env bash
# Build both halves of the same GPL-3.0 LSFG revision. No DLL is distributed.
set -euo pipefail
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
CC=clang-18 CXX=g++ bash "$src/tests/run.sh"
