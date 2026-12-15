// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.IOException
import java.net.SocketTimeoutException

/** Only static, user-facing descriptions cross into the catalog, logs or WorkManager. */
internal enum class DownloadFailure(val message: String, val status: DownloadStatus = DownloadStatus.Failed) {
    NetworkPermission("音源网络权限不足，请检查网络授权", DownloadStatus.Unavailable),
    DownloadPermission("当前账号或音源未授予下载权限", DownloadStatus.Unavailable),
    Source("音源不可用或未提供完整音频", DownloadStatus.Unavailable),
    Quality("所选音质不可用，未降低音质", DownloadStatus.Unavailable),
    Storage("无法写入离线目录，请检查存储空间和权限", DownloadStatus.Paused),
    Verification("下载音频未通过完整性校验"),
    Timeout("连接或读取超时，请重试"),
    Network("网络传输失败，请检查连接后重试"),
    Scheduling("后台下载调度失败，请重试");

    companion object {
        fun from(error: Throwable): DownloadFailure = when (error) {
            is CustomSourceApprovalRequired, is CustomSourceAccessDenied -> NetworkPermission
            is DownloadNotAuthorizedException -> DownloadPermission
            is DownloadQualityUnavailable -> Quality
            is InsufficientStorageException, is java.io.FileNotFoundException, is SecurityException -> Storage
            is InvalidAudioTransfer -> Verification
            is TrackUnavailable -> Source
            is PluginFailure -> when (error.code) {
                "permission-denied", "permission" -> NetworkPermission
                "timeout" -> Timeout
                "network" -> Network
                "membership-required", "auth-required", "download-denied" -> DownloadPermission
                else -> Source
            }
            is SocketTimeoutException, is kotlinx.coroutines.TimeoutCancellationException -> Timeout
            is IOException -> if (error.message?.contains("ENOSPC") == true ||
                error.message?.contains("EROFS") == true || error.message?.contains("EACCES") == true) Storage else Network
            else -> Source
        }
    }
}
