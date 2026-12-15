// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.highlight.HighlightStyle
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

// In dp. The refracting band and the distance it bends the image are independent.
// Reference: Kyant0/AndroidLiquidGlass catalog, LiquidButton, BottomTabs, Toggle and Slider.
internal enum class GlassRole(
    val blur: Float, val thickness: Float, val displacement: Float, val face: Float, val shadow: Int,
) {
    Floating(8f, 24f, 24f, .19f, 10),
    Sidebar(12f, 20f, 22f, .29f, 10),
    Control(2f, 12f, 24f, .07f, 4),
    Search(0f, 0f, 0f, .05f, 0),
    Selection(3f, 10f, 14f, .12f, 4),
    Segment(2f, 8f, 12f, .35f, 3),
    Handle(1.5f, 5f, 10f, .30f, 4),
    PlayerThumb(1f, 10f, 14f, .14f, 4),
    Menu(16f, 14f, 22f, .54f, 12),
    Toast(12f, 10f, 17f, .53f, 8),
    // Keep form labels legible over saturated artwork, with a narrow, quiet lens at the edge.
    LoginPanel(14f, 5f, 3f, .89f, 10),
    Panel(18f, 16f, 24f, .59f, 14);

    val thumb get() = this == Handle || this == PlayerThumb
    val movable get() = thumb || this == Segment || this == Selection
}

// Search stays a neutral, flat tint at every tier. Avoid creating sample layers
// or tracking pointer highlights while editing a functional text field.
internal fun searchFieldFill(colors: androidx.compose.material3.ColorScheme, opaque: Boolean): Color {
    val face = colors.onSurface.copy(alpha = GlassRole.Search.face + if (colors.isDarkAppearance()) .035f else 0f)
    return if (opaque) face.compositeOver(colors.surface) else face
}

internal data class GlassOptics(val blur: Float, val height: Float, val amount: Float, val disperse: Boolean)

internal fun GlassRole.optics(minSideDp: Float, tier: GlassTier, press: Float): GlassOptics {
    val lift = press.coerceIn(0f, 1.24f)
    val radius = minSideDp.coerceAtLeast(0f) / 2f
    val band = if (tier.usesLens) minOf(thickness * (1f + .08f * lift), radius * .9f) else 0f
    // Limit the resting bend first so a small handle still has room to respond.
    val bend = minOf(minOf(displacement, radius * 1.35f) * (1f + .18f * lift), band * 2f)
    val full = tier == GlassTier.Full
    val softening = if (thumb) 1f - .68f * lift else 1f - .12f * lift
    return GlassOptics(blur * softening * if (tier == GlassTier.Reduced) .78f else 1f,
        band, bend * if (full) 1f else .68f, full && (thumb || this == GlassRole.Selection))
}

