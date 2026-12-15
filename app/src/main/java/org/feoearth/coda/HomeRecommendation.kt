// SPDX-License-Identifier: AGPL-3.0-or-later
// Shared home metrics and login prompt. Aggregate shelves live in AggregateHomeView.
package org.feoearth.coda

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil

private val HomeSectionSpacing = 32.dp
private val HomeHeaderSpacing = 16.dp
private val HomeSongColumnWidth = 357.dp
private val HomeCoverShape = ContinuousArtworkShape(CatalogCoverRadius)
internal val HomeChartRankWidth = 52.dp

@Composable
internal fun homeTrackHeight() = with(LocalDensity.current) { 64.dp * fontScale.coerceAtLeast(1f) }

@Composable
internal fun homeTrackArtworkSize() = with(LocalDensity.current) { 48.dp * fontScale.coerceAtLeast(1f) }

private data class HomeLayout(val inset: Dp, val width: Dp, val wide: Boolean) {
    val trackInset = inset - 12.dp
    val available = (width - trackInset * 2).coerceAtLeast(1.dp)

    fun trackColumnWidth(hasMoreColumns: Boolean): Dp {
        val peek = if (!wide && hasMoreColumns) 20.dp else 0.dp
        return minOf(HomeSongColumnWidth, available - peek).coerceAtLeast(1.dp)
    }
}

@Composable
internal fun Modifier.homeCardClick(open: () -> Unit): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed = interaction.collectIsPressedAsState()
    return graphicsLayer { alpha = if (pressed.value) .8f else 1f }
        .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = open)
}

@Composable
private fun HomeDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier, thickness = .5.dp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f))
}

@Composable
internal fun HomeLoginPrompt(
    provider: MusicProvider, account: HomeAccountState, message: String, modifier: Modifier = Modifier,
    minHeight: Dp = 160.dp, openAccount: () -> Unit,
) {
    if (!MusicPlatformCapabilities.supports(provider, PlatformCapability.Login)) {
        Column(modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            MutedText("此来源未提供登录方式")
            LoginRecovery(provider, SettingsPage.PluginDetail) {}
        }
        return
    }
    val expired = account == HomeAccountState.Expired
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.fillMaxWidth().padding(16.dp).heightIn(min = minHeight),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Icon(Icons.Default.AccountCircle, null, Modifier.size(32.dp), tint = colors.onSurface.copy(alpha = .3f))
        Text(if (expired) "${provider.label}登录已失效" else "登录${provider.label}后查看",
            fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text(message, color = colors.onSurfaceVariant, fontSize = 15.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
        CodaAction(onClick = openAccount, modifier = Modifier.padding(top = 8.dp), prominent = true) {
            Text(if (expired) "重新登录" else "登录${provider.label}", fontSize = 15.sp)
        }
    }
}

@Composable
private fun HomeStatus(message: String, error: String?, height: Dp, retry: () -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(min = height).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(error ?: message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp,
            lineHeight = 20.sp, textAlign = TextAlign.Center)
        if (error != null) TextButton(onClick = retry) { Text("重试", color = CodaRed, fontSize = 15.sp) }
    }
}

@Composable
private fun HomeProgress(height: Dp, label: String) {
    Box(Modifier.fillMaxWidth().heightIn(min = height).semantics { contentDescription = label },
        contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(24.dp), color = CodaRed, strokeWidth = 2.dp)
    }
}

@Composable
private fun HomeLoadingCrossfade(loading: Boolean, content: @Composable (Boolean) -> Unit) {
    Crossfade(loading, animationSpec = CodaMotion.fade(), label = "推荐加载", content = content)
}

@Composable
internal fun SearchSongSkeleton(width: Dp, wide: Boolean, rows: Int) {
    HomeSongSkeleton(HomeLayout(catalogInset(wide), width, wide), rows, label = "正在搜索歌曲")
}

