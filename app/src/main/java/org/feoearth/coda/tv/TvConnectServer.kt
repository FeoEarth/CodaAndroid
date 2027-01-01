// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

internal interface TvConnectServerDelegate {
    val tvDisplayName: String
    val appVersion: String
    val playbackQueue: PlaybackQueue get() = PlaybackQueue()
    fun readAsset(path: String): ByteArray?
    fun buildStateSnapshot(onlineDeviceIds: Set<String>): JSONObject
    fun handleRemoteCommand(device: TvPairedDevice, action: String, params: JSONObject): JSONObject
    fun handleRemoteKey(device: TvPairedDevice, keyName: String): Boolean
    fun handleRemoteKeyStep(device: TvPairedDevice, keyName: String, count: Int): Boolean {
        var ok = false
        repeat(count.coerceIn(1, 4)) {
            if (handleRemoteKey(device, keyName)) ok = true
        }
        return ok
    }
    fun handlePointer(device: TvPairedDevice, connection: String, event: TvPointerEvent) = Unit
    fun handleRemoteTouchTilt(device: TvPairedDevice, nx: Float, ny: Float, active: Boolean) = Unit
    suspend fun handleRemoteInput(device: TvPairedDevice, text: String, submit: Boolean, targetId: String?): Boolean
    fun handleUpdateSettings(device: TvPairedDevice, json: JSONObject): JSONObject
    fun handleCatalogSearch(query: String, providerId: String?, kind: String?): JSONObject =
        JSONObject().put("ok", true).put("songs", JSONArray()).put("playlists", JSONArray()).put("albums", JSONArray())
    suspend fun handleCatalogLibrary(refresh: Boolean, offset: Int): JSONObject = JSONObject().put("ok", true)
    fun handleCatalogCollection(req: JSONObject): JSONObject = JSONObject().put("ok", true).put("tracks", JSONArray())
    fun handleCatalogPlay(device: TvPairedDevice, body: JSONObject): JSONObject = JSONObject().put("ok", false)
    fun handleRefreshPairing(device: TvPairedDevice): JSONObject = JSONObject().put("ok", true)
    fun buildConnectStateSnapshot(): JSONObject? = null
    fun handleConnectPrepareHandoff(device: TvPairedDevice, body: JSONObject): JSONObject =
        JSONObject().put("ok", false).put("reason", ConnectErrorReason.TV_NOT_READY.wire).put("error", "电视端暂不支持跨设备接续")
    fun handleConnectCommitHandoff(device: TvPairedDevice, body: JSONObject): JSONObject =
        JSONObject().put("ok", false).put("reason", ConnectErrorReason.TV_NOT_READY.wire).put("error", "电视端暂不支持跨设备接续")
    fun handleConnectAbortHandoff(device: TvPairedDevice, body: JSONObject): JSONObject =
        JSONObject().put("ok", true).put("aborted", false)
    fun handleConnectCommand(device: TvPairedDevice, body: JSONObject): JSONObject =
        JSONObject().put("ok", false).put("reason", ConnectErrorReason.TV_NOT_READY.wire).put("error", "电视端暂不支持连接控制")
    suspend fun handleDiagnosticsSummary(device: TvPairedDevice): JSONObject =
        JSONObject().put("ok", false).put("error", "电视端暂不支持远程诊断")
    fun handleDiagnosticsAccessRequest(device: TvPairedDevice): JSONObject =
        JSONObject().put("ok", false).put("error", "电视端暂不支持远程诊断")
    fun handleDiagnosticsAccessRevoke(device: TvPairedDevice): JSONObject =
        JSONObject().put("ok", true)
    fun hasDiagnosticsAccess(device: TvPairedDevice): Boolean = false
    suspend fun handleDiagnosticsEntries(
        device: TvPairedDevice, query: String?, module: String?, level: String?, sinceMinutes: Long, limit: Int, offset: Int,
    ): JSONObject = JSONObject().put("ok", false).put("error", "未获得电视端授权")
    suspend fun handleDiagnosticsExport(
        device: TvPairedDevice, format: LogFormat, output: OutputStream, query: String?, module: String?, level: String?, sinceMinutes: Long,
    ): Int = 0
    fun handleDiagnosticsMode(device: TvPairedDevice, mode: String, minutes: Int): JSONObject =
        JSONObject().put("ok", false).put("error", "电视端暂不支持远程切换日志模式")
    fun handleLoginQrStatus(): JSONObject = JSONObject().put("ok", true).put("active", false).put("phase", "idle")
    fun handleLoginQrStart(device: TvPairedDevice, provider: String, channel: String?, showOnTv: Boolean): JSONObject =
        JSONObject().put("ok", false).put("error", "电视端暂不支持远程扫码登录")
    fun handleLoginQrCancel(device: TvPairedDevice): JSONObject = JSONObject().put("ok", true)
    suspend fun handleLoginSmsSend(device: TvPairedDevice, provider: String, country: String, phone: String): JSONObject =
        JSONObject().put("ok", false).put("error", "电视端暂不支持远程短信登录")
    suspend fun handleLoginSmsVerify(device: TvPairedDevice, provider: String, country: String, phone: String, code: String): JSONObject =
        JSONObject().put("ok", false).put("error", "电视端暂不支持远程短信登录")
    fun onApprovalQueued(approval: TvPendingApproval)
    fun onDeviceListChanged()
    fun onOnlineClientsChanged(onlineDeviceIds: Set<String>)
}

