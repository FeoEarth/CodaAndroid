// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource

internal enum class TvExitMode(@field:StringRes val label: Int) {
    Ask(R.string.tv_exit_ask),
    Background(R.string.tv_exit_background),
    Stop(R.string.tv_exit_stop),
}

/** Only a final Back from TV home is an exit. Home, screen off and other lifecycle changes are not. */
@Composable
internal fun TvPlaybackExitHandler(enabled: Boolean, model: CodaModel) {
    val activity = LocalActivity.current ?: return
    val mode = LocalTvPreferences.current?.exitMode ?: TvExitMode.Ask
    var asking by rememberSaveable { mutableStateOf(false) }

    fun background() {
        asking = false
        if (!activity.isTaskRoot || !activity.moveTaskToBack(true)) activity.finish()
    }

    fun stopAndExit() {
        asking = false
        model.stopPlayback()
        if (activity.isTaskRoot) activity.finishAndRemoveTask() else activity.finish()
    }

    BackHandler(enabled = enabled && (model.playbackRequested || mode == TvExitMode.Stop)) {
        when (mode) {
            TvExitMode.Ask -> asking = true
            TvExitMode.Background -> background()
            TvExitMode.Stop -> stopAndExit()
        }
    }

    if (asking) {
        LiquidGlassAlertDialog(
            onDismissRequest = { asking = false },
            title = stringResource(R.string.tv_exit_question),
            message = stringResource(R.string.tv_exit_hint),
            actions = listOf(
                LiquidDialogAction(stringResource(R.string.tv_exit_background), onClick = ::background),
                LiquidDialogAction(stringResource(R.string.tv_exit_stop), LiquidDialogActionRole.Destructive, onClick = ::stopAndExit),
                LiquidDialogAction(stringResource(R.string.nav_cancel), LiquidDialogActionRole.Cancel) { asking = false },
            ),
            scrollContent = true,
        )
    }
}
