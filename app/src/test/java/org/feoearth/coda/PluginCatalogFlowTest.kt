// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w320dp-h720dp-port-mdpi")
class PluginCatalogFlowTest : CodaSettingsComposeFixture() {
    private val url = "https://example.org/plugins.json"
    private val entries = (1..6).map {
        PluginIndexEntry("music$it", "Music $it", "1.0.0", null, null, "https://example.org/$it.zip", null, url)
    }
    private val review = IndexReview(PluginIndex(url, "Music", entries, 0L), entries, true, emptySet())

    private fun prepare(entry: PluginIndexEntry): PreparedPlugin {
        val manifest = PluginManifest.parse(JSONObject("""
            {"id":"${entry.id}","name":"${entry.name}","version":"${entry.version}","main":"main.js","coda":1,
             "permissions":["net","files.pick"],"hosts":["example.org"],
             "sources":[{"id":"${entry.id}","name":"Music","requires":["search@1"]}]}
        """))
        return PreparedPlugin(StagedPlugin(manifest, File(entry.id), "new", null, entry.url, url), emptyList())
    }

    @Test fun selectAllAndReviewEnablesSixWithDefaultGrants() {
        val page = mutableStateOf(SettingsPage.Plugins)
        val batch = mutableStateOf<PluginBatch?>(null)
        val open = mutableStateOf(false)
        val catalog = mutableStateOf(true)
        render(false, content = {
            SettingsLine("打开", action = { open.value = true })
            if (open.value) {
                val overlay = when {
                    catalog.value -> SettingsPage.PluginCatalog
                    batch.value != null -> SettingsPage.PluginReview
                    else -> null
                }
                SettingsNavigator(page, SettingsPage.Plugins, false, rememberSaveableStateHolder(), true, {},
                    overlay = overlay) { destination, modifier, inset ->
                    when (destination) {
                        SettingsPage.PluginCatalog -> PluginCatalog(review, modifier, inset, 0.dp)
                        SettingsPage.PluginReview -> PluginBatchPage(checkNotNull(batch.value), modifier, inset, 0.dp)
                        else -> SettingsLine("正在读取")
                    }
                }
            }
        }) {
            withOverlay("打开") { sheet ->
                sheet().first { "全选" in it.labels }.press()
                assertTrue(sheet().any { "已选 6" in it.labels })
                sheet().first { "读取并审核" in it.labels }.press()
                assertTrue(review.result.isCompleted)
                val choice = runBlocking { review.result.await() } as CatalogChoice.Read
                assertEquals(entries, choice.entries)
                catalog.value = false
                assertTrue(sheet().any { "正在读取" in it.labels })

                val staged = PluginBatch(choice.entries.map(::prepare))
                batch.value = staged
                fun awaitRow(text: String): androidx.compose.ui.semantics.SemanticsNode {
                    var labels = emptyList<String>()
                    repeat(6) {
                        val nodes = sheet()
                        nodes.firstOrNull { text in it.labels }?.let { return it }
                        labels = nodes.flatMap { it.labels }
                    }
                    error("Missing $text in $labels")
                }
                awaitRow("6 / 6")
                val scroll = sheet().firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
                assertTrue(scroll(staged.items.size + 3))
                awaitRow(context.getString(R.string.install_on)).press()
                assertTrue(staged.result.isCompleted)
                val approvals = checkNotNull(runBlocking { staged.result.await() })
                assertEquals(entries.map { it.id }, approvals.map { it.item.manifest.id })
                assertTrue(approvals.all { it.enable && it.grants == it.item.defaults })
            }
        }
    }

    @Test fun saveOnlyReturnsAnExplicitSubscriptionChoice() {
        render(false, content = { PluginCatalog(review, androidx.compose.ui.Modifier, 20.dp, 0.dp) }) {
            awaitLabel("仅保存插件源").press()
            assertTrue(review.result.isCompleted)
            assertEquals(CatalogChoice.SaveOnly, runBlocking { review.result.await() })
        }
    }
}
