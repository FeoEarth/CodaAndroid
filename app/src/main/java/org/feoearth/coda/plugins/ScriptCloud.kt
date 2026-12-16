// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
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

internal class ScriptCloudState(val provider: MusicProvider, generation: Int) {
    val adapter = ScriptPlatformAdapter(provider)
    val revision = adapter.revision
    val uploadToken = provider.sourceId + "/" + generation + "/" + revision
    var page by mutableStateOf<ScriptCloudPage?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var deleting by mutableStateOf<ScriptCloudItem?>(null)
        private set

    fun requestDelete(index: Int, item: ScriptCloudItem) {
        if (busy) return
        deleting = page?.files?.getOrNull(index)?.takeIf { it == item }
    }

    fun cancelDelete() { deleting = null }

    suspend fun confirmDelete(item: ScriptCloudItem) {
        if (deleting !== item || busy) return
        reload { adapter.call("coda.cloud@1", "deleteCloudTrack", item.track?.scriptSong(), item.id) }
    }

    fun checkCurrent() = check(revision == PluginHub.revision(provider))

    suspend fun reload(operation: (() -> Unit)? = null) {
        if (busy) return
        cancelDelete()
        busy = true
        failed = false
        try {
            runRequest {
                runInterruptible(Dispatchers.IO) {
                    checkCurrent()
                    operation?.invoke()
                    checkCurrent()
                    adapter.cloud()
                }.also { checkCurrent() }
            }.onSuccess { page = it }
                .onFailure { failed = true }
        } finally {
            busy = false
        }
    }
}

@Composable
internal fun rememberScriptCloud(provider: MusicProvider, generation: Int, visible: Boolean): ScriptCloudState {
    val state = remember(provider, generation, PluginHub.revision(provider)) { ScriptCloudState(provider, generation) }
    LaunchedEffect(visible, state) {
        if (visible) state.reload() else state.cancelDelete()
    }
    val scope = rememberCoroutineScope()
    if (visible) state.deleting?.let { item ->
        LiquidGlassAlertDialog(
            onDismissRequest = { state.cancelDelete() },
            title = stringResource(R.string.nav_cloud_confirm),
            message = stringResource(R.string.nav_cloud_warning, item.name, provider.label),
            actions = listOf(
                LiquidDialogAction(stringResource(R.string.nav_cancel), LiquidDialogActionRole.Cancel) { state.cancelDelete() },
                LiquidDialogAction(stringResource(R.string.nav_delete), LiquidDialogActionRole.Destructive, enabled = !state.busy) {
                    scope.launch { state.confirmDelete(item) }
                },
            ),
        )
    }
    return state
}

@Composable
internal fun CloudSourceControls(
    state: ScriptCloudState, tracks: List<Track>, model: CodaModel, scope: CoroutineScope,
) {
    // Refreshes and uploads belong to the screen even when this lazy row scrolls out of view.
    val provider = state.provider
    val page = state.page
    val canUpload = state.adapter.has("coda.cloud@1", "uploadCloudFile")
    // The picker may return after an account switch or a package replacement.
    var requestedUpload by rememberSaveable { mutableStateOf<String?>(null) }
    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        val expected = requestedUpload
        requestedUpload = null
        if (canUpload && files.isNotEmpty() && expected == state.uploadToken) scope.launch {
            state.reload {
                for (uri in files.distinct()) {
                    state.checkCurrent()
                    PluginHub.upload(provider, uri, state.revision)
                }
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = catalogInset(false))) {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Icon(PlatformMarks[provider], null, Modifier.size(18.dp))
            Text(provider.label, Modifier.padding(horizontal = 6.dp))
            TextButton({ scope.launch { state.reload() } }, enabled = !state.busy) {
                Text(stringResource(if (state.failed) R.string.nav_retry else R.string.nav_refresh))
            }
            if (canUpload) TextButton({
                requestedUpload = state.uploadToken
                upload.launch(arrayOf("audio/*"))
            }, enabled = !state.busy) { Text(stringResource(R.string.nav_upload)) }
            if (tracks.isNotEmpty()) TextButton({ model.play(tracks, 0) }) { Text(stringResource(R.string.nav_play_all)) }
        }
        if (page?.size != null && page.max != null) {
            val context = LocalContext.current
            val used = android.text.format.Formatter.formatShortFileSize(context, page.size)
            val total = android.text.format.Formatter.formatShortFileSize(context, page.max)
            MutedText(stringResource(R.string.nav_cloud_capacity, used, total))
        }
        when {
            state.busy -> FeedStatus(true, false, "") {}
            state.failed -> MutedText(stringResource(R.string.nav_cloud_failed))
            page?.files?.isEmpty() == true -> MutedText(stringResource(R.string.nav_cloud_empty))
        }
    }
}
