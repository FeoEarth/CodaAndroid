// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioFormat
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSessionService
import com.google.common.collect.ImmutableList
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

/** Real profile observer, application coordinator, Media3 bind, service and queue. Only system
 * services and elapsed time are simulated. No test Activity starts in the background. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = CodaApplication::class)
@androidx.annotation.OptIn(UnstableApi::class)
class VehicleIntegrationTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())

    private fun await(label: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(7)
        while (!condition() && System.nanoTime() < end) {
            main.idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue(label, condition())
    }

    // Seed the old preferences before any startup migration can read or rewrite them.
    @Config(application = Application::class)
    @Test fun savedVehiclesKeepTheirIdentityAndManualPauseAcrossMigration() {
        val id = "a".repeat(64)
        val storage = app.getSharedPreferences("driving", Application.MODE_PRIVATE)
        val old = """{"manualAwake":true,"vehicles":{"$id":{"enter":true,"resume":true,"pause":true,"exit":true}}}"""
        storage.edit().putString("settings", old).putString("salt", "original").putBoolean("paused", true).commit()
        val prefs = VehiclePreferences(app)
        assertEquals("original", prefs.salt)
        assertTrue(prefs.paused)
        assertEquals(VehicleActions(resume = true, pause = true), prefs.initial.vehicles[id])
        assertEquals(VehicleCodec.encode(prefs.initial), storage.getString("settings", null))
    }

    private fun carPort(id: Int, address: String): AudioDeviceInfo {
        val bt = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        val port = ReflectionHelpers.getField<Any>(bt, "mPort")
        ReflectionHelpers.setField(port, "mRole", 2)
        ReflectionHelpers.setField(port, "mAddress", address)
        ReflectionHelpers.setField(port, "mName", "Car")
        ReflectionHelpers.setField(port, "mChannelMasks", intArrayOf(AudioFormat.CHANNEL_OUT_STEREO))
        ReflectionHelpers.setField(port, "mChannelIndexMasks", intArrayOf())
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(port, "mHandle"), "mId", id)
        return bt
    }

    @Test fun lockedConnectionDefersToForegroundAndRouteLossCancelsWithoutReplaying() {
        val vehicle = (app as CodaApplication).vehicle
        val library = Library(app)
        library.preferences.edit().clear().putInt(Disclaimer.ACCEPTED_VERSION_KEY, Disclaimer.VERSION)
            .putBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, true).commit()
        val song = Track("local:7", "测试", "歌手", duration = 120_000, localUri = "content://private/audio/7")
        val slots = List(3) { QueueSlot(QueueSlot.newId(), song) }
        PlaybackQueueStore(library.preferences).apply {
            saveFinal(QueueCheckpoint(QueueArrangement(slots, listOf(2, 0, 1), true), slots[0].id, 9400, QueueRepeat.All))
            awaitPendingWrites()
        }
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val device = adapter.getRemoteDevice("12:34:56:78:AB:CD")
        shadowOf(adapter).setBondedDevices(setOf(device))
        val a2dp = Shadow.newInstanceOf(BluetoothA2dp::class.java)
        shadowOf(adapter).setProfileProxy(BluetoothProfile.A2DP, a2dp)
        val bt = carPort(3, device.address)
        val audio = shadowOf(app.getSystemService(AudioManager::class.java))
        audio.addOutputDevice(bt, false)
        audio.setAudioDevicesForAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(), ImmutableList.of(bt))
        vehicle.edit(true)
        await("paired") { vehicle.signal.value.devices.size == 1 }
        val key = vehicle.signal.value.devices.single().key
        vehicle.change(VehicleConfig(mapOf(key to VehicleActions(resume = true))))
        vehicle.edit(false)
        vehicle.foreground(false)
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val binder = requireNotNull(service.get().onBind(Intent(MediaSessionService.SERVICE_INTERFACE)))
            shadowOf(app).setComponentNameAndServiceForBindService(ComponentName(app, PlaybackService::class.java), binder)
            await("checkpoint") { PlaybackDeck.current.value?.player?.currentMediaItem?.queueSlotId() == slots[0].id }
            val deck = requireNotNull(PlaybackDeck.current.value).player
            shadowOf(a2dp).addDevice(device, BluetoothProfile.STATE_CONNECTED)
            vehicle.bluetoothEvent(device) {}
            await("routed to car") { vehicle.signal.value.route == key }
            main.idleFor(VehicleTrip.SETTLE_MS + 100, TimeUnit.MILLISECONDS)
            assertFalse(deck.playWhenReady)
            assertNull(shadowOf(app).nextStartedActivity)
            assertEquals(9400, deck.contentPosition)
            vehicle.foreground(true)
            await("approved once on foreground") { deck.playWhenReady }
            assertEquals(slots[0].id, deck.currentMediaItem?.queueSlotId())
            assertTrue(deck.shuffleModeEnabled)
            val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
            vehicle.routed(listOf(speaker))
            assertFalse("no speaker fallback", deck.playWhenReady)
            vehicle.routed(listOf(bt))
            main.idleFor(3, TimeUnit.SECONDS)
            assertNull(shadowOf(app).nextStartedActivity)
            assertFalse("bounce cannot restart", deck.playWhenReady)
            shadowOf(a2dp).removeDevice(device)
            vehicle.refresh()
            await("disconnected") { vehicle.signal.value.media.isEmpty() }
            main.idleFor(6, TimeUnit.SECONDS)
            assertFalse(deck.playWhenReady)
            assertNull(shadowOf(app).nextStartedActivity)
        } finally {
            vehicle.change(VehicleConfig())
            service.destroy()
        }
    }
}
