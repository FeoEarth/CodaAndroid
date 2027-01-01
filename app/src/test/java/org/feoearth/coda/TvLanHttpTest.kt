// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TvLanHttpTest {
    private val host = "192.168.1.35"

    @Test fun onlyUnambiguousLanAddressesAndTvRequestsCanOpenASocket() = runBlocking {
        val http = TvLanHttp { fail("unexpected socket"); Socket() }
        for (ip in listOf("localhost", "127.0.0.1", "0.0.0.0", "169.254.1.2", "8.8.8.8", "::1",
                "10.0.0.01", "10.1", "192.168.1.3.example", "192.168.1.4@host", "10.0.0.2\r\n")) {
            assertTrue(ip, runCatching { http.json(ip, 1234, "/api/info") }.exceptionOrNull() is IllegalArgumentException)
        }
        for (port in listOf(-1, 0, 65536)) {
            assertTrue(runCatching { http.events(host, port, "d=test") { _, _ -> } }.exceptionOrNull() is IllegalArgumentException)
        }
        for (target in listOf("http://example.org/api/info", "/api/info\r\nHost: x", "/other")) {
            assertTrue(runCatching { http.json(host, 1234, target) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun cannotRedirectOrReadAnUnboundedResponse() = runBlocking {
        for (header in listOf("302 Found\r\nLocation: http://example.org", "200 OK\r\nContent-Length: 500000000")) {
            var opened = 0
            val http = TvLanHttp {
                opened++
                object : Socket() {
                    override fun connect(endpoint: SocketAddress, timeout: Int) = Unit
                    override fun getOutputStream() = ByteArrayOutputStream()
                    override fun getInputStream() = ByteArrayInputStream(
                        "HTTP/1.1 $header\r\nContent-Type: application/json\r\n\r\n".toByteArray(),
                    )
                }
            }
            assertTrue(runCatching { http.json(host, 5678, "/api/info") }.exceptionOrNull() is IOException)
            assertEquals(1, opened)
        }
    }

    @Test fun nativePairingSignedCommandsSearchAndLiveEventsReachTheRealServer() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = TvConnectStore(app.getSharedPreferences("tv-lan-fixture", Context.MODE_PRIVATE))
        val keys = LinkedBlockingQueue<String>()
        val pointers = LinkedBlockingQueue<TvPointerEvent>()
        val inputs = LinkedBlockingQueue<String>()
        val server = TvConnectServer(store, app.cacheDir, "127.0.0.1", delegate = object : TvConnectServerDelegate {
            override val tvDisplayName = "客厅电视"
            override val appVersion = "test"
            override fun readAsset(path: String) = null
            override fun buildStateSnapshot(onlineDeviceIds: Set<String>) = JSONObject().put("routeTitle", "音乐库")
                .put("coverFlowAvailable", false)
                .put("input", JSONObject().put("active", true).put("id", "search"))
            override fun handleRemoteCommand(device: TvPairedDevice, action: String, params: JSONObject) = JSONObject()
            override fun handlePointer(device: TvPairedDevice, connection: String, event: TvPointerEvent) {
                pointers.offer(event)
            }
            override fun handleRemoteKey(device: TvPairedDevice, keyName: String) = keys.offer(keyName)
            override suspend fun handleRemoteInput(device: TvPairedDevice, text: String, submit: Boolean, targetId: String?) =
                inputs.offer("$targetId/$text/$submit")
            override fun handleUpdateSettings(device: TvPairedDevice, json: JSONObject) = JSONObject()
            override fun handleCatalogSearch(query: String, providerId: String?, kind: String?) = JSONObject().put("query", query)
            override fun handleRefreshPairing(device: TvPairedDevice) = JSONObject().put("message", "操作成功")
            override fun onApprovalQueued(approval: TvPendingApproval) = Unit
            override fun onDeviceListChanged() = Unit
            override fun onOnlineClientsChanged(onlineDeviceIds: Set<String>) = Unit
        })
        val port = server.start()
        val sockets = CopyOnWriteArrayList<Socket>()
        val openSocket = {
            // Only the test socket maps the advertised (validated) address to the in-process server.
            object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    assertEquals(InetSocketAddress(host, port), endpoint)
                    super.connect(InetSocketAddress("127.0.0.1", port), timeout)
                }
            }.also { sockets.add(it) }
        }
        val client = TvRemoteClient(app, TvLanHttp(openSocket))
        try {
            assertTrue(client.pairWithQrUrl("http://example.org:$port/#p=123456").isFailure)
            assertTrue(sockets.isEmpty())
            val saved = client.pairWithPin(host, port, store.pairingPin.value).getOrThrow()
            assertEquals("客厅电视", saved.tvName)
            withTimeout(8_000) { client.session.first { it.connected && it.routeTitle == "音乐库" } }
            assertFalse(client.session.value.coverFlowAvailable)
            val pointer = TvPointerLink(saved, openSocket)
            val expected = listOf(TvPointerEvent("center"), TvPointerEvent("move", 145, -73, 35),
                TvPointerEvent("scroll", 0, 100), TvPointerEvent("click"), TvPointerEvent("hold"))
            val link = launch(Dispatchers.IO) { pointer.run { expected.forEach { assertTrue(pointer.send(it)) } } }
            try {
                assertEquals(expected, List(expected.size) { pointers.poll(2, TimeUnit.SECONDS) })
            } finally {
                withTimeout(3000) { link.cancelAndJoin() }
            }
            assertEquals(TvPointerEvent("hide"), pointers.poll(2, TimeUnit.SECONDS))
            client.sendKey("right", 3)
            client.sendKey("down")
            client.sendKey("center")
            assertEquals(listOf("right", "right", "right", "down", "center"),
                List(5) { keys.poll(2, TimeUnit.SECONDS) })
            client.sendInput("旧输入", submit = false, targetId = "old")
            client.sendInput("海风", submit = true, targetId = "search")
            assertEquals("search/海风/true", inputs.poll(2, TimeUnit.SECONDS))
            assertEquals("操作成功", client.refreshTvPairingPin().getOrThrow())
            assertEquals("海 & 风", client.searchTvCatalog("海 & 风").getOrThrow().query)
            server.broadcastEvent("tick", JSONObject().put("positionMs", 12345L))
            withTimeout(8_000) { client.session.first { it.playback.positionMs == 12345L } }
            val qr = client.pairWithQrUrl(server.qrUrl(host)).getOrThrow()
            assertNotEquals(saved.deviceId, qr.deviceId)
            withTimeout(8_000) { client.session.first { it.connected && it.activeTv?.deviceId == qr.deviceId } }
            client.disconnect()
            assertTrue(sockets.all { it.isClosed })
            store.revokeDevice(qr.deviceId)
            client.connect(qr)
            val denied = withTimeout(8_000) { client.session.first { !it.connecting } }
            assertFalse(denied.connected)
            assertTrue(denied.errorMessage.orEmpty().contains("重新配对"))
        } finally {
            client.disconnect()
            server.close()
        }
    }
}
