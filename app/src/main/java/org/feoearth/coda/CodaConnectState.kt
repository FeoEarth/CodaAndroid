// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

internal const val CODA_CONNECT_SWITCH_TV = "coda.connect.switch_tv"
internal const val CODA_CONNECT_SWITCH_LOCAL = "coda.connect.switch_local"
internal const val CODA_CONNECT_DISCONNECT = "coda.connect.disconnect"
internal const val CODA_CONNECT_VOLUME = "coda.connect.volume"

internal enum class CodaConnectPhase {
    Local,
    Switching,
    Remote,
    Reconnecting,
}

internal data class CodaConnectRouteState(
    val phase: CodaConnectPhase = CodaConnectPhase.Local,
    val activeTv: SavedTvEndpoint? = null,
    val targetTv: SavedTvEndpoint? = null,
    val switchingToLocal: Boolean = false,
    val stateVersion: Long = 0L,
    val lastOpId: String? = null,
    val volume: Float = 0.5f,
    val volumeFixed: Boolean = false,
    val qualityLabel: String = "",
    val reconnectingReason: String? = null,
) {
    val isRemote: Boolean get() = phase == CodaConnectPhase.Remote || phase == CodaConnectPhase.Reconnecting
    val isSwitching: Boolean get() = phase == CodaConnectPhase.Switching
    val isReconnecting: Boolean get() = phase == CodaConnectPhase.Reconnecting

    val switchingLabel: String
        get() = when {
            switchingToLocal -> "正在切回本机…"
            targetTv != null -> "正在切换到 ${targetTv.tvName}…"
            else -> "正在切换设备…"
        }
}

/**
 * Single in-process observable source of truth for the active Coda Connect route.
 * Mutated exclusively by [PlaybackService]'s [CodaConnectController].
 */
internal object CodaConnectRouter {
    private val mutableState = MutableStateFlow(CodaConnectRouteState())
    val state: StateFlow<CodaConnectRouteState> = mutableState.asStateFlow()

    private val mutableNotices = MutableSharedFlow<String>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val notices: SharedFlow<String> = mutableNotices.asSharedFlow()

    fun update(next: CodaConnectRouteState) {
        mutableState.value = next
    }

    fun emitNotice(message: String) {
        if (message.isNotBlank()) mutableNotices.tryEmit(message)
    }

    fun reset() {
        mutableState.value = CodaConnectRouteState()
    }
}

internal class CodaConnectHttpException(
    val statusCode: Int,
    val reason: ConnectErrorReason?,
    override val message: String,
) : IOException(message)

internal interface CodaConnectClient {
    fun endpoint(tv: SavedTvEndpoint): SavedTvEndpoint = tv
    suspend fun rediscover(tv: SavedTvEndpoint): Boolean = false
    suspend fun fetchState(tv: SavedTvEndpoint): ConnectPlaybackSnapshot
    suspend fun prepareHandoff(tv: SavedTvEndpoint, request: ConnectHandoffPrepareRequest): ConnectHandoffPrepareResponse
    suspend fun commitHandoff(tv: SavedTvEndpoint, request: ConnectHandoffCommitRequest): ConnectCommandResult
    suspend fun abortHandoff(tv: SavedTvEndpoint, handoffToken: String)
    suspend fun sendCommand(tv: SavedTvEndpoint, body: JSONObject): ConnectCommandResult
    suspend fun streamEvents(tv: SavedTvEndpoint, onEvent: (String, String) -> Unit): Int
}

/**
 * LAN transport for Coda Connect reusing existing [TvLanHttp] and HMAC-SHA256 device pairing credentials.
 */