@Composable
private fun HomeSongSkeleton(layout: HomeLayout, rows: Int = 3, label: String = "正在加载歌曲") {
    val width = layout.trackColumnWidth(hasMoreColumns = true)
    val columns = ceil((layout.available / (HomeSongColumnWidth + 24.dp)).toDouble()).toInt().coerceAtLeast(1) + 1
    HomeShimmer(label) {
        LazyRow(contentPadding = PaddingValues(horizontal = layout.trackInset), userScrollEnabled = false,
            horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            items(columns) {
                Column(Modifier.width(width), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    repeat(rows) {
                        Row(Modifier.fillMaxWidth().height(homeTrackHeight()).padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            HomePlaceholder(Modifier.size(homeTrackArtworkSize()), ContinuousArtworkShape(6.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                HomePlaceholder(Modifier.fillMaxWidth().height(20.dp), ContinuousArtworkShape(4.dp))
                                HomePlaceholder(Modifier.widthIn(max = 140.dp).fillMaxWidth().height(16.dp),
                                    ContinuousArtworkShape(4.dp))
                            }
                            HomePlaceholder(Modifier.width(30.dp).height(10.dp), ContinuousArtworkShape(3.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeFeatureSkeleton(layout: HomeLayout) {
    HomeShimmer("正在加载推荐卡片") {
        LazyRow(contentPadding = PaddingValues(horizontal = layout.inset), userScrollEnabled = false,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items(6) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    repeat(2) { HomePlaceholder(Modifier.size(CatalogCoverSize), HomeCoverShape) }
                }
            }
        }
    }
}

@Composable
private fun HomeCoverSkeleton(layout: HomeLayout, circular: Boolean) {
    HomeShimmer(if (circular) "正在加载推荐歌手" else "正在加载新碟") {
        LazyRow(contentPadding = PaddingValues(horizontal = layout.inset), userScrollEnabled = false,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items(6) { HomeCoverPlaceholder(circular, CatalogCoverSize) }
        }
    }
}

@Composable
private fun HomeCoverPlaceholder(circular: Boolean, width: Dp, continuing: Boolean = false) {
    Column(Modifier.width(width), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HomePlaceholder(Modifier.size(width), if (circular) CircleShape else HomeCoverShape)
        HomePlaceholder(Modifier.width(if (continuing) width * .8f else width)
            .height(if (continuing) 16.dp else 14.dp), ContinuousArtworkShape(4.dp))
        HomePlaceholder(Modifier.width(if (continuing) width * .6f else 100.dp)
            .height(if (continuing) 12.dp else 11.dp), ContinuousArtworkShape(4.dp))
    }
}

private val LocalHomeShimmer = compositionLocalOf<State<Float>?> { null }

@Composable
private fun HomeShimmer(label: String, content: @Composable () -> Unit) {
    val sweep = if (LocalPhoneTabVisible.current && !LocalPlayerCoversHome.current && !LocalReducedMotion.current) {
        rememberInfiniteTransition(label = "推荐骨架").animateFloat(
            initialValue = -.6f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 1500, easing = LinearEasing)),
            label = "扫光",
        )
    } else null
    CompositionLocalProvider(LocalHomeShimmer provides sweep) {
        Box(Modifier.clearAndSetSemantics { contentDescription = label }) { content() }
    }
}

@Composable
private fun HomePlaceholder(modifier: Modifier, shape: Shape) {
    val tint = MaterialTheme.colorScheme.onSurface
    val sweep = LocalHomeShimmer.current
    Box(modifier.clip(shape).background(tint.copy(alpha = .06f)).drawWithCache {
        val sweepWidth = size.width * .6f
        val brush = Brush.horizontalGradient(listOf(Color.Transparent, tint.copy(alpha = .08f), Color.Transparent),
            endX = sweepWidth)
        onDrawBehind {
            if (sweep != null) translate(left = size.width * sweep.value) {
                drawRect(brush, size = Size(sweepWidth, size.height))
            }
        }
    })
}
