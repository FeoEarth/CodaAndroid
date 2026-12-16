// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = CodaApplication::class, sdk = [35], qualifiers = "zh-rCN-w320dp-h720dp-port-mdpi")
class PhoneDetailComposeTest : CodaSettingsComposeFixture() {
    @Composable private fun model(): CodaModel {
        val host = LocalActivity.current as ComponentActivity
        return remember(host) {
            // The default factory can retain a different test's Application in a reused Robolectric sandbox.
            val factory = ViewModelProvider.AndroidViewModelFactory(host.application)
            ViewModelProvider(host, factory)[CodaModel::class.java]
        }
    }

    @Test fun retrySearchCancelAndEmptyFeedbackInTheRealRecommendationPanel() {
        val content = listOf(Track("1", "第一首", "Alice"), Track("2", "第二首", "Bob"))
        var state by mutableStateOf(DiscoveryState(error = "加载失败"))
        render(false, content = {
            CodaMenuHost(Modifier.fillMaxSize()) {
                RecommendedSongs(model(), MusicProvider.of("test"), "新歌速递", "推荐", state, 0.dp,
                    Modifier.fillMaxSize(), "test", {}, { state = DiscoveryState(tracks = content) })
            }
        }) {
            awaitLabel("加载失败，重试").press()
            awaitLabel("2 首歌曲")
            val editor = nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
            editor.press()
            fun enter(query: String) {
                val action = nodes().firstNotNullOf { it.config.getOrNull(SemanticsActions.SetText)?.action }
                assertTrue(action(AnnotatedString(query)))
            }
            enter("bob")
            awaitLabel("找到 1 首匹配歌曲")
            awaitLabel("第二首")
            enter("absent")
            awaitLabel("没有匹配的歌曲")
            awaitLabel("取消").press()
            awaitLabel("第一首")
            assertFalse(nodes().any { node -> node.labels.any { "首匹配歌曲" in it } })
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chineseRootTitlesShareAnOrigin() = verifyNavigation("推荐", "探索", "音乐库", "未在播放", "上一首")

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h720dp-port-mdpi")
    fun englishNavigationIncludesAccessibleControls() =
        verifyNavigation("Home", "Explore", "Library", "Not Playing", "Previous Track")

    private fun verifyNavigation(home: String, explore: String, library: String, idle: String, previous: String) {
        render(false, content = { CodaScreen(model(), null, {}) }) {
            awaitLabel(idle)
            fun heading(label: String) = nodes().firstOrNull {
                label in it.labels && SemanticsProperties.Heading in it.config
            }
            fun origin(label: String): androidx.compose.ui.geometry.Offset {
                awaitLabel(label) { heading(label) != null }
                // The heading can already have semantics while its tab is still sliding in.
                shadowOf(android.os.Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
                awaitLabel(label) { heading(label) != null }
                return requireNotNull(heading(label)).boundsInRoot.topLeft
            }
            assertTrue(nodes().any { previous in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() })
            val start = origin(home)
            assertEquals(androidx.compose.ui.geometry.Offset(20f, 32f), start)
            awaitLabel(explore).press()
            assertEquals(start, origin(explore))
            awaitLabel(library).press()
            assertEquals(start, origin(library))
            // A wrapped Downloads label would increase the height of the 48 dp shortcut.
            assertEquals(48f, awaitLabel(context.getString(R.string.nav_downloads)).boundsInRoot.height, 1f)
            awaitLabel(context.getString(R.string.nav_recents)).press()
            awaitLabel(context.getString(R.string.nav_recent_search))
            val prompt = context.getString(R.string.nav_recent_empty)
            awaitLabel(prompt)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val empty = awaitLabel(prompt).boundsInRoot
            assertTrue(empty.width > 0 && empty.height > 0)
            assertTrue(empty.bottom < awaitLabel(idle).boundsInRoot.top)
        }
    }

    private fun cloud(source: String, name: String): ScriptCloudState {
        val state = ScriptCloudState(MusicProvider.of(source), 1)
        val page = ScriptCloudPage(listOf(
            ScriptCloudItem(1, name, Track("$source:1", name, "Artist", sourceId = source)),
            ScriptCloudItem(2, "$source.flac", null),
        ), null, null)
        val field = state.javaClass.getDeclaredField("page\$delegate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(state) as MutableState<ScriptCloudPage?>).value = page
        return state
    }

    @Test fun cancelledCloudDeletionCannotReachThePlugin() {
        val source = cloud("alpha", "First")
        val item = requireNotNull(source.page).files.first()
        source.requestDelete(1, item)
        assertNull(source.deleting)
        source.requestDelete(0, item)
        assertSame(item, source.deleting)
        source.cancelDelete()
        runBlocking { source.confirmDelete(item) }
        // The synthetic provider has no write capability. Any attempted delete would fail.
        assertFalse(source.failed)
        assertFalse(source.busy)
        source.requestDelete(0, item)
        runBlocking { source.reload() }
        assertNull(source.deleting)
        assertTrue(source.failed)
    }

    @Test fun cloudSearchKeepsFileRowsOutOfThePlayableCount() {
        var sources by mutableStateOf(listOf(cloud("alpha", "First"), cloud("beta", "Second")))
        render(false, content = {
            CodaMenuHost(Modifier.fillMaxSize()) { CloudFiles(sources.associateBy { it.provider }, model(), 0.dp) }
        }) {
            fun search(query: String) {
                val setText = nodes().firstNotNullOf { it.config.getOrNull(SemanticsActions.SetText)?.action }
                assertTrue(setText(AnnotatedString(query)))
            }
            awaitLabel("2 首歌曲")
            fun titles() = nodes().sortedBy { it.boundsInRoot.top }
                .flatMap { it.labels }.filter { it == "First" || it == "Second" }
            awaitLabel("Second") { titles() == listOf("First", "Second") }
            sources = sources.reversed()
            awaitLabel("First") { titles() == listOf("Second", "First") }
            search("second")
            awaitLabel("1 首歌曲")
            awaitLabel("Second")
            assertFalse(nodes().any { "First" in it.labels })
            search("alpha.flac")
            awaitLabel("0 首歌曲")
            awaitLabel("alpha.flac · 未匹配")
            awaitLabel("取消").press()
            awaitLabel("2 首歌曲")
        }
    }

    @Test fun localJournalOpensWithoutAnyAccountsOrPlugin() {
        val journal = CodaApplication.instance.listening
        runBlocking {
            journal.clear()
            val revision = journal.revision.value
            journal.record(ListeningEvent("play", Track("local:1", "本机曲目", "歌手"), System.currentTimeMillis(),
                120_000, 180_000), journal.generation)
            withTimeout(10_000) { journal.revision.first { it > revision } }
        }
        render(false, content = {
            CodaMenuHost(Modifier.fillMaxSize()) { ListeningReportPage(model(), 0.dp) {} }
        }) {
            awaitLabel(context.getString(R.string.lr_title))
            awaitLabel(context.getString(R.string.lr_device))
            awaitLabel(context.getString(R.string.lr_generate))
            scrollTo(4)
            awaitLabel(context.getString(R.string.lr_top_songs))
            awaitLabel("本机曲目")
        }
    }

    @Test fun imeResizeLeavesHeadingAndDockAtTheirOriginalCoordinates() {
        var window = 0
        render(false, content = {
            window = LocalWindowInfo.current.containerSize.height
            Column(Modifier.fillMaxSize()) {
                Text("标题")
                Column(Modifier.fillMaxWidth().weight(1f).avoidImeOverlap(), verticalArrangement = Arrangement.Bottom) {
                    Text("输入框")
                }
                Text("底部播放器")
            }
        }) {
            val heading = awaitLabel("标题").boundsInRoot
            val dock = awaitLabel("底部播放器").boundsInRoot
            val editor = awaitLabel("输入框").boundsInRoot
            fun dispatch(height: Int) {
                val type = WindowInsetsCompat.Type.ime()
                val insets = WindowInsetsCompat.Builder().setInsets(type, Insets.of(0, 0, 0, height))
                    .setVisible(type, height > 0).build()
                ViewCompat.dispatchApplyWindowInsets(getChildAt(0), insets)
                repeat(3) { awaitLabel("输入框") }
                assertEquals(heading, awaitLabel("标题").boundsInRoot)
                assertEquals(dock, awaitLabel("底部播放器").boundsInRoot)
            }
            repeat(3) {
                dispatch(320)
                val raised = awaitLabel("输入框").boundsInRoot
                assertTrue("window=$window, before=$editor, after=$raised", raised.bottom < editor.bottom)
                dispatch(0)
                assertEquals(editor, awaitLabel("输入框").boundsInRoot)
            }
        }
    }
}
