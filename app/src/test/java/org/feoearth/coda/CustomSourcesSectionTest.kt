// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CustomSourcesSectionTest {
    @Test
    fun pickerAndUpdateLaunchExceptionsShowShortFeedbackButErrorsPropagate() {
        val feedback = mutableListOf<String>()

        runWithRecoverableUiFailure(
            failureMessage = "无法打开文件选择器",
            action = { throw IllegalStateException("no picker available") },
            onFailure = { feedback += it },
        )
        runWithRecoverableUiFailure(
            failureMessage = "无法打开更新链接",
            action = { throw IllegalStateException("no activity available") },
            onFailure = { feedback += it },
        )
        assertEquals(listOf("无法打开文件选择器", "无法打开更新链接"), feedback)

        val fatal = assertThrows(AssertionError::class.java) {
            runWithRecoverableUiFailure(
                failureMessage = "不应显示",
                action = { throw AssertionError("fatal UI error") },
                onFailure = { feedback += it },
            )
        }
        assertEquals("fatal UI error", fatal.message)
        assertEquals(listOf("无法打开文件选择器", "无法打开更新链接"), feedback)
    }
}
