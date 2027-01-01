// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** Read the live fraction during placement. Only the displayed seconds need to recompose. */
@Composable
internal fun TvTimelineLabels(elapsed: String, remaining: String, tint: Color, position: () -> Float) {
    val style = LocalTextStyle.current.copy(
        fontSize = 14.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum",
    )
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Text(elapsed, Modifier.testTag("tvElapsed"), style = style, color = tint, maxLines = 1)
            Text(remaining, Modifier.testTag("tvRemaining"), style = style, color = tint, maxLines = 1)
        },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val gap = 12.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, maxWidth = ((width - gap) / 2).coerceAtLeast(0))
        val played = children[0].measure(loose)
        val left = children[1].measure(loose)
        val limit = (width - left.width - gap - played.width).coerceAtLeast(0)
        layout(width, maxOf(played.height, left.height)) {
            val x = (width * position() - played.width / 2f).roundToInt()
            played.placeRelative(x.coerceIn(0, limit), 0)
            left.placeRelative(width - left.width, 0)
        }
    }
}
