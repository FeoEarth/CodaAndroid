// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowViewRootImpl
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = CodaApplication::class, sdk = [35], qualifiers = "zh-rCN-w900dp-h720dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvRemoteCursorTest : CodaSettingsComposeFixture() {
    private val environment = TvEnvironment(active = true, horizontalOverscan = 20.dp, verticalOverscan = 14.dp)

    private fun View.focusWindow() {
        // Robolectric does not automatically grant window focus to a new activity or dialog.
        Shadow.extract<ShadowViewRootImpl>(rootView.parent).callWindowFocusChanged(true)
        shadowOf(Looper.getMainLooper()).idleFor(64, TimeUnit.MILLISECONDS)
        assertTrue(rootView.hasWindowFocus())
    }

    private fun ComposeView.settle() {
        repeat(8) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            (getChildAt(0) as RootForTest).measureAndLayoutForTest()
        }
    }

    @Test fun pointerToDpadOnTouchDevicePreservesClickableFocusAndRecoversFromBlur() {
        val arbiter = TvInputArbiter()
        val start = FocusRequester()
        lateinit var manager: FocusManager
        val touch = object : InputModeManager {
            override val inputMode = InputMode.Touch
            override fun requestInputMode(inputMode: InputMode) = false
        }
        var clicks = 0
        var pauses = 0
        render(true, content = {
            manager = LocalFocusManager.current
            CompositionLocalProvider(LocalInputModeManager provides touch, LocalTvEnvironment provides environment) {
                CompositionLocalProvider(LocalInputModeManager provides rememberTvInputMode()) {
                    Column(Modifier.fillMaxSize().observeTvInput(arbiter).tvRecoverFocus()) {
                        repeat(5) { index ->
                            val anchor = if (index == 2) Modifier.focusRequester(start) else Modifier
                            Text("行$index", Modifier.fillMaxWidth().weight(1f).then(anchor)
                                .tvControlOutline().clickable { clicks++ })
                        }
                    }
                    LaunchedEffect(Unit) { withFrameNanos { }; start.requestFocus() }
                }
            }
        }) {
            fun selected() = nodes().single { it.config.getOrNull(SemanticsProperties.Focused) == true }.labels.single()
            fun pointer(action: String) = TvRemoteCursor.handle(rootView, "phone", TvPointerEvent(action)) { pauses++ }
            fun down() {
                dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
                dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN))
                settle()
                assertEquals(TvInputMode.Directional, arbiter.mode)
                assertFalse(TvRemoteCursor.visible)
            }
            try {
                awaitLabel("行2")
                focusWindow()
                settle()
                assertEquals("行2", selected())
                pointer("center")
                pointer("click")
                settle()
                assertEquals(TvInputMode.Pointer, arbiter.mode)
                TvRemoteCursor.directional() // The phone remote pauses the cursor before dispatch.
                down()
                assertEquals("行3", selected())
                pointer("center")
                pointer("click")
                manager.clearFocus(force = true)
                settle()
                val restored = selected()
                down() // A physical D-pad key arrives directly.
                assertNotEquals(restored, selected())
                assertEquals(2, clicks)
                assertEquals(2, pauses)
            } finally {
                TvRemoteCursor.hide()
            }
        }
    }

    @Test fun pointerClicksComposeControlsAndReturnsToDirectionalFocus() {
        var clicks = 0
        var holds = 0
        var pauses = 0
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(focus) { focus.requestFocus() }
                TvControl({ clicks++ }, Modifier.fillMaxSize().tvCursorNavigation(), focusRequester = focus, onMenuAction = { holds++ }) {
                    Text("指针测试")
                }
            }
        }) {
            try {
                awaitLabel("指针测试")
                settle()
                focusWindow()
                settle()
                fun pointer(action: String) = TvRemoteCursor.handle(rootView, "phone", TvPointerEvent(action)) { pauses++ }
                pointer("center")
                assertTrue(TvRemoteCursor.visible)
                pointer("click")
                settle()
                assertEquals(1, clicks)
                pointer("hold")
                repeat(4) { settle() }
                assertEquals(1, holds)
                assertEquals(1, clicks)
                TvRemoteCursor.disconnect("another phone")
                assertTrue(TvRemoteCursor.visible)
                dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
                dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
                settle()
                assertFalse(TvRemoteCursor.visible)
                assertEquals(1, pauses)
            } finally {
                TvRemoteCursor.hide()
            }
        }
    }

    @Test fun topDialogReceivesWheelAndClicksWithoutTouchingUnderlyingActivity() {
        var background = 0
        var dialog = 0
        lateinit var scroll: ScrollState
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                TvControl({ background++ }, Modifier.fillMaxSize()) { Text("背景") }
                CodaThemedDialog(onDismissRequest = {}) {
                    scroll = rememberScrollState()
                    Column(Modifier.size(320.dp, 260.dp).verticalScroll(scroll)) {
                        repeat(6) { TvControl({ dialog++ }, Modifier.size(320.dp, 260.dp)) { Text("菜单") } }
                    }
                }
            }
        }) {
            try {
                awaitLabel("背景")
                settle()
                val modal = requireNotNull(TvActiveWindowRegistry.activeView())
                assertNotSame(rootView, modal.rootView)
                modal.focusWindow()
                settle()
                fun pointer(event: TvPointerEvent) = TvRemoteCursor.handle(rootView, "phone", event) {}
                pointer(TvPointerEvent("center"))
                pointer(TvPointerEvent("click"))
                settle()
                assertEquals(1, dialog)
                pointer(TvPointerEvent("scroll", dy = 200))
                repeat(3) { settle() }
                assertTrue("The dialog should scroll", scroll.value > 0)
                fun key(code: Int) {
                    assertTrue(TvActiveWindowRegistry.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                    assertTrue(TvActiveWindowRegistry.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
                    settle()
                }
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertFalse(TvRemoteCursor.visible)
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                assertEquals(2, dialog)
                assertEquals(0, background)
                TvRemoteCursor.disconnect("phone")
                assertFalse(TvRemoteCursor.visible)
            } finally {
                TvRemoteCursor.hide()
            }
        }
    }
}
