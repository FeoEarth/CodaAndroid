// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking

class PlaybackSourcePickerServiceQueryTest {
    @Test fun refreshRetainsPreviouslyVerifiedResourceWhileNewProbeHasNoMatch() = runBlocking {
        val track = Track("qq:refresh-retained-fixture", "测试歌曲", "测试歌手", duration = 180_000)
        val identity = "stable-resource-identity"
        val retained = PlaybackSourceOption(
            title = "QQ 官方音源",
            selection = PlaybackSelection.Platform(MusicProvider.QQ, AudioQuality.Lossless, identity),
            facts = PlaybackResourceFacts(
                platform = MusicProvider.QQ, scriptId = null,
                quality = DetectedQuality(AudioQuality.Lossless, bitrate = 1_000_000, mime = "audio/flac"),
                mime = "audio/flac", bytes = 24_000_000, responseMs = 120,
                verifiedQuality = AudioQuality.Lossless, resourceIdentity = identity,
            ),
            requestedQuality = AudioQuality.Lossless,
        )
        val placeholder = PlaybackSourceOption(
            title = "QQ 官方音源",
            selection = PlaybackSelection.Platform(MusicProvider.QQ, AudioQuality.Lossless),
            error = "正在查询…", state = PlaybackSourceState.Loading,
            requestedQuality = AudioQuality.Lossless,
        )
        val coordinator = PlaybackSourceQueryCoordinator(
            track, PlaybackSourceGeneration(track.id, 2), 99L,
            PlaybackSourceQueryPort { _ -> PlaybackSourceQueryResponse(emptyList()) },
        )

        val refreshed = coordinator.queryInitial(listOf(placeholder), listOf(retained)) { }
        val options = refreshed.tree?.options().orEmpty()
        assertTrue(options.any { it.facts?.resourceIdentity == identity && it.state == PlaybackSourceState.Available })
        assertTrue(options.any { it.state == PlaybackSourceState.NoMatch })
    }

