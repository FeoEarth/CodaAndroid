// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import coil3.memory.MemoryCache
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w320dp-h720dp-port-notnight-mdpi")
class FeaturedArtworkTest : CodaSettingsComposeFixture() {
    private fun album(): Bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.GREEN)
        val canvas = Canvas(this)
        canvas.drawRect(100f, 0f, 300f, 100f, Paint().apply { color = Color.RED })
        canvas.drawRect(100f, 100f, 300f, 200f, Paint().apply { color = Color.BLUE })
    }

    @Test fun centerCropIsSharpThenFadesIntoOneCachedBlurredVerticalReflection() {
        val cache = MemoryCache.Builder().maxSizeBytes(1_000_000).build()
        val source = album()
        val image = FeaturedArtwork.prepare(source, cache)
        assertSame(source, image.cover)
        assertSame(image.reflection, FeaturedArtwork.prepare(source, cache).reflection)
        val result = Bitmap.createBitmap(250, 334, Bitmap.Config.ARGB_8888)
        FeaturedArtworkPainter(image, 250f).draw(Canvas(result), 334f)
        assertEquals(Color.RED, result.getPixel(12, 120))
        assertEquals(Color.BLUE, result.getPixel(12, 130))
        for (y in 191..333) assertTrue("Alpha seam at $y", Color.alpha(result.getPixel(125, y)) >= 254)
        assertTrue(Color.blue(result.getPixel(125, 250)) > 225)
        assertTrue(Color.blue(result.getPixel(125, 290)) in 90..220)
        assertTrue(Color.red(result.getPixel(125, 330)) > 225)
    }

    @Test fun offlineArtIsSharedAndClearedWhenAStableCardChangesToAMissingCover() {
        val url = "https://img.invalid/album"
        val bytes = ByteArrayOutputStream().apply { album().compress(Bitmap.CompressFormat.PNG, 100, this) }
        assertNotNull(OfflineMetadataStore.obtain(RuntimeEnvironment.getApplication()).saveArtwork(url, bytes.toByteArray()))
        var cover by mutableStateOf<String?>(url)
        val frames = mutableListOf<FeaturedArtwork?>()
        var opens = 0
        var plays = 0
        render(wide = false, content = {
            val scope = rememberCoroutineScope()
            val loader = remember(scope) { FeaturedArtworkLoader(scope) }
            val first = loader.image(cover)
            val second = loader.image(cover)
            SideEffect { frames += first }
            Column {
                FeaturedCard(MusicProvider.QQ, "每日推荐", "专属推荐", "歌手", cover, loader, { opens++ }, { plays++ })
                if (first != null && second != null && first.cover === second.cover && first.reflection === second.reflection) Text("shared")
                if (cover == null && first == null && second == null) Text("fallback")
            }
        }) {
            assertEquals(334f, awaitLabel("shared").boundsInRoot.top, 1f)
            val card = nodes().first { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { "每日推荐" in it }
            }
            assertEquals(250f, card.boundsInRoot.width, 1f)
            val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            draw(Canvas(frame))
            assertEquals(Color.RED, frame.getPixel(72, 72))
            card.press()
            assertEquals(1, opens)
            assertEquals(0, plays)
            assertTrue(card.config[SemanticsActions.CustomActions].single().action())
            assertEquals(1, plays)
            assertEquals(1, opens)
            val original = checkNotNull(frames.last())
            cover = null
            assertEquals(334f, awaitLabel("fallback").boundsInRoot.top, 1f)
            draw(Canvas(frame))
            assertNotEquals(Color.RED, frame.getPixel(72, 72))
            frames.clear()
            cover = url
            awaitLabel("shared")
            assertSame(original.cover, frames.first()?.cover)
            assertSame(original.reflection, frames.first()?.reflection)
        }
    }
}
