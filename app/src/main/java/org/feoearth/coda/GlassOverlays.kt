// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.dismiss
import kotlinx.coroutines.delay
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

internal val LocalCodaToasts = staticCompositionLocalOf<SnackbarHostState?> { null }

@Composable
internal fun rememberCodaToast(): (String) -> Unit {
    val host = LocalCodaToasts.current
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    return remember(host, context, scope) {
        { message ->
            if (host == null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            else scope.launch { host.showSnackbar(message, duration = SnackbarDuration.Short) }
        }
    }
}

@Composable
internal fun GlassToastHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    val current = state.currentSnackbarData
    val accessibility = LocalAccessibilityManager.current
    val reduced = LocalReducedMotion.current
    LaunchedEffect(current, accessibility) {
        val data = current ?: return@LaunchedEffect
        val duration = when (data.visuals.duration) {
            SnackbarDuration.Short -> 4000L
            SnackbarDuration.Long -> 10000L
            SnackbarDuration.Indefinite -> return@LaunchedEffect
        }
        delay(accessibility?.calculateRecommendedTimeoutMillis(duration, containsText = true,
            containsControls = data.visuals.actionLabel != null) ?: duration)
        data.dismiss()
    }
    AnimatedContent(current, modifier.padding(horizontal = 16.dp).widthIn(max = 460.dp),
        transitionSpec = {
            if (reduced) (EnterTransition.None togetherWith ExitTransition.None).using(null)
            else (fadeIn(tween(130)) togetherWith fadeOut(tween(120))).using(null)
        }, contentAlignment = Alignment.TopCenter, label = "Toast") { data ->
        if (data == null) return@AnimatedContent
        CompatibleGlassSurface(Modifier.semantics {
            liveRegion = LiveRegionMode.Polite
            dismiss { data.dismiss(); true }
        }, ContinuousGlassShape(16.dp),
            GlassRole.Toast, blocksTouches = data.visuals.actionLabel != null) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(data.visuals.message, Modifier.weight(1f, fill = false), color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, lineHeight = 18.sp,
                    fontWeight = FontWeight.Medium)
                data.visuals.actionLabel?.let { label -> TextButton(onClick = data::performAction) { Text(label) } }
            }
        }
    }
}

@Composable
internal fun CodaThemedDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val shapes = MaterialTheme.shapes
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        RegisterTvOverlayWindow(enabled = LocalTvEnvironment.current.active)
        GlassDialogMetrics()
        MaterialTheme(colorScheme = scheme, typography = typography, shapes = shapes) {
            CompositionLocalProvider(LocalContentColor provides glassContentColor(scheme),
                LocalGlassSampling provides { true }, LocalInlineGlass provides null) {
                if (LocalTvEnvironment.current.active) {
                    TvOverlayBox(propagateMinConstraints = true) { content() }
                } else content()
            }
        }
    }
}

@Composable
internal fun GlassPlaylistWindow(
    title: String, dismiss: () -> Unit, actions: (@Composable RowScope.(close: () -> Unit) -> Unit)? = null,
    headerAction: (@Composable () -> Unit)? = null, motion: PanelMotion = rememberPanelMotion(dismiss),
    content: @Composable ColumnScope.() -> Unit,
) {
    TrackCodaOverlayVisibility()
    CodaThemedDialog(onDismissRequest = motion.close) {
        CompatibleGlassSurface(Modifier.widthIn(max = 460.dp).fillMaxWidth().blockWhileClosing(motion).graphicsLayer {
            val fraction = motion.progress.value
            alpha = fraction
            scaleX = .94f + .06f * fraction
            scaleY = scaleX
            translationY = (1f - fraction) * 14.dp.toPx()
        }.semantics { paneTitle = title },
            ContinuousGlassShape(26.dp), GlassRole.Panel, sampleSurface = !LocalTvEnvironment.current.lowEndTv, blocksTouches = true) {
            val cardColor = LocalSettingsCardColor.current ?: settingsCardColor(wide = false)
            CompositionLocalProvider(LocalSettingsCardColor provides cardColor) {
                Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), fontSize = 22.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold)
                        headerAction?.invoke()
                        PlaylistControl(Icons.Default.Close, "关闭$title", player = false, click = motion.close)
                    }
                    content()
                    if (actions != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        actions(motion.close)
                    }
                }
            }
        }
    }
}
