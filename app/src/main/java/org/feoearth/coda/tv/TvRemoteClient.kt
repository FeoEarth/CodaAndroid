// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale

internal data class DiscoveredTv(
    val serviceName: String,
    val host: String,
    val port: Int,
) {
    val endpointKey: String get() = "$host:$port"
}

internal data class SavedTvEndpoint(
    val tvName: String,
    val host: String,
    val port: Int,
    val deviceId: String,
    val secretB64: String,
    val seq: Long = 0L,
) {
    val endpointKey: String get() = "$host:$port"
}

internal data class TvRemoteKey(val key: String, val count: Int)

internal data class TvRemotePlaybackSnapshot(
    val trackId: String = "",
    val slotId: String = "",
    val hasTrack: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffle: Boolean = false,
    val repeatMode: Int = 0,
    val volume: Float = 0.5f,
    val volumeFixed: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artwork: String = "",
    val provider: String = "",
)

internal data class TvRemoteInputSnapshot(
    val active: Boolean = false,
    val id: String = "",
    val label: String = "",
    val value: String = "",
    val submitLabel: String = "发送",
)

internal data class TvRemoteQueueItem(
    val slotId: String,
    val index: Int,
    val current: Boolean,
    val title: String,
    val artist: String,
    val artwork: String,
)

internal data class TvRemoteLyricLine(
    val timeMs: Long,
    val text: String,
    val translation: String,
)

internal data class TvRemotePairedDevice(
    val id: String,
    val name: String,
    val clientType: String,
    val online: Boolean,
    val lastSeenAt: Long,
)

internal data class TvRemotePendingApproval(
    val id: String,
    val title: String,
    val fromDeviceName: String,
    val viaBrowser: Boolean,
    val details: List<String>,
)

internal data class TvRemoteWireTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val artwork: String,
    val durationMs: Long,
    val providerLabel: String,
    val rawJson: JSONObject,
)

internal data class TvRemoteWireEntry(
    val id: Long,
    val title: String,
    val subtitle: String,
    val artwork: String,
    val kind: String,
    val provider: String,
    val providerLabel: String,
    val trackCount: Int,
    val rawJson: JSONObject,
)

internal data class TvRemoteSearchResult(
    val query: String = "",
    val providers: List<Pair<String, String>> = emptyList(),
    val songs: List<TvRemoteWireTrack> = emptyList(),
    val playlists: List<TvRemoteWireEntry> = emptyList(),
    val albums: List<TvRemoteWireEntry> = emptyList(),
)

internal data class TvRemoteLibraryGroup(
    val providerId: String,
    val providerLabel: String,
    val items: List<TvRemoteWireEntry>,
)

internal data class TvRemoteLibraryOverview(
    val favoritesCount: Int = 0,
    val historyCount: Int = 0,
    val downloadsCount: Int = 0,
    val hasLocal: Boolean = false,
    val dailyProviders: List<Pair<String, String>> = emptyList(),
    val playlistGroups: List<TvRemoteLibraryGroup> = emptyList(),
    val favorites: List<TvRemoteWireTrack> = emptyList(),
    val history: List<TvRemoteWireTrack> = emptyList(),
)

internal data class TvRemoteCollectionPage(
    val type: String,
    val title: String,
    val subtitle: String,
    val artwork: String,
    val tracks: List<TvRemoteWireTrack>,
)

internal data class TvRemoteAccountStatus(
    val provider: String,
    val label: String,
    val signedIn: Boolean,
    val nickname: String,
    val supportsQr: Boolean,
    val supportsSms: Boolean,
    val supportsWeb: Boolean,
)

internal data class TvRemoteDiagnosticsSummary(
    val mode: String = "STANDARD",
    val untilMs: Long = 0L,
    val diskBytes: Long = 0L,
    val dropped: Long = 0L,
    val accessGranted: Boolean = false,
    val accessRemainingSeconds: Long = 0L,
)

