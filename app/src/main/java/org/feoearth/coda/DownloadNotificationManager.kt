// SPDX-License-Identifier: AGPL-3.0-or-later
// Native real-time download notifications with Android 16 ProgressStyle & Live Updates fallback.
package org.feoearth.coda

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.RequiresApi
import java.util.Locale
import kotlin.math.roundToInt

internal data class DownloadNotificationSnapshot(
    val activeCount: Int,
    val queuedCount: Int,
    val pausedCount: Int,
    val waitingNetworkCount: Int,
    val waitingAccountCount: Int,
    val failedCount: Int,
    val totalCount: Int,
    val receivedBytes: Long,
    val expectedBytes: Long,
    val speedBytesPerSec: Long,
    val percent: Int,
    val indeterminate: Boolean,
    val etaSeconds: Long?,
    val primaryTitle: String,
    val ongoing: Boolean,
    val chipText: String,
) {
    val isBatch: Boolean get() = totalCount > 1
    val hasActiveOrQueued: Boolean get() = activeCount > 0 || queuedCount > 0
    val hasPausedOrWaiting: Boolean get() = pausedCount > 0 || waitingNetworkCount > 0
    val hasFailedOnly: Boolean get() = !hasActiveOrQueued && !hasPausedOrWaiting && failedCount > 0
}

internal object DownloadNotificationFormatter {
    fun summarize(tasks: List<DownloadTaskRecord>): DownloadNotificationSnapshot? {
        val pending = tasks.filter { it.status.isActiveOrPending }
        if (pending.isEmpty()) return null
        val active = pending.filter { it.status.isWorking }
        val queued = pending.filter { it.status == DownloadStatus.Queued }
        val paused = pending.filter { it.status == DownloadStatus.Paused }
        val waitingNet = pending.filter { it.status == DownloadStatus.WaitingNetwork }
        val waitingAcc = pending.filter { it.status == DownloadStatus.WaitingAccount }
        val failed = pending.filter { it.status == DownloadStatus.Failed || it.status == DownloadStatus.Unavailable }

        val progressTasks = (active + queued).ifEmpty { pending }
        val sizesKnown = progressTasks.all { it.expectedBytes > 0L }
        val received = progressTasks.sumOf { it.receivedBytes.coerceAtLeast(0L) }
        val expected = progressTasks.sumOf { it.expectedBytes.coerceAtLeast(0L) }
        val speed = active.filter { it.status == DownloadStatus.Downloading }.sumOf { it.speedBytesPerSec.coerceAtLeast(0L) }

        val (percent, indeterminate) = when {
            sizesKnown && expected > 0L -> ((received.toDouble() / expected.toDouble()) * 100.0).roundToInt().coerceIn(0, 100) to false
            active.any { it.status == DownloadStatus.Verifying } -> 99 to false
            active.isNotEmpty() || queued.isNotEmpty() -> 0 to true
            else -> 0 to false
        }

        val etaSeconds = if (sizesKnown && speed > 0L && expected > received && active.isNotEmpty()) {
            ((expected - received) / speed).coerceIn(1L, 86_400L)
        } else null

        val primaryTitle = (active.firstOrNull() ?: queued.firstOrNull() ?: pending.first()).track.title
        val ongoing = active.isNotEmpty() || queued.isNotEmpty()
        val chipText = when {
            ongoing && !indeterminate -> "$percent%"
            ongoing -> "下载中"
            waitingNet.isNotEmpty() -> "等待网络"
            paused.isNotEmpty() -> "已暂停"
            failed.isNotEmpty() -> "失败"
            else -> "下载"
        }

        return DownloadNotificationSnapshot(
            activeCount = active.size,
            queuedCount = queued.size,
            pausedCount = paused.size,
            waitingNetworkCount = waitingNet.size,
            waitingAccountCount = waitingAcc.size,
            failedCount = failed.size,
            totalCount = pending.size,
            receivedBytes = received,
            expectedBytes = expected,
            speedBytesPerSec = speed,
            percent = percent,
            indeterminate = indeterminate,
            etaSeconds = etaSeconds,
            primaryTitle = primaryTitle,
            ongoing = ongoing,
            chipText = chipText,
        )
    }

