// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda 0.1.7 FeaturedCard.swift.
package org.feoearth.coda

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val CardWidth = 250.dp
private val CardHeight = 334.dp
private val CardShape = ContinuousArtworkShape(CatalogCoverRadius)
private val TextScrim = Brush.verticalGradient(.55f to Color.Transparent, 1f to Color.Black.copy(.42f))

internal fun featuredCardDescription(provider: MusicProvider, headline: String, detail: String): String =
    listOf(provider.label, headline.safeDisplayText(), detail.safeDisplayText())
        .filterNotNull().filter(String::isNotBlank).joinToString("，")

@Composable
internal fun FeaturedCard(
    provider: MusicProvider,
    headline: String,
    caption: String,
    detail: String,
    cover: String?,
    artwork: FeaturedArtworkLoader,
    onClick: () -> Unit,
    onPlay: () -> Unit,
) {
    val palette = pluginPalette(provider)
    val motionEnabled = !LocalReducedMotion.current
    val menu = rememberCodaMenuState()
    val pressed = remember { MutableInteractionSource() }
    val isPressed by pressed.collectIsPressedAsState()
    val visibleHeadline = headline.safeDisplayText().orEmpty().ifEmpty { provider.label }
    val visibleCaption = caption.safeDisplayText().orEmpty()
    val visibleDetail = detail.safeDisplayText().orEmpty()
    val scale by animateFloatAsState(
        if (isPressed && motionEnabled) .97f else 1f,
        if (motionEnabled) spring(.7f, 500f) else snap(),
        label = "Featured press",
    )
    val description = featuredCardDescription(provider, visibleHeadline, visibleDetail)
    Box(Modifier.size(CardWidth, CardHeight).graphicsLayer { scaleX = scale; scaleY = scale }) {
        Box(
            Modifier
                .fillMaxSize()
                .shadow(10.dp, CardShape, clip = false, ambientColor = Color.Black.copy(.14f), spotColor = Color.Black.copy(.14f))
                .clip(CardShape)
                .background(palette[2])
                .border(.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = .08f), CardShape)
                .combinedClickable(
                    interactionSource = pressed,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                    onLongClickLabel = "播放选项",
                    onLongClick = { menu.open() },
                )
                .clearAndSetSemantics {
                    contentDescription = description
                    customActions = listOf(CustomAccessibilityAction("播放") { onPlay(); true })
                },
        ) {
            FeaturedCoverArtwork(cover, artwork)
            FeaturedMark(provider, Modifier.align(Alignment.TopEnd))
            Column(
                // Leave the existing direct play target accessible on touch screens.
                Modifier.align(Alignment.BottomStart).padding(start = 16.dp, end = 56.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                FeaturedLabel(visibleCaption, 13, 16, .9f)
                FeaturedLabel(visibleHeadline, 17, 20, 1f, FontWeight.SemiBold)
                FeaturedLabel(visibleDetail, 14, 17, .95f)
            }
            FeaturedPlayButton(palette[2], Modifier.align(Alignment.BottomEnd), onPlay)
        }
        CodaMenu(menu, "$visibleHeadline 操作") {
            CodaMenuItem("播放", PlayerIcons.Play) {
                menu.dismiss()
                onPlay()
            }
        }
    }
}

@Composable
internal fun FeaturedCardSkeleton(modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(CardWidth, CardHeight)
            .clip(CardShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .08f))
            .semantics { contentDescription = "正在加载推荐卡片" },
    )
}

@Composable
private fun FeaturedLabel(text: String, size: Int, height: Int, opacity: Float, weight: FontWeight = FontWeight.Normal) {
    Text(
        text,
        color = Color.White.copy(alpha = opacity),
        fontSize = size.sp,
        lineHeight = height.sp,
        fontWeight = weight,
        letterSpacing = 0.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun FeaturedMark(provider: MusicProvider, modifier: Modifier) {
    val shadow = with(LocalDensity.current) { Shadow(Color.Black.copy(.45f), Offset.Zero, 4.dp.toPx()) }
    Row(
        modifier.padding(horizontal = 16.dp).padding(top = 17.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            PlatformMarks[provider],
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = Color.White,
        )
        Text(
            provider.shortLabel,
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                lineHeight = 18.sp,
                letterSpacing = 0.sp,
                shadow = shadow,
            ),
        )
    }
}

@Composable
private fun FeaturedPlayButton(tint: Color, modifier: Modifier, onPlay: () -> Unit) {
    Box(
        modifier
            .padding(9.dp)
            .size(36.dp)
            .shadow(6.dp, CircleShape, clip = false, ambientColor = Color.Black.copy(.2f), spotColor = Color.Black.copy(.2f))
            .clip(CircleShape)
            .background(Color.White)
            .clickable(role = Role.Button, onClick = onPlay, onClickLabel = "播放")
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Icon(PlayerIcons.Play, null, Modifier.size(14.dp).offset(x = 1.dp), tint = tint)
    }
}

@Composable
private fun FeaturedCoverArtwork(cover: String?, loader: FeaturedArtworkLoader) {
    val image = loader.image(cover)
    if (image == null) {
        val tint = MaterialTheme.colorScheme.onSurface
        Box(
            Modifier.size(CardWidth).background(
                Brush.verticalGradient(.78f to tint.copy(.08f), 1f to Color.Transparent),
            ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(PlayerIcons.Note, null, Modifier.size(20.dp), tint = Color.White.copy(.35f))
        }
    } else {
        Box(Modifier.fillMaxSize().drawWithCache {
            val painter = FeaturedArtworkPainter(image, size.width)
            onDrawBehind { drawIntoCanvas { painter.draw(it.nativeCanvas, size.height) } }
        })
    }
    Box(Modifier.fillMaxSize().background(TextScrim))
}