@OptIn(ExperimentalHazeApi::class)
@Composable
internal fun Modifier.glassMaterial(
    shape: Shape, role: GlassRole, scene: GlassScene?, underlay: GlassScene?, tint: Color,
    light: () -> Offset, glow: () -> Float,
): Modifier {
    val controller = LocalGlassController.current
    val runtime = controller?.runtime ?: GlassRuntime()
    val requested = if (runtime.resumed && !runtime.reduceTransparency) runtime.tier else GlassTier.Translucent
    // A paused scene still supplies its last published input. Change its optics
    // together with the capture, including when a popup lives in another window.
    val tier = if (requested.usesBackdrop) scene?.recording?.materialTier ?: requested else requested
    val colors = MaterialTheme.colorScheme
    if (role == GlassRole.Search) {
        val fill = searchFieldFill(colors, runtime.reduceTransparency)
        return clip(shape).drawBehind { drawRect(fill) }
    }
    val dark = colors.background.luminance() < .5f
    val base = glassPanelBase(dark)
    val face = when {
        tint != Color.Unspecified -> tint
        role.thumb -> Color.White.copy(alpha = role.face)
        role == GlassRole.Segment -> (if (dark) Color(0xFF87878E) else Color.White).copy(alpha = role.face)
        role == GlassRole.Selection || role == GlassRole.Control ->
            colors.onSurface.copy(alpha = role.face + if (dark) .06f else 0f)
        else -> base.copy(alpha = role.face + if (dark) .06f else 0f)
    }
    val fallback = when {
        role.thumb -> Color.White.copy(alpha = if (runtime.reduceTransparency) 1f else .88f)
        role == GlassRole.Segment -> face.copy(alpha = if (runtime.reduceTransparency) 1f else .82f)
        runtime.reduceTransparency -> face.compositeOver(base)
        role == GlassRole.LoginPanel -> base.copy(alpha = .96f)
        role == GlassRole.Selection || role == GlassRole.Control -> face
        else -> base.copy(alpha = .93f)
    }
    if (RuntimeSafety.mode.simpleGraphics) {
        val fill = if (role.thumb) Color.White else fallback.compositeOver(base)
        return clip(shape).drawBehind { drawRect(fill) }
    }
    if (LocalGlassMetricsVisible.current && controller != null) DisposableEffect(controller) {
        controller.surfaceOpened()
        onDispose { controller.surfaceClosed() }
    }

    val useLens = tier.usesLens && shape is CornerBasedShape
    // Reserve the maximum lens footprint up front. A press changes only the shader uniforms.
    val padding = with(LocalDensity.current) {
        val reserveLens = useLens || (requested.usesLens && shape is CornerBasedShape)
        (maxOf(role.blur, if (reserveLens) role.displacement * 1.23f else 0f) + 2f).dp.toPx()
    }
    val sample = rememberGlassSample(scene?.recording?.takeIf { tier.usesBackdrop }, padding)
    val below = rememberGlassSample(underlay?.recording?.takeIf { sample != null && underlay !== scene }, padding)
    val backdrop = when {
        sample == null -> null
        below == null -> sample.backdrop
        else -> rememberCombinedBackdrop(below.backdrop, sample.backdrop)
    }
    val haze = scene?.haze?.takeIf { tier == GlassTier.Haze }
    val motion = !LocalReducedMotion.current
    val material = when {
        backdrop != null -> {
            val shadow = remember(role) { Shadow(radius = role.shadow.dp,
                color = Color.Black.copy(alpha = if (role.thumb) .05f else .09f)) }
            val rim = remember(role, useLens) {
                when {
                    !useLens -> Highlight.Plain
                    role == GlassRole.LoginPanel -> Highlight.Plain
                    role.thumb -> Highlight.Ambient.copy(width = .4.dp, blurRadius = .2.dp)
                    else -> Highlight.Default
                }
            }
            val enhance = tier == GlassTier.Full && !role.movable && role != GlassRole.LoginPanel
            drawBackdrop(backdrop, shape = { shape }, effects = {
                val optics = role.optics(size.minDimension / density, tier, if (motion) glow() else 0f)
                try {
                    if (enhance) vibrancy()
                    blur(optics.blur.dp.toPx())
                } catch (_: RuntimeException) {
                    controller?.effectFailed(lens = false)
                }
                if (useLens) try {
                    lens(optics.height.dp.toPx(), optics.amount.dp.toPx(),
                        depthEffect = enhance,
                        chromaticAberration = optics.disperse)
                } catch (_: RuntimeException) {
                    controller?.effectFailed(lens = true)
                }
            }, highlight = {
                val lift = if (useLens && motion) glow().coerceIn(0f, 1f) else 0f
                if (lift == 0f || role.thumb) rim
                else rim.copy(style = HighlightStyle.Default(angle = 45f + (light().x - light().y) * lift * 24f,
                    falloff = 1f + lift * .4f))
            }, shadow = { shadow },
                innerShadow = if (useLens && role.movable) ({
                    InnerShadow(radius = if (role.thumb) 4.dp else 6.dp, alpha = .4f + .45f * glow().coerceIn(0f, 1f))
                }) else null,
                onDrawSurface = {
                    val transmission = if (role.movable) .55f else .21f
                    drawRect(face, alpha = 1f - transmission * glow().coerceIn(0f, 1f))
                })
        }
        haze != null -> {
            val style = remember(role, base, fallback, face) {
                HazeStyle(backgroundColor = base, tint = HazeTint(face),
                    blurRadius = role.blur.dp, noiseFactor = .012f, fallbackTint = HazeTint(fallback))
            }
            clip(shape).hazeEffect(haze, style) { inputScale = HazeInputScale.Fixed(.5f) }
        }
        else -> clip(shape).drawBehind { drawRect(fallback) }
    }
    return material.then(sample?.modifier ?: Modifier).then(below?.modifier ?: Modifier)
}
