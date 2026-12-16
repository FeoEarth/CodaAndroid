// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN")
class PhoneParityTest : CodaSettingsComposeFixture() {
    @Config(sdk = [26, 35])
    @Test fun sortingIsNumericStableAndIndependentOfSongIdentifiers() {
        val first = Track("z", "Song 10", "Alice", "Blue")
        val second = Track("a", "Song 2", "Dan", "Brown")
        val third = Track("c", "Song 2", "Bob", "Amber")
        val songs = listOf(first, second, third, second)
        assertSame(songs, filterSongs(SongOrder.Original.sort(songs), " "))
        assertEquals(listOf(second, third, second, first), SongOrder.Title.sort(songs))
        assertEquals(listOf(third, first, second, second), SongOrder.Album.sort(songs))
        assertEquals(listOf(first, third, second, second), SongOrder.Artist.sort(songs))
        assertEquals(listOf(second, third, second), filterSongs(SongOrder.Reverse.sort(songs), "  sONG 2"))
        assertEquals(listOf(second, second), filterSongs(songs, "dan"))
        assertEquals(listOf(first), filterSongs(songs, "BLUE"))
        assertEquals("默认顺序", org.robolectric.RuntimeEnvironment.getApplication().getString(SongOrder.Original.titleRes))
        assertEquals("倒序", org.robolectric.RuntimeEnvironment.getApplication().getString(SongOrder.Reverse.titleRes))
        assertSame(songs, SongOrder.Newest.sort(songs))
        assertSame(songs, SongOrder.Oldest.sort(songs, listOf(1L)))
        val times = listOf(20L, 30L, 20L, 25L)
        assertEquals(listOf(second, second, first, third), SongOrder.Newest.sort(songs, times))
        assertEquals(listOf(first, third, second, second), SongOrder.Oldest.sort(songs, times))
    }

    @Test fun effectiveQueueSectionsRetainDuplicatesAndRejectStalePlayNext() {
        val repeated = Track("same", "歌曲", "歌手")
        val slots = listOf("c", "a", "e", "b", "d").map { QueueSlot(it, repeated) }
        val queue = PlaybackQueue(7, slots, "e")
        assertEquals(listOf("c", "a"), queue.section(true).slots.map { it.id })
        assertEquals(listOf("b", "d"), queue.section(false).slots.map { it.id })
        val move = requireNotNull(queue.section(false).move(1, 0))
        assertEquals(4 to 3, queue.indicesFor(move))
        for (id in listOf("a", "d")) {
            val next = requireNotNull(queue.nextMove(id))
            val (from, to) = requireNotNull(queue.indicesFor(next))
            val order = slots.moving(from, to).map { it.id }
            assertEquals(id, order[order.indexOf("e") + 1])
            assertNull(queue.updated(slots, "b").indicesFor(next))
        }
        assertNull(queue.nextMove("e"))
        assertNull(queue.nextMove("b"))
        assertEquals(slots, queue.copy(currentId = null).section(false).slots)
        assertTrue(queue.copy(currentId = "d").section(false).slots.isEmpty())
    }

    @Test fun recommendationsUseNewSeedsAndExcludeLikedOrDuplicateResults() {
        fun song(i: Int) = Track("source:$i", "Song $i", "Artist")
        val liked = LikedLibrary.from((1..40).map(::song) + song(1))
        assertEquals(40, liked.ids.size)
        assertEquals(12, liked.candidates.size)
        val chosen = liked.seeds(emptySet()).map { it.id }.toSet()
        assertEquals(3, chosen.size)
        assertTrue(liked.seeds(chosen).none { it.id in chosen })
        val groups = listOf(listOf(song(2), song(43), song(45)), listOf(song(42), song(43), song(44)))
        assertEquals(listOf(42, 43, 45, 44).map(::song), interleave(groups, liked.ids))
        PhonePage.entries.filter { it.isSongRecommendation }.forEach {
            val dest = PhoneDestination(PhoneTab.Home, page = it)
            assertEquals(CoverFlowPage.Songs(dest), coverFlowPageFor(dest))
        }
    }

    @Test fun nestedImeOnlyConsumesObscuredSpaceAndAccountButtonsKeepTheirWidth() {
        assertEquals(0, imeOverlap(900, 600, 48, 48, 8, 400))
        assertEquals(0, imeOverlap(900, 600, 280, 48, 8, 400))
        assertEquals(58, imeOverlap(900, 600, 350, 48, 8, 400))
        assertEquals(400, imeOverlap(900, 600, 850, 48, 8, 400))
        for (width in listOf(240f, 280f, 304f, 344f, 392f, 580f)) {
            for (depth in 0..2) for (scale in listOf(1f, 1.5f, 2f)) {
                val layout = phoneAccountLayout(width, depth, scale)
                if (!layout.separate) assertTrue(layout.avatar + depth * layout.step + 16 + 4 * 48 + 3 * 8 <= width + .01f)
                assertTrue(layout.avatar in 1f..100f)
            }
        }
        assertTrue(phoneAccountLayout(280f, 2, 1f).separate)
        assertFalse(phoneAccountLayout(392f, 2, 1f).separate)
    }

