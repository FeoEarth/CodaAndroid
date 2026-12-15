// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import java.io.IOException

/** UI/lifecycle boundary. File I/O, plugin operations and playback control never share a dispatcher lock. */
internal class DeviceSync(
    private val app: Context, private val scope: CoroutineScope,
    private val controls: PlaybackQueueControls, private val canPublish: () -> Boolean,
    private val emptyQueue: suspend () -> Boolean, private val ready: () -> Boolean,
    private val ensurePlayer: suspend () -> Unit,
    private val applied: () -> Unit, private val resumed: () -> Unit,
) {
    private val prefs = app.getSharedPreferences("coda", 0)
    private val store = PlaybackSync(app)
    private val engine by lazy { SyncEngine(app, store) }
    val icloud = ICloudConnection(app, scope, onRestore = { runNow() }) { connectKey("icloud:$it") }
    private fun switches() = SyncDomain.entries.filter { prefs.getBoolean(it.switchKey, it.defaultOn) }.toSet()
    private var included by mutableStateOf(switches())
    var connected by mutableStateOf(store.connected)
        private set
    var folderName by mutableStateOf(prefs.getString("sync-folder-label", null))
        private set
    var lastSync by mutableStateOf(prefs.getLong("sync-last", 0).takeIf { it > 0 })
        private set
    var working by mutableStateOf(false)
        private set
    var status by mutableStateOf<HandoffFeedback?>(null)
        private set
    var offers by mutableStateOf(emptyList<PlaybackOffer>())
        private set
    var devices by mutableStateOf(emptyList<SyncDevice>())
        private set
    private var dismissed by mutableStateOf<String?>(null)
    val offer get() = offers.firstOrNull { it.deviceID != dismissed }
    fun dismiss(offer: PlaybackOffer) { dismissed = offer.deviceID }
    fun enabled(domain: SyncDomain) = domain in included

    private var started = false
    private var visible = false
    private var playing = false
    private var generation = 0L
    private var timer: Job? = null
    private var debounce: Job? = null
    private var operation: Job? = null
    private var dirty = false
    private var failures = 0

    fun start() {
        if (icloud.supported && prefs.getBoolean("icloud-module-pending", false)) {
            scope.launch(Dispatchers.IO) { ICloudModule.finishPending(app) }
        }
        started = true
        schedule()
    }

    fun visibility(active: Boolean) {
        visible = active
        schedule()
    }

    fun playback(active: Boolean, changed: Boolean) {
        val transition = playing != active
        playing = active
        schedule()
        if (transition || changed) changed(SyncDomain.Playback)
    }

    fun accountsChanged() {
        offers = emptyList()
        changed()
    }

    fun changed(domain: SyncDomain? = null) {
        if (!started || !connected || (domain != null && !enabled(domain))) return
        dirty = true
        if (!visible && !playing && domain != SyncDomain.Playback) return
        if (operation?.isActive == true) return
        debounce?.cancel()
        debounce = scope.launch {
            delay(600)
            if (dirty && connected && ready()) round()
        }
    }

    private fun schedule() {
        if (!started || !connected || !visible && !playing || included.isEmpty()) {
            timer?.cancel()
            timer = null
            return
        }
        if (timer?.isActive == true) return
        changed()
        timer = scope.launch {
            while (isActive) {
                val base = if (icloud.connected) 60_000L else 20_000L
                delay(base * (1L shl failures.coerceAtMost(4)))
                if (operation?.isActive != true && ready()) round()
            }
        }
    }

    fun setEnabled(domain: SyncDomain, enabled: Boolean) {
        if (enabled(domain) == enabled) return
        invalidate()
        val edit = prefs.edit().putBoolean(domain.switchKey, enabled)
        if (!enabled && connected) edit.putBoolean("withdraw-" + domain.file, true)
        if (enabled) edit.remove("withdraw-" + domain.file)
        edit.apply()
        included = switches()
        if (!enabled && domain == SyncDomain.Playback) offers = emptyList()
        schedule()
        if (connected) round(manual = true)
    }

    fun connect(uri: Uri?) { if (uri != null) connectKey(uri.toString()) }
    private fun connectKey(key: String) {
        invalidate()
        perform(manual = true) {
            folderName = withContext(Dispatchers.IO) { store.connect(key) }
            connected = true
            devices = emptyList()
            offers = emptyList()
            dismissed = null
            lastSync = null
            included = switches()
            icloud.refresh()
            schedule()
            dirty = true
        }
    }

    fun disconnect() {
        invalidate()
        perform(manual = true) {
            withContext(Dispatchers.IO) { store.disconnect() }
            connected = false
            icloud.refresh()
            lastSync = null
            folderName = null
            devices = emptyList()
            offers = emptyList()
            schedule()
        }
    }

    private fun invalidate() {
        generation++
        operation?.cancel()
        debounce?.cancel()
        timer?.cancel()
        timer = null
        working = false
        dirty = false
        failures = 0
        status = null
    }

    fun resume(offer: PlaybackOffer) {
        if (working || !connected || !enabled(SyncDomain.Playback)) return
        invalidate()
        perform(manual = true) {
            if (offer !in offers || offer.account != handoffAccountId()) throw IOException("接续账号已变更")
            ensurePlayer()
            try {
                controls.resume(offer)
            } catch (failure: IOException) {
                // The session command returns only host-owned handoff notices.
                status = HandoffFeedback(failure.message ?: app.getString(R.string.sync_unavailable), true)
                return@perform
            }
            resumed()
            dismiss(offer)
        }
    }

    fun runNow(uploadOnly: Boolean = false) {
        if (!connected || working) return
        if (operation?.isActive == true) invalidate()
        round(manual = true, upload = uploadOnly)
    }

    private fun round(manual: Boolean = false, upload: Boolean = false) {
        if (!connected || operation?.isActive == true) return
        dirty = false
        perform(manual) {
            val account = handoffAccountId()
            val domains = included
            val available = ready()
            val empty = available && emptyQueue()
            val result = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext().job
                engine.run(domains, account, empty, available, manual, upload) { job.isActive }
            }
            if (SyncDomain.Preferences in domains) applied()
            if (!upload) {
                devices = result.devices
                offers = if (handoffAccountId() == account) result.offers else emptyList()
            }
            val failed = result.failures.toMutableList()
            if (account != null && account == handoffAccountId() && SyncDomain.Playback in domains && canPublish()) {
                try { controls.publish(account) }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) { failed.add(SyncDomain.Playback) }
            }
            if (failed.isNotEmpty()) {
                failures++
                status = HandoffFeedback(app.getString(R.string.sync_incomplete, failed.distinct().joinToString("、") {
                    app.getString(it.label)
                }), true)
            } else {
                failures = 0
                lastSync = System.currentTimeMillis()
                prefs.edit().putLong("sync-last", lastSync!!).apply()
                status = if (manual) HandoffFeedback(app.getString(R.string.sync_complete)) else null
            }
        }
    }

    private fun perform(manual: Boolean, block: suspend () -> Unit) {
        val ticket = generation
        working = manual
        if (manual) status = null
        operation = scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation == ticket) {
                    failures++
                    val message = (error as? ICloudException)?.message ?: app.getString(R.string.sync_unavailable)
                    status = HandoffFeedback(message, true)
                    CodaLogger.event(LogModule.SYNC, "sync.unavailable", LogLevel.WARN)
                }
            } finally {
                if (generation == ticket) {
                    operation = null
                    working = false
                    schedule()
                    if (dirty && failures == 0) changed()
                }
            }
        }
    }
}
