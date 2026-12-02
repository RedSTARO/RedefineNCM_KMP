#!/usr/bin/env bash
# Inspect a final signed APK, without reading a keystore or installing the application.
# Usage: verify_release_apk.sh <apk> <abi> <versionName> <versionCode> <SDK build-tools dir>
set -euo pipefail
export LC_ALL=C
apk=${1:?APK path required}
abi=${2:?ABI required}
version=${3:?product version required}
code=${4:?version code required}
tools=${5:?Android build tools directory required}

# Public signer of the shipped v0.0.5.d98c8580 APK, whose release-asset SHA-256 is
# 559e8f82771926b5e59b5486443895d847db157c3859037cc105c82ce7990324. The trust anchor
# must not come from this build's signing input. Change only as part of a reviewed rotation.
expected_signer=4a917098769ddad03b449cee55a7a27bff92bb77ada578163dea229b4861d376

signatures=$("$tools/apksigner" verify --verbose --print-certs "$apk")
for scheme in v2 v3; do
  grep -Eq "^Verified using $scheme scheme .*: true$" <<<"$signatures" || {
    echo "APK has no valid $scheme signature" >&2; exit 1;
  }
done
grep -Fxq 'Number of signers: 1' <<<"$signatures"
grep -Fxq "Signer #1 certificate SHA-256 digest: $expected_signer" <<<"$signatures" || {
  echo 'APK signer differs from the published Android update key' >&2; exit 1;
}
abis=$(unzip -Z1 "$apk" | sed -n 's|^lib/\([^/]*\)/.*\.so$|\1|p' | sort -u)
[[ $abis == "$abi" ]] || { echo 'Signed APK contains the wrong native architectures' >&2; exit 1; }
# Check the manifest after signing, not just output-metadata.json in the upstream build.
badging=$("$tools/aapt2" dump badging "$apk")
expected="package: name='com.leejlredstar.redefinencm.kmp' versionCode='$code' versionName='$version'"
[[ ${badging%%$'\n'*} == "$expected" || ${badging%%$'\n'*} == "$expected "* ]] || {
  echo 'Signed APK package identity or version differs from the release' >&2; exit 1;
}
printf 'Verified Android release: %s %s (%s), signer %s\n' "$abi" "$version" "$code" "$expected_signer"
