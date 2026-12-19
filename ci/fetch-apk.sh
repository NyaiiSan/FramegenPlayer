#!/usr/bin/env bash
# Download and inspect the APK for the manual Sign APK workflow.
set -euo pipefail

: "${APK_URL:?Set APK_URL to an http(s) APK URL}"
output="${1:?Provide the downloaded APK path}"
max_bytes=2147483648
umask 077

if [[ "$APK_URL" =~ [[:space:][:cntrl:]] || ! "$APK_URL" =~ ^[Hh][Tt][Tt][Pp][Ss]?://[^/?#]+ ]]; then
    echo "APK_URL must be an http:// or https:// URL with a host and no whitespace." >&2
    exit 2
fi

output_dir=$(dirname -- "$output")
mkdir -p -- "$output_dir"
download=$(mktemp "$output_dir/.unsigned-apk.XXXXXXXX")
trap 'rm -f -- "$download"' EXIT

set +e
http_code=$(curl --disable --fail --location --silent --globoff \
    --proto '=http,https' --proto-redir '=http,https' --max-redirs 10 \
    --connect-timeout 20 --max-time 180 --retry 2 --retry-delay 2 --retry-connrefused \
    --max-filesize "$max_bytes" --output "$download" --write-out '%{http_code}' --url "$APK_URL")
status=$?
set -e
if (( status == 63 )); then
    echo "::error::APK exceeds the 2 GiB download limit." >&2
    exit 1
elif (( status != 0 )); then
    echo "::error::APK download failed (curl exit $status, HTTP $http_code). Check that the URL is a direct, publicly reachable download link." >&2
    exit 1
fi

size=$(stat -c %s -- "$download")
if (( size == 0 )); then
    echo "::error::The APK URL returned an empty file." >&2
    exit 1
elif (( size > max_bytes )); then
    echo "::error::APK exceeds the 2 GiB download limit." >&2
    exit 1
fi

if ! python3 - "$download" <<'PY'
import sys
import zipfile

try:
    with zipfile.ZipFile(sys.argv[1]) as apk:
        entries = apk.infolist()
        names = [entry.filename for entry in entries]
        if len(names) != len(set(names)):
            raise ValueError
        if "AndroidManifest.xml" not in names:
            raise ValueError
        if sum(entry.file_size for entry in entries) > 8 * 1024**3:
            raise ValueError
        if apk.testzip() is not None:
            raise ValueError
except Exception:
    sys.exit(1)
PY
then
    echo "::error::Downloaded file is not a valid, structurally sound APK." >&2
    exit 1
fi

: "${ANDROID_HOME:?ANDROID_HOME is not set}"
source buildscripts/include/depinfo.sh
apksigner="$ANDROID_HOME/build-tools/$v_sdk_build_tools/apksigner"
test -x "$apksigner"
set +e
verify_output=$("$apksigner" verify "$download" 2>&1)
verify_status=$?
set -e
if (( verify_status == 0 )); then
    echo "::error::Downloaded APK is already signed; provide an unsigned APK." >&2
    exit 1
elif [[ "$verify_output" != *"DOES NOT VERIFY"* ]]; then
    echo "::error::apksigner could not inspect the downloaded APK." >&2
    exit 1
fi

mv -f -- "$download" "$output"
trap - EXIT
printf 'Downloaded unsigned APK (%s bytes).\n' "$size"
