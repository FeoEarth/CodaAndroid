// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.SharedPreferences
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Process-local and best effort. The terminal path touches pre-mapped memory only, never queues
 * blocking disk work or waits for a coroutine. The platform (or earlier installed) handler still
 * receives the original thread and exception. Android 11+ supplies authoritative exit reasons.
 */
internal class ProcessDiagnostics(
    private val app: Application,
    private val prefs: SharedPreferences,
    private val storage: LogStorage,
) {
    private var handler: CrashHandler? = null
    private var watch: Job? = null
    private var running = false

    fun configure(scope: CoroutineScope, active: Boolean) {
        if (active == running) return
        running = active
        if (!active) {
            watch?.cancel()
            watch = null
            val installed = handler
            if (installed != null && Thread.getDefaultUncaughtExceptionHandler() === installed) {
                Thread.setDefaultUncaughtExceptionHandler(installed.previous)
            }
            installed?.enabled = false
            handler = null
            return
        }
        val now = System.currentTimeMillis()
        // The first opt-in and a restart following OFF must never import exits from a disabled period.
        val since = maxOf(prefs.getLong(SINCE, now), CodaLogger.config.value.cutoff(now))
        val upgrade = Build.VERSION.SDK_INT >= 31 && prefs.contains(SINCE) && !prefs.getBoolean(TRACE_VERSION, false)
        prefs.edit().putLong(SINCE, now).putBoolean(TRACE_VERSION, true).commit()
        if (!CodaLogger.enabled(LogLevel.ERROR)) return
        val javaCrash = runCatching {
            val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return@runCatching null
            val marker = CrashMarker.open(File(app.noBackupFilesDir, "diagnostics-crash"))
            val stamp = marker.consume(since, now)
            handler = CrashHandler(previous, marker).also { Thread.setDefaultUncaughtExceptionHandler(it) }
            stamp
        }.getOrNull()
        if (Build.VERSION.SDK_INT >= 30 && since < now && CodaLogger.enabled(LogLevel.ERROR)) {
            runCatching { readExits(since, now, javaCrash, upgrade) }
        }
        watch = scope.launch {
            // Only an observed, foreground main-loop stall. Never label it a confirmed ANR.
            val main = runCatching { Handler(Looper.getMainLooper()) }.getOrNull() ?: return@launch
            while (isActive) {
                delay(5_000)
                if (!CodaLogger.enabled(LogLevel.ERROR)) continue
                try {
                    val state = ActivityManager.RunningAppProcessInfo()
                    ActivityManager.getMyMemoryState(state)
                    if (state.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) continue
                    val epoch = CodaLogger.generation
                    val received = AtomicBoolean(false)
                    val started = SystemClock.uptimeMillis()
                    if (!main.post { if (epoch == CodaLogger.generation) received.set(true) }) continue
                    delay(5_200)
                    if (!received.get() && epoch == CodaLogger.generation && CodaLogger.enabled(LogLevel.ERROR) &&
                        !Debug.isDebuggerConnected() && SystemClock.uptimeMillis() - started >= 5_000L) {
                        val frames = buildString { with(LogEntry) { frames(main.looper.thread.stackTrace) } }
                        if (epoch == CodaLogger.generation) CodaLogger.incident(
                            "main.stall.suspected", System.currentTimeMillis(), SystemClock.uptimeMillis() - started,
                            LogEntry.bounded(frames),
                        )
                        while (!received.get() && isActive && epoch == CodaLogger.generation) delay(5_000)
                    }
                } catch (_: Exception) {
                    // Process information and main-loop observation are optional on vendor runtimes.
                }
            }
        }
    }

    fun clear() {
        handler?.marker?.clear()
        if (running) prefs.edit().putLong(SINCE, System.currentTimeMillis()).commit()
        else File(app.noBackupFilesDir, "diagnostics-crash").delete()
    }

    @RequiresApi(30)
    private fun readExits(since: Long, now: Long, javaCrash: Long?, upgrade: Boolean) {
        val manager = app.getSystemService(ActivityManager::class.java) ?: return
        val epoch = CodaLogger.generation
        fun active() = epoch == CodaLogger.generation && CodaLogger.enabled(LogLevel.ERROR)
        val exits = manager.getHistoricalProcessExitReasons(app.packageName, 0, 16)
        // On an upgrade, Android may still have a trace for a previously logged exit.
        // Only enrich exact old status-only records. Never import exits from OFF periods
        // or resurrect cleared records. Limit this one-time lookup to 1 MiB.
        val cutoff = CodaLogger.config.value.cutoff(now)
        val older = if (upgrade && exits.any { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE &&
                it.timestamp in cutoff until since }) {
            LogStorage.page(storage.snapshot().takeLast(8), LogFilter(module = LogModule.CRASH,
                level = LogLevel.ERROR, sinceMs = cutoff, untilMs = since - 1), 64, 0, ::active)
        } else emptyList()
        for (exit in exits.asReversed()) {
            if (!active()) return
            val at = exit.timestamp
            if (at >= now || at < cutoff) continue
            val supplement = at < since
            if (supplement && exit.reason != ApplicationExitInfo.REASON_CRASH_NATIVE) continue
            val process = NativeExitSummary.process(app.packageName, exit.processName)
            val isolated = process == "Plugins" || process == "Lx"
            if (supplement && older.none { it.legacyNative(at, exit.status, isolated) }) continue
            val event = when (exit.reason) {
                ApplicationExitInfo.REASON_CRASH -> {
                    if (process == "Main" && javaCrash != null && abs(at - javaCrash) <= 15_000L) continue
                    "exit.java"
                }
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "exit.native"
                ApplicationExitInfo.REASON_ANR -> "exit.anr"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "exit.low_memory"
                ApplicationExitInfo.REASON_SIGNALED -> "exit.signal"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "exit.initialization"
                else -> "exit.process"
            }
            val trace = when {
                event != "exit.native" -> ""
                Build.VERSION.SDK_INT < 31 -> " tombstone=Unsupported"
                else -> " " + NativeExitSummary.read(exit.pid, exit.status) { exit.traceInputStream }
            }
            if (!active()) return
            val name = if (supplement) "native.supplement" else event
            CodaLogger.incident(
                if (isolated) "isolated.$name" else name, at, exit.reason.toLong(),
                "status=${exit.status} process=$process$trace",
                if (event == "exit.process") LogLevel.INFO else LogLevel.ERROR,
            )
        }
    }

    companion object {
        const val SINCE = "exit-since"
        private const val TRACE_VERSION = "exit-native-summary-v1"
    }
}

