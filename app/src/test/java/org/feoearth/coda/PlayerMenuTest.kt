// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w360dp-h800dp-port-mdpi")
class PlayerMenuTest : CodaSettingsComposeFixture() {
    @Test fun timingUpdatesInAnOpenMenuWhenLineSyncedLyricsArrive() {
        var document by mutableStateOf<LyricDocument?>(LyricDocument(plain = "文本"))
        var offset by mutableLongStateOf(0L)
        var open by mutableStateOf(false)
        render(false, content = {
            Box {
                Text("更多", Modifier.clickable { open = true })
                CodaMenu(open, { open = false }, "更多", playerMenu = true) {
                    LyricTimingControls(document, open, { offset }) { offset = it }
                }
            }
        }) {
            withOverlay("更多") { menu ->
                assertTrue(SemanticsProperties.Disabled in menu().first { "-0.2s" in it.labels }.config)
                document = LyricDocument(lines = listOf(LyricLine(0L, "首行")))
                val earlier = menu().first { "-0.2s" in it.labels }
                assertFalse(SemanticsProperties.Disabled in earlier.config)
                repeat(3) { earlier.press() }
                assertEquals(-600L, offset)
                assertTrue(menu().any { "当前偏移 -0.6 秒" in it.labels })
                menu().first { "+0.2s" in it.labels }.press()
                assertEquals(-400L, offset)
                menu().first { "还原" in it.labels }.press()
                assertEquals(0L, offset)
                assertTrue(open)
                offset = 14_900L // Existing 0.1 s preferences remain valid.
                menu().first { "+0.2s" in it.labels }.press()
                assertEquals(15_000L, offset)
                assertTrue(SemanticsProperties.Disabled in menu().first { "+0.2s" in it.labels }.config)
            }
        }
    }

    @Test fun playerMenuIsBoundedAndItsRootKeepsItsScrollWhenReturning() {
        var open by mutableStateOf(false)
        var section by mutableStateOf(false)
        render(false, content = {
            Box {
                Text("更多", Modifier.clickable { open = true })
                CodaMenu(open, { open = false }, "播放器", playerMenu = true, contentKey = section) {
                    if (section) CodaMenuItem("返回") { section = false }
                    else repeat(20) { i -> CodaMenuItem("操作 $i") { section = true } }
                }
            }
        }) {
            withOverlay("更多") { menu ->
                val first = menu().first { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                assertEquals(236, first.size.width)
                assertTrue(first.size.height in 112..440)
                assertTrue(first.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 176f))
                val after = menu()
                val before = after.firstNotNullOf { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }.value()
                assertTrue(before > 0f)
                after.first { "操作 5" in it.labels }.press()
                menu().first { "返回" in it.labels }.press()
                val restored = menu().firstNotNullOf { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }
                assertEquals(before, restored.value(), 1f)
            }
        }
    }

    @Test fun capIsMeasuredInsideSafeInsetsAndKeepsTheAnchoredEdgeAcrossSections() {
        val viewport = IntRect(4, 32, 356, 750)
        val anchor = IntRect(298, 560, 342, 604)
        fun place(height: Int, above: Boolean? = null) =
            placeCodaMenu(anchor, viewport, IntSize(252, height), Alignment.End, LayoutDirection.Ltr,
                shadow = 8, minHeight = 112, preferAbove = true, previousSide = above, playerMenu = true)
        val main = place(900)
        val shorter = place(134, main.opensAbove)
        val ratio = (main.heightLimit - 16).toFloat() / viewport.height
        assertTrue(ratio in .50f.. .55f)
        assertTrue(main.opensAbove && shorter.opensAbove)
        assertEquals(anchor.top, main.offset.y + main.heightLimit)
        assertEquals(anchor.top, shorter.offset.y + 134)
        assertEquals(anchor.right - 252, main.offset.x)
        assertEquals(main.offset.x, shorter.offset.x)
        val narrow = placeCodaMenu(IntRect(4, 92, 44, 136), IntRect(4, 32, 222, 294),
            IntSize(330, 580), Alignment.End, LayoutDirection.Rtl, 8, 112, true, playerMenu = true)
        assertFalse(narrow.opensAbove)
        assertEquals(218, narrow.widthLimit)
        assertEquals(4, narrow.offset.x)
        assertEquals(136, narrow.offset.y)
        assertTrue(narrow.offset.y + narrow.heightLimit <= 294)
    }
}
