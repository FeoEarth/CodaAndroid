// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun LibraryPlaylistControls(
    preferences: LibraryPlaylistPreferences, count: Int, creators: List<MusicProvider>, enabled: Boolean,
    reorder: () -> Unit, create: (MusicProvider) -> Unit,
) {
    val sort = rememberCodaMenuState()
    val add = rememberCodaMenuState()
    val visible = LocalPhoneTabVisible.current
    val layout = preferences.layout
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box {
            FloatingGlassSurface {
                Row(Modifier.heightIn(min = 44.dp).semantics {
                    contentDescription = "排序与显示方式"
                    stateDescription = layout.title
                }.tvControlOutline().clickable(role = Role.Button) { sort.open() }.padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(PlaylistSort, null, Modifier.size(18.dp))
                    Text("排序", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
            }
            CodaMenu(sort, "排序与显示方式", anchorVisible = visible, alignment = Alignment.Start) {
                LibraryPlaylistLayout.entries.forEach { option ->
                    CodaMenuItem(option.title,
                        if (option == LibraryPlaylistLayout.Merged) PlaylistGrid else PlaylistRows,
                        selected = layout == option) {
                        sort.dismiss()
                        preferences.select(option)
                    }
                }
                CodaMenuDivider()
                CodaMenuItem("调整歌单顺序…", PlaylistSort, enabled = count > 1) {
                    sort.dismiss()
                    reorder()
                }
            }
        }
        Text("$count 个歌单", Modifier.weight(1f), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (creators.isNotEmpty()) Box {
            FloatingGlassSurface {
                IconButton(onClick = { add.open() }, enabled = enabled) {
                    Icon(Icons.Default.Add, "新建歌单", Modifier.size(21.dp))
                }
            }
            CodaMenu(add, "新建歌单", anchorVisible = visible) {
                creators.forEach { provider ->
                    CodaMenuItem(provider.label, mark = PlatformMarks[provider], enabled = enabled) {
                        add.dismiss()
                        create(provider)
                    }
                }
            }
        }
    }
}

private fun playlistIcon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
    addPath(PathParser().parsePathString(path).toNodes(), stroke = SolidColor(Color.Black),
        strokeLineWidth = 2f, strokeLineJoin = StrokeJoin.Round, strokeLineCap = StrokeCap.Round)
}.build()

private val PlaylistSort = playlistIcon("Sort", "M3 8L7 4L11 8M7 4V20M13 16L17 20L21 16M17 20V4")
private val PlaylistGrid = playlistIcon("Grid", "M3 3H10V10H3ZM14 3H21V10H14ZM3 14H10V21H3ZM14 14H21V21H14Z")
private val PlaylistRows = playlistIcon("Rows", "M3 4H21V10H3ZM3 14H21V20H3Z")
