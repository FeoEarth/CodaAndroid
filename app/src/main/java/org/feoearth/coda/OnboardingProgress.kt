package org.feoearth.coda

internal enum class OnboardingStep { Disclaimer, SignIn }

internal data class OnboardingProgress(
    val acceptedDisclaimerVersion: Int = 0,
    val signInStepCompleted: Boolean = false,
) {
    val nextStep: OnboardingStep?
        get() = when {
            acceptedDisclaimerVersion < Disclaimer.VERSION -> OnboardingStep.Disclaimer
            !signInStepCompleted -> OnboardingStep.SignIn
            else -> null
        }

    fun acceptDisclaimer(): OnboardingProgress = if (nextStep == OnboardingStep.Disclaimer) {
        copy(acceptedDisclaimerVersion = Disclaimer.VERSION)
    } else this

    fun finishSignIn(): OnboardingProgress = if (nextStep == OnboardingStep.SignIn) {
        copy(signInStepCompleted = true)
    } else this

    companion object {
        const val SIGN_IN_COMPLETED_KEY = "onboarding.completed"
    }
}
