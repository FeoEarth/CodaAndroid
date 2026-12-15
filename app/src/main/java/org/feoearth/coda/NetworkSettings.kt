// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Persisted names and restriction order predate the two visible network modes.
// Auto keeps the Granted policy. Never promote earlier per-origin grants to Compatible.
internal enum class HttpPolicy {
    Strict, Granted, Compatible;

    companion object {
        fun restore(saved: String?): HttpPolicy = entries.find { it.name == saved } ?: Granted
    }
}

internal data class NetworkOptions(
    val http: HttpPolicy = HttpPolicy.Granted,
    // A gate on existing grants. Enabling it does not grant any new CDN or source.
    val audio: Boolean = true,
    val local: Boolean = false,
    val direct: Boolean = false,
    val systemDns: Boolean = false,
    val fakeIp: Boolean = true,
) {
    fun allowsHttp(granted: Boolean, publicScope: Boolean, media: Boolean = false) =
        (!media || audio) && when (http) {
            HttpPolicy.Strict -> false
            HttpPolicy.Granted -> granted
            HttpPolicy.Compatible -> granted || publicScope
        }
}

internal object NetworkSettings {
    private var store: SharedPreferences? = null
    private val state = MutableStateFlow(NetworkOptions())
    val options = state.asStateFlow()
    val current get() = state.value

    fun install(context: Context) {
        val prefs = context.getSharedPreferences("network-options", Context.MODE_PRIVATE)
        store = prefs
        state.value = NetworkOptions(
            HttpPolicy.restore(prefs.getString("http", null)),
            prefs.getBoolean("audio", true), prefs.getBoolean("local", false),
            prefs.getBoolean("direct", false), prefs.getBoolean("systemDns", false), prefs.getBoolean("fakeIp", true),
        )
    }

    @Synchronized fun change(edit: (NetworkOptions) -> NetworkOptions) = update(edit(current))

    @Synchronized fun update(next: NetworkOptions, reset: Boolean = false) {
        val old = current
        if (old == next && !reset) return
        store?.edit()?.putString("http", next.http.name)?.putBoolean("audio", next.audio)
            ?.putBoolean("local", next.local)?.putBoolean("direct", next.direct)
            ?.putBoolean("systemDns", next.systemDns)?.putBoolean("fakeIp", next.fakeIp)?.apply()
        state.value = next
        val reroute = old.direct != next.direct || old.fakeIp != next.fakeIp || old.systemDns != next.systemDns
        val restrictHttp = next.http.ordinal < old.http.ordinal || old.audio && !next.audio
        val restrictLan = old.local && !next.local
        if (restrictHttp || restrictLan || reroute || reset) {
            // Covers pooled connections as well as HttpCore streams whose Call has already returned.
            AndroidSourceNetworks.routes.invalidate(reroute || reset, restrictHttp, restrictLan)
            PluginPrompts.cancelNetwork(restrictHttp, restrictLan)
        }
    }
}
