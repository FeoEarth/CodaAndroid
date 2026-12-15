// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.media.MediaFormat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class LxSourceAutomaticDownloadQualityRankingTest {
    private var previousQuickJsLibrary: String? = null
    private var isolatedQuickJsLibrary: File? = null
    private val sourceIds = mutableListOf<String>()

    @Before
    fun installFlacDecoderFixture() {
        previousQuickJsLibrary = System.getProperty("coda.quickjs.library")
        val configuredLibrary = requireNotNull(previousQuickJsLibrary) { "QuickJS host library is not configured" }
        isolatedQuickJsLibrary = File.createTempFile("coda-lx-download-ranking-quickjs-", ".so").also { copy ->
            File(configuredLibrary).copyTo(copy, overwrite = true)
            System.setProperty("coda.quickjs.library", copy.absolutePath)
            LxSource.obtain(org.robolectric.RuntimeEnvironment.getApplication(), testLxPool())
        }
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
        val capabilities = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createAudioFormat("audio/flac", 96_000, 2))
            .build()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName("OMX.google.flac.decoder")
                .setIsEncoder(false)
                .setCapabilities(capabilities)
                .build(),
        )
        val mp3Capabilities = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createAudioFormat("audio/mpeg", 44_100, 2))
            .build()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName("OMX.google.mp3.decoder")
                .setIsEncoder(false)
                .setCapabilities(mp3Capabilities)
                .build(),
        )
        MediaCodecUtil.clearDecoderInfoCache()
    }

    @After
    fun clearFixtures() {
        sourceIds.forEach { runCatching { LxSource.obtain(RuntimeEnvironment.getApplication()).remove(it) } }
        sourceIds.clear()
        ShadowMediaCodecList.reset()
        MediaCodecUtil.clearDecoderInfoCache()
        previousQuickJsLibrary?.let { System.setProperty("coda.quickjs.library", it) }
            ?: System.clearProperty("coda.quickjs.library")
        isolatedQuickJsLibrary?.delete()
        isolatedQuickJsLibrary = null
    }

    @Test
    fun automaticHighestDownloadSelectsTheHighestActualVerifiedCandidateAcrossSources() {
        val lx = LxSource.obtain(RuntimeEnvironment.getApplication())
        val suffix = UUID.randomUUID().toString().take(8)
        val highSource = installSource(lx, "Highest FLAC $suffix", "flac", "/hires.flac")
        val lowSource = installSource(lx, "Lower MP3 $suffix", "128k", "/standard.mp3")
        val highBytes = requireNotNull(javaClass.getResourceAsStream(FLAC_FIXTURE)).use { it.readBytes() }
        val standardBytes = mp3XingFixture()
        val requests = CopyOnWriteArrayList<String>()
        val mediaClient = lxMediaClient.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests += path
            val (bytes, mime) = when (path) {
                "/hires.flac" -> highBytes to "audio/flac"
                "/standard.mp3" -> standardBytes to "audio/mpeg"
                else -> throw AssertionError("Unexpected media probe request: ${request.url}")
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", mime)
                .header("Content-Range", "bytes 0-${bytes.size - 1}/${bytes.size}")
                .body(bytes.toResponseBody(mime.toMediaType()))
                .build()
        }.build()
        val track = Track(
            id = "${System.nanoTime().coerceAtLeast(1)}",
            title = "Automatic download quality ranking fixture",
            artist = "Coda",
            duration = 2_000,
        )
        val highCandidate = requireNotNull(lx.audioResource(
            id = highSource, track = track, quality = AudioQuality.Standard, highest = true,
            pinnedProvider = MusicProvider.Netease, allowedProviders = setOf(MusicProvider.Netease),
            allowActualQualityMismatch = true, requestPriority = LxRequestPriority.Download,
            mediaHttpClient = mediaClient,
        ))
        val lowCandidate = requireNotNull(lx.audioResource(
            id = lowSource, track = track, quality = AudioQuality.Standard, highest = true,
            pinnedProvider = MusicProvider.Netease, allowedProviders = setOf(MusicProvider.Netease),
            allowActualQualityMismatch = true, requestPriority = LxRequestPriority.Download,
            mediaHttpClient = mediaClient,
        ))
        assertTrue(highCandidate.verified)
        assertEquals(AudioQuality.HiRes, highCandidate.quality)
        assertTrue(lowCandidate.verified)
        assertEquals(AudioQuality.Standard, lowCandidate.quality)
        LxPlaybackCache.invalidateSource(highSource)
        LxPlaybackCache.invalidateSource(lowSource)
        requests.clear()

        val selected = requireNotNull(lx.downloadAudio(
            track = track,
            quality = AudioQuality.Standard,
            highest = true,
            mediaHttpClient = mediaClient,
        ))

        assertEquals("The highest actual verified candidate must win across sources", highSource, selected.first)
        assertEquals("The selected resource must be the verified FLAC candidate", "/hires.flac", selected.second.url.path)
        assertEquals(AudioQuality.HiRes, selected.second.quality)
        assertTrue("The selected candidate must have passed full-media verification", selected.second.verified)
        assertEquals("Each declared source candidate should be probed once", 2, requests.size)
        assertEquals(setOf("/hires.flac", "/standard.mp3"), requests.toSet())
        assertTrue("The lower candidate is independently present to catch reversed ranking", lowSource != highSource)
    }

    private fun installSource(lx: LxSource, name: String, token: String, path: String): String {
        val mediaUrl = "$MEDIA_ORIGIN$path"
        val script = """
            /*
            @name $name
            @version 1
            */
            lx.on(lx.EVENT_NAMES.request, command => {
              if (command.source !== 'wy' || command.action !== 'musicUrl' || command.info.type !== '$token') {
                throw new Error('unexpected automatic download request: ' + command.info.type)
              }
              return '$mediaUrl'
            })
            lx.send(lx.EVENT_NAMES.inited, { sources: { wy: {
              type: 'music', actions: ['musicUrl'], qualitys: ['$token']
            } } })
        """.trimIndent()
        assertEquals(1, lx.importData(script))
        val imported = runBlocking {
            withTimeout(10_000L) { lx.sources.first { rows -> rows.any { it.name == name } }.first { it.name == name } }
        }
        sourceIds += imported.id
        lx.grantOrigins(imported.id, listOf(MEDIA_ORIGIN))
        runBlocking {
            withTimeout(10_000L) {
                lx.sources.first { rows -> rows.any { it.id == imported.id && it.capabilities["wy"] == listOf(token) } }
            }
        }
        return imported.id
    }

    private fun mp3XingFixture(): ByteArray = ByteArray(32_109).also { bytes ->
        val frameLength = 417
        repeat(bytes.size / frameLength) { frame ->
            val offset = frame * frameLength
            bytes[offset] = 0xff.toByte()
            bytes[offset + 1] = 0xfb.toByte()
            bytes[offset + 2] = 0x90.toByte()
            bytes[offset + 3] = 0
        }
        "Xing".toByteArray().copyInto(bytes, 36)
        bytes[43] = 1 // Xing flags: frame count is present.
        val frameCount = 77 // 77 MPEG-1 Layer III frames at 44.1 kHz are about 2.01 seconds.
        for (index in 0..3) bytes[44 + index] = ((frameCount ushr (24 - index * 8)) and 0xff).toByte()
    }

    private companion object {
        const val MEDIA_ORIGIN = "https://download-quality.example"
        const val FLAC_FIXTURE = "/third-party-download-playback-e2e.flac"
    }
}
