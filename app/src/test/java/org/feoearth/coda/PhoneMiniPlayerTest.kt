// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = CodaApplication::class, sdk = [35], qualifiers = "zh-rCN-w320dp-h720dp-port-mdpi")
class PhoneMiniPlayerTest : CodaSettingsComposeFixture() {
    @Test fun emptyRestoreAndClearDoNotMovePhoneTabs() = exercise(false)

    @Test
    @Config(qualifiers = "zh-rCN-w900dp-h720dp-land-mdpi")
    fun landscapeKeepsItsCenterSlotWhileIdle() = exercise(true)

    private fun exercise(landscape: Boolean) {
        lateinit var motion: PlayerSharedMotion
        lateinit var current: MutableState<Track?>
        lateinit var fm: MutableState<Boolean>
        lateinit var shared: PlayerSharedLayout
        var opens = 0
        render(landscape, content = {
            val host = LocalActivity.current as ComponentActivity
            val model = remember(host) {
                val instance = ViewModelProvider(host, ViewModelProvider.AndroidViewModelFactory(host.application))[CodaModel::class.java]
                val field = instance.javaClass.getDeclaredField("current\$delegate").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                current = field.get(instance) as MutableState<Track?>
                val fmField = instance.javaClass.getDeclaredField("personalFmPlaying\$delegate").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                fm = fmField.get(instance) as MutableState<Boolean>
                instance
            }
            val scope = rememberCoroutineScope()
            motion = remember { PlayerSharedMotion(scope, false) }
            val window = LocalWindowInfo.current.containerSize
            shared = remember(window) { PlayerSharedLayout(motion, false, true,
                if (landscape) PlayerMotionStyle.PhoneLandscape else PlayerMotionStyle.PhonePortrait, window) }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                if (landscape) LandscapeChromeBar(model, WindowInsets(0), null, shared, { opens++ }, {},
                    compact = true, modifier = Modifier.width(568.dp))
                else PhoneDock(model, WindowInsets(0), PhoneTab.Home, {}, {}, { opens++ }, shared)
            }
        }) {
            val title = awaitLabel("未在播放") { motion.dock != null }
            val before = requireNotNull(motion.dock)
            if (landscape) assertTrue(before.bounds.width >= 226f)
            val tabs = if (landscape) null else awaitLabel("音乐库").boundsInRoot
            fun expandAction() = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == "打开正在播放" }
            fun disabled() = nodes().count { SemanticsProperties.Disabled in it.config }
            assertNull(expandAction())
            assertTrue(disabled() >= 3)
            assertTrue(shared.elements.dock.isEmpty())
            val center = title.boundsInRoot.center
            val down = SystemClock.uptimeMillis()
            fun send(action: Int, shift: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, center.x, center.y - shift, 0)
                try { dispatchTouchEvent(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, 0f)
            send(MotionEvent.ACTION_MOVE, 80f)
            send(MotionEvent.ACTION_UP, 120f)
            assertEquals(0, opens)
            assertFalse(motion.showPlayer)
            current.value = Track("local:restore", "已恢复", "歌手", duration = 200000L)
            awaitLabel("已恢复")
            assertEquals(before, motion.dock)
            assertEquals(0, disabled())
            assertFalse(motion.showPlayer)
            fun previousDisabled() = nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("上一首") == true &&
                    SemanticsProperties.Disabled in it.config
            }
            fm.value = true
            awaitLabel("已恢复") { previousDisabled() }
            assertEquals(1, disabled())
            fm.value = false
            awaitLabel("已恢复") { disabled() == 0 }
            requireNotNull(expandAction()).press()
            assertEquals(1, opens)
            current.value = null
            awaitLabel("未在播放")
            assertNull(expandAction())
            assertTrue(disabled() >= 3)
            assertEquals(before, motion.dock)
            assertEquals(tabs, nodes().firstOrNull { "音乐库" in it.labels }?.boundsInRoot)
        }
    }
}
