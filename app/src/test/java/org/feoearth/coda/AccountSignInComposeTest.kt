// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w320dp-h720dp-port-notnight-mdpi")
class AccountSignInComposeTest : CodaSettingsComposeFixture() {
    @Test fun providerStripCanReachAndSelectLastPlugin() {
        val providers = List(17) { MusicProvider.of("plugin$it") }
        val labels = providers.indices.map { "平台$it" }
        var selected by mutableIntStateOf(0)
        render(wide = false, content = {
            LoginChoices(labels, selected, true, providers) { selected = it }
        }) {
            assertTrue(awaitLabel(labels.first()).config[SemanticsProperties.Selected])
            scrollTo(providers.lastIndex)
            awaitLabel(labels.last()).press()
            assertEquals(providers.lastIndex, selected)
            assertTrue(awaitLabel(labels.last()).config[SemanticsProperties.Selected])
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactTabsAndQrKeepGeometryDuringRefresh() {
        val code = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }.asImageBitmap()
        var loading by mutableStateOf(false)
        render(wide = false, content = {
            Column(Modifier.background(androidx.compose.ui.graphics.Color.White)) {
                LoginChoices(listOf("网易云", "QQ"), 0, true, listOf(MusicProvider.Netease, MusicProvider.QQ)) {}
                LoginQrFrame(if (loading) null else code, if (loading) QrLoginPhase.Loading else QrLoginPhase.Waiting,
                    "二维码", 208.dp)
                Text(if (loading) "正在刷新" else "扫码")
            }
        }) {
            val first = awaitLabel("网易云").boundsInRoot
            val second = awaitLabel("QQ").boundsInRoot
            assertEquals(first.width, second.width, 1f)
            assertTrue(first.height in 54f..65f)
            val bottom = awaitLabel("扫码").boundsInRoot.top
            assertEquals(208f, bottom - first.bottom, 1f)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                draw(Canvas(bitmap))
                fun green(x: Float) = Color.green(bitmap.getPixel(x.toInt(), first.top.toInt() + 4))
                assertTrue(green(second.center.x) - green(first.center.x) in 15..30)
                val mid = bottom.toInt() - 104
                assertEquals(Color.WHITE, bitmap.getPixel(width / 2 - 96, mid))
                assertEquals(Color.BLACK, bitmap.getPixel(width / 2 - 88, mid))
            } finally { bitmap.recycle() }
            loading = true
            assertEquals(bottom, awaitLabel("正在刷新").boundsInRoot.top, 0f)
        }
    }

    @Test fun loginPanelRetainsGentlerLensThanConfirmationPanel() {
        val login = GlassRole.LoginPanel.optics(320f, GlassTier.Full, 0f)
        val normal = GlassRole.Panel.optics(320f, GlassTier.Full, 0f)
        assertTrue(login.amount > 0f && login.amount < normal.amount)
        assertTrue(login.height > 0f && login.height < normal.height)
        assertTrue(GlassRole.LoginPanel.face > GlassRole.Panel.face && GlassRole.LoginPanel.face < 1f)
    }
}