    @Test fun searchRemainsLegibleAcrossThemesAndTiers() {
        for (tier in GlassTier.entries) for (press in listOf(0f, .5f, 1f)) {
            val optics = GlassRole.Search.optics(44f, tier, press)
            assertEquals(0f, optics.amount, 0f)
            assertEquals(0f, optics.height, 0f)
            assertEquals(0f, optics.blur, 0f)
            assertFalse(optics.disperse)
        }
        for (scheme in listOf(CodaNight, CodaDay)) for (opaque in listOf(true, false)) {
            val fill = searchFieldFill(scheme, opaque)
            assertEquals(opaque, fill.alpha == 1f)
            val covers = if (scheme.isDarkAppearance()) listOf(0xff34182a, 0xff243346)
                else listOf(0xfff5eddd, 0xffd9e7f9)
            for (base in covers.map { androidx.compose.ui.graphics.Color(it) } + scheme.background) {
                val background = fill.compositeOver(base)
                val back = .05f + background.luminance()
                for (alpha in listOf(.74f, 1f)) {
                    val front = .05f + scheme.onSurface.copy(alpha).compositeOver(background).luminance()
                    assertTrue(maxOf(front, back) / minOf(front, back) >= 4.5f)
                }
            }
        }
    }

    @Test fun focusTypingAndCancelKeepTheSameSearchBoundsWithoutGlassSampling() {
        var text by mutableStateOf("")
        var recording: GlassRecording? = null
        render(false, content = {
            TestGlassScene(GlassTier.Full) {
                recording = inlineGlassScene?.recording
                Column {
                    SearchField(text, { text = it }, "在歌单中搜索", {}, cancellable = true)
                    Text("列表")
                }
            }
        }) {
            val listTop = awaitLabel("列表").boundsInRoot.top
            fun editor() = nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
            val before = editor().boundsInRoot
            editor().press()
            awaitLabel("取消")
            assertEquals(before, editor().boundsInRoot)
            assertTrue(editor().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Song")))
            awaitLabel("取消") { text == "Song" }.press()
            assertEquals(listTop, awaitLabel("列表") { text.isEmpty() }.boundsInRoot.top, 0f)
            assertEquals(before, editor().boundsInRoot)
            assertFalse(requireNotNull(recording).hasConsumers)
        }
    }

    @Test fun largeEditsKeepCommittedRowsAndIndependentScrollStates() {
        val input = (1..2000).map { Track("id$it", "Track $it", "Artist") }
        lateinit var list: SongListView
        var blankFrame = false
        render(false, content = {
            list = rememberSongList(input, emptyList(), loading = false)
            SideEffect { if (list.tracks.isEmpty()) blankFrame = true }
            Text("Rows ${list.tracks.size}")
        }) {
            awaitLabel("Rows 2000")
            val full = list.viewport
            list.search("Track 19")
            awaitLabel("Rows 111") { !list.updating }
            val filtered = list.viewport
            assertNotSame(full, filtered)
            list.search("Track 199")
            awaitLabel("Rows 11") { !list.updating && list.tracks.size == 11 }
            assertSame(filtered, list.viewport)
            list.sort(SongOrder.Title)
            awaitLabel("Rows 11") { list.order == SongOrder.Title && !list.updating }
            list.search("")
            awaitLabel("Rows 2000")
            assertSame(full, list.viewport)
            assertFalse(blankFrame)
        }
    }

    @Test fun largeFilteredListsReuseTheSameSortedOrder() {
        val input = (10_000 downTo 1).map { Track("id$it", "Track $it", "Artist ${it % 50}") }
        lateinit var ordered: List<Track>
        val sort = measureNanoTime { ordered = SongOrder.Title.sort(input) }
        assertEquals("Track 1", ordered.first().title)
        assertEquals("Track 10000", ordered.last().title)
        val searches = (1..9).map { number ->
            measureNanoTime { assertEquals(200, filterSongs(ordered, "artist 4$number").size) }
        }.sorted()
        println("10k tracks, sort ${sort / 1000} us, median filter ${searches[4] / 1000} us")
    }
}
