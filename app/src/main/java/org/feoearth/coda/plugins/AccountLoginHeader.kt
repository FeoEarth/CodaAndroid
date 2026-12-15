// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
internal fun AccountLoginHeader(title: String, enabled: Boolean, close: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
        Text(title, Modifier.padding(horizontal = 48.dp).semantics { heading() },
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center)
        IconButton(onClick = close, enabled = enabled, modifier = Modifier.align(Alignment.CenterEnd)) {
            Icon(Icons.Default.Close, stringResource(R.string.login_close))
        }
    }
}

@Composable
internal fun loginMethodLabel(method: PluginLoginMethod) = stringResource(when (method) {
    PluginLoginMethod.QR -> R.string.login_method_qr
    PluginLoginMethod.SMS -> R.string.login_method_sms
    PluginLoginMethod.Web -> R.string.login_method_web
})

/** Dispose the previous method immediately. An AnimatedContent exit could keep a poll or OTP session alive. */
@Composable
internal fun LoginTransition(content: @Composable ColumnScope.() -> Unit) {
    val reduced = LocalReducedMotion.current
    val fade = CodaMotion.fade<Float>()
    val transition = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(reduced) { transition.animateTo(1f, fade) }
    Column(Modifier.fillMaxWidth().graphicsLayer {
        alpha = transition.value
    }, horizontalAlignment = Alignment.CenterHorizontally, content = content)
}
