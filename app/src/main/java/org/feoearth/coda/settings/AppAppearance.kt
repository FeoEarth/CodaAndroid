// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

internal enum class AppAppearance(val title: String) {
    System("跟随系统"), Light("浅色"), Dark("深色");

    fun dark(systemDark: Boolean) = when (this) {
        System -> systemDark
        Light -> false
        Dark -> true
    }
}

private const val APPEARANCE = "appearance.theme"

@Stable
internal class AppearanceChoice(private val prefs: SharedPreferences) {
    private fun read(): AppAppearance {
        val stored = prefs.getString(APPEARANCE, null)
        return AppAppearance.entries.firstOrNull { it.name == stored } ?: AppAppearance.System
    }

    var selection by mutableStateOf(read())
        private set

    fun select(value: AppAppearance) {
        prefs.edit().putString(APPEARANCE, value.name).apply()
    }

    fun refresh() { selection = read() }
}

internal val LocalAppAppearance = staticCompositionLocalOf<AppearanceChoice> { error("CodaTheme missing") }

@Composable
internal fun rememberAppAppearance(): AppearanceChoice {
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { Library(context).preferences }
    val choice = remember(prefs) { AppearanceChoice(prefs) }
    DisposableEffect(choice) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == APPEARANCE || key == null) choice.refresh()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        choice.refresh()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return choice
}