/**
 * Persistent LAN HTTP + Server-Sent Events (SSE) server powering Coda TV Connect.
 * Serves the Coda-aligned Companion Web UI, native Phone Coda remote & sync APIs,
 * HMAC-SHA256 authenticated requests, ECDH/QR encrypted pairing, and AES-256-GCM
 * replay-protected sensitive payloads (always gated by TV-side confirmation).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TvConnectServer(
    private val store: TvConnectStore,
    private val stagingDir: File,
    private val bindHost: String = "0.0.0.0",
    private val preferredPort: Int = 0,
    private val delegate: TvConnectServerDelegate,
) : Closeable {
    private val serverDispatcher = Dispatchers.IO.limitedParallelism(MAX_SERVER_PARALLELISM)
    private val scope = CoroutineScope(SupervisorJob() + serverDispatcher)
    private val connectionSlots = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private val staticCache = ConcurrentHashMap<String, ByteArray>()
    private var server: ServerSocket? = null
    @Volatile private var https: SSLServerSocket? = null
    @Volatile
    private var closed = false
    private var acceptJob: Job? = null
    private var heartbeatJob: Job? = null

    private class SseClient(
        val id: String,
        val deviceId: String,
        val socket: Socket,
        val output: OutputStream,
        val queue: Channel<ByteArray> = Channel(capacity = SSE_QUEUE_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST),
    ) {
        @Volatile var writerJob: Job? = null
        @Volatile var writeStartedAtMs: Long = 0L

        fun close() {
            queue.close()
            writerJob?.cancel()
            runCatching { socket.close() }
        }
    }

    private class WsClient(
        val id: String,
        val device: TvPairedDevice,
        val socket: Socket,
        val output: OutputStream,
        val queue: Channel<ByteArray> = Channel(capacity = WS_QUEUE_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST),
    ) {
        @Volatile var writerJob: Job? = null
        val pointer = TvPointerStream(id, device.secretKey)
        @Volatile var readerJob: Job? = null
        @Volatile var writeStartedAtMs: Long = 0L

        fun close(sendCloseFrame: Boolean = false) {
            if (sendCloseFrame) {
                runCatching {
                    output.write(TvWebSocket.encodeCloseFrame(1000))
                    output.flush()
                }
            }
            queue.close()
            writerJob?.cancel()
            readerJob?.cancel()
            runCatching { socket.close() }
        }
    }

    private val sseClients = CopyOnWriteArrayList<SseClient>()
    private val wsClients = CopyOnWriteArrayList<WsClient>()
    private val uploadLock = Any()
    private val stagedByDevice = mutableMapOf<String, MutableList<Pair<File, String>>>()
    private val stagedBytesByDevice = mutableMapOf<String, Long>()

    val port: Int get() = server?.localPort ?: 0
    val isRunning: Boolean get() = !closed && server?.isClosed == false

    fun onlineDeviceIds(): Set<String> = buildSet {
        sseClients.forEach { add(it.deviceId) }
        wsClients.forEach { add(it.device.id) }
    }

    fun shortUrl(ip: String): String = "http://$ip:$port"

    fun qrUrl(ip: String): String = "http://$ip:$port/#p=${store.pairingPin.value}&k=${store.qrKeyB64.value}"

    /** Both sockets use the same router, limits, approval queue and paired device store. */
    @Synchronized
    fun serveHttps(identity: TvLocalTls?, preferred: Int = 41891): TvHttpsEndpoint? {
        runCatching { https?.close() }
        https = null
        if (identity == null || !isRunning) return null
        val listener = identity.context.serverSocketFactory.createServerSocket() as SSLServerSocket
        try {
            listener.enabledProtocols = listener.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            bindListener(listener, preferred)
            https = listener
            scope.launch { acceptLoop(listener) }
            return TvHttpsEndpoint(listener.localPort, identity.fingerprint)
        } catch (failure: Exception) {
            listener.close()
            throw failure
        }
    }

    private fun bindListener(listener: ServerSocket, preferred: Int) {
        listener.reuseAddress = true
        val address = InetAddress.getByName(bindHost)
        try {
            listener.bind(InetSocketAddress(address, preferred), 32)
        } catch (busy: java.net.BindException) {
            if (preferred == 0) throw busy
            listener.bind(InetSocketAddress(address, 0), 32)
        }
    }

    fun start(): Int {
        check(!closed) { "TvConnectServer already closed" }
        stagingDir.mkdirs()
        val socket = ServerSocket().apply { bindListener(this, preferredPort) }
        server = socket
        CodaLogger.event(LogModule.TV, "connect.server.start", value = socket.localPort.toLong())
        acceptJob = scope.launch { acceptLoop(socket) }
        heartbeatJob = scope.launch {
            while (isActive && !closed) {
                delay(15_000L)
                store.clearExpiredApprovals()
                reapStalledClients()
                sendHeartbeats()
            }
        }
        return socket.localPort
    }

    fun broadcastEvent(event: String, payload: JSONObject) {
        if (closed || (sseClients.isEmpty() && wsClients.isEmpty())) return
        if (sseClients.isNotEmpty()) {
            val frame = "event: $event\ndata: $payload\n\n".toByteArray(StandardCharsets.UTF_8)
            enqueueSseFrame(frame)
        }
        if (wsClients.isNotEmpty()) {
            val wsFrame = TvWebSocket.encodeTextFrame(
                JSONObject().put("type", event).put("data", payload).toString(),
            )
            enqueueWsFrame(wsFrame)
        }
    }

    fun disconnectDevice(deviceId: String) {
        val matchingSse = sseClients.filter { it.deviceId == deviceId }
        val matchingWs = wsClients.filter { it.device.id == deviceId }
        if (matchingSse.isNotEmpty() || matchingWs.isNotEmpty()) {
            matchingSse.forEach { client ->
                sseClients.remove(client)
                client.close()
            }
            matchingWs.forEach { client ->
                wsClients.remove(client)
                client.close(sendCloseFrame = true)
                delegate.handlePointer(client.device, client.id, TvPointerEvent("hide"))
                delegate.handleRemoteTouchTilt(client.device, 0f, 0f, false)
            }
            delegate.onOnlineClientsChanged(onlineDeviceIds())
        }
        discardDeviceUploads(deviceId)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        serveHttps(null)
        runCatching { server?.close() }
        server = null
        acceptJob?.cancel()
        heartbeatJob?.cancel()
        sseClients.forEach { it.close() }
        sseClients.clear()
        wsClients.forEach { it.close(sendCloseFrame = false) }
        wsClients.clear()
        staticCache.clear()
        discardAllUploads()
        scope.cancel()
        delegate.onOnlineClientsChanged(emptySet())
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!closed && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            val peer = client.inetAddress
            if ((!peer.isLoopbackAddress && (peer !is java.net.Inet4Address || !isPrivateLanIpv4(peer))) ||
                !connectionSlots.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            scope.launch {
                try {
                    handleConnection(client)
                } finally {
                    connectionSlots.release()
                }
            }
        }
    }

    private suspend fun handleConnection(socket: Socket) {
        var keepOpenForSse = false
        try {
            if (socket is SSLSocket) {
                socket.soTimeout = 6_000
                socket.startHandshake()
            }
            socket.soTimeout = 20_000
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = socket.getOutputStream()
            val req = try {
                readRequestHead(input, socket is SSLSocket)
            } catch (_: RequestTooLargeException) {
                writeJson(output, 413, "Payload Too Large", """{"error":"请求头过大"}""")
                return
            } catch (_: IOException) {
                return
            } ?: return

            if (!isAllowedHost(req.headers["host"], socket.localPort)) {
                writeJson(output, 403, "Forbidden", """{"error":"无效的主机头"}""")
                return
            }
            if (req.method == "POST" && !isAllowedOrigin(req)) {
                writeJson(output, 403, "Forbidden", """{"error":"拒绝跨站请求"}""")
                return
            }

            when {
                req.method == "GET" && (req.path == "/" || req.path == "/index.html") ->
                    serveStatic(output, "index.html", "text/html; charset=utf-8")
                req.method == "GET" && req.path == "/style.css" ->
                    serveStatic(output, "style.css", "text/css; charset=utf-8")
                req.method == "GET" && req.path == "/crypto.js" ->
                    serveStatic(output, "crypto.js", "application/javascript; charset=utf-8")
                req.method == "GET" && req.path == "/pointer.js" ->
                    serveStatic(output, "pointer.js", "application/javascript; charset=utf-8")
                req.method == "GET" && req.path == "/player.js" ->
                    serveStatic(output, "player.js", "application/javascript; charset=utf-8")
                req.method == "GET" && req.path == "/queue.js" ->
                    serveStatic(output, "queue.js", "application/javascript; charset=utf-8")
                req.method == "GET" && req.path == "/library.js" ->
                    serveStatic(output, "library.js", "application/javascript; charset=utf-8")
                req.method == "GET" && req.path == "/settings.js" ->
                    serveStatic(output, "settings.js", "application/javascript; charset=utf-8")
                req.method == "GET" && req.path == "/app.js" ->
                    serveStatic(output, "app.js", "application/javascript; charset=utf-8")
                req.method == "GET" && req.path == "/api/info" -> {
                    val info = JSONObject()
                        .put("ok", true)
                        .put("httpsPort", https?.localPort ?: 0)
                        .put("protocol", 2)
                        .put("connectProtocol", CONNECT_PROTOCOL_VERSION)
                        .put("websocket", true)
                        .put("tvName", delegate.tvDisplayName)
                        .put("appVersion", delegate.appVersion)
                        .put("pairedCount", store.devices.value.size)
                        .put("onlineCount", onlineDeviceIds().size)
                    val challenge = req.query["challenge"].orEmpty()
                    if (challenge.matches(Regex("probe_[a-zA-Z0-9_-]{16}"))) {
                        store.findDevice(req.query["d"].orEmpty())?.takeIf { !it.tlsOnly || req.secure }?.let { paired ->
                            val endpoint = "${socket.localAddress.hostAddress}:${socket.localPort}"
                            info.put("proof", TvConnectCrypto.signRequest(paired.secretKey, "TV-ENDPOINT", "$endpoint/$challenge", 0))
                        }
                    }
                    writeJson(output, 200, "OK", info.toString())
                }
                req.method == "POST" && req.path == "/api/pair" -> handlePair(req, input, output)
                req.method == "GET" && req.path == "/api/events" -> {
                    keepOpenForSse = handleSse(req, socket, output)
                }
                req.method == "GET" && req.path == "/api/ws" -> {
                    keepOpenForSse = handleWebSocket(req, input, socket, output)
                }
                req.method == "GET" && req.path == "/api/state" -> {
                    val device = authenticate(req, output) ?: return
                    store.touchDevice(device.id)
                    writeJson(output, 200, "OK", delegate.buildStateSnapshot(onlineDeviceIds()).toString())
                }
                req.method == "GET" && req.path == "/api/connect/state" -> {
                    val device = authenticate(req, output) ?: return
                    store.touchDevice(device.id)
                    val snapshot = delegate.buildConnectStateSnapshot()
                    if (snapshot == null) {
                        writeJson(output, 503, "Service Unavailable", """{"ok":false,"reason":"tv_not_ready","error":"电视播放服务尚未就绪"}""")
                    } else {
                        writeJson(output, 200, "OK", snapshot.toString())
                    }
                }
                req.method == "POST" && req.path == "/api/connect/handoff/prepare" -> {
                    val device = authenticate(req, output) ?: return
                    store.touchDevice(device.id)
                    val body = readJsonBody(req, input, output, MAX_CONNECT_PAYLOAD_BYTES) ?: return
                    writeConnectResult(output, delegate.handleConnectPrepareHandoff(device, body))
                }
                req.method == "POST" && req.path == "/api/connect/handoff/commit" -> {
                    val device = authenticate(req, output) ?: return
                    store.touchDevice(device.id)
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    writeConnectResult(output, delegate.handleConnectCommitHandoff(device, body))
                }
                req.method == "POST" && req.path == "/api/connect/handoff/abort" -> {
                    val device = authenticate(req, output) ?: return
                    store.touchDevice(device.id)
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    writeJson(output, 200, "OK", delegate.handleConnectAbortHandoff(device, body).toString())
                }
                req.method == "POST" && req.path == "/api/connect/command" -> {
                    val device = authenticate(req, output) ?: return
                    store.touchDevice(device.id)
                    val body = readJsonBody(req, input, output, MAX_CONNECT_PAYLOAD_BYTES) ?: return
                    writeConnectResult(output, delegate.handleConnectCommand(device, body))
                }
                req.method == "POST" && req.path == "/api/remote/command" -> {
                    val device = authenticate(req, output) ?: return
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    val action = body.optString("action", "").trim()
                    if (action.isEmpty()) {
                        writeJson(output, 400, "Bad Request", """{"error":"缺少控制动作"}""")
                        return
                    }
                    val result = delegate.handleRemoteCommand(device, action, body)
                    writeJson(output, 200, "OK", result.toString())
                }
                req.method == "POST" && req.path == "/api/remote/key" -> {
                    val device = authenticate(req, output) ?: return
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    val key = body.optString("key", "").trim().lowercase(Locale.ROOT)
                    val count = body.optInt("count", 1).coerceIn(1, 4)
                    val ok = if (count > 1) delegate.handleRemoteKeyStep(device, key, count) else delegate.handleRemoteKey(device, key)
                    writeJson(output, if (ok) 200 else 400, if (ok) "OK" else "Bad Request", JSONObject().put("ok", ok).toString())
                }
                req.method == "POST" && req.path == "/api/remote/input" -> {
                    val device = authenticate(req, output) ?: return
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    val text = body.optString("text", "")
                    if (text.length > MAX_TEXT_LENGTH) {
                        writeJson(output, 413, "Payload Too Large", """{"error":"输入内容过长"}""")
                        return
                    }
                    val submit = body.optBoolean("submit", false)
                    val target = if (body.isNull("targetId")) null else body.optString("targetId")
                    if (delegate.handleRemoteInput(device, text, submit, target)) {
                        writeJson(output, 200, "OK", """{"ok":true}""")
                    } else {
                        writeJson(output, 409, "Conflict", """{"error":"电视输入框已切换，请重新打开电视输入"}""")
                    }
                }
                req.method == "POST" && req.path == "/api/settings" -> {
                    val device = authenticate(req, output) ?: return
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    val result = delegate.handleUpdateSettings(device, body)
                    if (result.has("error")) writeJson(output, 400, "Bad Request", result.toString())
                    else writeJson(output, 200, "OK", result.toString())
                }
                req.method == "POST" && req.path == "/api/devices/revoke" -> {
                    val device = authenticate(req, output) ?: return
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    val targetId = body.optString("deviceId", "").trim().ifEmpty { device.id }
                    val revoked = store.revokeDevice(targetId)
                    if (revoked) {
                        disconnectDevice(targetId)
                        delegate.onDeviceListChanged()
                    }
                    writeJson(output, 200, "OK", JSONObject().put("ok", revoked).toString())
                }
                req.method == "POST" && req.path == "/api/pairing/refresh" -> {
                    val device = authenticate(req, output) ?: return
                    val result = delegate.handleRefreshPairing(device)
                    writeJson(output, 200, "OK", result.toString())
                }
                req.method == "GET" && req.path == "/api/queue" -> {
                    authenticate(req, output) ?: return
                    val offset = req.query["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    val page = delegate.playbackQueue.tvPage(offset, req.query["q"].orEmpty())
                    writeJson(output, 200, "OK", page.toString())
                }
                req.method == "GET" && req.path == "/api/catalog/search" -> {
                    authenticate(req, output) ?: return
                    val q = req.query["q"].orEmpty().trim()
                    val provider = req.query["provider"]?.trim()?.takeIf(String::isNotEmpty)
                    val kind = req.query["kind"]?.trim()?.takeIf(String::isNotEmpty)
                    val result = delegate.handleCatalogSearch(q, provider, kind)
                    writeJson(output, 200, "OK", result.toString())
                }
                req.method == "GET" && req.path == "/api/catalog/library" -> {
                    authenticate(req, output) ?: return
                    val offset = req.query["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    val result = delegate.handleCatalogLibrary(refresh = offset == 0 && req.query["refresh"] == "1", offset = offset)
                    writeJson(output, 200, "OK", result.toString())
                }
                req.method == "POST" && req.path == "/api/catalog/collection" -> {
                    authenticate(req, output) ?: return
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    val result = delegate.handleCatalogCollection(body)
                    val ok = result.optBoolean("ok", true)
                    writeJson(output, if (ok) 200 else 502, if (ok) "OK" else "Bad Gateway", result.toString())
                }
                req.method == "POST" && req.path == "/api/catalog/play" -> {
                    val device = authenticate(req, output) ?: return
                    val body = readJsonBody(req, input, output, MAX_CAST_PAYLOAD_BYTES) ?: return
                    val result = delegate.handleCatalogPlay(device, body)
                    val ok = result.optBoolean("ok", false)
                    writeJson(output, if (ok) 200 else 400, if (ok) "OK" else "Bad Request", result.toString())
                }
                req.method == "POST" && req.path == "/api/upload" -> handleUpload(req, input, output)
                req.method == "POST" && req.path == "/api/commit" -> handleCommit(req, output)
                req.method == "POST" && req.path == "/api/import/url" -> handleImportUrl(req, input, output)
                req.method == "POST" && req.path == "/api/secure/sync" -> handleSecureSync(req, input, output)
                req.method == "POST" && req.path == "/api/secure/plugin-action" -> handleSecurePluginAction(req, input, output)
                req.method == "POST" && req.path == "/api/secure/login/import" -> handleLoginImport(req, input, output)
                req.method == "POST" && req.path == "/api/secure/account" -> handleSecureAccount(req, input, output)
                req.method == "POST" && req.path == "/api/secure/bundle" -> handleSecureBundle(req, input, output)
                req.method == "GET" && req.path == "/api/diagnostics/summary" -> {
                    val device = authenticate(req, output) ?: return
                    writeJson(output, 200, "OK", delegate.handleDiagnosticsSummary(device).toString())
                }
                req.method == "POST" && req.path == "/api/diagnostics/access/request" -> {
                    val device = authenticate(req, output) ?: return
                    val result = delegate.handleDiagnosticsAccessRequest(device)
                    val ok = result.optBoolean("ok", false)
                    val already = result.optBoolean("granted", false)
                    val (code, label) = when {
                        !ok -> 400 to "Bad Request"
                        already -> 200 to "OK"
                        else -> 202 to "Accepted"
                    }
                    writeJson(output, code, label, result.toString())
                }
                req.method == "POST" && req.path == "/api/diagnostics/access/revoke" -> {
                    val device = authenticate(req, output) ?: return
                    writeJson(output, 200, "OK", delegate.handleDiagnosticsAccessRevoke(device).toString())
                }
                req.method == "GET" && req.path == "/api/diagnostics/entries" -> {
                    val device = authenticate(req, output) ?: return
                    if (!delegate.hasDiagnosticsAccess(device)) {
                        writeJson(output, 403, "Forbidden", """{"ok":false,"error":"需要先在电视端确认日志访问授权"}""")
                        return
                    }
                    val q = req.query["q"]?.takeIf { it.isNotBlank() }
                    val module = req.query["module"]?.takeIf { it.isNotBlank() }
                    val level = req.query["level"]?.takeIf { it.isNotBlank() }
                    val sinceMinutes = req.query["sinceMinutes"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    val limit = req.query["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 100
                    val offset = req.query["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    val result = delegate.handleDiagnosticsEntries(device, q, module, level, sinceMinutes, limit, offset)
                    writeJson(output, 200, "OK", result.toString())
                }
                req.method == "GET" && req.path == "/api/diagnostics/export" -> handleDiagnosticsExport(req, output)
                req.method == "POST" && req.path == "/api/diagnostics/mode" -> {
                    val device = authenticate(req, output) ?: return
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    val mode = body.optString("mode", "").trim()
                    val minutes = body.optInt("minutes", 15)
                    val result = delegate.handleDiagnosticsMode(device, mode, minutes)
                    val ok = result.optBoolean("ok", false)
                    writeJson(output, if (ok) 200 else 400, if (ok) "OK" else "Bad Request", result.toString())
                }
                req.method == "GET" && req.path == "/api/login/qr/status" -> {
                    authenticate(req, output) ?: return
                    writeJson(output, 200, "OK", delegate.handleLoginQrStatus().toString())
                }
                req.method == "POST" && req.path == "/api/login/qr/start" -> {
                    val device = authenticate(req, output) ?: return
                    val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
                    val provider = body.optString("provider", "").trim()
                    val channel = body.optString("channel", "").trim().takeIf { it.isNotEmpty() }
                    val showOnTv = body.optBoolean("showOnTv", false)
                    val result = delegate.handleLoginQrStart(device, provider, channel, showOnTv)
                    val ok = result.optBoolean("ok", false)
                    writeJson(output, if (ok) 200 else 400, if (ok) "OK" else "Bad Request", result.toString())
                }
                req.method == "POST" && req.path == "/api/login/qr/cancel" -> {
                    val device = authenticate(req, output) ?: return
                    writeJson(output, 200, "OK", delegate.handleLoginQrCancel(device).toString())
                }
                req.method == "POST" && req.path == "/api/secure/login/sms/send" -> handleSecureLoginSmsSend(req, input, output)
                req.method == "POST" && req.path == "/api/secure/login/sms/verify" -> handleSecureLoginSmsVerify(req, input, output)
                else -> writeJson(output, 404, "Not Found", """{"error":"未找到接口"}""")
            }
        } catch (_: IOException) {
            // Connection dropped by client.
        } finally {
            if (!keepOpenForSse) runCatching { socket.close() }
        }
    }

    private fun serveStatic(output: OutputStream, name: String, contentType: String) {
        val bytes = staticCache[name] ?: delegate.readAsset(name)?.also { staticCache.putIfAbsent(name, it) }
        if (bytes == null) {
            writeJson(output, 404, "Not Found", """{"error":"资源不存在"}""")
            return
        }
        writeRaw(output, 200, "OK", contentType, bytes)
    }

    private fun handlePair(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return

        // Mode 1: QR-fragment AES-256-GCM encrypted pairing request.
        val qrEnvelope = TvConnectCrypto.EncryptedEnvelope.fromJson(body)
        if (qrEnvelope != null && !body.has("pubKey")) {
            val qrKey = TvConnectCrypto.decodeBase64Url(store.qrKeyB64.value)
            val decrypted = runCatching {
                JSONObject(TvConnectCrypto.decryptAesGcmText(qrKey, qrEnvelope, "qr-pair"))
            }.getOrNull()
            if (decrypted == null) {
                store.recordPairingFailure()
                writeJson(output, 401, "Unauthorized", """{"error":"二维码已过期，请刷新电视端配对码"}""")
                return
            }
            val pin = decrypted.optString("pin", "").trim()
            if (!store.verifyPin(pin)) {
                CodaLogger.event(LogModule.TV, "connect.pair.failed", LogLevel.WARN, value = 1L)
                writeJson(output, 401, "Unauthorized", """{"error":"配对码无效或已过期"}""")
                return
            }
            val device = store.registerPairedDevice(
                name = decrypted.optString("deviceName", ""),
                clientType = decrypted.optString("clientType", "web"),
                tlsOnly = req.secure, onEvicted = ::disconnectDevice,
            )
            CodaLogger.event(LogModule.TV, "connect.pair.ok", value = 1L)
            delegate.onDeviceListChanged()
            val secretPayload = JSONObject()
                .put("deviceId", device.id)
                .put("secretKey", device.secretB64)
                .put("tvName", delegate.tvDisplayName)
                .toString()
            val encResp = TvConnectCrypto.encryptAesGcmText(qrKey, secretPayload, "qr-pair-resp")
            writeJson(output, 200, "OK", JSONObject().put("ok", true).put("encrypted", encResp.toJson()).toString())
            return
        }

        // Mode 2: Native Phone Coda ECDH P-256 pairing (never downgrades to plaintext secret delivery).
        val peerPubKey = body.optString("pubKey", "").trim()
        if (!req.secure && peerPubKey.isEmpty()) {
            writeJson(output, 403, "Forbidden", """{"error":"请扫描电视二维码，或使用 HTTPS 输入配对码"}""")
            return
        }
        val pin = body.optString("pin", "").trim()
        if (!store.verifyPin(pin)) {
            CodaLogger.event(LogModule.TV, "connect.pair.failed", LogLevel.WARN, value = 2L)
            writeJson(output, 401, "Unauthorized", """{"error":"配对码不正确（多次错误将自动刷新）"}""")
            return
        }
        if (peerPubKey.isNotEmpty()) {
            val ecdhSession = runCatching {
                val ownPair = TvConnectCrypto.generateEcdhKeyPair()
                val pairKey = TvConnectCrypto.deriveEcdhPairingKey(ownPair, peerPubKey, pin)
                ownPair to pairKey
            }.getOrNull()
            if (ecdhSession == null) {
                CodaLogger.event(LogModule.TV, "connect.pair.failed", LogLevel.WARN, value = 3L)
                writeJson(output, 400, "Bad Request", """{"error":"ECDH 密钥协商失败，请重试配对"}""")
                return
            }
            val (ownPair, pairKey) = ecdhSession
            val device = store.registerPairedDevice(
                name = body.optString("deviceName", ""),
                clientType = body.optString("clientType", "android"),
                tlsOnly = req.secure, onEvicted = ::disconnectDevice,
            )
            CodaLogger.event(LogModule.TV, "connect.pair.ok", value = 2L)
            delegate.onDeviceListChanged()
            val secretPayload = JSONObject()
                .put("deviceId", device.id)
                .put("secretKey", device.secretB64)
                .put("tvName", delegate.tvDisplayName)
                .toString()
            val env = TvConnectCrypto.encryptAesGcmText(pairKey, secretPayload, "ecdh-pair")
            val ecdhResp = JSONObject()
                .put("ok", true)
                .put("pubKey", TvConnectCrypto.encodeBase64Url(ownPair.public.encoded))
                .put("iv", env.iv)
                .put("ct", env.ct)
            writeJson(output, 200, "OK", ecdhResp.toString())
            return
        }

        // Mode 3: Manual browser short-URL + 6-digit PIN pairing.
        val device = store.registerPairedDevice(
            name = body.optString("deviceName", ""),
            clientType = body.optString("clientType", "web"),
            tlsOnly = req.secure, onEvicted = ::disconnectDevice,
        )
        CodaLogger.event(LogModule.TV, "connect.pair.ok", value = 3L)
        delegate.onDeviceListChanged()
        val resp = JSONObject()
            .put("ok", true)
            .put("deviceId", device.id)
            .put("secretKey", device.secretB64)
            .put("tvName", delegate.tvDisplayName)
        writeJson(output, 200, "OK", resp.toString())
    }

    private fun handleSse(req: HttpRequestHead, socket: Socket, output: OutputStream): Boolean {
        val deviceId = req.query["d"].orEmpty()
        val ts = req.query["ts"]?.toLongOrNull() ?: 0L
        val sig = req.query["sig"].orEmpty()
        val device = store.findDevice(deviceId)?.takeIf { !it.tlsOnly || req.secure }
        if (device == null || !TvConnectCrypto.verifyRequestSignature(device.secretKey, "GET", "/api/events", ts, sig)) {
            writeJson(output, 401, "Unauthorized", """{"error":"设备认证失败"}""")
            return false
        }
        store.touchDevice(device.id)
        val existing = sseClients.filter { it.deviceId == device.id }
        if (existing.size >= MAX_SSE_PER_DEVICE) {
            existing.take(existing.size - MAX_SSE_PER_DEVICE + 1).forEach { old ->
                if (sseClients.remove(old)) old.close()
            }
        }
        runCatching { socket.keepAlive = true }
        socket.soTimeout = 0
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache, no-store\r\n")
            append("Connection: keep-alive\r\n")
            append("X-Accel-Buffering: no\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.UTF_8))
        output.flush()
        val client = SseClient(UUID.randomUUID().toString(), device.id, socket, output)
        sseClients.add(client)
        delegate.onOnlineClientsChanged(onlineDeviceIds())
        val initial = delegate.buildStateSnapshot(onlineDeviceIds())
        client.queue.trySend("event: state\ndata: $initial\n\n".toByteArray(StandardCharsets.UTF_8))
        delegate.buildConnectStateSnapshot()?.let { connectInitial ->
            client.queue.trySend("event: connect_state\ndata: $connectInitial\n\n".toByteArray(StandardCharsets.UTF_8))
        }
        client.writerJob = scope.launch {
            try {
                for (frame in client.queue) {
                    client.writeStartedAtMs = System.currentTimeMillis()
                    client.output.write(frame)
                    client.output.flush()
                    client.writeStartedAtMs = 0L
                }
            } catch (_: IOException) {
                // Client disconnected or reaped after write stall.
            } finally {
                client.writeStartedAtMs = 0L
                val removed = sseClients.remove(client)
                client.close()
                if (removed && !closed) {
                    delegate.onOnlineClientsChanged(onlineDeviceIds())
                }
            }
        }
        return true
    }

    private fun handleWebSocket(
        req: HttpRequestHead,
        input: InputStream,
        socket: Socket,
        output: OutputStream,
    ): Boolean {
        if (!isAllowedOrigin(req)) {
            writeJson(output, 403, "Forbidden", """{"error":"拒绝跨站 WebSocket 连接"}""")
            return false
        }
        val upgrade = req.headers["upgrade"]?.trim().orEmpty()
        val version = req.headers["sec-websocket-version"]?.trim().orEmpty()
        val wsKey = req.headers["sec-websocket-key"]
        if (!upgrade.equals("websocket", ignoreCase = true) || version != "13" || !TvWebSocket.isValidClientKey(wsKey)) {
            writeJson(output, 400, "Bad Request", """{"error":"无效的 WebSocket 握手请求"}""")
            return false
        }
        val deviceId = req.query["d"].orEmpty()
        val ts = req.query["ts"]?.toLongOrNull() ?: 0L
        val sig = req.query["sig"].orEmpty()
        val device = store.findDevice(deviceId)?.takeIf { !it.tlsOnly || req.secure }
        if (device == null || !TvConnectCrypto.verifyRequestSignature(device.secretKey, "GET", "/api/ws", ts, sig)) {
            writeJson(output, 401, "Unauthorized", """{"error":"设备认证失败"}""")
            return false
        }
        store.touchDevice(device.id)
        val existing = wsClients.filter { it.device.id == device.id }
        if (existing.size >= MAX_WS_PER_DEVICE) {
            existing.take(existing.size - MAX_WS_PER_DEVICE + 1).forEach { old ->
                if (wsClients.remove(old)) {
                    old.close(sendCloseFrame = true)
                    delegate.handlePointer(old.device, old.id, TvPointerEvent("hide"))
                }
            }
        }
        runCatching {
            socket.keepAlive = true
            socket.tcpNoDelay = true
        }
        socket.soTimeout = 0
        output.write(TvWebSocket.buildUpgradeResponse(requireNotNull(wsKey)))
        output.flush()

        val client = WsClient(UUID.randomUUID().toString(), device, socket, output)
        wsClients.add(client)
        delegate.onOnlineClientsChanged(onlineDeviceIds())

        val initialState = delegate.buildStateSnapshot(onlineDeviceIds())
        client.queue.trySend(
            TvWebSocket.encodeTextFrame(JSONObject().put("type", "state").put("pointerNonce", client.id).put("data", initialState).toString()),
        )
        delegate.buildConnectStateSnapshot()?.let { connectInitial ->
            client.queue.trySend(
                TvWebSocket.encodeTextFrame(JSONObject().put("type", "connect_state").put("data", connectInitial).toString()),
            )
        }

        fun cleanup() {
            client.writeStartedAtMs = 0L
            val removed = wsClients.remove(client)
            client.close(sendCloseFrame = false)
            if (removed) {
                delegate.handlePointer(device, client.id, TvPointerEvent("hide"))
                delegate.handleRemoteTouchTilt(device, 0f, 0f, false)
                if (!closed) {
                    delegate.onOnlineClientsChanged(onlineDeviceIds())
                }
            }
        }

        client.writerJob = scope.launch {
            try {
                for (frame in client.queue) {
                    client.writeStartedAtMs = System.currentTimeMillis()
                    client.output.write(frame)
                    client.output.flush()
                    client.writeStartedAtMs = 0L
                }
            } catch (_: IOException) {
                // Client disconnected or reaped after write stall.
            } finally {
                cleanup()
            }
        }

        client.readerJob = scope.launch {
            try {
                while (isActive && !closed) {
                    val frame = TvWebSocket.readClientFrame(input) ?: break
                    when (frame) {
                        is TvWebSocket.IncomingFrame.Close -> break
                        is TvWebSocket.IncomingFrame.Ping -> client.queue.trySend(TvWebSocket.encodePongFrame(frame.payload))
                        is TvWebSocket.IncomingFrame.Pong -> store.touchDevice(device.id)
                        is TvWebSocket.IncomingFrame.Text -> {
                            store.touchDevice(device.id)
                            handleWebSocketMessage(client, frame.text)
                        }
                    }
                }
            } catch (_: IOException) {
                // Client disconnected or violated frame limits.
            } finally {
                cleanup()
            }
        }
        return true
    }

    private suspend fun handleWebSocketMessage(client: WsClient, text: String) {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (obj.optString("type", "").trim().lowercase(Locale.ROOT)) {
            "ping" -> {
                val pong = JSONObject().put("type", "pong").put("t", obj.optLong("t", 0L))
                client.queue.trySend(TvWebSocket.encodeTextFrame(pong.toString()))
            }
            "key" -> {
                val key = obj.optString("key", "").trim().lowercase(Locale.ROOT)
                val count = obj.optInt("count", 1).coerceIn(1, 4)
                if (key.isNotEmpty()) {
                    delegate.handleRemoteKeyStep(client.device, key, count)
                }
            }
            "pointer" -> {
                if (text.length > 384 || client !in wsClients || store.findDevice(client.device.id) == null) return
                val event = client.pointer.accept(obj) ?: return
                delegate.handlePointer(client.device, client.id, event)
            }
            "touch_tilt" -> {
                val rawX = obj.optDouble("nx", 0.0).toFloat()
                val rawY = obj.optDouble("ny", 0.0).toFloat()
                val nx = if (rawX.isFinite()) rawX.coerceIn(-1f, 1f) else 0f
                val ny = if (rawY.isFinite()) rawY.coerceIn(-1f, 1f) else 0f
                val active = obj.optBoolean("active", false)
                delegate.handleRemoteTouchTilt(client.device, nx, ny, active)
            }
            "command" -> {
                val action = obj.optString("action", "").trim()
                if (action.isNotEmpty()) {
                    delegate.handleRemoteCommand(client.device, action, obj)
                }
            }
            "input" -> {
                val inputText = obj.optString("text", "")
                if (inputText.length <= MAX_TEXT_LENGTH) {
                    val submit = obj.optBoolean("submit", false)
                    val target = if (obj.isNull("targetId")) null else obj.optString("targetId")
                    delegate.handleRemoteInput(client.device, inputText, submit, target)
                }
            }
        }
    }

    private fun handleUpload(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val device = authenticate(req, output) ?: return
        val length = req.contentLength
        if (length <= 0L || length > MAX_SINGLE_FILE_BYTES) {
            writeJson(output, 413, "Payload Too Large", """{"error":"单文件大小需在 1 B 到 32 MiB 之间"}""")
            return
        }
        val canStage = synchronized(uploadLock) {
            val list = stagedByDevice.getOrPut(device.id) { mutableListOf() }
            val bytes = stagedBytesByDevice[device.id] ?: 0L
            list.size < MAX_BATCH_FILES && bytes + length <= MAX_BATCH_TOTAL_BYTES
        }
        if (!canStage) {
            writeJson(output, 413, "Payload Too Large", """{"error":"单次最多上传 16 个文件且总计不超过 64 MiB"}""")
            return
        }
        val rawName = req.headers["x-coda-filename"].orEmpty()
        val decodedName = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
        val safeName = TvLanCompanionServer.sanitizeUploadFilename(decodedName)
        val tempFile = File(stagingDir, "connect-${UUID.randomUUID()}.bin")
        try {
            copyExactBytes(input, tempFile, length)
            val stagedCount = synchronized(uploadLock) {
                val list = stagedByDevice.getOrPut(device.id) { mutableListOf() }
                val bytes = stagedBytesByDevice[device.id] ?: 0L
                if (list.size >= MAX_BATCH_FILES || bytes + length > MAX_BATCH_TOTAL_BYTES) {
                    tempFile.delete()
                    -1
                } else {
                    list += tempFile to safeName
                    stagedBytesByDevice[device.id] = bytes + length
                    list.size
                }
            }
            if (stagedCount < 0) {
                writeJson(output, 413, "Payload Too Large", """{"error":"超出单次上传上限"}""")
                return
            }
            writeJson(output, 200, "OK", JSONObject().put("ok", true).put("staged", stagedCount).put("name", safeName).toString())
        } catch (_: IOException) {
            runCatching { tempFile.delete() }
            writeJson(output, 400, "Bad Request", """{"error":"文件传输中断"}""")
        }
    }

    private fun handleCommit(req: HttpRequestHead, output: OutputStream) {
        val device = authenticate(req, output) ?: return
        val files = synchronized(uploadLock) {
            val list = stagedByDevice.remove(device.id)?.toList().orEmpty()
            stagedBytesByDevice.remove(device.id)
            list
        }
        if (files.isEmpty()) {
            writeJson(output, 400, "Bad Request", """{"error":"尚未上传任何文件"}""")
            return
        }
        val names = files.map { it.second }
        val approval = TvPendingApproval.PluginFiles(
            id = TvConnectCrypto.generateId("apr"),
            fromDeviceName = device.name,
            viaBrowser = device.clientType == "web",
            createdAt = System.currentTimeMillis(),
            title = "导入 ${files.size} 个插件 / 音源文件",
            details = names.take(6).map { "文件：$it" } + if (names.size > 6) listOf("…共 ${names.size} 个文件") else emptyList(),
            items = files,
        )
        store.enqueueApproval(approval)
        delegate.onApprovalQueued(approval)
        writeJson(
            output,
            202,
            "Accepted",
            JSONObject().put("ok", true).put("approvalId", approval.id).put("message", "已发送到电视，请在电视端确认导入").toString(),
        )
    }

    private fun handleImportUrl(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val device = authenticate(req, output) ?: return
        val body = readJsonBody(req, input, output, MAX_SMALL_JSON_BYTES) ?: return
        val url = body.optString("url", "").trim()
        if (!isValidPublicHttpsUrl(url)) {
            writeJson(output, 400, "Bad Request", """{"error":"仅支持公网 HTTPS 链接"}""")
            return
        }
        val approval = TvPendingApproval.ImportUrl(
            id = TvConnectCrypto.generateId("apr"),
            fromDeviceName = device.name,
            viaBrowser = device.clientType == "web",
            createdAt = System.currentTimeMillis(),
            title = "从链接导入插件 / 音源",
            details = listOf("链接：$url", "将在电视端按既有安全流程解析并审核权限"),
            url = url,
        )
        store.enqueueApproval(approval)
        delegate.onApprovalQueued(approval)
        writeJson(
            output,
            202,
            "Accepted",
            JSONObject().put("ok", true).put("approvalId", approval.id).put("message", "链接已发送到电视，请在电视端确认").toString(),
        )
    }

    private fun handleSecureSync(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val (device, payload) = decryptSecureRequest(req, input, output, "sync", MAX_SYNC_PAYLOAD_BYTES) ?: return
        val summary = TvConnectSync.summarizeSyncPayload(payload)
        if (summary.isEmpty()) {
            writeJson(output, 400, "Bad Request", """{"error":"同步内容为空"}""")
            return
        }
        val approval = TvPendingApproval.SyncPayload(
            id = TvConnectCrypto.generateId("apr"),
            fromDeviceName = device.name,
            viaBrowser = device.clientType == "web",
            createdAt = System.currentTimeMillis(),
            title = "同步配置、插件与账号",
            details = summary,
            payload = payload,
        )
        store.enqueueApproval(approval)
        delegate.onApprovalQueued(approval)
        writeJson(
            output,
            202,
            "Accepted",
            JSONObject().put("ok", true).put("approvalId", approval.id).put("message", "已加密发送到电视，请在电视端审核确认").toString(),
        )
    }

    private fun handleSecurePluginAction(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val (device, payload) = decryptSecureRequest(req, input, output, "plugin-action", MAX_SMALL_JSON_BYTES) ?: return
        val pluginId = payload.optString("pluginId", "").trim()
        if (pluginId.isEmpty()) {
            writeJson(output, 400, "Bad Request", """{"error":"缺少插件 ID"}""")
            return
        }
        val pluginName = payload.optString("pluginName", pluginId).ifBlank { pluginId }
        val enable = if (payload.has("enable")) payload.optBoolean("enable") else null
        val permissions = if (payload.has("permissions")) jsonSet(payload.optJSONArray("permissions")) else null
        val hosts = if (payload.has("hosts")) jsonSet(payload.optJSONArray("hosts")) else null
        val loginPage = if (payload.has("loginPage")) payload.optBoolean("loginPage") else null
        val dynamicMedia = if (payload.has("dynamicMedia")) payload.optBoolean("dynamicMedia") else null
        val modes = payload.optJSONObject("modes")?.let { obj ->
            buildMap {
                obj.keys().forEach { key ->
                    val mode = SourceMode.entries.firstOrNull { it.name.equals(obj.optString(key), ignoreCase = true) }
                    if (mode != null) put(key, mode)
                }
            }
        }
        val details = buildList {
            add("目标插件：$pluginName（$pluginId）")
            if (enable != null) add("启用状态：${if (enable) "启用" else "停用"}")
            if (permissions != null) add("权限授权：${if (permissions.isEmpty()) "无" else permissions.joinToString("、")}")
            if (hosts != null) add("网络域名：${if (hosts.isEmpty()) "无" else hosts.joinToString("、")}")
        }
        val approval = TvPendingApproval.PluginPermissionChange(
            id = TvConnectCrypto.generateId("apr"),
            fromDeviceName = device.name,
            viaBrowser = device.clientType == "web",
            createdAt = System.currentTimeMillis(),
            title = "修改插件状态与权限",
            details = details,
            pluginId = pluginId,
            enable = enable,
            sourceModes = modes,
            permissions = permissions,
            hosts = hosts,
            loginPage = loginPage,
            dynamicMedia = dynamicMedia,
        )
        store.enqueueApproval(approval)
        delegate.onApprovalQueued(approval)
        writeJson(
            output,
            202,
            "Accepted",
            JSONObject().put("ok", true).put("approvalId", approval.id).put("message", "权限变更已发送到电视，请在电视端确认").toString(),
        )
    }

    private fun handleLoginImport(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val (device, payload) = decryptSecureRequest(req, input, output, "login-import", 16 * 1024 * 1024) ?: return
        // Decode the original text, preserving duplicate keys for the strict clipboard parser.
        val accounts = runCatching { LoginTransfer.decode(payload.getString("text")) }.getOrNull()
        if (accounts == null || !RuntimeSafety.mode.extensions) {
            writeJson(output, 400, "Bad Request", """{"error":"登录数据无效或扩展已暂停，请检查导出内容和电视运行模式"}""")
            return
        }
        val approval = TvPendingApproval.LoginImport(
            TvConnectCrypto.generateId("apr"), device.name, device.clientType == "web", System.currentTimeMillis(), accounts,
        )
        store.enqueueApproval(approval)
        delegate.onApprovalQueued(approval)
        writeJson(output, 202, "Accepted", JSONObject().put("ok", true).put("approvalId", approval.id)
            .put("message", "已加密发送 ${accounts.size} 个账号，请在电视端确认").toString())
    }

    private fun handleSecureAccount(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val (device, payload) = decryptSecureRequest(req, input, output, "account", MAX_SMALL_JSON_BYTES) ?: return
        val provider = payload.optString("provider", "").trim()
        val userId = payload.optString("userID", "").trim()
        val nickname = payload.optString("nickname", "").ifBlank { userId }
        if (provider.isEmpty() || userId.isEmpty() || payload.optJSONObject("credentials") == null) {
            writeJson(output, 400, "Bad Request", """{"error":"账号凭证格式不完整"}""")
            return
        }
        val approval = TvPendingApproval.AccountImport(
            id = TvConnectCrypto.generateId("apr"),
            fromDeviceName = device.name,
            viaBrowser = device.clientType == "web",
            createdAt = System.currentTimeMillis(),
            title = "导入平台账号凭证",
            details = listOf(
                "平台：$provider",
                "账号：$nickname（ID：$userId）",
                "确认后将在电视端验证凭证并加密写入本地 Keystore",
            ),
            accountRecord = payload,
        )
        store.enqueueApproval(approval)
        delegate.onApprovalQueued(approval)
        writeJson(
            output,
            202,
            "Accepted",
            JSONObject().put("ok", true).put("approvalId", approval.id).put("message", "账号凭证已加密发送，请在电视端确认导入").toString(),
        )
    }

    private fun handleSecureBundle(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val (device, envelope) = decryptSecureRequest(req, input, output, "bundle", MAX_SYNC_PAYLOAD_BYTES) ?: return
        val bundleText = envelope.optString("bundleText", "").trim()
        val passphrase = envelope.optString("passphrase", "").trim()
        if (bundleText.isEmpty() || passphrase.isEmpty()) {
            writeJson(output, 400, "Bad Request", """{"error":"缺少同步包内容或口令"}""")
            return
        }
        val decrypted = runCatching {
            JSONObject(TvConnectCrypto.decryptSyncBundle(bundleText, passphrase))
        }.getOrNull()
        if (decrypted == null) {
            writeJson(output, 400, "Bad Request", """{"error":"同步包口令错误或文件已损坏"}""")
            return
        }
        val summary = TvConnectSync.summarizeSyncPayload(decrypted)
        val approval = TvPendingApproval.SyncPayload(
            id = TvConnectCrypto.generateId("apr"),
            fromDeviceName = device.name,
            viaBrowser = device.clientType == "web",
            createdAt = System.currentTimeMillis(),
            title = "导入加密同步包（.coda-sync）",
            details = summary.ifEmpty { listOf("包含 Coda 配置快照") },
            payload = decrypted,
        )
        store.enqueueApproval(approval)
        delegate.onApprovalQueued(approval)
        writeJson(
            output,
            202,
            "Accepted",
            JSONObject().put("ok", true).put("approvalId", approval.id).put("message", "同步包已解密，请在电视端逐项审核确认").toString(),
        )
    }

    private suspend fun handleDiagnosticsExport(req: HttpRequestHead, output: OutputStream) {
        val device = authenticate(req, output) ?: return
        if (!delegate.hasDiagnosticsAccess(device)) {
            writeJson(output, 403, "Forbidden", """{"ok":false,"error":"需要先在电视端确认日志访问授权"}""")
            return
        }
        val format = TvRemoteDiagnostics.parseFormat(req.query["format"])
        val q = req.query["q"]?.takeIf { it.isNotBlank() }
        val module = req.query["module"]?.takeIf { it.isNotBlank() }
        val level = req.query["level"]?.takeIf { it.isNotBlank() }
        val sinceMinutes = req.query["sinceMinutes"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        stagingDir.mkdirs()
        val tempFile = File(stagingDir, "diag-${UUID.randomUUID()}.${format.extension}")
        try {
            FileOutputStream(tempFile).use { out ->
                delegate.handleDiagnosticsExport(device, format, out, q, module, level, sinceMinutes)
            }
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date())
            val filename = "Coda-TV-$stamp.${format.extension}"
            writeFileDownload(output, format.mime, filename, tempFile)
        } catch (e: Exception) {
            CodaLogger.event(LogModule.TV, "connect.diagnostics.export_failed", LogLevel.WARN, error = e)
            writeJson(output, 500, "Internal Server Error", """{"ok":false,"error":"导出诊断日志失败"}""")
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private suspend fun handleSecureLoginSmsSend(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val (device, payload) = decryptSecureRequest(req, input, output, "login-sms-send", MAX_SMALL_JSON_BYTES) ?: return
        val provider = payload.optString("provider", "").trim()
        val country = payload.optString("country", "86").trim()
        val phone = payload.optString("phone", "").trim()
        val result = delegate.handleLoginSmsSend(device, provider, country, phone)
        val ok = result.optBoolean("ok", false)
        writeJson(output, if (ok) 200 else 400, if (ok) "OK" else "Bad Request", result.toString())
    }

    private suspend fun handleSecureLoginSmsVerify(req: HttpRequestHead, input: InputStream, output: OutputStream) {
        val (device, payload) = decryptSecureRequest(req, input, output, "login-sms-verify", MAX_SMALL_JSON_BYTES) ?: return
        val provider = payload.optString("provider", "").trim()
        val country = payload.optString("country", "86").trim()
        val phone = payload.optString("phone", "").trim()
        val code = payload.optString("code", "").trim()
        val result = delegate.handleLoginSmsVerify(device, provider, country, phone, code)
        val ok = result.optBoolean("ok", false)
        writeJson(output, if (ok) 202 else 400, if (ok) "Accepted" else "Bad Request", result.toString())
    }

    private fun decryptSecureRequest(
        req: HttpRequestHead,
        input: InputStream,
        output: OutputStream,
        purpose: String,
        maxBytes: Int,
    ): Pair<TvPairedDevice, JSONObject>? {
        val device = authenticate(req, output) ?: return null
        val body = readJsonBody(req, input, output, maxBytes) ?: return null
        val seq = body.optLong("seq", -1L)
        val env = TvConnectCrypto.EncryptedEnvelope.fromJson(body)
        if (seq <= 0L || env == null) {
            writeJson(output, 400, "Bad Request", """{"error":"缺少加密信封或序号"}""")
            return null
        }
        if (!store.isSequenceFresh(device.id, seq)) {
            writeJson(output, 409, "Conflict", """{"error":"检测到过期或重复的加密请求序号"}""")
            return null
        }
        val aad = "${device.id}:$seq:$purpose"
        val plain = runCatching {
            JSONObject(TvConnectCrypto.decryptAesGcmText(device.secretKey, env, aad))
        }.getOrNull()
        if (plain == null) {
            writeJson(output, 400, "Bad Request", """{"error":"AES-GCM 密文校验失败"}""")
            return null
        }
        if (!store.acceptSequence(device.id, seq)) {
            writeJson(output, 409, "Conflict", """{"error":"检测到过期或重复的加密请求序号"}""")
            return null
        }
        return device to plain
    }

    private fun authenticate(req: HttpRequestHead, output: OutputStream): TvPairedDevice? {
        val deviceId = req.headers["x-coda-device"].orEmpty().trim()
        val ts = req.headers["x-coda-ts"]?.trim()?.toLongOrNull() ?: 0L
        val sig = req.headers["x-coda-sig"].orEmpty().trim()
        val device = store.findDevice(deviceId)?.takeIf { !it.tlsOnly || req.secure }
        if (device == null || !TvConnectCrypto.verifyRequestSignature(device.secretKey, req.method, req.path, ts, sig)) {
            writeJson(output, 401, "Unauthorized", """{"error":"未配对或签名已失效"}""")
            return null
        }
        store.touchDevice(device.id)
        return device
    }

    private fun readJsonBody(
        req: HttpRequestHead,
        input: InputStream,
        output: OutputStream,
        maxBytes: Int,
    ): JSONObject? {
        if (req.contentLength < 0L || req.contentLength > maxBytes) {
            writeJson(output, 413, "Payload Too Large", """{"error":"请求体过大"}""")
            return null
        }
        val text = readBoundedBody(input, req.contentLength, maxBytes)
        if (text == null) {
            writeJson(output, 400, "Bad Request", """{"error":"请求体不完整"}""")
            return null
        }
        return runCatching { JSONObject(text) }.getOrNull().also {
            if (it == null) writeJson(output, 400, "Bad Request", """{"error":"JSON 格式无效"}""")
        }
    }

    private fun sendHeartbeats() {
        if (sseClients.isNotEmpty()) {
            enqueueSseFrame(": ping\n\n".toByteArray(StandardCharsets.UTF_8))
        }
        if (wsClients.isNotEmpty()) {
            enqueueWsFrame(TvWebSocket.encodePingFrame())
        }
    }

    private fun enqueueSseFrame(bytes: ByteArray) {
        for (client in sseClients) {
            client.queue.trySend(bytes)
        }
    }

    private fun enqueueWsFrame(bytes: ByteArray) {
        for (client in wsClients) {
            client.queue.trySend(bytes)
        }
    }

    private fun reapStalledClients() {
        val now = System.currentTimeMillis()
        val stalledSse = sseClients.filter { client ->
            val started = client.writeStartedAtMs
            started > 0L && now - started > SSE_WRITE_STALL_MS
        }
        val stalledWs = wsClients.filter { client ->
            val started = client.writeStartedAtMs
            started > 0L && now - started > SSE_WRITE_STALL_MS
        }
        if (stalledSse.isNotEmpty() || stalledWs.isNotEmpty()) {
            CodaLogger.event(
                LogModule.TV,
                "connect.client.stalled",
                LogLevel.WARN,
                value = (stalledSse.size + stalledWs.size).toLong(),
            )
            stalledSse.forEach { client ->
                sseClients.remove(client)
                client.close()
            }
            stalledWs.forEach { client ->
                if (wsClients.remove(client)) {
                    delegate.handlePointer(client.device, client.id, TvPointerEvent("hide"))
                    delegate.handleRemoteTouchTilt(client.device, 0f, 0f, false)
                }
                client.close(sendCloseFrame = false)
            }
            if (!closed) delegate.onOnlineClientsChanged(onlineDeviceIds())
        }
    }

    private fun discardDeviceUploads(deviceId: String) {
        val files = synchronized(uploadLock) {
            stagedBytesByDevice.remove(deviceId)
            stagedByDevice.remove(deviceId).orEmpty()
        }
        files.forEach { (file, _) -> runCatching { file.delete() } }
    }

    private fun discardAllUploads() {
        val all = synchronized(uploadLock) {
            val copy = stagedByDevice.values.flatten()
            stagedByDevice.clear()
            stagedBytesByDevice.clear()
            copy
        }
        all.forEach { (file, _) -> runCatching { file.delete() } }
    }

    private fun isAllowedHost(hostHeader: String?, localPort: Int): Boolean {
        val host = hostHeader?.trim()?.lowercase(Locale.ROOT) ?: return false
        val name = host.substringBefore(':')
        if (host != "$name:$localPort" && !(localPort in listOf(80, 443) && host == name)) return false
        return name == "127.0.0.1" || name == "localhost" || isPrivateLanIpv4(name)
    }

    private fun isAllowedOrigin(req: HttpRequestHead): Boolean {
        val site = req.headers["sec-fetch-site"]
        if (site != null && site != "same-origin" && site != "none") return false
        val origin = req.headers["origin"] ?: return true // Native clients do not send Origin.
        val scheme = if (req.secure) "https" else "http"
        return origin.equals("$scheme://${req.headers["host"]}", ignoreCase = true)
    }

    private fun isValidPublicHttpsUrl(raw: String): Boolean =
        TvLanCompanionServer.validateHttpsImportUrl(raw) != null

    private fun jsonSet(array: JSONArray?): Set<String> = buildSet {
        if (array == null) return@buildSet
        for (i in 0 until array.length()) {
            array.optString(i, "").trim().takeIf(String::isNotEmpty)?.let(::add)
        }
    }

    private data class HttpRequestHead(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val contentLength: Long,
        val secure: Boolean,
    )

    private class RequestTooLargeException : IOException()

    private fun readRequestHead(input: InputStream, secure: Boolean): HttpRequestHead? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            buf.write(b)
            if (buf.size() > MAX_HEADER_BYTES) throw RequestTooLargeException()
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }
        val text = buf.toString("ISO-8859-1")
        val lines = text.split("\r\n")
        val requestLine = lines.firstOrNull()?.trim().orEmpty()
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase(Locale.ROOT)
        val rawTarget = parts[1]
        val path = rawTarget.substringBefore('?')
        val queryStr = rawTarget.substringAfter('?', "")
        val query = buildMap {
            if (queryStr.isNotEmpty()) {
                for (pair in queryStr.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq > 0) {
                        val k = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrDefault(pair.substring(0, eq))
                        val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault(pair.substring(eq + 1))
                        put(k, v)
                    }
                }
            }
        }
        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        return HttpRequestHead(method, path, query, headers, contentLength, secure)
    }

    private fun readBoundedBody(input: InputStream, length: Long, maxBytes: Int): String? {
        if (length < 0L || length > maxBytes) return null
        if (length == 0L) return ""
        val bytes = ByteArray(length.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read == -1) return null
            offset += read
        }
        return String(bytes, 0, offset, StandardCharsets.UTF_8)
    }

    private fun copyExactBytes(input: InputStream, dest: File, length: Long) {
        FileOutputStream(dest).use { out ->
            val buffer = ByteArray(16 * 1024)
            var remaining = length
            while (remaining > 0L) {
                val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read == -1) throw IOException("Unexpected EOF")
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    private fun writeConnectResult(output: OutputStream, result: JSONObject) {
        if (result.optBoolean("ok", false)) {
            writeJson(output, 200, "OK", result.toString())
            return
        }
        val reason = ConnectErrorReason.fromWire(result.optString("reason"))
        val (status, label) = when (reason) {
            ConnectErrorReason.HANDOFF_EXPIRED, ConnectErrorReason.CONFLICT -> 409 to "Conflict"
            ConnectErrorReason.TV_NOT_READY -> 503 to "Service Unavailable"
            ConnectErrorReason.UNAUTHORIZED -> 401 to "Unauthorized"
            ConnectErrorReason.INVALID_QUEUE -> 400 to "Bad Request"
            else -> 422 to "Unprocessable Entity"
        }
        writeJson(output, status, label, result.toString())
    }

    private fun writeJson(output: OutputStream, status: Int, reason: String, json: String) {
        writeRaw(output, status, reason, "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeRaw(output: OutputStream, status: Int, reason: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Permissions-Policy: gyroscope=(self), accelerometer=(self)\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Content-Security-Policy: default-src 'self'; connect-src 'self' ws: wss:; img-src 'self' https: http: data:; style-src 'self' 'unsafe-inline'; script-src 'self'\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun writeFileDownload(output: OutputStream, contentType: String, filename: String, file: File) {
        val safeName = filename.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(file.length()).append("\r\n")
            append("Content-Disposition: attachment; filename=\"").append(safeName).append("\"\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Permissions-Policy: gyroscope=(self), accelerometer=(self)\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                output.write(buf, 0, read)
            }
        }
        output.flush()
    }

    companion object {
        private const val MAX_SERVER_PARALLELISM = 16
        private const val MAX_CONCURRENT_CONNECTIONS = 32
        private const val MAX_SSE_PER_DEVICE = 4
        private const val SSE_QUEUE_CAPACITY = 32
        private const val MAX_WS_PER_DEVICE = 4
        private const val WS_QUEUE_CAPACITY = 48
        private const val SSE_WRITE_STALL_MS = 20_000L
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_SMALL_JSON_BYTES = 256 * 1024
        private const val MAX_CAST_PAYLOAD_BYTES = 2 * 1024 * 1024
        private const val MAX_SYNC_PAYLOAD_BYTES = 48 * 1024 * 1024
        private const val MAX_SINGLE_FILE_BYTES = 32L * 1024L * 1024L
        private const val MAX_BATCH_TOTAL_BYTES = 64L * 1024L * 1024L
        private const val MAX_BATCH_FILES = 16
        private const val MAX_TEXT_LENGTH = 4_096
    }
}
