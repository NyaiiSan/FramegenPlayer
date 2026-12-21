#!/bin/bash -e
set -eo pipefail
. ./include/depinfo.sh

cache_tool="$PWD/../ci/source_cache.py"
mkdir -p deps
cd deps

unpack() {
    local dir="$1" url="$2" archive="${2##*/}"
    [[ ! -d "$dir" ]] || return 0
    if [[ -n ${FRAMEGEN_SOURCE_CACHE:-} ]]; then
        python3 "$cache_tool" file "$url" "$archive"
    else
        ${WGET:-wget} "$url" -O "$archive"
    fi
    mkdir "$dir"
    tar -xf "$archive" -C "$dir" --strip-components=1
    rm -f -- "$archive"
}

checkout() {
    local dir="$1" url="$2" ref="${3:-HEAD}"
    [[ ! -d "$dir" ]] || return 0
    if [[ -n ${FRAMEGEN_SOURCE_CACHE:-} ]]; then
        python3 "$cache_tool" git "$url" "$dir" "$ref" "${@:4}"
    else
        local args=("${@:4}")
        if [[ "$ref" != HEAD ]]; then
            args+=(--branch "$ref")
            [[ "$dir" == freetype2 ]] || args+=(--depth=1)
        fi
        git clone "${args[@]}" "$url" "$dir"
    fi
}

unpack mbedtls "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-$v_mbedtls/mbedtls-$v_mbedtls.tar.bz2"
checkout dav1d https://github.com/videolan/dav1d
ffmpeg_ref=HEAD
if [[ ${IN_CI:-0} == 1 ]]; then
    ffmpeg_ref="$v_ci_ffmpeg"
fi
checkout ffmpeg https://github.com/FFmpeg/FFmpeg "$ffmpeg_ref"
checkout freetype2 https://gitlab.freedesktop.org/freetype/freetype.git "VER-${v_freetype//./-}" --recursive
unpack fribidi "https://github.com/fribidi/fribidi/releases/download/v$v_fribidi/fribidi-$v_fribidi.tar.xz"
unpack harfbuzz "https://github.com/harfbuzz/harfbuzz/releases/download/$v_harfbuzz/harfbuzz-$v_harfbuzz.tar.xz"
unpack unibreak "https://github.com/adah1972/libunibreak/releases/download/libunibreak_${v_unibreak//./_}/libunibreak-${v_unibreak}.tar.gz"
unpack libxml2 "https://gitlab.gnome.org/GNOME/libxml2/-/archive/v${v_libxml2}/libxml2-v${v_libxml2}.tar.gz"
unpack fontconfig "https://gitlab.freedesktop.org/fontconfig/fontconfig/-/archive/${v_fontconfig}/fontconfig-${v_fontconfig}.tar.gz"
checkout libass https://github.com/libass/libass
unpack lua "https://www.lua.org/ftp/lua-$v_lua.tar.gz"
checkout libplacebo https://github.com/haasn/libplacebo HEAD --recursive
checkout mpv https://github.com/mpv-player/mpv v0.41.0