    fun formatTitle(snapshot: DownloadNotificationSnapshot): String = when {
        snapshot.hasActiveOrQueued && snapshot.isBatch -> {
            val running = snapshot.activeCount + snapshot.queuedCount
            "正在下载 $running 首歌曲（共 ${snapshot.totalCount} 项）"
        }
        snapshot.hasActiveOrQueued -> "正在下载 · ${snapshot.primaryTitle}"
        snapshot.waitingNetworkCount > 0 -> "等待可用网络（${snapshot.waitingNetworkCount} 首）"
        snapshot.pausedCount > 0 -> "下载已暂停（${snapshot.pausedCount} 首）"
        snapshot.waitingAccountCount > 0 -> "等待原账号登录（${snapshot.waitingAccountCount} 首）"
        snapshot.failedCount > 0 -> "${snapshot.failedCount} 首歌曲下载失败"
        else -> "歌曲下载"
    }

    fun formatContentText(snapshot: DownloadNotificationSnapshot): String {
        val parts = mutableListOf<String>()
        if (snapshot.hasActiveOrQueued) {
            if (!snapshot.indeterminate) parts += "${snapshot.percent}%"
            if (snapshot.speedBytesPerSec > 0L) parts += formatSpeed(snapshot.speedBytesPerSec)
            snapshot.etaSeconds?.let { parts += "剩余 ${formatEta(it)}" }
            if (snapshot.queuedCount > 0) parts += "${snapshot.queuedCount} 首排队"
            if (!snapshot.indeterminate && snapshot.expectedBytes > 0L) {
                parts += "${formatBytes(snapshot.receivedBytes)} / ${formatBytes(snapshot.expectedBytes)}"
            }
            if (parts.isEmpty()) parts += "正在获取下载地址…"
        } else if (snapshot.waitingNetworkCount > 0) {
            parts += "连接 Wi-Fi 后自动继续"
        } else if (snapshot.pausedCount > 0) {
            if (snapshot.expectedBytes > 0L) {
                parts += "已完成 ${snapshot.percent}%（${formatBytes(snapshot.receivedBytes)} / ${formatBytes(snapshot.expectedBytes)}）"
            } else {
                parts += "点击继续下载"
            }
        } else if (snapshot.failedCount > 0) {
            parts += "点击进入下载管理重试"
        }
        return parts.joinToString(" · ")
    }

    fun formatSpeed(bytesPerSec: Long): String {
        val v = bytesPerSec.coerceAtLeast(0L)
        return when {
            v >= 1_048_576L -> String.format(Locale.ROOT, "%.1f MB/s", v / 1_048_576.0)
            v >= 1024L -> String.format(Locale.ROOT, "%.0f KB/s", v / 1024.0)
            else -> "$v B/s"
        }
    }

    fun formatBytes(bytes: Long): String {
        val v = bytes.coerceAtLeast(0L)
        return when {
            v >= 1_073_741_824L -> String.format(Locale.ROOT, "%.2f GB", v / 1_073_741_824.0)
            v >= 1_048_576L -> String.format(Locale.ROOT, "%.1f MB", v / 1_048_576.0)
            v >= 1024L -> String.format(Locale.ROOT, "%.0f KB", v / 1024.0)
            else -> "$v B"
        }
    }

    fun formatEta(seconds: Long): String {
        val s = seconds.coerceAtLeast(1L)
        val hours = s / 3600L
        val mins = (s % 3600L) / 60L
        val secs = s % 60L
        return when {
            hours > 0L -> "${hours}小时${mins}分"
            mins > 0L -> "${mins}分${secs}秒"
            else -> "${secs}秒"
        }
    }
}

internal object DownloadNotificationManager {
    const val CHANNEL_ID = "coda_downloads"
    const val NOTIFICATION_ID = 0x434F4401 // Distinct from Media3 PlaybackService media notification
    const val EXTRA_OPEN_DOWNLOADS = "coda.open_downloads"
    const val EXTRA_OPEN_DOWNLOAD_TASKS = "coda.open_download_tasks"
    private const val CODA_RED_ARGB = 0xFFFA2D48.toInt()
    private const val UPDATE_THROTTLE_MS = 450L

