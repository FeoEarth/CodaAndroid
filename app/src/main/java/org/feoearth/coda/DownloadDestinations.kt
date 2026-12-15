// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

internal data class DownloadLocation(val id: String, val folderName: String = "") {
    val privateOnly get() = id.isEmpty()
    val systemMusic get() = id == "music"
    val tree get() = id.takeIf { it.startsWith("content://") }?.let(Uri::parse)
}

internal class DownloadDestinations private constructor(private val app: Context) {
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences("download-exports", Context.MODE_PRIVATE)
    private val locationState = MutableStateFlow(
        DownloadLocation(prefs.getString("location", "").orEmpty(), prefs.getString("name", "").orEmpty())
    )
    private val optionState = MutableStateFlow(ExportOptions(
        title = prefs.getBoolean("title", true),
        artist = prefs.getBoolean("artist", true),
        album = prefs.getBoolean("album", false),
        artwork = prefs.getBoolean("artwork", false),
        lyrics = prefs.getBoolean("lyrics", false),
    ))
    private val statusState = MutableStateFlow(prefs.getString("status", null))
    val location = locationState.asStateFlow()
    val options = optionState.asStateFlow()
    val status = statusState.asStateFlow()
    private val io = Dispatchers.IO.limitedParallelism(1)

    fun configure(transform: (ExportOptions) -> ExportOptions) {
        val next = transform(options.value)
        prefs.edit().putBoolean("title", next.title).putBoolean("artist", next.artist)
            .putBoolean("album", next.album).putBoolean("artwork", next.artwork)
            .putBoolean("lyrics", next.lyrics).apply()
        optionState.value = next
    }

    private fun report(message: String?) {
        statusState.value = message
        prefs.edit().putString("status", message).apply()
    }

    private fun release(tree: Uri) {
        // Grants belong to the whole app. Local music, lyric matching and sync may share this tree.
        runCatching {
            val path = tree.toString()
            val common = app.getSharedPreferences("coda", Context.MODE_PRIVATE)
            if (common.getString("sync-directory", null) == path) return
            val read = common.getString("lyric-sidecar-folder", null) == path ||
                path in app.getSharedPreferences("local-sources", Context.MODE_PRIVATE).getStringSet("trees", null).orEmpty()
            resolver.releasePersistableUriPermission(tree, if (read) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else grants)
        }
    }

    suspend fun select(request: DownloadLocation) = withContext(io) {
        val old = location.value
        try {
            val next = when {
                request.privateOnly || (request.systemMusic && Build.VERSION.SDK_INT >= 29) -> request
                else -> {
                    val tree = request.tree ?: throw SecurityException()
                    resolver.takePersistableUriPermission(tree, grants)
                    request.copy(folderName = TreeExportFolder(resolver, tree).validate())
                }
            }
            prefs.edit().putString("location", next.id).putString("name", next.folderName).apply()
            locationState.value = next
            if (next.id != old.id) old.tree?.let(::release)
            report(null)
        } catch (failure: Exception) {
            if (request.id != old.id) request.tree?.let(::release)
            report("未更改位置。已选目录不可用，请确认读写权限与存储卡状态。")
        }
    }

    suspend fun publish(record: OfflineAudioRecord) {
        val target = location.value
        if (!record.exportable || target.privateOnly) return
        withContext(io) {
            if (location.value != target) return@withContext
            try {
                copy(record, target, options.value)
            } catch (failure: Exception) {
                report(errorMessage(failure))
            }
        }
    }

    suspend fun copyExisting(records: List<OfflineAudioRecord>) {
        val target = location.value
        if (target.privateOnly) return
        val config = options.value
        var added = 0
        var existing = 0
        var skipped = 0
        var failed = 0
        var reason: String? = null
        for (record in records) {
            if (target != location.value) return
            if (!record.exportable) {
                skipped++
                continue
            }
            withContext(io) {
                if (target != location.value) return@withContext
                try {
                    if (copy(record, target, config)) added++ else existing++
                } catch (failure: Exception) {
                    failed++
                    reason = errorMessage(failure)
                }
            }
            if (reason == SPACE || reason == PERMISSION) break
        }
        if (target == location.value) {
            val pending = records.size - added - existing - skipped - failed
            report("已新增或补全 $added 首，已有 $existing 首，跳过 $skipped 首" +
                if (failed > 0) "，失败 $failed 首，未处理 $pending 首。$reason" else "。")
        }
    }

    private fun copy(record: OfflineAudioRecord, target: DownloadLocation, config: ExportOptions): Boolean {
        val store = OfflineStore.obtain(app)
        val lease = store.acquireLease(record.scope, record.trackId, markPlayed = false) ?: throw FileNotFoundException()
        try {
            val current = lease.record
            if (!current.exportable || current.assetId != record.assetId) throw FileNotFoundException()
            val folder = when {
                target.systemMusic && Build.VERSION.SDK_INT >= 29 -> MusicExportFolder(resolver)
                else -> TreeExportFolder(resolver, target.tree ?: throw SecurityException()).also { it.validate() }
            }
            val refs = ExportReferences(File(app.noBackupFilesDir, "export-receipts"), target.id, current.assetId)
            val export = AudioExport(folder, refs)
            val audio = ExportContent.fromFile(lease.file, audio = true) ?: throw UnsupportedOperationException()
            if (audio.format.extension == "m4a") verifyClearAudio(lease.file)
            val name = export.save("audio", config.baseName(current.track), audio)
            val metadata = OfflineMetadataStore.obtain(app)
            if (config.artwork) {
                metadata.artworkFile(current.track.artwork)?.let { ExportContent.fromFile(it, audio = false) }
                    ?.let { export.save("cover", name, it) }
            }
            if (config.lyrics) {
                metadata.peekLyrics(current.trackId)
                    ?.takeIf { !it.outdated && LyricRecording.offline(current).accepts(it) }
                    ?.let { ExportContent.lyrics(it.document) }
                    ?.let { export.save("lyrics", name, it) }
            }
            return export.added
        } finally {
            store.releaseLease(lease.token)
        }
    }

    // MP4 file signatures alone cannot distinguish protected media or video from plain audio.
    private fun verifyClearAudio(file: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            if (extractor.drmInitData != null) throw UnsupportedOperationException()
            val tracks = (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty() }
            if (tracks.none { it.startsWith("audio/") } || tracks.any { it.startsWith("video/") }) {
                throw UnsupportedOperationException()
            }
        } finally {
            extractor.release()
        }
    }

    private fun errorMessage(error: Exception): String {
        if (error is CancellationException) throw error
        CodaLogger.event(LogModule.DOWNLOAD, "export.failed", LogLevel.WARN)
        return when {
            generateSequence<Throwable>(error) { it.cause }.take(8).any {
                (it is ErrnoException && it.errno == OsConstants.ENOSPC) || it.message?.contains("ENOSPC") == true
            } -> SPACE
            error is SecurityException -> PERMISSION
            error is UnsupportedOperationException -> "不支持此格式或目录，请尝试其他位置。"
            else -> "副本保存失败，请检查原文件、目录、存储卡及剩余空间后重试。"
        }
    }

    companion object {
        private const val SPACE = "存储空间不足，请释放空间后重试。"
        private const val PERMISSION = "目录授权失效或不可写，请重新选择文件夹。"
        private const val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        private var instance: DownloadDestinations? = null

        @Synchronized
        fun obtain(context: Context): DownloadDestinations =
            instance ?: DownloadDestinations(context.applicationContext).also { instance = it }
    }
}
