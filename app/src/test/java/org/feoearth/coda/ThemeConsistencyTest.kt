package org.feoearth.coda

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.*
import org.junit.Test

class ThemeConsistencyTest {
    private val forcedDarkPlayer = CodaNight.copy(
        primary = Color.White,
        onPrimary = Color.Black,
        onSurfaceVariant = Color(0xFFBFBFC5),
    )

    @Test
    fun darkAppearanceFollowsActiveColorSchemeAcrossLightDarkAndForcedDarkPlayer() {
        assertFalse(CodaDay.isDarkAppearance())
        assertTrue(CodaNight.isDarkAppearance())
        assertTrue(forcedDarkPlayer.isDarkAppearance())
    }

    @Test
    fun settingsCardsMaintainHighContrastAcrossAllThemesAndLayouts() {
        val schemes = listOf(
            "light" to CodaDay,
            "dark" to CodaNight,
            "forced-dark-player" to forcedDarkPlayer,
        )
        for ((name, scheme) in schemes) {
            for (wide in listOf(false, true)) {
                val tokens = resolveSettingsThemeColors(scheme, wide)
                if (scheme.isDarkAppearance()) {
                    assertTrue("$name wide=$wide card must be dark", tokens.card.luminance() < 0.1f)
                    assertTrue("$name wide=$wide background must be dark", tokens.background.luminance() < 0.1f)
                } else {
                    assertTrue("$name wide=$wide card must be light", tokens.card.luminance() > 0.8f)
                }
                val primaryContrast = contrastRatio(tokens.onCard, tokens.card)
                val secondaryContrast = contrastRatio(tokens.onCardSecondary, tokens.card)
                assertTrue("$name wide=$wide primary contrast too low: $primaryContrast", primaryContrast >= 7.0)
                assertTrue("$name wide=$wide secondary contrast too low: $secondaryContrast", secondaryContrast >= 4.5)
                assertNotEquals("$name wide=$wide divider must differ from card", tokens.card, tokens.divider)
                assertNotEquals("$name wide=$wide switch track must differ from card", tokens.card, tokens.switchTrackOff)
                assertNotEquals("$name wide=$wide progress must differ from card", tokens.card, tokens.progress)
            }
        }
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val l1 = maxOf(a.luminance(), b.luminance()).toDouble()
        val l2 = minOf(a.luminance(), b.luminance()).toDouble()
        return (l1 + 0.05) / (l2 + 0.05)
    }
}
