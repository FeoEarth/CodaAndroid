// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

internal data class LyricSourceCheck(val source: LyricSource, val available: Boolean, val cached: Boolean = false)

/** Scoped to one resolution. An unfinished, failed or skipped provider has no verdict. */
internal class LyricSourceChecks(private val publish: (LyricSourceCheck) -> Unit) {
    private val results = mutableMapOf<LyricSource, Boolean>()
    val missing get() = results.filterValues { !it }.keys

    fun record(source: LyricSource, available: Boolean) {
        if (results.put(source, available) != available) publish(LyricSourceCheck(source, available))
    }

    fun online(source: LyricSource, available: Boolean, native: LyricSource?, gateway: LyricGateway) {
        // A lyrics-only plugin cannot search for another platform's track.
        if (!available && source != native && gateway is ProviderLyricGateway) {
            if (source == LyricSource.Amll && gateway.amll == null) return
            val provider = source.provider
            if (provider != null && !PluginHub.supports(provider, "search@1", "searchSongs")) return
        }
        record(source, available)
    }

    fun restore(cache: CachedLyrics, now: Long) {
        if (cache.fresh(now)) cache.missingSources.forEach {
            publish(LyricSourceCheck(it, available = false, cached = true))
        }
    }
}
