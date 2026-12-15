// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 35])
class VehicleMonitorTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun port(type: Int, id: Int, address: String): AudioDeviceInfo {
        val device = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
        val port = ReflectionHelpers.getField<Any>(device, "mPort")
        ReflectionHelpers.setField(port, "mRole", 2)
        ReflectionHelpers.setField(port, "mAddress", address)
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(port, "mHandle"), "mId", id)
        return device
    }

    @Test fun actualRouteBeatsCallProfileAndDeviceNamesAndRevocationFailsClosed() {
        val scope = MainScope()
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val audio = shadowOf(app.getSystemService(AudioManager::class.java))
        if (Build.VERSION.SDK_INT >= 31) shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val car = adapter.getRemoteDevice("12:34:56:78:AB:CD")
        val headset = adapter.getRemoteDevice("12:34:56:78:AB:CE")
        shadowOf(car).setName("same")
        shadowOf(headset).setName("same")
        shadowOf(adapter).setBondedDevices(setOf(headset, car))
        val a2dp = Shadow.newInstanceOf(BluetoothA2dp::class.java)
        shadowOf(adapter).setProfileProxy(BluetoothProfile.A2DP, a2dp)
        val bt = port(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 2, car.address)
        val other = port(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 3, headset.address)
        val speaker = port(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 4, "")
        audio.addOutputDevice(bt, false)
        var last = VehicleSignal()
        val monitor = VehicleMonitor(app, scope, "test") { last = it }
        fun await(ready: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!ready() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("status=${last.status}, paired=${last.devices.size}, media=${last.media.size}", ready())
        }
        try {
            monitor.start()
            monitor.audioTrack(listOf(bt))
            await { last.devices.size == 2 }
            assertEquals(2, last.devices.distinctBy { it.key }.size)
            assertNull(last.route)
            shadowOf(a2dp).addDevice(car, BluetoothProfile.STATE_CONNECTED)
            monitor.refresh()
            await { last.media.size == 1 }
            assertEquals(bluetoothDeviceKey(car.address, "test"), last.route)
            monitor.audioTrack(listOf(speaker))
            assertNull(last.route)
            monitor.audioTrack(listOf(bt, speaker))
            assertNull(last.route)
            audio.addOutputDevice(other, false)
            shadowOf(a2dp).addDevice(headset, BluetoothProfile.STATE_CONNECTED)
            monitor.audioTrack(listOf(other))
            monitor.refresh()
            await { last.media.size == 2 }
            if (Build.VERSION.SDK_INT >= 28) assertEquals(bluetoothDeviceKey(headset.address, "test"), last.route)
            else assertNull(last.route)
            shadowOf(adapter).setBondedDevices(setOf(car))
            monitor.refresh()
            await { last.devices.size == 1 }
            assertNull(last.route)
            if (Build.VERSION.SDK_INT >= 31) {
                shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
                monitor.refresh()
                await { last.status == BluetoothStatus.Permission }
                assertTrue(last.media.isEmpty())
            }
        } finally {
            monitor.close()
            scope.cancel()
        }
    }
}
