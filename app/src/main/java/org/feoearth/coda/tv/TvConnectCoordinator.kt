// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal data class TvConnectUiHooks(
    val glassController: GlassController?,
    val openPlayer: (TvPlayerInitialTab) -> Unit,
    val closePlayer: () -> Unit,
    val setPureLyrics: (Boolean) -> Unit,
    val toggleCoverFlow: () -> Unit,
    val navigateTab: (PhoneTab) -> Unit,
    val submitSearch: (String) -> Unit,
    val openQrLogin: (MusicProvider) -> Unit,
    val importPluginFiles: (List<Pair<File, String>>) -> Unit,
    val importPluginUrl: (String) -> Unit,
    val showToast: (String) -> Unit,
    val readPureLyrics: () -> Boolean,
    val readCoverFlow: () -> Boolean,
    val readCoverFlowAvailable: () -> Boolean,
    val readPlayerExpanded: () -> Boolean,
    val readRouteTitle: () -> String,
)

internal data class TvConnectRuntimeState(
    val enabled: Boolean = true,
    val running: Boolean = false,
    val port: Int = 0,
    val https: TvHttpsEndpoint? = null,
    val addresses: List<TvLanAddress> = emptyList(),
    val onlineDeviceIds: Set<String> = emptySet(),
    val nsdRegistered: Boolean = false,
)

/**
 * Application-scoped coordinator for persistent TV Connect:
 * - Runs automatically in TV mode when enabled, staying alive in foreground AND background playback.
 * - Stops immediately when disabled or when app leaves foreground with no active playback.
 * - Broadcasts _coda-tv._tcp via NsdManager for zero-config Phone Coda discovery.
 * - Dispatches remote D-Pad/media keys directly into MainActivity and streams live state via SSE.
 */
