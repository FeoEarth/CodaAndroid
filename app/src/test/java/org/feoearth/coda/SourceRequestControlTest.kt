// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SourceRequestControlTest {
    private val prelude = java.io.File("src/main/assets/lx-host.js").readText()

    @Test fun http429IsSharedAndHonorsRetryAfter() {
        LxServiceCooldown.clear()
        val hits = AtomicInteger()
        val client = lxScriptClient.newBuilder().addInterceptor { chain ->
            hits.incrementAndGet()
            response(chain.request(), 429, "Retry-After" to "30", "{}")
        }.build()
        val script = """
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              lx.request('https://limit.example.com/meta', (err) => err ? reject(err) : resolve('https://cdn.example.com/a.mp3'))
            }))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        LxScriptHost(prelude, httpClient = client, label = "limit").use { host ->
            host.load(script, JSONObject())
            val first = assertThrows(LxServiceLimit::class.java) { host.musicUrl("wy", "128k", JSONObject()) }
            assertTrue(first.message.orEmpty().contains("429"))
            val second = assertThrows(LxServiceLimit::class.java) { host.musicUrl("wy", "128k", JSONObject()) }
            assertTrue(second.message.orEmpty().contains("429"))
        }
        assertEquals(1, hits.get())
    }

    @Test fun http502Through504UseOnlyTheBoundedRetryBudget() {
        try {
            for (status in 502..504) {
                LxServiceCooldown.clear()
                val hits = AtomicInteger()
                val client = lxScriptClient.newBuilder().addInterceptor { chain ->
                    hits.incrementAndGet()
                    response(chain.request(), status, null, "unavailable")
                }.build()
                val script = """
                    lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
                      lx.request('https://busy$status.example.com/meta', (err) => err ? reject(err) : resolve('https://cdn.example.com/a.mp3'))
                    }))
                    lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
                """.trimIndent()
                LxScriptHost(prelude, httpClient = client, label = "busy-$status").use { host ->
                    host.load(script, JSONObject())
                    val failure = assertThrows(java.io.IOException::class.java) {
                        host.musicUrl("wy", "128k", JSONObject())
                    }
                    assertTrue(failure.message.orEmpty().contains(status.toString()))
                }
                assertEquals("status=$status", 3, hits.get())
            }
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun exhaustedTransientNetworkRetriesKeepTheScriptCallbackErrorContract() {
        LxServiceCooldown.clear()
        val attempts = AtomicInteger()
        val client = lxScriptClient.newBuilder().addInterceptor {
            attempts.incrementAndGet()
            throw java.net.ConnectException("temporary network failure")
        }.build()
        val script = """
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              lx.request('https://network.example.com/meta', (err) => err ? reject(err) : resolve('https://cdn.example.com/a.mp3'))
            }))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        try {
            LxScriptHost(prelude, httpClient = client, label = "network").use { host ->
                host.load(script, JSONObject())
                val failure = assertThrows(LxScriptException::class.java) {
                    host.musicUrl("wy", "128k", JSONObject())
                }
                assertTrue(failure.message.orEmpty().contains("音源网络请求失败"))
            }
            assertEquals(3, attempts.get())
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun http429AutomaticallyResumesAfterRetryAfterWithinTheQueryBudget() {
        LxServiceCooldown.clear()
        val hits = AtomicInteger()
        val client = lxScriptClient.newBuilder().addInterceptor { chain ->
            if (hits.incrementAndGet() == 1) response(chain.request(), 429, "Retry-After" to "1", "{}")
            else response(chain.request(), 200, null, """{"url":"https://cdn.example.com/recovered.mp3"}""")
        }.build()
        val script = """
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              lx.request('https://resume.example.com/meta', (err, res, body) => err ? reject(err) : resolve(body.url))
            }))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        try {
            LxScriptHost(prelude, httpClient = client, label = "resume").use { host ->
                host.load(script, JSONObject())
                assertEquals("https://cdn.example.com/recovered.mp3", host.musicUrl("wy", "128k", JSONObject()))
            }
            assertEquals(2, hits.get())
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun identicalRequestsInsideOneAuthorizedRuntimeAreMergedButRequestParametersAreNot() {
        LxServiceCooldown.clear()
        val hits = AtomicInteger()
        val client = lxScriptClient.newBuilder().addInterceptor { chain ->
            hits.incrementAndGet()
            response(chain.request(), 200, null, """{"url":"https://cdn.example.com/shared.mp3"}""")
        }.build()
        val script = """
            let parserCalls = 0
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              const parserCall = ++parserCalls
              let received = 0
              const done = (err, res, body) => {
                if (err) return reject(err)
                if (++received === 2) resolve(body.url + "?parserCall=" + parserCall)
              }
              lx.request('https://merge.example.com/meta', done)
              lx.request('https://merge.example.com/meta', done)
            }))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        try {
            val observedParserCalls = mutableListOf<Int>()
            LxScriptHost(prelude, httpClient = client, label = "merge").use { host ->
                host.load(script, JSONObject())
                repeat(100) { index ->
                    val resolved = host.musicUrl("wy", "128k", JSONObject())
                    val parserCall = URI(resolved).rawQuery?.substringAfter("parserCall=")?.toIntOrNull()
                    assertEquals("script parser invocation for iteration $index", index + 1, parserCall)
                    observedParserCalls += parserCall ?: -1
                }
            }
            assertEquals("script parser invocations", 100, observedParserCalls.size)
            assertEquals("last script parser invocation", 100, observedParserCalls.last())
            assertEquals("actual HTTP exchanges, not parser invocations", 100, hits.get())
            val base = JSONObject().put("id", "one").put("url", "https://merge.example.com/meta")
                .put("method", "GET").put("headers", JSONObject().put("X-Context", "a"))
            val sameWithoutId = JSONObject(base.toString()).put("id", "two")
            val differentHeader = JSONObject(base.toString()).put("headers", JSONObject().put("X-Context", "b"))
            assertEquals(LxScriptHttp.requestKey(base, "grant-a"), LxScriptHttp.requestKey(sameWithoutId, "grant-a"))
            assertNotEquals(LxScriptHttp.requestKey(base, "grant-a"), LxScriptHttp.requestKey(differentHeader, "grant-a"))
            assertNotEquals(LxScriptHttp.requestKey(base, "grant-a"), LxScriptHttp.requestKey(base, "grant-b"))
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun rateLimitStopsTheQualityWalk() {
        repeat(25) { iteration ->
            LxServiceCooldown.clear()
            val tokens = java.util.concurrent.CopyOnWriteArrayList<String>()
            val entered = CountDownLatch(3)
            val error = assertThrows("iteration=$iteration", LxServiceLimit::class.java) {
                resolveCustomAudio(
                    listOf("wy", "tx"),
                    tokensFor = { listOf("flac", "320k", "128k", "extra") },
                    infoFor = { platform -> CustomAudioMatch(JSONObject(), "matched-$platform") },
                    request = { _, token, _ ->
                        tokens += token
                        entered.countDown()
                        if (!entered.await(1, TimeUnit.SECONDS)) throw java.io.IOException("second in-flight request did not start")
                        throw LxServiceLimit("https://limit.example", 429, "服务限流 HTTP 429")
                    },
                    probe = { null },
                )
            }
            assertEquals("in-flight requests before 429, iteration=$iteration", 3, tokens.size)
            assertTrue("unexpected token, iteration=$iteration", tokens.all { it in listOf("flac", "320k", "128k", "extra") })
            assertTrue(error.message.orEmpty().contains("429"))
        }
    }

    @Test fun platformMatchPropagatesTransientFailuresButKeepsOrdinarySearchFallback() {
        val failures = listOf<Exception>(
            LxServiceLimit("https://match.example", 429, "rate limited"),
            LxServiceCoolingDown("https://match.example", 429, "cooling down"),
            LxServiceUnavailable("https://match.example", 503, "unavailable"),
            LxRequestTimeout("match timeout"),
            LxQueryCancelled("match cancelled"),
        )
        failures.forEach { failure ->
            val thrown = assertThrows(Exception::class.java) {
                runPlatformMatchSearch<String> { throw failure }
            }
            assertTrue("${failure::class.java.simpleName} was replaced", thrown === failure)
        }

        assertEquals(null, runPlatformMatchSearch<String> {
            throw java.io.IOException("deterministic catalog failure")
        })
        val interrupted = assertThrows(LxQueryCancelled::class.java) {
            runPlatformMatchSearch<String> { throw java.io.InterruptedIOException("cancelled") }
        }
        assertEquals("音质查询已取消", interrupted.message)
        assertThrows(LxQueryCancelled::class.java) {
            runPlatformMatchSearch<String> { throw java.util.concurrent.CancellationException("cancelled") }
        }
    }

    @Test fun networkDeadlineAtDiscoveryCannotCancelAValidIndependentSource() {
        listOf(java.net.SocketTimeoutException(), java.io.InterruptedIOException("timeout"),
            java.io.InterruptedIOException("read timed out")).forEach { deadline ->
            val timeout = assertThrows(LxRequestTimeout::class.java) {
                runPlatformMatchSearch<CustomAudioMatch> { throw deadline }
            }
            assertTrue(timeout.cause === deadline)
            assertEquals(PlaybackFailureKind.Timeout, classifyPlaybackFailure(timeout))
        }
        val requests = AtomicInteger()
        val audio = resolveCustomAudio(
            listOf("wy", "tx"),
            tokensFor = { listOf("128k") },
            infoFor = { platform ->
                if (platform == "wy") throw java.net.SocketTimeoutException()
                CustomAudioMatch(JSONObject(), "valid")
            },
            request = { platform, _, _ ->
                assertEquals("tx", platform)
                requests.incrementAndGet()
                URI("https://cdn.example.com/s.mp3")
            },
            probe = { url -> OfficialAudio(url, AudioQuality.Standard, bitrate = 128_000,
                durationMs = 180_000, verification = AudioVerification.Verified) },
            supportsDecoder = { true },
        )
        assertEquals("tx", audio?.sourcePlatform)
        assertEquals(1, requests.get())
        assertEquals(PlaybackFailureKind.ScriptInit, classifyPlaybackFailure(LxDisconnected()))
    }

    @Test fun cancellationStopsLaterQualitiesWithoutAGenericFailure() {
        repeat(25) { iteration ->
            val tokens = java.util.concurrent.CopyOnWriteArrayList<String>()
            val entered = CountDownLatch(3)
            val error = assertThrows("iteration=$iteration", LxQueryCancelled::class.java) {
                resolveCustomAudio(
                    listOf("wy"),
                    tokensFor = { listOf("flac", "320k", "128k", "extra") },
                    infoFor = { platform -> CustomAudioMatch(JSONObject(), "matched-$platform") },
                    request = { _, token, _ ->
                        tokens += token
                        entered.countDown()
                        if (!entered.await(1, TimeUnit.SECONDS)) throw java.io.IOException("second in-flight request did not start")
                        throw java.io.InterruptedIOException("音质请求已取消")
                    },
                    probe = { null },
                )
            }
            assertEquals("in-flight requests before cancellation, iteration=$iteration", 3, tokens.size)
            assertEquals("音质查询已取消", error.message)
        }
    }

    @Test fun oneResolutionIsSharedUntilItExpires() {
        LxPlaybackCache.clear()
        val calls = AtomicInteger()
        val audio = OfficialAudio(URI("https://cdn.example.com/a.mp3"), AudioQuality.Standard, bitrate = 128_000, durationMs = 180_000, verification = AudioVerification.Verified)
        val start = CountDownLatch(1)
        val entered = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val tasks = (0 until 2).map {
                pool.submit<OfficialAudio> {
                    entered.countDown()
                    assertTrue(start.await(2, TimeUnit.SECONDS))
                    LxPlaybackCache.share("source|song|tx|128k") {
                        calls.incrementAndGet()
                        Thread.sleep(150)
                        audio
                    }
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            start.countDown()
            assertEquals(audio, tasks[0].get(2, TimeUnit.SECONDS))
            assertEquals(audio, tasks[1].get(2, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
            assertEquals(audio, LxPlaybackCache.share("source|song|tx|128k") { throw IllegalStateException("should reuse") })
        } finally {
            pool.shutdownNow()
            LxPlaybackCache.clear()
        }
    }

    @Test fun cancellingARunningRequestInterruptsOnlyItsRuntime() {
        LxServiceCooldown.clear()
        val entered = CountDownLatch(1)
        val callCancelled = CountDownLatch(1)
        val client = lxScriptClient.newBuilder().addInterceptor { chain ->
            entered.countDown()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!chain.call().isCanceled() && System.nanoTime() < until) {
                try {
                    Thread.sleep(5)
                } catch (_: InterruptedException) {
                    // Future cancellation interrupts this worker; keep observing Call.cancel().
                }
            }
            if (chain.call().isCanceled()) callCancelled.countDown()
            response(chain.request(), 200, null, """{"url":"https://cdn.example.com/full.mp3"}""")
        }.build()
        val script = """
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              lx.request('https://hold.example.com/meta', (err, res, body) => err ? reject(err) : resolve(body.url))
            }))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        LxScriptHost(prelude, httpClient = client, label = "cancel").use { host ->
            host.load(script, JSONObject())
            val worker = Thread {
                try {
                    host.musicUrl("wy", "128k", JSONObject())
                } catch (_: LxQueryCancelled) {
                }
            }
            worker.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            worker.interrupt()
            assertTrue(callCancelled.await(2, TimeUnit.SECONDS))
            worker.join(4_000)
            assertFalse(worker.isAlive)
            assertTrue(host.broken)
            assertThrows(java.io.IOException::class.java) {
                host.musicUrl("wy", "128k", JSONObject())
            }
        }
    }

    @Test fun cancellingAQueuedCallDoesNotCancelTheRunningQuickJsCall() {
        LxServiceCooldown.clear()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hits = AtomicInteger()
        val client = lxScriptClient.newBuilder().addInterceptor { chain ->
            hits.incrementAndGet()
            entered.countDown()
            assertTrue(release.await(3, TimeUnit.SECONDS))
            response(chain.request(), 200, null, """{"url":"https://cdn.example.com/full.mp3"}""")
        }.build()
        val script = """
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              lx.request('https://queue.example.com/meta', (err, res, body) => err ? reject(err) : resolve(body.url))
            }))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val firstResult = AtomicReference<String?>()
        val firstFailure = AtomicReference<Throwable?>()
        LxScriptHost(prelude, httpClient = client, label = "queued-cancel").use { host ->
            host.load(script, JSONObject())
            val running = Thread {
                try { firstResult.set(host.musicUrl("wy", "128k", JSONObject())) }
                catch (error: Throwable) { firstFailure.set(error) }
            }
            running.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val queuedFailure = AtomicReference<Throwable?>()
            val queued = Thread {
                try { host.musicUrl("wy", "128k", JSONObject()) }
                catch (error: Throwable) { queuedFailure.set(error) }
            }
            queued.start()
            val queuedUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (queued.state !in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) && System.nanoTime() < queuedUntil) Thread.yield()
            assertTrue(queued.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING))
            queued.interrupt()
            queued.join(2_000)
            assertFalse(queued.isAlive)
            assertTrue(queuedFailure.get() is LxQueryCancelled)
            release.countDown()
            running.join(3_000)
            assertFalse(running.isAlive)
            assertEquals("https://cdn.example.com/full.mp3", firstResult.get())
            assertEquals(null, firstFailure.get())
            assertFalse(host.broken)
            assertEquals("https://cdn.example.com/full.mp3", host.musicUrl("wy", "128k", JSONObject()))
            assertFalse(host.broken)
        }
        assertEquals(2, hits.get())
        LxServiceCooldown.clear()
    }

    @Test fun probeNamesTheFailureAndAcceptsARealMpegStream() {
        LxServiceCooldown.clear()
        val frameCount = 6_891
        val header = mp3Frames(2).apply {
            "Xing".toByteArray().copyInto(this, 36)
            this[43] = 1
            for (index in 0..3) this[44 + index] = ((frameCount ushr (24 - index * 8)) and 0xff).toByte()
        }
        val spec = AudioHeader.specification(header)
        assertEquals("audio/mpeg", spec?.mime)
        val bitrate = spec?.bitrate ?: 0
        assertTrue("bitrate=$bitrate", bitrate > 0)
        val tier = spec?.tier(bitrate)
        assertFalse(tier == AudioQuality.Lossless || tier == AudioQuality.HiRes)
        assertFalse(AudioQuality.Lossless.fulfilledBy(tier))
        val length = bitrate.toLong() * 180 / 8
        val duration = requireNotNull(AudioHeader.containerDurationMs(header, length))
        assertEquals(frameCount.toLong() * 1152 * 1000 / 44_100, duration)
        val client = lxMediaClient.newBuilder().addInterceptor { chain ->
            val code = if (chain.request().url.encodedPath.endsWith("/denied")) 403 else 200
            val body = if (code == 200) header else "no".toByteArray()
            response(chain.request(), code, null, body, "audio/mpeg", length)
        }.build()
        val rejected = assertThrows(AudioProbeFailure::class.java) {
            OfficialAudioProbe.remote(URI("https://cdn.example.com/denied"), null, 180_000, importedClient = client)
        }
        assertTrue(rejected.message.orEmpty().contains("CDN 拒绝访问"))
        assertTrue(rejected.message.orEmpty().contains("403"))
        val audio = OfficialAudioProbe.remote(URI("https://cdn.example.com/song.mp3"), null, 180_000, importedClient = client)
        assertEquals(tier, audio?.quality)
        assertEquals(true, audio?.verified)
        assertEquals(bitrate, audio?.bitrate)
        assertFalse(AudioQuality.Lossless.fulfilledBy(audio?.quality))

        val cbrClient = lxMediaClient.newBuilder().addInterceptor { chain ->
            response(chain.request(), 200, null, mp3Frames(2), "audio/mpeg", length)
        }.build()
        assertThrows(AudioProbeFailure::class.java) {
            OfficialAudioProbe.remote(URI("https://cdn.example.com/cbr.mp3"), null, duration, importedClient = cbrClient)
        }

        val mismatch = assertThrows(AudioProbeFailure::class.java) {
            OfficialAudioProbe.remote(URI("https://cdn.example.com/song.mp3"), null, 20_000, importedClient = client)
        }
        assertTrue(mismatch.message.orEmpty().contains("时长"))
        val flac = flacHeader(44_100, 180)
        assertEquals(180_000L, AudioHeader.flacDurationMs(flac))
        assertEquals(AudioQuality.Lossless, AudioHeader.specification(flac)?.tier(900_000))
    }

    @Test fun flacStreamInfoVerifiesTheActualMediaWithoutAContainerSeek() {
        LxServiceCooldown.clear()
        val sampleRate = 96_000
        val bitDepth = 24
        val channels = 2
        val totalSamples = sampleRate.toLong() * 172_983 / 1_000
        val header = flacStreamInfo(sampleRate, bitDepth, channels, totalSamples)
        val length = 24_000_000L
        val expectedDuration = totalSamples * 1_000 / sampleRate
        val specification = AudioHeader.specification(header)
        assertEquals(AudioSpecification("audio/flac", sampleRate, bitDepth, channels), specification)
        assertEquals(expectedDuration, AudioHeader.flacDurationMs(header))
        assertEquals(AudioHeader.DurationEvidence.Actual, AudioHeader.duration(header, length).evidence)

        val tagged = ByteArray(10) + header
        "ID3".toByteArray().copyInto(tagged)
        assertEquals(specification, AudioHeader.specification(tagged))
        assertEquals(expectedDuration, AudioHeader.flacDurationMs(tagged))

        val requests = AtomicInteger()
        val client = lxMediaClient.newBuilder().addInterceptor { chain ->
            requests.incrementAndGet()
            response(chain.request(), 200, null, header, "audio/flac", length)
        }.build()
        val audio = requireNotNull(OfficialAudioProbe.remote(
            URI("https://cdn.example.com/song.flac"), null, expectedDuration, importedClient = client,
        ))
        assertTrue(audio.verified)
        assertEquals(AudioQuality.HiRes, audio.quality)
        assertEquals(expectedDuration, audio.durationMs)
        assertEquals(sampleRate, audio.specification?.sampleRate)
        assertEquals(bitDepth, audio.specification?.bitsPerSample)
        assertEquals(channels, audio.specification?.channels)
        assertEquals(estimatedBitrate(length, expectedDuration), audio.bitrate)
        assertEquals(AudioBitrateSource.FileEstimate, audio.bitrateSource)
        assertTrue(audio.estimatedBitrate)
        assertEquals("audio/flac", audio.specification?.mime)
        assertEquals(1, requests.get())
        LxServiceCooldown.clear()
    }

    @Test fun anExactFlacRequestRejectsA192KbpsStreamAndAPreview() {
        val mpeg = OfficialAudio(
            URI("https://cdn.example.com/a.mp3"), AudioQuality.Higher, bitrate = 192_304,
            specification = AudioSpecification("audio/mpeg", 44_100, channels = 2, bitrate = 192_304),
            durationMs = 180_000, verification = AudioVerification.Verified,
        )
        val downgrade = assertThrows(TrackUnavailable::class.java) {
            resolveCustomAudio(
                listOf("tx"),
                tokensFor = { listOf("flac") },
                infoFor = { platform -> CustomAudioMatch(JSONObject(), "matched-$platform") },
                request = { _, _, _ -> URI("https://cdn.example.com/a.mp3") },
                probe = { mpeg },
                supportsDecoder = { true },
            )
        }
        assertTrue(downgrade.message.orEmpty().contains("192304"))
        val preview = assertThrows(TrackUnavailable::class.java) {
            resolveCustomAudio(
                listOf("tx"),
                tokensFor = { listOf("128k") },
                infoFor = { platform -> CustomAudioMatch(JSONObject(), "matched-$platform") },
                request = { _, _, _ -> URI("https://cdn.example.com/preview.mp3") },
                probe = {
                    OfficialAudio(URI("https://cdn.example.com/preview.mp3"), AudioQuality.Standard, bitrate = 32_000,
                        specification = AudioSpecification("audio/mpeg", 44_100, channels = 2, bitrate = 32_000),
                        durationMs = 30_000, durationEvidence = AudioHeader.DurationEvidence.Actual, verification = AudioVerification.Verified)
                },
                expectedDurationMs = 180_000,
                supportsDecoder = { true },
            )
        }
        assertEquals("仅提供试听片段", preview.message)
    }

    private fun response(request: okhttp3.Request, code: Int, header: Pair<String, String>?, body: String, type: String = "application/json") =
        response(request, code, header, body.toByteArray(), type, body.length.toLong())

    private fun response(request: okhttp3.Request, code: Int, header: Pair<String, String>?, body: ByteArray, type: String, length: Long): okhttp3.Response {
        val builder = okhttp3.Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
            .body(body.toResponseBody(type.toMediaType()))
            .header("Content-Length", length.toString())
        if (code == 200) builder.header("Content-Range", "bytes 0-${body.size - 1}/$length")
        header?.let { builder.header(it.first, it.second) }
        return builder.build()
    }

    private fun mp3Frames(count: Int): ByteArray {
        val frameLength = 417
        return ByteArray(frameLength * count).also { data ->
            repeat(count) { offset ->
                data[offset * frameLength] = 0xff.toByte()
                data[offset * frameLength + 1] = 0xfb.toByte()
                data[offset * frameLength + 2] = 0x90.toByte()
                data[offset * frameLength + 3] = 0
            }
        }
    }

    private fun flacHeader(sampleRate: Int, seconds: Int): ByteArray =
        flacStreamInfo(sampleRate, 16, 2, sampleRate.toLong() * seconds)

    private fun flacStreamInfo(sampleRate: Int, bitDepth: Int, channels: Int, totalSamples: Long): ByteArray {
        val packed = (sampleRate.toLong() shl 44) or
            (((channels - 1).toLong() and 0x7) shl 41) or
            (((bitDepth - 1).toLong() and 0x1f) shl 36) or (totalSamples and 0xFFFFFFFFFL)
        val bytes = ByteArray(42)
        bytes[0] = 'f'.code.toByte(); bytes[1] = 'L'.code.toByte(); bytes[2] = 'a'.code.toByte(); bytes[3] = 'C'.code.toByte()
        bytes[4] = 0x80.toByte()
        bytes[7] = 34
        for (index in 0 until 8) bytes[18 + index] = ((packed ushr (56 - index * 8)) and 0xff).toByte()
        return bytes
    }
}
