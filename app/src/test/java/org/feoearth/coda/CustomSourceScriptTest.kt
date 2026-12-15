// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import com.whl.quickjs.wrapper.QuickJSContext
import com.whl.quickjs.wrapper.QuickJSException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URI
import java.nio.charset.Charset
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher

class CustomSourceScriptTest {
    @org.junit.After fun endDiagnostics() = CodaLogger.setMode(LogMode.OFF)

    private val prelude = java.io.File("src/main/assets/lx-host.js").readText()

    @Test fun readsOnlyTheLeadingHeader() {
        val header = CustomSourceScript.header(script)
        assertEquals("Fixture Source", header["name"])
        assertEquals("1.2.0", header["version"])
        assertEquals("Coda", header["author"])
        assertTrue(CustomSourceScript.header("const a = 1 /* @name Late */").isEmpty())
    }

    @Test fun versionKeepsASingleV() {
        assertEquals("v5", CustomSourceScript.detail("5", ""))
        assertEquals("v5 · w", CustomSourceScript.detail("v5", "w"))
        assertEquals("V3.0.0", CustomSourceScript.detail("V3.0.0", ""))
        assertNull(CustomSourceScript.detail("", ""))
        assertEquals("网易云、QQ 音乐 · 最高 flac", CustomSourceScript.capabilitySummary(mapOf(
            "wy" to listOf("128k", "flac"), "tx" to listOf("320k"), "mg" to emptyList(),
        )))
    }

    @Test fun stepsDownThroughDeclaredTiersAndKeepsTheTracksPlatformFirst() {
        assertEquals(listOf("flac", "320k", "128k"), CustomSourceScript.tokens(AudioQuality.HiRes, listOf("128k", "320k", "flac"), exact = false))
        assertEquals(listOf("flac", "320k", "128k"), CustomSourceScript.tokens(AudioQuality.Standard, listOf("128k", "320k", "flac"), exact = false, highest = true))
        assertEquals(listOf("128k"), CustomSourceScript.tokens(AudioQuality.Standard, listOf("128k", "flac"), exact = true))
        assertEquals(listOf("flac"), CustomSourceScript.tokens(AudioQuality.Standard, listOf("flac"), exact = false))
        assertTrue(CustomSourceScript.tokens(AudioQuality.Extra, emptyList(), exact = false).isEmpty())
        assertNull(CustomSourceScript.selectToken(AudioQuality.HiRes, listOf("128k", "320k", "flac"), exact = true))
        assertEquals("320k", CustomSourceScript.selectToken(AudioQuality.Lossless, listOf("320k"), exact = false))
        assertNull(CustomSourceScript.platform(MusicProvider.Bodian))
        assertEquals(listOf("wy"), CustomSourceScript.platforms(MusicProvider.Bodian, setOf("kw", "wy")))
        assertTrue(CustomSourceScript.platforms(MusicProvider.Bodian, setOf("kw")).isEmpty())
        assertEquals(listOf("tx", "wy", "kg"), CustomSourceScript.platforms(MusicProvider.QQ, setOf("wy", "tx", "kg", "kw")))
        assertEquals(listOf("wy", "tx", "kg"), CustomSourceScript.platforms(MusicProvider.Qishui, setOf("wy", "tx", "kg", "kw")))
        assertEquals(listOf("kg"), CustomSourceScript.platforms(MusicProvider.Netease, setOf("kg")))
    }

    @Test fun qualityRowsUseOnlyDeclaredTokensInDescendingOrder() {
        assertEquals(listOf(AudioQuality.HiRes, AudioQuality.Lossless, AudioQuality.Extra, AudioQuality.Standard),
            CustomSourceScript.qualityTiers(listOf("128k", "320k", "flac", "flac24bit")))
        assertEquals(listOf(AudioQuality.Lossless, AudioQuality.Standard),
            CustomSourceScript.qualityTiers(listOf("128k", "unknown", "flac")))
        assertTrue(CustomSourceScript.qualityTiers(emptyList()).isEmpty())
        assertTrue(CustomSourceScript.qualityTiers(listOf("unknown")).isEmpty())
        assertNull(CustomSourceScript.selectToken(AudioQuality.HiRes, listOf("unknown"), exact = true))
        assertEquals(listOf("unknown"), CustomSourceScript.tokens(AudioQuality.Standard, listOf("unknown"), exact = false, highest = true))
    }

    @Test fun declaredExtensionTokensAreDiscoveredButNeverClassifiedByTheirNames() {
        val declared = listOf("master24", "flac", "spatial-plus", "", "x".repeat(129))
        assertEquals(listOf("flac", "master24", "spatial-plus"), CustomSourceScript.declaredTokens(declared))
        assertEquals(listOf("flac", "master24", "spatial-plus"),
            CustomSourceScript.tokens(AudioQuality.Lossless, declared, exact = false))
        assertEquals(AudioQuality.Lossless, CustomSourceScript.qualityOf("flac"))
        assertNull(CustomSourceScript.qualityOf("master24"))
        assertNull(CustomSourceScript.qualityOf("spatial-plus"))
        assertNull(CustomSourceScript.qualityOf("master"))
    }

    @Test fun discoveryUsesEveryDeclaredExtensionTokenButNeverInventsOne() {
        val declared = listOf("stream-a", "320k", "lossless-x", "stream-a", " ")
        assertEquals(listOf("320k", "stream-a", "lossless-x"), CustomSourceScript.discoveryTokens(declared))
        assertEquals(emptyList<String>(), CustomSourceScript.discoveryTokens(emptyList()))
        assertNull(CustomSourceScript.qualityOf("lossless-x"))
        assertNull(CustomSourceScript.qualityOf("master24"))
    }