    @Test fun pickerMeasuresPaidRequestsAcrossRepeatedEntrySingleTierAndRemaining() = runBlocking {
        val httpFixture = LoopbackHttpFixture()
        try {
            val track = Track("qq:picker-query-fixture", "测试歌曲", "测试歌手", duration = 180_000)
            val source = CustomAudioSource(
                id = "picker-query-source",
                name = "测试动态音源",
                importedFrom = null,
                enabled = true,
                capabilities = mapOf("tx" to List(17) { index -> "extension-${index.toString().padStart(2, '0')}" }),
            )
            val catalog = object : PlaybackSourceCatalog {
                override val sources = listOf(source)
                override fun sourceRevision(id: String): String? = "fixture-revision".takeIf { id == source.id }
                override fun isIsolated(id: String): Boolean = false
            }
            val simulatedResolverCalls = AtomicInteger()
            val metrics = DownloadProbeMetrics { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
            val routing = fixtureRouting(
                platformOrder = { listOf(MusicProvider.QQ) },
                usable = { true },
                customSources = { listOf(source) },
            ) { origin, _, _ ->
                val token = requireNotNull(origin.requestedToken)
                simulatedResolverCalls.incrementAndGet()
                metrics.recordResolverAttempt()
                // The resolver remains a test double. It makes a real HTTP exchange only with this loopback fixture.
                val servedToken = JSONObject(httpFixture.resolve(token)).getString("token")
                require(servedToken == token)
                val audio = OfficialAudio(
                    URI("https://media.example.test/$token.flac"), AudioQuality.HiRes,
                    bitrate = 1_100_000, verification = AudioVerification.Verified, durationMs = track.duration,
                    sourceId = source.id, sourcePlatform = "tx", matchedTrackId = "matched-picker-track",
                    sourceRevision = "fixture-revision", requestedToken = token,
                    requestedQuality = CustomSourceScript.qualityOf(token),
                    specification = AudioSpecification("audio/flac", 96_000, 24, 2),
                )
                metrics.markAvailable()
                ResolvedPlayback(origin, audio)
            }
            val serviceOptions = PlaybackSourceOptions(routing, catalog)
            val queryRequests = mutableListOf<PlaybackSourceQueryRequest>()
            val queryPortCalls = AtomicInteger()
            val port = PlaybackSourceQueryPort { request ->
                queryPortCalls.incrementAndGet()
                queryRequests += request
                val selection = request.detail as? PlaybackSelection.Script
                    ?: error("Expected the picker to query a custom Script selection")
                serviceOptions.inspectScriptSelection(track, selection, listOf(MusicProvider.QQ))
            }
            val coordinator = PlaybackSourceQueryCoordinator(
                track = track,
                generation = PlaybackSourceGeneration(track.id, 1),
                queryGeneration = 41L,
                port = port,
            )
            val initial = customTierRows(track, listOf(source), listOf(MusicProvider.QQ))
            assertEquals(17, initial.size)
            var state = PlaybackSourceQuerySnapshot()
            val publish: (PlaybackSourceQuerySnapshot) -> Unit = { state = it }
            repeat(3) { coordinator.queryInitial(initial, publish = publish) }
            assertEquals(0, httpFixture.requestCount)
            assertEquals(0, queryPortCalls.get())
            val rows = requireNotNull(state.tree).options()
            assertTrue(rows.all { it.state == PlaybackSourceState.Unqueried })
            val requested = rows.last()
            val result = requireNotNull(coordinator.queryTier(requested, publish))
            assertEquals(PlaybackSourceState.Available, result.state)
            assertEquals(1, httpFixture.requestCount)
            assertEquals((requested.selection as PlaybackSelection.Script).token, httpFixture.requestTokens.single())
            // A verified Hi-Res answer must not promote a token of unknown rank to the front.
            fun tokens(options: List<PlaybackSourceOption>) =
                options.map { (it.selection as PlaybackSelection.Script).token }
            assertEquals(tokens(rows), tokens(requireNotNull(state.tree).options()))
            coordinator.queryTier(requested, publish)
            assertEquals(1, httpFixture.requestCount)
            coordinator.queryRemaining(publish = publish)
            assertEquals(2, httpFixture.requestCount)
            coordinator.queryRemaining(publish = publish)
            val tree = requireNotNull(state.tree)
            assertFalse(tree.canQueryRemaining())
            assertEquals(2, tree.options().count { it.state == PlaybackSourceState.Available })
            assertEquals(15, tree.options().count { it.state == PlaybackSourceState.Unqueried })
            // Even a token beyond the old 16-token page is directly addressable.
            assertTrue("extension-16" in httpFixture.requestTokens)
            assertEquals(2, queryRequests.size)
            assertTrue(queryRequests.none { it.detailed })
            assertTrue(queryRequests.all { it.queryGeneration == 41L })
            val measurement = metrics.snapshot()
            assertEquals(2, measurement.resolverAttempts)
            assertEquals(2, simulatedResolverCalls.get())
            assertEquals(2, httpFixture.requestCount)
            assertEquals(2, httpFixture.requestTokens.toSet().size)
            assertNotNull(measurement.firstAvailableMs)
            assertTrue(requireNotNull(measurement.firstAvailableMs) <= measurement.elapsedMs)

            println(
                "CONTROLLED_QUERY_METRICS actualLoopbackHttpRequests=${httpFixture.requestCount} " +
                    "queryPortCalls=${queryPortCalls.get()} simulatedResolverCalls=${simulatedResolverCalls.get()} " +
                    "resolverAttempts=${measurement.resolverAttempts} firstAvailableMs=${measurement.firstAvailableMs} " +
                    "elapsedMs=${measurement.elapsedMs}"
            )
        } finally {
            httpFixture.close()
        }
    }

    private class LoopbackHttpFixture : AutoCloseable {
        val requestTokens = Collections.synchronizedList(mutableListOf<String>())
        val requestCount: Int get() = requestTokens.size

        private val executor = Executors.newCachedThreadPool()
        private val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))

        init { executor.execute(::acceptRequests) }

        private fun acceptRequests() {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { return }
                executor.execute { respond(socket) }
            }
        }

        private fun respond(socket: Socket) = socket.use { connection ->
            val input = BufferedReader(InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))
            val path = input.readLine()?.split(' ')?.getOrNull(1) ?: return@use
            while (input.readLine()?.isNotEmpty() == true) Unit
            val token = URLDecoder.decode(path.substringAfter("token="), StandardCharsets.UTF_8)
            requestTokens += token
            Thread.sleep(20)
            val body = JSONObject().put("token", token).toString().toByteArray(StandardCharsets.UTF_8)
            val output = connection.getOutputStream()
            output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                .toByteArray(StandardCharsets.UTF_8))
            output.write(body)
            output.flush()
        }

        fun resolve(token: String): String {
            val encoded = URLEncoder.encode(token, StandardCharsets.UTF_8)
            val connection = URL("http://127.0.0.1:${server.localPort}/resolve?token=$encoded")
                .openConnection() as HttpURLConnection
            connection.connectTimeout = 2_000
            connection.readTimeout = 2_000
            return try {
                connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }

        override fun close() {
            server.close()
            executor.shutdownNow()
        }
    }
}
