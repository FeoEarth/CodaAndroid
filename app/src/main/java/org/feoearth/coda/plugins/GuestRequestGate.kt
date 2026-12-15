// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Shared by all callers of one router. Never cache results, query text, or plugin error details. */
internal class GuestRequestGate(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private data class Key(
        val installation: String, val revision: Long, val registration: Int, val source: String,
        val capability: String, val member: String, val section: String,
    )

    private class Probe {
        val done = CountDownLatch(1)
        var blockedUntil = 0L
    }

    private val probes = linkedMapOf<Key, Probe>()

    // Restrict only the first page of a specific read. A private shelf, a pagination
    // limit, or a private link must not hide unrelated public content.
    private fun section(capability: String, member: String, args: JSONArray): String? {
        return when (capability) {
            "search@1" -> {
                val query = args.optString(0)
                if (args.optInt(2) != 0 || ':' in query || '/' in query) return null
                if (query.isBlank()) "empty" else "keyword"
            }
            "explore@1" -> when (member) {
                "getShelves" -> ""
                "getSectionItems" -> args.optString(0).takeIf { args.optInt(1) == 0 }
                else -> null
            }
            "coda.home@1" -> when (member) {
                "getHomeFeed", "getListeningScenes" -> ""
                "getHomeSongs" -> args.optString(0)
                else -> null
            }
            "coda.browse@1" -> when (member) {
                "getNewAlbums" -> "".takeIf { args.optInt(1) == 0 }
                "getTopArtists" -> ""
                "getCategoryPlaylists" -> args.optString(0).takeIf { args.optInt(3) == 0 }
                "getHighQualityPlaylists" -> args.optString(0).takeIf { args.optLong(2) == 0L }
                else -> null
            }
            "recommendations@1" -> "".takeIf { member == "getRecommendedCollections" }
            "coda.charts@1" -> "".takeIf { member == "getToplists" }
            else -> null
        }
    }

    fun <S, T> invoke(
        record: PluginRecord, source: String, capability: String, member: String, args: JSONArray,
        route: () -> S, dispatch: (S) -> T,
    ): T {
        if (record.active(source) != null) return dispatch(route())
        val section = section(capability, member, args) ?: return dispatch(route())
        val key = Key(record.installation, record.revision, record.registration.hashCode(), source, capability, member, section)
        val current = Probe()
        val probe = synchronized(probes) {
            val prior = probes[key]
            if (prior != null && (prior.done.count > 0 || prior.blockedUntil > clock())) prior
            else {
                if (probes.size >= 256) probes.remove(probes.keys.first())
                probes[key] = current
                current
            }
        }
        if (probe !== current) {
            // Let a fast guest refusal settle before a concurrent duplicate. Never
            // serialize slow public requests or share responses between keywords.
            if (probe.done.await(150, TimeUnit.MILLISECONDS) && probe.blockedUntil > clock())
                throw PluginFailure("auth-required", "请先登录")
            return dispatch(route())
        }
        try {
            val session = route()
            try {
                return dispatch(session)
            } catch (error: PluginFailure) {
                if (error.code == "auth-required") current.blockedUntil = clock() + 15 * 60_000L
                throw error
            }
        } finally {
            synchronized(probes) {
                if (current.blockedUntil == 0L) probes.remove(key, current)
                current.done.countDown()
            }
        }
    }
}
