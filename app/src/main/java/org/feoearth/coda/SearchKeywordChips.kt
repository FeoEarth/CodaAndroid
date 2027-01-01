// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Coda 575e364 SearchView.keywordChips. The touch target extends outside the tinted button.
@Composable
internal fun SearchKeywordChips(
    suggestions: SearchSuggestions, inset: Dp, width: Dp,
    submit: (String) -> Unit, open: (CatalogEntry) -> Unit, play: (Track) -> Unit,
) {
    val scroll = rememberLazyListState()
    val reduced = LocalReducedMotion.current
    val focus = LocalFocusManager.current
    val tv = LocalTvEnvironment.current.active
    val height = with(LocalDensity.current) { maxOf(48.dp, 22.sp.toDp() + 14.dp) }
    val maxTextWidth = (width - inset * 2 - 46.dp).coerceIn(52.dp, 320.dp)
    val visible = suggestions.words.isNotEmpty()
    // Never measure a zero-item row: LazyListState would lose its position during a clear.
    var previous by remember { mutableStateOf(emptyList<SearchKeyword>()) }
    if (visible) SideEffect { previous = suggestions.words }
    val enabled = visible && !suggestions.loading
    val fade = tween<Float>(if (reduced) 0 else 200, easing = LinearOutSlowInEasing)
    Box(Modifier.fillMaxWidth().padding(top = 6.dp).height(height), contentAlignment = Alignment.CenterStart) {
        androidx.compose.animation.AnimatedVisibility(visible, enter = fadeIn(fade), exit = fadeOut(fade)) {
            LazyRow(
                state = scroll,
                modifier = if (enabled) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().clearAndSetSemantics {},
                contentPadding = PaddingValues(horizontal = inset),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(if (visible) suggestions.words else previous, key = SearchKeyword::text) { word ->
                    val animation = if (reduced) Modifier else Modifier.animateItem(
                        fadeInSpec = fade, fadeOutSpec = fade, placementSpec = tween(200, easing = LinearOutSlowInEasing),
                    )
                    val action = when {
                        word.collection != null -> "打开"
                        word.track != null -> "播放"
                        else -> "搜索"
                    }
                    Box(animation.fillParentMaxHeight().clip(RoundedCornerShape(8.dp))
                        .tvControlOutline().clickable(enabled = enabled, role = Role.Button, onClickLabel = action) {
                            if (!tv) focus.clearFocus()
                            when {
                                word.collection != null -> open(word.collection)
                                word.track != null -> play(word.track)
                                else -> submit(word.text)
                            }
                        }, contentAlignment = Alignment.Center) {
                        val tint = MaterialTheme.colorScheme.primary
                        Row(Modifier.background(tint.copy(alpha = .12f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            if (word.track != null && word.collection == null)
                                Icon(PlayerIcons.Play, "播放", Modifier.size(15.dp), tint = tint)
                            Text(word.text, Modifier.widthIn(min = 52.dp, max = maxTextWidth), color = tint,
                                style = MaterialTheme.typography.bodyLarge, fontSize = 17.sp, lineHeight = 22.sp,
                                fontWeight = FontWeight.Normal, textAlign = TextAlign.Center,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (word.collection != null)
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "打开", Modifier.size(17.dp), tint = tint)
                        }
                    }
                }
            }
        }
    }
}
