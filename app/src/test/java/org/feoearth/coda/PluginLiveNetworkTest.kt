// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Opt in with CODA_PLUGIN_LIVE=1, CODA_PLUGIN_SAMPLE and CODA_PLUGINS_DIR pointing to
 * the SDK sample and unpacked originals. Uses the test JVM's network and trust store.
 * Only run audited scripts. Several public catalog reads use POST. No user state,
 * signers, reports, uploads, media downloads or synthetic HTTP responses.
 *
 * Each source must return live catalog data. Also verify the sample preview
 * and the Qishui grant gate. Other capability results depend on the service,
 * region and account and are reported separately from these assertions.
 */
class PluginLiveNetworkTest {
    @Test fun sample() = probe("sample-previews", "f133069b860fffe4a275d2f9f1530dadc0203b317e632fb6a9ee1c3496e6905a")
    @Test fun bodian() = probe("bodian", "cebc7423cfbd1274d53ee79add8bef47106690d17280e1f1faebc18505d6b6ec")
    @Test fun qq() = probe("qq", "e3727ac5801b446d05e3de1656ed7287156e16acc08c8ba4492a02f56dd4cacb")
    @Test fun kugou() = probe("kugou", "4bf54fb47cf5b2c764a834a0b829e62202be90b1434d8f625b6849e9fe467cd2")
    @Test fun netease() = probe("netease", "864ea8786056de8c67ec91a20b7ad5299ec7fd3554000db8ebdbc80a92fbc134")
    @Test fun qishui() = probe("qishui", "4649201cbf15e9acc7a4b94f610f787a92291bdd9fe6b6fb988651de0ad21953")

    private fun probe(source: String, digest: String) {
        assumeTrue(System.getenv("CODA_PLUGIN_LIVE") == "1")
        val sample = source == "sample-previews"
        val directory = if (sample) File(requireNotNull(System.getenv("CODA_PLUGIN_SAMPLE")))
            else File(requireNotNull(System.getenv("CODA_PLUGINS_DIR")), source)
        val staged = runCatching { PluginArchive.inspect(directory.canonicalFile, CODA_PLUGIN_HOST_VERSION, "local", null) }
            .getOrNull()
        check(staged?.digest == digest) { "$source requires the original package" }
        val record = PluginRecord(staged.manifest, digest, null, "local", null, true, true,
            mapOf(source to SourceMode.Enabled), PluginHub.defaults(staged.manifest))
        val access = PluginAccess(record, source, null, emptyMap(), PluginData(JSONObject()) {}) { true }
        val network = PluginNetwork(access)
        try {
            CodaRuntimeTest().Fixture(directory).use { fixture ->
                check(fixture.id == source)
                fixture.production = network
                if (sample) access.stored("storage.set", JSONArray().put("country").put(JSONObject.quote("us")))
                Probe(fixture, network).run(sample)
            }
        } catch (e: Exception) {
            val location = e.stackTrace.firstOrNull { it.className.startsWith("org.feoearth.coda.") }
            throw AssertionError("$source probe failed (${e.javaClass.simpleName}, ${location?.fileName} ${location?.lineNumber})")
        } finally {
            network.cancel()
            access.close()
        }
    }

    private class Probe(private val fixture: CodaRuntimeTest.Fixture, private val network: PluginNetwork) {
        private val source = fixture.id
        private var liveItems = false
        private var signerDenied = false
        private fun fetch(method: String, args: JSONArray, events: ConcurrentLinkedQueue<String>, operation: String): JSONObject {
            val options = args.getJSONObject(0)
            val target = options.getString("url")
            val signer = network.access.manifest.services.any { it.route.toString() == target }
            if (method != "net.fetch" || options.getString("method") !in setOf("GET", "POST") ||
                (!signer && !target.startsWith("https://")) || options.optJSONObject("headers")?.has("Range") == true) {
                events.add("blocked")
                throw PluginFailure("permission-denied", "")
            }
            val trace = PluginRequestTrace(source, operation)
            try {
                val reply = network.call(method, args, trace) { _, _ -> } as JSONObject
                events.add(reply.getInt("status").toString())
                return reply
            } catch (failure: PluginFailure) {
                println(trace.finish(failure).summary())
                events.add(when (failure.code) {
                    "signer-permission" -> "grant-required"
                    "permission-denied" -> "denied"
                    "timeout" -> "timeout"
                    "network" -> "network"
                    else -> "bridge-error"
                })
                throw failure
            }
        }

