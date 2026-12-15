// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.media.MediaFormat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Third-party source resolution on the fast path, end to end through the real [LxSource], a real
 * QuickJS script and an intercepted media client.
 *
 * An ordinary playback request may take the source's own declaration, but it must not probe the
 * media, must not be shared with a strict request, must not keep any other token busy and must fall
 * back to the probe as soon as the claim is disproved, pinned or rejected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class LxDeclaredFastResolutionTest {
    private var previousQuickJsLibrary: String? = null
    private var isolatedQuickJsLibrary: File? = null
    private lateinit var lx: LxSource
    private lateinit var sourceId: String
    private lateinit var sourceRevision: String
    private lateinit var externalId: String
    private lateinit var audioBytes: ByteArray
    private val seenRequests = CopyOnWriteArrayList<Request>()
    @Volatile private var disconnect: Runnable? = null
    private val turns = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        previousQuickJsLibrary = System.getProperty("coda.quickjs.library")
        val configuredLibrary = requireNotNull(previousQuickJsLibrary) { "QuickJS host library is not configured" }
        isolatedQuickJsLibrary = File.createTempFile("coda-declared-quickjs-", ".so").also { copy ->
            File(configuredLibrary).copyTo(copy, overwrite = true)
            System.setProperty("coda.quickjs.library", copy.absolutePath)
            val prelude = File("src/main/assets/lx-host.js").readBytes()
            LxSource.obtain(RuntimeEnvironment.getApplication(), LxRuntimePool { die ->
                disconnect = Runnable { die() }
                val real = LxTestLink(prelude)
                object : LxLink by real {
                    override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
                        turns.add(operation)
                        return real.execute(operation, metadata, payload, deadlineNs)
                    }
                }
            })
        }
        installFlacDecoder()
        AudioClaimTrust.reset()
        lx = LxSource.obtain(RuntimeEnvironment.getApplication())
        audioBytes = requireNotNull(javaClass.getResourceAsStream(FIXTURE_RESOURCE)).use { it.readBytes() }
        externalId = "declared-${UUID.randomUUID()}"
        val sourceName = "Declared fast ${UUID.randomUUID().toString().take(8)}"
        // The script refuses anything but this exact recording, platform and token, so a background
        // full-tier scan or any second paid request would fail the resolution instead of passing.
        val script = """
            /*
            @name $sourceName
            @version 1
            */
            lx.on(lx.EVENT_NAMES.request, command => {
              const info = command.info && command.info.musicInfo
              if (command.source !== 'tx' || command.action !== 'musicUrl' ||
                  command.info.type !== 'flac24bit' || !info || info.source !== 'tx' ||
                  info.songmid !== '$externalId') {
                throw new Error('fixture received an unexpected music identity')
              }
              return '$MEDIA_URL'
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { tx: {
              type: 'music', actions: ['musicUrl'], qualitys: ['flac24bit']
            } } })
        """.trimIndent()
        assertEquals(1, lx.importData(script))
        sourceId = runBlocking {
            withTimeout(10_000) { lx.sources.first { rows -> rows.any { it.name == sourceName } } }
                .first { it.name == sourceName }.id
        }
        lx.grantOrigins(sourceId, listOf(MEDIA_ORIGIN))
        runBlocking {
            withTimeout(10_000) {
                lx.sources.first { rows -> rows.any { it.id == sourceId && it.capabilities["tx"] == listOf("flac24bit") } }
            }
        }
        sourceRevision = requireNotNull(lx.sourceRevision(sourceId))
        seenRequests.clear()
    }

    @After
    fun tearDown() {
        runCatching { lx.remove(sourceId) }
        AudioClaimTrust.reset()
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
        previousQuickJsLibrary?.let { System.setProperty("coda.quickjs.library", it) }
            ?: System.clearProperty("coda.quickjs.library")
        isolatedQuickJsLibrary?.delete()
        isolatedQuickJsLibrary = null
    }

    private fun track() = Track(
        id = "qq:$externalId",
        title = "Declared fixture title",
        artist = "Declared fixture artist",
        duration = 2_000L,
    )

    private fun mediaClient(): OkHttpClient = lxMediaClient.newBuilder().addInterceptor(Interceptor { chain ->
        val request = chain.request()
        seenRequests += request
        check(request.url.host == MEDIA_HOST) { "Unexpected or unauthorized media host: ${request.url.host}" }
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "audio/flac")
            .body(audioBytes.toResponseBody("audio/flac".toMediaType()))
            .build()
    }).build()

    private fun resolve(
        verification: AudioVerificationPolicy,
        pinnedToken: String? = null,
        rejected: RejectedAudio = RejectedAudio(),
    ): OfficialAudio? = lx.audioResource(
        id = sourceId,
        track = track(),
        quality = AudioQuality.HiRes,
        pinnedToken = pinnedToken,
        rejected = rejected,
        mediaHttpClient = mediaClient(),
        verification = verification,
    )

    /** Real media has to prove this source's claim for this tier before the fast path opens. */
    private fun proveClaim() {
        repeat(3) { index ->
            AudioClaimTrust.observe(
                sourceId, AudioQuality.HiRes, AudioQuality.HiRes, sourceRevision, "tx",
                evidence = "recording-$index",
            )
        }
    }

    @Test fun processDeathModeChangesAndReauthorizationKeepTheRealSourceUsable() {
        val modes = listOf(LogMode.OFF, LogMode.STANDARD, LogMode.DETAILED, LogMode.ERRORS)
        try {
            for ((index, mode) in modes.withIndex()) {
                CodaLogger.setMode(mode)
                if (index > 0) {
                    requireNotNull(disconnect).run()
                    assertFalse(lx.statuses.value[sourceId] == SourceStatus.Ready)
                    LxPlaybackCache.invalidateSource(sourceId)
                }
                val audio = requireNotNull(resolve(AudioVerificationPolicy.Strict))
                assertTrue(audio.verified)
                assertEquals(index + 1, turns.count { it == "load" })
                assertEquals(index + 1, turns.count { it == "call" })
                assertEquals(SourceStatus.Ready, lx.statuses.value[sourceId])
            }
            lx.revokeNetwork(sourceId)
            val before = turns.size
            org.junit.Assert.assertThrows(CustomSourceApprovalRequired::class.java) {
                resolve(AudioVerificationPolicy.Strict)
            }
            assertEquals(before, turns.size)
            lx.grantOrigins(sourceId, listOf(MEDIA_ORIGIN))
            val audio = requireNotNull(lx.downloadAudio(track(), AudioQuality.HiRes, highest = false,
                mediaHttpClient = mediaClient()))
            assertTrue(audio.second.verified)
            assertEquals(sourceId, audio.second.sourceId)
            assertEquals(modes.size + 1, turns.count { it == "call" })
            assertEquals(SourceStatus.Ready, lx.statuses.value[sourceId])
        } finally {
            CodaLogger.setMode(LogMode.STANDARD)
        }
    }

    @Test
    fun anUnprovenSourceIsProbedBeforeItsClaimIsTrusted() {
        // A script identity, a matched recording, a request token and a network grant say nothing
        // about the bytes behind an address.
        assertFalse(AudioClaimTrust.proven(sourceId, AudioQuality.HiRes, sourceRevision, "tx"))
        val audio = requireNotNull(resolve(AudioVerificationPolicy.Fast))
        assertTrue("A source nobody has inspected yet must be probed", seenRequests.isNotEmpty())
        assertTrue("Nothing may reach the player uninspected", audio.verified)
        assertEquals(AudioQuality.HiRes, audio.actualQuality)
    }

    @Test
    fun ordinaryPlaybackTakesTheDeclaredResourceWithoutProbingTheMedia() {
        proveClaim()
        val audio = requireNotNull(resolve(AudioVerificationPolicy.Fast))
        assertEquals(AudioVerification.Declared, audio.verification)
        assertFalse("A declared resource is not a verified resource", audio.verified)
        assertTrue("An ordinary playback request may take a trusted declaration", audio.trustedForPlayback)
        assertEquals(AudioQuality.HiRes, audio.declaredQuality)
        assertEquals(AudioQuality.HiRes, audio.quality)
        assertNull("Nothing may be reported as inspected", audio.actualQuality)
        assertEquals(sourceId, audio.sourceId)
        assertEquals("tx", audio.sourcePlatform)
        assertEquals(sourceRevision, audio.sourceRevision)
        assertEquals("flac24bit", audio.requestedToken)
        assertEquals(MEDIA_URL, audio.url.toASCIIString())
        assertTrue("The declared resource must carry a resource identity", audioResourceIdentity(audio).isNotBlank())
        assertTrue("A declared resource must not be probed", seenRequests.isEmpty())
    }

    @Test
    fun aStrictRequestNeverSharesTheDeclaredHandOff() {
        proveClaim()
        val declared = requireNotNull(resolve(AudioVerificationPolicy.Fast))
        assertEquals(AudioVerification.Declared, declared.verification)
        assertTrue("The declared hand-off must not probe the media", seenRequests.isEmpty())

        val verified = requireNotNull(resolve(AudioVerificationPolicy.Strict))
        assertTrue("A strict request must probe the media itself", seenRequests.isNotEmpty())
        assertTrue("A strict request only ever receives an inspected resource", verified.verified)
        assertFalse("A strict request must never receive a declaration", verified.verification == AudioVerification.Declared)
        assertEquals(AudioQuality.HiRes, verified.actualQuality)
        assertEquals(sourceId, verified.sourceId)
        assertEquals(sourceRevision, verified.sourceRevision)
        assertEquals("The declared hand-off must stay uninspected", AudioVerification.Declared, declared.verification)
    }

    @Test
    fun aDisprovedSourceFallsBackToTheStrictProbe() {
        repeat(3) { index ->
            AudioClaimTrust.observe(
                sourceId, AudioQuality.HiRes, AudioQuality.Standard, sourceRevision, "tx",
                evidence = "wrong-$index",
            )
        }
        assertTrue(AudioClaimTrust.requiresVerification(sourceId, AudioQuality.HiRes, sourceRevision, "tx"))

        val audio = requireNotNull(resolve(AudioVerificationPolicy.Fast))
        assertTrue("A disproved claim must be probed again", seenRequests.isNotEmpty())
        assertTrue("A disproved claim must never reach the player uninspected", audio.verified)
        assertEquals(AudioQuality.HiRes, audio.actualQuality)
    }

    @Test
    fun anExactSourceOrTokenRequestKeepsTheStrictProbe() {
        val audio = requireNotNull(resolve(AudioVerificationPolicy.Fast, pinnedToken = "flac24bit"))
        assertTrue("An explicitly pinned token must be probed", seenRequests.isNotEmpty())
        assertTrue(audio.verified)
        assertEquals("flac24bit", audio.requestedToken)
    }

    @Test
    fun aRejectedResourceIsNotHandedOutAsADeclaration() {
        proveClaim()
        val declared = requireNotNull(resolve(AudioVerificationPolicy.Fast))
        assertTrue("The declared hand-off must not probe the media", seenRequests.isEmpty())
        val rejected = RejectedAudio(files = setOf(requireNotNull(declared.fileId)))

        val outcome = runCatching { resolve(AudioVerificationPolicy.Fast, rejected = rejected) }
        assertTrue("A rejected declaration must fall back to the probe", seenRequests.isNotEmpty())
        val audio = outcome.getOrNull()
        assertTrue(
            "A rejected resource must never be handed out as a declaration",
            audio == null || audio.verification != AudioVerification.Declared,
        )
        if (audio != null) assertTrue("A rejected resource must never be handed out uninspected", audio.verified)
    }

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

    private companion object {
        const val MEDIA_HOST = "media.example.com"
        const val MEDIA_ORIGIN = "https://media.example.com"
        const val MEDIA_URL = "https://media.example.com/e2e.flac"
        const val FIXTURE_RESOURCE = "/third-party-download-playback-e2e.flac"
    }
}
