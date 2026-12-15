// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

// A null provider denotes the device. Keep the draft outside the lazy row so
// scrolling away or completing a recording match cannot erase the name.
internal class FavoriteDraft(val provider: MusicProvider?) {
    var title by mutableStateOf("")
    var privateList by mutableStateOf(false)
    var needsFocus = true
    var savingLocal by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    suspend fun saveLocal(create: suspend (LocalPlaylistEdit.Create) -> Unit, added: (String) -> Unit) {
        if (savingLocal || provider != null || title.isBlank()) return
        savingLocal = true
        error = null
        try {
            create(LocalPlaylistEdit.Create(title.trim()))
            added("已创建本地歌单并收藏")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            error = "请先将歌曲导入本地曲库"
        } catch (_: Exception) {
            error = "本地歌单保存失败，请检查存储空间后重试"
        } finally {
            savingLocal = false
        }
    }
}

@Composable
internal fun FavoriteCreateMenu(
    platforms: List<MusicProvider>, local: Boolean, enabled: Boolean, player: Boolean,
    choose: (FavoriteDraft) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val available = enabled && (local || platforms.isNotEmpty())
    Box {
        if (player) {
            PlayerButton(Icons.Default.Add, "新建歌单", enabled = available) { open = true }
        } else CompatibleGlassSurface(scene = inlineGlassScene, interactive = true) {
            IconButton(onClick = { open = true }, enabled = available) {
                Icon(Icons.Default.Add, "新建歌单")
            }
        }
        CodaMenu(open, { open = false }, "选择新建歌单的平台", playerMenu = player) {
            for (platform in platforms) {
                CodaMenuItem(platform.label, mark = PlatformMarks[platform], enabled = available) {
                    open = false
                    choose(FavoriteDraft(platform))
                }
            }
            if (local) CodaMenuItem("本地", icon = PlayerIcons.Folder, enabled = available) {
                open = false
                choose(FavoriteDraft(null))
            }
        }
    }
}

@Composable
internal fun FavoriteEditor(
    draft: FavoriteDraft, working: Boolean, ready: Boolean, cancel: () -> Unit, save: () -> Unit,
) {
    val focus = remember(draft) { FocusRequester() }
    val enabled = ready && !working && draft.title.isNotBlank()
    val limit = if (draft.provider == null) 120 else 100
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text("在${draft.provider?.label ?: "本地"}新建歌单", style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(draft.title, { draft.title = it.take(limit) },
                Modifier.weight(1f).focusRequester(focus), enabled = !working, singleLine = true,
                label = { Text("歌单名称") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (enabled) save() }))
            IconButton(onClick = cancel, enabled = !working) { Icon(Icons.Default.Close, "取消新建歌单") }
            IconButton(onClick = save, enabled = enabled) { Icon(Icons.Default.Check, "创建并收藏") }
        }
        if (draft.provider != null) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(draft.privateList, !working, Role.Checkbox) { draft.privateList = it },
                verticalAlignment = Alignment.CenterVertically) {
                CodaCheck(draft.privateList)
                Text("请求设为私密（以平台结果为准）", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        draft.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    LaunchedEffect(draft) {
        if (draft.needsFocus) {
            draft.needsFocus = false
            focus.requestFocus()
        }
    }
}
