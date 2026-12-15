// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

internal object PlaybackSourceTraces {
    // Trace IDs never cross the MediaSession command boundary. The same in-process key
    // that scopes the subscriber also scopes the service span. Remove on every terminal path.
    private val pending = java.util.concurrent.ConcurrentHashMap<String, LogTrace>()
    fun attach(key: String, trace: LogTrace) { pending[key] = trace }
    fun release(key: String, trace: LogTrace) { pending.remove(key, trace) }
    fun trace(key: String) = CodaLogger.child(pending[key])
}