    @Test fun discoveryKeepsACompleteResourceWhoseActualQualityDiffersFromItsToken() {
        val fullLossy = OfficialAudio(
            URI("https://audio.example.com/full.mp3"), AudioQuality.Standard, verification = AudioVerification.Verified,
            specification = AudioSpecification("audio/mpeg", 44_100, channels = 2, bitrate = 128_000),
            durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val discovered = resolveCustomAudioCandidates(
            platforms = listOf("wy"),
            tokensFor = { listOf("flac") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched-1") },
            request = { _, token, _ -> assertEquals("flac", token); fullLossy.url },
            probe = { fullLossy },
            expectedDurationMs = 180_000,
            supportsDecoder = { true },
        ).single()
        assertEquals(AudioQuality.Standard, discovered.quality)
        assertEquals("flac", discovered.requestedToken)
        assertEquals(AudioQuality.Lossless, discovered.requestedQuality)
        assertEquals(listOf(CustomAudioToken("wy", "flac", "matched-1")), discovered.requestMappings)

        val strict = assertThrows(TrackUnavailable::class.java) {
            resolveCustomAudio(
                platforms = listOf("wy"),
                tokensFor = { listOf("flac") },
                infoFor = { CustomAudioMatch(JSONObject(), "matched-1") },
                request = { _, _, _ -> fullLossy.url },
                probe = { fullLossy },
                expectedDurationMs = 180_000,
                minimumActualQuality = AudioQuality.Lossless,
                supportsDecoder = { true },
            )
        }
        assertTrue(strict.message.orEmpty().contains("实际是标准"))
    }

    @Test fun discoveryMergesDeclaredTokensForTheSameValidatedResourceAndProbesMediaOnce() {
        val full = OfficialAudio(
            URI("https://audio.example.com/same.flac"), AudioQuality.HiRes, verification = AudioVerification.Verified,
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        var probes = 0
        val candidates = resolveCustomAudioCandidates(
            platforms = listOf("wy"),
            tokensFor = { listOf("master24", "lossless-x") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched-1") },
            request = { _, _, _ -> full.url },
            probe = { probes++; full },
            expectedDurationMs = 180_000,
            supportsDecoder = { true },
        )
        assertEquals(1, probes)
        assertEquals(1, candidates.size)
        assertEquals(
            listOf("master24", "lossless-x"),
            candidates.single().requestMappings.map(CustomAudioToken::token),
        )
        assertEquals("master24", candidates.single().requestedToken)
        assertEquals(AudioQuality.HiRes, candidates.single().quality)
        assertTrue(candidates.single().requestMappings.none { CustomSourceScript.qualityOf(it.token) == AudioQuality.Master })
    }

    @Test fun discoveryKeepsTheSameResourceSeparateAcrossPlatforms() {
        val shared = OfficialAudio(
            URI("https://audio.example.com/shared.flac"), AudioQuality.HiRes, fileId = "shared-file",
            verification = AudioVerification.Verified, specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val probes = AtomicInteger()
        val candidates = resolveCustomAudioCandidates(
            platforms = listOf("wy", "tx"),
            tokensFor = { listOf("flac") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched-shared") },
            request = { _, _, _ -> shared.url },
            probe = { probes.incrementAndGet(); shared },
            expectedDurationMs = 180_000,
            supportsDecoder = { true },
        )

        assertEquals(2, candidates.size)
        assertEquals(2, probes.get())
        assertEquals(listOf("tx", "wy"), candidates.map(OfficialAudio::sourcePlatform))
        assertEquals(setOf("tx", "wy"), candidates.map { it.requestMappings.single().platform }.toSet())
        assertTrue(candidates.all { it.fileId == "shared-file" && it.matchedTrackId == "matched-shared" })
    }

    @Test fun discoveryKeepsTheSameResourceSeparateAcrossMatchedTrackIds() {
        val shared = OfficialAudio(
            URI("https://audio.example.com/shared.flac"), AudioQuality.HiRes, fileId = "shared-file",
            verification = AudioVerification.Verified, specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val matches = AtomicInteger()
        val probes = AtomicInteger()
        val candidates = resolveCustomAudioCandidates(
            platforms = listOf("wy", "wy"),
            tokensFor = { listOf("flac") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched-${matches.incrementAndGet()}") },
            request = { _, _, _ -> shared.url },
            probe = { probes.incrementAndGet(); shared },
            expectedDurationMs = 180_000,
            supportsDecoder = { true },
        )

        assertEquals(2, candidates.size)
        assertEquals(2, probes.get())
        assertEquals(listOf("matched-1", "matched-2"), candidates.map(OfficialAudio::matchedTrackId))
        assertEquals(setOf("matched-1", "matched-2"), candidates.map { it.requestMappings.single().matchedTrackId }.toSet())
    }

    @Test fun sameResourceBindingUsesDeclaredTokenOrderWhenLaterTokenFinishesFirst() {
        val full = OfficialAudio(
            URI("https://audio.example.com/same.flac"), AudioQuality.HiRes,
            verification = AudioVerification.Verified, specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val firstStarted = CountDownLatch(1)
        val laterTokenProbed = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val probes = AtomicInteger()
        val result = AtomicReference<List<OfficialAudio>?>()
        val failure = AtomicReference<Throwable?>()
        val resolver = Thread {
            try {
                result.set(resolveCustomAudioCandidates(
                    platforms = listOf("wy"),
                    tokensFor = { listOf("token-a", "token-b") },
                    infoFor = { CustomAudioMatch(JSONObject(), "matched-1") },
                    request = { _, token, _ ->
                        if (token == "token-a") {
                            firstStarted.countDown()
                            check(releaseFirst.await(3, TimeUnit.SECONDS))
                        }
                        full.url
                    },
                    probe = { probes.incrementAndGet(); laterTokenProbed.countDown(); full },
                    expectedDurationMs = 180_000,
                    supportsDecoder = { true },
                ))
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        try {
            resolver.start()
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
            assertTrue(laterTokenProbed.await(2, TimeUnit.SECONDS))
        } finally {
            releaseFirst.countDown()
            resolver.join(3_000)
        }

        assertFalse("Resolver should finish after both tokens are released", resolver.isAlive)
        assertNull(failure.get())
        assertEquals(1, probes.get())
        assertEquals("token-a", result.get()?.single()?.requestedToken)
        assertEquals(listOf("token-a", "token-b"), result.get()?.single()?.requestMappings?.map(CustomAudioToken::token))
    }

    @Test fun firstVerifiedCandidateReturnsWithoutWaitingForASlowToken() {
        val slowStarted = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)
        val fast = OfficialAudio(
            URI("https://audio.example.com/fast.mp3"), AudioQuality.Standard, bitrate = 128_000,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val startedAt = System.nanoTime()
        try {
            val resolved = resolveCustomAudioCandidates(
                platforms = listOf("wy"),
                tokensFor = { listOf("slow", "fast") },
                infoFor = { CustomAudioMatch(JSONObject(), "matched") },
                request = { _, token, _ ->
                    if (token == "slow") {
                        slowStarted.countDown()
                        check(releaseSlow.await(3, TimeUnit.SECONDS))
                        URI("https://audio.example.com/slow.mp3")
                    } else {
                        // Both requests must be in flight when the winner completes. Otherwise
                        // cancellation can legitimately prevent the slower task from starting.
                        check(slowStarted.await(500, TimeUnit.MILLISECONDS))
                        fast.url
                    }
                },
                probe = { fast },
                expectedDurationMs = 180_000,
                stopAfterFirst = true,
                candidateTimeoutMs = 2_500,
                supportsDecoder = { true },
            ).single()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertEquals("fast", resolved.requestedToken)
            assertTrue("The slow request should already be in flight", slowStarted.await(500, TimeUnit.MILLISECONDS))
            assertTrue("A verified candidate should start without waiting for the slow token: ${elapsedMs}ms", elapsedMs < 1_000)
        } finally {
            releaseSlow.countDown()
        }
    }

    @Test fun ordinaryPlaybackRequestsOnlyTheTargetTokenWhenItIsVerified() {
        val target = OfficialAudio(
            URI("https://audio.example.com/target.flac"), AudioQuality.Lossless,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val requested = java.util.concurrent.CopyOnWriteArrayList<String>()
        val startedAt = System.nanoTime()
        val resolved = resolveCustomAudio(
            platforms = listOf("wy"),
            tokensFor = { listOf("flac", "320k", "128k") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched") },
            request = { _, token, _ -> requested += token; target.url },
            probe = { target },
            expectedDurationMs = 180_000,
            allowActualQualityMismatch = true,
            targetQuality = AudioQuality.Lossless,
            candidateTimeoutMs = 2_500,
            supportsDecoder = { true },
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertEquals(AudioQuality.Lossless, resolved?.quality)
        assertEquals("flac", resolved?.requestedToken)
        assertEquals(listOf("flac"), requested.toList())
        assertTrue("Target playback should not wait for the fallback window: ${elapsedMs}ms",
            elapsedMs < CUSTOM_AUDIO_TARGET_WAIT_MS)
    }

    @Test fun ordinaryPlaybackStartsFallbackImmediatelyAfterTargetFailure() {
        val fallback = OfficialAudio(
            URI("https://audio.example.com/fallback.mp3"), AudioQuality.Standard,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val requested = java.util.concurrent.CopyOnWriteArrayList<String>()
        val targetStartedAt = java.util.concurrent.atomic.AtomicReference(0L)
        val fallbackStartedAt = java.util.concurrent.atomic.AtomicReference(0L)
        val resolved = resolveCustomAudio(
            platforms = listOf("wy"),
            tokensFor = { listOf("flac", "320k") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched") },
            request = { _, token, _ ->
                requested += token
                if (token == "flac") {
                    targetStartedAt.set(System.nanoTime())
                    throw LxRequestTimeout("目标音质不可用")
                }
                fallbackStartedAt.set(System.nanoTime())
                fallback.url
            },
            probe = { fallback },
            expectedDurationMs = 180_000,
            allowActualQualityMismatch = true,
            targetQuality = AudioQuality.Lossless,
            candidateTimeoutMs = 2_500,
            supportsDecoder = { true },
        )
        val fallbackDelayMs = TimeUnit.NANOSECONDS.toMillis(fallbackStartedAt.get() - targetStartedAt.get())

        assertEquals(AudioQuality.Standard, resolved?.quality)
        assertEquals(listOf("flac", "320k"), requested.toList())
        assertTrue("A failed target should not wait ${CUSTOM_AUDIO_TARGET_WAIT_MS}ms: ${fallbackDelayMs}ms",
            fallbackDelayMs in 0 until CUSTOM_AUDIO_TARGET_WAIT_MS)
    }

    @Test fun ordinaryPlaybackStartsFallbackAfterTheBoundedTargetWaitWindow() {
        val fallback = OfficialAudio(
            URI("https://audio.example.com/wait-fallback.mp3"), AudioQuality.Standard,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val requested = java.util.concurrent.CopyOnWriteArrayList<String>()
        val targetStarted = CountDownLatch(1)
        val fallbackStarted = CountDownLatch(1)
        val releaseTarget = CountDownLatch(1)
        val targetStartedAt = java.util.concurrent.atomic.AtomicReference(0L)
        val fallbackStartedAt = java.util.concurrent.atomic.AtomicReference(0L)
        val result = AtomicReference<OfficialAudio?>()
        val failure = AtomicReference<Throwable?>()
        val startedAt = System.nanoTime()
        val resolver = Thread {
            try {
                result.set(resolveCustomAudio(
                    platforms = listOf("wy"),
                    tokensFor = { listOf("flac", "320k") },
                    infoFor = { CustomAudioMatch(JSONObject(), "matched") },
                    request = { _, token, _ ->
                        requested += token
                        if (token == "flac") {
                            targetStartedAt.set(System.nanoTime())
                            targetStarted.countDown()
                            check(releaseTarget.await(2, TimeUnit.SECONDS))
                            throw LxRequestTimeout("目标请求长时间无响应")
                        }
                        fallbackStartedAt.set(System.nanoTime())
                        fallbackStarted.countDown()
                        fallback.url
                    },
                    probe = { fallback },
                    expectedDurationMs = 180_000,
                    allowActualQualityMismatch = true,
                    targetQuality = AudioQuality.Lossless,
                    candidateTimeoutMs = 2_800,
                    supportsDecoder = { true },
                ))
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        try {
            resolver.start()
            assertTrue("Target request did not start", targetStarted.await(2, TimeUnit.SECONDS))
            assertTrue("Fallback did not start after the target wait window",
                fallbackStarted.await(2, TimeUnit.SECONDS))
            val fallbackDelayMs = TimeUnit.NANOSECONDS.toMillis(fallbackStartedAt.get() - targetStartedAt.get())
            assertTrue("Fallback started too early: ${fallbackDelayMs}ms",
                fallbackDelayMs >= CUSTOM_AUDIO_TARGET_WAIT_MS - 100)
            assertTrue("Fallback wait was not bounded: ${fallbackDelayMs}ms", fallbackDelayMs < 1_500)
        } finally {
            releaseTarget.countDown()
            resolver.join(3_000)
        }

        val firstPlayableDelayMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue("Resolver should finish promptly after fallback is verified", !resolver.isAlive)
        assertEquals(null, failure.get())
        assertEquals(AudioQuality.Standard, result.get()?.quality)
        assertEquals(listOf("flac", "320k"), requested.toList())
        assertTrue("First playable fallback took ${firstPlayableDelayMs}ms", firstPlayableDelayMs < 1_800)
    }

    @Test fun ordinaryPlaybackRequestsOnlyTargetTokensAcrossPlatformsWithBoundedParallelism() {
        val target = OfficialAudio(
            URI("https://audio.example.com/cross-platform.flac"), AudioQuality.Lossless,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val requested = java.util.concurrent.CopyOnWriteArrayList<String>()
        val active = AtomicInteger()
        val maximumActive = AtomicInteger()
        val targetRequestsStarted = CountDownLatch(2)
        val releaseTargets = CountDownLatch(1)
        val result = AtomicReference<OfficialAudio?>()
        val failure = AtomicReference<Throwable?>()
        val resolver = Thread {
            try {
                result.set(resolveCustomAudio(
                    platforms = listOf("wy", "tx"),
                    tokensFor = { listOf("flac", "320k") },
                    infoFor = { CustomAudioMatch(JSONObject(), "matched-$it") },
                    request = { platform, token, _ ->
                        requested += "$platform:$token"
                        val nowActive = active.incrementAndGet()
                        maximumActive.updateAndGet { previous -> maxOf(previous, nowActive) }
                        try {
                            if (token == "flac") {
                                targetRequestsStarted.countDown()
                                check(releaseTargets.await(2, TimeUnit.SECONDS))
                                target.url
                            } else {
                                URI("https://audio.example.com/unexpected-fallback.mp3")
                            }
                        } finally {
                            active.decrementAndGet()
                        }
                    },
                    probe = { target },
                    expectedDurationMs = 180_000,
                    allowActualQualityMismatch = true,
                    targetQuality = AudioQuality.Lossless,
                    candidateTimeoutMs = 2_500,
                    supportsDecoder = { true },
                ))
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        try {
            resolver.start()
            assertTrue("Expected both platforms to receive target-tier requests",
                targetRequestsStarted.await(2, TimeUnit.SECONDS))
        } finally {
            releaseTargets.countDown()
            resolver.join(3_000)
        }

        assertTrue("Resolver should finish after target validation", !resolver.isAlive)
        assertEquals(null, failure.get())
        assertEquals(AudioQuality.Lossless, result.get()?.quality)
        assertEquals(setOf("wy:flac", "tx:flac"), requested.toSet())
        assertEquals(2, requested.size)
        assertEquals(2, maximumActive.get())
    }

    @Test fun candidateTimeoutLimitUnavailableApprovalAndAddressDenialDoNotDiscardAValidResource() {
        val valid = OfficialAudio(
            URI("https://audio.example.com/valid.mp3"), AudioQuality.Standard, bitrate = 128_000,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        // A 429 prevents *new* dispatch. Make the valid candidate demonstrably
        // in flight before the server refuses more work, regardless of worker order.
        val started = CountDownLatch(1)
        val limited = CountDownLatch(1)
        val candidates = resolveCustomAudioCandidates(
            platforms = listOf("wy"),
            tokensFor = { listOf("valid", "timeout", "limited", "unavailable", "approval", "denied") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched") },
            request = { _, token, _ ->
                when (token) {
                    "timeout" -> throw LxRequestTimeout()
                    "limited" -> {
                        check(started.await(2, TimeUnit.SECONDS))
                        limited.countDown()
                        throw LxServiceLimit("audio.example.com", 429, "rate limited")
                    }
                    "unavailable" -> throw LxServiceUnavailable("audio.example.com", 503, "temporarily unavailable")
                    "approval" -> throw CustomSourceApprovalRequired("https://approval.example.com")
                    "denied" -> throw CustomSourceAccessDenied("https://denied.example.com")
                    else -> valid.url.also { started.countDown() }
                }
            },
            probe = { valid },
            expectedDurationMs = 180_000,
            supportsDecoder = { true },
        )
        assertEquals(0L, limited.count)
        assertTrue(candidates.any { it.url == valid.url && it.verified })
        assertEquals(
            listOf("valid"),
            candidates.single { it.url == valid.url }.requestMappings.map(CustomAudioToken::token),
        )
    }

    @Test fun parentCancellationAbortsTheResolverGlobally() {
        val parentCancellation = LxRequestCancellation()
        val requestStarted = CountDownLatch(1)
        val releaseRequest = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val resolver = Thread {
            try {
                resolveCustomAudioCandidates(
                    platforms = listOf("wy"),
                    tokensFor = { listOf("slow") },
                    infoFor = { CustomAudioMatch(JSONObject(), "matched") },
                    request = { _, _, _ ->
                        requestStarted.countDown()
                        check(releaseRequest.await(2, TimeUnit.SECONDS))
                        URI("https://audio.example.com/slow.mp3")
                    },
                    probe = { null },
                    parentCancellation = parentCancellation,
                    candidateTimeoutMs = 1_500,
                )
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        try {
            resolver.start()
            assertTrue(requestStarted.await(2, TimeUnit.SECONDS))
            parentCancellation.cancel()
            releaseRequest.countDown()
            resolver.join(2_000)
            assertTrue("The resolver should stop after its parent is cancelled", !resolver.isAlive)
            assertTrue("Parent cancellation must remain global", failure.get() is LxQueryCancelled)
        } finally {
            releaseRequest.countDown()
            resolver.join(1_000)
        }
    }

    @Test fun actualQualityMismatchRemainsManuallyPlayableAndFallsBackAfterBoundedComparison() {
        val actual = OfficialAudio(
            URI("https://audio.example.com/actual-standard.mp3"), AudioQuality.Standard, bitrate = 128_000,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val manual = resolveCustomAudioCandidates(
            platforms = listOf("wy"),
            tokensFor = { listOf("flac") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched") },
            request = { _, _, _ -> actual.url },
            probe = { actual },
            expectedDurationMs = 180_000,
            allowActualQualityMismatch = true,
            supportsDecoder = { true },
        ).single()
        assertEquals(AudioQuality.Standard, manual.quality)
        assertEquals(AudioQuality.Lossless, manual.requestedQuality)

        val startedAt = System.nanoTime()
        val automatic = resolveCustomAudio(
            platforms = listOf("wy"),
            tokensFor = { listOf("flac") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched") },
            request = { _, _, _ -> actual.url },
            probe = { actual },
            expectedDurationMs = 180_000,
            allowActualQualityMismatch = true,
            targetQuality = AudioQuality.Lossless,
            candidateTimeoutMs = 150,
            supportsDecoder = { true },
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertEquals(AudioQuality.Standard, automatic?.quality)
        assertEquals("flac", automatic?.requestedToken)
        assertTrue("Fallback should be bounded by the requested comparison window: ${elapsedMs}ms", elapsedMs < 1_000)
    }

    @Test fun resourceDiscoveryRejectsExplicitAndDurationProvenPreviewsButNotLowBitrateFullSongs() {
        val lowBitrateFull = OfficialAudio(
            URI("https://audio.example.com/full.mp3"), AudioQuality.Standard, bitrate = 96_000, verification = AudioVerification.Verified,
            durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val accepted = resolveCustomAudioCandidates(
            listOf("wy"), { listOf("low") }, { CustomAudioMatch(JSONObject(), "matched") },
            { _, _, _ -> lowBitrateFull.url }, { lowBitrateFull }, expectedDurationMs = 180_000,
        )
        assertEquals(1, accepted.size)

        val explicitPreview = lowBitrateFull.copy(preview = true)
        assertThrows(TrackUnavailable::class.java) {
            resolveCustomAudioCandidates(
                listOf("wy"), { listOf("low") }, { CustomAudioMatch(JSONObject(), "matched") },
                { _, _, _ -> explicitPreview.url }, { explicitPreview }, expectedDurationMs = 180_000,
            )
        }
        val shortPreview = lowBitrateFull.copy(durationMs = 30_000)
        assertThrows(TrackUnavailable::class.java) {
            resolveCustomAudioCandidates(
                listOf("wy"), { listOf("low") }, { CustomAudioMatch(JSONObject(), "matched") },
                { _, _, _ -> shortPreview.url }, { shortPreview }, expectedDurationMs = 180_000,
            )
        }
    }

    @Test fun highestChecksAllDeclaredTokensAndRanksByActualQualityWhileNormalPlaybackStopsEarly() {
        val standard = OfficialAudio(
            URI("https://audio.example.com/standard.mp3"), AudioQuality.Standard, bitrate = 128_000,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val hires = OfficialAudio(
            URI("https://audio.example.com/hires.flac"), AudioQuality.HiRes, bitrate = 1_400_000,
            verification = AudioVerification.Verified, specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val tokens = CustomSourceScript.tokens(AudioQuality.Standard, listOf("flac", "master24"), exact = false, highest = true)
        val requested = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun resolve(
            preferHighest: Boolean,
            candidateTokens: List<String> = tokens,
            rejectHiRes: Boolean = false,
        ) = resolveCustomAudio(
            platforms = listOf("wy"),
            tokensFor = { candidateTokens },
            infoFor = { CustomAudioMatch(JSONObject(), "matched-1") },
            request = { _, token, _ ->
                requested += token
                if (token == "flac") standard.url else hires.url
            },
            probe = { uri -> if (uri == standard.url) standard else hires },
            expectedDurationMs = 180_000,
            allowActualQualityMismatch = true,
            supportsDecoder = { true },
            preferHighest = preferHighest,
            rejectAudio = { rejectHiRes && it.quality == AudioQuality.HiRes },
        )

        val ordinary = resolve(preferHighest = false, candidateTokens = listOf("flac"))
        assertEquals(AudioQuality.Standard, ordinary?.quality)
        assertEquals("flac", ordinary?.requestedToken)
        assertEquals(listOf("flac"), requested.toList())

        requested.clear()
        val best = resolve(preferHighest = true)
        assertEquals(AudioQuality.HiRes, best?.quality)
        assertEquals("master24", best?.requestedToken)
        assertEquals(setOf("flac", "master24"), requested.toSet())

        requested.clear()
        val fallback = resolve(preferHighest = true, rejectHiRes = true)
        assertEquals(AudioQuality.Standard, fallback?.quality)
        assertEquals(setOf("flac", "master24"), requested.toSet())

        requested.clear()
        val dynamicTokens = CustomSourceScript.discoveryTokens(listOf("flac", "master24"))
            .take(MAX_CUSTOM_RESOURCE_TOKENS)
        val discovered = resolve(preferHighest = true, candidateTokens = dynamicTokens)
        assertEquals(AudioQuality.HiRes, discovered?.quality)
        assertEquals(setOf("flac", "master24"), requested.toSet())
    }

    @Test fun highestRanksSameTierAndBitrateByMeasuredMediaSpecification() {
        fun audio(name: String, mime: String, sampleRate: Int, bitDepth: Int, channels: Int) = OfficialAudio(
            URI("https://audio.example.com/$name"), AudioQuality.Lossless, bitrate = 1_000_000,
            verification = AudioVerification.Verified, specification = AudioSpecification(mime, sampleRate, bitDepth, channels),
            durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        fun select(first: OfficialAudio, second: OfficialAudio): OfficialAudio? = resolveCustomAudio(
            platforms = listOf("wy"),
            tokensFor = { listOf("first", "second") },
            infoFor = { CustomAudioMatch(JSONObject(), "matched") },
            request = { _, token, _ -> if (token == "first") first.url else second.url },
            probe = { uri -> if (uri == first.url) first else second },
            expectedDurationMs = 180_000,
            allowActualQualityMismatch = true,
            supportsDecoder = { true },
            preferHighest = true,
        )

        val highSampleRate = audio("high-rate", "audio/flac", 96_000, 16, 2)
        val highBitDepth = audio("high-depth", "audio/alac", 44_100, 24, 2)
        assertEquals(highSampleRate.url, select(highBitDepth, highSampleRate)?.url)

        val deeper = audio("deeper", "audio/flac", 96_000, 24, 2)
        val shallower = audio("shallower", "audio/flac", 96_000, 16, 2)
        assertEquals(deeper.url, select(shallower, deeper)?.url)

        val moreChannels = audio("more-channels", "audio/flac", 96_000, 24, 2)
        val fewerChannels = audio("fewer-channels", "audio/flac", 96_000, 24, 1)
        assertEquals(moreChannels.url, select(fewerChannels, moreChannels)?.url)

        val mimeFirst = audio("mime-first", "audio/alac", 96_000, 24, 2)
        val mimeSecond = audio("mime-second", "audio/flac", 96_000, 24, 2)
        assertEquals(mimeFirst.url, select(mimeSecond, mimeFirst)?.url)
    }

    @Test fun identicalMediaAcrossTokensSharesOneProbeButKeepsIndependentTokenMappings() {
        LxPlaybackCache.clear()
        val source = "cross-token-media-${System.nanoTime()}"
        val requestContext = PlaybackRequestContext("resource-cross-token", "slot-cross-token", "request-cross-token")
        val media = OfficialAudio(
            URI("https://audio.example.com/same.mp3"), AudioQuality.Standard, bitrate = 128_000,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val identity = CustomMediaValidationIdentity(
            sourceId = source, sourceRevision = "revision", authorizationFingerprint = "grant",
            requestedTrackId = "track", requestedProvider = MusicProvider.Netease,
            matchedTrackId = "matched", sourcePlatform = "wy", targetDurationMs = 180_000,
            resourceAddress = media.url.toASCIIString(),
            requestContext = requestContext,
        ).cacheKeyMaterial()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val probes = AtomicInteger()
        val firstResult = AtomicReference<List<OfficialAudio>?>()
        val secondResult = AtomicReference<List<OfficialAudio>?>()
        val firstFailure = AtomicReference<Throwable?>()
        val secondFailure = AtomicReference<Throwable?>()
        fun resolve(token: String) = resolveCustomAudioCandidates(
            platforms = listOf("wy"),
            tokensFor = { listOf(token) },
            infoFor = { CustomAudioMatch(JSONObject(), "matched") },
            request = { _, _, _ -> media.url },
            probe = {
                probes.incrementAndGet()
                entered.countDown()
                assertTrue(release.await(3, TimeUnit.SECONDS))
                media
            },
            shareProbe = { _, _, _, _, load ->
                LxPlaybackCache.share(identity, source, LxRequestPriority.Probe, {}) {
                    load() ?: throw IOException("no media")
                }
            },
            expectedDurationMs = 180_000,
            supportsDecoder = { true },
        )
        val first = Thread {
            try { firstResult.set(resolve("128k")) } catch (error: Throwable) { firstFailure.set(error) }
        }
        val second = Thread {
            try { secondResult.set(resolve("320k")) } catch (error: Throwable) { secondFailure.set(error) }
        }
        try {
            first.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            second.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            // A worker can briefly park before it reaches the shared probe. Verify the
            // actual two subscribers while the producer is still gated.
            while (LxPlaybackCache.inFlightSubscriberCount(identity) < 2 && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertEquals(2, LxPlaybackCache.inFlightSubscriberCount(identity))
            release.countDown()
            first.join(3_000)
            second.join(3_000)
            assertEquals(null, firstFailure.get())
            assertEquals(null, secondFailure.get())
            assertEquals(1, probes.get())
            assertEquals(listOf("128k"), firstResult.get()?.single()?.requestMappings?.map(CustomAudioToken::token))
            assertEquals(listOf("320k"), secondResult.get()?.single()?.requestMappings?.map(CustomAudioToken::token))
        } finally {
            release.countDown()
            first.join(1_000)
            second.join(1_000)
            LxPlaybackCache.clear()
        }
    }

    @Test fun backgroundProbeAndPlaybackDoNotShareMediaValidationProducerAcrossContexts() {
        LxPlaybackCache.clear()
        val source = "probe-playback-media-${System.nanoTime()}"
        val media = OfficialAudio(
            URI("https://audio.example.com/same.mp3"), AudioQuality.Standard, bitrate = 128_000,
            verification = AudioVerification.Verified, durationMs = 180_000, durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
        val baseIdentity = CustomMediaValidationIdentity(
            sourceId = source, sourceRevision = "revision", authorizationFingerprint = "grant",
            requestedTrackId = "track", requestedProvider = MusicProvider.Netease,
            matchedTrackId = "matched", sourcePlatform = "wy", targetDurationMs = 180_000,
            resourceAddress = media.url.toASCIIString(),
        )
        val playbackContext = PlaybackRequestContext("resource-playback", "slot-playback", "request-playback")
        val probeKey = baseIdentity.cacheKeyMaterial()
        val playbackKey = baseIdentity.copy(requestContext = playbackContext).cacheKeyMaterial()
        assertTrue(probeKey != playbackKey)

        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val probes = AtomicInteger()
        val probeFailure = AtomicReference<Throwable?>()
        val playbackFailure = AtomicReference<Throwable?>()
        fun verify(key: String, priority: LxRequestPriority) = LxPlaybackCache.share(key, source, priority, {}) {
            probes.incrementAndGet()
            entered.countDown()
            assertTrue(release.await(3, TimeUnit.SECONDS))
            media
        }
        val probe = Thread {
            try { verify(probeKey, LxRequestPriority.Probe) } catch (error: Throwable) { probeFailure.set(error) }
        }
        val playback = Thread {
            try { verify(playbackKey, LxRequestPriority.Playback) } catch (error: Throwable) { playbackFailure.set(error) }
        }
        try {
            probe.start()
            playback.start()
            assertTrue("Probe and Playback should own distinct validation producers", entered.await(2, TimeUnit.SECONDS))
            release.countDown()
            probe.join(3_000)
            playback.join(3_000)
            assertEquals(null, probeFailure.get())
            assertEquals(null, playbackFailure.get())
            assertEquals(2, probes.get())
        } finally {
            release.countDown()
            probe.join(1_000)
            playback.join(1_000)
            LxPlaybackCache.clear()
        }
    }

    @Test fun decodesUtf16AndGb18030WithoutATextMarker() {
        val text = "/** @name 音源 */\nconst value = 1\n"
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        assertEquals(text, CustomSourceScript.decode(utf16))
        val gb = text.toByteArray(Charset.forName("GB18030"))
        assertEquals(text, CustomSourceScript.decode(gb))
        assertThrows(NotAnLxScript::class.java) { CustomSourceScript.decode(byteArrayOf(0xFF.toByte())) }
    }

    @Test fun percentEncodesScriptAddressesWithoutTouchingExistingEscapes() {
        val uri = lxHttpsUrl("https://a.example/周杰伦 晴天.mp3?k=%E6%99%B4")
        assertEquals("/" + "%E5%91%A8%E6%9D%B0%E4%BC%A6" + "%20" + "%E6%99%B4%E5%A4%A9.mp3", uri.rawPath)
        assertEquals("k=%E6%99%B4", uri.rawQuery)
    }

    @Test fun identifiesAnObfuscatedScriptByRunningIt() {
        val unicodeName = "\\u006c" + "x"
        val obfuscated = """
            const api = globalThis['$unicodeName']
            api['on'](api['EVENT_NAMES']['request'], function (command) {
              return 'https://audio.example.com/' + command.info.type
            })
            api['send'](api['EVENT_NAMES']['inited'], { sources: { wy: {
              type: 'music', actions: ['musicUrl'], qualitys: ['128k']
            } } })
        """.trimIndent()
        assertTrue(!obfuscated.contains("lx."))
        assertTrue(obfuscated.contains(unicodeName))
        LxScriptHost(prelude).use { host ->
            val loaded = host.load(obfuscated, JSONObject())
            assertEquals(listOf("128k"), loaded.capabilities["wy"])
            assertEquals("https://audio.example.com/128k", host.musicUrl("wy", "128k", JSONObject().put("songmid", "1")))
        }
    }

    @Test fun keepsInitializationTimersUntilTheAudioRequest() {
        val script = """
            let resolvePending
            const pending = new Promise(resolve => { resolvePending = resolve })
            lx.on(lx.EVENT_NAMES.request, () => pending.then(() => 'https://audio.example.com/ready.mp3'))
            setTimeout(() => resolvePending(), 40)
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: {
              type: 'music', actions: ['musicUrl'], qualitys: ['128k']
            } } })
        """.trimIndent()
        LxScriptHost(prelude).use { host ->
            host.load(script, JSONObject())
            assertEquals("https://audio.example.com/ready.mp3", host.musicUrl("wy", "128k", JSONObject()))
        }
    }

    @Test fun rejectsAFileThatNeverTouchesTheHost() {
        LxScriptHost(prelude).use { host ->
            assertThrows(NotAnLxScript::class.java) { host.load("const value = 'hello'", JSONObject()) }
        }
    }

    @Test fun keepsAScriptThatCrashesAfterTouchingTheHost() {
        val broken = """
            const api = globalThis['\u006cx']
            api['on'](api['EVENT_NAMES']['request'], function () { throw new Error('卡密已过期') })
            throw new Error('卡密已过期')
        """.trimIndent()
        LxScriptHost(prelude).use { host ->
            val loaded = host.load(broken, JSONObject())
            assertTrue(loaded.failure?.contains("卡密已过期") == true)
            assertTrue(loaded.capabilities.isEmpty())
        }
    }

    @Test fun reusesOneRuntimeAndIsolatesAnother() {
        val first = answering("https://audio.example.com/a")
        val second = answering("https://audio.example.com/b")
        LxScriptHost(prelude).use { left ->
            LxScriptHost(prelude).use { right ->
                left.load(first, JSONObject())
                right.load(second, JSONObject())
                val pool = Executors.newFixedThreadPool(4)
                val answers = (1..4).map {
                    pool.submit<String> { left.musicUrl("wy", "128k", JSONObject()) }
                }.map { it.get(5, TimeUnit.SECONDS) }
                assertTrue(answers.all { it == "https://audio.example.com/a" })
                assertEquals("https://audio.example.com/b", right.musicUrl("wy", "128k", JSONObject()))
                pool.shutdownNow()
            }
        }
    }

    @Test fun aes128EcbUsesNoPadding() {
        val key = ByteArray(16)
        val data = ByteArray(16)
        val expected = Cipher.getInstance("AES/ECB/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"))
            Base64.getEncoder().encodeToString(doFinal(data))
        }
        assertEquals("66e94bd4ef8a2c3b884cfa59ca342b2e", expected.let {
            Base64.getDecoder().decode(it).joinToString("") { byte -> "%02x".format(byte) }
        })
        val script = """
            const { EVENT_NAMES, on, send, utils } = globalThis.lx
            on(EVENT_NAMES.request, () => {
              const encrypted = utils.crypto.aesEncrypt(new Uint8Array(16), 'aes-128-ecb', new Uint8Array(16))
              return 'https://audio.example.com/a?e=' + encodeURIComponent(utils.buffer.bufToString(encrypted, 'base64'))
            })
            send(EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        LxScriptHost(prelude).use { host ->
            host.load(script, JSONObject())
            val address = host.musicUrl("wy", "128k", JSONObject())
            assertEquals(expected, URI(address).rawQuery.substringAfter("e=").let(java.net.URLDecoder::decode))
        }
    }

    @Test fun rsaUsesRawPadding() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.public.encoded) + "\n-----END PUBLIC KEY-----"
        val script = """
            const { EVENT_NAMES, on, send, utils } = globalThis.lx
            const pem = ${JSONObject.quote(pem)}
            on(EVENT_NAMES.request, () => {
              const encrypted = utils.crypto.rsaEncrypt(utils.buffer.from('hi', 'utf8'), pem)
              return 'https://audio.example.com/a?e=' + encodeURIComponent(utils.buffer.bufToString(encrypted, 'base64'))
            })
            send(EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val encoded = LxScriptHost(prelude).use { host ->
            host.load(script, JSONObject())
            URI(host.musicUrl("wy", "128k", JSONObject())).rawQuery.substringAfter("e=").let(java.net.URLDecoder::decode)
        }
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, keys.private) }
        val plain = cipher.doFinal(Base64.getDecoder().decode(encoded))
        assertEquals("hi", String(plain.copyOfRange(plain.size - 2, plain.size)))
    }

    @Test fun rsaAcceptsPkcs1PublicKeys() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val public = keys.public as java.security.interfaces.RSAPublicKey
        fun der(tag: Int, content: ByteArray): ByteArray {
            val length = when {
                content.size < 128 -> byteArrayOf(content.size.toByte())
                else -> byteArrayOf(0x81.toByte(), content.size.toByte())
            }
            return byteArrayOf(tag.toByte()) + length + content
        }
        fun integer(value: java.math.BigInteger) = der(0x02, value.toByteArray())
        val pkcs1 = der(0x30, integer(public.modulus) + integer(public.publicExponent))
        val pem = "-----BEGIN RSA PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pkcs1) + "\n-----END RSA PUBLIC KEY-----"
        val script = """
            const { EVENT_NAMES, on, send, utils } = globalThis.lx
            const pem = ${JSONObject.quote(pem)}
            on(EVENT_NAMES.request, () => {
              const encrypted = utils.crypto.rsaEncrypt(utils.buffer.from('hi', 'utf8'), pem)
              return 'https://audio.example.com/a?e=' + encodeURIComponent(utils.buffer.bufToString(encrypted, 'base64'))
            })
            send(EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val encoded = LxScriptHost(prelude).use { host ->
            host.load(script, JSONObject())
            URI(host.musicUrl("wy", "128k", JSONObject())).rawQuery.substringAfter("e=").let(java.net.URLDecoder::decode)
        }
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, keys.private) }
        val plain = cipher.doFinal(Base64.getDecoder().decode(encoded))
        assertEquals("hi", String(plain.copyOfRange(plain.size - 2, plain.size)))
    }

    @Test fun aSilentAudioServerKeepsTheFailure() {
        val error = assertThrows(java.io.IOException::class.java) {
            resolveCustomAudio(
                listOf("wy"),
                tokensFor = { listOf("128k") },
                infoFor = { platform -> CustomAudioMatch(JSONObject(), "matched-$platform") },
                request = { _, _, _ -> URI("https://audio.example.com/missing.mp3") },
                probe = { null },
            )
        }
        assertEquals("音频服务器没有返回数据", error.message)
    }

    @Test fun flacRequestCanResolveToVerifiedHiResWithoutLosingTheActualTier() {
        val actual = OfficialAudio(
            URI("https://audio.example.com/actual.flac"), AudioQuality.HiRes,
            bitrate = 1_110_000, estimatedBitrate = true,
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = 172_983, bitrateSource = AudioBitrateSource.FileEstimate, verification = AudioVerification.Verified
        )
        val resolved = resolveCustomAudio(
            listOf("wy"),
            tokensFor = { listOf("flac") },
            infoFor = { platform -> CustomAudioMatch(JSONObject(), "matched-$platform") },
            request = { _, token, _ ->
                assertEquals("flac", token)
                actual.url
            },
            probe = { actual },
            supportsDecoder = { true },
        )
        assertEquals(actual.copy(sourcePlatform = "wy", matchedTrackId = "matched-wy", requestedToken = "flac",
            requestedQuality = AudioQuality.Lossless,
            requestMappings = listOf(CustomAudioToken("wy", "flac", "matched-wy"))), resolved)
        assertEquals(AudioQuality.HiRes, resolved?.quality)
    }

    @Test fun aFailedPlatformAndRequestTimeoutDoNotDiscardAnotherVerifiedResource() {
        val audio = OfficialAudio(URI("https://audio.example.com/b.mp3"), AudioQuality.Standard, bitrate = 128_000, durationMs = 1_000, verification = AudioVerification.Verified)
        val found = resolveCustomAudio(
            listOf("wy", "tx"),
            tokensFor = { listOf("128k") },
            infoFor = { platform -> CustomAudioMatch(JSONObject(), "matched-$platform") },
            request = { platform, _, _ ->
                if (platform == "wy") throw LxScriptException("没有这首歌")
                URI("https://audio.example.com/b.mp3")
            },
            probe = { audio },
        )
        assertEquals(audio.copy(sourcePlatform = "tx", matchedTrackId = "matched-tx", requestedToken = "128k",
            requestedQuality = AudioQuality.Standard,
            requestMappings = listOf(CustomAudioToken("tx", "128k", "matched-tx"))), found)
        val fallback = resolveCustomAudio(
            listOf("wy", "tx"),
            tokensFor = { listOf("128k", "320k") },
            infoFor = { platform -> CustomAudioMatch(JSONObject(), "matched-$platform") },
            request = { _, token, _ ->
                if (token == "128k") throw LxRequestTimeout()
                URI("https://audio.example.com/later.mp3")
            },
            probe = { audio },
            allowActualQualityMismatch = true,
        )
        assertEquals(AudioQuality.Standard, fallback?.quality)
        assertEquals("320k", fallback?.requestedToken)
    }

    @Test fun scriptFailureKeepsItsOwnWords() {
        val error = assertThrows(LxScriptException::class.java) {
            LxScriptHost(prelude).use { host ->
                host.load("""
                    const { EVENT_NAMES, on, send } = globalThis.lx
                    on(EVENT_NAMES.request, () => Promise.reject(new Error('卡密已过期')))
                    send(EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
                """.trimIndent(), JSONObject())
                host.musicUrl("wy", "128k", JSONObject())
            }
        }
        assertTrue(error.message?.contains("卡密已过期") == true)
        assertEquals("「甲」没有这首歌；「乙」音源请求超时", CustomSourceScript.failure(listOf("甲" to "没有这首歌", "乙" to "音源请求超时")))
    }

    @Test fun vmObfuscatedScriptInitializesThroughPromisesTimersAndNetworkApproval() {
        val script = vmScript()
        assertTrue(!script.contains("lx"))
        val seen = mutableListOf<String>()
        val info = JSONObject().put("name", "vm").put("description", "obfuscated").put("version", "8")
            .put("author", "coda").put("homepage", "").put("rawScript", script)
        LxScriptHost(prelude, authorize = { uri ->
            seen += uri.toASCIIString()
            throw CustomSourceApprovalRequired(uri.toASCIIString())
        }).use { host ->
            val loaded = host.load(script, info)
            assertEquals(null, loaded.failure)
            assertTrue(loaded.touchedHost)
            assertEquals(listOf("128k"), loaded.capabilities["wy"])
            assertTrue(seen.any { it.startsWith("https://config.example.com/boot") })
            assertEquals("https://audio.example.com/128k", host.musicUrl("wy", "128k", JSONObject().put("songmid", "1")))
        }
    }

    @Test fun asyncAwaitScriptReturnsTheResolvedAddress() {
        val script = """
            lx.on(lx.EVENT_NAMES.request, async (command) => {
              const quality = command?.info?.type ?? '128k'
              try { JSON.parse('{') } catch {}
              const bytes = new Uint8Array([1, 2])
              return 'https://audio.example.com/' + quality + '?n=' + bytes.length
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        LxScriptHost(prelude).use { host ->
            val loaded = host.load(script, JSONObject())
            assertNull(loaded.failure)
            assertEquals("https://audio.example.com/128k?n=2", host.musicUrl("wy", "128k", JSONObject()))
        }
    }

    @Test fun timerFailureIsReportedInsteadOfBeingSwallowed() {
        val script = """
            lx.on(lx.EVENT_NAMES.request, function () {
              return new Promise(function () {
                setTimeout(function () { throw new Error('timer-boom') }, 0)
              })
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val error = assertThrows(LxScriptException::class.java) {
            LxScriptHost(prelude).use { host ->
                host.load(script, JSONObject())
                host.musicUrl("wy", "128k", JSONObject())
            }
        }
        assertTrue(error.message.orEmpty().contains("timer-boom"))
    }

    @Test fun httpDenialSurvivesQuickJsCallbackAndNeverOpensTheNetwork() {
        val code = """
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
                lx.request('http://api.example/song', () => reject(new Error('generic failure')))
            }))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        LxScriptHost(prelude, authorize = { throw SourceHttpBlocked(lxOrigin(it)) },
            beginCall = { _, _ -> error("unexpected network request") }).use { host ->
            assertNull(host.load(code, JSONObject()).failure)
            val error = assertThrows(SourceHttpBlocked::class.java) { host.musicUrl("wy", "128k", JSONObject()) }
            assertEquals(PlaybackFailureKind.Authorization, classifyPlaybackFailure(error))
        }
    }

    @Test fun consoleAndHttpResolveAPlaybackAddress() {
        val client = lxScriptClient.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val body = if (request.url.encodedPath.endsWith("/missing")) {
                """{"error":"missing"}"""
            } else {
                """{"url":"https://cdn.example.com/full.mp3"}"""
            }
            val code = if (request.url.encodedPath.endsWith("/missing")) 404 else 200
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(code).message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val script = """
            console.log('booting')
            console.debug('d'); console.info('i'); console.warn('w'); console.error('e')
            lx.on(lx.EVENT_NAMES.request, async () => {
              console.log('https://secret.example/play?token=abcdefghijklmnop')
              return await new Promise((resolve, reject) => {
                lx.request('https://audio.example.com/meta', (err, res, body) => {
                  if (err || !res || res.statusCode !== 200) reject(new Error('http ' + ((res && res.statusCode) || err)))
                  else resolve(body.url)
                })
              })
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        LxScriptHost(prelude, httpClient = client).use { host ->
            val loaded = host.load(script, JSONObject())
            assertNull(loaded.failure)
            assertEquals("https://cdn.example.com/full.mp3", host.musicUrl("wy", "128k", JSONObject().put("songmid", "1")))
        }
        val failing = script.replace("https://audio.example.com/meta", "https://audio.example.com/missing")
        val error = assertThrows(LxScriptException::class.java) {
            LxScriptHost(prelude, httpClient = client).use { host ->
                host.load(failing, JSONObject())
                host.musicUrl("wy", "128k", JSONObject())
            }
        }
        assertTrue(error.message.orEmpty().contains("http 404"))
        val callback = """
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve) => {
              lx.request('https://audio.example.com/meta', () => { throw new Error('callback-boom') })
            }))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val callbackError = assertThrows(Exception::class.java) {
            LxScriptHost(prelude, httpClient = client).use { host ->
                host.load(callback, JSONObject())
                host.musicUrl("wy", "128k", JSONObject())
            }
        }
        assertTrue(callbackError.message.orEmpty().contains("callback-boom"))
        val rejected = """
            lx.on(lx.EVENT_NAMES.request, () => Promise.reject(new Error('rejected-boom')))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val rejectedError = assertThrows(LxScriptException::class.java) {
            LxScriptHost(prelude).use { host ->
                host.load(rejected, JSONObject())
                host.musicUrl("wy", "128k", JSONObject())
            }
        }
        assertTrue(rejectedError.message.orEmpty().contains("rejected-boom"))
    }

    @Test fun slowHttpRunsOffQuickJsThreadWhileTimersContinuePumping() {
        val httpThread = java.util.concurrent.atomic.AtomicReference<String>()
        val client = lxScriptClient.newBuilder().addInterceptor { chain ->
            httpThread.set(Thread.currentThread().name)
            Thread.sleep(120)
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("test")
                .body("{\"url\":\"https://cdn.example.com/full.mp3\"}".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val script = """
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              let timerFired = false
              setTimeout(() => { timerFired = true }, 10)
              lx.request('https://audio.example.com/meta', (err, res, body) => {
                if (err || !res || res.statusCode !== 200) reject(new Error('http failure'))
                else resolve(body.url + '?timer=' + timerFired)
              })
            }))
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        LxScriptHost(prelude, httpClient = client).use { host ->
            host.load(script, JSONObject())
            assertEquals("https://cdn.example.com/full.mp3?timer=true",
                host.musicUrl("wy", "128k", JSONObject()))
        }
        assertTrue(httpThread.get().startsWith("coda-lx-request-"))
    }

    @Test fun unhandledMicrotaskRejectionEndsTheRequest() {
        val script = """
            lx.on(lx.EVENT_NAMES.request, function () {
              Promise.resolve().then(function () { throw new Error('micro-boom') })
              return new Promise(function () {})
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val error = assertThrows(LxScriptException::class.java) {
            LxScriptHost(prelude).use { host ->
                host.load(script, JSONObject())
                host.musicUrl("wy", "128k", JSONObject())
            }
        }
        assertTrue(error.message.orEmpty().contains("micro-boom"))
    }

    @Test fun interpreterRecursionIsAScriptError() {
        val error = assertThrows(LxScriptException::class.java) {
            LxScriptHost(prelude).use { host ->
                host.load("""
                    function dive(n) { return dive(n + 1) }
                    lx.on(lx.EVENT_NAMES.request, function () { return 'https://audio.example.com/' + dive(0) })
                    lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
                """.trimIndent(), JSONObject())
                host.musicUrl("wy", "128k", JSONObject())
            }
        }
        assertTrue(error.message.orEmpty().contains("stack"))
    }

    @Test fun injectedEngineFaultDoesNotEscapeOrPoisonTheRuntime() {
        val host = LxScriptHost(prelude, authorize = { throw StackOverflowError("bridge") })
        try {
            val error = assertThrows(LxEngineFault::class.java) {
                host.load("""
                    lx.request('https://config.example.com/boom', {}, function () {})
                """.trimIndent(), JSONObject())
            }
            assertTrue(error.cause is StackOverflowError)
            assertTrue(error.message.orEmpty().contains("StackOverflowError"))
            assertTrue(host.broken)
        } finally {
            host.close()
        }
        LxScriptHost(prelude).use { next ->
            next.load(answering("https://audio.example.com/again.mp3"), JSONObject())
            assertEquals("https://audio.example.com/again.mp3", next.musicUrl("wy", "128k", JSONObject()))
        }
    }

    @Test fun minimalSynchronousInitDeclaresAPlatform() {
        val script = """
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        LxScriptHost(prelude).use { host ->
            val loaded = host.load(script, JSONObject())
            assertNull(loaded.failure)
            assertEquals(listOf("128k"), loaded.capabilities["wy"])
            assertTrue(loaded.touchedHost)
        }
    }

    @Test fun oneBootstrapServesConcurrentCallers() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val versions = (1..4).map {
                pool.submit<String> {
                    LxEngine.ensure()
                    LxEngine.version
                }
            }.map { it.get(15, TimeUnit.SECONDS) }
            assertTrue(versions.all { it.contains("QuickJS") && it == versions.first() })
            assertTrue(LxEngine.isReady)
            assertFalse(LxEngine.isRunning)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun httpRedirectKeepsTheMethodExceptFor302PostAnd303() {
        val current = URI("https://audio.example.com/start")
        val seen = mutableListOf<String>()
        val authorize = { uri: URI -> seen += uri.toASCIIString() }
        assertNull(lxRedirect(200, "GET", null, current, authorize))
        val kept = lxRedirect(301, "POST", "/next", current, authorize)
        assertEquals("https://audio.example.com/next", kept?.uri?.toASCIIString())
        assertEquals(false, kept?.switchToGet)
        val post = lxRedirect(302, "POST", "https://cdn.example.com/file", current, authorize)
        assertEquals(true, post?.switchToGet)
        val get = lxRedirect(302, "GET", "https://cdn.example.com/file", current, authorize)
        assertEquals(false, get?.switchToGet)
        val seeOther = lxRedirect(303, "POST", "https://cdn.example.com/other", current, authorize)
        assertEquals(true, seeOther?.switchToGet)
        assertThrows(IOException::class.java) { lxRedirect(302, "GET", null, current, authorize) }
        assertEquals(4, seen.size)
    }

    @Test fun httpRejectsPlaintextAndReportsApprovalWithoutCallingTheNetwork() {
        val plaintext = LxScriptHttp.exchange(
            JSONObject().put("url", "http://example.com/a"),
            "1",
            authorize = { error("authorize") },
            beginCall = { _, _ -> error("begin") },
            endCall = { error("end") },
            track = { _, _ -> error("track") },
            deadlineNs = { System.nanoTime() + TimeUnit.SECONDS.toNanos(5) },
            label = "plain",
            onApproval = { error("approval") },
        )
        assertEquals("音源网络请求失败", plaintext.optString("error"))
        var approved = false
        val response = LxScriptHttp.exchange(
            JSONObject().put("url", "https://example.com/probe").put("headers", JSONObject().put("Cookie", "secret").put("X-Test", "1")),
            "2",
            authorize = { throw CustomSourceApprovalRequired("https://example.com") },
            beginCall = { _, _ -> error("begin") },
            endCall = {},
            track = { _, _ -> },
            deadlineNs = { System.nanoTime() + TimeUnit.SECONDS.toNanos(5) },
            label = "approval",
            onApproval = { approved = true },
        )
        assertTrue(approved)
        assertTrue(response.optString("error").contains("https://example.com"))
        val fault = LxEngineFault(VerifyError("Verifier rejected class org.feoearth.coda.LxScriptHost: http failed to verify: register v0 has type Conflict"))
        assertTrue(fault.message.orEmpty().contains("register v0 has type Conflict"))
        val nested = VerifyError("rejected")
        nested.initCause(IllegalStateException("cause-detail"))
        nested.addSuppressed(IllegalStateException("suppressed-detail"))
        val described = LxRuntimeProbe.describe(nested)
        assertTrue(described.contains("java.lang.VerifyError"))
        assertTrue(described.contains("causedBy=java.lang.IllegalStateException"))
        assertTrue(described.contains("suppressed=java.lang.IllegalStateException"))
        assertFalse(described.contains("cause-detail"))
        assertFalse(described.contains("suppressed-detail"))
        assertTrue(described.contains("at "))
    }

    @Test fun approvalFailureIsNotQuarantined() {
        assertFalse(isolateLoadFailure(CustomSourceApprovalRequired("https://audio.example"), awaitingApproval = false))
        assertFalse(isolateLoadFailure(LxRequestTimeout("脚本加载超时"), awaitingApproval = true))
        assertTrue(isolateLoadFailure(LxRequestTimeout("脚本加载超时"), awaitingApproval = false))
        assertTrue(isolateLoadFailure(LxEngineFault(IllegalStateException("boot")), awaitingApproval = false))
    }

    @Test fun runtimeProbeRecordsExceptionsButPropagatesAssertionErrors() {
        var recorded: Exception? = null
        val failure = captureProbeException({ throw IOException("recoverable probe failure") }) { recorded = it }
        assertTrue(failure is IOException)
        assertEquals(failure, recorded)

        val fatal = assertThrows(AssertionError::class.java) {
            captureProbeException({ throw AssertionError("fatal probe failure") }) { recorded = it }
        }
        assertEquals("fatal probe failure", fatal.message)
        assertEquals(failure, recorded)
    }

    @Test fun runtimeProbeRunsTheMinimalScriptAwayFromAnySource() {
        CodaLogger.setMode(LogMode.STANDARD)
        val report = LxRuntimeProbe.report(testLxPool(prelude))
        assertTrue(report, report.contains("phase=engine-init") && report.contains("result=ok"))
        assertTrue(report, report.contains("phase=minimal-script") && report.contains("capabilities=128k"))
        assertTrue(report, report.contains("phase=promise-timer-network") && report.contains("url-verified") && !report.contains("https://"))
        assertTrue(report.contains("elapsedMs="))
        assertTrue(report.contains("startMs="))
        assertTrue(report.contains("endMs="))
        assertTrue(report.contains("thread="))
        assertTrue(report.contains("QuickJS wrapper $QUICKJS_WRAPPER_VERSION"))
        assertTrue(report.contains(QUICKJS_VERSION))
        assertTrue(report.contains("phase=interrupt") && report.contains("interrupted"))
        assertTrue(report.contains("phase=microtasks"))
        assertTrue(report.contains("phase=memory-limit"))
        assertTrue(report.contains("phase=language"))
        assertTrue(report.contains("phase=host-class") && report.contains("org.feoearth.coda.LxScriptHost"))
        assertTrue(report.contains("phase=host-instance"))
        assertTrue(report.contains("实际音源"))
        assertTrue(report.contains("phase=http-class"))
        assertTrue(report.contains("phase=http-call") && report.contains("请先授权"))
        val dump = LxStacks.capture("probe-check")
        assertTrue(dump.contains("state="))
        assertTrue(dump.contains("thread="))
    }

    @Test fun playbackFailureKeepsScriptDetailsOutOfTheDiagnosticRecord() {
        CodaLogger.setMode(LogMode.STANDARD)
        val script = """
            lx.on(lx.EVENT_NAMES.request, function () {
              throw new Error('unknown error')
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
        """.trimIndent()
        val error = assertThrows(LxScriptException::class.java) {
            LxScriptHost(prelude, label = "trace-source").use { host ->
                host.load(script, JSONObject())
                host.musicUrl("wy", "128k", JSONObject())
            }
        }
        val message = error.message.orEmpty()
        assertTrue(message, message.contains("unknown error") && !message.contains("lx-source.js"))
        val record = LxTrace.section()
        assertTrue(record, record.contains("phase=music-url") && record.contains("outcome=fail"))
        assertFalse(record.contains("unknown error"))
        assertFalse(record.contains("lx-source.js"))
        assertTrue(record.contains("type=org.feoearth.coda.LxScriptException"))
        assertTrue(record.contains("thread="))
        val sourceLabel = anonymousSourceLabel("trace-source")
        assertEquals(sourceLabel, anonymousSourceLabel("trace-source"))
        assertTrue(record.contains("source=$sourceLabel"))
        assertFalse(record.contains("source=trace-source"))
        val secret = "Authorization: Bearer abcdefghijklmnopqrstuvwxyz012345 https://cdn.example/a?token=supersecretvalue1"
        LxTrace.record("trace-source", "callback", "fail", "Error", secret)
        val redacted = LxTrace.section()
        assertFalse(redacted.contains("supersecretvalue1"))
        assertFalse(redacted.contains("abcdefghijklmnopqrstuvwxyz012345"))
        assertFalse(redacted.contains("cdn.example"))
        val versionFingerprint = "0123456789abcdef0123456789abcdef01234567"
        val safeDiagnostic = redactSecrets("commit=$versionFingerprint sha256=$versionFingerprint token=credential-secret-value")
        assertTrue(safeDiagnostic.contains("commit=$versionFingerprint"))
        assertTrue(safeDiagnostic.contains("sha256=$versionFingerprint"))
        assertFalse(safeDiagnostic.contains("credential-secret-value"))
        repeat(LxTrace.EVENT_LIMIT + 5) { index -> LxTrace.record("trace-capacity", "marker", "ok", "", "capacity-line-$index") }
        val bounded = LxTrace.section()
        assertFalse(bounded.contains("capacity-line-0"))
        assertFalse(bounded.contains("capacity-line-"))
        assertTrue(bounded.contains(anonymousSourceLabel("trace-capacity")))
        val kept = bounded.lineSequence().count { it.startsWith("#") }
        assertTrue(kept <= LxTrace.EVENT_LIMIT)
    }

    @Test fun quickJsKeepsErrorNameStackAndPlainRejectionReasons() {
        val context = QuickJSContext.create()
        try {
            val typed = assertThrows(QuickJSException::class.java) {
                context.evaluate("throw new TypeError('typed-boom')", "err.js")
            }
            val typedText = typed.message.orEmpty()
            assertTrue(typedText, typedText.contains("TypeError") && typedText.contains("typed-boom") && typedText.contains("err.js"))
            val rejected = assertThrows(QuickJSException::class.java) {
                context.evaluate("Promise.reject({ code: 7, reason: 'plain-boom' })", "reject.js")
            }
            val rejectedText = rejected.message.orEmpty()
            assertTrue(rejectedText, rejectedText.contains("plain-boom") && rejectedText.contains("7"))
            assertFalse(rejectedText.contains("[object Object]"))
            val textual = assertThrows(QuickJSException::class.java) {
                context.evaluate("Promise.reject('string-boom')", "string.js")
            }
            assertTrue(textual.message.orEmpty().contains("string-boom"))
        } finally {
            context.destroy()
        }
    }

    @Test fun engineStaysInterpretedAndATimedOutScriptCannotPoisonTheNextHost() {
        LxEngine.ensure()
        assertTrue(LxEngine.version.contains("QuickJS"))
        assertThrows(LxRequestTimeout::class.java) {
            LxScriptHost(prelude, initBudgetMs = 3_000).use { host ->
                host.load("while (true) {}", JSONObject())
            }
        }
        LxScriptHost(prelude).use { host ->
            host.load(answering("https://audio.example.com/after-timeout.mp3"), JSONObject())
            assertEquals("https://audio.example.com/after-timeout.mp3", host.musicUrl("wy", "128k", JSONObject()))
        }
    }

    @Test fun interpreterRecursionLimitStaysInsideTheHost() {
        val error = assertThrows(Exception::class.java) {
            LxScriptHost(prelude).use { host ->
                host.load("function dive(n){return dive(n+1)} dive(0)", JSONObject())
            }
        }
        assertTrue(error.message.orEmpty().isNotEmpty())
        LxScriptHost(prelude).use { host ->
            host.load(answering("https://audio.example.com/after-recursion.mp3"), JSONObject())
            assertEquals("https://audio.example.com/after-recursion.mp3", host.musicUrl("wy", "128k", JSONObject()))
        }
    }

    private fun vmScript(): String {
        val strings = listOf(
            "lx", "EVENT_NAMES", "on", "request", "send", "inited",
            "https://config.example.com/boot", "https://audio.example.com/",
            "sources", "wy", "type", "music", "actions", "musicUrl", "qualitys", "128k", "setTimeout",
        )
        val table = strings.joinToString(",") { word -> "[" + word.map { it.code }.joinToString(",") + "]" }
        val code = listOf(
            2, 0,
            3, 1, 0, 0,
            3, 2, 1, 1,
            3, 3, 1, 2,
            3, 4, 2, 3,
            5, 5, 0,
            4, 3, 1, 2, 4, 5,
            7, 9,
            7, 10,
            7, 11,
            8, 11, 10, 11,
            10, 12,
            11, 12, 13,
            9, 11, 12, 12,
            10, 13,
            11, 13, 15,
            9, 11, 14, 13,
            9, 10, 9, 11,
            9, 9, 8, 10,
            3, 6, 0, 16,
            5, 7, 1,
            13, 8, 0,
            4, 6, 0, 2, 7, 8,
        ).joinToString(",")
        return """
            (function () {
              var table = [$table];
              var strings = [];
              for (var s = 0; s < table.length; s++) {
                var word = '';
                for (var c = 0; c < table[s].length; c++) word += String.fromCharCode(table[s][c]);
                strings.push(word);
              }
              var R = [];
              var ip = 0;
              var code = [$code];
              function take() { return ip < code.length ? code[ip++] : 0; }
              var functions = [
                function (command) { return strings[7] + command.info.type; },
                function () {
                  Promise.resolve().then(function () {
                    R[1][strings[3]](strings[6], {}, function () {
                      R[1][strings[4]](R[2][strings[5]], R[9]);
                    });
                  });
                }
              ];
              while (ip < code.length) {
                var op = take();
                if (op === 2) R[take()] = globalThis;
                else if (op === 3) { var dst = take(), obj = take(), name = take(); R[dst] = R[obj][strings[name]]; }
                else if (op === 4) {
                  var fn = take(), recv = take(), argc = take(), args = [];
                  for (var i = 0; i < argc; i++) args.push(R[take()]);
                  R[fn].apply(R[recv], args);
                } else if (op === 5) R[take()] = functions[take()];
                else if (op === 7) R[take()] = {};
                else if (op === 8) { var target = take(), key = take(), value = take(); R[target][strings[key]] = strings[value]; }
                else if (op === 9) { var target2 = take(), key2 = take(), value2 = take(); R[target2][strings[key2]] = R[value2]; }
                else if (op === 10) R[take()] = [];
                else if (op === 11) { var arr = take(); R[arr].push(strings[take()]); }
                else if (op === 13) { var slot = take(); R[slot] = take(); }
                else break;
              }
            })();
        """.trimIndent()
    }

    private fun answering(address: String) = """
        const { EVENT_NAMES, on, send } = globalThis.lx
        on(EVENT_NAMES.request, () => '$address')
        send(EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
    """.trimIndent()

    private val script = """
        /**
         * @name Fixture Source
         * @description For tests
         * @version 1.2.0
         * @author Coda
         */
        const value = 1
    """.trimIndent()
}
