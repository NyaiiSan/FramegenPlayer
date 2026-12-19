#!/usr/bin/env bash
# Sign a downloaded APK and publish only a verified result.
# Usage: bash ci/sign-apk.sh <unsigned.apk> <output.apk>
set -euo pipefail

: "${ANDROID_HOME:?Set ANDROID_HOME}"
: "${ANDROID_KEY_ALIAS:?Set ANDROID_KEY_ALIAS}"
: "${ANDROID_KEY_PASSWORD:?Set ANDROID_KEY_PASSWORD}"
: "${ANDROID_KEYSTORE_PASSWORD:?Set ANDROID_KEYSTORE_PASSWORD}"
unsigned="${1:?Provide the unsigned APK path}"
output="${2:?Provide the signed APK output path}"
output_dir=$(dirname -- "$output")
name=$(basename -- "$output")
if [[ ! "$name" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*\.apk$ ]]; then
    echo "Output APK name must be a simple filename ending in .apk." >&2
    exit 2
fi
test -f "$unsigned"
test -s "$unsigned"

source buildscripts/include/depinfo.sh
apksigner="$ANDROID_HOME/build-tools/$v_sdk_build_tools/apksigner"
test -x "$apksigner"

# Never publish an APK until signing and all verification checks have passed.
umask 077
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/sign-apk.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
if [[ -n "${ANDROID_KEYSTORE_BASE64:-}" ]]; then
    ANDROID_KEYSTORE="$work/key"
    printf '%s' "$ANDROID_KEYSTORE_BASE64" | tr -d '\r\n' | base64 --decode > "$ANDROID_KEYSTORE"
    unset ANDROID_KEYSTORE_BASE64
fi
test -s "${ANDROID_KEYSTORE:?Set ANDROID_KEYSTORE or ANDROID_KEYSTORE_BASE64}"
case "$(od -An -tx1 -N4 "$ANDROID_KEYSTORE" | tr -d ' \n')" in
    feedfeed) storetype=JKS ;;
    30*) storetype=PKCS12 ;;
    *) echo "Unsupported signing keystore format" >&2; exit 1 ;;
esac

expected=$(keytool -exportcert -storetype "$storetype" -keystore "$ANDROID_KEYSTORE" \
    -storepass:env ANDROID_KEYSTORE_PASSWORD -alias "$ANDROID_KEY_ALIAS" | sha256sum | cut -d' ' -f1)
if [[ -n "${ANDROID_SIGNING_CERT_SHA256:-}" ]]; then
    pin=$(printf '%s' "$ANDROID_SIGNING_CERT_SHA256" | tr -d ':[:space:]' | tr 'A-F' 'a-f')
    if [[ "$pin" != "$expected" ]]; then
        echo "Keystore certificate differs from ANDROID_SIGNING_CERT_SHA256" >&2
        exit 1
    fi
fi

"$apksigner" sign --ks "$ANDROID_KEYSTORE" --ks-type "$storetype" \
    --ks-key-alias "$ANDROID_KEY_ALIAS" --ks-pass env:ANDROID_KEYSTORE_PASSWORD \
    --key-pass env:ANDROID_KEY_PASSWORD --v4-signing-enabled false \
    --out "$work/$name" "$unsigned"
unset ANDROID_KEY_PASSWORD ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_ALIAS ANDROID_KEYSTORE
"$apksigner" verify --verbose --print-certs "$work/$name" > "$work/verified"
actual=$(awk '/^Signer #[0-9]+ certificate SHA-256 digest:/ {print $NF}' "$work/verified" | tr -d '\r')
if [[ ! "$expected" =~ ^[a-f0-9]{64}$ || "$actual" != "$expected" ]]; then
    echo "APK signer certificate does not match the selected keystore" >&2
    exit 1
fi

printf 'Signer certificate SHA-256: %s\n' "$actual" | tee "$work/SIGNING_CERT.txt"
(cd "$work" && sha256sum "$name" > SHA256SUMS)
mkdir -p -- "$output_dir"
cp -- "$work/$name" "$work/SHA256SUMS" "$work/SIGNING_CERT.txt" "$output_dir/"
