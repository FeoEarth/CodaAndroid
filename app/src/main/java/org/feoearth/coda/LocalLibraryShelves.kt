// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun LocalLibraryShelves(shelf: LocalShelf, scroll: ScrollState, select: (LocalShelf) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).selectableGroup()
        .padding(vertical = 4.dp)) {
        LocalShelf.entries.forEach { option ->
            val active = shelf == option
            val ink by animateColorAsState(if (active) colors.primary else colors.onSurfaceVariant,
                CodaMotion.fade(), label = "Shelf label")
            val progress by animateFloatAsState(if (active) 1f else 0f, CodaMotion.fade(), label = "Shelf underline")
            Box(Modifier.tvControlOutline().selectable(active, role = Role.Tab) { select(option) }
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center) {
                Text(stringResource(option.label), Modifier.drawBehind {
                    val width = size.width * progress
                    if (width > 0f) drawRoundRect(colors.primary, Offset((size.width - width) / 2, size.height + 3.dp.toPx()),
                        Size(width, 2.5.dp.toPx()), CornerRadius(2.dp.toPx()))
                }, color = ink, fontSize = 15.sp, lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}
