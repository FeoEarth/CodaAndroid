// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.view.View
import android.view.View.MeasureSpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 35], qualifiers = "mdpi")
class DomainToolbarTest {
    @Test fun hostIsCenteredOnWholeBarAndNeverCoversNativeActions() {
        for (rtl in listOf(false, true)) for (overflow in listOf(false, true)) {
            val bar = DomainToolbar(RuntimeEnvironment.getApplication()).apply {
                layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                setNavigationIcon(R.drawable.login_close)
                if (overflow) menu.add("Refresh")
                domain.text = "long.".repeat(15) + "example.org"
            }
            for (width in listOf(319, 480)) {
                bar.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(56, MeasureSpec.EXACTLY))
                bar.layout(0, 0, width, 56)
                assertEquals(width, bar.domain.left + bar.domain.right)
                assertTrue(bar.domain.width > width / 2)
                for (i in 0 until bar.childCount) {
                    val child = bar.getChildAt(i)
                    if (child !== bar.domain && child.width > 0)
                        assertTrue(child.right <= bar.domain.left || child.left >= bar.domain.right)
                }
            }
        }
    }
}
