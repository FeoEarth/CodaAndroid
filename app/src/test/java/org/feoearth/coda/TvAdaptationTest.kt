// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.res.Configuration
import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TvAdaptationTest {

    @Test fun longPressReleaseCannotSelectTheNewPopupOrBlockTheNextPress() {
        val owner = TvSelectPress()
        val popup = TvSelectPress()
        val key = KeyEvent.KEYCODE_DPAD_CENTER
        assertTrue(owner.begin(key, 11))
        assertFalse(owner.begin(key, 11))
        assertTrue(owner.finish(key, 11))
        assertFalse(owner.finish(key, 11))
        assertFalse(popup.finish(key, 11))
        assertTrue(popup.begin(key, 12))
        assertFalse(popup.finish(key, 11))
        assertTrue(popup.finish(key, 12))
        assertTrue(owner.begin(key, 13))
        owner.cancel()
        assertFalse(owner.finish(key, 13))
    }

    @Test fun focusFrameScalesOnceAroundItsCenterAndIgnoresOldBlur() {
        val state = TvFocusMotionState()
        val first = Any()
        val second = Any()
        val bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 110f, 50f)
        state.reportFocused(first, bounds, 10f, 1f)
        state.reportFocused(second, bounds, 10f, 1.1f)
        state.reportBlurred(first)
        val frame = requireNotNull(state.target).frame()
        assertEquals(bounds.center, frame.center)
        assertEquals(110f, frame.width, .01f)
        state.reportBlurred(second)
        assertNull(state.target)
    }

    @Test fun pairedSettingsValidateAllFieldsBeforeApplying() {
        fun valid(vararg fields: Pair<String, Any>) =
            TvCompanionSettings.valid(JSONObject().apply { fields.forEach { put(it.first, it.second) } })
        assertTrue(valid("tvPureLyricsScale" to "Cinema", MIX_CONFIDENCE to 42, MIX_METHOD to "Smart"))
        assertTrue(valid("sourceMode" to "third-party", "network" to JSONObject().put("fakeIp", false)))
        assertFalse(valid("tvPureLyricsScale" to "ExtraLarge"))
        assertFalse(valid("wifiQuality" to "unknown", "mixAudio" to false))
        assertFalse(valid("network" to JSONObject().put("direct", "true")))
        assertFalse(valid("tvConnectEnabled" to false))
        assertFalse(valid(MIX_CONFIDENCE to 43))
        assertFalse(valid("downloadCount" to 9))
    }


    @Test
    fun tvHardwareAndManualModeResolution() {
        assertTrue(isTelevisionHardware(Configuration.UI_MODE_TYPE_TELEVISION, hasLeanback = false))
        assertTrue(isTelevisionHardware(Configuration.UI_MODE_TYPE_NORMAL, hasLeanback = true))
        assertFalse(isTelevisionHardware(Configuration.UI_MODE_TYPE_DESK, hasLeanback = false))
        assertFalse(isTelevisionHardware(Configuration.UI_MODE_TYPE_NORMAL, hasLeanback = false))

        assertTrue(resolveTvActive(InterfaceMode.Auto, hardwareTv = true))
        assertFalse(resolveTvActive(InterfaceMode.Auto, hardwareTv = false))
        assertTrue(resolveTvActive(InterfaceMode.Tv, hardwareTv = false))
        assertFalse(resolveTvActive(InterfaceMode.Standard, hardwareTv = true))
    }

    @Test
    fun lowEndTvGlassAndProfileCaps() {
        assertNull(resolveTvGlassCap(tvActive = false, lowMemory = true, totalRamBytes = 1_500_000_000L, api = 28))
        assertEquals(GlassTier.Translucent, resolveTvGlassCap(tvActive = true, lowMemory = true, totalRamBytes = 4_000_000_000L, api = 34))
        assertEquals(GlassTier.Translucent, resolveTvGlassCap(tvActive = true, lowMemory = false, totalRamBytes = 2_000_000_000L, api = 34))
        assertEquals(GlassTier.Translucent, resolveTvGlassCap(tvActive = true, lowMemory = false, totalRamBytes = 4_000_000_000L, api = 29))
        assertEquals(GlassTier.Blur, resolveTvGlassCap(tvActive = true, lowMemory = false, totalRamBytes = 4_000_000_000L, api = 32))
        assertEquals(GlassTier.Blur, resolveTvGlassCap(tvActive = true, lowMemory = false, totalRamBytes = 3_000_000_000L, api = 34))
        assertEquals(GlassTier.Reduced, resolveTvGlassCap(tvActive = true, lowMemory = false, totalRamBytes = 6_000_000_000L, api = 34))

        assertTrue(isLowEndTvProfile(tvActive = true, lowMemory = false, totalRamBytes = 2_000_000_000L, api = 33))
        assertTrue(isLowEndTvProfile(tvActive = true, lowMemory = false, totalRamBytes = 4_000_000_000L, api = 28))
        assertFalse(isLowEndTvProfile(tvActive = true, lowMemory = false, totalRamBytes = 4_000_000_000L, api = 33))
    }

    @Test
    fun inputArbiterSuppressesAirMouseJitterAndSwitchesCleanly() {
        val arbiter = TvInputArbiter(initial = TvInputMode.Directional, directionalCooldownMs = 300L)
        assertTrue(arbiter.onKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT, nowMs = 1_000L))
        assertEquals(TvInputMode.Directional, arbiter.mode)

        // Hover during cooldown is ignored even with movement.
        assertFalse(arbiter.onHoverMove(Offset(100f, 100f), deadzonePx = 24f, nowMs = 1_150L))
        assertFalse(arbiter.onHoverMove(Offset(180f, 100f), deadzonePx = 24f, nowMs = 1_250L))
        assertEquals(TvInputMode.Directional, arbiter.mode)

        // Small micro-tremor after cooldown stays within deadzone.
        assertFalse(arbiter.onHoverMove(Offset(186f, 104f), deadzonePx = 24f, nowMs = 1_400L))
        assertEquals(TvInputMode.Directional, arbiter.mode)

        // Intentional pointer displacement switches cleanly to Pointer mode.
        assertTrue(arbiter.onHoverMove(Offset(220f, 104f), deadzonePx = 24f, nowMs = 1_450L))
        assertEquals(TvInputMode.Pointer, arbiter.mode)

        // D-Pad press returns immediately to Directional mode.
        assertTrue(arbiter.onKeyCode(KeyEvent.KEYCODE_DPAD_LEFT, nowMs = 1_600L))
        assertEquals(TvInputMode.Directional, arbiter.mode)

        // Explicit click/press switches immediately to Pointer mode.
        arbiter.onPointerPress(Offset(300f, 300f), nowMs = 1_650L)
        assertEquals(TvInputMode.Pointer, arbiter.mode)
    }

    @Test
    fun stepAccumulatorHandlesWheelAndDirectionReversal() {
        val stepper = TvStepAccumulator(stepThreshold = 0.8f)
        assertEquals(0, stepper.feed(0.4f, nowMs = 100L))
        assertEquals(1, stepper.feed(0.5f, nowMs = 140L))
        // Direction reversal clears positive remainder instead of requiring extra travel.
        assertEquals(0, stepper.feed(-0.5f, nowMs = 180L))
        assertEquals(-1, stepper.feed(-0.4f, nowMs = 210L))
        // Idle gap resets leftover momentum.
        assertEquals(0, stepper.feed(0.5f, nowMs = 250L))
        assertEquals(0, stepper.feed(0.5f, nowMs = 900L))
    }

    @Test
    fun topNavigationAlwaysOpensTheChosenRoot() {
        for (tab in PhoneTab.entries) {
            val nav = PhoneNavigation().replace(PhoneDestination(tab, PhonePage.Downloads))
            assertEquals(PhoneDestination(tab), nav.openTvTab(tab).current)
        }
    }

    @Test
    fun reselectingATabOnlyPopsItsOwnStack() {
        val downloads = PhoneDestination(PhoneTab.Library, PhonePage.Downloads)
        val home = PhoneNavigation().replace(downloads).openTvTab(PhoneTab.Home)
        assertEquals(downloads, home.destination(PhoneTab.Library))
        val library = home.select(PhoneTab.Library)
        assertEquals(downloads, library.current)
        assertEquals(0, library.openTvTab(PhoneTab.Library).current.depth)
    }

    @Test
    fun lanCompanionSecurityAndUploadLifecycle() {
        val tempDir = Files.createTempDirectory("coda-tv-lan-test").toFile()
        val received = CopyOnWriteArrayList<TvLanSubmission>()
        val rotatedPins = CopyOnWriteArrayList<String>()
        val fileLatch = CountDownLatch(1)
        val urlLatch = CountDownLatch(1)

        val server = TvLanCompanionServer(
            mode = TvLanCompanionMode.Import,
            stagingDir = tempDir,
            bindHost = "127.0.0.1",
            inactivityTimeoutMs = 0L,
            onSubmission = { submission ->
                received += submission
                if (submission is TvLanSubmission.Files) fileLatch.countDown()
                if (submission is TvLanSubmission.ImportUrl) urlLatch.countDown()
            },
            onPinRotated = { rotatedPins += it },
        )
        try {
            val port = server.start()
            val host = "127.0.0.1:$port"

            // 1. DNS rebinding / bad Host header rejected.
            val badHost = sendRawHttp(port, "GET / HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n")
            assertTrue(badHost.statusLine.contains("403"))

            // 2. Cross-site Origin rejected.
            val badOrigin = sendRawHttp(
                port,
                "POST /api/url HTTP/1.1\r\nHost: $host\r\nOrigin: https://attacker.example\r\nSec-Fetch-Site: cross-site\r\nX-Coda-Token: ${server.sessionToken}\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
            )
            assertTrue(badOrigin.statusLine.contains("403"))

            // 3. Unauthenticated upload rejected.
            val unauth = sendRawHttp(
                port,
                "POST /api/upload HTTP/1.1\r\nHost: $host\r\nX-Coda-Filename: plugin.codaplugin\r\nContent-Length: 4\r\nConnection: close\r\n\r\ntest",
            )
            assertTrue(unauth.statusLine.contains("401"))

            // 4. Wrong PIN brute-force rotates PIN after MAX_PIN_FAILURES.
            val originalPin = server.pairingPin
            val wrongPin = if (originalPin == "000000") "999999" else "000000"
            repeat(TvLanCompanionServer.MAX_PIN_FAILURES) { idx ->
                val payload = JSONObject().put("pin", wrongPin).toString()
                val res = sendRawHttp(
                    port,
                    "POST /api/pair HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\nContent-Length: ${payload.length}\r\nConnection: close\r\n\r\n$payload",
                )
                if (idx < TvLanCompanionServer.MAX_PIN_FAILURES - 1) {
                    assertTrue(res.statusLine.contains("401"))
                } else {
                    assertTrue(res.statusLine.contains("429"))
                }
            }
            assertEquals(1, rotatedPins.size)
            assertEquals(server.pairingPin, rotatedPins.first())

            // 5. Pairing with current valid PIN returns session token.
            val validPinPayload = JSONObject().put("pin", server.pairingPin).toString()
            val pairRes = sendRawHttp(
                port,
                "POST /api/pair HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\nContent-Length: ${validPinPayload.length}\r\nConnection: close\r\n\r\n$validPinPayload",
            )
            assertTrue(pairRes.statusLine.contains("200"))
            val token = JSONObject(pairRes.body).getString("token")
            assertEquals(server.sessionToken, token)

            // 6. Non-HTTPS URL rejected; valid HTTPS URL accepted.
            val httpPayload = JSONObject().put("url", "http://example.com/index.json").toString()
            val badUrlRes = sendRawHttp(
                port,
                "POST /api/url HTTP/1.1\r\nHost: $host\r\nX-Coda-Token: $token\r\nContent-Length: ${httpPayload.length}\r\nConnection: close\r\n\r\n$httpPayload",
            )
            assertTrue(badUrlRes.statusLine.contains("400"))

            val httpsUrl = "https://example.com/plugins/index.json"
            val okUrlPayload = JSONObject().put("url", httpsUrl).toString()
            val okUrlRes = sendRawHttp(
                port,
                "POST /api/url HTTP/1.1\r\nHost: $host\r\nX-Coda-Token: $token\r\nContent-Length: ${okUrlPayload.length}\r\nConnection: close\r\n\r\n$okUrlPayload",
            )
            assertTrue(okUrlRes.statusLine.contains("200"))
            assertTrue(urlLatch.await(3, TimeUnit.SECONDS))
            assertTrue(received.any { it is TvLanSubmission.ImportUrl && it.url == httpsUrl })

            // 7. File upload sanitizes path traversal name and commits exact bytes.
            val bytes = "/* lx source */\nconsole.log('ok');".toByteArray(StandardCharsets.UTF_8)
            val uploadRes = sendRawHttp(
                port,
                "POST /api/upload HTTP/1.1\r\nHost: $host\r\nX-Coda-Token: $token\r\nX-Coda-Filename: ..%2F..%2Fmy-source.js\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n",
                extraBody = bytes,
            )
            assertTrue(uploadRes.statusLine.contains("200"))
            val commitRes = sendRawHttp(
                port,
                "POST /api/commit HTTP/1.1\r\nHost: $host\r\nX-Coda-Token: $token\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            )
            assertTrue(commitRes.statusLine.contains("200"))
            assertTrue(fileLatch.await(3, TimeUnit.SECONDS))
            val filesSub = received.filterIsInstance<TvLanSubmission.Files>().single()
            assertEquals(1, filesSub.items.size)
            val (stagedFile, safeName) = filesSub.items.single()
            assertEquals("my-source.js", safeName)
            assertArrayEquals(bytes, stagedFile.readBytes())
            stagedFile.delete()
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun lanCompanionTextInputModeAndPrivateIpFilter() {
        assertTrue(isPrivateLanIpv4(InetAddress.getByName("192.168.1.25") as Inet4Address))
        assertTrue(isPrivateLanIpv4(InetAddress.getByName("10.0.0.8") as Inet4Address))
        assertTrue(isPrivateLanIpv4(InetAddress.getByName("172.16.5.2") as Inet4Address))
        assertFalse(isPrivateLanIpv4(InetAddress.getByName("127.0.0.1") as Inet4Address))
        assertFalse(isPrivateLanIpv4(InetAddress.getByName("169.254.1.2") as Inet4Address))
        assertFalse(isPrivateLanIpv4(InetAddress.getByName("8.8.8.8") as Inet4Address))

        val tempDir = Files.createTempDirectory("coda-tv-text-test").toFile()
        val latch = CountDownLatch(1)
        var captured: String? = null
        val server = TvLanCompanionServer(
            mode = TvLanCompanionMode.TextInput,
            stagingDir = tempDir,
            bindHost = "127.0.0.1",
            httpsOnlyText = true,
            inactivityTimeoutMs = 0L,
            onSubmission = { sub ->
                if (sub is TvLanSubmission.Text) {
                    captured = sub.value
                    latch.countDown()
                }
            },
        )
        try {
            val port = server.start()
            val host = "127.0.0.1:$port"
            val token = server.sessionToken

            // Upload endpoint disabled in TextInput mode.
            val uploadDenied = sendRawHttp(
                port,
                "POST /api/upload HTTP/1.1\r\nHost: $host\r\nX-Coda-Token: $token\r\nContent-Length: 4\r\nConnection: close\r\n\r\ntest",
            )
            assertTrue(uploadDenied.statusLine.contains("405"))

            // Non-HTTPS text rejected when httpsOnlyText = true.
            val plainText = JSONObject().put("text", "not-a-link").toString()
            val badText = sendRawHttp(
                port,
                "POST /api/text HTTP/1.1\r\nHost: $host\r\nX-Coda-Token: $token\r\nContent-Length: ${plainText.length}\r\nConnection: close\r\n\r\n$plainText",
            )
            assertTrue(badText.statusLine.contains("400"))

            // Valid HTTPS text accepted.
            val okPayload = JSONObject().put("text", "https://signer.example.com/sign").toString()
            val okRes = sendRawHttp(
                port,
                "POST /api/text HTTP/1.1\r\nHost: $host\r\nX-Coda-Token: $token\r\nContent-Length: ${okPayload.length}\r\nConnection: close\r\n\r\n$okPayload",
            )
            assertTrue(okRes.statusLine.contains("200"))
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertEquals("https://signer.example.com/sign", captured)
            assertNotEquals("", server.qrUrl)
            assertNotNull(TvLanCompanionServer.validateHttpsImportUrl("https://example.com/a.js"))
            assertNull(TvLanCompanionServer.validateHttpsImportUrl("https://localhost/a.js"))
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun tvPureLyricsSizingScaleAndAppearance() {
        assertEquals(TvPureLyricsScale.Large, TvPureLyricsScale.Standard.next())
        assertEquals(TvPureLyricsScale.Cinema, TvPureLyricsScale.Large.next())
        assertEquals(TvPureLyricsScale.Standard, TvPureLyricsScale.Cinema.next())

        // 1080p TV (960x540dp, ~860dp lyrics stage) & wide tablet (1080x780dp)
        val tvDefault = resolveTvPureLyricsFontSize(860f, 540f, TvPureLyricsScale.Large.multiplier)
        val tvCinema = resolveTvPureLyricsFontSize(860f, 540f, TvPureLyricsScale.Cinema.multiplier)
        val tvStandard = resolveTvPureLyricsFontSize(860f, 540f, TvPureLyricsScale.Standard.multiplier)
        val tabletDefault = resolveTvPureLyricsFontSize(1080f, 780f, TvPureLyricsScale.Large.multiplier)
        val tabletCinema = resolveTvPureLyricsFontSize(1080f, 780f, TvPureLyricsScale.Cinema.multiplier)
        val hd720Default = resolveTvPureLyricsFontSize(576f, 360f, TvPureLyricsScale.Large.multiplier)

        assertTrue(tvDefault >= 62)
        assertTrue(tvCinema > tvDefault)
        assertTrue(tvStandard < tvDefault)
        assertTrue(tabletDefault >= 76)
        assertTrue(tabletCinema in 90..102)
        assertTrue(hd720Default in 48..54)

        val active = LyricRowAppearance.resolve(0, active = true, browsing = false, seek = false, sharp = false, tvPureLyrics = true)
        val next = LyricRowAppearance.resolve(1, active = false, browsing = false, seek = false, sharp = false, tvPureLyrics = true)
        val farPast = LyricRowAppearance.resolve(-6, active = false, browsing = false, seek = false, sharp = false, tvPureLyrics = true)
        assertEquals(LyricRowAppearance(1f, 0f, 1f), active)
        assertEquals(.86f, next.scale, 0.001f)
        assertTrue(farPast.blur > 5f)
        assertTrue(farPast.alpha < next.alpha)

        // Legacy non-TV behavior remains untouched.
        assertEquals(LyricRowAppearance(.30f, 3.5f, .98f), LyricRowAppearance.resolve(-12, false, false, false, false))
    }

    @Test
    fun tvTwoPaneSidebarThresholdAndOverscanPresets() {
        // Android TV 1080p/4K reports 960dp width; subtracting 88dp overscan leaves 872dp.
        assertNotNull(settingsSidebarWidth(androidx.compose.ui.unit.Dp(872f), 1f, tv = true))
        assertNotNull(settingsSidebarWidth(androidx.compose.ui.unit.Dp(720f), 1f, tv = true))
        assertNull(settingsSidebarWidth(androidx.compose.ui.unit.Dp(600f), 1f, tv = true))
        // Non-TV tablet threshold remains >= 960dp so existing tablet behavior is preserved.
        assertNull(settingsSidebarWidth(androidx.compose.ui.unit.Dp(920f), 1f, tv = false))
        assertNotNull(settingsSidebarWidth(androidx.compose.ui.unit.Dp(960f), 1f, tv = false))

        // Overscan preset resolution.
        assertEquals(androidx.compose.ui.unit.Dp(0f) to androidx.compose.ui.unit.Dp(0f), resolveTvOverscan(active = false, hardwareTv = true, preset = TvOverscanPreset.Safe))
        assertEquals(androidx.compose.ui.unit.Dp(44f) to androidx.compose.ui.unit.Dp(24f), resolveTvOverscan(active = true, hardwareTv = true, preset = TvOverscanPreset.Auto))
        assertEquals(androidx.compose.ui.unit.Dp(16f) to androidx.compose.ui.unit.Dp(8f), resolveTvOverscan(active = true, hardwareTv = false, preset = TvOverscanPreset.Auto))
        assertEquals(androidx.compose.ui.unit.Dp(16f) to androidx.compose.ui.unit.Dp(10f), resolveTvOverscan(active = true, hardwareTv = true, preset = TvOverscanPreset.Compact))
        assertEquals(androidx.compose.ui.unit.Dp(36f) to androidx.compose.ui.unit.Dp(20f), resolveTvOverscan(active = true, hardwareTv = true, preset = TvOverscanPreset.Standard))
        assertEquals(androidx.compose.ui.unit.Dp(52f) to androidx.compose.ui.unit.Dp(30f), resolveTvOverscan(active = true, hardwareTv = false, preset = TvOverscanPreset.Safe))
    }

    private data class RawHttpResponse(val statusLine: String, val body: String)

    private fun sendRawHttp(port: Int, requestHead: String, extraBody: ByteArray? = null): RawHttpResponse {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            out.write(requestHead.toByteArray(StandardCharsets.UTF_8))
            if (extraBody != null) out.write(extraBody)
            out.flush()
            val raw = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            val input = socket.getInputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                raw.write(buf, 0, n)
            }
            val text = raw.toString(StandardCharsets.UTF_8.name())
            val sep = text.indexOf("\r\n\r\n")
            val head = if (sep >= 0) text.substring(0, sep) else text
            val body = if (sep >= 0) text.substring(sep + 4) else ""
            val status = head.lineSequence().firstOrNull().orEmpty()
            return RawHttpResponse(status, body)
        }
    }
}
