#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
: "${QAIRT_SDK_ROOT:?Run ci/prepare.sh first}"
bash ci/android-sdk.sh
cd buildscripts
source include/depinfo.sh

sign_release=0
if [ -n "${ANDROID_KEYSTORE:-}" ] || [ "${REQUIRE_RELEASE_SIGNING:-0}" = 1 ]; then
	sign_release=1
fi
if [ "$sign_release" = 1 ]; then
	: "${ANDROID_KEYSTORE:?Set ANDROID_KEYSTORE to the release keystore}"
	: "${ANDROID_KEY_ALIAS:?Set ANDROID_KEY_ALIAS to the release key alias}"
	: "${ANDROID_KEY_PASSWORD:?Set ANDROID_KEY_PASSWORD to the release key password}"
	: "${ANDROID_KEYSTORE_PASSWORD:?Set ANDROID_KEYSTORE_PASSWORD to the keystore password}"
	test -s "$ANDROID_KEYSTORE"
	test -x "$ANDROID_HOME/build-tools/$v_sdk_build_tools/apksigner"
	command -v keytool >/dev/null

	# apksigner and keytool need the explicit type for both JKS and PKCS12.
	magic=$(od -An -tx1 -N4 "$ANDROID_KEYSTORE" | tr -d ' \n')
	case "$magic" in
		feedfeed) keystore_type=JKS ;;
		3082*) keystore_type=PKCS12 ;;
		*) echo "Unsupported keystore format (expected JKS or PKCS12)" >&2; exit 1 ;;
	esac
fi

mkdir -p sdk
ln -sfn "$ANDROID_HOME" sdk/android-sdk-linux
ln -sfn "$ANDROID_HOME/ndk/$v_ndk_n" "sdk/android-ndk-$v_ndk"
IN_CI=1 ./include/download-deps.sh
if [ "$sign_release" = 1 ]; then
	# buildall also runs unit tests and assembleDefaultDebug; the release APK
	# is unsigned here because the app has no Gradle signingConfig for release.
	env -u DONT_BUILD_RELEASE ./buildall.sh --arch arm64
else
	DONT_BUILD_RELEASE=1 ./buildall.sh --arch arm64
fi
cd ..

target="${FRAMEGEN_GROUP:-elite}"
apksigner="$ANDROID_HOME/build-tools/$v_sdk_build_tools/apksigner"
mkdir -p build/out
rm -f -- build/out/*.apk build/out/SHA256SUMS build/out/SIGNING_CERT.txt
if [ "$sign_release" = 1 ]; then
	unsigned=app/build/outputs/apk/default/release/app-default-arm64-v8a-release-unsigned.apk
	if [ ! -f "$unsigned" ]; then
		echo "Missing unsigned release APK: $unsigned" >&2
		exit 1
	fi
	apk="build/out/FrameGen-${target}-release.apk"
	rm -f "$apk"
	# Passwords travel through the environment, never through command output.
	"$apksigner" sign \
		--ks "$ANDROID_KEYSTORE" --ks-type "$keystore_type" \
		--ks-key-alias "$ANDROID_KEY_ALIAS" \
		--ks-pass env:ANDROID_KEYSTORE_PASSWORD \
		--key-pass env:ANDROID_KEY_PASSWORD \
		--out "$apk" "$unsigned"
else
	apk="build/out/FrameGen-${target}-debug.apk"
	cp app/build/outputs/apk/default/debug/app-default-arm64-v8a-debug.apk "$apk"
fi

"$apksigner" verify --verbose --print-certs "$apk"
python3 ci/check_apk.py "$apk"

if [ "$sign_release" = 1 ]; then
	normalize_fingerprint() {
		tr -d ':[:space:]' | tr 'A-F' 'a-f'
	}
	expected=$(LC_ALL=C keytool -list -v -storetype "$keystore_type" \
		-keystore "$ANDROID_KEYSTORE" -storepass:env ANDROID_KEYSTORE_PASSWORD \
		-alias "$ANDROID_KEY_ALIAS" |
		awk '/SHA256:/ && !found { value=$NF; found=1 } END { print value }' |
		normalize_fingerprint)
	actual=$("$apksigner" verify --print-certs "$apk" |
		awk '/^Signer #1 certificate SHA-256 digest:/ && !found { value=$NF; found=1 }
			END { print value }' |
		normalize_fingerprint)
	if [ -z "$expected" ] || [ -z "$actual" ] || [ "$actual" != "$expected" ]; then
		echo "APK signer certificate does not match the pinned keystore" >&2
		rm -f "$apk"
		exit 1
	fi
	echo "Pinned signer certificate SHA-256: $actual"
	printf 'Signer certificate SHA-256: %s\n' "$actual" > build/out/SIGNING_CERT.txt
fi

(cd build/out && rm -f SHA256SUMS && sha256sum -- *.apk > SHA256SUMS)
