// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongCommentsColumnTest {
    @Test fun missingSourceStaysSelectedUntilLeavingThenDimsAndLocks() {
        val current = CommentPlatformState.of(selected = true, missing = true)
        assertEquals("已选中", current.description)
        assertEquals(1f, current.opacity)
        val missing = CommentPlatformState.of(selected = false, missing = true)
        assertEquals("暂无此歌曲", missing.description)
        assertEquals(.2f, missing.opacity)
        assertFalse(missing.enabled(active = true, submitting = false))
    }

    @Test fun availableSourceCannotSwitchDuringSubmissionOrFromHiddenPage() {
        val state = CommentPlatformState.of(selected = false, missing = false)
        assertEquals(.5f, state.opacity)
        assertFalse(state.enabled(active = true, submitting = true))
        assertFalse(state.enabled(active = false, submitting = false))
        assertTrue(state.enabled(active = true, submitting = false))
    }

    @Test fun readAndWriteAvailabilityFollowSelectedAccountAndLoginCapability() {
        val guest = CommentAccess(loggedIn = false, supportsLogin = false, requiresLogin = false)
        assertFalse(guest.loginRequired)
        assertFalse(guest.canParticipate)
        val gated = guest.copy(supportsLogin = true, requiresLogin = true)
        assertTrue(gated.loginRequired)
        assertTrue(gated.canParticipate)
        val signedIn = gated.copy(loggedIn = true, supportsLogin = false)
        assertFalse(signedIn.loginRequired)
        assertTrue(signedIn.canParticipate)
    }
}
