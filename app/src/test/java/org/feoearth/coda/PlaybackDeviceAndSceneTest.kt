package org.feoearth.coda

import android.media.AudioDeviceInfo
import android.media.MediaRouter
import org.junit.Assert.*
import org.junit.Test

class PlaybackDeviceAndSceneTest {
    @Test fun mapsBluetoothAppleAccessoriesAndPhysicalOutputsSeparately() {
        assertEquals(PlaybackDevice("Ada’s AirPods Pro", PlaybackDeviceKind.AirPodsPro),
            playbackDevice(AudioDeviceInfo.TYPE_BLE_HEADSET, " Ada’s AirPods Pro "))
        assertEquals(PlaybackDeviceKind.AirPodsMax, playbackDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "AirPods-Max").kind)
        assertEquals(PlaybackDeviceKind.Speaker, playbackDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "JBL Charge 5").kind)
        assertEquals(PlaybackDevice("USB 音频设备", PlaybackDeviceKind.Usb), playbackDevice(AudioDeviceInfo.TYPE_USB_DEVICE, ""))
        assertEquals(PlaybackDeviceKind.Headphones, playbackDevice(AudioDeviceInfo.TYPE_WIRED_HEADSET, "").kind)
        assertEquals(PlaybackDeviceKind.Display, playbackDevice(AudioDeviceInfo.TYPE_HDMI, "TV").kind)
    }

    @Test fun selectedLegacyBluetoothAndTelevisionRoutesRetainTheirNamesAndIcons() {
        assertEquals(PlaybackDevice("AirPods Max (2)", PlaybackDeviceKind.AirPodsMax),
            legacyPlaybackDevice(MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH, "AirPods Max (2)"))
        assertEquals(PlaybackDevice("客厅电视", PlaybackDeviceKind.Display),
            legacyPlaybackDevice(MediaRouter.RouteInfo.DEVICE_TYPE_TV, "客厅电视"))
    }

    @Test fun theFourteenScenePalettesAndUnknownModeHashAreStable() {
        val keys = "default fresh beach commute night_time focus emo electronic ktv familiar rock happy folk chinese_style".split(' ')
        assertEquals(14, keys.map { ListeningMood.of(it).palette }.toSet().size)
        assertEquals(ListeningMood.of("scene_mode_focus"), ListeningMood.of("focus"))
        assertEquals(listOf(0x12799C, 0x55C2D6, 0x07324F, 0x2A5FB8), ListeningMood.of("focus").palette)
        assertEquals(ListeningMood.of("future_scene"), ListeningMood.of("scene_mode_future_scene"))
        assertEquals(0, ListeningMood.of("future_scene").turn % 45)
    }

    @Test fun searchCategoryHasItsOwnRouteAndBackReturnsToTheSameCategoryFromAnAlbum() {
        val root = PhoneDestination(PhoneTab.Explore)
        val route = SearchResultRoute("晴天", SearchTab.Albums, MusicProvider.QQ)
        val full = root.copy(searchResults = route)
        val album = CatalogEntry(123, "叶惠美", "周杰伦", null, CatalogKind.Albums, MusicProvider.QQ)
        assertEquals(1, full.depth)
        assertEquals("专辑", full.pageTitle)
        assertEquals(root, full.parent())
        assertEquals(full, full.openRelated(album).parent())
        assertNotEquals(root.pageStateKey, full.pageStateKey)
    }
}
