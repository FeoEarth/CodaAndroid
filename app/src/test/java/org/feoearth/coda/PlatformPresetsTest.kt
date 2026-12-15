// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformPresetsTest {
    @Test fun identifiersAndTranslatedNamesShareOneVectorPerPlatform() {
        val names = mapOf(
            "netease" to "网易云", "qq" to "ＱＱ 音乐", "kugou" to "酷狗音樂",
            "qishui" to "汽水", "bodian" to "波點音樂", "spotify" to "Spotify",
            "apple-music" to "蘋果音樂", "youtube_music" to "YT Music", "tidal" to "TIDAL",
            "deezer" to "Deezer", "soundcloud" to "Sound Cloud", "joox" to "JOOX",
            "linemusic" to "LINE 音乐", "amazonmusic" to "Amazon Music", "pandora" to "Pandora Radio",
        )
        val vectors = names.map { (id, name) ->
            val preset = requireNotNull(PlatformPresets.resolve(id)) { id }
            assertSame(preset, PlatformPresets.resolve("other", "org.example.$id"))
            val localized = requireNotNull(PlatformPresets.resolve("other", names = listOf("试听", name)))
            for (background in listOf(Color.White, Color.Black, Color(0xff828282))) {
                val ink = readablePlatformTint(preset.brand, background).luminance() + .05f
                val paper = background.luminance() + .05f
                assertTrue("$id on $background", maxOf(ink, paper) >= 3f * minOf(ink, paper))
            }
            val vector = preset.vector
            assertSame(vector, localized.vector)
            assertEquals(24.dp, vector.defaultWidth)
            assertEquals(24.dp, vector.defaultHeight)
            assertTrue(vector.root.size > 0)
            for (index in 0 until vector.root.size) {
                assertTrue((vector.root[index] as VectorPath).pathData.isNotEmpty())
            }
            vector
        }
        assertEquals(15, vectors.toSet().size)
    }

    @Test fun exactPackageAliasesAndLocalizedNamesCannotLeakToLookalikes() {
        for ((identifier, name) in mapOf("com.apple.android.music" to "applemusic",
            "com.amazon.mp3" to "amazonmusic", "com.soundcloud.android" to "soundcloud",
            "com.luna.music" to "qishui", "deezer.android.app" to "deezer")) {
            assertSame(PlatformPresets.resolve(name), PlatformPresets.resolve(identifier))
            assertNull(PlatformPresets.resolve("example.$identifier"))
        }
        assertSame(PlatformPresets.resolve("spotify"), PlatformPresets.resolve("ＳＰＯＴＩＦＹ．ＰＬＵＧＩＮ"))
        assertSame(PlatformPresets.resolve("amazonmusic"), PlatformPresets.resolve("custom", names = listOf("Amazon 音樂")))
    }

    @Test fun sourceIdentityOutranksSharedPackageAndPartialMatchesAreIgnored() {
        val apple = requireNotNull(PlatformPresets.resolve("applemusic"))
        assertSame(apple, PlatformPresets.resolve("com.apple.music", "org.example.spotify", listOf("QQ")))
        assertSame(apple, PlatformPresets.resolve("other", "org.example.spotify", listOf("Apple Music")))
        assertSame(apple, PlatformPresets.resolve("other", "org.example.apple-music.plugin"))
        assertNull(PlatformPresets.resolve("not-spotify", "com.qq.example", listOf("Spotify Radio", "网易云盘")))
        assertNull(PlatformPresets.resolve("music", "com.example.music", listOf("Line", "Apple", "Amazon")))
    }
}
