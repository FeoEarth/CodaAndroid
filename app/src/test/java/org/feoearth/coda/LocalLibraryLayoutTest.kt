// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalLibraryLayoutTest {
    @Test fun shortcutsMoveTogetherWhenLabelsNoLongerFit() {
        val add = "添加平台插件".length
        assertFalse(localActionsNeedRow(320f, 1f, add))
        assertTrue(localActionsNeedRow(260f, 1f, add))
        assertTrue(localActionsNeedRow(320f, 1.5f, add))
        assertFalse(localActionsNeedRow(260f, 1f, "管理插件".length))
    }
}
