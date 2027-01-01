// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.KeyEvent as AndroidKey
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.*
import kotlinx.coroutines.flow.MutableSharedFlow

/** The preview follows the same display rows as the timed renderer, including inserted interludes. */
internal class TvLyricNavigation(val document: LyricDocument?, val epoch: Long) {
    val rows = lyricDisplayRows(document?.lines.orEmpty())
    var liveIndex = -1
    var selection by mutableStateOf<Int?>(null)
        private set

    fun move(delta: Int): Boolean {
        val from = selection ?: liveIndex
        var index = from + delta
        while (index in rows.indices && (rows[index].isInterlude || rows[index].text.isBlank())) index += delta
        if (index in rows.indices) selection = index
        else if (selection == null && from in rows.indices && !rows[from].isInterlude) selection = from
        return selection != null
    }

    fun target(offset: Long): Long? = selection?.let { (rows[it].time - offset).coerceAtLeast(0L) }
    fun cancel() { selection = null }
}

internal val LocalTvLyricNavigation = compositionLocalOf<TvLyricNavigation?> { null }

internal enum class TvPlaybackAction { Toggle, Previous, Restart, Next, Controls, LineUp, LineDown, SeekLine, CancelLine, More }

/** Map discrete Android keys separately from media keys, which the Activity already handles. */
internal fun tvPlaybackAction(
    code: Int, preview: Boolean, atStart: Boolean, repeated: Boolean, fm: Boolean,
): TvPlaybackAction? = when {
    code == AndroidKey.KEYCODE_MENU -> if (preview) TvPlaybackAction.CancelLine else TvPlaybackAction.More
    TvInputArbiter.isSelectKeyCode(code) -> if (preview) TvPlaybackAction.SeekLine else TvPlaybackAction.Toggle
    code == AndroidKey.KEYCODE_DPAD_UP -> if (preview) TvPlaybackAction.LineUp else TvPlaybackAction.Controls
    code == AndroidKey.KEYCODE_DPAD_DOWN -> TvPlaybackAction.LineDown
    code == AndroidKey.KEYCODE_DPAD_LEFT && !fm -> if (atStart) TvPlaybackAction.Previous else TvPlaybackAction.Restart
    code == AndroidKey.KEYCODE_DPAD_RIGHT -> TvPlaybackAction.Next
    else -> null
}?.takeUnless { repeated && it != TvPlaybackAction.LineUp && it != TvPlaybackAction.LineDown }

/** Only a visible, focused control may consume navigation keys as button presses. */
internal class TvPlayerRemote(initiallyVisible: Boolean) {
    var visible by mutableStateOf(initiallyVisible)
    val interactions = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    fun wake() {
        visible = true
        interactions.tryEmit(Unit)
    }

    fun handle(
        event: KeyEvent, model: CodaModel, lyrics: TvLyricNavigation, hasLyrics: Boolean,
        immersive: Boolean, more: MutableState<Boolean>,
    ): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        val code = event.key.nativeKeyCode
        if (visible) {
            interactions.tryEmit(Unit)
            if (code != AndroidKey.KEYCODE_MENU) return false
            if (immersive) {
                if (event.nativeKeyEvent.repeatCount == 0) visible = false
                return true
            }
        }
        val action = tvPlaybackAction(
            code, lyrics.selection != null, model.clock.position < 3_000L,
            event.nativeKeyEvent.repeatCount > 0, model.personalFmPlaying,
        )
        when (action) {
            TvPlaybackAction.LineUp -> lyrics.move(-1)
            TvPlaybackAction.LineDown -> if (!hasLyrics || !lyrics.move(1)) wake()
            TvPlaybackAction.Controls -> wake()
            TvPlaybackAction.CancelLine -> lyrics.cancel()
            TvPlaybackAction.SeekLine -> {
                if (model.lyricsStore.forTrack(model.current).document === lyrics.document) {
                    lyrics.target(model.lyricOffset)?.let { model.seek(it, lyrics.epoch) }
                }
                lyrics.cancel()
            }
            TvPlaybackAction.Next -> { lyrics.cancel(); model.next() }
            TvPlaybackAction.Previous -> { lyrics.cancel(); model.previous() }
            TvPlaybackAction.Restart -> { lyrics.cancel(); model.seek(0L, lyrics.epoch) }
            TvPlaybackAction.Toggle -> model.togglePlay()
            TvPlaybackAction.More -> { wake(); more.value = true }
            null -> return TvInputArbiter.isDirectionalKeyCode(code) && code != AndroidKey.KEYCODE_BACK
        }
        return true
    }
}
