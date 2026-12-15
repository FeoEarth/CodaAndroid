// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/**
 * Single owner of whether a source is idle, loading, ready, or failed.
 * Callers may share one in-flight load. A generation change drops a stale
 * result so a reload, disable, or replacement cannot be overwritten.
 *
 * Methods are synchronized. [LxSource] also holds its own lock around the
 * host map; it takes that lock first.
 */
internal class LxRuntimeGate {
    enum class Phase { Idle, Loading, Ready, Failed }

    sealed interface Admission {
        data class Lead(val generation: Long) : Admission
        data class Join(val generation: Long) : Admission
        data class Reject(val reason: String) : Admission
    }

    private class Slot(
        var generation: Long = 0,
        var phase: Phase = Phase.Idle,
        var script: String = "",
        var reason: String? = null,
        var isolated: Boolean = false,
    )

    private val slots = mutableMapOf<String, Slot>()

    @Synchronized fun phase(id: String): Phase = slots[id]?.phase ?: Phase.Idle

    @Synchronized fun generation(id: String): Long = slots[id]?.generation ?: 0

    @Synchronized fun reason(id: String): String? = slots[id]?.reason

    @Synchronized fun isIsolated(id: String): Boolean = slots[id]?.isolated == true

    @Synchronized fun begin(id: String, script: String, force: Boolean): Admission {
        val slot = slots.getOrPut(id) { Slot() }
        if (force) slot.isolated = false
        if (slot.isolated) {
            slot.phase = Phase.Failed
            return Admission.Reject(slot.reason ?: "音源已停止自动加载")
        }
        if (slot.phase == Phase.Loading && slot.script == script) return Admission.Join(slot.generation)
        slot.generation += 1
        slot.phase = Phase.Loading
        slot.script = script
        slot.reason = null
        return Admission.Lead(slot.generation)
    }

    @Synchronized fun succeed(id: String, generation: Long): Boolean {
        val slot = slots[id] ?: return false
        if (slot.generation != generation || slot.phase != Phase.Loading) return false
        slot.phase = Phase.Ready
        slot.reason = null
        slot.isolated = false
        return true
    }

    @Synchronized fun fail(id: String, generation: Long, reason: String, isolate: Boolean): Boolean {
        val slot = slots[id] ?: return false
        if (slot.generation != generation || slot.phase != Phase.Loading) return false
        slot.phase = Phase.Failed
        slot.reason = reason
        if (isolate) slot.isolated = true
        return true
    }

    @Synchronized fun release(id: String) {
        val slot = slots.getOrPut(id) { Slot() }
        slot.generation += 1
        slot.script = ""
        slot.phase = if (slot.isolated) Phase.Failed else Phase.Idle
        if (!slot.isolated) slot.reason = null
    }

    /** A previous attempt did not return. Automatic loads stay stopped. */
    @Synchronized fun isolate(id: String, reason: String) {
        val slot = slots.getOrPut(id) { Slot() }
        slot.generation += 1
        slot.isolated = true
        slot.phase = Phase.Failed
        slot.reason = reason
        slot.script = ""
    }

    @Synchronized fun clearIsolation(id: String) {
        val slot = slots[id] ?: return
        slot.isolated = false
        if (slot.phase == Phase.Failed) {
            slot.phase = Phase.Idle
            slot.reason = null
        }
    }
}
