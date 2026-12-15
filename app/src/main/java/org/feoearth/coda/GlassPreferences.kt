// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import androidx.compose.runtime.*
import androidx.core.content.edit

/** User intent only. Safe to edit without an Activity, window, shader or frame listener. */
@Stable
internal class GlassPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("liquid-glass", Context.MODE_PRIVATE)
    var mode by mutableStateOf(prefs.getString("mode", null).let { key ->
        GlassMode.entries.firstOrNull { it.name == key } ?: GlassMode.Auto
    })
        private set
    var reduceTransparency by mutableStateOf(prefs.getBoolean("reduce-transparency", false))
        private set

    fun select(value: GlassMode) {
        mode = value
        prefs.edit { putString("mode", value.name) }
    }

    fun reduce(value: Boolean) {
        reduceTransparency = value
        prefs.edit { putBoolean("reduce-transparency", value) }
    }
}
