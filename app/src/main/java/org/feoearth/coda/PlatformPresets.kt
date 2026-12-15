// SPDX-License-Identifier: AGPL-3.0-or-later
// The first five marks follow Coda 0.1.7 PlatformMark.swift on its 24-point grid.
package org.feoearth.coda

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import java.text.Normalizer

internal class PlatformPreset(val brand: Color, draw: () -> ImageVector) {
    val vector: ImageVector by lazy(draw)
}

internal object PlatformPresets {
    private const val disc = "M12,1.5A10.5,10.5 0 1 1 12,22.5A10.5,10.5 0 1 1 12,1.5Z "

    private fun key(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase().filterNot { it.isWhitespace() || it == '-' || it == '_' || it == '.' }

    private val aliases = buildMap<String, PlatformPreset> {
        fun register(brand: Color, vararg names: String, draw: () -> ImageVector) {
            val preset = PlatformPreset(brand, draw)
            for (name in names) check(put(key(name), preset) == null) { "Duplicate platform alias $name" }
        }

        register(Color(0xffE53535), "netease", "neteasemusic", "neteasecloudmusic", "cloudmusic", "网易云", "网易云音乐", "網易雲", "網易雲音樂") {
            mark("Netease", outline = "M17.7,2.7 C17.05,2.05,16.6,1.73,15.75,1.73 C14.1,1.73,13.15,3.05,13.63,4.82 L15.2,10.4 C15.4,11.2,15.5,11.7,15.5,12.32 C15.5,14.2,14.03,15.75,12.15,15.75 C10.17,15.75,8.66,14.25,8.66,12.32 C8.66,9.25,11.05,6.95,14.3,6.95 C18.1,6.95,20.9,9.8,20.9,13.45 C20.9,18.15,16.95,21.77,12.1,21.77 C6.9,21.77,2.7,17.65,2.7,12.48 C2.7,8.45,5.1,4.9,8.58,3.68")
        }
        register(Color(0xff18B779), "qq", "qqmusic", "qq音乐", "qq音樂", "tencentmusic", "腾讯音乐", "騰訊音樂") {
            mark("QQ", "M15.94,4.77 C15.41,6.85,13.86,8.52,11.77,9.56 L14.84,14.74 C15.13,15.23,15.26,15.74,15.26,16.32 C15.26,18.12,13.58,19.5,11.49,19.5 C9.49,19.5,8.02,18.21,8.02,16.42 C8.02,14.62,9.59,13.24,11.59,13.24 C11.89,13.24,12.11,13.3,12.48,13.38 L8.77,7.23 C8.41,6.81,8.58,6.3,9.21,6.3 C11.93,6.3,14.06,5.79,15.64,4.56 C15.78,4.44,15.99,4.58,15.94,4.77 Z", ring = true)
        }
        register(Color(0xff168AFF), "kugou", "kugoumusic", "酷狗", "酷狗音乐", "酷狗音樂") {
            mark("Kugou", "M10,10.73 L13.45,7.27 L15.94,7.27 L11.72,11.59 L15.29,15.99 L15.19,16.13 L12.91,16.13 L9.89,12.46 L9.46,16.13 L7.4,16.13 L8.27,7.27 L10.43,7.27 Z", ring = true)
        }
        register(Color(0xff07D6C1), "qishui", "qishuimusic", "汽水", "汽水音乐", "汽水音樂") {
            mark("Qishui", "M18.91,2.66 L20.14,7.11 L15.97,7.11 L17.9,14.34 L21.3,14.34 L13.78,16.82 L17.86,16.82 C17.4,19.45,14.95,21.34,11.95,21.34 C8.78,21.34,6.04,18.82,6.04,15.94 L2.7,15.94 L10.56,13.46 L6.3,13.46 C7.2,11.06,9.44,9.52,11.88,9.52 L10.06,2.66 Z")
        }
        register(Color(0xff05C995), "bodian", "bodianmusic", "波点", "波点音乐", "波點", "波點音樂") {
            mark("Bodian", "M10.3,12.75 L14.75,15.05 C15.2,15.3,15.15,15.85,14.7,16 L10.3,17.6 C9.9,17.75,9.5,17.5,9.5,17.05 L9.5,13.25 C9.5,12.75,9.9,12.5,10.3,12.75 Z", outline = "M10.42,5.19 L10.42,9.05 L15.1,10.18 C17.3,10.8,18.56,12.3,18.56,14.32 L18.56,17.9 C18.56,20.5,16.5,22.1,13.7,21.7 L8.06,20.46 C6.4,19.98,5.44,18.44,5.44,16.48 L5.44,5.19 C5.44,3.3,6.35,2.2,7.9,2.2 C9.35,2.2,10.42,3.45,10.42,5.19 Z")
        }
        register(Color(0xff1ED760), "spotify", "spotifymusic", "spotify音乐", "spotify音樂", "声田", "聲田", "スポティファイ") {
            mark("Spotify", disc +
                "M5.1,8.1 C9,6.7 15.1,6.9 19,9.2 C20.3,10 19.1,11.9 17.9,11.2 " +
                "C14.6,9.2 9.2,9.1 5.8,10.3 C4.4,10.8 3.7,8.6 5.1,8.1Z " +
                "M6.2,11.8 C10.2,10.5 14.5,11 17.6,12.9 C18.7,13.6 17.7,15.2 16.6,14.5 " +
                "C14,12.9 10.2,12.5 6.8,13.6 C5.6,14 5,12.2 6.2,11.8Z " +
                "M7.1,15.2 C10.4,14.4 13.6,14.5 16.3,16.2 C17.2,16.8 16.4,18.1 15.5,17.6 " +
                "C13.2,16.2 10.6,15.9 7.5,16.8 C6.5,17.1 6.1,15.5 7.1,15.2Z")
        }
        register(Color(0xffFA324E), "applemusic", "apple音乐", "apple音樂", "苹果音乐", "蘋果音樂", "アップルミュージック") {
            mark("AppleMusic", "M7,1.5H17Q22.5,1.5 22.5,7V17Q22.5,22.5 17,22.5H7Q1.5,22.5 1.5,17V7Q1.5,1.5 7,1.5Z " +
                "M8.6,7Q8.6,6.2 9.4,6L17.3,4.4Q18.2,4.2 18.2,5.1V15.1 " +
                "C18.2,18.9 12.6,19.4 12.6,16.5Q12.6,15 14.6,14.6L16.6,14.2V8L10.2,9.3V16.8 " +
                "C10.2,20.5 4.6,21 4.6,18.1Q4.6,16.6 6.6,16.2L8.6,15.8Z")
        }
        register(Color(0xffFF0033), "youtubemusic", "ytmusic", "ytm", "youtube音乐", "youtube音樂", "ユーチューブミュージック") {
            mark("YouTubeMusic", disc +
                "M12,4.7A7.3,7.3 0 1 1 12,19.3A7.3,7.3 0 1 1 12,4.7Z " +
                "M12,6.1A5.9,5.9 0 1 1 12,17.9A5.9,5.9 0 1 1 12,6.1Z M10.2,8.6V15.4L15.7,12Z")
        }
        register(Color(0xff000000), "tidal", "tidalmusic", "潮汐音乐", "潮汐音樂") {
            mark("Tidal", "M1.2,8.4L4.8,4.8L8.4,8.4L4.8,12Z M8.4,8.4L12,4.8L15.6,8.4L12,12Z " +
                "M15.6,8.4L19.2,4.8L22.8,8.4L19.2,12Z M8.4,15.6L12,12L15.6,15.6L12,19.2Z")
        }
        register(Color(0xffA238FF), "deezer", "deezermusic") {
            mark("Deezer", outline = "M2.4,8.4V12 M5.6,5.6V15.2 M8.8,5.1V17.9 M12,7.6V20 " +
                "M15.2,5.1V17.9 M18.4,5.6V15.2 M21.6,8.4V12", width = 2.25f)
        }
        register(Color(0xffFF5500), "soundcloud", "声音云", "聲音雲", "サウンドクラウド") {
            mark("SoundCloud", "M11.1,6.3C15.1,4.1 19.6,6.8 19.6,11.2C24.3,11.3 24.2,18.3 19.5,18.3H12 " +
                "Q11.1,18.3 11.1,17.4Z", outline = "M1.8,13V16 M4.1,11.4V17.3 M6.4,8.8V17.5 M8.7,8V17.5", width = 1.6f)
        }
        register(Color(0xff00BE58), "joox", "jooxmusic") {
            mark("JOOX", disc + "M5.2,10.7A6.9,6.9 0 0 1 12,5.1V7A5,5 0 0 0 7.1,11Z " +
                "M14,6.7L16.7,6V14C16.7,19.8 7.7,20.7 6.5,14.1L9.2,13.5C9.8,16.7 14,16.4 14,13.8Z")
        }
        register(Color(0xff06C755), "linemusic", "라인뮤직", "line音乐", "line音樂", "ラインミュージック") {
            mark("LineMusic", disc + "M10.9,5.8Q10.9,5.1 11.6,5.4L17.8,8V11.1L13.4,9.2V15.4 " +
                "C13.4,19.3 6.5,20.1 6.5,16Q6.5,13.3 10.9,13.1Z")
        }
        register(Color(0xff00A8E1), "amazonmusic", "amazon音乐", "amazon音樂", "亚马逊音乐", "亞馬遜音樂", "アマゾンミュージック") {
            mark("AmazonMusic", "M6.4,6.5C7.1,1.7 17.1,1.2 17.1,6.3V12L18.2,13.6L15.7,15.5L14.1,13.8 " +
                "C10.9,17 5.9,15.7 5.9,12C5.9,8.6 9,7.6 13.6,7.4V6.6C13.6,4.6 10.2,4.5 9.8,7Z " +
                "M13.6,9.5C10.8,9.5 9.5,10.1 9.5,11.8C9.5,14.1 13.6,13.5 13.6,10.6Z " +
                "M16.7,16.8Q19.9,15 22.3,16.4Q22.4,19.1 19.6,21L20.1,17.3Z",
                outline = "M2.7,17.1Q10.4,23.5 18.1,18.6", width = 1.8f)
        }
        register(Color(0xff224BFF), "pandora", "pandoramusic", "pandoraradio", "潘多拉音乐", "潘朵拉音樂") {
            mark("Pandora", "M4.5,2H13.3C23.4,2 23.4,16.5 13.3,16.5H10.7V21Q10.7,22 9.7,22H4.5Z")
        }
    }

    // Package ids whose last component alone does not identify the product.
    private val packageIds = mapOf(
        "com.apple.android.music" to "applemusic",
        "com.amazon.mp3" to "amazonmusic",
        "com.kugou.android" to "kugou",
        "com.luna.music" to "qishui",
        "com.soundcloud.android" to "soundcloud",
        "deezer.android.app" to "deezer",
        "jp.linecorp.linemusic.android" to "linemusic",
    )

    fun resolve(sourceId: String, pluginId: String? = null, names: Collection<String> = emptyList()): PlatformPreset? =
        identifier(sourceId) ?: names.firstNotNullOfOrNull { aliases[key(it)] } ?: pluginId?.let(::identifier)

    // Restrict namespaced ids to whole trailing components. A vendor prefix alone is ambiguous.
    private fun identifier(id: String): PlatformPreset? {
        aliases[id]?.let { return it }
        val normalized = Normalizer.normalize(id, Normalizer.Form.NFKC)
            .trim().lowercase().removeSuffix(".plugin")
        packageIds[normalized]?.let { return aliases.getValue(it) }
        val tail = normalized.substringAfterLast('.')
        val prefix = normalized.substringBeforeLast('.', "").substringAfterLast('.')
        return aliases[key(prefix + tail)] ?: aliases[key(tail)]
    }

    private fun mark(
        name: String,
        fill: String? = null,
        outline: String? = null,
        ring: Boolean = false,
        width: Float = 2f,
    ): ImageVector {
        val ink = SolidColor(Color.Black)
        return ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            if (fill != null) addPath(PathParser().parsePathString(fill).toNodes(), fill = ink,
                pathFillType = PathFillType.EvenOdd)
            if (outline != null) addPath(PathParser().parsePathString(outline).toNodes(), stroke = ink,
                strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
            if (ring) addPath(PlatformGlyph.ring, stroke = ink, strokeLineWidth = 1.8f)
        }.build()
    }
}
