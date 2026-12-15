#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Opt-in integration fixtures from the librosa example archive. Do not bundle audio.
set -euo pipefail
directory="${1:?provide a directory outside the repository}"
mkdir -p "$directory"
cd "$directory"
recording() {
    local id="$1" name="$2" sha="$3"
    if [[ ! -f "$name" ]]; then
        curl --fail --silent --show-error --location --retry 2 -o "$name.part" "https://librosa.org/data/audio/$name"
        mv "$name.part" "$name"
    fi
    echo "$sha  $name" | sha256sum --check
    ffmpeg -nostdin -y -v error -i "$name" -ac 2 -ar 44100 -t 48 -map_metadata -1 \
        -fflags +bitexact -flags:a +bitexact "$id.wav"
}
# Kevin MacLeod, Vibe Ace. Lena Orsa, Happy Music / Pistachio Ice Cream Ragtime.
recording 1111 Kevin_MacLeod_-_Vibe_Ace.hq.ogg 73d6443ef90a7c022f164e5aa90e56c2291585930b39b1656d0765abbc1f1779
recording 2222 442789__lena-orsa__happy-music-pistachio-ice-cream-ragtime.hq.ogg 1cc83b775e640a8dd409da9e29f5b5e0124bc5ec9bb4fda975919d31d1d893b8
# A tempo-control variant of the second recording exercises a non-unity rate on both decks.
ffmpeg -nostdin -y -v error -i 442789__lena-orsa__happy-music-pistachio-ice-cream-ragtime.hq.ogg \
    -af atempo=0.95 -ac 2 -ar 44100 -t 48 -map_metadata -1 -fflags +bitexact -flags:a +bitexact tempo.wav
