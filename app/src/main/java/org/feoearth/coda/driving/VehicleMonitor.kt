// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun Context.bluetoothAllowed() = Build.VERSION.SDK_INT < 31 ||
    checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

internal fun bluetoothKind(code: Int?) = when (code) {
    BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> BluetoothKind.Car
    BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES, BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET ->
        BluetoothKind.Headphones
    BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO ->
        BluetoothKind.Speaker
    else -> BluetoothKind.Other
}

/** Enabled only for opted-in automation. Broadcast extras never grant access to a vehicle
 * or request playback. Re-read the paired set, profile proxy and system route instead. */
class VehicleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (RuntimeSafety.pendingRecovery || !RuntimeSafety.mode.extensions) return
        val vehicle = (context.applicationContext as? CodaApplication)?.vehicle ?: return
        when (intent.action) {
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                val connected = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED
                val device = runCatching {
                    IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                }.getOrNull()
                val pending = goAsync()
                vehicle.bluetoothEvent(if (connected) device else null) { pending?.finish() }
            }
            BluetoothDevice.ACTION_BOND_STATE_CHANGED -> vehicle.refresh()
        }
    }
}

@Suppress("DEPRECATION")
@SuppressLint("MissingPermission") // checked before each proxy operation, revoked access fails closed
internal class VehicleMonitor(
    private val app: Context, private val scope: CoroutineScope, private val salt: String,
    private val report: (VehicleSignal) -> Unit,
) : BluetoothProfile.ServiceListener {
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val audio = app.getSystemService(AudioManager::class.java)
    private val router = app.getSystemService(MediaRouter::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var proxy: BluetoothProfile? = null
    private var binding = false
    private var observed: Set<String>? = null
    private val linked = mutableMapOf<String, Long>()
    private var closed = false
    private var query: Job? = null
    private var snapshot = VehicleSignal()
    private var audible: List<AudioDeviceInfo>? = null

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }) publish()
            refresh()
        }
    }
    private val routes = object : MediaRouter.SimpleCallback() {
        override fun onRouteSelected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) = publish()
        override fun onRouteUnselected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) = publish()
        override fun onRouteChanged(router: MediaRouter, info: MediaRouter.RouteInfo) = publish()
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }

    fun start() {
        audio?.registerAudioDeviceCallback(devices, null)
        router?.addCallback(MediaRouter.ROUTE_TYPE_LIVE_AUDIO, routes)
        ContextCompat.registerReceiver(app, receiver, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        }, ContextCompat.RECEIVER_EXPORTED)
        refresh()
    }

    override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
        if (closed) {
            runCatching { adapter?.closeProfileProxy(profile, service) }
            return
        }
        proxy = service
        refresh()
    }

    override fun onServiceDisconnected(profile: Int) {
        if (closed) return
        query?.cancel()
        snapshot = snapshot.copy(media = emptySet(), route = null)
        report(snapshot)
        // The adapter retains this listener and rebinds when Bluetooth comes back.
    }

    fun refresh() {
        if (closed) return
        query?.cancel()
        query = scope.launch {
            snapshot = try {
                when {
                    adapter == null -> VehicleSignal(BluetoothStatus.Unsupported)
                    !app.bluetoothAllowed() -> VehicleSignal(BluetoothStatus.Permission)
                    !adapter.isEnabled -> VehicleSignal(BluetoothStatus.Off)
                    else -> {
                        if (!binding) {
                            binding = true
                            binding = adapter.getProfileProxy(app, this@VehicleMonitor, BluetoothProfile.A2DP)
                        }
                        val service = proxy
                        val devices = withContext(Dispatchers.IO) {
                            val paired = adapter.bondedDevices.mapNotNull { device ->
                                val key = bluetoothDeviceKey(device.address, salt) ?: return@mapNotNull null
                                PairedOutput(key, device.name?.trim()?.take(80).orEmpty().ifEmpty { "蓝牙设备" },
                                    bluetoothKind(device.bluetoothClass?.deviceClass))
                            }.sortedWith(compareBy({ it.kind }, { it.name }, { it.key }))
                            val connected = service?.connectedDevices.orEmpty().mapNotNullTo(mutableSetOf()) {
                                bluetoothDeviceKey(it.address, salt)
                            }
                            if (!adapter.isEnabled) VehicleSignal(BluetoothStatus.Off)
                            else VehicleSignal(BluetoothStatus.Ready, paired, connected.intersect(paired.map { it.key }.toSet()))
                        }
                        if (service != null) {
                            // The first proxy snapshot may simply mean Coda was started by a
                            // widget in an already parked car. Only a fresh link may start music.
                            observed?.let { prior ->
                                (devices.media - prior).forEach { linked[it] = android.os.SystemClock.elapsedRealtime() }
                            }
                            observed = devices.media
                            linked.keys.retainAll(devices.media)
                        }
                        devices
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                VehicleSignal(BluetoothStatus.Permission)
            } catch (_: Exception) {
                CodaLogger.event(LogModule.DEVICE, "drive.profile.failed", LogLevel.WARN)
                VehicleSignal(BluetoothStatus.Unavailable)
            }
            publish()
        }
    }

    fun freshLink(key: String, now: Long): Boolean =
        linked[key]?.let { now - it in 0L..15_000L } == true

    fun audioTrack(outputs: List<AudioDeviceInfo>?) {
        audible = outputs
        publish()
    }

    private fun publish() {
        if (closed) return
        val route = if (snapshot.media.isEmpty()) null else currentRoute()
        report(snapshot.copy(route = route))
    }

    /** AudioTrack wins when playing. Before play, use only the selected media output.
     * On Oreo the port address isn't exposed, so multiple candidates are ambiguous. */
    fun currentRoute(): String? {
        if (audio == null || !app.bluetoothAllowed()) return null
        return try {
            val ports = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            val outputs = audible ?: if (Build.VERSION.SDK_INT >= 33) {
                audio.getAudioDevicesForAttributes(attributes)
            } else {
                val selected = router?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
                if (Build.VERSION.SDK_INT < 24 || selected?.deviceType != MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH) return null
                ports
            }
            val port = outputs.singleOrNull()
            val selected = port != null && port.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                port.isSink && ports.any { it.id == port.id }
            val key = if (Build.VERSION.SDK_INT >= 28) bluetoothDeviceKey(port?.address, salt) else null
            matchMediaOutput(snapshot.media, key, selected, ports.size)
        } catch (_: Exception) {
            CodaLogger.event(LogModule.DEVICE, "drive.route.failed", LogLevel.WARN)
            null
        }
    }

    fun close() {
        closed = true
        query?.cancel()
        runCatching { app.unregisterReceiver(receiver) }
        audio?.unregisterAudioDeviceCallback(devices)
        router?.removeCallback(routes)
        proxy?.let { runCatching { adapter?.closeProfileProxy(BluetoothProfile.A2DP, it) } }
        proxy = null
    }
}
