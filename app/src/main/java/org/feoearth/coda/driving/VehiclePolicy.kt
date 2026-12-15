// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

internal data class VehicleActions(
    val resume: Boolean = false,
    val pause: Boolean = false,
) {
    val automatic get() = resume || pause
}

internal data class VehicleConfig(val vehicles: Map<String, VehicleActions> = emptyMap()) {
    val automatic get() = vehicles.values.any(VehicleActions::automatic)
}

internal enum class BluetoothKind(val label: String) {
    Car("车载音频"), Headphones("耳机"), Speaker("音箱"), Other("其他蓝牙设备"),
}

internal data class PairedOutput(val key: String, val name: String, val kind: BluetoothKind)
internal enum class BluetoothStatus { Checking, Unsupported, Permission, Off, Ready, Unavailable }

internal data class VehicleSignal(
    val status: BluetoothStatus = BluetoothStatus.Checking,
    val devices: List<PairedOutput> = emptyList(),
    val media: Set<String> = emptySet(),
    val route: String? = null,
) {
    fun authorized(settings: VehicleConfig) = route?.takeIf {
        status == BluetoothStatus.Ready && it in media && it in settings.vehicles
    }
}

/** A missing address can only be resolved by a one-to-one match. Never infer identity
 * from a device name, an ACL/HFP connection, or the presence of an available A2DP sink. */
internal fun matchMediaOutput(
    media: Set<String>, routedKey: String?, singleA2dpRoute: Boolean, availablePorts: Int,
): String? = when {
    !singleA2dpRoute -> null
    routedKey != null -> routedKey.takeIf(media::contains)
    availablePorts == 1 -> media.singleOrNull()
    else -> null
}

internal data class TripChange(
    val arrived: String? = null, val lost: Boolean = false, val pause: Boolean = false,
    val nextCheckMs: Long? = null,
)

/** Runs on input edges and one-shot deadlines. Losing a route invalidates playback immediately.
 * Rearming is delayed. A still-connected car never gets a second
 * play request after switching outputs or restarting projection. */
internal class VehicleTrip {
    private val consumed = mutableMapOf<String, Long?>()
    private var candidate: String? = null
    private var since = 0L
    private var departure: Long? = null
    private var actions = VehicleActions()
    var active: String? = null
        private set

    fun suppress(key: String) { consumed[key] = null }

    fun update(now: Long, signal: VehicleSignal, settings: VehicleConfig, native: Boolean): TripChange {
        val routed = signal.authorized(settings)
        val selected = routed.takeUnless { native }
        var next: Long? = null
        fun wake(at: Long) { next = minOf(next ?: at, at) }
        for (key in consumed.keys.toList()) {
            if (key in signal.media) consumed[key] = null
            else {
                val until = consumed[key] ?: (now + GRACE_MS)
                if (now >= until) consumed.remove(key) else {
                    consumed[key] = until
                    wake(until)
                }
            }
        }
        if (native) signal.media.filter(settings.vehicles::containsKey).forEach(::suppress)
        if (candidate != selected) {
            candidate = selected
            since = now
        }
        val lost = active != null && active != selected && departure == null
        val pause = lost && !native && actions.pause
        if (lost) departure = now + GRACE_MS
        var arrived: String? = null
        if (active != null && active == selected) {
            departure = null
            actions = settings.vehicles.getValue(active!!)
        }
        if (selected != null && active != selected) {
            if (now < since + SETTLE_MS) wake(since + SETTLE_MS)
            else {
                departure = null
                active = selected
                actions = settings.vehicles.getValue(selected)
                if (selected !in consumed) arrived = selected
                suppress(selected)
            }
        }
        departure?.let { until ->
            if (native || now >= until) {
                active = null
                departure = null
            } else wake(until)
        }
        return TripChange(arrived, lost, pause, next?.minus(now))
    }

    companion object {
        const val SETTLE_MS = 2_000L
        const val GRACE_MS = 5_000L
    }
}
