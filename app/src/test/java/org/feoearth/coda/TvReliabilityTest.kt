// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Looper
import android.view.KeyEvent
import androidx.media3.common.Player
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TvReliabilityTest {
    @Test fun pausedMediaStaysReachableUntilStoppedOrCleared() {
        assertTrue(keepsTvPlaybackOnline(false, true, Player.STATE_READY))
        assertTrue(keepsTvPlaybackOnline(false, true, Player.STATE_BUFFERING))
        assertFalse(keepsTvPlaybackOnline(false, false, Player.STATE_READY))
        assertFalse(keepsTvPlaybackOnline(false, true, Player.STATE_IDLE))
    }

    @Test fun swipeBatchesFinishBeforeConfirmAndCanBeCancelled() {
        val downs = mutableListOf<Int>()
        val keys = TvRemoteKeyDispatcher({ true }, {
            if (it.action == KeyEvent.ACTION_DOWN) downs += it.keyCode
        }, {})
        keys.enqueue("a", "right", 4)
        keys.enqueue("a", "left", 2)
        keys.enqueue("a", "center", 1)
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        assertEquals(listOf(KeyEvent.KEYCODE_DPAD_RIGHT), downs)
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(List(4) { KeyEvent.KEYCODE_DPAD_RIGHT } + List(2) { KeyEvent.KEYCODE_DPAD_LEFT } +
            KeyEvent.KEYCODE_DPAD_CENTER, downs)
        keys.enqueue("a", "center", 1)
        keys.clear()
        main.idle()
        assertEquals(7, downs.size)
    }

    @Test fun onlyThePairedTvCanMoveItsAddress() = runBlocking {
        val key = TvConnectCrypto.randomBytes(32)
        val tv = SavedTvEndpoint("TV", "192.168.0.1", 1234, "dev", TvConnectCrypto.encodeBase64Url(key))
        val other = DiscoveredTv("TV", "192.168.0.2", 1234)
        val moved = DiscoveredTv("TV", "192.168.0.3", 4567)
        val result = findPairedTv(tv, flowOf(listOf(other, moved))) { _, nonce ->
            TvConnectCrypto.signRequest(key, "TV-ENDPOINT", "${moved.endpointKey}/$nonce", 0)
        }
        assertEquals(moved, result)
    }

    @Test fun smsChallengeSurvivesWrongCodeButIsBoundToDeviceAndRecipient() = runBlocking {
        withTimeout(5_000) {
            val sessions = TvSmsSessions(this)
            val provider = MusicProvider.of("demo")
            val login = ScriptLogin(JSONObject(), JSONObject(), "original")
            var opened = 0
            val seconds = sessions.send("a", provider, "86", "123") { receive ->
                opened++
                receive(45) { code ->
                    if (code != "4321") throw LoginIssue("验证码错误")
                    login
                }
            }
            assertEquals(45, seconds)
            suspend fun attempt(owner: String, phone: String, code: String) =
                runCatching { sessions.verify(owner, provider, "86", phone, code) }
            assertTrue(attempt("b", "123", "4321").isFailure)
            assertTrue(attempt("a", "234", "4321").isFailure)
            assertTrue(attempt("a", "123", "1111").isFailure)
            assertSame(login, attempt("a", "123", "4321").getOrThrow())
            assertEquals(1, opened)
            assertTrue(attempt("a", "123", "4321").isFailure)
        }
    }
}