internal data class TvRemoteSessionState(
    val activeTv: SavedTvEndpoint? = null,
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val tvAppVersion: String = "",
    val playerExpanded: Boolean = false,
    val pureLyrics: Boolean = false,
    val coverFlow: Boolean = false,
    val coverFlowAvailable: Boolean = true,
    val routeTitle: String = "",
    val playback: TvRemotePlaybackSnapshot = TvRemotePlaybackSnapshot(),
    val queue: List<TvRemoteQueueItem> = emptyList(),
    val lyrics: List<TvRemoteLyricLine> = emptyList(),
    val input: TvRemoteInputSnapshot = TvRemoteInputSnapshot(),
    val accounts: List<TvRemoteAccountStatus> = emptyList(),
    val diagnostics: TvRemoteDiagnosticsSummary? = null,
    val pairedDevices: List<TvRemotePairedDevice> = emptyList(),
    val pendingApprovals: List<TvRemotePendingApproval> = emptyList(),
    val settings: JSONObject? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

/**
 * Phone/Tablet-side Coda TV Connect client:
 * - Discovers nearby Coda TVs on LAN via NsdManager (_coda-tv._tcp.).
 * - Pairs using ephemeral ECDH P-256 (PIN) or AES-256-GCM QR fragment URL.
 * - Maintains a live SSE stream for Now Playing, live progress ticks, synced lyrics,
 *   interactive queue, Apple TV touchpad gestures (swipe/tap/long-press), and synced TV keyboard.
 * - Supports direct TV search, browsing TV & Phone music libraries to cast to TV,
 *   multi-TV switching/device management, and AES-256-GCM encrypted configuration/account sync.
 */
internal class TvRemoteClient(private val app: Context, private val http: TvLanHttp = TvLanHttp()) {
    private val prefs = app.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val discoveredFlow = MutableStateFlow<List<DiscoveredTv>>(emptyList())
    val discoveredTvs: StateFlow<List<DiscoveredTv>> = discoveredFlow.asStateFlow()

    private val savedFlow = MutableStateFlow(loadSaved())
    val savedTvs: StateFlow<List<SavedTvEndpoint>> = savedFlow.asStateFlow()

    private val sessionFlow = MutableStateFlow(TvRemoteSessionState())
    val session: StateFlow<TvRemoteSessionState> = sessionFlow.asStateFlow()

    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val pendingResolves = ArrayDeque<NsdServiceInfo>()
    private var resolvingNsd = false
    private var sseJob: Job? = null
    private class Control(val path: String, val body: JSONObject)
    private var controls: Channel<Control>? = null
    private var inputJob: Job? = null
    private var discoveryRefs = 0

    val localDeviceName: String
        get() = "Coda (${Build.MODEL.ifBlank { "Android" }})"

    fun preferredCastTarget(): SavedTvEndpoint? =
        sessionFlow.value.activeTv ?: savedFlow.value.firstOrNull()

    fun latest(tv: SavedTvEndpoint): SavedTvEndpoint =
        savedFlow.value.firstOrNull { it.deviceId == tv.deviceId && it.secretB64 == tv.secretB64 } ?: tv

    suspend fun rediscover(tv: SavedTvEndpoint): Boolean {
        if (latest(tv).endpointKey != tv.endpointKey) return true
        retainDiscovery()
        try {
            val found = findPairedTv(tv, discoveredFlow) { candidate, nonce ->
                http.probeEndpoint(tv, candidate, nonce)
            } ?: return false
            synchronized(this) {
                val current = savedFlow.value.firstOrNull {
                    it.deviceId == tv.deviceId && it.secretB64 == tv.secretB64
                } ?: return false
                if (current.endpointKey != tv.endpointKey) return true
                val moved = current.copy(host = found.host, port = found.port)
                val updated = savedFlow.value.map { if (it.deviceId == tv.deviceId) moved else it }
                savedFlow.value = updated
                persistSaved(updated)
                sessionFlow.update { if (it.activeTv?.deviceId == tv.deviceId) it.copy(activeTv = moved) else it }
                return true
            }
        } finally {
            releaseDiscovery()
        }
    }

    @Synchronized
    fun retainDiscovery() {
        discoveryRefs++
        if (discoveryRefs == 1) startDiscoveryLocked()
    }

    @Synchronized
    fun releaseDiscovery() {
        discoveryRefs = (discoveryRefs - 1).coerceAtLeast(0)
        if (discoveryRefs == 0) stopDiscoveryLocked()
    }

    @Suppress("DEPRECATION")
    private fun startDiscoveryLocked() {
        val manager = runCatching { app.getSystemService(NsdManager::class.java) }.getOrNull() ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("coda-tv", ignoreCase = true)) return
                enqueueNsdResolve(manager, serviceInfo)
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                discoveredFlow.update { list -> list.filterNot { it.serviceName == serviceInfo.serviceName } }
            }
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                synchronized(this@TvRemoteClient) {
                    if (discoveryListener === this) {
                        nsdManager = null
                        discoveryListener = null
                        pendingResolves.clear()
                        resolvingNsd = false
                    }
                }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        runCatching {
            nsdManager = manager
            discoveryListener = listener
            manager.discoverServices(TvConnectCoordinator.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            if (discoveryListener === listener) {
                nsdManager = null
                discoveryListener = null
            }
        }
    }

    @Suppress("DEPRECATION")
    @Synchronized
    private fun enqueueNsdResolve(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        if (nsdManager !== manager) return
        if (pendingResolves.none { it.serviceName == serviceInfo.serviceName }) {
            pendingResolves.addLast(serviceInfo)
        }
        if (!resolvingNsd) drainNextNsdResolveLocked(manager)
    }

    @Suppress("DEPRECATION")
    private fun drainNextNsdResolveLocked(manager: NsdManager) {
        val next = pendingResolves.removeFirstOrNull()
        if (next == null || nsdManager !== manager) {
            resolvingNsd = false
            return
        }
        resolvingNsd = true
        runCatching {
            manager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        synchronized(this@TvRemoteClient) { drainNextNsdResolveLocked(manager) }
                    }
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = info.host?.hostAddress?.takeIf(::isPrivateLanIpv4)
                        val port = info.port.takeIf { it > 0 }
                        if (host != null && port != null) {
                            val entry = DiscoveredTv(info.serviceName.ifBlank { "Coda TV" }, host, port)
                            discoveredFlow.update { list ->
                                (list.filterNot { it.endpointKey == entry.endpointKey } + entry)
                            }
                        }
                        synchronized(this@TvRemoteClient) { drainNextNsdResolveLocked(manager) }
                    }
                },
            )
        }.onFailure {
            drainNextNsdResolveLocked(manager)
        }
    }

    private fun stopDiscoveryLocked() {
        val manager = nsdManager
        val listener = discoveryListener
        nsdManager = null
        discoveryListener = null
        pendingResolves.clear()
        resolvingNsd = false
        discoveredFlow.value = emptyList()
        if (manager != null && listener != null) {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    /** Pairs using ephemeral ECDH P-256 key agreement + 6-digit PIN so secretKey never crosses LAN in plaintext. */
    suspend fun pairWithPin(host: String, port: Int, pin: String): Result<SavedTvEndpoint> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanHost = host.trim()
            val cleanPin = pin.trim()
            require(isPrivateLanIpv4(cleanHost) && port in 1..65535) { "请填写电视显示的局域网 IPv4 地址和端口" }
            require(cleanPin.length == 6 && cleanPin.all(Char::isDigit)) { "请输入 6 位数字配对码" }
            val ownPair = TvConnectCrypto.generateEcdhKeyPair()
            val reqBody = JSONObject()
                .put("pin", cleanPin)
                .put("deviceName", localDeviceName)
                .put("clientType", "android")
                .put("pubKey", TvConnectCrypto.encodeBase64Url(ownPair.public.encoded))
                .toString()
            val (code, respText) = http.json(cleanHost, port, "/api/pair", reqBody)
            val resp = JSONObject(respText)
            if (code !in 200..299 || !resp.optBoolean("ok", false)) {
                throw IllegalStateException(resp.optString("error", "配对失败 ($code)"))
            }
            if (!resp.has("pubKey") || !resp.has("iv") || !resp.has("ct")) {
                throw IllegalStateException("电视未返回加密配对凭据，已中止配对")
            }
            val pairKey = TvConnectCrypto.deriveEcdhPairingKey(ownPair, resp.getString("pubKey"), cleanPin)
            val env = TvConnectCrypto.EncryptedEnvelope(resp.getString("iv"), resp.getString("ct"))
            val secretJson = JSONObject(TvConnectCrypto.decryptAesGcmText(pairKey, env, "ecdh-pair"))
            val saved = SavedTvEndpoint(
                tvName = secretJson.optString("tvName", "Coda TV"),
                host = cleanHost,
                port = port,
                deviceId = secretJson.getString("deviceId"),
                secretB64 = secretJson.getString("secretKey"),
                seq = 0L,
            )
            upsertSaved(saved)
            connect(saved)
            saved
        }
    }

    /** Pairs directly from a scanned/pasted TV QR URL containing #p=<pin>&k=<qrKey>. */
    suspend fun pairWithQrUrl(qrUrl: String): Result<SavedTvEndpoint> = withContext(Dispatchers.IO) {
        runCatching {
            val uri = java.net.URI(qrUrl.trim())
            require(uri.scheme.equals("http", ignoreCase = true) && uri.userInfo == null &&
                uri.path.orEmpty() in setOf("", "/") && uri.query == null) { "请使用电视显示的完整二维码链接" }
            val host = uri.host?.takeIf(::isPrivateLanIpv4) ?: throw IllegalArgumentException("无效的电视局域网地址")
            val port = uri.port.takeIf { it in 1..65535 } ?: throw IllegalArgumentException("二维码缺少端口")
            val frag = uri.fragment.orEmpty()
            val parts = frag.split('&').associate { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) pair.substring(0, eq) to pair.substring(eq + 1) else pair to ""
            }
            val pin = parts["p"].orEmpty().trim()
            val qrKeyB64 = parts["k"].orEmpty().trim()
            if (qrKeyB64.isEmpty()) {
                return@withContext pairWithPin(host, port, pin)
            }
            val qrKey = TvConnectCrypto.decodeBase64Url(qrKeyB64)
            val plain = JSONObject()
                .put("pin", pin)
                .put("deviceName", localDeviceName)
                .put("clientType", "android")
                .toString()
            val env = TvConnectCrypto.encryptAesGcmText(qrKey, plain, "qr-pair")
            val (code, respText) = http.json(host, port, "/api/pair", env.toJson().toString())
            val resp = JSONObject(respText)
            if (code !in 200..299 || !resp.has("encrypted")) {
                throw IllegalStateException(resp.optString("error", "二维码配对失败"))
            }
            val encResp = TvConnectCrypto.EncryptedEnvelope.fromJson(resp.getJSONObject("encrypted"))
                ?: throw IllegalStateException("响应格式无效")
            val dec = JSONObject(TvConnectCrypto.decryptAesGcmText(qrKey, encResp, "qr-pair-resp"))
            val saved = SavedTvEndpoint(
                tvName = dec.optString("tvName", "Coda TV"),
                host = host,
                port = port,
                deviceId = dec.getString("deviceId"),
                secretB64 = dec.getString("secretKey"),
                seq = 0L,
            )
            upsertSaved(saved)
            connect(saved)
            saved
        }
    }

    @Synchronized
    fun connect(endpoint: SavedTvEndpoint) {
        sseJob?.cancel()
        inputJob?.cancel()
        inputJob = null
        sessionFlow.value = TvRemoteSessionState(activeTv = latest(endpoint), connecting = true)
        // One bounded FIFO per connection. Keep socket IO off the gesture thread and cancel
        // queued keys together with the event stream when switching TVs.
        val queue = Channel<Control>(capacity = 24)
        controls = queue
        sseJob = scope.launch {
            val sender = launch {
                for (control in queue) {
                    if (!sessionFlow.value.connected) continue
                    val target = currentActiveTv()?.takeIf { it.deviceId == endpoint.deviceId } ?: break
                    try {
                        signedPost(target, control.path, control.body)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Exception) {
                        if (isActive) sessionFlow.update { it.copy(errorMessage = err.message ?: "按键发送失败") }
                    }
                }
            }
            var failures = 0
            while (isActive) {
                val tv = savedFlow.value.firstOrNull { it.deviceId == endpoint.deviceId } ?: endpoint
                val status = try {
                    val ts = System.currentTimeMillis() / 1000L
                    val sig = TvConnectCrypto.signRequest(TvConnectCrypto.decodeBase64Url(tv.secretB64), "GET", "/api/events", ts)
                    val query = "d=${URLEncoder.encode(tv.deviceId, "UTF-8")}&ts=$ts&sig=${URLEncoder.encode(sig, "UTF-8")}"
                    http.events(tv.host, tv.port, query) { type, data ->
                        if (isActive) handleSseEvent(type, data)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (!isActive) break
                sessionFlow.update { it.copy(connected = false, connecting = true) }
                if (rediscover(tv)) {
                    failures = 0
                    continue
                }
                if (status == 401) {
                    sessionFlow.update { it.copy(connected = false, connecting = false, errorMessage = "电视已取消本机授权，请重新配对") }
                    break
                }
                failures = if (status == 200) 0 else (failures + 1).coerceAtMost(5)
                val backoffMs = if (status == 200) 1_500L else minOf(15_000L, 1_500L * (1L shl failures.coerceAtMost(4)))
                delay(backoffMs)
            }
            sender.cancel()
        }
    }

    @Synchronized
    fun disconnect() {
        sseJob?.cancel()
        sseJob = null
        controls = null
        inputJob?.cancel()
        inputJob = null
        sessionFlow.value = TvRemoteSessionState()
    }

    @Synchronized
    fun renameSavedTv(deviceId: String, newName: String) {
        val clean = newName.trim().take(36)
        if (clean.isEmpty()) return
        val updated = savedFlow.value.map { if (it.deviceId == deviceId) it.copy(tvName = clean) else it }
        savedFlow.value = updated
        persistSaved(updated)
        sessionFlow.update { cur ->
            if (cur.activeTv?.deviceId == deviceId) cur.copy(activeTv = cur.activeTv.copy(tvName = clean)) else cur
        }
    }

    @Synchronized
    fun forgetTv(deviceId: String) {
        if (sessionFlow.value.activeTv?.deviceId == deviceId) disconnect()
        val updated = savedFlow.value.filterNot { it.deviceId == deviceId }
        savedFlow.value = updated
        persistSaved(updated)
    }

    fun clearMessage() {
        sessionFlow.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    fun sendCommand(action: String, extras: Map<String, Any> = emptyMap()) {
        val body = JSONObject().put("action", action)
        extras.forEach { (k, v) -> body.put(k, v) }
        if (action == "seek") {
            val playback = sessionFlow.value.playback
            body.put("expectedTrackId", playback.trackId)
            if (playback.slotId.isNotEmpty()) body.put("expectedSlotId", playback.slotId)
        }
        enqueue("/api/remote/command", body)
    }

    fun sendKey(key: String, count: Int = 1) {
        enqueue("/api/remote/key", JSONObject().put("key", key).put("count", count.coerceIn(1, 4)))
    }

    @Synchronized
    private fun enqueue(path: String, body: JSONObject) {
        if (!sessionFlow.value.connected) return
        if (controls?.trySend(Control(path, body))?.isFailure == true) {
            sessionFlow.update { it.copy(errorMessage = "电视响应较慢，请稍后再试") }
        }
    }

    @Synchronized
    fun sendInput(text: String, submit: Boolean, targetId: String) {
        val session = sessionFlow.value
        val active = currentActiveTv() ?: return
        if (!session.connected || session.input.id != targetId) return
        val prev = inputJob
        inputJob = scope.launch {
            if (!submit) prev?.cancel()
            else prev?.join()
            runCatching {
                signedPost(active, "/api/remote/input", JSONObject().put("text", text).put("submit", submit).put("targetId", targetId))
                if (submit) sessionFlow.update { it.copy(statusMessage = "已发送到电视") }
            }.onFailure { err ->
                if (err !is CancellationException) {
                    sessionFlow.update { it.copy(errorMessage = err.message ?: "输入发送失败") }
                }
            }
        }
    }

    fun updateTvSettings(patch: JSONObject) {
        val active = currentActiveTv() ?: return
        scope.launch {
            runCatching {
                val resp = signedPost(active, "/api/settings", patch)
                val msg = if (!resp.isNull("approvalId")) "网络策略变更已提交，请在电视端确认" else "已同步设置到电视"
                sessionFlow.update { it.copy(statusMessage = msg) }
            }.onFailure { err ->
                sessionFlow.update { it.copy(errorMessage = err.message ?: "设置同步失败") }
            }
        }
    }

    suspend fun revokeDeviceOnTv(targetDeviceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            signedPost(active, "/api/devices/revoke", JSONObject().put("deviceId", targetDeviceId))
            if (targetDeviceId == active.deviceId) {
                forgetTv(active.deviceId)
            } else {
                sessionFlow.update { it.copy(statusMessage = "已移除该设备授权") }
            }
        }
    }

    suspend fun refreshTvPairingPin(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val resp = signedPost(active, "/api/pairing/refresh", JSONObject())
            val msg = resp.optString("message", "已刷新电视端配对码")
            sessionFlow.update { it.copy(statusMessage = msg) }
            msg
        }
    }

    suspend fun searchTvCatalog(
        query: String,
        providerId: String? = null,
        kind: String? = null,
    ): Result<TvRemoteSearchResult> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val params = buildList {
                add("q=${URLEncoder.encode(query.trim(), "UTF-8")}")
                if (!providerId.isNullOrBlank()) add("provider=${URLEncoder.encode(providerId, "UTF-8")}")
                if (!kind.isNullOrBlank()) add("kind=${URLEncoder.encode(kind, "UTF-8")}")
            }.joinToString("&")
            val resp = signedGet(active, "/api/catalog/search", params)
            val providers = buildList {
                val arr = resp.optJSONArray("providers")
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(o.optString("id") to o.optString("label"))
                }
            }
            TvRemoteSearchResult(
                query = resp.optString("query", query),
                providers = providers,
                songs = parseWireTracks(resp.optJSONArray("songs")),
                playlists = parseWireEntries(resp.optJSONArray("playlists")),
                albums = parseWireEntries(resp.optJSONArray("albums")),
            )
        }
    }

    suspend fun fetchTvLibrary(): Result<TvRemoteLibraryOverview> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val resp = signedGet(active, "/api/catalog/library")
            val counts = resp.optJSONObject("counts") ?: JSONObject()
            val daily = buildList {
                val arr = resp.optJSONArray("dailyProviders")
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(o.optString("id") to o.optString("label"))
                }
            }
            val groups = buildList {
                val arr = resp.optJSONArray("playlistGroups")
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        TvRemoteLibraryGroup(
                            providerId = o.optString("providerId"),
                            providerLabel = o.optString("providerLabel"),
                            items = parseWireEntries(o.optJSONArray("items")),
                        ),
                    )
                }
            }
            TvRemoteLibraryOverview(
                favoritesCount = counts.optInt("favorites", 0),
                historyCount = counts.optInt("history", 0),
                downloadsCount = counts.optInt("downloads", 0),
                hasLocal = counts.optBoolean("hasLocal", false),
                dailyProviders = daily,
                playlistGroups = groups,
                favorites = parseWireTracks(resp.optJSONArray("favorites")),
                history = parseWireTracks(resp.optJSONArray("history")),
            )
        }
    }

    suspend fun fetchTvCollection(
        type: String,
        providerId: String? = null,
        entry: JSONObject? = null,
        title: String = "",
    ): Result<TvRemoteCollectionPage> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val body = JSONObject().put("type", type)
            if (!providerId.isNullOrBlank()) body.put("providerId", providerId)
            if (entry != null) body.put("entry", entry)
            if (title.isNotBlank()) body.put("title", title)
            val resp = signedPost(active, "/api/catalog/collection", body)
            TvRemoteCollectionPage(
                type = resp.optString("type", type),
                title = resp.optString("title", title),
                subtitle = resp.optString("subtitle", ""),
                artwork = resp.optString("artwork", ""),
                tracks = parseWireTracks(resp.optJSONArray("tracks")),
            )
        }
    }

    suspend fun playWireTracksOnTv(
        tracks: List<TvRemoteWireTrack>,
        index: Int = 0,
        mode: String = "play",
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val (windowed, windowIndex) = windowCastTracks(tracks, index)
            require(windowed.isNotEmpty()) { "没有可播放的曲目" }
            val arr = JSONArray()
            windowed.forEach { arr.put(it.rawJson) }
            val body = JSONObject().put("mode", mode).put("index", windowIndex).put("tracks", arr)
            val resp = signedPost(active, "/api/catalog/play", body)
            val msg = formatCastFeedback(active.tvName, resp.optString("title", windowed.getOrNull(windowIndex)?.title.orEmpty()), mode)
            sessionFlow.update { it.copy(statusMessage = msg) }
            msg
        }
    }

    suspend fun playTracksOnTv(
        tracks: List<Track>,
        index: Int = 0,
        mode: String = "play",
        targetTv: SavedTvEndpoint? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val tv = targetTv ?: currentActiveTv() ?: savedFlow.value.firstOrNull()
                ?: throw IllegalStateException("尚未配对电视")
            val filtered = filterOnlineTracksForCast(tracks, index)
                ?: throw IllegalStateException("本地文件暂不支持直接投播到电视")
            val (windowed, windowIndex) = windowCastTracks(filtered.first, filtered.second)
            val arr = JSONArray()
            windowed.forEach { arr.put(it.toJson()) }
            val body = JSONObject().put("mode", mode).put("index", windowIndex).put("tracks", arr)
            val resp = signedPost(tv, "/api/catalog/play", body)
            val msg = formatCastFeedback(tv.tvName, resp.optString("title", windowed.getOrNull(windowIndex)?.title.orEmpty()), mode)
            sessionFlow.update { it.copy(statusMessage = msg) }
            msg
        }
    }

    suspend fun playCollectionOnTv(
        type: String,
        providerId: String? = null,
        entry: JSONObject? = null,
        mode: String = "play",
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val col = JSONObject().put("type", type)
            if (!providerId.isNullOrBlank()) col.put("providerId", providerId)
            if (entry != null) col.put("entry", entry)
            val body = JSONObject().put("mode", mode).put("collection", col)
            val resp = signedPost(active, "/api/catalog/play", body)
            val msg = formatCastFeedback(active.tvName, resp.optString("title", "歌单"), mode)
            sessionFlow.update { it.copy(statusMessage = msg) }
            msg
        }
    }

    /** Exports selected phone Coda domains and pushes them over AES-256-GCM to TV's approval queue. */
    suspend fun pushSyncToTv(options: TvSyncExportOptions): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val payload = TvConnectSync.exportSyncSnapshot(app, options)
            val summary = TvConnectSync.summarizeSyncPayload(payload)
            require(summary.isNotEmpty()) { "所选同步项当前为空" }
            val nextSeq = incrementSeq(active.deviceId)
            val aad = "${active.deviceId}:$nextSeq:sync"
            val env = TvConnectCrypto.encryptAesGcmText(
                key = TvConnectCrypto.decodeBase64Url(active.secretB64),
                plaintext = payload.toString(),
                aad = aad,
            )
            val body = JSONObject()
                .put("seq", nextSeq)
                .put("iv", env.iv)
                .put("ct", env.ct)
            val resp = signedPost(active, "/api/secure/sync", body)
            val msg = resp.optString("message", "已加密发送到电视，请在电视端审核确认")
            sessionFlow.update { it.copy(statusMessage = msg) }
            msg
        }
    }

    /** Creates an encrypted .coda-sync bundle + 6-digit passphrase for import via Web UI. */
    suspend fun exportEncryptedBundle(options: TvSyncExportOptions): Result<Pair<File, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = TvConnectSync.exportSyncSnapshot(app, options)
            val summary = TvConnectSync.summarizeSyncPayload(payload)
            require(summary.isNotEmpty()) { "所选同步项当前为空" }
            val passphrase = "%06d".format(Locale.ROOT, SecureRandom().nextInt(1_000_000))
            val encryptedText = TvConnectCrypto.encryptSyncBundle(payload.toString(), passphrase)
            val outDir = File(app.cacheDir, "sync-bundles").apply { mkdirs() }
            outDir.listFiles()?.forEach { existing -> runCatching { existing.delete() } }
            val file = File(outDir, "coda-tv-sync.coda-sync")
            file.writeText(encryptedText, StandardCharsets.UTF_8)
            file to passphrase
        }
    }

    /** Encrypts and pushes a single platform account from Phone Coda to TV's confirmation queue. */
    suspend fun pushSingleProviderAccount(providerId: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val record = TvConnectSync.exportSingleProviderAccount(app, providerId)
                ?: throw IllegalStateException("手机端尚未登录该平台账号")
            val nextSeq = incrementSeq(active.deviceId)
            val aad = "${active.deviceId}:$nextSeq:account"
            val env = TvConnectCrypto.encryptAesGcmText(
                key = TvConnectCrypto.decodeBase64Url(active.secretB64),
                plaintext = record.toString(),
                aad = aad,
            )
            val body = JSONObject()
                .put("seq", nextSeq)
                .put("iv", env.iv)
                .put("ct", env.ct)
            val resp = signedPost(active, "/api/secure/account", body)
            val msg = resp.optString("message", "账号凭证已加密发送到电视，请在电视端确认")
            sessionFlow.update { it.copy(statusMessage = msg) }
            msg
        }
    }

    suspend fun startRemoteQrLogin(providerId: String, showOnTv: Boolean = true): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val resp = signedPost(
                active,
                "/api/login/qr/start",
                JSONObject().put("provider", providerId).put("showOnTv", showOnTv),
            )
            val msg = resp.optString("message", "已在电视端打开登录二维码")
            sessionFlow.update { it.copy(statusMessage = msg) }
            msg
        }
    }

    suspend fun fetchDiagnosticsSummary(): Result<TvRemoteDiagnosticsSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val resp = signedGet(active, "/api/diagnostics/summary")
            val summary = TvRemoteDiagnosticsSummary(
                mode = resp.optString("mode", "STANDARD"),
                untilMs = resp.optLong("untilMs", 0L),
                diskBytes = resp.optLong("diskBytes", 0L),
                dropped = resp.optLong("dropped", 0L),
                accessGranted = resp.optBoolean("accessGranted", false),
                accessRemainingSeconds = resp.optLong("accessRemainingSeconds", 0L),
            )
            sessionFlow.update { it.copy(diagnostics = summary) }
            summary
        }
    }

    suspend fun requestDiagnosticsAccess(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val resp = signedPost(active, "/api/diagnostics/access/request", JSONObject())
            if (resp.optBoolean("granted", false)) {
                fetchDiagnosticsSummary()
            }
            val msg = resp.optString("message", "已发送授权请求，请在电视端按确认")
            sessionFlow.update { it.copy(statusMessage = msg) }
            msg
        }
    }

    suspend fun revokeDiagnosticsAccess(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            signedPost(active, "/api/diagnostics/access/revoke", JSONObject())
            sessionFlow.update { cur ->
                cur.copy(
                    diagnostics = cur.diagnostics?.copy(accessGranted = false, accessRemainingSeconds = 0L),
                    statusMessage = "已撤销电视日志访问授权",
                )
            }
        }
    }

    suspend fun setTvLogMode(mode: LogMode, minutes: Int = 15): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            signedPost(active, "/api/diagnostics/mode", JSONObject().put("mode", mode.name).put("minutes", minutes))
            fetchDiagnosticsSummary()
            val msg = if (mode == LogMode.DETAILED) "已开启电视 ${minutes} 分钟详细诊断" else "已切换电视日志模式为 ${mode.title}"
            sessionFlow.update { it.copy(statusMessage = msg) }
            msg
        }
    }

    suspend fun downloadDiagnosticsBundle(format: LogFormat = LogFormat.ZIP): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val active = currentActiveTv() ?: throw IllegalStateException("尚未连接电视")
            val ts = System.currentTimeMillis() / 1000L
            val path = "/api/diagnostics/export"
            val sig = TvConnectCrypto.signRequest(TvConnectCrypto.decodeBase64Url(active.secretB64), "GET", path, ts)
            val headers = mapOf("X-Coda-Device" to active.deviceId, "X-Coda-Ts" to ts.toString(), "X-Coda-Sig" to sig)
            val outDir = File(app.cacheDir, "tv-diagnostics").apply { mkdirs() }
            outDir.listFiles()?.forEach { existing -> runCatching { existing.delete() } }
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date())
            val dest = File(outDir, "Coda-TV-$stamp.${format.extension}")
            val (code, errText) = http.download(active.host, active.port, "$path?format=${format.extension}", headers, dest)
            if (code !in 200..299) {
                runCatching { dest.delete() }
                val errMsg = errText?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }
                    ?.takeIf { it.isNotBlank() }
                    ?: if (code == 403) "请先申请并在电视端确认日志访问授权" else "下载诊断包失败 ($code)"
                throw IllegalStateException(errMsg)
            }
            dest
        }
    }

    private fun formatCastFeedback(tvName: String, title: String, mode: String): String = when (mode) {
        "next" -> "已添加到「$tvName」下一首：$title"
        "append" -> "已加入「$tvName」待播队列：$title"
        else -> "正在「$tvName」播放：$title"
    }

    private fun parseWireTracks(arr: JSONArray?): List<TvRemoteWireTrack> = buildList {
        if (arr == null) return@buildList
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            add(
                TvRemoteWireTrack(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    artist = o.optString("artist"),
                    album = o.optString("album"),
                    artwork = o.optString("artwork"),
                    durationMs = o.optLong("duration", 0L),
                    providerLabel = o.optString("providerLabel"),
                    rawJson = o,
                ),
            )
        }
    }

    private fun parseWireEntries(arr: JSONArray?): List<TvRemoteWireEntry> = buildList {
        if (arr == null) return@buildList
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            add(
                TvRemoteWireEntry(
                    id = o.optLong("id", 0L),
                    title = o.optString("title"),
                    subtitle = o.optString("subtitle"),
                    artwork = o.optString("artwork"),
                    kind = o.optString("kind", CatalogKind.Playlists.name),
                    provider = o.optString("provider"),
                    providerLabel = o.optString("providerLabel"),
                    trackCount = o.optInt("trackCount", -1),
                    rawJson = o,
                ),
            )
        }
    }

    private fun handleSseEvent(event: String, data: String) {
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return
        when (event) {
            "state" -> {
                val pb = obj.optJSONObject("playback") ?: JSONObject()
                val track = pb.optJSONObject("track")
                val input = obj.optJSONObject("input") ?: JSONObject()
                val queueList = buildList {
                    val arr = obj.optJSONArray("queue")
                    if (arr != null) for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(
                            TvRemoteQueueItem(
                                slotId = o.optString("id"),
                                index = o.optInt("index", i),
                                current = o.optBoolean("current", false),
                                title = o.optString("title"),
                                artist = o.optString("artist"),
                                artwork = o.optString("artwork"),
                            ),
                        )
                    }
                }
                val lyricsList = buildList {
                    val arr = obj.optJSONArray("lyrics")
                    if (arr != null) for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(
                            TvRemoteLyricLine(
                                timeMs = o.optLong("timeMs", 0L),
                                text = o.optString("text"),
                                translation = o.optString("translation"),
                            ),
                        )
                    }
                }
                val devicesList = buildList {
                    val arr = obj.optJSONArray("devices")
                    if (arr != null) for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(
                            TvRemotePairedDevice(
                                id = o.optString("id"),
                                name = o.optString("name"),
                                clientType = o.optString("clientType", "web"),
                                online = o.optBoolean("online", false),
                                lastSeenAt = o.optLong("lastSeenAt", 0L),
                            ),
                        )
                    }
                }
                val accountsList = buildList {
                    val arr = obj.optJSONArray("accounts")
                    if (arr != null) for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(
                            TvRemoteAccountStatus(
                                provider = o.optString("provider"),
                                label = o.optString("label"),
                                signedIn = o.optBoolean("signedIn", false),
                                nickname = o.optString("nickname"),
                                supportsQr = o.optBoolean("supportsQr", false),
                                supportsSms = o.optBoolean("supportsSms", false),
                                supportsWeb = o.optBoolean("supportsWeb", false),
                            ),
                        )
                    }
                }
                val approvalsList = buildList {
                    val arr = obj.optJSONArray("pendingApprovalItems")
                    if (arr != null) for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val details = buildList {
                            val d = o.optJSONArray("details")
                            if (d != null) for (j in 0 until d.length()) add(d.optString(j))
                        }
                        add(
                            TvRemotePendingApproval(
                                id = o.optString("id"),
                                title = o.optString("title"),
                                fromDeviceName = o.optString("fromDeviceName"),
                                viaBrowser = o.optBoolean("viaBrowser", false),
                                details = details,
                            ),
                        )
                    }
                }
                sessionFlow.update { current ->
                    current.copy(
                        connected = true,
                        connecting = false,
                        errorMessage = null,
                        tvAppVersion = obj.optString("appVersion", current.tvAppVersion),
                        playerExpanded = obj.optBoolean("playerExpanded", false),
                        pureLyrics = obj.optBoolean("pureLyrics", false),
                        coverFlow = obj.optBoolean("coverFlow", false),
                        coverFlowAvailable = obj.optBoolean("coverFlowAvailable", true),
                        routeTitle = obj.optString("routeTitle", ""),
                        playback = TvRemotePlaybackSnapshot(
                            slotId = pb.optString("slotId", ""),
                            trackId = track?.optString("id", "").orEmpty(),
                            hasTrack = pb.optBoolean("hasTrack", false),
                            playing = pb.optBoolean("playing", false),
                            positionMs = pb.optLong("positionMs", 0L),
                            durationMs = pb.optLong("durationMs", 0L),
                            shuffle = pb.optBoolean("shuffle", false),
                            repeatMode = pb.optInt("repeatMode", 0),
                            volume = pb.optDouble("volume", 0.5).toFloat(),
                            volumeFixed = pb.optBoolean("volumeFixed", false),
                            title = track?.optString("title", "").orEmpty(),
                            artist = track?.optString("artist", "").orEmpty(),
                            album = track?.optString("album", "").orEmpty(),
                            artwork = track?.optString("artwork", "").orEmpty(),
                            provider = track?.optString("provider", "").orEmpty(),
                        ),
                        queue = queueList,
                        lyrics = lyricsList,
                        input = TvRemoteInputSnapshot(
                            active = input.optBoolean("active", false),
                            id = input.optString("id", ""),
                            label = input.optString("label", ""),
                            value = input.optString("value", ""),
                            submitLabel = input.optString("submitLabel", "发送"),
                        ),
                        accounts = accountsList,
                        pairedDevices = devicesList,
                        pendingApprovals = approvalsList,
                        settings = obj.optJSONObject("settings"),
                    )
                }
            }
            "tick" -> {
                sessionFlow.update { current ->
                    current.copy(
                        playback = current.playback.copy(
                            playing = obj.optBoolean("playing", current.playback.playing),
                            positionMs = obj.optLong("positionMs", current.playback.positionMs),
                            durationMs = obj.optLong("durationMs", current.playback.durationMs).takeIf { it > 0 }
                                ?: current.playback.durationMs,
                        ),
                    )
                }
            }
            "input_focus" -> {
                sessionFlow.update { current ->
                    current.copy(
                        input = TvRemoteInputSnapshot(
                            active = obj.optBoolean("active", false),
                            id = obj.optString("id", ""),
                            label = obj.optString("label", ""),
                            value = obj.optString("value", ""),
                            submitLabel = obj.optString("submitLabel", "发送"),
                        ),
                    )
                }
            }
            "diagnostics_access" -> {
                val myDeviceId = sessionFlow.value.activeTv?.deviceId
                if (myDeviceId != null && obj.optString("deviceId") == myDeviceId) {
                    val granted = obj.optBoolean("granted", false)
                    val remaining = obj.optLong("remainingSeconds", 0L)
                    sessionFlow.update { cur ->
                        cur.copy(
                            diagnostics = (cur.diagnostics ?: TvRemoteDiagnosticsSummary()).copy(
                                accessGranted = granted,
                                accessRemainingSeconds = remaining,
                            ),
                        )
                    }
                }
            }
            "login_result" -> {
                val msg = obj.optString("message", if (obj.optBoolean("approved")) "电视端账号登录完成" else "电视端已取消账号保存")
                sessionFlow.update { it.copy(statusMessage = msg) }
            }
            "approval_result" -> {
                val msg = obj.optString("message", if (obj.optBoolean("approved")) "电视端已确认" else "电视端已拒绝")
                sessionFlow.update { it.copy(statusMessage = msg) }
            }
        }
    }

    private suspend fun signedGet(tv: SavedTvEndpoint, path: String, query: String? = null) =
        signedRequest(tv, path, query = query)

    private suspend fun signedPost(tv: SavedTvEndpoint, path: String, body: JSONObject) =
        signedRequest(tv, path, body = body)

    private suspend fun signedRequest(
        tv: SavedTvEndpoint, path: String, query: String? = null, body: JSONObject? = null,
    ): JSONObject {
        val ts = System.currentTimeMillis() / 1000L
        val method = if (body == null) "GET" else "POST"
        val sig = TvConnectCrypto.signRequest(TvConnectCrypto.decodeBase64Url(tv.secretB64), method, path, ts)
        val headers = mapOf("X-Coda-Device" to tv.deviceId, "X-Coda-Ts" to ts.toString(), "X-Coda-Sig" to sig)
        val target = if (query.isNullOrBlank()) path else "$path?$query"
        val (code, text) = http.json(tv.host, tv.port, target, body?.toString(), headers)
        val response = JSONObject(text)
        if (code !in 200..299) throw IllegalStateException(response.optString("error", "电视返回错误 ($code)"))
        return response
    }

    private fun currentActiveTv(): SavedTvEndpoint? {
        val active = sessionFlow.value.activeTv ?: return null
        return savedFlow.value.firstOrNull { it.deviceId == active.deviceId } ?: active
    }

    @Synchronized
    private fun incrementSeq(deviceId: String): Long {
        val list = savedFlow.value.toMutableList()
        val idx = list.indexOfFirst { it.deviceId == deviceId }
        if (idx < 0) return System.currentTimeMillis()
        val next = list[idx].seq + 1L
        list[idx] = list[idx].copy(seq = next)
        savedFlow.value = list
        persistSaved(list)
        return next
    }

    @Synchronized
    private fun upsertSaved(item: SavedTvEndpoint) {
        val next = savedFlow.value.filterNot { it.endpointKey == item.endpointKey || it.deviceId == item.deviceId } + item
        savedFlow.value = next
        persistSaved(next)
    }

    private fun loadSaved(): List<SavedTvEndpoint> {
        val raw = prefs.getString(KEY_SAVED, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val host = o.optString("host", "").trim()
                    val port = o.optInt("port", 0)
                    val deviceId = o.optString("deviceId", "").trim()
                    val secret = o.optString("secret", "").trim()
                    if (!isPrivateLanIpv4(host) || port !in 1..65535 || deviceId.isEmpty() || secret.isEmpty()) continue
                    add(SavedTvEndpoint(o.optString("tvName", "Coda TV"), host, port, deviceId, secret, o.optLong("seq", 0L)))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistSaved(list: List<SavedTvEndpoint>) {
        val arr = JSONArray()
        for (t in list) {
            arr.put(
                JSONObject()
                    .put("tvName", t.tvName)
                    .put("host", t.host)
                    .put("port", t.port)
                    .put("deviceId", t.deviceId)
                    .put("secret", t.secretB64)
                    .put("seq", t.seq),
            )
        }
        prefs.edit { putString(KEY_SAVED, arr.toString()) }
    }

    companion object {
        private const val PREFS_NAME = "coda-tv-remote-saved"
        private const val KEY_SAVED = "saved-tvs"
    }
}

/** Windows a large track list around [index] so casting any item keeps the selected track centered within [maxCount]. */
internal fun <T> windowCastTracks(
    tracks: List<T>,
    index: Int,
    maxCount: Int = 200,
): Pair<List<T>, Int> {
    if (tracks.isEmpty()) return emptyList<T>() to 0
    val safeIndex = index.coerceIn(0, tracks.lastIndex)
    if (tracks.size <= maxCount) return tracks to safeIndex
    val half = maxCount / 2
    val start = (safeIndex - half).coerceIn(0, tracks.size - maxCount)
    val end = start + maxCount
    return tracks.subList(start, end) to (safeIndex - start)
}

/** Filters out phone-local tracks that TV cannot resolve, returning null if the selected track or entire list is local-only. */
internal fun filterOnlineTracksForCast(
    tracks: List<Track>,
    index: Int,
): Pair<List<Track>, Int>? {
    if (tracks.isEmpty()) return null
    val safeIndex = index.coerceIn(0, tracks.lastIndex)
    if (tracks[safeIndex].localUri != null) return null
    val online = ArrayList<Track>(tracks.size)
    var mappedIndex = 0
    for ((i, track) in tracks.withIndex()) {
        if (track.localUri == null) {
            if (i == safeIndex) mappedIndex = online.size
            online.add(track)
        }
    }
    if (online.isEmpty()) return null
    return online to mappedIndex
}
