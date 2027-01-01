// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = CodaApplication::class, sdk = [35], qualifiers = "zh-rCN-w320dp-h720dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvPlayerIntegrationTest : CodaSettingsComposeFixture() {
    private val tv = SavedTvEndpoint("客厅电视", "192.168.1.8", 41890, "living", "")

    @Test fun sessionAvailabilityExcludesRevokedDevices() {
        assertNull(TvRemoteSessionState(activeTv = tv).controlTarget())
        assertEquals(tv, TvRemoteSessionState(activeTv = tv, connecting = true).controlTarget())
        assertEquals(tv, TvRemoteSessionState(activeTv = tv, connected = true).controlTarget())
        assertNull(TvRemoteSessionState().controlTarget())
    }

    @Test fun noLocalTrackOpensRemoteInsideThePlayer() = checkPlayer(false)

    @Test fun remoteAndOutputStaySeparateAndRestoreTheCover() = checkPlayer(true)

    @Suppress("UNCHECKED_CAST")
    private fun checkPlayer(hasTrack: Boolean) {
        val route = CodaConnectRouter.state.value
        var closed = false
        var connected by mutableStateOf(true)
        render(false, content = {
            val owner = LocalActivity.current as ComponentActivity
            val model = remember(owner) {
                ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory(owner.application))[CodaModel::class.java].also {
                    val field = it.javaClass.getDeclaredField("current\$delegate").apply { isAccessible = true }
                    (field.get(it) as MutableState<Track?>).value = if (hasTrack) Track("local:tv", "本机歌曲", "本机歌手") else null
                }
            }
            val host = remember {
                val client = TvRemoteClient(owner.application)
                val field = client.javaClass.getDeclaredField("sessionFlow").apply { isAccessible = true }
                (field.get(client) as MutableStateFlow<TvRemoteSessionState>).value =
                    TvRemoteSessionState(activeTv = tv, connected = true)
                PlayerRemote(client, {}, {})
            }
            val scope = rememberCoroutineScope()
            val window = LocalWindowInfo.current.containerSize
            val shared = remember(window) {
                PlayerSharedLayout(PlayerSharedMotion(scope, true), false, false, PlayerMotionStyle.PhonePortrait, window)
            }
            TestGlassScene(GlassTier.Translucent) {
                CompositionLocalProvider(LocalPlayerRemote provides host, LocalRemoteTarget provides tv.takeIf { connected },
                    LocalReducedMotion provides true) {
                    PlayerScreen(model, true, false, { closed = true }, {}, Modifier.fillMaxSize(), shared, null)
                }
            }
        }) {
            fun button(name: String) = nodes().first { name in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            if (hasTrack) {
                awaitLabel("本机歌曲")
                button("电视遥控器").press()
            }
            awaitLabel("触控板")
            val remote = button("电视遥控器")
            val output = nodes().first { it.config.getOrNull(SemanticsProperties.TestTag) == "audioOutputButton" }
            assertTrue(remote.boundsInRoot.width > 0f)
            assertTrue(remote.boundsInRoot.right <= output.boundsInRoot.left)
            assertTrue(output.boundsInRoot.right <= button("歌曲评论").boundsInRoot.left)
            assertTrue(button("首页").boundsInRoot.bottom <= remote.boundsInRoot.top)
            assertEquals(route, CodaConnectRouter.state.value)
            remote.press()
            if (hasTrack) {
                awaitLabel("本机歌曲") { nodes().none { "触控板" in it.labels } }
                assertFalse(closed)
                connected = false
                awaitLabel("本机歌曲") {
                    nodes().none { "电视遥控器" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                }
            } else assertTrue(closed)
        }
    }
}
