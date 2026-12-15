// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class DiagnosticsIntegrationTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    private fun checkLogger(test: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking {
        RuntimeEnvironment.getApplication().let { assertTrue(it is CodaApplication) }
        CodaLogger.awaitReady()
        val original = CodaLogger.config.value
        try {
            CodaLogger.setMode(LogMode.DETAILED)
            CodaLogger.clear()
            test()
        } finally {
            CodaLogger.setMode(original.mode)
            CodaLogger.clear()
        }
    }

    @Test fun exportedPluginEventsKeepTheirTraceAndBusinessCodeButNotInputOrFreeText() = checkLogger {
        val spec = PluginManifest.parse(org.json.JSONObject("""
            {"id":"custom","name":"Music","coda":1,"main":"index.js","version":"1.1.0",
             "permissions":["net"],"hosts":["*.example.org"],"sources":[{"id":"custom","name":"Music","requires":["auth@1"]}]}
        """))
        fun target(host: String) = PluginLogFields.create(spec, PluginStage.Transfer, PluginOutcome.OK,
            network = PluginNetworkEvent(spec.id, "auth@1.smsLogin", "完成", host, 200, null, 1, null, "VPN Fake-IP IPv4 TLSv1.3"))
        assertEquals("api.example.org", target("api.example.org").host)
        assertEquals("VPN Fake-IP IPv4 TLSv1.3", target("api.example.org").route)
        assertNull(target("654321.example.org").host)
        assertNull(target("api.notexample.org").host)
        val input = "private 13812345678 654321 secret=private"
        val failure = PluginFailure("rejected", input, org.json.JSONObject().put("code", -462).put("message", input))
        for (mode in listOf(LogMode.STANDARD, LogMode.ERRORS)) {
            CodaLogger.setMode(mode)
            val trace = requireNotNull(CodaLogger.child())
            withContext(CodaLogger.context(trace)) {
                val health = PluginHealth(spec)
                runCatching {
                    health.invoke("custom", "auth@1", "smsLogin", { 200 }) {
                        pluginSpan(spec, PluginStage.QuickJS, "auth@1.smsLogin", final = false) {
                            health.record(PluginNetworkEvent("custom", "auth@1.smsLogin", "完成", "example.org",
                                200, null, 1, input, input))
                            throw failure
                        }
                    }
                }
                pluginResult(spec, PluginStage.Login, error = java.util.concurrent.CancellationException(input))
            }
            val output = ByteArrayOutputStream()
            CodaLogger.export(LogFormat.JSONL, output, LogFilter(traceId = trace.traceId))
            val wire = output.toString("UTF-8")
            for (secret in listOf("private", "13812345678", "654321", "secret=")) assertFalse(wire.contains(secret))
            val rows = wire.lineSequence().mapNotNull(LogEntry::parse).toList()
            assertTrue(rows.all { it.traceId == trace.traceId })
            val error = rows.single { it.level == LogLevel.ERROR }
            assertEquals(PluginStage.Submit, error.plugin?.stage)
            assertEquals(LoginReason.Challenge, error.plugin?.reason)
            assertEquals(-462, error.plugin?.businessCode)
            assertEquals(200, error.plugin?.http)
            assertTrue(LogFilter(query = "smsLogin", errorsOnly = true).matches(error))
            val pluginFilter = LogFilter(module = LogModule.PLUGIN, pluginId = spec.id, traceId = trace.traceId)
            assertEquals(rows.size, CodaLogger.read(pluginFilter).size)
            assertTrue(CodaLogger.read(pluginFilter.copy(pluginId = "other")).isEmpty())
            assertFalse(LogFilter(module = LogModule.NETWORK).matches(error))
            if (mode == LogMode.STANDARD) {
                assertTrue(rows.any { it.plugin?.host == "example.org" && it.parentId == trace.spanId })
                assertTrue(rows.any { it.module == LogModule.QUICKJS && it.level == LogLevel.WARN })
            } else assertEquals(1, rows.size)
        }
    }

    @Test fun correlatedSourceJobsAndIsolatedTurnsNeverCarryBusinessData() = checkLogger {
        val id = UUID.randomUUID().toString()
        val root = requireNotNull(PlaybackTimeline.traceFor(id))
        val playbackUrl = "https://music.invalid/user/phone?token=example"
        val operation = object : LxLink {
            override val alive = true
            override fun close() = Unit
            override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
                val wire = requireNotNull(LxTraceContext.encode(CodaLogger.current()))
                val trace = requireNotNull(LxTraceContext.decode(wire))
                assertEquals(root.traceId, trace.traceId)
                assertFalse(wire.contains(id))
                assertFalse(wire.contains(playbackUrl))
                assertNull(LxTraceContext.decode(wire + playbackUrl))
                assertNull(LxTraceContext.decode("Z".repeat(64)))
                return payload
            }
        }
        withContext(Dispatchers.Default + CodaLogger.context(root)) {
            PlaybackPerformance.startItem(id, 1)
            PlaybackPerformance.onAudioOutput(8)
            LxRequestScheduler.execute(LxRequestPriority.Playback) {
                LxLog.failure("request", playbackUrl, IOException(playbackUrl))
                tracedTurn(operation, "call", playbackUrl, byteArrayOf(1), Long.MAX_VALUE)
            }
        }
        assertNull(CodaLogger.current())
        val records = CodaLogger.read(LogFilter(traceId = root.traceId))
        assertTrue(records.map { it.module }.containsAll(listOf(
            LogModule.PERFORMANCE, LogModule.SOURCE, LogModule.IPC, LogModule.QUICKJS,
        )))
        val isolated = records.single { it.module == LogModule.QUICKJS }
        assertEquals(root.spanId, isolated.parentId)
        assertNotEquals(root.spanId, isolated.spanId)
        assertEquals(isolated.spanId, records.single { it.module == LogModule.IPC }.spanId)
        assertTrue(records.none { it.text().contains(id) || it.text().contains("music.invalid") })
        CodaLogger.setMode(LogMode.OFF)
        assertNull(LxTraceContext.encode(root))
        assertNull(PlaybackTimeline.traceFor(id))
        assertTrue(CodaLogger.read(LogFilter(traceId = root.traceId)).isNotEmpty())
        val before = CodaLogger.usage().diskBytes
        CodaLogger.event(LogModule.PLAYBACK, "disabled", LogLevel.ERROR)
        PlaybackPerformance.startItem(id, 90)
        assertNull(PlaybackPerformance.currentItem())
        assertEquals(before, CodaLogger.usage().diskBytes)
    }

    @Test fun pluginWordsAndCacheShareTheTraceWithoutCatalogOrRequestData() = checkLogger {
        val root = requireNotNull(CodaLogger.child())
        val track = Track("qq:opaqueMid", "PrivateTitle", "PrivateArtist", duration = 5500)
        val gateway = object : LyricGateway {
            override suspend fun fetch(hit: LyricHit) = QQMusicQrc.parse(org.json.JSONObject().put("lyric", (1..5).joinToString("\n") { i ->
                "[${i * 1000},800]私(${i * 1000},400)密(${i * 1000 + 400},400)"
            }), encoded = false)
            override suspend fun search(source: LyricSource, keyword: String) = emptyList<LyricHit>()
            override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
        }
        val dir = java.io.File(RuntimeEnvironment.getApplication().cacheDir, UUID.randomUUID().toString())
        val repository = LyricRepository(gateway, LyricCache(dir), { t, _ -> LocalLyricInputs(t, emptyMap()) })
        withContext(CodaLogger.context(root)) {
            repeat(2) { assertTrue(repository.resolve(LyricRequest(track), false) {}.selection!!.canFinishEarly) }
        }
        val events = CodaLogger.read(LogFilter(traceId = root.traceId))
        assertTrue(events.map { it.name }.containsAll(listOf("lyrics.hit", "lyrics.automatic.stop.cache")))
        val report = events.joinToString { it.text() }
        for (privateText in listOf("PrivateTitle", "PrivateArtist", "opaqueMid", "privateCookie", "example.invalid", "私密"))
            assertFalse(report.contains(privateText))
    }

    @Test fun rangeStormIsBoundedAndAnOldWindowCannotSurviveOffOrClear() = checkLogger {
        CodaLogger.setMode(LogMode.STANDARD)
        val request = okhttp3.Request.Builder().url("https://invalid.example/sensitive?token=untrusted").build()
        val response = okhttp3.Response.Builder().request(request).code(206).message("private")
            .protocol(okhttp3.Protocol.HTTP_1_1).build()
        val call = SharedHttp.base.newCall(request)
        val root = requireNotNull(CodaLogger.child())
        withContext(Dispatchers.IO + CodaLogger.context(root)) {
            repeat(141) {
                val listener = HttpDiagnostics.create(call)
                listener.responseHeadersEnd(call, response)
                listener.callEnd(call)
            }
            val listener = HttpDiagnostics.create(call)
            listener.callFailed(call, java.io.InterruptedIOException("interrupted"))
            HttpDiagnostics.create(call).callFailed(call, java.net.SocketTimeoutException("sensitive"))
        }
        HttpRangeSummary.drain(CodaLogger.generation)
        val records = CodaLogger.read(LogFilter(module = LogModule.NETWORK))
        val sample = records.single { it.name == "http.response" }
        assertEquals(206L, sample.value)
        assertEquals(root.spanId, sample.parentId)
        assertEquals(140L, records.single { it.name == "http.206.aggregate" }.value)
        assertEquals(LogLevel.WARN, records.single { it.name == "http.timeout" }.level)
        assertTrue(records.none { it.level == LogLevel.ERROR || it.text().contains("sensitive") })
        val stale = HttpDiagnostics.create(call)
        stale.responseHeadersEnd(call, response)
        CodaLogger.setMode(LogMode.OFF)
        assertSame(okhttp3.EventListener.NONE, HttpDiagnostics.create(call))
        CodaLogger.clear()
        CodaLogger.setMode(LogMode.STANDARD)
        stale.callEnd(call)
        HttpRangeSummary.drain(root.generation)
        assertTrue(CodaLogger.read().isEmpty())
    }

    @Test fun reportsOnlyIncludeBoundedBuildAndOsMetadata() = checkLogger {
        CodaLogger.event(LogModule.MEDIA, "test.play")
        for (format in LogFormat.entries) {
            val output = ByteArrayOutputStream()
            assertEquals(1, CodaLogger.export(format, output, LogFilter(module = LogModule.MEDIA)))
            val text = if (format == LogFormat.ZIP) {
                java.util.zip.ZipInputStream(output.toByteArray().inputStream()).use {
                    assertEquals("coda.jsonl", it.nextEntry.name)
                    it.readBytes().toString(Charsets.UTF_8)
                }
            } else output.toString("UTF-8")
            val header = text.lineSequence().first()
            assertTrue(header, header.contains(BuildConfig.COMMIT))
            assertTrue(header.contains(BuildConfig.VERSION_NAME))
            assertTrue(header.contains(android.os.Build.VERSION.SDK_INT.toString()))
            assertFalse(header.contains("fingerprint", true))
            if (format != LogFormat.TXT) assertEquals("environment", org.json.JSONObject(header).getString("type"))
        }
    }

    @Test fun candidateCancellationIsNotAnErrorAndItsOwnTimeoutDoesNotStallTheRace() = checkLogger {
        val root = requireNotNull(CodaLogger.child())
        val result = withContext(Dispatchers.Default + CodaLogger.context(root)) {
            kotlinx.coroutines.withTimeout(3_000) {
                racePlayback(listOf(1, 2, 3), windowMs = 5000, deadlineMs = 10_000) { option ->
                    when (option) {
                        1 -> throw TrackUnavailable()
                        2 -> kotlinx.coroutines.withTimeout(20) { kotlinx.coroutines.delay(3000); 0 }
                        else -> throw java.io.InterruptedIOException()
                    }
                }
            }
        }
        assertNull(result.choice)
        assertEquals(PlaybackFailureKind.Timeout, classifyPlaybackFailure(result.causes[2]))
        assertEquals(PlaybackFailureKind.Cancelled, classifyPlaybackFailure(result.causes[3]))
        val events = CodaLogger.read(LogFilter(traceId = root.traceId))
        assertTrue(events.none { it.level == LogLevel.ERROR })
        assertTrue(events.any { it.name == "probe.unavailable" })
        assertTrue(events.any { it.name == "probe.timeout" })
        assertTrue(events.any { it.name == "probe.cancelled" })
        assertTrue(events.any { it.name == "race.exhausted" })
    }

    @Test fun clearInvalidatesWorkThatOutlivesTheCurrentGeneration() = checkLogger {
        val root = requireNotNull(CodaLogger.child())
        val start = CountDownLatch(4)
        val proceed = CountDownLatch(1)
        val tasks = List(4) {
            async(Dispatchers.IO + CodaLogger.context(root)) {
                repeat(120) { CodaLogger.event(LogModule.CACHE, "old.write") }
                start.countDown()
                check(proceed.await(15, TimeUnit.SECONDS))
                repeat(120) { CodaLogger.event(LogModule.SOURCE, "old.completion") }
            }
        }
        try {
            assertTrue(start.await(15, TimeUnit.SECONDS))
            assertTrue(CodaLogger.read().isNotEmpty())
            CodaLogger.clear()
        } finally {
            proceed.countDown()
        }
        tasks.awaitAll()
        assertNull(LxTraceContext.encode(root))
        CodaLogger.event(LogModule.APP, "new.start")
        assertEquals(listOf("new.start"), CodaLogger.read().map { it.name })
        CodaLogger.setMode(LogMode.OFF)
        val output = ByteArrayOutputStream()
        assertEquals(1, CodaLogger.export(LogFormat.JSONL, output))
        assertFalse(output.toString("UTF-8").contains("old."))
        CodaLogger.clear()
        assertEquals(0L, CodaLogger.usage().diskBytes)
    }
}
