// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.bluetooth.BluetoothClass
import org.junit.Assert.*
import org.junit.Test

class VehiclePolicyTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val prefs = VehicleConfig(mapOf(
        a to VehicleActions(resume = true, pause = true),
        b to VehicleActions(pause = false),
    ))
    private val connected = VehicleSignal(BluetoothStatus.Ready, media = setOf(a, b), route = a)
    private val gone = VehicleSignal(BluetoothStatus.Ready)
    private val trip = VehicleTrip()
    private fun signal(t: Long, state: VehicleSignal = connected, auto: Boolean = false) =
        trip.update(t, state, prefs, auto)

    @Test fun storedVehiclesAreIndependentRedactedAndOffByDefault() {
        assertFalse(VehicleConfig(mapOf(a to VehicleActions())).automatic)
        assertEquals(VehicleConfig(), VehicleCodec.decode("malformed"))
        assertEquals(VehicleConfig(), VehicleCodec.decode(null))
        val raw = "00:fe:ff:02:e3:f0"
        val configured = prefs.copy(vehicles = prefs.vehicles + (raw to VehicleActions(resume = true)))
        val serialized = VehicleCodec.encode(configured)
        assertFalse(serialized.contains(raw))
        assertEquals(prefs, VehicleCodec.decode(serialized))
        assertFalse(VehicleCodec.decode(serialized).vehicles.getValue(b).resume)
        assertFalse(VehicleCodec.decode("""{"vehicles":{"$a":{"resume":"true"}}}""").automatic)
        assertNotEquals(bluetoothDeviceKey(raw, "one"), bluetoothDeviceKey(raw, "two"))
        assertNull(bluetoothDeviceKey("02:00:00:00:00:00", "salt"))
        assertEquals(BluetoothKind.Car, bluetoothKind(BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO))
        assertEquals(BluetoothKind.Headphones, bluetoothKind(BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES))
        assertEquals(BluetoothKind.Speaker, bluetoothKind(BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER))
        assertEquals(BluetoothKind.Other, bluetoothKind(null))
    }

    @Test fun migrationNeverTurnsAnOldDisplayChoiceIntoPlayback() {
        val raw = """{"manualAwake":true,"vehicles":{"$a":{"enter":true,"exit":true,"awake":true},
            "$b":{"resume":true,"pause":true,"exit":true}}}"""
        val config = VehicleCodec.decode(raw)
        assertEquals(VehicleActions(), config.vehicles[a])
        assertEquals(VehicleActions(resume = true, pause = true), config.vehicles[b])
        val normalized = VehicleCodec.encode(config)
        assertEquals(config, VehicleCodec.decode(normalized))
        assertFalse(listOf("enter", "exit", "awake").any { normalized.contains(it, ignoreCase = true) })
        assertFalse(VehicleCodec.decode("""{"vehicles":{"$a":{"enter":true}}}""").automatic)
    }

    @Test fun aCallOrMirroredOrAmbiguousOutputNeverAuthorizesAnArrival() {
        assertNull(matchMediaOutput(emptySet(), a, true, 1))
        assertNull(matchMediaOutput(setOf(a), b, true, 1))
        assertNull(matchMediaOutput(setOf(a), a, false, 1))
        assertNull(matchMediaOutput(setOf(a, b), null, true, 1))
        assertNull(matchMediaOutput(setOf(a), null, true, 2))
        assertEquals(a, matchMediaOutput(setOf(a), null, true, 1))
        assertEquals(b, matchMediaOutput(setOf(a, b), b, true, 2))
        assertNull(signal(0, connected.copy(media = emptySet())).nextCheckMs)
        assertNull(signal(5_000, connected.copy(route = null)).nextCheckMs)
        assertNull(signal(10_000, connected.copy(route = "headphones")).arrived)
        assertNull(trip.active)
    }

    @Test fun duplicateAndRapidReconnectCannotRestartAndLeaveOnlyAfterGrace() {
        assertEquals(2_000L, signal(0).nextCheckMs)
        assertEquals(100L, signal(1_900).nextCheckMs)
        assertEquals(a, signal(2_000).arrived)
        assertEquals(TripChange(), signal(2_100))
        assertEquals(TripChange(lost = true, pause = true, nextCheckMs = 5_000), signal(2_200, gone))
        assertFalse(signal(2_300, gone).pause)
        assertEquals(TripChange(), signal(2_400))
        assertEquals(TripChange(), signal(12_400))
        assertTrue(signal(13_000, gone).pause)
        assertEquals(TripChange(), signal(18_000, gone))
        assertNull(trip.active)
        signal(19_000)
        assertEquals(a, signal(21_000).arrived)
    }

    @Test fun routeSwitchUsesCorrectProfileWithoutResumingOnOldLink() {
        signal(0)
        signal(2_000)
        val second = connected.copy(route = b)
        assertTrue(signal(2_100, second).pause)
        assertEquals(b, signal(4_100, second).arrived)
        assertFalse(signal(4_200).pause)
        assertNull(signal(6_200).arrived)
        assertEquals(a, trip.active)
        assertTrue(signal(7_000, VehicleSignal(BluetoothStatus.Permission)).pause)
        assertEquals(TripChange(), signal(7_800))
        assertNull(signal(8_000).arrived)
    }

    @Test fun projectionDuringSetupAndHostRestartNeverPlay() {
        signal(0)
        assertNull(signal(1_900, auto = true).arrived)
        assertNull(signal(8_000, auto = true).arrived)
        signal(8_100)
        assertNull(signal(12_000).arrived)
        assertFalse(signal(12_500, auto = true).pause)
        signal(13_000)
        assertNull(signal(16_000).arrived)
        assertNull(signal(17_000, connected.copy(route = b)).arrived)
        assertNull(signal(19_000, connected.copy(route = b)).arrived)
    }

    @Test fun editingAConnectedVehicleSuppressesPlaybackUntilARealReconnect() {
        signal(0)
        trip.suppress(a)
        assertNull(signal(2_500).arrived)
        signal(3_000, gone)
        signal(8_000, gone)
        signal(9_000)
        assertEquals(a, signal(11_000).arrived)
    }

    @Test fun audioAndBackgroundRulesApplyAgainAtPlaybackCommit() {
        fun deny(user: Boolean = false, busy: Boolean = false, focus: Boolean = false, call: Boolean = false,
            music: Boolean = false, mix: Boolean = false, visible: Boolean = true, wake: Boolean = false, sdk: Int = 35) =
            vehicleRefusal(user, busy, focus, call, music, mix, visible, wake, sdk)
        assertNull(deny())
        assertEquals(VehicleRefusal.User, deny(user = true))
        assertEquals(VehicleRefusal.Focus, deny(focus = true))
        assertEquals(VehicleRefusal.Busy, deny(busy = true))
        assertEquals(VehicleRefusal.Call, deny(call = true))
        assertEquals(VehicleRefusal.OtherAudio, deny(music = true))
        assertEquals(VehicleRefusal.SharedAudio, deny(mix = true))
        assertEquals(VehicleRefusal.Background, deny(visible = false, wake = true))
        assertEquals(VehicleRefusal.Background, deny(visible = false, sdk = 31))
        assertNull(deny(visible = false, wake = true, sdk = 34))
        assertNull(deny(visible = false, sdk = 26))
    }
}
