// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** One gesture owner, so releasing a long press cannot also open the overview. */
@Composable
internal fun SettingsGear(
    open: (SettingsPage) -> Unit,
    modifier: Modifier = Modifier,
    icon: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onBackground,
) {
    Box(modifier.size(48.dp).clip(CircleShape).combinedClickable(
        role = Role.Button,
        onLongClickLabel = stringResource(R.string.nav_diagnostics),
        onLongClick = { open(SettingsPage.Diagnostics) },
        onClick = { open(SettingsPage.Overview) },
    ), contentAlignment = Alignment.Center) {
        Icon(Icons.Outlined.Settings, stringResource(R.string.nav_settings), icon, tint = tint)
    }
}