internal class TvConnectCoordinator(private val app: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val store = TvConnectStore(app)
    internal val diagnostics = TvRemoteDiagnostics(app)
    private val remoteLogin: TvRemoteLoginManager = TvRemoteLoginManager(
        scope = scope,
        broadcastEvent = { event, payload -> server?.broadcastEvent(event, payload) },
        enqueueConfirmation = { approval ->
            store.enqueueApproval(approval)
            serverDelegate.onApprovalQueued(approval)
        },
    )
    val remoteQr = remoteLogin.tvQr.asStateFlow()
    fun dismissRemoteQr() = remoteLogin.cancelQrSession()

    private val stateFlow = MutableStateFlow(TvConnectRuntimeState(enabled = TvPreferences.readConnectEnabled(app)))
    val state: StateFlow<TvConnectRuntimeState> = stateFlow.asStateFlow()

    @Volatile private var tvActive = TvPreferences.readTvActive(app)
    @Volatile private var connectEnabled = TvPreferences.readConnectEnabled(app)
    @Volatile private var activityForeground = false
    @Volatile private var playbackActive = false

    private var activityRef = WeakReference<Activity>(null)
    private var modelRef = WeakReference<CodaModel>(null)
    private var inputBridgeRef = WeakReference<TvRemoteInputBridge>(null)
    @Volatile private var uiHooks: TvConnectUiHooks? = null

    @Volatile private var server: TvConnectServer? = null
    private var tlsJob: Job? = null
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var stateTickerJob: Job? = null
    private var playbackObserverJob: Job? = null
    private var connectSyncJob: Job? = null

    internal val connectHost: TvConnectPlaybackHost = TvConnectPlaybackHost(
        readVolume = ::readTvVolumeSnapshot,
        applyVolume = ::applyTvVolumeCommand,
        ensureBackend = ::ensureTvPlaybackServiceReady,
        onStateBroadcast = { snapshot, fullQueue ->
            val live = server ?: return@TvConnectPlaybackHost
            if (live.onlineDeviceIds().isEmpty()) return@TvConnectPlaybackHost
            live.broadcastEvent("connect_state", snapshot.toJson(includeFullQueue = fullQueue))
            broadcastStateNow()
        },
    )

    val tvDisplayName: String
        get() = "Coda TV (${Build.MODEL.ifBlank { "Android TV" }})"

    private fun readTvVolumeSnapshot(): TvVolumeSnapshot {
        val audio = app.getSystemService(AudioManager::class.java)
        val maxVol = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
        val curVol = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        val fixed = audio?.isVolumeFixed == true
        return TvVolumeSnapshot(fraction = curVol.toFloat() / maxVol.toFloat(), fixed = fixed)
    }

    private fun applyTvVolumeCommand(params: JSONObject): Boolean {
        val audio = app.getSystemService(AudioManager::class.java) ?: return false
        if (audio.isVolumeFixed) return false
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val delta = params.optInt("delta", 0)
        return runCatching {
            when {
                delta != 0 -> audio.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (delta > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI,
                )
                params.has("level") -> {
                    val level = params.optDouble("level", 0.5).coerceIn(0.0, 1.0)
                    val target = (level * max).roundToInt().coerceIn(0, max)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                }
                else -> return false
            }
            true
        }.getOrDefault(false)
    }

    private suspend fun ensureTvPlaybackServiceReady(): TvConnectPlaybackBackend? {
        val future = withContext(Dispatchers.Main.immediate) {
            runCatching { app.playbackController() }.getOrNull()
        } ?: return null
        return try {
            future.awaitResult()
            // PlaybackService registers its connect backend during onCreate/initializePlayback.
            null
        } finally {
            withContext(Dispatchers.Main.immediate) {
                runCatching { MediaController.releaseFuture(future) }
            }
        }
    }

    private fun scheduleConnectPlaybackBroadcast(forceFullQueue: Boolean = false) {
        if (!tvActive) return
        connectSyncJob?.cancel()
        connectSyncJob = scope.launch {
            delay(50L)
            connectHost.onLocalPlaybackChanged(forceFullQueue = forceFullQueue)
        }
    }

    fun startObservingPlayback() {
        if (playbackObserverJob?.isActive == true) return
        playbackObserverJob = scope.launch {
            PlaybackDeck.current.collectLatest { deck ->
                if (deck == null) {
                    playbackActive = false
                    syncLifecycle()
                    return@collectLatest
                }
                callbackFlow {
                    val player = deck.player
                    if (player == null) {
                        trySend(false)
                        awaitClose {}
                        return@callbackFlow
                    }
                    fun activeNow() = keepsTvPlaybackOnline(player.isPlaying, player.currentMediaItem != null, player.playbackState)
                    val listener = object : Player.Listener {
                        override fun onEvents(player: Player, events: Player.Events) {
                            val queueChanged = events.containsAny(
                                Player.EVENT_TIMELINE_CHANGED,
                                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                            )
                            val playbackChanged = queueChanged || events.containsAny(
                                Player.EVENT_IS_PLAYING_CHANGED,
                                Player.EVENT_PLAYBACK_STATE_CHANGED,
                                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                                Player.EVENT_MEDIA_ITEM_TRANSITION,
                                Player.EVENT_POSITION_DISCONTINUITY,
                                Player.EVENT_REPEAT_MODE_CHANGED,
                            )
                            if (queueChanged || events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED,
                                    Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) trySend(activeNow())
                            if (playbackChanged) {
                                scheduleConnectPlaybackBroadcast(forceFullQueue = queueChanged)
                            }
                        }
                    }
                    mainHandler.post {
                        trySend(activeNow())
                        player.addListener(listener)
                    }
                    awaitClose {
                        mainHandler.post { runCatching { player.removeListener(listener) } }
                    }
                }.collectLatest { active ->
                    playbackActive = active
                    syncLifecycle()
                    if (active) broadcastStateNow()
                }
            }
        }
    }

    fun updateTvPolicy(active: Boolean, enabled: Boolean) {
        val changed = tvActive != active || connectEnabled != enabled
        tvActive = active
        connectEnabled = enabled
        if (changed) {
            stateFlow.update { it.copy(enabled = enabled) }
            syncLifecycle()
        }
    }

    fun attachHost(
        activity: Activity,
        model: CodaModel,
        inputBridge: TvRemoteInputBridge,
        hooks: TvConnectUiHooks,
    ) {
        activityRef = WeakReference(activity)
        modelRef = WeakReference(model)
        inputBridgeRef = WeakReference(inputBridge)
        uiHooks = hooks
        activityForeground = true
        syncLifecycle()
        broadcastStateNow()
    }

    fun detachHost(activity: Activity) {
        if (activityRef.get() === activity) {
            remoteKeys.clear()
            activityRef = WeakReference(null)
            uiHooks = null
            activityForeground = false
            TvRemoteTouchTilt.clear()
            TvRemoteCursor.hide()
            syncLifecycle()
        }
    }

    fun setHostForeground(foreground: Boolean) {
        activityForeground = foreground
        if (!foreground) {
            TvRemoteTouchTilt.clear()
            TvRemoteCursor.hide()
        }
        syncLifecycle()
        if (foreground) broadcastStateNow()
    }

    fun notifyStateChanged() {
        broadcastStateNow()
    }

    fun notifyInputFocusChanged() {
        val srv = server ?: return
        val target = inputBridgeRef.get()?.activeTarget
        val payload = JSONObject()
            .put("active", target != null && !target.isSecret)
            .put("id", target?.id ?: "")
            .put("label", target?.label ?: "")
            .put("value", if (target?.isSecret == true) "" else target?.value ?: "")
            .put("submitLabel", target?.submitLabel ?: "发送")
        srv.broadcastEvent("input_focus", payload)
    }

    fun rotatePairingSecrets(): Pair<String, String> = store.rotatePairingSecrets()

    fun revokeDevice(id: String) {
        remoteLogin.smsSessions.cancel(id)
        diagnostics.revokeAccess(id)
        if (store.revokeDevice(id)) {
            server?.disconnectDevice(id)
            CodaLogger.event(LogModule.TV, "connect.device.revoked")
            broadcastStateNow()
        }
    }

    fun qrUrl(ip: String): String? = server?.qrUrl(ip)
    fun shortUrl(ip: String): String? = server?.shortUrl(ip)

    fun approveRequest(id: String) {
        val request = store.removeApproval(id) ?: return
        CodaLogger.event(LogModule.TV, "connect.approval.approved")
        scope.launch {
            val hooks = uiHooks
            val model = modelRef.get()
            when (request) {
                is TvPendingApproval.SyncPayload -> {
                    val report = TvConnectSync.applyApprovedSyncPayload(app, request.payload, model)
                    CodaLogger.event(LogModule.TV, "connect.sync.applied")
                    mainHandler.post { hooks?.showToast(report.summaryText()) }
                    server?.broadcastEvent(
                        "approval_result",
                        JSONObject().put("approvalId", request.id).put("approved", true).put("message", report.summaryText()),
                    )
                }
                is TvPendingApproval.PluginFiles -> {
                    if (hooks == null) {
                        request.items.forEach { (file, _) -> runCatching { file.delete() } }
                        server?.broadcastEvent(
                            "approval_result",
                            JSONObject().put("approvalId", request.id).put("approved", false).put("message", "电视界面未在前台，请打开电视后重试"),
                        )
                    } else {
                        mainHandler.post { hooks.importPluginFiles(request.items) }
                        server?.broadcastEvent(
                            "approval_result",
                            JSONObject().put("approvalId", request.id).put("approved", true).put("message", "已进入电视端插件审核"),
                        )
                    }
                }
                is TvPendingApproval.ImportUrl -> {
                    if (hooks == null) {
                        server?.broadcastEvent(
                            "approval_result",
                            JSONObject().put("approvalId", request.id).put("approved", false).put("message", "电视界面未在前台，请打开电视后重试"),
                        )
                    } else {
                        mainHandler.post { hooks.importPluginUrl(request.url) }
                        server?.broadcastEvent(
                            "approval_result",
                            JSONObject().put("approvalId", request.id).put("approved", true).put("message", "已开始解析导入链接"),
                        )
                    }
                }
                is TvPendingApproval.PluginPermissionChange -> {
                    val ok = runCatching { TvConnectSync.applyApprovedPluginPermissionChange(app, request) }.getOrDefault(false)
                    val msg = if (ok) "已更新插件状态与权限" else "插件权限更新失败"
                    mainHandler.post { hooks?.showToast(msg) }
                    server?.broadcastEvent(
                        "approval_result",
                        JSONObject().put("approvalId", request.id).put("approved", ok).put("message", msg),
                    )
                }
                is TvPendingApproval.LoginImport -> {
                    val result = runCatching {
                        check(RuntimeSafety.mode.extensions)
                        PluginHub.loginTransfer.importAccounts(request.accounts)
                    }.getOrNull()
                    val ok = result != null && result.imported > 0
                    if (ok && model != null) {
                        runCatching { withContext(Dispatchers.Main) { model.musicAccounts.reload() } }
                    }
                    val msg = result?.message ?: "未能导入登录数据，请检查电视插件与网络"
                    mainHandler.post { hooks?.showToast(msg) }
                    server?.broadcastEvent("approval_result",
                        JSONObject().put("approvalId", request.id).put("approved", ok).put("message", msg))
                }
                is TvPendingApproval.AccountImport -> {
                    val ok = runCatching { TvConnectSync.applyApprovedAccountImport(app, request.accountRecord) }.getOrDefault(false)
                    val msg = if (ok) "账号凭证已验证并导入" else "账号凭证无效或对应平台插件未启用"
                    mainHandler.post { hooks?.showToast(msg) }
                    server?.broadcastEvent(
                        "approval_result",
                        JSONObject().put("approvalId", request.id).put("approved", ok).put("message", msg),
                    )
                }
                is TvPendingApproval.NetworkChange -> {
                    NetworkSettings.update(request.options)
                    mainHandler.post { hooks?.showToast("已更新电视网络策略") }
                    server?.broadcastEvent(
                        "approval_result",
                        JSONObject().put("approvalId", request.id).put("approved", true).put("message", "已更新网络策略"),
                    )
                }
                is TvPendingApproval.DiagnosticsAccess -> {
                    diagnostics.grantAccess(request.deviceId, request.ttlMs)
                    val remaining = diagnostics.remainingSeconds(request.deviceId)
                    val msg = "已授权 ${request.fromDeviceName} 访问诊断日志（${remaining / 60} 分钟内有效）"
                    mainHandler.post { hooks?.showToast(msg) }
                    server?.broadcastEvent(
                        "diagnostics_access",
                        JSONObject()
                            .put("deviceId", request.deviceId)
                            .put("granted", true)
                            .put("remainingSeconds", remaining),
                    )
                    server?.broadcastEvent(
                        "approval_result",
                        JSONObject().put("approvalId", request.id).put("approved", true).put("message", "电视端已授权访问诊断日志"),
                    )
                }
                is TvPendingApproval.RemoteLoginConfirm -> {
                    val ok = runCatching {
                        if (model != null) {
                            withContext(Dispatchers.Main) {
                                model.saveApprovedRemoteLogin(request.provider, request.login)
                            }
                        } else {
                            PluginHub.saveLogin(
                                request.provider,
                                request.login.credentials,
                                request.login.profile,
                                activate = true,
                                expectedRevision = request.login.revision,
                            )
                        }
                        true
                    }.onFailure { err ->
                        CodaLogger.event(LogModule.TV, "connect.login.save_failed", LogLevel.WARN, error = err)
                    }.getOrDefault(false)
                    if (ok) {
                        CodaLogger.event(LogModule.TV, "connect.login.saved")
                    }
                    val msg = if (ok) "${request.provider.label} 账号「${request.nickname}」已登录" else "${request.provider.label} 账号保存失败，请重试"
                    mainHandler.post { hooks?.showToast(msg) }
                    server?.broadcastEvent(
                        "login_result",
                        JSONObject()
                            .put("approvalId", request.id)
                            .put("provider", request.provider.sourceId)
                            .put("approved", ok)
                            .put("message", msg),
                    )
                    server?.broadcastEvent(
                        "approval_result",
                        JSONObject().put("approvalId", request.id).put("approved", ok).put("message", msg),
                    )
                }
            }
            broadcastStateNow()
        }
    }

    fun rejectRequest(id: String) {
        val request = store.removeApproval(id) ?: return
        CodaLogger.event(LogModule.TV, "connect.approval.rejected")
        if (request is TvPendingApproval.PluginFiles) {
            request.items.forEach { (file, _) -> runCatching { file.delete() } }
        }
        if (request is TvPendingApproval.RemoteLoginConfirm) {
            server?.broadcastEvent(
                "login_result",
                JSONObject()
                    .put("approvalId", request.id)
                    .put("provider", request.provider.sourceId)
                    .put("approved", false)
                    .put("message", "电视端已拒绝保存该账号"),
            )
        }
        server?.broadcastEvent(
            "approval_result",
            JSONObject().put("approvalId", request.id).put("approved", false).put("message", "电视端已拒绝此次请求"),
        )
    }

    @Synchronized
    private fun syncLifecycle() {
        val shouldRun = tvActive && connectEnabled && (activityForeground || playbackActive)
        if (shouldRun) {
            if (server?.isRunning != true) {
                startServerLocked()
            } else {
                refreshAddressesLocked()
            }
        } else {
            if (server != null) {
                stopServerLocked()
            }
        }
    }

    private fun startServerLocked() {
        val staging = File(app.cacheDir, "tv-connect-staging")
        sweepStaleStagingFiles(staging)
        val instance = TvConnectServer(
            store = store,
            stagingDir = staging,
            bindHost = "0.0.0.0",
            preferredPort = DEFAULT_PORT,
            delegate = serverDelegate,
        )
        val boundPort = runCatching { instance.start() }.getOrElse { err ->
            CodaLogger.event(LogModule.TV, "connect.server.failed", LogLevel.ERROR, error = err)
            runCatching { instance.close() }
            return
        }
        server = instance
        val addresses = discoverLanIpv4Addresses(app)
        stateFlow.value = TvConnectRuntimeState(
            enabled = connectEnabled,
            running = true,
            port = boundPort,
            addresses = addresses,
            onlineDeviceIds = instance.onlineDeviceIds(),
            nsdRegistered = false,
        )
        configureHttps(instance, addresses)
        registerNsd(boundPort)
        registerNetworkObserverLocked()
        stateTickerJob?.cancel()
        stateTickerJob = scope.launch {
            var tickCount = 0
            while (isActive && server === instance) {
                delay(1_000L)
                if (instance.onlineDeviceIds().isEmpty()) continue
                tickCount++
                if (tickCount % 4 == 0) {
                    broadcastStateNow()
                } else {
                    val live = readLivePlaybackTiming()
                    if (live.playing) {
                        instance.broadcastEvent(
                            "tick",
                            JSONObject()
                                .put("playing", true)
                                .put("positionMs", live.positionMs)
                                .put("durationMs", live.durationMs),
                        )
                    }
                }
            }
        }
    }

    // Key generation can take seconds on hardware-backed stores. HTTP remains usable throughout.
    private fun configureHttps(instance: TvConnectServer, addresses: List<TvLanAddress>) {
        tlsJob?.cancel()
        stateFlow.update { it.copy(https = null) }
        val ips = addresses.map { it.ip }.toSet()
        tlsJob = scope.launch {
            val identity = if (ips.isEmpty()) null else runCatching { TvLocalTls.load(app, ips) }.getOrNull()
            synchronized(this@TvConnectCoordinator) {
                if (!isActive || server !== instance) return@launch
                val endpoint = runCatching { instance.serveHttps(identity) }.getOrNull()
                if (endpoint == null && ips.isNotEmpty()) CodaLogger.event(LogModule.TV, "connect.tls.unavailable", LogLevel.WARN)
                stateFlow.update { it.copy(https = endpoint) }
            }
            broadcastStateNow()
        }
    }

    private fun sweepStaleStagingFiles(staging: File) {
        val files = staging.listFiles() ?: return
        val cutoff = System.currentTimeMillis() - 15 * 60 * 1000L
        for (file in files) {
            if (file.isFile && (file.name.startsWith("connect-") || file.name.startsWith("diag-")) && file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }

    private fun registerNetworkObserverLocked() {
        unregisterNetworkObserverLocked()
        val cm = runCatching { app.getSystemService(ConnectivityManager::class.java) }.getOrNull() ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            private fun onNetworkUpdated() {
                scope.launch { refreshAddressesOnNetworkChange() }
            }
            override fun onAvailable(network: Network) = onNetworkUpdated()
            override fun onLost(network: Network) = onNetworkUpdated()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = onNetworkUpdated()
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, callback)
            connectivityManager = cm
            networkCallback = callback
        }
    }

    private fun unregisterNetworkObserverLocked() {
        val cm = connectivityManager
        val cb = networkCallback
        connectivityManager = null
        networkCallback = null
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
    }

    @Synchronized
    private fun refreshAddressesOnNetworkChange() {
        val srv = server ?: return
        if (!srv.isRunning) return
        val previous = stateFlow.value.addresses.map { it.ip }
        refreshAddressesLocked()
        val current = stateFlow.value.addresses.map { it.ip }
        if (current != previous && current.isNotEmpty()) {
            registerNsd(srv.port)
            broadcastStateNow()
        }
    }

    private fun refreshAddressesLocked() {
        val srv = server ?: return
        val addresses = discoverLanIpv4Addresses(app)
        val previous = stateFlow.value.addresses.map { it.ip }.toSet()
        if (addresses.map { it.ip }.toSet() != previous) configureHttps(srv, addresses)
        stateFlow.update {
            it.copy(
                enabled = connectEnabled,
                running = srv.isRunning,
                port = srv.port,
                addresses = addresses,
                onlineDeviceIds = srv.onlineDeviceIds(),
            )
        }
    }

    private fun stopServerLocked() {
        remoteKeys.clear()
        tlsJob?.cancel()
        tlsJob = null
        mainHandler.post { TvRemoteCursor.hide() }
        stateTickerJob?.cancel()
        stateTickerJob = null
        remoteLogin.cancelQrSession()
        remoteLogin.smsSessions.cancel()
        diagnostics.revokeAll()
        unregisterNetworkObserverLocked()
        unregisterNsd()
        runCatching { server?.close() }
        server = null
        CodaLogger.event(LogModule.TV, "connect.server.stop")
        stateFlow.value = TvConnectRuntimeState(
            enabled = connectEnabled,
            running = false,
            port = 0,
            addresses = emptyList(),
            onlineDeviceIds = emptySet(),
            nsdRegistered = false,
        )
    }

    private fun registerNsd(port: Int) {
        unregisterNsd()
        val manager = runCatching { app.getSystemService(NsdManager::class.java) }.getOrNull() ?: return
        val info = NsdServiceInfo().apply {
            serviceName = tvDisplayName.take(48)
            serviceType = NSD_SERVICE_TYPE
            setPort(port)
            setAttribute("proto", "2")
            setAttribute("ver", BuildConfig.VERSION_NAME)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                if (nsdListener !== this) return
                stateFlow.update { it.copy(nsdRegistered = true) }
                CodaLogger.event(LogModule.TV, "connect.nsd.registered")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                if (nsdListener !== this) return
                stateFlow.update { it.copy(nsdRegistered = false) }
                CodaLogger.event(LogModule.TV, "connect.nsd.failed", LogLevel.WARN, value = errorCode.toLong())
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                if (nsdListener !== this) return
                stateFlow.update { it.copy(nsdRegistered = false) }
            }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        runCatching {
            nsdManager = manager
            nsdListener = listener
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { err ->
            CodaLogger.event(LogModule.TV, "connect.nsd.failed", LogLevel.WARN, error = err)
            if (nsdListener === listener) {
                nsdManager = null
                nsdListener = null
            }
        }
    }

    private fun unregisterNsd() {
        val manager = nsdManager
        val listener = nsdListener
        nsdManager = null
        nsdListener = null
        if (manager != null && listener != null) {
            runCatching { manager.unregisterService(listener) }
        }
    }

    private data class LivePlaybackTiming(
        val playing: Boolean = false,
        val buffering: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
    )

    private fun readLivePlaybackTiming(): LivePlaybackTiming {
        val model = modelRef.get()
        if (model != null && activityForeground) {
            val clock = model.clock
            return LivePlaybackTiming(
                playing = model.playing,
                buffering = model.buffering,
                positionMs = clock.position,
                durationMs = clock.duration.takeIf { it > 0L } ?: model.current?.duration ?: 0L,
            )
        }
        val player = PlaybackDeck.current.value?.player ?: return LivePlaybackTiming()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return LivePlaybackTiming(
                playing = player.isPlaying,
                buffering = player.playbackState == Player.STATE_BUFFERING,
                positionMs = player.currentPosition.coerceAtLeast(0L),
                durationMs = player.duration.takeIf { it > 0L } ?: model?.current?.duration ?: 0L,
            )
        }
        var result = LivePlaybackTiming()
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                result = LivePlaybackTiming(
                    playing = player.isPlaying,
                    buffering = player.playbackState == Player.STATE_BUFFERING,
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    durationMs = player.duration.takeIf { it > 0L } ?: model?.current?.duration ?: 0L,
                )
            }
            latch.countDown()
        }
        latch.await(150L, TimeUnit.MILLISECONDS)
        return result
    }

    private fun broadcastStateNow() {
        val srv = server ?: return
        if (srv.onlineDeviceIds().isEmpty()) return
        scope.launch {
            val live = server ?: return@launch
            val online = live.onlineDeviceIds()
            if (online.isEmpty()) return@launch
            live.broadcastEvent("state", serverDelegate.buildStateSnapshot(online))
        }
    }

    private val remoteKeys = TvRemoteKeyDispatcher(
        allowed = { id ->
            activityRef.get() != null && store.pendingApprovals.value.isEmpty() && store.findDevice(id) != null
        },
        dispatch = { event ->
            TvRemoteCursor.directional()
            if (!TvActiveWindowRegistry.dispatchKeyEvent(event)) activityRef.get()?.dispatchKeyEvent(event)
        },
        home = { uiHooks?.navigateTab(PhoneTab.Home) },
    )

    private val serverDelegate: TvConnectServerDelegate = object : TvConnectServerDelegate {
        override val tvDisplayName: String get() = this@TvConnectCoordinator.tvDisplayName
        override val appVersion: String get() = BuildConfig.VERSION_NAME
        override val playbackQueue: PlaybackQueue
            get() = modelRef.get()?.queueControls?.state?.value ?: PlayerQueue.state.value

        override fun readAsset(path: String): ByteArray? = runCatching {
            app.assets.open("tv-companion/$path").use { it.readBytes() }
        }.getOrNull()

        override fun buildStateSnapshot(onlineDeviceIds: Set<String>): JSONObject {
            val model = modelRef.get()
            val hooks = uiHooks
            val queue = playbackQueue
            val track = model?.current ?: queue.slots.getOrNull(queue.currentIndex)?.track
            val timing = readLivePlaybackTiming()
            val audio = app.getSystemService(AudioManager::class.java)
            val maxVol = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
            val curVol = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
            val volumeFixed = audio?.isVolumeFixed == true
            val playbackObj = JSONObject()
                .put("hasTrack", track != null)
                .put("slotId", queue.currentId.orEmpty())
                .put("playing", timing.playing)
                .put("buffering", timing.buffering)
                .put("positionMs", timing.positionMs)
                .put("durationMs", timing.durationMs.takeIf { it > 0L } ?: track?.duration ?: 0L)
                .put("shuffle", model?.shuffle == true)
                .put("repeatMode", model?.repeatMode ?: 0)
                .put("personalFm", model?.personalFmPlaying == true)
                .put("quality", model?.playbackQuality?.takeIf { it.trackId == track?.id }?.served?.quality?.label.orEmpty())
                .put("volume", curVol.toFloat() / maxVol.toFloat())
                .put("volumeFixed", volumeFixed)
                .put("track", track?.let {
                    JSONObject()
                        .put("id", it.id)
                        .put("title", it.title)
                        .put("artist", it.artist)
                        .put("album", it.album)
                        .put("artwork", it.artwork ?: "")
                        .put("provider", it.libraryProvider?.label ?: "")
                } ?: JSONObject.NULL)

            val queueArr = queue.tvRows(0 until minOf(queue.slots.size, TV_QUEUE_PAGE_SIZE))

            val lyrics = track?.let { model?.lyricsStore?.forTrack(it)?.document?.lines }
            val lyricsArr = tvLyricsSnapshot(lyrics.orEmpty(), model?.lyricOffset ?: 0L)

            val inputTarget = inputBridgeRef.get()?.activeTarget
            val inputObj = JSONObject()
                .put("active", inputTarget != null && !inputTarget.isSecret)
                .put("id", inputTarget?.id ?: "")
                .put("label", inputTarget?.label ?: "")
                .put("value", if (inputTarget?.isSecret == true) "" else inputTarget?.value ?: "")
                .put("submitLabel", inputTarget?.submitLabel ?: "发送")

            val devicesArr = JSONArray()
            for (d in store.devices.value) {
                devicesArr.put(d.toPublicJson(d.id in onlineDeviceIds))
            }

            val pendingArr = JSONArray()
            for (apr in store.pendingApprovals.value) {
                pendingArr.put(
                    JSONObject()
                        .put("id", apr.id)
                        .put("title", apr.title)
                        .put("fromDeviceName", apr.fromDeviceName)
                        .put("viaBrowser", apr.viaBrowser)
                        .put("createdAt", apr.createdAt)
                        .put("details", JSONArray(apr.details)),
                )
            }

            val addressesArr = JSONArray()
            for (addr in stateFlow.value.addresses) {
                addressesArr.put(JSONObject().put("ip", addr.ip).put("label", addr.label))
            }

            return JSONObject()
                .put("tvName", tvDisplayName)
                .put("appVersion", appVersion)
                .put("routeTitle", hooks?.readRouteTitle() ?: "推荐")
                .put("playerExpanded", hooks?.readPlayerExpanded() == true)
                .put("pureLyrics", hooks?.readPureLyrics() == true)
                .put("coverFlow", hooks?.readCoverFlow() == true)
                .put("coverFlowAvailable", hooks?.readCoverFlowAvailable() == true)
                .put("playback", playbackObj)
                .put("queue", queueArr)
                .put("queueSize", queue.slots.size)
                .put("queueIndex", queue.currentIndex)
                .put("queueGeneration", queue.generation)
                .put("queuePageSize", TV_QUEUE_PAGE_SIZE)
                .put("lyrics", lyricsArr)
                .put("input", inputObj)
                .put("settings", TvCompanionSettings.read(app))
                .put("plugins", TvConnectSync.readPluginsStatusJson(app))
                .put("accounts", TvConnectSync.readAccountsStatusJson(model))
                .put("devices", devicesArr)
                .put("pendingApprovals", store.pendingApprovals.value.size)
                .put("pendingApprovalItems", pendingArr)
                .put(
                    "system",
                    JSONObject()
                        .put("port", stateFlow.value.port)
                        .put("httpsPort", stateFlow.value.https?.port ?: 0)
                        .put("nsdRegistered", stateFlow.value.nsdRegistered)
                        .put("addresses", addressesArr),
                )
        }

        override fun handleRemoteCommand(device: TvPairedDevice, action: String, params: JSONObject): JSONObject {
            if (action !in SUPPORTED_COMMANDS) {
                return JSONObject().put("ok", false).put("error", "不支持的控制指令：$action")
            }
            val model = modelRef.get()
            val hooks = uiHooks
            val seekSlot = if (action == "seek") params.optString("expectedSlotId", playbackQueue.currentId.orEmpty()) else null
            mainHandler.post {
                val backgroundPlayer = PlaybackDeck.current.value?.player
                when (action) {
                    "play" -> if (model != null && activityForeground) {
                        if (!model.playing) model.togglePlay()
                    } else {
                        backgroundPlayer?.play()
                    }
                    "pause" -> if (model != null && activityForeground) {
                        if (model.playing) model.togglePlay()
                    } else {
                        backgroundPlayer?.pause()
                    }
                    "toggle" -> if (model != null && activityForeground) {
                        model.togglePlay()
                    } else if (backgroundPlayer != null) {
                        if (backgroundPlayer.isPlaying) backgroundPlayer.pause() else backgroundPlayer.play()
                    }
                    "next" -> if (model != null && activityForeground) model.next() else backgroundPlayer?.seekToNext()
                    "previous" -> if (model != null && activityForeground) model.previous() else backgroundPlayer?.seekToPrevious()
                    "shuffle" -> model?.toggleShuffle()
                    "repeat" -> model?.cycleRepeat()
                    "seek" -> {
                        val live = playbackQueue
                        val track = live.slots.getOrNull(live.currentIndex)?.track ?: model?.current
                        if (live.currentId.orEmpty() != seekSlot ||
                            (params.has("expectedTrackId") && params.optString("expectedTrackId") != track?.id)) return@post
                        val ms = params.optLong("positionMs", -1L)
                        if (ms >= 0L) {
                            if (model != null && activityForeground) model.seek(ms, model.clock.epoch)
                            else backgroundPlayer?.seekTo(ms)
                        }
                    }
                    "volume" -> {
                        if (applyTvVolumeCommand(params)) {
                            scheduleConnectPlaybackBroadcast(forceFullQueue = false)
                        }
                    }
                    "open_player" -> hooks?.openPlayer(TvPlayerInitialTab.Lyrics)
                    "open_favorite" -> hooks?.openPlayer(TvPlayerInitialTab.Favorite)
                    "open_comments" -> hooks?.openPlayer(TvPlayerInitialTab.Comments)
                    "close_player" -> hooks?.closePlayer()
                    "toggle_pure_lyrics" -> hooks?.let { it.setPureLyrics(!it.readPureLyrics()) }
                    "toggle_coverflow" -> hooks?.toggleCoverFlow()
                    "navigate" -> {
                        val target = when (params.optString("tab", "").lowercase()) {
                            "explore", "search" -> PhoneTab.Explore
                            "library" -> PhoneTab.Library
                            else -> PhoneTab.Home
                        }
                        hooks?.navigateTab(target)
                    }
                    "queue_play" -> {
                        val id = params.optString("slotId", "")
                        if (id.isNotEmpty()) model?.queueControls?.select(id)
                    }
                    "queue_move" -> {
                        val from = params.optInt("from", -1)
                        val to = params.optInt("to", -1)
                        val queue = model?.queueControls?.state?.value
                        val expected = params.optString("slotId")
                        val move = queue?.takeIf { expected.isEmpty() || it.slots.getOrNull(from)?.id == expected }
                            ?.move(from, to)
                        if (move != null) {
                            model?.queueControls?.move(move)
                            model?.sync?.changed(SyncDomain.Playback)
                        }
                    }
                    "queue_remove" -> {
                        val id = params.optString("slotId", "")
                        if (id.isNotEmpty()) {
                            model?.queueControls?.remove(id)
                            model?.sync?.changed(SyncDomain.Playback)
                        }
                    }
                    "queue_clear" -> {
                        if (model != null) {
                            model.queueControls.clearUpcoming()
                            model.sync.changed(SyncDomain.Playback)
                        }
                    }
                    "play_search" -> {
                        val keyword = params.optString("keyword", "").trim()
                        if (keyword.isNotEmpty()) hooks?.submitSearch(keyword)
                    }
                    "trigger_qr_login" -> {
                        val providerId = params.optString("provider", "").trim()
                        val provider = model?.musicAccounts?.directory?.order?.firstOrNull { it.sourceId == providerId }
                        if (provider != null) hooks?.openQrLogin(provider)
                    }
                }
                broadcastStateNow()
            }
            return JSONObject().put("ok", true)
        }

        override fun handleRemoteKey(device: TvPairedDevice, keyName: String) =
            remoteKeys.enqueue(device.id, keyName, 1)

        override fun handleRemoteKeyStep(device: TvPairedDevice, keyName: String, count: Int) =
            remoteKeys.enqueue(device.id, keyName, count)

        override fun handlePointer(device: TvPairedDevice, connection: String, event: TvPointerEvent) {
            if (event.action == "hide") {
                mainHandler.post { TvRemoteCursor.disconnect(connection) }
                return
            }
            val source = server ?: return
            val sent = SystemClock.uptimeMillis()
            mainHandler.post {
                // Never inject outside Coda, under a modal, or into a TV-only approval.
                val activity = activityRef.get() ?: return@post
                if (!activityForeground || !tvActive || !connectEnabled || source !== server ||
                    SystemClock.uptimeMillis() - sent > 350 || store.pendingApprovals.value.isNotEmpty() ||
                    store.findDevice(device.id) == null || activity.isDestroyed || activity.isFinishing) return@post
                TvRemoteCursor.handle(activity.window.decorView, connection, event) {
                    source.broadcastEvent("pointer_pause", JSONObject().put("connection", connection))
                }
            }
        }

        override fun handleRemoteTouchTilt(device: TvPairedDevice, nx: Float, ny: Float, active: Boolean) {
            TvRemoteTouchTilt.update(nx, ny, active)
        }

        override suspend fun handleRemoteInput(
            device: TvPairedDevice, text: String, submit: Boolean, targetId: String?,
        ): Boolean = withContext(Dispatchers.Main.immediate) {
            val bridge = inputBridgeRef.get()
            val target = bridge?.activeTarget
            // A delayed draft must never land in another field or navigate the TV to Search.
            if (targetId != null && targetId != target?.id.orEmpty()) return@withContext false
            if (target != null) {
                if (!bridge.deliverRemoteText(text, submit)) return@withContext false
            } else {
                if (!submit || text.isBlank()) return@withContext false
                val hooks = uiHooks ?: return@withContext false
                hooks.submitSearch(text.trim())
            }
            notifyInputFocusChanged()
            true
        }

        override fun handleUpdateSettings(device: TvPairedDevice, json: JSONObject): JSONObject {
            val model = modelRef.get()
            if (!TvCompanionSettings.valid(json)) return JSONObject().put("error", "设置项或取值无效")
            if (json.has("sleepTimer") && json.getInt("sleepTimer") != 0 && model?.current == null) {
                return JSONObject().put("error", "请先在电视播放歌曲")
            }
            if (model == null && (json.has("sleepTimer") || json.has("mixAudio"))) {
                return JSONObject().put("error", "请先在电视打开 Coda")
            }
            val applied = TvCompanionSettings.apply(app, json, model, uiHooks?.glassController) { task ->
                mainHandler.post { task() }
            }
            var approvalId: String? = null
            if (json.has("network")) {
                TvConnectSync.parseNetworkOptions(json)?.let { net ->
                    val approval = TvPendingApproval.NetworkChange(
                        id = TvConnectCrypto.generateId("apr"),
                        fromDeviceName = device.name,
                        viaBrowser = device.clientType == "web",
                        createdAt = System.currentTimeMillis(),
                        title = "修改电视网络策略",
                        details = listOf(
                            "HTTP 策略：${net.http.name}",
                            "HTTP 音频：${if (net.audio) "允许" else "禁止"} · DNS：${if (net.systemDns) "系统" else "自动"}",
                            "Fake-IP 兼容：${if (net.fakeIp) "自动" else "关闭"}",
                            "直连模式：${if (net.direct) "开启" else "关闭"} · 局域网访问：${if (net.local) "开启" else "关闭"}",
                        ),
                        options = net,
                    )
                    store.enqueueApproval(approval)
                    onApprovalQueued(approval)
                    approvalId = approval.id
                }
            }
            mainHandler.post { broadcastStateNow() }
            return JSONObject()
                .put("ok", true)
                .put("applied", applied)
                .put("approvalId", approvalId ?: JSONObject.NULL)
        }

        override fun handleCatalogSearch(query: String, providerId: String?, kind: String?): JSONObject =
            TvConnectCatalog.search(app, modelRef.get(), query, providerId, kind)

        override suspend fun handleCatalogLibrary(refresh: Boolean, offset: Int): JSONObject =
            TvConnectCatalog.libraryOverview(app, modelRef.get(), refresh, offset)

        override fun handleCatalogCollection(req: JSONObject): JSONObject =
            TvConnectCatalog.resolveCollection(app, modelRef.get(), req)

        override fun handleCatalogPlay(device: TvPairedDevice, body: JSONObject): JSONObject {
            val model = modelRef.get()
                ?: return JSONObject().put("ok", false).put("error", "电视播放器尚未就绪")
            val mode = body.optString("mode", "play").trim().lowercase()
            val (tracks, index) = TvConnectCatalog.resolvePlayPayload(app, model, body)
            if (tracks.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "未找到可播放的曲目")
            }
            mainHandler.post {
                when (mode) {
                    "next" -> tracks.asReversed().forEach { track ->
                        model.queueControls.insert(track, PlaybackIntent.Normal, next = true)
                    }
                    "append" -> tracks.forEach { track ->
                        model.queueControls.insert(track, PlaybackIntent.Normal, next = false)
                    }
                    else -> model.play(tracks, index, fromRemote = true)
                }
                val label = when (mode) {
                    "next" -> "已添加到下一首：${tracks.first().title}"
                    "append" -> "已加入待播队列：${tracks.first().title}"
                    else -> "正在播放：${tracks[index].title}"
                }
                uiHooks?.showToast("${device.name} · $label")
                broadcastStateNow()
            }
            return JSONObject()
                .put("ok", true)
                .put("count", tracks.size)
                .put("title", tracks[index].title)
                .put("mode", mode)
        }

        override fun handleRefreshPairing(device: TvPairedDevice): JSONObject {
            rotatePairingSecrets()
            mainHandler.post { uiHooks?.showToast("${device.name} 已刷新电视配对码") }
            broadcastStateNow()
            return JSONObject().put("ok", true).put("message", "已刷新电视端配对码与二维码")
        }

        override fun buildConnectStateSnapshot(): JSONObject =
            connectHost.buildSnapshot().toJson(includeFullQueue = true)

        override fun handleConnectPrepareHandoff(device: TvPairedDevice, body: JSONObject): JSONObject =
            connectHost.handlePrepareHandoff(device, body).also { res ->
                CodaLogger.event(
                    LogModule.TV,
                    if (res.optBoolean("ok", false)) "connect.handoff.prepare" else "connect.handoff.prepare_failed",
                    if (res.optBoolean("ok", false)) LogLevel.INFO else LogLevel.WARN,
                )
            }

        override fun handleConnectCommitHandoff(device: TvPairedDevice, body: JSONObject): JSONObject =
            connectHost.handleCommitHandoff(device, body).also { res ->
                CodaLogger.event(
                    LogModule.TV,
                    if (res.optBoolean("ok", false)) "connect.handoff.commit" else "connect.handoff.commit_failed",
                    if (res.optBoolean("ok", false)) LogLevel.INFO else LogLevel.WARN,
                )
            }

        override fun handleConnectAbortHandoff(device: TvPairedDevice, body: JSONObject): JSONObject =
            connectHost.handleAbortHandoff(device, body).also {
                CodaLogger.event(LogModule.TV, "connect.handoff.abort")
            }

        override fun handleConnectCommand(device: TvPairedDevice, body: JSONObject): JSONObject =
            connectHost.handleCommand(device, body)

        override suspend fun handleDiagnosticsSummary(device: TvPairedDevice): JSONObject =
            diagnostics.buildSummaryJson(device.id)

        override fun handleDiagnosticsAccessRequest(device: TvPairedDevice): JSONObject {
            if (diagnostics.hasAccess(device.id)) {
                return JSONObject()
                    .put("ok", true)
                    .put("granted", true)
                    .put("remainingSeconds", diagnostics.remainingSeconds(device.id))
                    .put("message", "已获得电视端诊断日志访问授权")
            }
            val approval = TvPendingApproval.DiagnosticsAccess(
                id = TvConnectCrypto.generateId("apr"),
                fromDeviceName = device.name,
                viaBrowser = device.clientType == "web",
                createdAt = System.currentTimeMillis(),
                title = "授权读取并导出诊断日志",
                details = listOf(
                    "请求设备：${device.name}",
                    "授权内容：读取脱敏诊断日志与下载诊断包",
                    "有效时长：15 分钟（可随时在电视端撤销或断连失效）",
                ),
                deviceId = device.id,
                ttlMs = TvRemoteDiagnostics.DEFAULT_GRANT_TTL_MS,
            )
            store.enqueueApproval(approval)
            onApprovalQueued(approval)
            return JSONObject()
                .put("ok", true)
                .put("granted", false)
                .put("approvalId", approval.id)
                .put("message", "已发送授权请求，请在电视端按确认通过")
        }

        override fun handleDiagnosticsAccessRevoke(device: TvPairedDevice): JSONObject {
            diagnostics.revokeAccess(device.id)
            server?.broadcastEvent(
                "diagnostics_access",
                JSONObject().put("deviceId", device.id).put("granted", false).put("remainingSeconds", 0L),
            )
            return JSONObject().put("ok", true).put("granted", false)
        }

        override fun hasDiagnosticsAccess(device: TvPairedDevice): Boolean =
            diagnostics.hasAccess(device.id)

        override suspend fun handleDiagnosticsEntries(
            device: TvPairedDevice,
            query: String?,
            module: String?,
            level: String?,
            sinceMinutes: Long,
            limit: Int,
            offset: Int,
        ): JSONObject = diagnostics.readEntriesJson(query, module, level, sinceMinutes, limit, offset)

        override suspend fun handleDiagnosticsExport(
            device: TvPairedDevice,
            format: LogFormat,
            output: java.io.OutputStream,
            query: String?,
            module: String?,
            level: String?,
            sinceMinutes: Long,
        ): Int = diagnostics.exportToStream(format, output, query, module, level, sinceMinutes)

        override fun handleDiagnosticsMode(device: TvPairedDevice, mode: String, minutes: Int): JSONObject {
            val result = diagnostics.updateLogMode(mode, minutes)
            if (result.optBoolean("ok", false)) {
                broadcastStateNow()
            }
            return result
        }

        override fun handleLoginQrStatus(): JSONObject = remoteLogin.currentQrStatus()

        override fun handleLoginQrStart(
            device: TvPairedDevice,
            provider: String,
            channel: String?,
            showOnTv: Boolean,
        ): JSONObject = remoteLogin.startQrLogin(device, provider, channel, showOnTv, modelRef.get())

        override fun handleLoginQrCancel(device: TvPairedDevice): JSONObject {
            remoteLogin.cancelQrSession()
            return JSONObject().put("ok", true)
        }

        override suspend fun handleLoginSmsSend(
            device: TvPairedDevice,
            provider: String,
            country: String,
            phone: String,
        ): JSONObject = remoteLogin.sendSmsCode(device, provider, country, phone)

        override suspend fun handleLoginSmsVerify(
            device: TvPairedDevice,
            provider: String,
            country: String,
            phone: String,
            code: String,
        ): JSONObject = remoteLogin.verifySmsCode(device, provider, country, phone, code)

        override fun onApprovalQueued(approval: TvPendingApproval) {
            remoteKeys.clear()
            mainHandler.post {
                TvRemoteCursor.directional()
                uiHooks?.showToast("收到来自「${approval.fromDeviceName}」的审核请求")
            }
            broadcastStateNow()
        }

        override fun onDeviceListChanged() {
            broadcastStateNow()
        }

        override fun onOnlineClientsChanged(onlineDeviceIds: Set<String>) {
            stateFlow.update { it.copy(onlineDeviceIds = onlineDeviceIds) }
            broadcastStateNow()
        }
    }

    companion object {
        internal const val NSD_SERVICE_TYPE = "_coda-tv._tcp."
        private const val DEFAULT_PORT = 41890
        private val SUPPORTED_COMMANDS = setOf(
            "play",
            "pause",
            "toggle",
            "next",
            "previous",
            "shuffle",
            "repeat",
            "seek",
            "volume",
            "open_player",
            "open_favorite",
            "open_comments",
            "close_player",
            "toggle_pure_lyrics",
            "toggle_coverflow",
            "navigate",
            "queue_play",
            "queue_move",
            "queue_remove",
            "queue_clear",
            "play_search",
            "trigger_qr_login",
        )
    }
}

/** The companion seeks in player milliseconds, just like the native lyric panel. */
internal fun tvLyricsSnapshot(lines: List<LyricLine>, offsetMs: Long): JSONArray = JSONArray().apply {
    for (line in lines.take(500)) {
        put(
            JSONObject()
                .put("timeMs", (line.time - offsetMs).coerceAtLeast(0L))
                .put("text", line.text)
                .put("translation", line.translation.orEmpty())
                .put("romanization", line.romanization),
        )
    }
}


// A paused deck remains resumable by the same controller, even without a foreground activity.
internal fun keepsTvPlaybackOnline(playing: Boolean, hasItem: Boolean, state: Int): Boolean =
    playing || (hasItem && (state == Player.STATE_READY || state == Player.STATE_BUFFERING))
