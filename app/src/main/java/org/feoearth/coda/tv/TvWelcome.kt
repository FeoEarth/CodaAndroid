// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun TvWelcome(
    onOpenConnect: () -> Unit,
    onManageAccounts: () -> Unit,
    onLocalMusic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(modifier.fillMaxWidth().padding(horizontal = TvShelfInset), contentAlignment = Alignment.Center) {
        val spacious = maxWidth >= 560.dp
        val side = (maxWidth * .28f).coerceAtMost(256.dp)
        Row(
            Modifier.fillMaxWidth(.94f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (spacious) maxWidth * .07f else 0.dp),
        ) {
            if (spacious) CodaSleeve(Modifier.size(side * 1.32f, side))
            Column(
                Modifier.weight(1f).padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.tv_welcome_title),
                    fontWeight = FontWeight.Bold, fontSize = if (spacious) 32.sp else 25.sp,
                    lineHeight = 39.sp, letterSpacing = (-.5).sp,
                )
                Text(
                    stringResource(R.string.tv_welcome_body),
                    fontSize = 16.sp, lineHeight = 24.sp, color = colors.onSurfaceVariant,
                    modifier = Modifier.widthIn(max = 390.dp).padding(bottom = 8.dp),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvGlassPillButton(onClick = onOpenConnect, prominent = true) {
                        Icon(TvIcons.Wifi, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.tv_connect_short), fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    }
                    TvGlassPillButton(onClick = onLocalMusic) {
                        Icon(PlayerIcons.Note, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.nav_local_music), fontSize = 15.sp)
                    }
                }
                TvControl(onManageAccounts, tint = colors.onSurfaceVariant) {
                    Text(
                        stringResource(R.string.nav_accounts),
                        Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** The empty library has no cover to display. Pair the app's own artwork with a grooved record. */
@Composable
private fun CodaSleeve(modifier: Modifier) {
    Box(modifier.rotate(-7f)) {
        Spacer(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().aspectRatio(1f)
                .shadow(12.dp, CircleShape).drawWithCache {
                    val dark = Color(0xFF111115)
                    val sheen = Color(0xFF4C4C55)
                    val vinyl = Brush.sweepGradient(listOf(dark, sheen, dark, dark, sheen, dark))
                    val groove = Stroke(width = .55.dp.toPx())
                    onDrawBehind {
                        val outer = size.minDimension / 2
                        drawCircle(vinyl, outer)
                        repeat(40) { drawCircle(Color.Black.copy(.32f), outer * (.96f - it * .015f), style = groove) }
                        drawCircle(CodaRed, outer * .34f)
                    }
                },
        )
        val shape = ContinuousArtworkShape(17.dp)
        Image(
            painterResource(R.drawable.coda_icon), null,
            Modifier.fillMaxHeight().aspectRatio(1f).shadow(22.dp, shape).clip(shape)
                .background(Color.White).border(1.dp, Color.Black.copy(.06f), shape),
        )
    }
}
