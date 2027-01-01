// SPDX-License-Identifier: AGPL-3.0-or-later
// Liquid Glass Alert Dialog — inspired by Kyant0/AndroidLiquidGlass DialogContent and Apple iOS 26 Alert.
package org.feoearth.coda

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlinx.coroutines.launch

internal enum class LiquidDialogActionRole {
    Cancel,
    Primary,
    Destructive,
}

@Immutable
internal data class LiquidDialogAction(
    val label: String,
    val role: LiquidDialogActionRole = LiquidDialogActionRole.Primary,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

@Immutable
internal data class LiquidDialogColors(
    val scrim: Color,
    val surfaceTint: Color,
    val fallbackSurface: Color,
    val title: Color,
    val message: Color,
    val primaryFill: Color,
    val primaryContent: Color,
    val destructiveFill: Color,
    val destructiveContent: Color,
    val cancelFill: Color,
    val cancelContent: Color,
    val fieldFill: Color,
    val fieldBorder: Color,
    val fieldFocusedBorder: Color,
)

@Immutable
internal data class LiquidDialogEffectSpec(
    val blurRadiusDp: Float,
    val brightness: Float,
    val saturation: Float,
    val lensHeightMaxDp: Float,
    val lensAmountMaxDp: Float,
    val lensDepthEffect: Boolean,
    val usesBackdrop: Boolean,
    val usesLens: Boolean,
)

internal fun liquidDialogColors(dark: Boolean, reduceTransparency: Boolean = false): LiquidDialogColors {
    val primaryBlue = if (dark) Color(0xFF0091FF) else Color(0xFF0088FF)
    val destructiveRed = if (dark) Color(0xFFFF453A) else Color(0xFFFF3B30)
    val content = if (dark) Color(0xFFF5F5F7) else Color(0xFF111114)
    val baseSurface = if (dark) Color(0xFF1C1C1F) else Color(0xFFFAFAFC)
    return LiquidDialogColors(
        scrim = if (dark) Color(0xFF121212).copy(alpha = 0.56f) else Color(0xFF29293A).copy(alpha = 0.23f),
        surfaceTint = if (dark) Color(0xFF18181B).copy(alpha = 0.52f) else Color(0xFFFAFAFA).copy(alpha = 0.62f),
        fallbackSurface = if (reduceTransparency) baseSurface else baseSurface.copy(alpha = if (dark) 0.94f else 0.96f),
        title = content,
        message = content.copy(alpha = if (dark) 0.80f else 0.74f),
        primaryFill = primaryBlue,
        primaryContent = Color.White,
        destructiveFill = destructiveRed,
        destructiveContent = Color.White,
        cancelFill = content.copy(alpha = if (dark) 0.14f else 0.08f),
        cancelContent = content,
        fieldFill = content.copy(alpha = if (dark) 0.10f else 0.06f),
        fieldBorder = content.copy(alpha = if (dark) 0.16f else 0.12f),
        fieldFocusedBorder = primaryBlue,
    )
}

internal fun liquidDialogEffectSpec(tier: GlassTier, dark: Boolean, reduceTransparency: Boolean): LiquidDialogEffectSpec {
    val effectiveTier = if (reduceTransparency) GlassTier.Translucent else tier
    val isLight = !dark
    val scale = if (effectiveTier == GlassTier.Reduced) 0.78f else 1f
    return LiquidDialogEffectSpec(
        blurRadiusDp = (if (isLight) 16f else 8f) * scale,
        brightness = if (isLight) 0.20f else 0f,
        saturation = if (effectiveTier == GlassTier.Full) 1.50f else 1.25f,
        lensHeightMaxDp = 24f,
        lensAmountMaxDp = if (effectiveTier == GlassTier.Full) 48f else 24f,
        lensDepthEffect = effectiveTier == GlassTier.Full,
        usesBackdrop = effectiveTier.usesBackdrop,
        usesLens = effectiveTier.usesLens,
    )
}

internal fun shouldStackDialogActions(actions: List<LiquidDialogAction>): Boolean {
    if (actions.size != 2) return actions.size > 2
    return actions.any { it.label.length > 6 }
}

internal fun orderedDialogActions(actions: List<LiquidDialogAction>, stacked: Boolean): List<LiquidDialogAction> {
    if (actions.size <= 1) return actions
    val cancels = actions.filter { it.role == LiquidDialogActionRole.Cancel }
    val others = actions.filter { it.role != LiquidDialogActionRole.Cancel }
    return if (stacked) others + cancels else cancels + others
}

@Composable
internal fun LiquidGlassAlertDialog(
    onDismissRequest: () -> Unit,
    title: String,
    message: String? = null,
    actions: List<LiquidDialogAction>,
    maxWidth: Dp = 340.dp,
    dismissOnBackPress: Boolean = true,
    dismissOnClickOutside: Boolean = true,
    scrollContent: Boolean = false,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    TrackCodaOverlayVisibility()
    CodaThemedDialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnBackPress = dismissOnBackPress,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val view = LocalView.current
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.setDimAmount(0f)
        }

        val runtime = LocalGlassController.current?.runtime ?: GlassRuntime()
        val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        val palette = remember(dark, runtime.reduceTransparency) {
            liquidDialogColors(dark, runtime.reduceTransparency)
        }
        val motion = !LocalReducedMotion.current
        val progress = remember { Animatable(if (motion) 0f else 1f) }
        val scrimProgress = remember { Animatable(if (motion) 0f else 1f) }
        var opening by remember(motion) { mutableStateOf(motion) }

        LaunchedEffect(motion) {
            if (!motion) {
                opening = false
                progress.snapTo(1f)
                scrimProgress.snapTo(1f)
            } else {
                opening = true
                launch { scrimProgress.animateTo(1f, tween(180)) }
                progress.animateTo(1f, spring(dampingRatio = 0.78f, stiffness = 520f))
                opening = false
            }
        }

        val shape = remember { ContinuousGlassShape(36.dp) }
        val scrimInteraction = remember { MutableInteractionSource() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val scrimAlpha = palette.scrim.alpha * scrimProgress.value
                    if (scrimAlpha > 0f) drawRect(palette.scrim.copy(alpha = scrimAlpha))
                },
            contentAlignment = Alignment.Center,
        ) {
            // An ancestor clickable merges its descendants, but paneTitle must stay on
            // the dialog. A sibling also prevents blank space inside the card dismissing it.
            if (dismissOnClickOutside) {
                Spacer(
                    Modifier
                        .matchParentSize()
                        .focusProperties { canFocus = false }
                        .clickable(
                            interactionSource = scrimInteraction,
                            indication = null,
                            onClickLabel = "关闭对话框",
                            onClick = onDismissRequest,
                        ),
                )
            }
            val tv = LocalTvEnvironment.current
            val horizontalPad = if (tv.active) maxOf(24.dp, tv.horizontalOverscan) else 24.dp
            val verticalPad = if (tv.active) maxOf(20.dp, tv.verticalOverscan) else 20.dp
            Box(
                modifier = Modifier
                    .systemBarsPadding()
                    .imePadding()
                    .padding(horizontal = horizontalPad, vertical = verticalPad)
                    .widthIn(min = 280.dp, max = maxWidth)
                    .fillMaxWidth()
                    .graphicsLayer {
                        val p = progress.value
                        val scale = 0.92f + 0.08f * p
                        scaleX = scale
                        scaleY = scale
                        alpha = p.coerceIn(0f, 1f)
                    }
                    .semantics { paneTitle = title }
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent()
                        }
                    },
            ) {
                Spacer(
                    Modifier
                        .matchParentSize()
                        .shadow(
                            elevation = 20.dp,
                            shape = shape,
                            clip = false,
                            ambientColor = Color.Black.copy(alpha = if (dark) 0.44f else 0.18f),
                            spotColor = Color.Black.copy(alpha = if (dark) 0.44f else 0.18f),
                        )
                        .clip(shape)
                        .liquidDialogMaterial(shape = shape, dark = dark, palette = palette, opening = opening),
                )

                val cardColor = LocalSettingsCardColor.current ?: settingsCardColor(wide = false)
                CompositionLocalProvider(
                    LocalContentColor provides palette.title,
                    LocalSettingsCardColor provides cardColor,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (scrollContent) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                            .padding(start = 24.dp, top = 24.dp, end = 24.dp, bottom = 20.dp),
                    ) {
                        Text(
                            text = title,
                            color = palette.title,
                            fontSize = 19.sp,
                            lineHeight = 25.sp,
                            fontWeight = FontWeight.SemiBold,
                        )

                        if (!message.isNullOrBlank()) {
                            Spacer(Modifier.heightIn(min = 10.dp))
                            Text(
                                text = message,
                                color = palette.message,
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                            )
                        }

                        if (content != null) {
                            Spacer(Modifier.heightIn(min = 16.dp))
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                content = content,
                            )
                        }

                        if (actions.isNotEmpty()) {
                            Spacer(Modifier.heightIn(min = 20.dp))
                            LiquidDialogActionBar(actions = actions, palette = palette)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiquidDialogActionBar(
    actions: List<LiquidDialogAction>,
    palette: LiquidDialogColors,
) {
    val tv = LocalTvEnvironment.current.active
    val stacked = shouldStackDialogActions(actions)
    val ordered = orderedDialogActions(actions, stacked)
    val initialFocusIndex = remember(ordered) {
        ordered.indexOfFirst { it.enabled && it.role == LiquidDialogActionRole.Cancel }
            .takeIf { it >= 0 }
            ?: ordered.indexOfFirst { it.enabled }
    }
    val defaultFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(tv, initialFocusIndex) {
        if (tv && initialFocusIndex >= 0) {
            kotlinx.coroutines.yield()
            runCatching { defaultFocus.requestFocus() }
        }
    }
    if (ordered.size == 1) {
        LiquidDialogButton(
            action = ordered[0],
            palette = palette,
            modifier = Modifier.fillMaxWidth().then(if (initialFocusIndex == 0) Modifier.focusRequester(defaultFocus) else Modifier),
        )
    } else if (!stacked) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ordered.forEachIndexed { index, action ->
                LiquidDialogButton(
                    action = action,
                    palette = palette,
                    modifier = Modifier.weight(1f).then(if (index == initialFocusIndex) Modifier.focusRequester(defaultFocus) else Modifier),
                )
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ordered.forEachIndexed { index, action ->
                LiquidDialogButton(
                    action = action,
                    palette = palette,
                    modifier = Modifier.fillMaxWidth().then(if (index == initialFocusIndex) Modifier.focusRequester(defaultFocus) else Modifier),
                )
            }
        }
    }
}

@Composable
private fun LiquidDialogButton(
    action: LiquidDialogAction,
    palette: LiquidDialogColors,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val motion = !LocalReducedMotion.current
    val scale by animateFloatAsState(
        targetValue = if (pressed && action.enabled && motion) 0.96f else 1f,
        animationSpec = if (motion) spring(dampingRatio = 0.65f, stiffness = 500f) else snap(),
        label = "LiquidDialogButtonScale",
    )

    val containerColor = when (action.role) {
        LiquidDialogActionRole.Primary -> palette.primaryFill
        LiquidDialogActionRole.Destructive -> palette.destructiveFill
        LiquidDialogActionRole.Cancel -> palette.cancelFill
    }
    val contentColor = when (action.role) {
        LiquidDialogActionRole.Primary -> palette.primaryContent
        LiquidDialogActionRole.Destructive -> palette.destructiveContent
        LiquidDialogActionRole.Cancel -> palette.cancelContent
    }
    val fontWeight = when (action.role) {
        LiquidDialogActionRole.Cancel -> FontWeight.Medium
        LiquidDialogActionRole.Primary, LiquidDialogActionRole.Destructive -> FontWeight.SemiBold
    }

    val tv = LocalTvEnvironment.current.active
    val buttonFocused by interactionSource.collectIsFocusedAsState()
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .graphicsLayer {
                scaleX = if (tv && buttonFocused) 1.04f else scale
                scaleY = if (tv && buttonFocused) 1.04f else scale
            }
            .alpha(if (action.enabled) 1f else 0.42f)
            .clip(CircleShape)
            .background(containerColor)
            .then(
                if (tv && buttonFocused) {
                    Modifier.border(2.2.dp, Color.White.copy(alpha = 0.92f), CircleShape)
                } else Modifier,
            )
            .then(
                if (pressed && action.enabled) {
                    Modifier.background(Color.White.copy(alpha = if (action.role == LiquidDialogActionRole.Cancel) 0.08f else 0.14f))
                } else {
                    Modifier
                }
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = action.enabled,
                role = Role.Button,
                onClick = action.onClick,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = action.label,
            color = contentColor,
            fontSize = 16.sp,
            lineHeight = 20.sp,
            fontWeight = fontWeight,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun LiquidDialogTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    supportingText: String? = null,
    singleLine: Boolean = true,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    qrInputOnTv: Boolean = true,
    httpsOnlyQr: Boolean = false,
) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val runtime = LocalGlassController.current?.runtime ?: GlassRuntime()
    val palette = remember(dark, runtime.reduceTransparency) {
        liquidDialogColors(dark, runtime.reduceTransparency)
    }
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val fieldShape = remember { ContinuousGlassShape(16.dp) }
    val tv = LocalTvEnvironment.current.active
    val allowQr = tv && qrInputOnTv && visualTransformation == VisualTransformation.None
    var showQr by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                color = palette.message,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        BasicTextField(
            modifier = Modifier.tvFieldNavigation(singleLine),
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            interactionSource = interactionSource,
            textStyle = TextStyle(
                color = palette.title,
                fontSize = 15.sp,
                lineHeight = 21.sp,
            ),
            cursorBrush = SolidColor(palette.fieldFocusedBorder),
            decorationBox = { innerTextField ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 46.dp)
                        .clip(fieldShape)
                        .background(palette.fieldFill)
                        .border(
                            width = if (focused) 1.5.dp else 1.dp,
                            color = if (focused) palette.fieldFocusedBorder else palette.fieldBorder,
                            shape = fieldShape,
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty() && !placeholder.isNullOrBlank()) {
                        Text(
                            text = placeholder,
                            color = palette.message.copy(alpha = 0.65f),
                            fontSize = 15.sp,
                            lineHeight = 21.sp,
                            maxLines = if (singleLine) 1 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
            },
        )
        if (allowQr) {
            val bridge = LocalTvRemoteInputBridge.current
            val fieldId = remember { "dialog-field:${System.identityHashCode(onValueChange)}" }
            val currentOnChange by rememberUpdatedState(onValueChange)
            LaunchedEffect(focused, value, bridge) {
                if (bridge != null) {
                    if (focused) {
                        bridge.focus(
                            TvInputTarget(
                                id = fieldId,
                                label = label ?: placeholder ?: "电视输入框",
                                value = value,
                                submitLabel = "填入",
                                isSecret = false,
                                onValue = { currentOnChange(it) },
                                onSubmit = { currentOnChange(it) },
                            ),
                        )
                    } else {
                        bridge.blur(fieldId)
                    }
                    CodaApplication.currentOrNull()?.tvConnect?.notifyInputFocusChanged()
                }
            }
            DisposableEffect(bridge) {
                onDispose {
                    bridge?.blur(fieldId)
                    CodaApplication.currentOrNull()?.tvConnect?.notifyInputFocusChanged()
                }
            }
            TvGlassPillButton(onClick = { showQr = true }) {
                Text(
                    text = androidx.compose.ui.res.stringResource(R.string.tv_connect_phone_input),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        if (!supportingText.isNullOrBlank()) {
            Text(
                text = supportingText,
                color = palette.message.copy(alpha = 0.8f),
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )
        }
    }
    if (showQr) {
        TvQrCompanionDialog(
            mode = TvLanCompanionMode.TextInput,
            httpsOnlyText = httpsOnlyQr,
            promptLabel = label ?: placeholder.orEmpty(),
            onDismiss = { showQr = false },
            onText = { incoming -> onValueChange(incoming) },
        )
    }
}

private class DialogBackdropGate {
    var placed = false
}

@OptIn(ExperimentalHazeApi::class)
@Composable
private fun Modifier.liquidDialogMaterial(
    shape: Shape,
    dark: Boolean,
    palette: LiquidDialogColors,
    opening: Boolean = false,
): Modifier {
    if (RuntimeSafety.mode.simpleGraphics) return clip(shape).background(palette.fallbackSurface.copy(alpha = 1f))
    val controller = LocalGlassController.current
    val runtime = controller?.runtime ?: GlassRuntime()
    val measureFrames = LocalGlassMetricsVisible.current
    val tier = if (runtime.resumed) runtime.tier else GlassTier.Translucent
    val spec = remember(tier, dark, runtime.reduceTransparency) {
        liquidDialogEffectSpec(tier, dark, runtime.reduceTransparency)
    }
    val scene = LocalGlassScene.current

    if (measureFrames && controller != null) {
        DisposableEffect(controller) {
            controller.surfaceOpened()
            onDispose { controller.surfaceClosed() }
        }
    }

    val recording = scene?.recording?.takeIf { spec.usesBackdrop }
    val haze = scene?.haze?.takeIf { !runtime.reduceTransparency && tier == GlassTier.Haze }
    val lensEnabled = spec.usesLens && shape is CornerBasedShape
    val placementGate = remember(recording) { DialogBackdropGate() }
    val outsetDp = maxOf(spec.blurRadiusDp, if (lensEnabled) spec.lensAmountMaxDp else 0f) + 2f +
        if (opening) 28f else 0f
    val sample = rememberGlassSample(
        recording = recording,
        outsetPx = with(LocalDensity.current) { outsetDp.dp.toPx() },
        positionEnabled = {
            if (!opening) true
            else if (!placementGate.placed) {
                placementGate.placed = true
                true
            } else false
        },
    )

    val backdrop = sample?.backdrop
    val baseModifier = when {
        backdrop != null -> {
            drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                highlight = { if (lensEnabled) Highlight.Default else Highlight.Plain },
                shadow = null,
                effects = {
                    try {
                        colorControls(brightness = spec.brightness, saturation = spec.saturation)
                        blur(spec.blurRadiusDp.dp.toPx())
                    } catch (_: RuntimeException) {
                        controller?.effectFailed(lens = false)
                    }
                    if (lensEnabled) {
                        try {
                            val height = minOf(size.minDimension * 0.24f, spec.lensHeightMaxDp.dp.toPx())
                            val amount = minOf(size.minDimension * 0.42f, spec.lensAmountMaxDp.dp.toPx())
                            lens(height, amount, depthEffect = spec.lensDepthEffect)
                        } catch (_: RuntimeException) {
                            controller?.effectFailed(lens = true)
                        }
                    }
                },
                onDrawBehind = { drawRect(palette.fallbackSurface) },
                onDrawSurface = { drawRect(palette.surfaceTint) },
            )
        }

        haze != null -> {
            val hazeBase = if (dark) Color(0xFF1C1C1F) else Color(0xFFFAFAFC)
            val style = remember(hazeBase, palette.fallbackSurface, spec.blurRadiusDp) {
                HazeStyle(
                    backgroundColor = hazeBase,
                    tint = HazeTint(palette.surfaceTint),
                    blurRadius = spec.blurRadiusDp.dp,
                    noiseFactor = 0.012f,
                    fallbackTint = HazeTint(palette.fallbackSurface),
                )
            }
            hazeEffect(haze, style) { inputScale = HazeInputScale.Fixed(0.5f) }
                .liquidDialogRim(shape, dark, highContrast = false)
        }

        else -> {
            drawWithContent {
                drawRect(palette.fallbackSurface)
                drawContent()
            }.liquidDialogRim(shape, dark, highContrast = runtime.reduceTransparency)
        }
    }

    return baseModifier.then(sample?.modifier ?: Modifier)
}

private fun Modifier.liquidDialogRim(
    shape: Shape,
    dark: Boolean,
    highContrast: Boolean,
) = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val rimBrush = Brush.linearGradient(
        listOf(
            Color.White.copy(alpha = if (dark) 0.28f else 0.65f),
            Color.White.copy(alpha = if (dark) 0.06f else 0.14f),
            Color.White.copy(alpha = if (dark) 0.16f else 0.34f),
        )
    )
    val reflection = Brush.linearGradient(
        listOf(
            Color.White.copy(alpha = if (dark) 0.06f else 0.14f),
            Color.White.copy(alpha = 0.01f),
            Color.Black.copy(alpha = if (dark) 0.06f else 0.02f),
        )
    )
    val stroke = Stroke(1.2.dp.toPx())
    onDrawWithContent {
        drawContent()
        if (!highContrast) drawOutline(outline, reflection)
        drawOutline(outline, rimBrush, style = stroke)
    }
}
