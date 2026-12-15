// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.VectorPath
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w320dp-h720dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlatformMarksTest : CodaSettingsComposeFixture() {
    @Test fun pathsOverrideBrandsButPluginLettersRemainFallbacksRegardlessOfCacheOrder() {
        val custom = MusicProvider.of("demo")
        val letter = PlatformMarks.resolve(custom, "S", "Demo")
        assertEquals(2, letter.root.size)
        assertTrue((letter.root[0] as VectorPath).pathData.isNotEmpty())
        val source = MusicProvider.of("spotify")
        val spotify = requireNotNull(PlatformPresets.resolve("spotify")).vector
        assertSame(spotify, PlatformMarks.resolve(source, "S", "Spotify"))
        assertSame(spotify, PlatformMarks.resolve(source, " A ", "Spotify"))
        assertSame(spotify, PlatformMarks.resolve(custom, "S", "Spotify"))
        assertSame(spotify, PlatformMarks.resolve(source, "0 0 m 1 1 l", "Spotify"))
        assertSame(letter, PlatformMarks.resolve(custom, "S", "Demo"))
        assertNotSame(letter, PlatformMarks.resolve(custom, "A", "Demo"))
        val path = "12 2 m 22 22 l 2 22 l h"
        assertSame(PlatformGlyph.parse(path), PlatformMarks.resolve(source, path, "Spotify"))
        assertSame(PlatformMarks.resolve(MusicProvider.QQ, null, "QQ"), PlatformMarks.resolve(MusicProvider.QQ, "Q", "QQ"))
    }

    @Test fun installedAssetBelongsToTheReviewedPackageAndVersion() {
        val manifest = PluginManifest.parse(org.json.JSONObject("""
            {"coda":1,"id":"demo","name":"Demo","version":"1","main":"index.js","assets":"images",
             "sources":[{"id":"custom","name":"Spotify","requires":["search@1"],"mark":{"glyph":"S","image":"logo.png"}}]}
        """))
        val record = PluginRecord(manifest, "a".repeat(64), null, "local", null, true, false, emptyMap(), PluginGrants())
        val declaration = manifest.sources.single()
        val style = sourceStyle(record, declaration)
        assertSame(PlatformPresets.resolve("spotify"), style.preset)
        assertEquals(PlatformMarkAsset("demo", record.digest, "logo.png", "images"), style.asset)
        assertNotEquals(style.asset, sourceStyle(record.copy(digest = "b".repeat(64)), declaration).asset)
        assertNull(sourceStyle(record.copy(approved = false), declaration).asset)
        assertNull(sourceStyle(record, declaration.copy(id = "different")).asset)
    }

    @Test fun declaredPathUsesSwiftCoordinatesAndInvalidInputFallsBackToShortName() {
        val source = MusicProvider.of("new-provider")
        fun icon(glyph: String?) = PlatformMarks.resolve(source, glyph, "试听")
        val shape = icon("12 2 m 22 22 l 2 22 l h")
        assertEquals(listOf(PathNode.MoveTo(12f, 2f), PathNode.LineTo(22f, 22f),
            PathNode.LineTo(2f, 22f), PathNode.Close), (shape.root[0] as VectorPath).pathData)
        val fallback = icon(null)
        assertSame(fallback, icon("试"))
        assertSame(fallback, icon("1 1 m NaN 0 l"))
        assertSame(fallback, icon("1 1 m 2 3 4 c"))
        assertSame(fallback, icon("not a path"))
        assertSame(fallback, icon("\uD800"))
        assertSame(fallback, icon(" "))
        assertNotNull(PlatformMarks.resolve(source, null, "\uD800"))
    }

    @Test fun onlyVisibleBoundedSwiftPathsAreAccepted() {
        val curves = requireNotNull(PlatformGlyph.parse("1 1 m 10 2 20 10 q 18 12 15 16 1 19 c h\n4 4 m 4 8 l 8 8 l h"))
        val nodes = (curves.root[0] as VectorPath).pathData
        assertTrue(nodes[1] is PathNode.QuadTo && nodes[2] is PathNode.CurveTo)
        for (bad in listOf("2 2 m 4 4 l", "44 44 m 60 56 l 42 70 l h", "1 1 m 2 1 l 3 4 l h 1",
            "0 0 m 0 2 l 1e30 0 l h", "0 0 m 2 0 l 0 2 l h h", "1 1 m " + "1 1 l ".repeat(515),
            "1 1 m 6 1 l 6 7 l h ".repeat(70), "1".repeat(8193))) assertNull(PlatformGlyph.parse(bad))
        assertSame(PlatformGlyph.parse("é"), PlatformGlyph.initial("équipe"))
        assertNotNull(PlatformGlyph.parse("e\u0301"))
    }

    @Test fun packagedMarksAreLocalBoundedAndSupportTintableMasks() {
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            val directory = root.resolve("icons").apply { mkdir() }
            val logo = directory.resolve("logo.png")
            val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            fun save() = logo.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            save()
            assertNull(PlatformMarkImages.decode(root, "logo.png", "icons"))
            bitmap.setPixels(IntArray(128 * 128) { 0xffffffff.toInt() }, 0, 128, 0, 0, 128, 128)
            save()
            root.resolve("logo.png").writeText("a corrupt root image must not hide a valid assets image")
            assertTrue(requireNotNull(PlatformMarkImages.decode(root, "logo.png", "icons")).tintable)
            bitmap.setPixels(IntArray(128 * 128) { 0xff00ff00.toInt() }, 0, 128, 128, 128, 128, 128)
            save()
            assertFalse(requireNotNull(PlatformMarkImages.decode(root, "icons/logo.png", null)).tintable)
            assertNull(PlatformMarkImages.decode(directory, "../icons/logo.png", null))
            assertNull(PlatformMarkImages.decode(root, "https://example.org/logo.png", null))
            logo.writeBytes(ByteArray(1_048_577))
            assertNull(PlatformMarkImages.decode(root, "icons/logo.png", null))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun smallIconsHaveVisibleInkInBothThemesAndShareTheLocalFallback() {
        val provider = MusicProvider.of("demo")
        val spotify = MusicProvider.of("spotify")
        val styles = mapOf("demo" to PlatformStyle("Demo", "S", null),
            "spotify" to PlatformStyle("Spotify", "S", null))
        render(wide = false, content = {
            CompositionLocalProvider(LocalPlatformStyles provides styles) {
                Column {
                    for (theme in listOf(CodaDay, CodaNight)) Row(Modifier.background(theme.surface)) {
                        for (source in listOf(provider, MusicProvider.QQ, MusicProvider.of("local"), null, spotify)) {
                            Icon(PlatformMarks[source], null, Modifier.size(16.dp), tint = theme.onSurface)
                        }
                    }
                    Text("icons-ready")
                }
            }
        }) {
            awaitLabel("icons-ready")
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                draw(Canvas(bitmap))
                for ((row, theme) in listOf(CodaDay, CodaNight).withIndex()) {
                    fun pixels(col: Int) = List(256) { bitmap.getPixel(16 * col + it % 16, 16 * row + it / 16) }
                    for (i in 0..4) assertTrue(pixels(i).count { it != theme.surface.toArgb() } in 30..225)
                    assertEquals(pixels(2), pixels(3))
                    assertNotEquals(pixels(0), pixels(2))
                    assertNotEquals(pixels(0), pixels(4))
                }
            } finally { bitmap.recycle() }
        }
    }
}
