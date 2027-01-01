// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.core.spring
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

internal fun animationsEnabled(resolver: android.content.ContentResolver): Boolean =
    if (android.os.Build.VERSION.SDK_INT >= 26) ValueAnimator.areAnimatorsEnabled()
    else Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

internal val LocalReducedMotion = compositionLocalOf {
    android.os.Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()
}

internal object CodaMotion {
    @Composable
    fun <T> fade(): androidx.compose.animation.core.FiniteAnimationSpec<T> =
        if (LocalReducedMotion.current) androidx.compose.animation.core.snap() else androidx.compose.animation.core.tween(150)

    val press = spring<Float>(dampingRatio = .81f, stiffness = 650f)
    val settle = spring<Float>(dampingRatio = .84f, stiffness = 360f, visibilityThreshold = .001f)
    val thumb = spring<Float>(dampingRatio = .87f, stiffness = 780f, visibilityThreshold = .001f)
}

@Composable
internal fun Modifier.codaPlacement(scope: LazyItemScope): Modifier =
    if (LocalReducedMotion.current) this else with(scope) {
        this@codaPlacement.animateItem(
            fadeInSpec = null, placementSpec = spring(dampingRatio = .91f, stiffness = 475f), fadeOutSpec = null,
        )
    }

@Composable
internal fun observeReducedMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    var reduced by remember { mutableStateOf(!animationsEnabled(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduced = !animationsEnabled(resolver)
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return reduced
}
