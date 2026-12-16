// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 35], qualifiers = "zh-rCN-w360dp-h800dp-port-mdpi")
class SettingsGearTest : CodaSettingsComposeFixture() {
    @Test fun releaseAfterLongPressDoesNotOpenTheSettingsList() {
        val opened = mutableListOf<SettingsPage>()
        render(false, content = {
            Column {
                SettingsGear({ opened += it })
                Text("音乐库")
            }
        }) {
            awaitLabel("音乐库")
            val button = nodes().single { it.config.getOrNull(SemanticsActions.OnLongClick) != null }
            val action = button.config[SemanticsActions.OnLongClick]
            assertEquals("打开日志与诊断", action.label)
            val center = button.boundsInRoot.center
            val down = SystemClock.uptimeMillis()
            fun touch(kind: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind, center.x, center.y, 0)
                try { dispatchTouchEvent(event) } finally { event.recycle() }
                shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS)
            }
            touch(MotionEvent.ACTION_DOWN)
            shadowOf(Looper.getMainLooper()).idleFor(800, TimeUnit.MILLISECONDS)
            touch(MotionEvent.ACTION_UP)
            assertEquals(listOf(SettingsPage.Diagnostics), opened)
            button.press()
            assertEquals(SettingsPage.Overview, opened.last())
            assertTrue(action.action!!.invoke())
            assertEquals(listOf(SettingsPage.Diagnostics, SettingsPage.Overview, SettingsPage.Diagnostics), opened)
        }
    }
}
