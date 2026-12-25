#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Run from a checkout of the release tag. No signing credentials are required.
set -euo pipefail
tag=${1:?Expected release tag}
assets=$(realpath "${2:?Expected release directory}")
cd "$(dirname "$0")/.."
[[ $tag =~ ^v[0-9]+\.[0-9]+\.[0-9]+(\.[0-9]+)?(-beta\.[1-9][0-9]*)?$ ]]
[[ $(git rev-parse HEAD) == "$(git rev-parse "$tag^{commit}")" ]]
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME}}
tools=$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)
version=$(awk '$1=="versionName" {gsub(/"/, "", $3); print $3}' app/build.gradle.kts)
code=$(awk '$1=="versionCode" {print $3}' app/build.gradle.kts)
[[ $tag == "v$version" && $code =~ ^[1-9][0-9]*$ ]]
base="Coda-Android-$tag-$code"
apk="$assets/$base.apk"
source="$assets/$base-source.zip"
(cd "$assets" && sha256sum "$base.apk" "$base-source.zip" | cmp - SHA256SUMS)
badging=$("$tools/aapt" dump badging "$apk")
grep -Fq "package: name='app.coda.android' versionCode='$code' versionName='$version'" <<<"$badging"
revision=$(git rev-parse HEAD)
unzip -p "$apk" META-INF/version-control-info.textproto | grep -Fx "  revision: \"$revision\""
if grep -q '^application-debuggable' <<<"$badging"; then exit 1; fi
"$tools/zipalign" -c -P 16 4 "$apk"
# Build Tools 37 changed the prefix to identify the signing scheme.
# Match the certificate field and require exactly one signer.
signers=$("$tools/apksigner" verify --print-certs "$apk" | awk '/ certificate SHA-256 digest: / { print $NF }')
if [[ $signers != f510132ab79ec245388e28f0011970db3eb89ea1cc2681efb524483b15833049 ]]; then
  echo 'Expected one APK signer matching the distribution certificate.' >&2
  exit 1
fi
for path in LICENSE NOTICE.md ThirdPartyNotices/*; do
  cmp "$path" <(unzip -p "$apk" "assets/legal/$path")
done
entries=$(unzip -Z1 "$apk")
if grep -q 'libcodaicloud\.so' <<<"$entries"; then exit 1; fi
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
  for lib in libcoda-beatnet libquickjs-android-wrapper; do
    grep -Fxq "lib/$abi/$lib.so" <<<"$entries"
  done
done
# Compare contents, not the ZIP timestamps or compressor version.
python3 - "$source" "$base" <<'PY'
import io, subprocess, sys, zipfile

archive, name = sys.argv[1:]
data = subprocess.check_output(["git", "archive", "--format=zip", "--prefix=" + name + "/", "HEAD"])
with zipfile.ZipFile(io.BytesIO(data)) as expected, zipfile.ZipFile(archive) as actual:
    if actual.comment != expected.comment:
        sys.exit("Source revision differs from the tag")
    if sorted(actual.namelist()) != sorted(expected.namelist()):
        sys.exit("Source file list differs from the tag")
    for path in expected.namelist():
        if actual.read(path) != expected.read(path):
            sys.exit("Source differs from the tag: " + path)
PY
echo "Verified $base APK, signing certificate, SHA-256 checksums, copyright notices and corresponding source."
