// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w320dp-h720dp-port-mdpi")
class DisclaimerViewTest : CodaSettingsComposeFixture() {
    @Test fun previousTermsRequireExplicitAcceptanceWithoutRepeatingSignIn() {
        var progress = OnboardingProgress(acceptedDisclaimerVersion = 4, signInStepCompleted = true)
        var declined = false
        assertEquals(OnboardingStep.Disclaimer, progress.nextStep)
        render(false, content = {
            DisclaimerPage(onDismiss = { declined = true }, onAgree = { progress = progress.acceptDisclaimer() })
        }) {
            awaitLabel("不同意").press()
            assertTrue(declined)
            assertEquals(4, progress.acceptedDisclaimerVersion)
            nodes().single { "同意并继续" in it.labels }.press()
            assertEquals(5, progress.acceptedDisclaimerVersion)
            assertNull(progress.nextStep)
        }
    }

    @Test fun readOnlyPageShowsTheSixClausesAndOnlyOffersClose() {
        var closed = false
        render(false, content = { DisclaimerPage(onDismiss = { closed = true }) }) {
            awaitLabel(Disclaimer.TITLE)
            val labels = nodes().flatMap { it.labels }
            assertEquals(listOf("1. 软件性质", "2. 插件与音源", "3. 版权与用途", "4. 隐私", "5. 免责", "6. 其他"),
                labels.filter { it.firstOrNull()?.isDigit() == true })
            assertFalse(labels.any { "同意并继续" in it || "不同意" in it })
            nodes().single { "关闭" in it.labels }.press()
            assertTrue(closed)
        }
    }
}
