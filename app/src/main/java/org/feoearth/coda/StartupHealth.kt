// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.Process
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean

internal enum class StartupExit(val failure: Boolean = false) {
    Clean, Reclaimed, Unknown, Java(true), Native(true), Anr(true), Initialization(true),
}

/**
 * One process-local startup attempt. An unfinished launch alone is never evidence of a crash.
 * Contains no exception data. Works even while diagnostics recording is off.
 */
internal class StartupHealth(private val record: ByteBuffer) {
    private val armed = AtomicBoolean(false)
    private var handler: Thread.UncaughtExceptionHandler? = null
    private var original: Thread.UncaughtExceptionHandler? = null
    var previous = StartupExit.Clean
        private set
    var failures = 0
        private set
    private var failedTrial = false
    val needsChoice get() = failures >= 2 || failedTrial

    // One optional word after the legacy journal. An explicit return from a safer mode
    // gets a single supervised attempt. Reclaim, force stop and clean exits never count.
    fun watchMode(mode: RuntimeMode) {
        if (record.capacity() < SIZE) return
        val previousMode = record.getInt(MODE) and 0xff
        val current = mode.ordinal + 1
        val trial = previousMode in (current + 1)..RuntimeMode.entries.size
        record.putInt(MODE, current or (if (trial) TRIAL else 0))
    }

    fun inspect(now: Long, history: (Int, Long) -> StartupExit) {
        val started = record.getLong(TIME)
        val status = record.getInt(STATE)
        if (now - started !in 0..RETRY_WINDOW || status == FINISHED) return
        val count = record.getInt(COUNT).coerceIn(0, 2)
        val trial = record.capacity() >= SIZE && record.getInt(MODE) and TRIAL != 0
        if (status == CHOOSING) {
            failures = count
            failedTrial = trial && count > 0
            previous = StartupExit.entries.getOrNull(record.getInt(LAST_EXIT)) ?: StartupExit.Unknown
            return
        }
        previous = when (status) {
            CRASH -> StartupExit.Java
            STARTING -> history(record.getInt(PID), started)
            else -> StartupExit.Unknown
        }
        failedTrial = trial && previous.failure
        failures = if (previous.failure) (count + 1).coerceAtMost(2) else 0
    }

    fun begin(now: Long, pid: Int, choosing: Boolean) {
        record.putLong(TIME, now).putInt(PID, pid).putInt(COUNT, failures)
            .putInt(LAST_EXIT, previous.ordinal).putInt(STATE, if (choosing) CHOOSING else STARTING)
        armed.set(!choosing)
    }

    fun installHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler() ?: return
        original = previousHandler
        val listener = Thread.UncaughtExceptionHandler { thread, error ->
            try {
                crashed()
            } finally {
                previousHandler.uncaughtException(thread, error)
            }
        }
        handler = listener
        Thread.setDefaultUncaughtExceptionHandler(listener)
    }

    fun crashed() {
        if (armed.compareAndSet(true, false)) record.putInt(STATE, CRASH)
    }

    fun finish() {
        if (!armed.compareAndSet(true, false)) return
        record.putInt(STATE, FINISHED)
        // ProcessDiagnostics may have chained us. Never remove somebody else's handler.
        if (handler != null && Thread.getDefaultUncaughtExceptionHandler() === handler) {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    companion object {
        private const val STATE = 0
        private const val COUNT = 4
        private const val TIME = 8
        private const val PID = 16
        private const val LAST_EXIT = 20
        private const val MODE = 24
        private const val SIZE = 28
        private const val TRIAL = 0x100
        private const val FINISHED = 0
        private const val STARTING = 1
        private const val CRASH = 2
        private const val CHOOSING = 3
        private const val RETRY_WINDOW = 10 * 60_000L

        fun open(app: Application): StartupHealth {
            val bytes = RandomAccessFile(File(app.noBackupFilesDir, "startup-v1"), "rw").use {
                it.channel.map(FileChannel.MapMode.READ_WRITE, 0, SIZE.toLong())
            }
            val now = System.currentTimeMillis()
            return StartupHealth(bytes).apply {
                inspect(now) { pid, started ->
                    if (Build.VERSION.SDK_INT < 30 || pid <= 0) StartupExit.Unknown
                    else runCatching {
                        val exit = app.getSystemService(ActivityManager::class.java)
                            ?.getHistoricalProcessExitReasons(app.packageName, pid, 4)
                            ?.firstOrNull { it.timestamp in started..now && it.processName == app.packageName }
                        when (exit?.reason) {
                            ApplicationExitInfo.REASON_CRASH -> StartupExit.Java
                            ApplicationExitInfo.REASON_CRASH_NATIVE -> StartupExit.Native
                            ApplicationExitInfo.REASON_ANR -> StartupExit.Anr
                            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> StartupExit.Initialization
                            ApplicationExitInfo.REASON_LOW_MEMORY -> StartupExit.Reclaimed
                            ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_EXIT_SELF -> StartupExit.Clean
                            else -> StartupExit.Unknown
                        }
                    }.getOrDefault(StartupExit.Unknown)
                }
                begin(now, Process.myPid(), needsChoice)
            }
        }
    }
}
