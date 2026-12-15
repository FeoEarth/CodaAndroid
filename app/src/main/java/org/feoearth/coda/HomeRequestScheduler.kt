// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Share a FIFO budget across providers, including regional fan-out and scene requests.
 * Acquire only around blocking plugin work, never while awaiting another home task. */
internal class HomeRequestScheduler(parallelism: Int = 4) {
    private val permits = Semaphore(parallelism)

    suspend fun <T> request(fetch: () -> T): T =
        permits.withPermit { runInterruptible(Dispatchers.IO) { fetch() } }
}

internal enum class HomeStage {
    Primary, Playlists, Daily, Radars, Songs, DailyCollections, Albums, Artists, CurrentSong, Likes,
}

/** A cancelled load retains its next stage and original intent, not its coroutine or adapter. */
internal data class HomeLoad(
    val force: Boolean, val failedOnly: Boolean, val seed: Track?, val next: HomeStage = HomeStage.Primary,
    val stages: Set<HomeStage>? = null,
) {
    suspend fun run(
        current: () -> Boolean,
        fetch: suspend (HomeStage) -> ProviderHomeData,
        publish: (HomeStage, ProviderHomeData, HomeLoad?) -> Unit,
    ) {
        val pending = HomeStage.entries.drop(next.ordinal).filter { stages == null || it in stages }
        for ((index, stage) in pending.withIndex()) {
            if (!current()) return
            val updated = fetch(stage)
            if (!current()) return
            publish(stage, updated, pending.getOrNull(index + 1)?.let { copy(next = it) })
        }
    }
}
