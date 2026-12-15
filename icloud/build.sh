#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Go 1.26+ (see go.mod), Linux x86-64 and Android NDK 27.2.12479018.
set -euo pipefail
out=$(realpath -m "${1:?output directory required}")
cd "$(dirname "$0")"
if ! command -v go >/dev/null; then
    echo "iCloud Drive needs Go 1.26 or later on PATH" >&2
    exit 1
fi
# Resolve the minimum toolchain from go.mod before starting the ABI builds.
go env GOVERSION >/dev/null
ndk=${ANDROID_NDK_HOME:-${ANDROID_HOME:?Android SDK required}/ndk/27.2.12479018}
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CGO_ENABLED=1 GOOS=android
export CGO_LDFLAGS="-Wl,-z,max-page-size=16384"
for spec in arm64-v8a:arm64:aarch64 armeabi-v7a:arm:armv7a x86_64:amd64:x86_64 x86:386:i686; do
    IFS=: read -r abi arch triplet <<<"$spec"
    mkdir -p "$out/$abi"
    export CC="$bin/${triplet}-linux-android28-clang" GOARCH="$arch"
    if [[ $arch == arm ]]; then export CC="$bin/armv7a-linux-androideabi28-clang"; fi
    go build -buildvcs=false -buildmode=c-shared -trimpath -ldflags='-s -w -buildid=' -o "$out/$abi/libcodaicloud.so" .
    rm -f "$out/$abi/libcodaicloud.h"
    if [[ $abi == arm64-v8a ]]; then
        # Estimate the APK's DEFLATE entry on backend changes only.
        bytes=$(gzip -nc "$out/$abi/libcodaicloud.so" | wc -c)
        echo "iCloud Drive ARM64 compressed size (gzip): $bytes bytes"
        if (( bytes > 3000000 )); then
            echo "iCloud Drive exceeds the ARM64 budget of 3 MB" >&2
            exit 1
        fi
    fi
done