internal class LanCodaConnectClient(
    private val http: TvLanHttp = TvLanHttp(),
    private val elapsedRealtimeMs: () -> Long = android.os.SystemClock::elapsedRealtime,
) : CodaConnectClient {

    override fun endpoint(tv: SavedTvEndpoint) = CodaApplication.currentOrNull()?.tvRemote?.latest(tv) ?: tv

    override suspend fun rediscover(tv: SavedTvEndpoint) =
        CodaApplication.currentOrNull()?.tvRemote?.rediscover(tv) == true

    // Cold connections may start after DHCP has already reassigned the saved address.
    // Only retry a read or a silent prepare. Audible writes require operation reconciliation.
    private suspend fun resolveAddress(tv: SavedTvEndpoint, call: suspend () -> Pair<Int, JSONObject>): Pair<Int, JSONObject> {
        val target = endpoint(tv)
        return try {
            call()
        } catch (failure: IOException) {
            if (failure is CodaConnectHttpException && failure.statusCode != 401) throw failure
            if (!rediscover(target)) throw failure
            call()
        }
    }

    override suspend fun fetchState(tv: SavedTvEndpoint): ConnectPlaybackSnapshot {
        val (_, json) = resolveAddress(tv) { signedExchange(tv, "/api/connect/state", body = null) }
        return ConnectPlaybackSnapshot.fromJson(json, receivedElapsedRealtimeMs = elapsedRealtimeMs())
    }

    override suspend fun prepareHandoff(
        tv: SavedTvEndpoint,
        request: ConnectHandoffPrepareRequest,
    ): ConnectHandoffPrepareResponse {
        val (_, json) = resolveAddress(tv) {
            signedExchangeAllowErrorBody(tv, "/api/connect/handoff/prepare", request.toJson())
        }
        return ConnectHandoffPrepareResponse.fromJson(json)
    }

    override suspend fun commitHandoff(
        tv: SavedTvEndpoint,
        request: ConnectHandoffCommitRequest,
    ): ConnectCommandResult {
        val (_, json) = signedExchangeAllowErrorBody(tv, "/api/connect/handoff/commit", request.toJson())
        return ConnectCommandResult.fromJson(json, receivedElapsedRealtimeMs = elapsedRealtimeMs())
    }

    override suspend fun abortHandoff(tv: SavedTvEndpoint, handoffToken: String) {
        runCatching {
            signedExchangeAllowErrorBody(
                tv,
                "/api/connect/handoff/abort",
                JSONObject().put("handoffToken", handoffToken),
            )
        }
    }

    override suspend fun sendCommand(tv: SavedTvEndpoint, body: JSONObject): ConnectCommandResult {
        val (_, json) = signedExchangeAllowErrorBody(tv, "/api/connect/command", body)
        return ConnectCommandResult.fromJson(json, receivedElapsedRealtimeMs = elapsedRealtimeMs())
    }

    override suspend fun streamEvents(tv: SavedTvEndpoint, onEvent: (String, String) -> Unit): Int {
        val ts = System.currentTimeMillis() / 1000L
        val sig = TvConnectCrypto.signRequest(TvConnectCrypto.decodeBase64Url(tv.secretB64), "GET", "/api/events", ts)
        val query = "d=${URLEncoder.encode(tv.deviceId, "UTF-8")}&ts=$ts&sig=${URLEncoder.encode(sig, "UTF-8")}"
        val target = endpoint(tv)
        return http.events(target.host, target.port, query, onEvent)
    }

    private suspend fun signedExchange(tv: SavedTvEndpoint, path: String, body: JSONObject?): Pair<Int, JSONObject> {
        val (code, json) = signedExchangeRaw(tv, path, body)
        if (code == 401) {
            throw CodaConnectHttpException(code, ConnectErrorReason.UNAUTHORIZED, ConnectErrorReason.UNAUTHORIZED.defaultMessage)
        }
        if (code !in 200..299) {
            val reason = ConnectErrorReason.fromWire(json.optString("reason"))
            val message = json.optString("error").ifBlank { reason?.defaultMessage ?: "电视返回错误 ($code)" }
            throw CodaConnectHttpException(code, reason, message)
        }
        return code to json
    }

    private suspend fun signedExchangeAllowErrorBody(
        tv: SavedTvEndpoint,
        path: String,
        body: JSONObject,
    ): Pair<Int, JSONObject> {
        val (code, json) = signedExchangeRaw(tv, path, body)
        if (code == 401) {
            throw CodaConnectHttpException(code, ConnectErrorReason.UNAUTHORIZED, ConnectErrorReason.UNAUTHORIZED.defaultMessage)
        }
        if (code == 404) {
            throw CodaConnectHttpException(code, ConnectErrorReason.TV_NOT_READY, "电视端 Coda 版本过旧，请先更新电视端应用")
        }
        return code to json
    }

    private suspend fun signedExchangeRaw(tv: SavedTvEndpoint, path: String, body: JSONObject?): Pair<Int, JSONObject> {
        val ts = System.currentTimeMillis() / 1000L
        val method = if (body == null) "GET" else "POST"
        val sig = TvConnectCrypto.signRequest(TvConnectCrypto.decodeBase64Url(tv.secretB64), method, path, ts)
        val headers = mapOf(
            "X-Coda-Device" to tv.deviceId,
            "X-Coda-Ts" to ts.toString(),
            "X-Coda-Sig" to sig,
        )
        val target = endpoint(tv)
        val (code, text) = http.json(target.host, target.port, path, body?.toString(), headers)
        val parsed = runCatching { JSONObject(text) }.getOrNull()
        if (parsed == null || (code != 401 && code != 404 && parsed.opt("ok") !is Boolean)) {
            throw java.io.IOException("电视响应格式无效 ($code)")
        }
        return code to parsed
    }
}
