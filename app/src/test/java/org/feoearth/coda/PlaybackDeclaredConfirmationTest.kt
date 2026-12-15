// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Playback-time confirmation across the resolver, the short-term lookup cache and the byte cache:
 * a declared resource must be servable, confirmed only by real media evidence, never confirmed for
 * a newer resource or request, and never handed to a strict caller.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class PlaybackDeclaredConfirmationTest {
    private lateinit var context: Context
    private lateinit var cache: StreamingAudioCache
    private val suffix = UUID.randomUUID().toString()
    private val track = Track(
        id = (1_000_000_000L + Math.abs(suffix.hashCode().toLong())).toString(),
        title = "Declared confirmation",
        artist = "Fixture artist",
        duration = 2_000L,
    )
    private val declaredUrl = URI("https://declared.invalid/$suffix.flac")
    private val lookups = AtomicInteger()
    private val ordinary = PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.Official)

    @Before fun setUp() {
        AudioClaimTrust.reset()
        // A source only reaches the fast path once independent real media has proved its claim.
        repeat(3) { index ->
            AudioClaimTrust.observe(
                MusicProvider.Netease.name, AudioQuality.HiRes, AudioQuality.HiRes,
                platform = MusicProvider.Netease.name, evidence = "recording-$index",
            )
        }
        StreamingAudioCache.resetForTests()
        installFlacDecoder()
        context = RuntimeEnvironment.getApplication()
        Library(context).preferences.edit()
            .putBoolean("enable-audio-cache", true)
            .putBoolean("automatic-audio-cache", false)
            .putInt("audio-cache-megabytes", 100)
            .commit()
        cache = StreamingAudioCache.obtain(context).also { it.clear() }
    }

    @After fun tearDown() {
        StreamingAudioCache.resetForTests()
        AudioClaimTrust.reset()
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
    }

    /** The confirmed media is FLAC, so a decoder must exist for it to stay reusable. */
    private fun installFlacDecoder() {
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName("OMX.google.flac.decoder")
                .setIsEncoder(false)
                .setCapabilities(
                    MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(MediaFormat.createAudioFormat("audio/flac", 96_000, 2))
                        .build(),
                )
                .build(),
        )
        MediaCodecUtil.clearDecoderInfoCache()
    }

    /** One source that declares a tier on the fast path and really serves it on the strict path. */
    private fun audio(verification: AudioVerificationPolicy) = if (verification == AudioVerificationPolicy.Fast) {
        OfficialAudio(
            url = declaredUrl,
            quality = AudioQuality.HiRes,
            bytes = 4_096L,
            verification = AudioVerification.Declared,
            declaredQuality = AudioQuality.HiRes,
            fileId = "declared-file-$suffix",
        )
    } else {
        OfficialAudio(
            url = declaredUrl,
            quality = AudioQuality.HiRes,
            bytes = 4_096L,
            verification = AudioVerification.Verified,
            declaredQuality = AudioQuality.HiRes,
            fileId = "declared-file-$suffix",
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
        )
    }

    private var beforeReply: () -> Unit = {}

    private fun routing() = fixtureRouting(
        platformOrder = { listOf(MusicProvider.Netease) },
        usable = { true },
    ) { origin, requested, _ ->
        lookups.incrementAndGet()
        beforeReply()
        ResolvedPlayback(origin, audio(origin.verification), preference = requested)
    }

    private data class Rig(val resolver: PlaybackResourceResolver, val scheduler: PlaybackResolutionScheduler)

    private fun rig(
        preference: PlaybackPreference,
        certify: ((String, String, String, OfficialAudio, PlaybackCacheIdentity) -> Boolean)? = null,
    ): Rig {
        val preferences = context.getSharedPreferences("declared-confirmation-$suffix", Context.MODE_PRIVATE)
            .apply { edit().putBoolean("alternate-streams", false).commit() }
        val routing = routing()
        val scheduler = PlaybackResolutionScheduler(routing, configuration = { emptyList() })
        return Rig(
            PlaybackResourceResolver(
                context = context,
                preferences = preferences,
                audioCache = cache,
                qishuiAudio = QishuiAudioCache(context.cacheDir),
                lx = LxSource.obtain(context),
                routing = routing,
                playbackPreference = { preference },
                recoveryFor = { null },
                offlineAudioProbe = { _, _ -> null },
                offlineSupportsDecoder = { true },
                offlineSourceSnapshot = { emptyList() },
                scheduler = scheduler,
                certifyProvisionalCache = { key, scope, id, audio, identity, stillCurrent ->
                    certify?.invoke(key, scope, id, audio, identity)
                        ?: cache.certify(key, scope, id, audio, identity, stillCurrent)
                },
            ),
            scheduler,
        )
    }

    private fun request(resourceId: String, intent: PlaybackIntent = PlaybackIntent.Normal): DataSpec {
        val key = track.toJson()
            .put(RESOURCE_KEY, resourceId)
            .put(QUEUE_SLOT_KEY, "slot-$resourceId")
            .put(PLAYBACK_INTENT, intent.name)
            .toString()
        val uri = Uri.Builder()
            .scheme("coda-platform")
            .authority("song")
            .appendPath(track.id)
            .appendQueryParameter("coda-attempt", PlaybackAttempt.Official.name)
            .appendQueryParameter(RESOURCE_KEY, resourceId)
            .build()
        return DataSpec.Builder().setUri(uri).setKey(key).build()
    }

    private fun evidence(
        mime: String? = "audio/flac", quality: AudioQuality = AudioQuality.HiRes,
        measuredDurationMs: Long? = track.duration,
    ) = PlaybackMediaEvidence(
        quality = quality,
        mime = mime,
        sampleRate = 96_000,
        bitsPerSample = 24,
        channels = 2,
        bitrate = 1_200_000,
        measuredDurationMs = measuredDurationMs,
    )

    @Test fun releaseDuringResolutionCannotRebindTheResource() {
        val (resolver, scheduler) = rig(ordinary)
        val resource = "retired-$suffix"
        beforeReply = { resolver.releaseAllLeases() }
        try {
            org.junit.Assert.assertThrows(java.io.InterruptedIOException::class.java) {
                resolver.resolve(request(resource))
            }
            assertNull(resolver.lookup(resource))
            assertNull(PlaybackFailures.get(resource))
            beforeReply = {}
            resolver.resolve(request("next-$suffix"))
            assertNotNull(resolver.lookup("next-$suffix"))
        } finally {
            resolver.close()
            scheduler.close()
        }
    }

    @Test fun retiredRequestCannotCertifyAProvisionalResource() {
        val (resolver, scheduler) = rig(ordinary)
        val id = "before-stop-$suffix"
        try {
            resolver.resolve(request(id))
            val observed = requireNotNull(resolver.lookup(id))
            resolver.releaseAllLeases()
            assertNull(resolver.confirmPlayback(id, observed, observed.origin.requestContext?.requestId, evidence()))
            resolver.close()
            org.junit.Assert.assertThrows(java.io.InterruptedIOException::class.java) {
                resolver.resolve(request("late-$suffix"))
            }
        } finally {
            resolver.close()
            scheduler.close()
        }
    }

    @Test
    fun playbackEvidenceConfirmsTheDeclaredResourceInPlace() {
        val (resolver, _) = rig(ordinary)
        val resourceId = "declared-$suffix"
        try {
            val delivered = resolver.resolve(request(resourceId))
            val observed = requireNotNull(resolver.lookup(resourceId))
            assertFalse("Nothing may be certified before the media is read", observed.audio.verified)
            assertNull("An uninspected resource reports no verified tier", observed.facts().verifiedQuality)
            val key = requireNotNull(delivered.key)
            assertTrue("The resource is buffered provisionally", cache.isProvisional(key))
            assertEquals("One playback lookup must cost exactly one source request", 1, lookups.get())

            val requestId = requireNotNull(observed.origin.requestContext).requestId
            val confirmed = resolver.confirmPlayback(resourceId, observed, requestId, evidence())
            assertNotNull("Real media evidence must confirm the resource", confirmed)
            requireNotNull(confirmed)
            assertTrue(confirmed.audio.verified)
            assertTrue(confirmed.audio.claimAccurate)
            assertEquals(AudioQuality.HiRes, confirmed.audio.actualQuality)
            assertEquals("audio/flac", confirmed.audio.specification?.mime)
            assertEquals(track.duration, confirmed.audio.durationMs)
            assertSame("The confirmed resource replaces the observed one", confirmed, resolver.lookup(resourceId))
            assertEquals(AudioQuality.HiRes, resolver.lookup(resourceId)?.facts()?.verifiedQuality)
            assertFalse("The buffered bytes are certified in place", cache.isProvisional(key))

            // A confirmed resource is never rewritten by another observation.
            assertNull(resolver.confirmPlayback(resourceId, confirmed, requestId, evidence(quality = AudioQuality.Standard)))
            assertEquals(AudioQuality.HiRes, resolver.lookup(resourceId)?.audio?.quality)
        } finally {
            resolver.releaseAllLeases()
        }
    }

    @Test
    fun cacheCertificationExceptionKeepsConfirmedPlaybackAndItsPendingBinding() {
        val (resolver, _) = rig(ordinary, certify = { _, _, _, _, _ ->
            throw IllegalStateException("simulated cache metadata failure")
        })
        val resourceId = "certification-error-$suffix"
        try {
            val delivered = resolver.resolve(request(resourceId))
            val observed = requireNotNull(resolver.lookup(resourceId))
            val key = requireNotNull(delivered.key)
            val requestId = requireNotNull(observed.origin.requestContext).requestId

            val confirmed = resolver.confirmPlayback(resourceId, observed, requestId, evidence())

            assertNotNull("A cache-write exception must not discard valid playback evidence", confirmed)
            requireNotNull(confirmed)
            assertTrue(confirmed.audio.verified)
            assertSame(confirmed, resolver.lookup(resourceId))
            assertTrue("Failed certification leaves bytes provisional", cache.isProvisional(key))
            val field = PlaybackResourceResolver::class.java.getDeclaredField("provisionalBindings")
            field.isAccessible = true
            val bindings = field.get(resolver) as Map<*, *>
            assertTrue("The resource-to-cache binding must survive the exception", resourceId in bindings)
        } finally {
            resolver.releaseAllLeases()
        }
    }

    @Test
    fun cacheCertificationDoesNotDropBindingWhenMetadataStillSaysProvisional() {
        val (resolver, _) = rig(ordinary, certify = { _, _, _, _, _ -> true })
        val resourceId = "uncleared-provisional-$suffix"
        try {
            val delivered = resolver.resolve(request(resourceId))
            val observed = requireNotNull(resolver.lookup(resourceId))
            val key = requireNotNull(delivered.key)
            val requestId = requireNotNull(observed.origin.requestContext).requestId

            val confirmed = resolver.confirmPlayback(resourceId, observed, requestId, evidence())

            assertNotNull(confirmed)
            assertTrue(cache.isProvisional(key))
            val field = PlaybackResourceResolver::class.java.getDeclaredField("provisionalBindings")
            field.isAccessible = true
            val bindings = field.get(resolver) as Map<*, *>
            assertTrue("A success return cannot hide a failed metadata promotion", resourceId in bindings)
        } finally {
            resolver.releaseAllLeases()
        }
    }

    @Test
    fun failedCertificationCanRetryWithTheSameEvidenceAndReleaseCleansTheBinding() {
        val attempts = AtomicInteger()
        val (resolver, _) = rig(ordinary, certify = { key, scope, id, audio, identity ->
            if (attempts.incrementAndGet() == 1) false else cache.certify(key, scope, id, audio, identity)
        })
        val resourceId = "certification-retry-$suffix"
        val delivered = resolver.resolve(request(resourceId))
        val observed = requireNotNull(resolver.lookup(resourceId))
        val key = requireNotNull(delivered.key)
        val requestId = requireNotNull(observed.origin.requestContext).requestId

        val first = requireNotNull(resolver.confirmPlayback(resourceId, observed, requestId, evidence()))
        assertTrue("failed cache authentication remains provisional", cache.isProvisional(key))
        val retried = requireNotNull(resolver.confirmPlayback(resourceId, first, requestId, evidence()))
        assertTrue("retry promotes the same bound resource", retried.audio.verified && !cache.isProvisional(key))
        assertEquals(2, attempts.get())

        resolver.releaseAllLeases()
        val field = PlaybackResourceResolver::class.java.getDeclaredField("provisionalBindings")
        field.isAccessible = true
        assertFalse("successful certification clears its pending binding", resourceId in (field.get(resolver) as Map<*, *>))
    }

    @Test
    fun readinessAloneNeverCertifiesAnything() {
        val (resolver, _) = rig(ordinary)
        val resourceId = "readiness-$suffix"
        try {
            val delivered = resolver.resolve(request(resourceId))
            val observed = requireNotNull(resolver.lookup(resourceId))
            val requestId = requireNotNull(observed.origin.requestContext).requestId
            assertNull(
                "Without a known media format nothing may be certified",
                resolver.confirmPlayback(resourceId, observed, requestId, evidence(mime = null)),
            )
            assertFalse(resolver.lookup(resourceId)!!.audio.verified)
            assertTrue("The buffered bytes stay provisional", cache.isProvisional(requireNotNull(delivered.key)))
        } finally {
            resolver.releaseAllLeases()
        }
    }

    @Test
    fun aCatalogueDurationIsNeverEvidenceForTheBufferedBytes() {
        val (resolver, _) = rig(ordinary)
        val resourceId = "unmeasured-$suffix"
        try {
            val delivered = resolver.resolve(request(resourceId))
            val observed = requireNotNull(resolver.lookup(resourceId))
            val key = requireNotNull(delivered.key)
            val requestId = requireNotNull(observed.origin.requestContext).requestId
            val confirmed = resolver.confirmPlayback(resourceId, observed, requestId, evidence(measuredDurationMs = null))
            assertNotNull("A known media format still confirms what the player read", confirmed)
            requireNotNull(confirmed)
            assertNull("A duration the player never measured must stay unknown", confirmed.audio.durationMs)
            assertEquals(AudioHeader.DurationEvidence.Unknown, confirmed.audio.durationEvidence)
            assertTrue("Without a measured duration the buffered bytes stay provisional", cache.isProvisional(key))
        } finally {
            resolver.releaseAllLeases()
        }
    }

    @Test
    fun aStaleObservationNeverPollutesANewerResourceOrRequest() {
        val (resolver, _) = rig(ordinary)
        val firstId = "first-$suffix"
        val secondId = "second-$suffix"
        try {
            resolver.resolve(request(firstId))
            val first = requireNotNull(resolver.lookup(firstId))
            val firstRequestId = requireNotNull(first.origin.requestContext).requestId

            resolver.resolve(request(secondId))
            val second = requireNotNull(resolver.lookup(secondId))
            assertNull(
                "An observation of another resource must never be written onto this one",
                resolver.confirmPlayback(secondId, first, firstRequestId, evidence()),
            )
            assertFalse(second.audio.verified)
            assertNull(
                "Only the request that produced the resource may confirm it",
                resolver.confirmPlayback(firstId, first, "stale-request", evidence()),
            )
            assertFalse(resolver.lookup(firstId)!!.audio.verified)
            assertNull(
                "A newer resource for the same id keeps its own state",
                resolver.confirmPlayback(firstId, second, firstRequestId, evidence()),
            )
            assertFalse(resolver.lookup(firstId)!!.audio.verified)
        } finally {
            resolver.releaseAllLeases()
        }
    }

    @Test
    fun aDisprovedSourceStopsServingItsUnconfirmedResource() {
        val (resolver, scheduler) = rig(ordinary)
        val firstId = "trust-first-$suffix"
        val secondId = "trust-second-$suffix"
        try {
            resolver.resolve(request(firstId))
            assertEquals(1, lookups.get())
            assertTrue(
                "The unconfirmed resource is reusable while its claim stands",
                scheduler.covers(track, ordinary, false, verification = AudioVerificationPolicy.Fast),
            )

            repeat(5) { index ->
                AudioClaimTrust.observe(
                    MusicProvider.Netease.name, AudioQuality.HiRes, AudioQuality.Standard,
                    platform = MusicProvider.Netease.name, evidence = "wrong-$index",
                )
            }
            assertTrue(
                AudioClaimTrust.requiresVerification(
                    MusicProvider.Netease.name, AudioQuality.HiRes, platform = MusicProvider.Netease.name,
                ),
            )

            assertFalse(
                "A disproved claim must stop being served from the short-term cache",
                scheduler.covers(track, ordinary, false, verification = AudioVerificationPolicy.Fast),
            )
            resolver.resolve(request(secondId))
            assertEquals("The next playback must look the source up again", 2, lookups.get())
            assertFalse("The new lookup is its own unconfirmed resource", resolver.lookup(secondId)!!.audio.verified)
        } finally {
            resolver.releaseAllLeases()
        }
    }

    @Test
    fun aStrictRequestNeverReceivesAnUninspectedResource() {
        val (resolver, _) = rig(ordinary)
        val (strict, _) = rig(ordinary.copy(highest = true))
        val fastId = "fast-$suffix"
        val strictId = "strict-$suffix"
        try {
            resolver.resolve(request(fastId))
            assertEquals(1, lookups.get())
            strict.resolve(request(strictId))
            assertEquals("A strict lookup must never reuse an uninspected result", 2, lookups.get())
            val strictStream = requireNotNull(strict.lookup(strictId))
            assertTrue("A strict request only ever receives an inspected resource", strictStream.audio.verified)
        } finally {
            resolver.releaseAllLeases()
            strict.releaseAllLeases()
        }
    }

    @Test
    fun aConfirmedResourceIsReusedWithoutAnotherSourceRequest() {
        val (resolver, scheduler) = rig(ordinary)
        val firstId = "reuse-first-$suffix"
        val secondId = "reuse-second-$suffix"
        try {
            resolver.resolve(request(firstId))
            val observed = requireNotNull(resolver.lookup(firstId))
            val requestId = requireNotNull(observed.origin.requestContext).requestId
            assertNotNull(resolver.confirmPlayback(firstId, observed, requestId, evidence()))
            assertTrue(
                "The confirmed resource stays in the short-term cache",
                scheduler.covers(track, ordinary, false, verification = AudioVerificationPolicy.Fast),
            )
            resolver.resolve(request(secondId))
            assertEquals("A confirmed resource must not be looked up again", 1, lookups.get())
            val reused = requireNotNull(resolver.lookup(secondId))
            assertTrue("The reused resource is the confirmed one", reused.audio.verified)
        } finally {
            resolver.releaseAllLeases()
        }
    }
}