        private fun read(cap: String, member: String, vararg args: Any, count: (Any?) -> Int): Any? {
            // Parallel home requests share one trace. Late replies after a timeout
            // must not be counted against the next invocation.
            val events = ConcurrentLinkedQueue<String>()
            fixture.route = { method, payload -> fetch(method, payload, events, "$cap.$member") }
            var code: String? = null
            val value = try {
                fixture.invoke(member, *args, capability = cap)
            } catch (failure: PluginFailure) {
                code = failure.code
                null
            }
            val size = if (code == null) count(value) else 0
            val trace = events.toList()
            val http = trace.mapNotNull { it.toIntOrNull() }
            val remote = http.any { it in 200..299 }
            // Qishui merges built-in chart IDs with its online catalog.
            val fallback = source == "qishui" && member == "getToplists" &&
                value.scriptItems().none { it.optInt("trackCount") > 0 }
            if (size > 0 && remote && !fallback) liveItems = true
            if (member == "searchSongs" && trace == listOf("grant-required") && code != null) signerDenied = true
            val grade = when {
                size > 0 && trace.isEmpty() -> "local"
                size > 0 && (!remote || fallback) -> "fallback"
                size > 0 && trace.any { it.toIntOrNull() !in 200..299 } -> "partial"
                size > 0 -> "ok"
                "grant-required" in trace -> "grant-required"
                code == "unsupported" -> "unsupported"
                code in setOf("auth-required", "login-required", "membership-required") -> "account-required"
                code == "region-blocked" -> "region-blocked"
                code in setOf("server", "rejected") -> "service-rejected"
                http.any { it >= 400 } -> "http-error"
                "denied" in trace || "blocked" in trace -> "denied"
                "timeout" in trace || code == "timeout" -> "timeout"
                "network" in trace -> "transport-error"
                code == "no-stream" -> "unavailable"
                code != null -> "plugin-error"
                else -> "empty"
            }
            println("$source $member $grade items=$size requests=${trace.size} outcomes=${trace.sorted()}")
            return value
        }

        fun run(sample: Boolean) {
            fixture.route = { _, _ -> throw PluginFailure("permission-denied", "") }
            fixture.activate()
            val page = read("search@1", "searchSongs", if (sample) "Beethoven" else "Beyond", 3, 0) {
                it.scriptItems().size
            }
            read("search@1", "suggestions", "", 10) { (it as? JSONArray)?.length() ?: 0 }
            read("coda.home@1", "getHomeFeed", false) {
                val feed = it as? JSONObject ?: return@read 0
                feed.keys().asSequence().sumOf { key -> feed.opt(key.toString()).scriptItems().size }
            }
            if (!sample) {
                val explore = fixture.calls.registration(source)?.optJSONObject("explore@1")
                val shelves = (if (explore?.optBoolean("getShelves") == true) {
                    read("explore@1", "getShelves") { it.scriptItems().size }
                } else null).scriptItems().ifEmpty { explore?.opt("shelves").scriptItems() }
                val popular = shelves.firstOrNull { it.optString("tier") == "popular" } ?: shelves.firstOrNull()
                if (popular != null) read("explore@1", "getSectionItems", popular.getString("id"), 0, 20) {
                    it.checkedScriptRows().scriptEntries(MusicProvider.of(source), CatalogKind.Playlists).size
                }
                read("library@1", "getUserPlaylists") { it.scriptItems().size }
            }
            val charts = read("coda.charts@1", "getToplists") { it.scriptItems().size }
            val chart = charts.scriptItems().firstOrNull()
            val tracks = when {
                chart == null -> emptyList()
                fixture.calls.registration(source)?.optJSONObject("coda.charts@1")?.optBoolean("getToplistPreview") == true ->
                    read("coda.charts@1", "getToplistPreview", chart) { it.scriptItems().size }.scriptItems()
                else -> (read("catalog@1", "getPlaylistDetail", chart) {
                    (it as? JSONObject)?.opt("songs").scriptItems().size
                } as? JSONObject)?.opt("songs").scriptItems()
            }
            if (source == "qishui" && !signerDenied) throw AssertionError("Expected signer consent gate")
            if (!liveItems) throw AssertionError("$source returned no live catalog items")
            if (sample && page.scriptItems().isEmpty()) throw AssertionError("SDK sample search returned no previews")
            lookup(sample, page.scriptItems() + tracks.map { it.optJSONObject("song") ?: it })
        }

        private fun lookup(sample: Boolean, songs: List<JSONObject>) {
            // Only resolve the SDK's public previews and explicitly free songs.
            // Public lyrics use a separate read, independent of playback permission.
            var free = songs.firstOrNull { sample || it.optInt("fee", -1) == 0 }
            if (free == null && source != "qishui") {
                free = read("search@1", "searchSongs", "Beethoven", 20, 0) { it.scriptItems().size }
                    .scriptItems().firstOrNull { it.optInt("fee", -1) == 0 }
            }
            if (free == null) {
                println("$source getAudioSource skipped=no-confirmed-free-track")
            } else {
                val audio = read("playback.audio@1", "getAudioSource", free, "standard") {
                    if ((it as? JSONObject)?.optString("url")?.toHttpUrlOrNull() != null) 1 else 0
                } as? JSONObject
                if (sample && (audio?.optInt("durationMs") != 30_000 ||
                        audio.optString("url").toHttpUrlOrNull()?.isHttps != true))
                    throw AssertionError("Expected a 30 s HTTPS preview")
            }
            val song = free ?: songs.firstOrNull()
            if (song == null) {
                println("$source getLyrics skipped=no-track")
                return
            }
            read("lyrics@1", "getLyrics", song) {
                val lyrics = it as? JSONObject ?: return@read 0
                if (lyrics.optString("lrc").isNotBlank() ||
                    !lyrics.optJSONObject("main")?.optString("text").isNullOrBlank()) 1 else 0
            }
        }
    }
}
