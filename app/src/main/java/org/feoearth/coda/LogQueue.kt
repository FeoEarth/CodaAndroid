// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Accessed under CodaLogger's short in-memory lock. File I/O never runs under this lock. */
internal class LogQueue {
    private val pending = ArrayDeque<LogEntry>()
    // The runtime probe displays references to the same already-sanitized records as the writer.
    private val recent = ArrayDeque<LogEntry>()
    // Bounded hot ring buffer for live log viewers so LiveLogs avoids periodic disk flushes/rereads.
    private val liveRecent = ArrayDeque<LogEntry>()
    private var resident = 0
    private var inFlight = 0
    private var recentBytes = 0
    private val slots = IntArray(256)
    private var window = Long.MIN_VALUE
    private var normal = 0
    private var errors = 0
    private var transport = 0
    private var connections = 0
    var dropped = 0L
        private set
    val bytes get() = resident + recentBytes + inFlight
    val size get() = pending.size

    fun history(): List<LogEntry> = recent.toList()

    /** Returns up to [limit] newest-first entries from the in-memory hot ring buffer matching [filter]. */
    fun liveSnapshot(limit: Int, filter: LogFilter): List<LogEntry> {
        if (liveRecent.isEmpty() || limit <= 0) return emptyList()
        val count = limit.coerceAtMost(LIVE_WINDOW)
        val results = ArrayList<LogEntry>(minOf(count, liveRecent.size))
        for (index in liveRecent.lastIndex downTo 0) {
            val entry = liveRecent[index]
            if (filter.matches(entry)) {
                results.add(entry)
                if (results.size == count) break
            }
        }
        return results
    }

    fun liveCount(): Int = liveRecent.size

    /** Per-second admission without unbounded maps of keys. Preserve a separate exception budget. */
    fun allow(config: LogConfig, module: LogModule, name: String, level: LogLevel, nowNs: Long): Boolean {
        val second = nowNs / 1_000_000_000L
        if (second != window) {
            window = second
            normal = 0
            transport = 0
            connections = 0
            errors = 0
            slots.fill(0)
        }
        if (level == LogLevel.ERROR) {
            if (module == LogModule.CRASH || ++errors <= 32) return true
        } else {
            val detailed = config.mode == LogMode.DETAILED
            val count = ++slots[(name.hashCode() + module.ordinal * 31) and 255]
            val sampled = if (detailed) count <= 40 || count % 4 == 0 else count <= 8 || count % 8 == 0
            // A burst of browsing/probes must not consume the entire budget before
            // the host submits the command or the audio head starts advancing.
            if (sampled) {
                val media = module == LogModule.AUTO || module == LogModule.MEDIA
                val tvConnection = module == LogModule.TV && (
                    name.startsWith("connect.server.") || name.startsWith("connect.pair.") ||
                        name.startsWith("connect.ws.") || name.startsWith("connect.sse.") ||
                        name.startsWith("connect.approval.") || name.startsWith("connect.nsd.")
                )
                val connection = tvConnection || (media && (name.startsWith("bind.") || name.startsWith("unbind.") ||
                    name.startsWith("connect.") || name == "disconnect"))
                val control = when (module) {
                    LogModule.AUTO, LogModule.MEDIA -> !name.startsWith("children") && !name.startsWith("subscribe") &&
                        !name.startsWith("item.") && !name.startsWith("search.")
                    LogModule.TV -> name.startsWith("connect.handoff.") || name.startsWith("connect.sync.") ||
                        name.startsWith("connect.login.") || name.startsWith("connect.diagnostics.")
                    LogModule.PERFORMANCE -> name.startsWith("player.")
                    LogModule.PLAYBACK -> name.startsWith("player.") || name.startsWith("resolve.")
                    else -> false
                }
                val admitted = when {
                    connection -> ++connections <= (if (detailed) 32 else 16)
                    control -> ++transport <= (if (detailed) 100 else 48)
                    else -> ++normal <= (if (detailed) 200 else 64)
                }
                if (admitted) return true
            }
        }
        dropped++
        return false
    }

    fun offer(entry: LogEntry, limit: Int, remember: Boolean, write: Boolean): Boolean {
        if (remember) {
            while (recent.isNotEmpty() &&
                (recent.size >= LxTrace.EVENT_LIMIT || recentBytes + entry.weight > limit / 4)) {
                recentBytes -= recent.removeFirst().weight
            }
            if (bytes + entry.weight <= limit) {
                recent.addLast(entry)
                recentBytes += entry.weight
            }
        }
        if (!write) return true
        // Leave headroom for an error storm even if verbose tracing fills its allowance.
        val cap = if (entry.level == LogLevel.ERROR) limit else limit - limit / 8
        if (bytes + entry.weight > cap) {
            dropped++
            return false
        }
        resident += entry.weight
        pending.addLast(entry)
        if (liveRecent.size >= LIVE_WINDOW) liveRecent.removeFirst()
        liveRecent.addLast(entry)
        return true
    }

    class Batch(val entries: List<LogEntry>, val epoch: Long, val weight: Int)

    fun take(epoch: Long): Batch {
        val list = ArrayList<LogEntry>(minOf(pending.size, BATCH))
        var weight = 0
        repeat(minOf(pending.size, BATCH)) {
            val entry = pending.removeFirst()
            weight += entry.weight
            list.add(entry)
        }
        inFlight += weight
        resident -= weight
        return Batch(list, epoch, weight)
    }

    fun complete(batch: Batch) { inFlight -= batch.weight }

    fun discarded(count: Int) { dropped += count }

    fun trim(limit: Int) {
        while (recent.isNotEmpty() && (recentBytes > limit / 4 || bytes > limit)) {
            recentBytes -= recent.removeFirst().weight
        }
        while (pending.isNotEmpty() && bytes > limit) {
            resident -= pending.removeFirst().weight
            dropped++
        }
    }

    fun reset() {
        dropped = 0L
        pending.clear()
        recent.clear()
        liveRecent.clear()
        resident = 0
        recentBytes = 0
        window = Long.MIN_VALUE
        slots.fill(0)
        normal = 0
        transport = 0
        connections = 0
        errors = 0
    }

    companion object {
        const val BATCH = 32
        const val LIVE_WINDOW = 160
    }
}