internal fun LogEntry.legacyNative(at: Long, status: Int, isolated: Boolean) =
    atMs == at && module == LogModule.CRASH && level == LogLevel.ERROR && value == 5L &&
        name == (if (isolated) "isolated.exit.native" else "exit.native") && detail == "status=$status"

internal class CrashHandler(
    val previous: Thread.UncaughtExceptionHandler,
    val marker: CrashMarker,
) : Thread.UncaughtExceptionHandler {
    @Volatile var enabled = true
    override fun uncaughtException(thread: Thread, problem: Throwable) {
        try {
            if (enabled && CodaLogger.enabled(LogLevel.ERROR)) marker.write(problem)
        } catch (_: Throwable) {
            // Even a second OOM cannot prevent forwarding the initial failure.
        } finally {
            previous.uncaughtException(thread, problem)
        }
    }
}

/** Fixed-width integrity marker is committed last. No allocations on the OOM path. */
internal class CrashMarker(private val page: ByteBuffer) {
    private val writing = AtomicBoolean(false)

    fun write(problem: Throwable) {
        if (!writing.compareAndSet(false, true)) return
        val oom = problem is OutOfMemoryError
        page.putInt(0, 0)
        page.putLong(4, System.currentTimeMillis())
        page.putInt(12, if (oom) 1 else 0)
        page.putInt(16, 0)
        page.putInt(0, SIGNATURE)
        if (oom) return
        val text = LogEntry.describe(problem).toByteArray(Charsets.US_ASCII)
        page.position(20)
        page.put(text)
        page.putInt(16, text.size)
    }

    fun consume(since: Long, now: Long): Long? {
        if (page.getInt(0) != SIGNATURE) return null
        try {
            val at = page.getLong(4)
            if (at !in since..now) return null
            val size = page.getInt(16)
            if (size !in 0..LogEntry.MAX_DETAIL) return null
            val detail = ByteArray(size)
            page.position(20)
            page.get(detail)
            CodaLogger.incident(
                if (page.getInt(12) == 1) "uncaught.oom" else "uncaught.java",
                at, 0, String(detail, Charsets.US_ASCII),
            )
            return at
        } finally {
            clear()
        }
    }

    fun clear() {
        page.position(0)
        page.put(ByteArray(page.capacity()))
        writing.set(false)
    }

    companion object {
        private const val SIGNATURE = 0x434f4441
        fun open(file: File): CrashMarker = RandomAccessFile(file, "rw").use { data ->
            data.setLength(LogStorage.CRASH_RESERVED)
            val page = data.channel.map(FileChannel.MapMode.READ_WRITE, 0L, LogStorage.CRASH_RESERVED)
            CrashMarker(page.load())
        }
    }
}
