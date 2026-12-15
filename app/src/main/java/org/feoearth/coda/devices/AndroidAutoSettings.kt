// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Session owners publish only verified connections. Each integration owns its own leases.
 * Tokens are private to a service lifetime, never a device address, package or media id. */
internal class MediaHostConnection {
    private val owners = mutableSetOf<Any>()
    private val active = MutableStateFlow(false)
    val connected = active.asStateFlow()

    @Synchronized fun update(owner: Any, attached: Boolean) {
        if (attached) owners.add(owner) else owners.remove(owner)
        active.value = owners.isNotEmpty()
    }
}

internal data class AutoPreferences(
    val order: List<String> = carTabs.map(CarRow::id),
    val hidden: Set<String> = emptySet(),
    val quality: AudioQuality? = null,
) {
    fun normalized(): AutoPreferences {
        val available = carTabs.map(CarRow::id)
        val ordered = (order.filter { it in available } + available).distinct()
        val excluded = hidden.intersect(available.toSet())
        return AutoPreferences(
            ordered, if (excluded.size == ordered.size) excluded - ordered.first() else excluded,
            quality?.preferenceGroup?.takeIf { it in AudioQualityPolicy.settings },
        )
    }

    fun tabs(): List<CarRow> = order.mapNotNull { id ->
        if (id in hidden) null else carTabs.firstOrNull { it.id == id }
    }
}

internal object AndroidAutoSettings {
    const val COLUMNS = "devices.auto.columns"
    private const val QUALITY = "devices.auto.quality"
    private val host = MediaHostConnection()
    val connected = host.connected

    fun updateConnection(owner: Any, attached: Boolean) = host.update(owner, attached)

    fun read(preferences: SharedPreferences): AutoPreferences {
        val columns = preferences.getString(COLUMNS, null).orEmpty().split(',')
        return AutoPreferences(
            order = columns.map { it.removePrefix("-") },
            hidden = columns.filter { it.startsWith('-') }.mapTo(mutableSetOf()) { it.drop(1) },
            quality = AudioQuality.parse(preferences.getString(QUALITY, null)),
        ).normalized()
    }

    fun save(preferences: SharedPreferences, value: AutoPreferences) {
        val normalized = value.normalized()
        val columns = normalized.order.joinToString(",") { if (it in normalized.hidden) "-$it" else it }
        preferences.edit().putString(COLUMNS, columns).putString(QUALITY, normalized.quality?.wire).apply()
    }

    // Evaluated only for the playback service's next resolution. No writes to the phone's
    // network targets or sync settings, no change to a running deck or a download.
    fun playbackPreference(preferences: SharedPreferences, context: Context): PlaybackPreference {
        if (connected.value) {
            AudioQuality.parse(preferences.getString(QUALITY, null))?.let { tier ->
                return PlaybackPreference(tier.preferenceGroup, highest = false,
                    sourceMode = PlaybackPreferenceStore.sourceMode(preferences))
            }
        }
        return currentQualityPreference(preferences, context)
    }
}
