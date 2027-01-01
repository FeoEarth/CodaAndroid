// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class TvPlayerRemoteTest {
    @Test fun directionalKeysAreImmediateAndAutoRepeatCannotSkipMultipleSongs() {
        fun input(key: Int, atStart: Boolean = false, held: Boolean = false, fm: Boolean = false) =
            tvPlaybackAction(key, false, atStart, held, fm)
        assertEquals(TvPlaybackAction.Toggle, input(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(TvPlaybackAction.Next, input(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(TvPlaybackAction.Restart, input(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(TvPlaybackAction.Previous, input(KeyEvent.KEYCODE_DPAD_LEFT, atStart = true))
        assertNull(input(KeyEvent.KEYCODE_DPAD_LEFT, fm = true))
        assertNull(input(KeyEvent.KEYCODE_DPAD_RIGHT, held = true))
        assertNull(input(KeyEvent.KEYCODE_ENTER, held = true))
        assertEquals(TvPlaybackAction.Controls, input(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(TvPlaybackAction.More, input(KeyEvent.KEYCODE_MENU))
    }

    @Test fun lyricPreviewSkipsBreaksAppliesOffsetAndKeepsFollowingTheClockOnCancel() {
        val lines = listOf(LyricLine(1000, "甲"), LyricLine(4000, "… … …"), LyricLine(7000, "乙"))
        val nav = TvLyricNavigation(LyricDocument(lines), 42)
        nav.liveIndex = 0
        assertTrue(nav.move(1))
        assertEquals(7000L, nav.target(0))
        assertEquals(6800L, nav.target(200))
        assertEquals(TvPlaybackAction.SeekLine, tvPlaybackAction(KeyEvent.KEYCODE_ENTER, true, false, false, false))
        assertEquals(TvPlaybackAction.LineUp, tvPlaybackAction(KeyEvent.KEYCODE_DPAD_UP, true, false, true, false))
        assertTrue(nav.move(-1))
        assertEquals(0L, nav.target(1200))
        nav.liveIndex = 2
        nav.cancel()
        assertNull(nav.target(0))
        assertTrue(nav.move(-1))
        assertEquals(1000L, nav.target(0))
        assertFalse(TvLyricNavigation(null, 0).move(1))
    }
}
