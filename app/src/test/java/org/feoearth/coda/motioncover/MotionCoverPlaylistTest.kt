// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 1e8deb62 AppleMusicWebCatalog.swift and MotionCoverTests.swift.
package org.feoearth.coda

import org.feoearth.coda.MotionCoverPlaylist.Decoder
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.Assume.assumeNotNull
import java.io.File

class MotionCoverPlaylistTest {
    private val base = "https://mvod.test/a/master.m3u8".toHttpUrl()

    private fun stream(name: String, width: Int, bandwidth: Int, codec: String = "hvc1.2", range: String = "SDR") =
        "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=$bandwidth,_AVG-BANDWIDTH=$bandwidth,BANDWIDTH=${bandwidth + 1}," +
            "VIDEO-RANGE=$range,CODECS=\"$codec,mp4a.40.2\",RESOLUTION=${width}x${width * 4 / 3}\n$name"

    private val master = listOf(
        "#EXTM3U",
        stream("small", 830, 2_500_000),
        stream("right", 1078, 4_700_000),
        stream("h264", 1080, 4_800_000, "avc1.64"),
        stream("heavy", 1080, 8_300_000),
        stream("hdr", 1080, 4_900_000, range = "PQ"),
        stream("huge", 2048, 4_900_000),
    ).joinToString("\n")

    @Test fun picksAPhoneSizedRendition() {
        assertEquals(base.resolve("right"), MotionCoverPlaylist.select(master, base, false) { Decoder.HARDWARE })
        assertEquals(base.resolve("h264"), MotionCoverPlaylist.select(master, base, false) { if (it.hevc) Decoder.SOFTWARE else Decoder.HARDWARE })
        assertEquals(base.resolve("small"), MotionCoverPlaylist.select(master, base, true) { Decoder.HARDWARE })
        assertNull(MotionCoverPlaylist.select(master, base, false) { Decoder.NONE })
        assertNull(MotionCoverPlaylist.select("#EXTM3U", base, false) { Decoder.HARDWARE })
    }

    @Test fun prefersHardwareAndLimitsSoftwareToSmallAvc() {
        val choices = master + "\n" + stream("fallback", 664, 2_196_196, "avc1.64001f") +
            "\n" + stream("hardware", 486, 1_441_000, "avc1.64001f")
        assertNull(MotionCoverPlaylist.select(master, base, false) { Decoder.SOFTWARE })
        assertEquals(base.resolve("fallback"), MotionCoverPlaylist.select(choices, base, false) { Decoder.SOFTWARE })
        assertEquals(base.resolve("hardware"), MotionCoverPlaylist.select(choices, base, false) {
            if (it.width == 486) Decoder.HARDWARE else Decoder.SOFTWARE
        })
        assertEquals(false, MotionCoverPlaylist.legacyHardware("OMX.google.hevc.decoder"))
        assertEquals(false, MotionCoverPlaylist.legacyHardware("OMX.SEC.avc.sw.dec"))
        assertEquals(false, MotionCoverPlaylist.legacyHardware("c2.android.avc.decoder"))
        assertEquals(true, MotionCoverPlaylist.legacyHardware("OMX.qcom.video.decoder.avc"))
    }

    @Test fun capsAverageBandwidthOrPeakWhenAverageMissing() {
        val apple = "#EXTM3U\n" + stream("apple", 1078, 4_750_868, "avc1.640028")
            .replace("BANDWIDTH=4750869", "BANDWIDTH=5114353")
        assertEquals(base.resolve("apple"), MotionCoverPlaylist.select(apple, base, false) { Decoder.HARDWARE })
        val peakOnly = apple.replace("AVERAGE-BANDWIDTH=4750868,", "")
        assertNull(MotionCoverPlaylist.select(peakOnly, base, false) { Decoder.HARDWARE })
        assertEquals(base.resolve("apple"), MotionCoverPlaylist.select(
            peakOnly.replace("5114353", "4418271"), base, false
        ) { Decoder.HARDWARE })
    }

    @Test fun rejectsInvalidVariants() {
        for (address in listOf("http://mvod.test/a", "https://a:b@mvod.test/a", "//mvod.test:444/a", "#comment")) {
            val playlist = "#EXTM3U\n" + stream(address, 1080, 3_000_000)
            assertNull(MotionCoverPlaylist.select(playlist, base, false) { Decoder.HARDWARE })
        }
    }

    private val media = """
        #EXTM3U
        #EXT-X-MAP:URI="v.mp4",BYTERANGE="870@0"
        #EXTINF:3.7,
        #EXT-X-BYTERANGE:100@870
        v.mp4
        #EXTINF:3.7,
        #EXT-X-BYTERANGE:30@970
        v.mp4
        #EXT-X-ENDLIST
    """.trimIndent()

    @Test fun readsTheFileBehindTheRanges() {
        val expected = MotionCoverPlaylist.MediaFile(base.resolve("v.mp4")!!, 1000)
        assertEquals(expected, MotionCoverPlaylist.mediaFile(media, base))
        assertEquals(expected, MotionCoverPlaylist.mediaFile(media.replace("@970", ""), base))
        val signed = "v.mp4?a=b,c=d"
        assertEquals(expected.copy(url = base.resolve(signed)!!),
            MotionCoverPlaylist.mediaFile(media.replace("v.mp4", signed), base))
    }

    @Test fun rejectsBrokenRangesAndUnsupportedPlaylists() {
        for (range in listOf("30@990", "30@969", "0", "-1", "4@@970", "30@", "31457280", Long.MAX_VALUE.toString())) {
            assertNull(range, MotionCoverPlaylist.mediaFile(media.replace("30@970", range), base))
        }
        for (playlist in listOf(
            media.replace("870@0", "870@1"),
            media.replaceFirst("v.mp4", "other.mp4"),
            media.replace("30@970\nv.mp4", "30@970"),
            media.replace("30@970", "30@970\n#EXT-X-BYTERANGE:30"),
            media.substringBefore("#EXT-X-ENDLIST"),
            media.replaceFirst("#EXTINF", "#EXT-X-KEY:METHOD=AES-128\n#EXTINF"),
            media.substringBefore("#EXTINF") + "#EXT-X-ENDLIST",
        )) assertNull(playlist, MotionCoverPlaylist.mediaFile(playlist, base))
    }

    @Test fun readsAppleFixturesWhenAvailable() {
        val directory = System.getenv("CODA_APPLE_FIXTURES")
        assumeNotNull(directory)
        val masterText = File(directory, "master.m3u8").readText()
        val variant = requireNotNull(MotionCoverPlaylist.select(masterText, base, false) { Decoder.HARDWARE })
        val mediaText = File(directory, "variant.m3u8").readText()
        val file = requireNotNull(MotionCoverPlaylist.mediaFile(mediaText, variant))
        assertEquals(File(directory, "video.mp4").length(), file.length)
    }
}
