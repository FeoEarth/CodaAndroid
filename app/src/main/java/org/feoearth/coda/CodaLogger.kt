// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** App-process owner. No logcat mirror, file access in isolated processes, or telemetry transport. */
internal object CodaLogger {
    private val processStart by lazy {
        if (android.os.Build.VERSION.SDK_INT >= 24) android.os.Process.getStartUptimeMillis()
        else android.os.SystemClock.uptimeMillis()
    }
    private val writer = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + writer)
    private val threadTrace = ThreadLocal<LogTrace?>()
    private val gate = Any()
    private val queue = LogQueue()
    private val settings = MutableStateFlow(LogConfig(mode = LogMode.OFF))
    private val updates = MutableStateFlow(0L)
    private val clears = MutableStateFlow(0L)
    val config: StateFlow<LogConfig> get() = settings
    val revision: StateFlow<Long> get() = updates
    val cleared: StateFlow<Long> get() = clears

    @Volatile var generation = 0L
        private set

    @Volatile private var clearIndex = 0L
    @Volatile private var startup: CompletableDeferred<Unit>? = null
    private var prefs: SharedPreferences? = null
    private var storage: LogStorage? = null
    private var monitor: ProcessDiagnostics? = null
    private var expiry: Job? = null
    private var scheduled = false

    /** Stay closed until preferences are known. Never wait for the preference loader on startup. */
    fun initialize(app: Application) {
        val started = CompletableDeferred<Unit>()
        val before = generation
        startup = started
        scope.launch {
            try {
                DiagnosticEnvironment.captureTvProfile(app)
                val (lowRam, totalRam) = readDeviceMemoryProfile(app)
                val lowEndTv = isLowEndTvProfile(TvPreferences.readTvActive(app), lowRam, totalRam, android.os.Build.VERSION.SDK_INT)
                val preferences = app.getSharedPreferences("coda-diagnostics", Context.MODE_PRIVATE)
                val saved = preferences.readConfig(lowEndTv = lowEndTv)
                prefs = preferences
                val parent = app.noBackupFilesDir
                // The old car-specific log included redundant, separately retained records.
                File(parent, "auto.old").delete()
                File(parent, "auto.log").delete()
                initializeStorage(File(parent, "diagnostics"), saved, before)
                monitor = ProcessDiagnostics(app, preferences, checkNotNull(storage))
                val active = settings.value
                if (active.mode.name != preferences.getString("mode", LogMode.STANDARD.name) || active != saved) persist(active)
                applySettings(active)
                if (enabled(LogLevel.ERROR)) RuntimeSafety.logStartup()
                if (enabled()) event(
                    LogModule.APP, "application.start",
                    elapsedMs = (android.os.SystemClock.uptimeMillis() - processStart).coerceAtLeast(0),
                )
            } catch (_: Exception) {
                // A corrupt preference or unavailable storage must never prevent music playback.
            } finally {
                started.complete(Unit)
            }
        }
    }

    /** Shared with the host measurement harness, which has no Android preference provider. */
    internal fun initializeStorage(directory: File, config: LogConfig, expectedGeneration: Long = generation) {
        synchronized(gate) {
            storage = LogStorage(directory)
            if (startup == null) startup = CompletableDeferred(Unit)
            if (generation == expectedGeneration) settings.value = config
        }
    }

    suspend fun awaitReady() { startup?.await() }

    fun enabled(level: LogLevel = LogLevel.INFO) = settings.value.accepts(level)

    // A worker has no storage. It can still observe the single validated trace supplied by IPC.
    // Once recording stops in the app, queued tasks must not capture old thread-local IDs.
    fun current(): LogTrace? = if (startup != null && !enabled(LogLevel.ERROR)) null else threadTrace.get()

    fun child(parent: LogTrace? = current()): LogTrace? {
        val epoch = generation
        if (!enabled(LogLevel.ERROR) || (parent != null && parent.generation != epoch)) return null
        return LogTrace.child(parent, epoch)
    }

    fun context(trace: LogTrace? = child()): CoroutineContext =
        if (trace == null) EmptyCoroutineContext else threadTrace.asContextElement(trace)

    inline fun <T> withTrace(trace: LogTrace?, block: () -> T): T {
        val before = threadTrace.get()
        if (trace === before || (trace == null && before != null && before.generation != generation)) return block()
        try {
            threadTrace.set(trace)
            return block()
        } finally {
            if (before == null) threadTrace.remove() else threadTrace.set(before)
        }
    }

    /** The name is an application-defined event key. Dynamic data must use typed parameters only. */
    fun event(
        module: LogModule, name: String, level: LogLevel = LogLevel.INFO, value: Long? = null,
        trace: LogTrace? = null, error: Throwable? = null, elapsedMs: Long? = null,
    ) {
        submit(module, name, level, value, trace, elapsedMs) {
            if (error == null) "" else LogEntry.describe(error)
        }
    }

    fun plugin(module: LogModule, fields: PluginLogFields, level: LogLevel, elapsedMs: Long, trace: LogTrace? = null) {
        submit(module, "plugin.${fields.stage.name.lowercase()}", level, trace = trace, elapsedMs = elapsedMs,
            plugin = fields) { "" }
    }

    @Suppress("DEPRECATION")
    fun source(source: String?, phase: String, outcome: String, error: Throwable? = null) {
        if (!enabled(LogLevel.ERROR) || source?.startsWith("probe") == true) return
        val kind = if (error != null) classifyPlaybackFailure(error) else null
        val level = when (kind) {
            PlaybackFailureKind.Cancelled, PlaybackFailureKind.Unavailable -> LogLevel.INFO
            PlaybackFailureKind.Timeout -> LogLevel.WARN
            else -> if (outcome == "fail") LogLevel.ERROR else LogLevel.INFO
        }
        if (!enabled(level)) return
        val stage = LxTrace.stage(phase)
        val result = when (kind) {
            PlaybackFailureKind.Cancelled -> "cancelled"
            PlaybackFailureKind.Unavailable -> "unavailable"
            PlaybackFailureKind.Timeout -> "timeout"
            else -> when (outcome) {
                "start", "fail", "ok", "cancelled" -> outcome
                else -> "other"
            }
        }
        submit(LogModule.SOURCE, "lx.$stage.$result", level, remember = true) {
            LogEntry.bounded(buildString {
                append("source=").append(anonymousSourceLabel(source))
                append(" thread=").append(Thread.currentThread().id)
                append(" phase=").append(stage).append(" outcome=").append(result)
                if (error != null && level != LogLevel.INFO) append(' ').append(LogEntry.describe(error))
            })
        }
    }

    fun sourceStacks(reason: String) {
        submit(LogModule.QUICKJS, "lx.stacks", LogLevel.ERROR, remember = true) { LxStacks.snapshot(reason) }
    }

    fun sourceHistory(): List<LogEntry> = synchronized(gate) { queue.history() }

    /** Startup imports only numeric reason codes and pre-sanitized crash locations. */
    fun incident(name: String, timestamp: Long, code: Long, detail: String = "", level: LogLevel = LogLevel.ERROR) {
        submit(LogModule.CRASH, name, level, value = code, timestamp = timestamp) { LogEntry.safeMetadata(detail) }
    }

    private inline fun submit(
        module: LogModule, name: String, level: LogLevel,
        value: Long? = null, trace: LogTrace? = null, elapsedMs: Long? = null,
        remember: Boolean = false, timestamp: Long? = null, plugin: PluginLogFields? = null, describe: () -> String,
    ) {
        val epoch = generation
        if (!enabled(level)) return
        val inherited = trace ?: current()
        if (inherited != null && inherited.generation != epoch) return
        // Reject expensive work before stack inspection, hashing, ID allocation or serialization.
        synchronized(gate) {
            if (epoch != generation || !enabled(level) ||
                !queue.allow(settings.value, module, name, level, System.nanoTime())) return
        }
        try {
            val ids = inherited?.takeIf { it.valid() } ?: LogTrace.child(null, epoch)
            val entry = LogEntry(
                timestamp ?: System.currentTimeMillis(), module, level, LogEntry.safeKey(name), value,
                ids.traceId, ids.spanId, ids.parentId, describe(), elapsedMs, plugin,
            )
            synchronized(gate) {
                if (epoch != generation || !enabled(level)) return
                val installed = startup != null
                if (!queue.offer(entry, settings.value.bufferBytes, remember, installed)) return
                if (installed && !scheduled) {
                    scheduled = true
                    scope.launch {
                        delay(500)
                        synchronized(gate) { scheduled = false }
                        flush()
                    }
                }
            }
        } catch (_: Exception) {
            // Diagnostics must never turn a failing operation into another app error.
        }
    }

    internal fun scheduleRangeSummary(epoch: Long, windowMs: Long): Job? {
        if (!enabled() || epoch != generation) return null
        return scope.launch {
            delay(windowMs)
            HttpRangeSummary.drain(epoch)
        }
    }

    private fun flush() {
        val sink = storage ?: return
        var written = false
        val pending = synchronized(gate) { queue.size }
        repeat((pending + LogQueue.BATCH - 1) / LogQueue.BATCH) {
            val batch = synchronized(gate) { queue.take(generation) }
            try {
                sink.append(batch.entries, settings.value) { batch.epoch == generation && enabled(LogLevel.ERROR) }
                if (batch.entries.isNotEmpty()) written = true
            } catch (_: Exception) {
                synchronized(gate) { queue.discarded(batch.entries.size) }
            } finally {
                synchronized(gate) { queue.complete(batch) }
            }
        }
        if (written) updates.value++
    }

    fun setMode(mode: LogMode, minutes: Int = 0) {
        changeMode(null, mode, minutes)
    }

    private fun changeMode(expected: LogConfig?, mode: LogMode, minutes: Int) {
        synchronized(gate) {
            val old = settings.value
            if (expected != null && old != expected) return
            val next = old.change(mode, minutes, System.currentTimeMillis())
            if (old == next) return
            settings.value = next
            generation++
            queue.reset()
            if (startup != null) scope.launch {
                persist(next)
                applySettings(next)
            }
        }
        resetAdapters()
        if (mode == LogMode.OFF) NetworkEvents.clear()
    }

    fun setLimits(retentionDays: Int, diskMiB: Int, bufferKiB: Int) {
        synchronized(gate) {
            val next = settings.value.limits(retentionDays, diskMiB, bufferKiB)
            if (settings.value == next) return
            settings.value = next
            queue.trim(next.bufferBytes)
            if (startup != null) scope.launch {
                persist(next)
                applySettings(next)
                if (next.mode == LogMode.OFF) runCatching { storage?.prune(next, System.currentTimeMillis()) }
                updates.value++
            }
        }
    }

    private fun resetAdapters() {
        // Never hold the queue monitor when entering synchronized playback accounting.
        PlaybackPerformance.reset()
        PlaybackTimeline.clear()
        HttpRangeSummary.reset()
    }

    private fun applySettings(settingsToApply: LogConfig) {
        if (settings.value != settingsToApply) return
        expiry?.cancel()
        if (settingsToApply.untilMs > 0) expiry = scope.launch {
            while (settings.value == settingsToApply) {
                val remaining = settingsToApply.untilMs - System.currentTimeMillis()
                if (remaining <= 0) {
                    changeMode(settingsToApply, settingsToApply.previous, 0)
                    break
                }
                delay(remaining.coerceAtMost(60_000L))
            }
        }
        if (enabled(LogLevel.ERROR)) {
            runCatching { storage?.prune(settingsToApply, System.currentTimeMillis()) }
        }
        runCatching { monitor?.configure(scope, enabled(LogLevel.ERROR)) }
    }

    private fun SharedPreferences.readConfig(lowEndTv: Boolean = false): LogConfig {
        fun mode(key: String, fallback: LogMode): LogMode {
            val stored = getString(key, null) ?: return fallback
            return LogMode.entries.firstOrNull { it.name == stored } ?: LogMode.OFF
        }
        val mode = mode("mode", LogMode.STANDARD)
        val restore = mode("previous", LogMode.STANDARD).takeUnless { it == LogMode.DETAILED } ?: LogMode.STANDARD
        val defaultDisk = if (lowEndTv) 10 else 20
        val defaultBuffer = if (lowEndTv) 512 else 1024
        val conf = LogConfig(mode, if (mode == LogMode.DETAILED) getLong("until", 0L) else 0L, restore)
            .limits(getInt("days", 7), getInt("disk", defaultDisk), getInt("buffer", defaultBuffer))
        val now = System.currentTimeMillis()
        return if (conf.expired(now)) conf.change(restore, 0, now) else conf
    }

    private fun persist(conf: LogConfig) {
        val preferences = prefs ?: return
        runCatching {
            val edit = preferences.edit().putString("mode", conf.mode.name).putString("previous", conf.previous.name)
                .putLong("until", conf.untilMs).putInt("days", conf.retentionDays)
                .putInt("disk", conf.diskMiB).putInt("buffer", conf.bufferKiB)
            // Also applies when a detailed session expired back to OFF while the app was stopped.
            if (conf.mode == LogMode.OFF) edit.remove(ProcessDiagnostics.SINCE)
            else if (!preferences.contains(ProcessDiagnostics.SINCE)) {
                edit.putLong(ProcessDiagnostics.SINCE, System.currentTimeMillis())
            }
            edit.commit()
        }
    }

    suspend fun clear() = withContext(NonCancellable + writer) {
        synchronized(gate) {
            generation++
            clearIndex++ // Stop ongoing readers/exporters before deleting the first file.
            queue.reset()
        }
        resetAdapters()
        NetworkEvents.clear()
        try {
            try {
                monitor?.clear()
            } finally {
                storage?.clear()
            }
        } finally {
            clears.value = clearIndex
            updates.value++
        }
    }

    suspend fun usage(): LogUsage = withContext(writer) {
        val disk = storage?.snapshot()?.sumOf { it.bytes } ?: 0L
        synchronized(gate) { LogUsage(disk, queue.bytes.toLong(), queue.dropped) }
    }

    private data class Snapshot(val files: List<LogStorage.Segment>, val filter: LogFilter, val clearIndex: Long)
    private suspend fun snapshot(filter: LogFilter) = withContext(writer) {
        flush()
        val from = maxOf(filter.sinceMs, settings.value.cutoff(System.currentTimeMillis()))
        Snapshot(storage?.snapshot().orEmpty(), filter.copy(sinceMs = from), clearIndex)
    }

    /**
     * Reads recent entries for LiveLogs directly from the bounded in-memory ring buffer when warm,
     * avoiding 800ms periodic disk flushes and 128 KiB segment re-reads on low-end TV boxes.
     */
    suspend fun readLive(filter: LogFilter = LogFilter(), limit: Int = 40): List<LogEntry> {
        val count = limit.coerceIn(1, LogQueue.LIVE_WINDOW)
        val (inMemory, warm) = synchronized(gate) {
            queue.liveSnapshot(count, filter) to (queue.liveCount() >= count)
        }
        if (warm || inMemory.size >= count) return inMemory
        val disk = read(filter, count, 0)
        return if (disk.size >= inMemory.size) disk else inMemory
    }

    suspend fun read(filter: LogFilter = LogFilter(), limit: Int = 200, offset: Int = 0) = withContext(Dispatchers.IO) {
        val snap = snapshot(filter)
        val context = currentCoroutineContext()
        LogStorage.page(snap.files, snap.filter, limit, offset) {
            context.ensureActive()
            clearIndex == snap.clearIndex
        }
    }

    suspend fun export(format: LogFormat, output: OutputStream, filter: LogFilter = LogFilter()) = withContext(Dispatchers.IO) {
        val snap = snapshot(filter)
        val context = currentCoroutineContext()
        val header = if (enabled(LogLevel.ERROR)) DiagnosticEnvironment.header(format) else null
        val attachments = if (format == LogFormat.ZIP && enabled(LogLevel.ERROR)) buildZipAttachments() else emptyMap()
        LogStorage.export(snap.files, snap.filter, format, output, header, attachments) {
            context.ensureActive()
            clearIndex == snap.clearIndex
        }
    }

    private fun buildZipAttachments(): Map<String, String> = buildMap {
        put("environment.json", DiagnosticEnvironment.header(LogFormat.JSONL))
        runCatching {
            val perf = PlaybackPerformance.snapshot(android.os.SystemClock.elapsedRealtime())
            val obj = org.json.JSONObject()
                .put("items", perf.items)
                .put("loadsStarted", perf.loadsStarted)
                .put("firstAudioMs", perf.firstAudioMs ?: org.json.JSONObject.NULL)
                .put("firstAudioP50Ms", perf.firstAudioP50Ms ?: org.json.JSONObject.NULL)
                .put("firstAudioP95Ms", perf.firstAudioP95Ms ?: org.json.JSONObject.NULL)
                .put("playedMs", perf.playedMs)
                .put("rebufferCount", perf.rebufferCount)
                .put("rebufferMs", perf.rebufferMs)
                .put("networkBytes", perf.networkBytes)
                .put("cacheBytes", perf.cacheBytes)
                .put("localBytes", perf.localBytes)
            put("performance-summary.json", obj.toString(2))
        }
        runCatching {
            val netErrors = NetworkEvents.errors.value
            val net = NetworkSettings.current
            val summary = buildString {
                appendLine("http=${net.http.name} direct=${net.direct} systemDns=${net.systemDns} fakeIp=${net.fakeIp} local=${net.local} audio=${net.audio}")
                appendLine("recentErrors=${netErrors.size}")
                netErrors.take(40).forEach { err ->
                    append(err.time).append(' ').append(err.stage.name).append(' ').append(err.issue.name)
                    err.status?.let { append(" status=").append(it) }
                    appendLine()
                }
            }
            put("network-summary.txt", summary)
        }
    }
}