    @Volatile private var lastPostedAtMs = 0L
    @Volatile private var lastPostedOngoing = false
    @Volatile private var completedSinceLastIdle = 0

    @Suppress("DEPRECATION")
    private fun downloadBuilder(context: Context) = if (Build.VERSION.SDK_INT >= 26) {
        Notification.Builder(context, CHANNEL_ID)
    } else Notification.Builder(context)

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "歌曲下载",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "显示后台下载进度、速率与控制操作"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (!androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        return if (Build.VERSION.SDK_INT >= 33) {
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
    }

    fun canPostLiveUpdates(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return hasNotificationPermission(context) && manager.canPostPromotedNotifications()
    }

    fun createPromotionSettingsIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < 36) return null
        return Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
    }

    fun recordTrackCompleted() {
        completedSinceLastIdle++
    }

    fun resetSessionCounter() {
        completedSinceLastIdle = 0
    }

    /**
     * Publishes or updates the unified download notification with rate-limiting.
     * Safe to call even when POST_NOTIFICATIONS is not granted (no-op without crashing).
     */
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var completion: Runnable? = null

    @Synchronized
    fun update(context: Context, tasks: List<DownloadTaskRecord>, force: Boolean = false) {
        runCatching { publish(context, tasks, force) }
            .onFailure { CodaLogger.event(LogModule.DOWNLOAD, "notification.failed", LogLevel.WARN) }
    }

    private fun publish(context: Context, tasks: List<DownloadTaskRecord>, force: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val snapshot = DownloadNotificationFormatter.summarize(tasks)
        if (snapshot == null) {
            val completed = completedSinceLastIdle
            completedSinceLastIdle = 0
            lastPostedOngoing = false
            if (completed > 0 && hasNotificationPermission(context)) {
                // Legacy WorkManager removes its foreground notification after doWork returns.
                // A separate completion id keeps the result visible across service teardown.
                manager.cancel(NOTIFICATION_ID)
                completion?.let { main.removeCallbacks(it) }
                completion = Runnable {
                    runCatching { manager.notify(NOTIFICATION_ID + 1, buildCompletionNotification(context, completed)) }
                        .onFailure { CodaLogger.event(LogModule.DOWNLOAD, "notification.complete", LogLevel.WARN) }
                }.also { main.postDelayed(it, 500L) }
            } else {
                manager.cancel(NOTIFICATION_ID)
            }
            return
        }
        completion?.let { main.removeCallbacks(it) }
        completion = null
        val now = SystemClock.elapsedRealtime()
        if (!force && snapshot.ongoing == lastPostedOngoing && now - lastPostedAtMs < UPDATE_THROTTLE_MS) {
            return
        }
        if (!hasNotificationPermission(context)) return
        ensureChannel(context)
        val notification = buildProgressNotification(context, snapshot)
        runCatching {
            manager.notify(NOTIFICATION_ID, notification)
            lastPostedAtMs = now
            lastPostedOngoing = snapshot.ongoing
        }.onFailure { CodaLogger.event(LogModule.DOWNLOAD, "notification.update", LogLevel.WARN) }
    }

    fun dismiss(context: Context) {
        completedSinceLastIdle = 0
        lastPostedOngoing = false
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    /**
     * Builds the native notification used by `notify()`, WorkManager `ForegroundInfo`,
     * and Android 14+ UIDT `JobService.setNotification()`.
     */
    fun buildProgressNotification(context: Context, snapshot: DownloadNotificationSnapshot): Notification {
        ensureChannel(context)
        val title = DownloadNotificationFormatter.formatTitle(snapshot)
        val content = DownloadNotificationFormatter.formatContentText(snapshot)
        val builder = downloadBuilder(context)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(content)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(snapshot.ongoing)
            .setAutoCancel(!snapshot.ongoing)
            .setContentIntent(openDownloadsIntent(context, showTasks = true))

        if (!snapshot.hasActiveOrQueued) {
            builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
        }

        if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                applyAndroid16ProgressStyle(builder, snapshot, allowLiveUpdates = canPostLiveUpdates(context))
            }.onFailure { builder.setProgress(100, snapshot.percent, snapshot.indeterminate) }
        } else {
            if (snapshot.hasActiveOrQueued || snapshot.expectedBytes > 0L) {
                builder.setProgress(100, snapshot.percent, snapshot.indeterminate)
            }
        }

        // Interactive actions matching current aggregate task state
        when {
            snapshot.hasActiveOrQueued -> {
                builder.addAction(
                    action(
                        context,
                        if (snapshot.isBatch) "全部暂停" else "暂停",
                        DownloadNotificationReceiver.ACTION_PAUSE_ALL,
                        1,
                    )
                )
                builder.addAction(
                    action(
                        context,
                        if (snapshot.isBatch) "全部取消" else "取消",
                        DownloadNotificationReceiver.ACTION_CANCEL_ALL,
                        2,
                    )
                )
            }
            snapshot.hasPausedOrWaiting -> {
                builder.addAction(
                    action(
                        context,
                        if (snapshot.isBatch) "全部继续" else "继续",
                        DownloadNotificationReceiver.ACTION_RESUME_ALL,
                        3,
                    )
                )
                builder.addAction(
                    action(
                        context,
                        if (snapshot.isBatch) "全部取消" else "取消",
                        DownloadNotificationReceiver.ACTION_CANCEL_ALL,
                        4,
                    )
                )
            }
            snapshot.hasFailedOnly -> {
                builder.addAction(action(context, "重试失败", DownloadNotificationReceiver.ACTION_RETRY_FAILED, 5))
                builder.addAction(action(context, "清除", DownloadNotificationReceiver.ACTION_CANCEL_ALL, 6))
            }
        }

        return builder.build()
    }

    fun buildBootstrapNotification(context: Context, taskCount: Int = 1): Notification {
        val placeholder = DownloadNotificationSnapshot(
            activeCount = taskCount.coerceAtLeast(1),
            queuedCount = 0,
            pausedCount = 0,
            waitingNetworkCount = 0,
            waitingAccountCount = 0,
            failedCount = 0,
            totalCount = taskCount.coerceAtLeast(1),
            receivedBytes = 0L,
            expectedBytes = 0L,
            speedBytesPerSec = 0L,
            percent = 0,
            indeterminate = true,
            etaSeconds = null,
            primaryTitle = "准备下载",
            ongoing = true,
            chipText = "下载中",
        )
        return buildProgressNotification(context, placeholder)
    }

    fun buildUidtBootstrapNotification(context: Context): Notification {
        ensureChannel(context)
        return downloadBuilder(context)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("准备下载歌曲")
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, 0, true)
            .setContentIntent(openDownloadsIntent(context, showTasks = true))
            .build()
    }

    private fun buildCompletionNotification(context: Context, completedCount: Int): Notification {
        ensureChannel(context)
        return downloadBuilder(context)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("下载完成")
            .setContentText("已完成 $completedCount 首歌曲离线下载")
            .setAutoCancel(true)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(openDownloadsIntent(context, showTasks = false))
            .build()
    }

    @RequiresApi(36)
    private fun applyAndroid16ProgressStyle(
        builder: Notification.Builder,
        snapshot: DownloadNotificationSnapshot,
        allowLiveUpdates: Boolean,
    ) {
        val style = Notification.ProgressStyle()
            .setStyledByProgress(true)
        if (snapshot.indeterminate) {
            style.setProgressIndeterminate(true)
        } else {
            style.setProgress(snapshot.percent.coerceIn(0, 100))
                .addProgressSegment(Notification.ProgressStyle.Segment(100).setColor(CODA_RED_ARGB))
        }
        builder.setStyle(style)
        if (allowLiveUpdates && snapshot.ongoing) {
            builder.addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
            builder.setShortCriticalText(snapshot.chipText)
        }
    }

    private fun openDownloadsIntent(context: Context, showTasks: Boolean): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_DOWNLOADS, true)
            putExtra(EXTRA_OPEN_DOWNLOAD_TASKS, showTasks)
        }
        return PendingIntent.getActivity(
            context,
            if (showTasks) 0x434F else 0x4350,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun action(context: Context, label: String, actionName: String, requestCode: Int): Notification.Action {
        val intent = Intent(context, DownloadNotificationReceiver::class.java).apply {
            action = actionName
        }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(null, label, pi).build()
    }
}
