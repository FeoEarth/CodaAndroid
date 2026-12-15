// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SettingsNavigationTest : CodaSettingsComposeFixture() {
    private fun label(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    @Test @Config(sdk = [26, 35], qualifiers = "w320dp-h720dp-port-mdpi")
    fun compactLargeTypeLinksAreSeparateAndOnlyTheMasterSwitchAffectsTheRoot() {
        val prefs = Library(RuntimeEnvironment.getApplication()).preferences
        prefs.edit().putBoolean(MIX_ENABLED, false).apply()
        var opened: SettingsPage? = null
        val push: (SettingsPage) -> Unit = { opened = it }
        render(false, content = {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.55f)) {
                SettingsHome(Modifier, 16.dp, 0.dp, { SettingsHeading("账号管理") }, push) {
                    SyncLink(true, true, push)
                }
            }
        }) {
            val mix = awaitLabel("AutoMix")
            assertTrue("已关闭" in mix.labels)
            val idle = changeBatches
            prefs.edit().putInt(MIX_BARS, 8).putBoolean(MIX_NORMALIZE, true).apply()
            shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
            assertEquals(idle, changeBatches)
            prefs.edit().putBoolean(MIX_ENABLED, true).apply()
            awaitLabel("AutoMix") { nodes().any { "AutoMix" in it.labels && "已开启" in it.labels } }.press()
            assertEquals(SettingsPage.AutoMix, opened)
            scrollTo(2)
            awaitLabel(label(R.string.network_sources)).press()
            assertEquals(SettingsPage.Sources, opened)
            awaitLabel(label(R.string.network_plugins)).press()
            assertEquals(SettingsPage.Plugins, opened)
            scrollTo(3)
            val sync = awaitLabel(label(R.string.device_sync_title))
            assertTrue(label(R.string.device_sync_on) in sync.labels)
            assertTrue(sync.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(label(R.string.device_sync_attention)))
            sync.press()
            assertEquals(SettingsPage.Sync, opened)
            scrollTo(4)
            awaitLabel(label(R.string.network_title)).press()
            assertEquals(SettingsPage.Network, opened)
            awaitLabel("关于").press()
            assertEquals(SettingsPage.About, opened)
            assertFalse(nodes().any { "睡眠定时" in it.labels || "自动过渡" in it.labels })
        }
    }

    @Test @Config(sdk = [26, 35], qualifiers = "w900dp-h720dp-land-mdpi")
    fun widePageReturnsToScrolledFormAndDoesNotRecomposeInactiveDestinations() {
        val current = mutableStateOf(SettingsPage.Overview)
        val push: (SettingsPage) -> Unit = { current.value = it }
        var detailChanges by mutableIntStateOf(0)
        var detailCompositions = 0
        var closed = false
        render(true, content = {
            CompositionLocalProvider(LocalReducedMotion provides (android.os.Build.VERSION.SDK_INT == 26)) {
                SettingsNavigator(current, SettingsPage.Overview, true, rememberSaveableStateHolder(), true, { closed = true }) {
                    page, modifier, inset ->
                    when (page) {
                        SettingsPage.Overview -> SettingsHome(modifier, inset, 0.dp, {
                            androidx.compose.foundation.layout.Spacer(Modifier.height(680.dp))
                        }, push) { SyncLink(false, false, push) }
                        SettingsPage.About -> SettingsList(modifier, inset, 0.dp) {
                            item {
                                SideEffect { detailCompositions++ }
                                SettingsLine("版本 $detailChanges", kind = SettingsRowKind.Page) { push(SettingsPage.Licenses) }
                            }
                        }
                        else -> SettingsLine("许可内容")
                    }
                }
            }
        }) {
            awaitLabel("设置")
            scrollTo(4)
            val link = awaitLabel("关于")
            val y = link.boundsInRoot.top
            assertEquals(0, detailCompositions)
            link.press()
            awaitLabel("版本 0").press()
            awaitLabel("许可内容")
            fun up(title: String) {
                shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
                nodes().first { label(R.string.network_back_page, title) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.press()
            }
            up("关于")
            awaitLabel("版本 0")
            up("设置")
            awaitLabel("日志与诊断")
            assertEquals(y, awaitLabel("关于").boundsInRoot.top, 1f)
            shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
            val previous = detailCompositions
            detailChanges++
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            assertEquals(previous, detailCompositions)
            assertFalse(closed)
        }
    }

    @Test @Config(sdk = [26, 35], qualifiers = "w320dp-h720dp-port-mdpi")
    fun phoneBackPopsOneLevelAndDoneDismissesTheWholeSheet() {
        var showing by mutableStateOf(false)
        val current = mutableStateOf(SettingsPage.Overview)
        render(false, content = {
            SettingsLine("打开", action = { showing = true })
            if (showing) CompositionLocalProvider(LocalReducedMotion provides true) {
                SettingsNavigator(current, SettingsPage.Overview, false, rememberSaveableStateHolder(), true, { showing = false }) {
                    page, _, _ ->
                    if (page == SettingsPage.Overview) SettingsLine("进入插件") { current.value = SettingsPage.Plugins }
                    else SettingsLine("已安装")
                }
            }
        }) {
            withOverlay("打开") { sheet ->
                sheet().first { "进入插件" in it.labels }.press()
                assertTrue(sheet().any { "已安装" in it.labels })
                sheet().first { label(R.string.network_back_page, "设置") in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.press()
                assertEquals(SettingsPage.Overview, current.value)
                sheet().first { "进入插件" in it.labels }.press()
                sheet().first { label(R.string.network_done) in it.labels }.press()
                assertFalse(showing)
            }
        }
    }

    @Test @Config(sdk = [35], qualifiers = "w320dp-h720dp-port-notnight-mdpi")
    fun explicitAppearanceSurvivesRecreationAndCanFollowSystemAgain() {
        val prefs = Library(RuntimeEnvironment.getApplication()).preferences
        var dark = false
        render(false, content = {
            val choice = LocalAppAppearance.current
            dark = MaterialTheme.colorScheme.isDarkAppearance()
            SettingsLine(choice.selection.title, action = { choice.select(AppAppearance.Dark) })
        }) {
            awaitLabel("跟随系统").press()
            awaitLabel("深色")
            assertTrue(dark)
            assertEquals(AppAppearance.Dark, AppearanceChoice(prefs).selection)
            AppearanceChoice(prefs).select(AppAppearance.System)
            awaitLabel("跟随系统")
            assertFalse(dark)
        }
    }
}

class SettingsPaneTest {
    @Test fun chooseUnobstructedAreaInActualDetailCoordinates() {
        val book = SettingsHinge(IntRect(495, 0, 505, 900), vertical = true)
        val detail = IntRect(302, 20, 980, 850)
        assertEquals(IntRect(505, 20, 980, 850), book.pane(detail))
        val rightPane = IntRect(515, 20, 980, 850)
        assertEquals(rightPane, book.pane(rightPane))
        val flatHinge = SettingsHinge(IntRect(0, 450, 1000, 450), vertical = false)
        assertEquals(IntRect(302, 20, 980, 450), flatHinge.pane(detail))
        assertEquals(IntRect(0, 450, 900, 1000), flatHinge.pane(IntRect(0, 0, 900, 1000)))
    }
}
