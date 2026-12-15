// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.layout.Layout
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun centeredActionTitleMaxWidth(containerWidth: Int, startWidth: Int, endWidth: Int): Int =
    (containerWidth - 2 * maxOf(startWidth, endWidth)).coerceAtLeast(0)

internal fun centeredActionTitleLeft(containerWidth: Int, titleWidth: Int): Int =
    ((containerWidth - titleWidth) / 2).coerceAtLeast(0)

@Composable
internal fun CenteredActionToolbar(
    title: String,
    modifier: Modifier = Modifier,
    minHeight: Dp = 56.dp,
    fontSize: TextUnit = 17.sp,
    lineHeight: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight = FontWeight.SemiBold,
    maxLines: Int = 1,
    start: @Composable BoxScope.() -> Unit,
    end: @Composable BoxScope.() -> Unit,
) {
    Layout(
        modifier = modifier.heightIn(min = minHeight),
        content = {
            Box(contentAlignment = Alignment.CenterStart, content = start)
            Text(
                text = title,
                modifier = Modifier.fillMaxWidth().semantics { heading() },
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = fontSize,
                lineHeight = lineHeight,
                fontWeight = fontWeight,
                textAlign = TextAlign.Center,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
            Box(contentAlignment = Alignment.CenterEnd, content = end)
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val actionConstraints = Constraints(
            minWidth = 0,
            maxWidth = width / 2,
            minHeight = 0,
            maxHeight = constraints.maxHeight,
        )
        val startPlaceable = measurables[0].measure(actionConstraints)
        val endPlaceable = measurables[2].measure(actionConstraints)
        val titleMaxWidth = centeredActionTitleMaxWidth(width, startPlaceable.width, endPlaceable.width)
        val titlePlaceable = measurables[1].measure(
            Constraints(
                minWidth = 0,
                maxWidth = titleMaxWidth,
                minHeight = 0,
                maxHeight = constraints.maxHeight,
            ),
        )
        val height = maxOf(startPlaceable.height, endPlaceable.height, titlePlaceable.height)
            .coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(width, height) {
            startPlaceable.placeRelative(0, (height - startPlaceable.height) / 2)
            endPlaceable.placeRelative(width - endPlaceable.width, (height - endPlaceable.height) / 2)
            titlePlaceable.placeRelative(
                centeredActionTitleLeft(width, titlePlaceable.width),
                (height - titlePlaceable.height) / 2,
            )
        }
    }
}
