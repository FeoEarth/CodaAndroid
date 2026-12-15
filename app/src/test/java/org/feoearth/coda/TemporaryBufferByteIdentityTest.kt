// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheWriter
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.UUID

/**
 * What may key the bytes of a temporary buffer.
 *
 * A resource has a logical identity, a request identity and a content identity, and only the last
 * one may ever be used to reuse bytes across requests. Everything here drives the real
 * [StreamingAudioCache] entry points, so a regression that lets two requests share a buffer shows up
 * as bytes read from the wrong request or as a certification that should never have happened.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class TemporaryBufferByteIdentityTest {
    private val payload = ByteArray(8_192) { ((it * 17 + 5) and 0xff).toByte() }
    private val otherPayload = ByteArray(8_192) { ((it * 13 + 9) and 0xff).toByte() }

    @Before fun resetBefore() {
        StreamingAudioCache.resetForTests()
        AudioClaimTrust.reset()
    }

    @After fun resetAfter() {
        StreamingAudioCache.resetForTests()
        AudioClaimTrust.reset()
    }

    private fun enabledCache(context: Context): StreamingAudioCache {
        Library(context).preferences.edit()
            .putBoolean("enable-audio-cache", true)
            .putBoolean("automatic-audio-cache", false)
            .putInt("audio-cache-megabytes", 100)
            .commit()
        return StreamingAudioCache.obtain(context).also { it.clear() }
    }

    private inner class Fixture(val cache: StreamingAudioCache, val suffix: String) {
        val track = Track("qq:identity-$suffix", "Identity fixture", "Artist", duration = 2_000L)
        val sourceId = "identity-source-$suffix"
        val sourceRevision = "identity-revision-$suffix"
        val token = "flac24bit"
        val scope = requireNotNull(customAudioCacheScope(sourceId, sourceRevision, MusicProvider.QQ))

        fun audio(
            query: String,
            resourceIdentity: String,
            contentIdentity: String? = null,
            fileId: String? = null,
        ) = OfficialAudio(
            url = URI("https://identity.invalid/$suffix.flac?$query"),
            quality = AudioQuality.HiRes,
            bytes = payload.size.toLong(),
            verification = AudioVerification.Declared,
            declaredQuality = AudioQuality.HiRes,
            fileId = fileId,
            contentIdentity = contentIdentity,
            tierCode = "bodian/2000",
            sourceId = sourceId,
            sourcePlatform = "tx",
            matchedTrackId = track.id,
            sourceRevision = sourceRevision,
            requestedQuality = AudioQuality.HiRes,
            requestedToken = token,
            resourceIdentity = resourceIdentity,
        )

        fun identity(
            audio: OfficialAudio,
            integrityVerified: Boolean = false,
            durationMs: Long? = null,
            durationEvidence: AudioHeader.DurationEvidence = AudioHeader.DurationEvidence.Unknown,
        ) = PlaybackCacheIdentity(
            sourceId = sourceId,
            platform = MusicProvider.QQ,
            matchedTrackId = track.id,
            sourceRevision = sourceRevision,
            accountRevision = PlaybackAccount(null, "").cacheFingerprint(),
            requestedQuality = AudioQuality.HiRes,
            requestedHighest = false,
            verifiedQuality = audio.quality,
            durationMs = durationMs,
            targetDurationMs = track.duration,
            durationEvidence = durationEvidence,
            integrityVerified = integrityVerified,
            preview = false,
            requestedToken = token,
            resourceIdentity = audio.resourceIdentity,
        )

        fun confirmed(audio: OfficialAudio) = audio.copy(
            quality = AudioQuality.HiRes,
            verification = audioVerification(true, audio.declaredQuality, AudioQuality.HiRes),
            specification = AudioSpecification("audio/flac", 96_000, 24, 2),
            durationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
        )

        fun confirmedIdentity(audio: OfficialAudio) = identity(
            confirmed(audio), integrityVerified = true, durationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
        )

        fun remember(audio: OfficialAudio, identity: PlaybackCacheIdentity = identity(audio)) = cache.remember(
            DataSpec(Uri.parse(audio.url.toASCIIString())), scope, track.id, audio, identity,
        )

        fun buffer(spec: DataSpec, upstream: DataSource.Factory) {
            CacheWriter(cache.createPrefetchDataSource(upstream), spec, ByteArray(4 * 1024), null).cache()
        }
    }

    private fun readAll(source: DataSource, spec: DataSpec): ByteArray {
        val out = ByteArrayOutputStream()
        source.open(spec)
        try {
            val buffer = ByteArray(4 * 1024)
            while (true) {
                val read = source.read(buffer, 0, buffer.size)
                if (read < 0) break
                out.write(buffer, 0, read)
            }
        } finally {
            source.close()
        }
        return out.toByteArray()
    }

    @Test
    fun onlyAStrongEntityTagIsEvidenceOfContent() {
        assertEquals("\"abc123\"", strongEtag("\"abc123\""))
        assertEquals("\"abc123\"", strongEtag("  \"abc123\" "))
        assertNull("A weak tag allows the bytes to differ", strongEtag("W/\"abc123\""))
        assertNull("A weak tag allows the bytes to differ", strongEtag("w/\"abc123\""))
        assertNull("An unquoted tag names no entity", strongEtag("abc123"))
        assertNull(strongEtag(null))
        assertNull(strongEtag(""))
    }

    @Test
    fun theSameSongAndTokenNeverShareBytesWhenTheSourceServesDifferentAudio() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(cache, UUID.randomUUID().toString())
        // Identical source, revision, song, token, variant and declared tier; only the bytes differ.
        val first = fixture.audio("request=one", "one-${fixture.suffix}")
        val second = fixture.audio("request=two", "two-${fixture.suffix}")
        val firstUpstream = RecordingUpstream(payload)
        val secondUpstream = RecordingUpstream(otherPayload)
        val keys = mutableListOf<String>()
        try {
            val firstSpec = fixture.remember(first)
            val firstKey = requireNotNull(firstSpec.key) { "A declared resource must still be bufferable" }
            keys += firstKey
            fixture.buffer(firstSpec, firstUpstream)
            assertTrue(cache.isCompletelyCached(firstKey))

            val secondSpec = fixture.remember(second)
            val secondKey = requireNotNull(secondSpec.key)
            keys += secondKey
            assertNotEquals(
                "Two requests that may serve different audio must never share buffered bytes",
                firstKey, secondKey,
            )

            val played = readAll(cache.factory(secondUpstream).createDataSource(), secondSpec)
            assertArrayEquals("Playback must read its own request, never the bytes of another", otherPayload, played)
            assertEquals("Nothing of the first request may be served for the second", 1, secondUpstream.opens.size)
            assertTrue("The first request keeps its own bytes", cache.isCompletelyCached(firstKey))
        } finally {
            keys.forEach(cache::discard)
        }
    }

    @Test
    fun aReSignedAddressReusesBytesOnlyWhenAContentIdentityProvesThem() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(cache, UUID.randomUUID().toString())
        val upstream = RecordingUpstream(payload)
        val keys = mutableListOf<String>()
        try {
            val original = fixture.audio("signature=one", "one-${fixture.suffix}", contentIdentity = "etag:\"abc123\"")
            val spec = fixture.remember(original)
            val key = requireNotNull(spec.key)
            keys += key
            fixture.buffer(spec, upstream)
            assertTrue(cache.isCompletelyCached(key))

            val resigned = fixture.audio("signature=two", "two-${fixture.suffix}", contentIdentity = "etag:\"abc123\"")
            val resignedSpec = fixture.remember(resigned)
            assertEquals(
                "A content identity proves the re-signed address serves the same bytes",
                key, resignedSpec.key,
            )
            assertArrayEquals(payload, readAll(cache.factory(upstream).createDataSource(), resignedSpec))
            assertEquals("A re-signed address must not pay for the same bytes twice", 1, upstream.opens.size)

            val replaced = fixture.audio("signature=three", "three-${fixture.suffix}", contentIdentity = "etag:\"def456\"")
            val replacedSpec = fixture.remember(replaced)
            val replacedKey = requireNotNull(replacedSpec.key)
            keys += replacedKey
            assertNotEquals("A different content identity must never reuse buffered bytes", key, replacedKey)

            // Without any content identity the very same re-signing is isolated instead.
            val unproven = fixture.audio("signature=one", "one-${fixture.suffix}")
            val unprovenKey = requireNotNull(fixture.remember(unproven).key)
            keys += unprovenKey
            val unprovenResigned = fixture.audio("signature=two", "two-${fixture.suffix}")
            assertNotEquals(
                "Nothing proves a re-signed address serves the same bytes",
                unprovenKey, requireNotNull(fixture.remember(unprovenResigned).key),
            )
        } finally {
            keys.forEach(cache::discard)
        }
    }

    @Test
    fun aPartiallyBufferedEntryIsOnlyContinuedByTheSameContent() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(cache, UUID.randomUUID().toString())
        val upstream = RecordingUpstream(payload).apply {
            reportLength = false
            interruptAfterBytes = 4_096L
        }
        val keys = mutableListOf<String>()
        try {
            val original = fixture.audio("signature=one", "one-${fixture.suffix}", contentIdentity = "etag:\"abc123\"")
            val spec = fixture.remember(original)
            val key = requireNotNull(spec.key)
            keys += key
            val failure = runCatching { fixture.buffer(spec, upstream) }.exceptionOrNull()
            assertTrue("The fixture must interrupt the read-ahead", failure != null)
            assertEquals(4_096L, upstream.bytesRead)
            assertFalse("An interrupted read-ahead owns only a prefix", cache.isCompletelyCached(key))

            // The same content behind a new signature continues the entry instead of restarting it.
            val resigned = fixture.audio("signature=two", "two-${fixture.suffix}", contentIdentity = "etag:\"abc123\"")
            val resignedSpec = fixture.remember(resigned)
            assertEquals(key, resignedSpec.key)
            assertArrayEquals(payload, readAll(cache.factory(upstream).createDataSource(), resignedSpec))
            assertTrue(
                "A continuation must only ask for what was not buffered yet",
                upstream.opens.drop(1).isNotEmpty() && upstream.opens.drop(1).all { it.position >= 4_096L },
            )
            assertEquals("No byte may be read from the network twice", payload.size.toLong(), upstream.bytesRead)
            assertTrue(cache.isCompletelyCached(key))

            // Different content must never continue those bytes, whatever it shares with them.
            val replaced = fixture.audio("signature=two", "two-${fixture.suffix}", contentIdentity = "etag:\"def456\"")
            val replacedSpec = fixture.remember(replaced)
            val replacedKey = requireNotNull(replacedSpec.key)
            keys += replacedKey
            assertNotEquals(key, replacedKey)
            assertFalse("A replaced resource must not inherit the buffered prefix", cache.isCompletelyCached(replacedKey))
            val replacedUpstream = RecordingUpstream(otherPayload)
            assertArrayEquals(otherPayload, readAll(cache.factory(replacedUpstream).createDataSource(), replacedSpec))
            assertEquals("A replaced resource starts from its own first byte", 0L, replacedUpstream.opens.first().position)
        } finally {
            keys.forEach(cache::discard)
        }
    }

    @Test
    fun certificationRechecksTheAccountAuthorisationVersionAndContent() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(cache, UUID.randomUUID().toString())
        val declared = fixture.audio("signature=one", "one-${fixture.suffix}", contentIdentity = "etag:\"abc123\"")
        var key: String? = null
        try {
            val spec = fixture.remember(declared)
            key = requireNotNull(spec.key)
            fixture.buffer(spec, RecordingUpstream(payload))
            assertTrue(cache.isProvisional(key))

            val replaced = fixture.audio("signature=one", "one-${fixture.suffix}", contentIdentity = "etag:\"def456\"")
            assertFalse("A replaced resource must never certify the bytes of the old one", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(replaced), fixture.confirmedIdentity(replaced),
            ))
            assertFalse("Another account must never certify these bytes", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(declared),
                fixture.confirmedIdentity(declared).copy(accountRevision = PlaybackAccount("other", "fingerprint").cacheFingerprint()),
            ))
            assertFalse("Another source revision must never certify these bytes", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(declared),
                fixture.confirmedIdentity(declared).copy(sourceRevision = "another-revision"),
            ))
            assertFalse("Another token must never certify these bytes", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(declared),
                fixture.confirmedIdentity(declared).copy(requestedToken = "another-token"),
            ))
            assertFalse("Another source must never certify these bytes", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(declared),
                fixture.confirmedIdentity(declared).copy(sourceId = "another-source"),
            ))
            assertFalse("A different requested tier must never certify this buffer", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(declared),
                fixture.confirmedIdentity(declared).copy(requestedQuality = AudioQuality.Lossless),
            ))
            assertFalse("A different highest-tier request must never certify this buffer", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(declared),
                fixture.confirmedIdentity(declared).copy(requestedHighest = true),
            ))
            assertTrue("None of those may change the entry", cache.isProvisional(key))

            assertTrue("The request that produced the bytes may certify them", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(declared), fixture.confirmedIdentity(declared),
            ))
            assertFalse(cache.isProvisional(key))
        } finally {
            key?.let(cache::discard)
        }
    }

    @Test
    fun metadataWriteFailureDoesNotCertifyOrMoveTheProvisionalIndex() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(cache, UUID.randomUUID().toString())
        val declared = fixture.audio("signature=one", "one-${fixture.suffix}", contentIdentity = "etag:\"abc123\"")
        var key: String? = null
        try {
            val spec = fixture.remember(declared)
            key = requireNotNull(spec.key)
            fixture.buffer(spec, RecordingUpstream(payload))
            assertTrue(cache.isProvisional(key))

            cache.metadataMutationWriterForTests = { _, _ -> throw IllegalStateException("injected metadata write failure") }
            assertFalse(cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(declared), fixture.confirmedIdentity(declared),
            ))
            assertTrue("A failed metadata write must leave the entry provisional", cache.isProvisional(key))
            assertNull(
                "The failed certification must not publish this key through the certified track index",
                cache.readComplete(
                    request = DataSpec(Uri.parse("https://cache.local/${fixture.track.id}")),
                    scope = fixture.scope,
                    id = fixture.track.id,
                    quality = AudioQuality.HiRes,
                    highest = false,
                    provider = MusicProvider.QQ,
                    expectedIdentity = fixture.confirmedIdentity(declared),
                ),
            )
        } finally {
            cache.metadataMutationWriterForTests = null
            key?.let(cache::discard)
        }
    }

    @Test
    fun anIsolatedBufferIsOnlyCertifiedForTheRequestThatProducedItsBytes() {
        val context = RuntimeEnvironment.getApplication()
        val cache = enabledCache(context)
        val fixture = Fixture(cache, UUID.randomUUID().toString())
        // No file id and no entity tag: nothing proves what the bytes are.
        val declared = fixture.audio("signature=one", "one-${fixture.suffix}")
        val resigned = fixture.audio("signature=two", "two-${fixture.suffix}")
        val keys = mutableListOf<String>()
        try {
            val spec = fixture.remember(declared)
            val key = requireNotNull(spec.key)
            keys += key
            fixture.buffer(spec, RecordingUpstream(payload))

            assertFalse("Another request must never certify bytes it did not fetch", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(resigned), fixture.confirmedIdentity(resigned),
            ))
            assertTrue("The entry stays provisional and is pruned on its own", cache.isProvisional(key))

            assertTrue("The request that produced the bytes may certify them", cache.certify(
                key, fixture.scope, fixture.track.id, fixture.confirmed(declared), fixture.confirmedIdentity(declared),
            ))
            assertFalse(cache.isProvisional(key))
        } finally {
            keys.forEach(cache::discard)
        }
    }
}
