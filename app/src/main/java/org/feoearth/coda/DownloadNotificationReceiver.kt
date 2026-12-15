// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class DownloadNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!RuntimeSafety.mode.extensions) return
        val action = intent?.action ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val manager = DownloadManager.obtain(context.applicationContext)
                manager.awaitInitialized()
                when (action) {
                    ACTION_PAUSE_ALL -> manager.pauseAll()
                    ACTION_RESUME_ALL -> manager.resumeAll(userInitiated = true)
                    ACTION_CANCEL_ALL -> manager.cancelAll()
                    ACTION_RETRY_FAILED -> manager.retryAllFailed(userInitiated = true)
                }
            } catch (_: Exception) {
                CodaLogger.event(LogModule.DOWNLOAD, "notification.action", LogLevel.ERROR)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_PAUSE_ALL = "org.feoearth.coda.download.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "org.feoearth.coda.download.RESUME_ALL"
        const val ACTION_CANCEL_ALL = "org.feoearth.coda.download.CANCEL_ALL"
        const val ACTION_RETRY_FAILED = "org.feoearth.coda.download.RETRY_FAILED"
    }
}
