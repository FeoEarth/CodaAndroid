// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun SettingsInput(value: String, onValueChange: (String) -> Unit, label: String,
    modifier: Modifier = Modifier, enabled: Boolean = true, keyboard: KeyboardOptions = KeyboardOptions.Default,
    visual: VisualTransformation = VisualTransformation.None,
) {
    val colors = MaterialTheme.colorScheme
    val tv = LocalTvEnvironment.current.active
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val isSecret = visual != VisualTransformation.None
    if (tv) {
        val bridge = LocalTvRemoteInputBridge.current
        val fieldId = remember(label) { "settings-input:${label.hashCode()}:${System.identityHashCode(interaction)}" }
        val latestOnValue by rememberUpdatedState(onValueChange)
        LaunchedEffect(focused, value, bridge, enabled, isSecret) {
            if (bridge != null) {
                if (focused && enabled && !isSecret) {
                    bridge.focus(
                        TvInputTarget(
                            id = fieldId,
                            label = label,
                            value = value,
                            submitLabel = "填入",
                            isSecret = false,
                            onValue = { latestOnValue(it) },
                            onSubmit = { latestOnValue(it) },
                        ),
                    )
                } else {
                    bridge.blur(fieldId)
                }
                CodaApplication.currentOrNull()?.tvConnect?.notifyInputFocusChanged()
            }
        }
        DisposableEffect(bridge, fieldId) {
            onDispose {
                bridge?.blur(fieldId)
                CodaApplication.currentOrNull()?.tvConnect?.notifyInputFocusChanged()
            }
        }
    }
    val shape = RoundedCornerShape(12.dp)
    val frame = if (tv) {
        Modifier
            .clip(shape)
            .background(colors.onSurface.copy(alpha = if (focused) .10f else .045f), shape)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) colors.primary else colors.onSurface.copy(alpha = .14f),
                shape = shape,
            )
    } else Modifier
    BasicTextField(value, onValueChange, modifier.tvFieldNavigation().semantics { contentDescription = label }, enabled = enabled,
        singleLine = true, interactionSource = interaction, keyboardOptions = keyboard, visualTransformation = visual,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary)) { field ->
        Column(Modifier.fillMaxWidth().then(frame).heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, color = if (tv && focused) colors.primary else colors.onSurfaceVariant, fontSize = 11.sp, maxLines = 1)
                if (tv && focused && !isSecret) {
                    Text("可用手机输入", color = colors.primary, fontSize = 11.sp, maxLines = 1)
                }
            }
            field()
        }
    }
}
