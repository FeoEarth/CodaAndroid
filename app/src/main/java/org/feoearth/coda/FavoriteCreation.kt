// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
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
        PlaylistControl(Icons.Default.Add, "新建歌单", player, available) { open = true }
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
    draft: FavoriteDraft, working: Boolean, ready: Boolean, player: Boolean, cancel: () -> Unit, save: () -> Unit,
) {
    val focus = remember(draft) { FocusRequester() }
    val enabled = ready && !working && draft.title.isNotBlank()
    val limit = if (draft.provider == null) 120 else 100
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("在${draft.provider?.label ?: "本地"}新建歌单", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(draft.title, { draft.title = it.take(limit) },
                Modifier.weight(1f).focusRequester(focus).tvFieldNavigation().tvControlOutline().semantics { contentDescription = "歌单名称" },
                textStyle = LocalTextStyle.current.copy(color = colors.onSurface, fontSize = 16.sp),
                cursorBrush = SolidColor(colors.primary), enabled = !working, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (enabled) save() }),
                decorationBox = { editor ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 42.dp)
                        .background(colors.onSurface.copy(alpha = .08f), RoundedCornerShape(13.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                        if (draft.title.isEmpty()) Text("歌单名称", fontSize = 15.sp, color = colors.onSurfaceVariant)
                        editor()
                    }
                })
            PlaylistControl(Icons.Default.Close, "取消新建歌单", player, !working, cancel)
            PlaylistControl(Icons.Default.Check, "创建并收藏", player, enabled, save)
        }
        if (draft.provider != null) {
            SettingsToggle("私密歌单", draft.privateList, { draft.privateList = it },
                subtitle = "以平台结果为准", enabled = !working)
        }
        if (working) FavoriteLoading()
        draft.error?.let { Text(it, color = colors.error) }
        HorizontalDivider(thickness = .5.dp, color = colors.onSurface.copy(alpha = .1f))
    }
    LaunchedEffect(draft) {
        if (draft.needsFocus) {
            draft.needsFocus = false
            focus.requestFocus()
        }
    }
}
