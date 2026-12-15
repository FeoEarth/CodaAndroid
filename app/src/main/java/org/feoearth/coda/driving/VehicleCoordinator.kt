// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.AudioDeviceInfo
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Vehicle authorization and media route state on the application looper.
 * Only the existing playback service can resume a queue. */
internal class VehicleCoordinator(
    private val app: Context, private val host: VehicleHost = AndroidAutoHost(app),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val io = Dispatchers.IO.limitedParallelism(1)
    val playback = VehiclePlayback(app, scope)
    private val trip = VehicleTrip()
    private val preferences = MutableStateFlow(VehicleConfig())
    val settings = preferences.asStateFlow()
    private val connection = MutableStateFlow(VehicleSignal())
    val signal = connection.asStateFlow()
    private val projection = MutableStateFlow(false)
    val native = projection.asStateFlow()
    private var store: VehiclePreferences? = null
    private var monitor: VehicleMonitor? = null
    private var hostObservation: Job? = null
    private var projectionReady = false
    private var timer: Job? = null
    private var editing = false
    private var lyricOutput = false
    private var wake: Pair<String, Long>? = null
    private var startup: Job? = null
    private data class DeferredResume(val key: String, val until: Long, val revision: Long)
    private var pendingResume: DeferredResume? = null
    private var outputs: List<AudioDeviceInfo>? = null

    fun start() {
        if (startup != null) return
        startup = scope.launch {
            val loaded = withContext(io) { VehiclePreferences(app) }
            store = loaded
            playback.store = loaded
            preferences.value = loaded.initial
            // Reconcile a receiver previously enabled for UI-only actions.
            scope.launch(io) { loaded.setReceiver(loaded.initial.automatic) }
            observe()
        }
    }

    fun edit(visible: Boolean) {
        editing = visible
        observe()
    }

    fun change(next: VehicleConfig) {
        val prefs = store ?: return
        val old = settings.value
        if (next == old) return
        // Selecting or editing an already connected device is not a connection event.
        connection.value.media.filter { it in next.vehicles }.forEach(trip::suppress)
        trip.active?.let { key ->
            if (old.vehicles[key]?.resume == true && next.vehicles[key]?.resume != true) {
                pendingResume = null
                playback.cancelPending()
            }
        }
        preferences.value = next
        prefs.save(next)
        if (old.automatic != next.automatic) {
            scope.launch(io) { prefs.setReceiver(next.automatic) }
            if (!next.automatic) prefs.paused = false
        }
        observe()
        evaluate()
    }

    fun refresh() { monitor?.refresh() }

    fun bluetoothEvent(device: BluetoothDevice?, finish: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        scope.launch {
            try {
                withTimeoutOrNull(1_000) { startup?.join() }
                val salt = store?.salt ?: return@launch
                if (!app.bluetoothAllowed()) return@launch
                val key = runCatching { bluetoothDeviceKey(device?.address, salt) }.getOrNull()
                if (key != null && settings.value.vehicles[key]?.resume == true) wake = key to now
                refresh()
                // One extra query allows for broadcasts preceding the profile and port callbacks.
                delay(700)
                refresh()
                if (settings.value.vehicles[key]?.resume == true) delay(6_500)
            } finally { finish() }
        }
    }

    fun lyricRoute(active: Boolean) {
        if (lyricOutput == active) return
        lyricOutput = active
        observe()
    }

    fun routed(outputs: List<AudioDeviceInfo>?) {
        this.outputs = outputs
        monitor?.audioTrack(outputs)
    }

    private fun observe() {
        val prefs = store ?: return
        val enabled = settings.value.automatic && RuntimeSafety.mode.extensions
        playback.enabled = enabled
        val listen = enabled || editing
        if ((listen || lyricOutput) && hostObservation == null) {
            hostObservation = scope.launch {
                host.connected().catch {
                    CodaLogger.event(LogModule.DEVICE, "drive.projection.failed", LogLevel.WARN)
                    emit(true)
                }.collect {
                    projectionReady = true
                    projection.value = it
                    if (it) {
                        CodaLogger.event(LogModule.DEVICE, "drive.native")
                        pendingResume = null
                    }
                    evaluate()
                }
            }
        } else if (!listen && !lyricOutput) {
            hostObservation?.cancel()
            hostObservation = null
            projectionReady = false
            projection.value = false
        }
        if (listen && monitor == null) {
            val next = VehicleMonitor(app, scope, prefs.salt, ::received)
            monitor = next
            next.audioTrack(outputs)
            next.start()
        } else if (!listen && monitor != null) {
            monitor?.close()
            monitor = null
            connection.value = VehicleSignal()
        }
    }

    private fun received(next: VehicleSignal) {
        val previous = connection.value
        if (previous == next) return
        connection.value = next
        if (next.status != previous.status) CodaLogger.event(LogModule.DEVICE, "drive.profile.${next.status.name}")
        if (next.media != previous.media) CodaLogger.event(LogModule.DEVICE, "drive.media", value = next.media.size.toLong())
        if (next.route != previous.route) CodaLogger.event(LogModule.DEVICE,
            if (next.route == null) "drive.route.lost" else "drive.route.selected")
        if (next.route == null && next.media != previous.media && next.media.any(settings.value.vehicles::containsKey)) {
            CodaLogger.event(LogModule.DEVICE, "drive.reject.unconfirmed")
        }
        if (next.status == BluetoothStatus.Ready) {
            val current = settings.value
            val paired = next.devices.mapTo(mutableSetOf()) { it.key }
            if (!paired.containsAll(current.vehicles.keys)) {
                CodaLogger.event(LogModule.DEVICE, "drive.unpaired")
                change(current.copy(vehicles = current.vehicles.filterKeys(paired::contains)))
            }
        }
        evaluate()
    }

    private fun evaluate() {
        timer?.cancel()
        val native = projection.value || AndroidAutoSettings.connected.value
        val current = preferences.value
        if (!projectionReady && trip.active == null) return
        val change = trip.update(SystemClock.elapsedRealtime(), connection.value, current, native)
        if (change.lost) {
            pendingResume = null
            playback.invalidate(change.pause, native)
            CodaLogger.event(LogModule.DEVICE, "drive.disconnect")
        }
        change.arrived?.let { key ->
            val actions = current.vehicles.getValue(key)
            CodaLogger.event(LogModule.DEVICE, "drive.connect")
            if (actions.resume && playback.enabled) {
                val now = SystemClock.elapsedRealtime()
                val receipt = wake?.takeIf { it.first == key && now - it.second in 0L..15_000L }
                playback.bluetoothWakeUntil = receipt?.second?.plus(7_000) ?: 0L
                if (receipt != null || monitor?.freshLink(key, now) == true) resume(key, allowDefer = true)
                else CodaLogger.event(LogModule.DEVICE, "drive.reject.existing")
            }
        }
        change.nextCheckMs?.let { timer = scope.launch { delay(it); evaluate() } }
    }

    private fun resume(key: String, allowDefer: Boolean) {
        playback.request(routeValid = {
            !native.value && !AndroidAutoSettings.connected.value && trip.active == key &&
                settings.value.vehicles[key]?.resume == true && monitor?.currentRoute() == key
        }, deferred = {
            if (allowDefer) pendingResume = DeferredResume(key, SystemClock.elapsedRealtime() + 30_000, playback.revision)
        })
    }

    fun foreground(visible: Boolean) {
        playback.visible = visible
        if (!visible) return
        refresh()
        pendingResume?.let { (key, until, revision) ->
            pendingResume = null
            if (SystemClock.elapsedRealtime() < until && trip.active == key && revision == playback.revision) {
                resume(key, allowDefer = false)
            } else CodaLogger.event(LogModule.DEVICE, "drive.reject.stale")
        }
    }
}
