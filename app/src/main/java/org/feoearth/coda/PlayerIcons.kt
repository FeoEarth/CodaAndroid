package org.feoearth.coda

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

// Compact transport and player controls drawn on the same 24-unit grid.
internal object PlayerIcons {
    val Play = glyph("Play", "M6,3 Q5,2.6 5,4 L5,20 Q5,21.4 6.3,20.7 L20,12.9 Q21.4,12 20,11.1 Z")
    val Next = glyph("Next", "M2,5 L12,11.3 V5.6 Q12,4.4 13.3,5.2 L23,11.4 Q24,12 23,12.7 L13.3,18.9 Q12,19.6 12,18.4 V12.7 L2,19 Q1,19.6 1,18.3 V5.7 Q1,4.4 2,5 Z")
    val Previous = glyph("Previous", "M22,5 L12,11.3 V5.6 Q12,4.4 10.7,5.2 L1,11.4 Q0,12 1,12.7 L10.7,18.9 Q12,19.6 12,18.4 V12.7 L22,19 Q23,19.6 23,18.3 V5.7 Q23,4.4 22,5 Z")
    val AutoMix = outlined("AutoMix", "M3 9v6 M7 5v14 M11 8v8 M15 4v16 M19 9v6 M22 11v2")
    val Shuffle = glyph("Shuffle", "M16,3 L22,7 L16,11 V8 H15 Q13.8,8 12.6,9.8 L8.5,16.1 Q6.8,19 3,19 H2 V17 H3 Q5.6,17 7,14.9 L11,8.7 Q12.7,6 15,6 H16 Z M2,6 H3 Q6.5,6 8.2,8.7 L9.3,10.3 L8,12.2 L6.5,9.8 Q5.3,8 3,8 H2 Z M13,14.5 Q14,16.9 16,17 V14 L22,18 L16,22 V19 Q13.1,19 11.7,16.5 Z")
    val Repeat = glyph("Repeat", "M16,2 L21,6 L16,10 V7 H7 Q4,7 4,10 V13 H2 V10 Q2,5 7,5 H16 Z M8,22 L3,18 L8,14 V17 H17 Q20,17 20,14 V11 H22 V14 Q22,19 17,19 H8 Z")
    @get:Composable
    val Note: ImageVector get() = ImageVector.vectorResource(R.drawable.ic_coda_music)
    val Lyrics = glyph("Lyrics", "M4,3 H20 Q22,3 22,5 V16 Q22,18 20,18 H12 L7,22 V18 H4 Q2,18 2,16 V5 Q2,3 4,3 Z M5,5 V15.8 H9 V18 L11.4,15.8 H19.8 V5 Z M7,8 H11 L9,12 H7.4 L8.3,10 H7 Z M13,8 H17 L15,12 H13.4 L14.3,10 H13 Z")
    // Timing controls use the same 24-unit paths as Coda's LyricsTiming assets.
    val TimingEarlier = outlined("Delay lyrics", "m12 19-7-7 7-7 M19 12H5")
    val TimingReset = outlined("Reset lyrics", "M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8 M3 3v5h5")
    val TimingLater = outlined("Advance lyrics", "M5 12h14 m-7-7 7 7-7 7")
    val AlbumList = outlined("Album", "M3 5h11 M3 10h9 M3 15h6 M17 17V5l4 2 M17 17a3 3 0 1 1-6 0 3 3 0 0 1 6 0")
    // Lucide languages and letters from Coda's iPad lyric controls.
    val Translation = outlined("Lyrics translation", "m5 8 6 6 m-7 0 6-6 2-3 M2 5h12 M7 2h1 m14 20-5-10-5 10 M14 18h6")
    val Romanization = outlined("Romanization",
        "M15 8H9 M21 15.354a4 4 0 1 0 0 5.292 " +
            "M3 18h4a2 2 0 0 1 0 4H3.5a.5 .5 0 0 1-.5-.5v-7a.5 .5 0 0 1 .5-.5H6a2 2 0 0 1 0 4 " +
            "m2-8 3.453-7.648a.6 .6 0 0 1 1.094 0L16 10")
    val Comments = glyph("Comments", "M4,3 H20 Q22,3 22,5 V16 Q22,18 20,18 H10 L4,22 V18 Q2,18 2,16 V5 Q2,3 4,3 Z M4,5 V16 H6 V18.3 L9.4,16 H20 V5 Z M7,9 H9 V11 H7 Z M11,9 H13 V11 H11 Z M15,9 H17 V11 H15 Z")
    val CommentLike = outlined("Like comment",
        "M7 10v12 M15 5.9l-1 4.1h5.8a2 2 0 0 1 1.9 2.6l-2.3 7.9a2 2 0 0 1-1.9 1.5H4a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2h2.8a2 2 0 0 0 1.8-1.1L12 2a3.1 3.1 0 0 1 3 3.9Z")
    val CommentLiked = glyph("Liked comment",
        "M7,22 H4 Q2,22 2,20 V12 Q2,10 4,10 H7 Z M9,10 L12,3 Q12.4,2 13.2,2 C15.2,2 16,4 15.5,6 L14.5,10 H20 Q22,10 21.6,12.4 L19.4,20.5 Q19,22 17.4,22 H9 Z")
    val SendComment = outlined("Send comment", "M12 21V3 M5 10l7-7 7 7")
    val CancelReply = glyph("Cancel reply", "M12,2 a10,10 0 1 1 0,20 a10,10 0 1 1 0,-20 Z " +
        "M7.3,8.6 L10.7,12 7.3,15.4 8.6,16.7 12,13.3 15.4,16.7 16.7,15.4 13.3,12 16.7,8.6 15.4,7.3 12,10.7 8.6,7.3 Z")
    val PlaylistAdd = outlined("Add to playlist", "M4 6h15 M4 11h10 M4 16h7 M18 12v8 M14 16h8")
    val More = glyph("More", "M3,12 a2,2 0,1 0,4 0 a2,2 0,1 0,-4 0 M10,12 a2,2 0,1 0,4 0 a2,2 0,1 0,-4 0 M17,12 a2,2 0,1 0,4 0 a2,2 0,1 0,-4 0")
    val Cloud = glyph("Cloud", "M6.7,19 C3.6,19 1.4,17 1.4,14.1 C1.4,11.4 3.3,9.4 5.8,9.1 C6.4,6.1 8.7,4.1 11.8,4.1 C15.4,4.1 17.9,6.8 18.2,9.8 C21,10 22.6,11.9 22.6,14.5 C22.6,17.1 20.5,19 17.7,19 Z")
    val OutputPlatform = outlined("Playback platform", "M20 7v5h-5 M4 17v-5h5 M6 7a7.5 7.5 0 0 1 12.5 0L20 12 M4 12l1.5 5A7.5 7.5 0 0 0 18 17")
    val SourceSliders = outlined("Source options", "M3 5h5m4 0h9 M3 12h11m4 0h3 M3 19h3m4 0h11 M8 3v4 M14 10v4 M6 17v4")
    val Artist = outlined("Artist", "M9 4a3 3 0 0 1 6 0v7a3 3 0 0 1-6 0z M6 10v1a6 6 0 0 0 12 0v-1 M12 17v4 M9 21h6")
    val CopyLink = outlined("Link", "M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71 M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71")
    val Share = outlined("Share song", "M12 14V2 M8 6l4-4 4 4 M7 9H5a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-8a2 2 0 0 0-2-2h-2")
    val Clock = glyph("Clock",
        "M12,2 a10,10 0 1 1 0,20 a10,10 0 1 1 0,-20 " +
            "M11,12.8 L15.9,15.7 L16.9,14 L13,11.7 V6 H11 Z")
    val Disclaimer = outlined("Disclaimer",
        "M12 2.5C14.8 4.1 17.5 4.9 20.5 5.3v6.2c0 4.6-2.7 7.8-8.5 10-5.8-2.2-8.5-5.4-8.5-10V5.3C6.5 4.9 9.2 4.1 12 2.5Z M12 7.5v5 M12 16h.01")
    val AddAccount = outlined("Add account",
        "M20.2 9A8.7 8.7 0 1 0 13 20.6 M11.5 7.3a2.7 2.7 0 1 0 .01 5.4 2.7 2.7 0 0 0-.01-5.4Z M6 17.8c.9-1.9 2.8-3.1 5.5-3.1 1 0 1.8.1 2.4.4 M19 12.5v8 M15 16.5h8")
    // The profile menu uses the original Lucide podium and folder-down paths.
    val PlayRanking = outlined("Play ranking",
        "M12 6V2h-1 M9 15a1 1 0 0 0-1-1H4a1 1 0 0 0-1 1v5a1 1 0 0 0 1 1h16a1 1 0 0 0 1-1v-3a1 1 0 0 0-1-1h-4a1 1 0 0 0-1 1 M9 21V11a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v10")
    private const val FolderPath = "M20 20a2 2 0 0 0 2-2V8a2 2 0 0 0-2-2h-7.9a2 2 0 0 1-1.69-.9L9.6 3.9A2 2 0 0 0 7.93 3H4a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2Z"
    val Downloads = outlined("Downloads", "$FolderPath M12 10v6 M15 13l-3 3-3-3")
    val Folder = outlined("Folder", FolderPath)
    val Volume = glyph("Volume", "M2,9 H6 L12,4 V20 L6,15 H2 Z M15,7 Q21,12 15,17 L14,15.5 Q18.5,12 14,8.5 Z M17,4 Q26,12 17,20 L16,18.5 Q23,12 16,5.5 Z")
    val Star = star(filled = false)
    val StarFilled = star(filled = true)

    private fun star(filled: Boolean) = ImageVector.Builder(
        if (filled) "Star filled" else "Star", 24.dp, 24.dp, 24f, 24f,
    ).apply {
        val ink = SolidColor(Color.Black)
        addPath(PathParser().parsePathString("M12,2.8 L14.9,8.7 L21.4,9.6 L16.7,14.2 L17.8,20.7 L12,17.7 L6.2,20.7 L7.3,14.2 L2.6,9.6 L9.1,8.7 Z").toNodes(),
            fill = ink.takeIf { filled }, stroke = ink, strokeLineWidth = 1.8f, strokeLineJoin = StrokeJoin.Round)
    }.build()

    private fun glyph(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(PathParser().parsePathString(path).toNodes(), fill = SolidColor(Color.Black))
    }.build()

    private fun outlined(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(PathParser().parsePathString(path).toNodes(), stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f, strokeLineJoin = StrokeJoin.Round, strokeLineCap = StrokeCap.Round)
    }.build()
}
