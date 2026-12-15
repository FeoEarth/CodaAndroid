// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Tests inject platform streams without installing packages or sharing the process registry. */
internal fun fixtureRouting(
    platformOrder: () -> List<MusicProvider>,
    usable: (MusicProvider) -> Boolean,
    customSources: () -> List<CustomAudioSource> = { emptyList() },
    versions: PlaybackVersionIndex = PlaybackVersionIndex(),
    lookup: suspend (MusicProvider, String) -> List<Track> = { _, _ -> emptyList() },
    io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(8),
    stream: (PlaybackOrigin, PlaybackPreference, RejectedAudio) -> ResolvedPlayback,
) = PlaybackRouting(platformOrder, usable, customSources, versions, lookup, io, { _, _ -> true }, stream = stream)
