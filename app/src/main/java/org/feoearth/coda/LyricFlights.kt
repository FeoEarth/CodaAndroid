// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel

/** A download and the foreground player may want the same document. Each observer
 * receives updates on its own dispatcher. The last observer owns cancellation. */
internal class LyricFlights {
    private sealed interface Event {
        data class Selection(val value: LyricSelection) : Event
        data class Check(val value: LyricSourceCheck) : Event
    }

    private class Flight {
        lateinit var result: Deferred<LyricResolution>
        val readers = mutableSetOf<Channel<Event>>()
        var latest: Event.Selection? = null
        val checks = mutableMapOf<LyricSource, Event.Check>()
    }

    private val active = mutableMapOf<String, Flight>()
    // One unreadable file or malformed response must not cancel other recordings or their retries.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    suspend fun resolve(
        key: String, update: (LyricSelection) -> Unit,
        load: suspend ((LyricSelection) -> Unit) -> LyricResolution,
    ): LyricResolution = observe(key, update, {}) { publish, _ -> load(publish) }

    suspend fun observe(
        key: String, update: (LyricSelection) -> Unit, checked: (LyricSourceCheck) -> Unit,
        load: suspend ((LyricSelection) -> Unit, (LyricSourceCheck) -> Unit) -> LyricResolution,
    ): LyricResolution {
        val reader = Channel<Event>(Channel.UNLIMITED)
        val flight = synchronized(active) {
            active.getOrPut(key) {
                val entry = Flight()
                entry.result = scope.async(CodaLogger.context(), start = CoroutineStart.LAZY) {
                    fun publish(item: Event) {
                        synchronized(active) {
                            when (item) {
                                is Event.Selection -> entry.latest = item
                                is Event.Check -> entry.checks[item.value.source] = item
                            }
                            entry.readers.forEach { it.trySend(item) }
                        }
                    }
                    load({ publish(Event.Selection(it)) }, { publish(Event.Check(it)) })
                }
                entry.result.invokeOnCompletion {
                    synchronized(active) {
                        active.remove(key, entry)
                        entry.readers.forEach { it.close() }
                    }
                }
                entry
            }.also {
                it.readers.add(reader)
                it.latest?.let(reader::trySend)
                it.checks.values.forEach { check -> reader.trySend(check) }
            }
        }
        try {
            flight.result.start()
            for (item in reader) when (item) {
                is Event.Selection -> update(item.value)
                is Event.Check -> checked(item.value)
            }
            return flight.result.await()
        } finally {
            synchronized(active) {
                flight.readers.remove(reader)
                if (flight.readers.isEmpty()) {
                    active.remove(key, flight)
                    flight.result.cancel()
                }
            }
            reader.cancel()
        }
    }

    companion object {
        val providers = LyricFlights()
    }
}
