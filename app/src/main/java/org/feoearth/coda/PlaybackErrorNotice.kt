// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.*

@Composable
internal fun PlaybackErrorNotice(model: CodaModel, snackbar: SnackbarHostState) {
    val message = model.playbackError ?: return
    val track = model.current
    val quality = model.playbackQuality
    val item = quality.item
    val issue = PlaybackFailures.issue(item, message)
    if (!RuntimeSafety.mode.extensions || issue == null || item == null || track == null ||
        quality.trackId != track.id || issue == PlaybackRouteIssue.MissingIdentity) {
        LaunchedEffect(message) { snackbar.showSnackbar(message) }
        return
    }
    val openPlugin = LocalPluginAction.current
    val plugins = issue == PlaybackRouteIssue.NoProvider && openPlugin != null
    var picker by remember(item, message) { mutableStateOf(false) }
    // Queue entries can repeat a track. Check the live resource after the user acts on a queued toast.
    fun current() = RuntimeSafety.mode.extensions && model.playbackError == message &&
        model.playbackSources.currentFailure(item, track) && PlaybackFailures.issue(item, message) == issue
    LaunchedEffect(item, message) {
        if (snackbar.showSnackbar(message, actionLabel = if (plugins) "检查插件" else "选择音源",
                duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed && current()) {
            if (plugins) openPlugin?.invoke(null, SettingsPage.Plugins) else picker = true
        }
    }
    if (picker && current()) PlaybackSourcePicker(model, track) { picker = false }
}
