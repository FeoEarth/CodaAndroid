// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Bundle
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

@Composable
private fun sleepTimerStatus(full: Boolean = false): String? {
    val timer by PlaybackSleepTimer.state.collectAsStateWithLifecycle()
    return when (val state = timer) {
        SleepTimerState.Off -> null
        SleepTimerState.EndOfTrack -> if (full) "将在当前歌曲结束时停止" else "本曲结束"
        is SleepTimerState.Countdown -> {
            val now by produceState(SystemClock.elapsedRealtime(), state.deadline) {
                while (value < state.deadline) {
                    delay(minOf(state.deadline - value, 1_000L))
                    value = SystemClock.elapsedRealtime()
                }
            }
            val remaining = (state.deadline - now).coerceAtLeast(0L)
            "剩余 ${timeText(remaining + 500L)}"
        }
    }
}

@Composable
internal fun SleepTimerSetting(model: CodaModel) {
    Box {
        val menu = rememberCodaMenuState()
        val status = sleepTimerStatus()
        SettingsLine("睡眠定时", status ?: "关闭", enabled = model.current != null || status != null,
            kind = SettingsRowKind.Menu, action = { menu.open() })
        CodaMenu(menu, "睡眠定时") { SleepTimerOptions(model, menu::dismiss) }
    }
}

@Composable
internal fun SleepTimerMenuItem(model: CodaModel, open: () -> Unit) {
    val status = sleepTimerStatus()
    CodaMenuItem(status?.let { "睡眠定时（$it）" } ?: "睡眠定时", icon = PlayerIcons.Clock,
        enabled = model.current != null || status != null, onClick = open)
}

@Composable
internal fun SleepTimerOptions(model: CodaModel, dismiss: () -> Unit) {
    val status = sleepTimerStatus(full = true)
    val enabled = model.current != null
    fun select(request: Bundle) {
        dismiss()
        model.setSleepTimer(request)
    }
    if (status != null) {
        CodaMenuItem(status, icon = PlayerIcons.Clock, enabled = false) {}
        CodaMenuDivider()
    }
    for (minutes in listOf(15, 30, 45, 60, 90)) {
        CodaMenuItem("$minutes 分钟", enabled = enabled) { select(PlaybackSleepTimer.minutes(minutes)) }
    }
    CodaMenuItem("当前歌曲结束时停止", icon = PlayerIcons.Note, enabled = enabled) {
        select(PlaybackSleepTimer.endOfTrack())
    }
    if (status != null) {
        CodaMenuDivider()
        CodaMenuItem("取消睡眠定时", destructive = true) { select(PlaybackSleepTimer.minutes(0)) }
    }
}
