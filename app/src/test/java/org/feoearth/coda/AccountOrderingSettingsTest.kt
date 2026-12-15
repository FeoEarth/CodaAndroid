// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AccountOrderingSettingsTest : CodaSettingsComposeFixture() {
    @get:Rule
    val registry: TestRule = RegisteredPlatforms(qrLogin = setOf(MusicProvider.QQ, MusicProvider.Netease))

    @Test @Config(sdk = [26, 35], qualifiers = "w320dp-h720dp-port-mdpi")
    fun losingAPlatformEndsEditingAndLeavesAccountActionsReachable() {
        val one = MusicProvider.QQ
        val two = MusicProvider.Netease
        val saved = listOf("a", "b").map { SavedMusicAccount(one, it, it, null, it == "a") }
        var directory by mutableStateOf(PlatformDirectory(order = listOf(one, two)))
        var installed = false
        var login: MusicProvider? = null
        render(false, content = {
            val editing = rememberPlatformReorder(directory)
            Column {
                PlatformReorderButton(editing)
                PlatformLoginAction("登录账号", directory.loginTarget(saved), false, { login = it }, { installed = true })
            }
        }) {
            awaitLabel("排序").press()
            awaitLabel("完成")
            directory = directory.move(two, -1)
            awaitLabel("完成")
            awaitLabel("登录账号").press()
            assertEquals(two, login)
            directory = PlatformDirectory(order = listOf(one))
            awaitLabel("登录账号") { nodes().none { "完成" in it.labels } }.press()
            assertEquals(one, login)
            assertFalse(nodes().any { "排序" in it.labels })
            directory = PlatformDirectory(order = listOf(MusicProvider.Kugou))
            awaitLabel("添加平台插件").press()
            assertTrue(installed)
            installed = false
            directory = PlatformDirectory(order = emptyList())
            awaitLabel("添加平台插件").press()
            assertTrue(installed)
            assertFalse(nodes().any { "排序" in it.labels || "完成" in it.labels })
            directory = PlatformDirectory(order = listOf(two, one))
            awaitLabel("排序")
            assertFalse(nodes().any { "完成" in it.labels })
        }
    }

    @Test @Config(sdk = [35])
    fun movedPlatformKeepsItsPriorityWhenAccountsAreRecreated() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = Library(app).preferences
        val scope = CoroutineScope(Dispatchers.Main)
        try {
            val accounts = MusicAccounts(prefs, scope)
            val order = accounts.directory.order
            accounts.move(order[1], -1)
            val restored = MusicAccounts(prefs, scope)
            assertEquals(listOf(order[1], order[0]) + order.drop(2), restored.directory.order)
        } finally {
            scope.cancel()
        }
    }
}
