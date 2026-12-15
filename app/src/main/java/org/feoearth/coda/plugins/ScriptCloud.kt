// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

internal data class ScriptCloudItem(val id: Any?, val name: String, val track: Track?)
internal data class ScriptCloudPage(
    val files: List<ScriptCloudItem>, val size: Long?, val max: Long?,
)

internal fun ScriptPlatformAdapter.cloud(): ScriptCloudPage {
    val raw = call("coda.cloud@1", "getCloudTracks")
    val files = raw.scriptItems().mapNotNull { row ->
        val song = row.optJSONObject("song") ?: row.takeUnless { it.has("song") }
        val track = song?.takeIf { it.string("id") != null }?.scriptTrack(provider)
        val name = track?.title ?: row.text("fileName") ?: return@mapNotNull null
        ScriptCloudItem(row.opt("cloudId"), name, track)
    }
    val page = raw as? JSONObject
    return ScriptCloudPage(files, page?.string("size")?.toLongOrNull(), page?.string("maxSize")?.toLongOrNull())
}

internal class ScriptCloudState(val provider: MusicProvider) {
    val adapter = ScriptPlatformAdapter(provider)
    val revision = PluginHub.revision(provider)
    var page by mutableStateOf<ScriptCloudPage?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var deleting by mutableStateOf<ScriptCloudItem?>(null)

    fun checkCurrent() = check(revision == PluginHub.revision(provider))

    suspend fun reload(operation: (() -> Unit)? = null) {
        if (busy) return
        busy = true
        error = null
        try {
            runRequest {
                runInterruptible(Dispatchers.IO) {
                    checkCurrent()
                    operation?.invoke()
                    checkCurrent()
                    adapter.cloud()
                }
            }.onSuccess { page = it }
                .onFailure { error = "云盘操作失败，请检查插件授权或稍后重试" }
        } finally {
            busy = false
        }
    }
}

@Composable
internal fun rememberScriptCloud(provider: MusicProvider, generation: Int, visible: Boolean): ScriptCloudState {
    val state = remember(provider, generation) { ScriptCloudState(provider) }
    LaunchedEffect(visible, state) { if (visible) state.reload() }
    val scope = rememberCoroutineScope()
    state.deleting?.let { item ->
        LiquidGlassAlertDialog(
            onDismissRequest = { state.deleting = null },
            title = "从云盘删除歌曲？",
            message = "「${item.name}」将从${provider.label}云盘删除。此操作无法撤销。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { state.deleting = null },
                LiquidDialogAction("删除", LiquidDialogActionRole.Destructive, enabled = !state.busy) {
                    state.deleting = null
                    scope.launch {
                        state.reload { state.adapter.call("coda.cloud@1", "deleteCloudTrack", item.track?.scriptSong(), item.id) }
                    }
                },
            ),
        )
    }
    return state
}

internal fun LazyListScope.scriptCloudRows(state: ScriptCloudState, model: CodaModel) {
    val provider = state.provider
    val page = state.page
    val files = page?.files.orEmpty()
    val tracks = files.mapNotNull(ScriptCloudItem::track)
    item(key = "cloud/${provider.name}") {
        val scope = rememberCoroutineScope()
        // The picker may return after an account switch or a package replacement.
        var requestedRevision by rememberSaveable { mutableStateOf<String?>(null) }
        val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
            val expected = requestedRevision
            requestedRevision = null
            if (files.isNotEmpty() && expected == state.revision) scope.launch {
                state.reload {
                    for (uri in files.distinct()) {
                        state.checkCurrent()
                        PluginHub.upload(provider, uri, state.revision)
                    }
                }
            }
        }
        Row {
            Text(provider.label)
            TextButton({ scope.launch { state.reload() } }, enabled = !state.busy) { Text("刷新") }
            if (state.adapter.has("coda.cloud@1", "uploadCloudFile")) {
                TextButton({
                    requestedRevision = state.revision
                    upload.launch(arrayOf("audio/*"))
                }, enabled = !state.busy) { Text("上传") }
            }
            if (tracks.isNotEmpty()) TextButton({ model.play(tracks, 0) }) { Text("播放全部") }
        }
        if (page?.size != null && page.max != null) {
            val context = LocalContext.current
            val used = android.text.format.Formatter.formatShortFileSize(context, page.size)
            val total = android.text.format.Formatter.formatShortFileSize(context, page.max)
            MutedText("已用 $used / $total")
        }
        if (state.busy || state.error != null || files.isEmpty())
            FeedStatus(state.busy, state.error != null, state.error ?: "云盘暂无歌曲") { scope.launch { state.reload() } }
    }
    itemsIndexed(files, key = { index, _ -> "file/${provider.name}/$index" }) { _, file ->
        val track = file.track
        if (track == null) MutedText("${file.name} · 未匹配")
        else TrackRow(track, model, play = { model.play(tracks, tracks.indexOf(track)) },
            remove = if (state.busy || !state.adapter.has("coda.cloud@1", "deleteCloudTrack")) null else ({ state.deleting = file }),
            removeLabel = "从云盘删除")
    }
}
