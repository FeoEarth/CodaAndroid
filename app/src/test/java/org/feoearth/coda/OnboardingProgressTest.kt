package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingProgressTest {
    @Test
    fun signInCannotCompleteBeforeDisclaimerAcceptance() {
        val fresh = OnboardingProgress()

        assertEquals(OnboardingStep.Disclaimer, fresh.nextStep)
        assertEquals(fresh, fresh.finishSignIn())
    }

    @Test
    fun acceptingDisclaimerLeavesSignInPendingAcrossRelaunch() {
        val accepted = OnboardingProgress().acceptDisclaimer()
        val restored = OnboardingProgress(accepted.acceptedDisclaimerVersion, accepted.signInStepCompleted)

        assertEquals(Disclaimer.VERSION, restored.acceptedDisclaimerVersion)
        assertFalse(restored.signInStepCompleted)
        assertEquals(OnboardingStep.SignIn, restored.nextStep)
    }

    @Test
    fun completingOrSkippingSignInFinishesTheGuide() {
        val finished = OnboardingProgress().acceptDisclaimer().finishSignIn()

        assertTrue(finished.signInStepCompleted)
        assertNull(finished.nextStep)
        assertEquals(finished, finished.finishSignIn())
    }

    @Test
    fun anExistingAccountStillNeedsToAcceptTheCurrentDisclaimer() {
        val existing = OnboardingProgress(signInStepCompleted = true)

        assertEquals(OnboardingStep.Disclaimer, existing.nextStep)
        assertNull(existing.acceptDisclaimer().nextStep)
    }

    @Test
    fun newDisclaimerVersionsKeepThePreviousSignInDecision() {
        val outdated = OnboardingProgress(Disclaimer.VERSION - 1, signInStepCompleted = true)
        val newer = OnboardingProgress(Disclaimer.VERSION + 1, signInStepCompleted = true)

        assertEquals(OnboardingStep.Disclaimer, outdated.nextStep)
        assertNull(outdated.acceptDisclaimer().nextStep)
        assertEquals(newer, newer.acceptDisclaimer())
    }
}
