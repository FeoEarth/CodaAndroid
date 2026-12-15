// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.UUID

internal val Context.localMusic get() = (applicationContext as CodaApplication).music

internal data class AudioSources(val automatic: Boolean = false, val folders: List<String> = emptyList())
internal data class ScanStatus(val busy: Boolean = false, val count: Int = 0, val message: String? = null)

/** Shared by UI, provider and playback service. No activity, player or account is retained. */
internal class LocalMusicRepository(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs by lazy { context.getSharedPreferences("local-sources", Context.MODE_PRIVATE) }
    private val resolver get() = context.contentResolver
    private val database by lazy { LocalMusicIndex(context) }
    val index get() = database.open()
    private val writer = Mutex()
    private val updates = MutableStateFlow(0L)
    val revision = updates.asStateFlow()
    private val locations = MutableStateFlow(AudioSources())
    val sources = locations.asStateFlow()
    private val progress = MutableStateFlow(ScanStatus())
    val status = progress.asStateFlow()
    @Volatile private var running: Job? = null
    private var debounce: Job? = null
    private var observing = false
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) = scheduleDeviceScan()
    }

    fun start() {
        scope.launch {
            writer.withLock {
                locations.value = AudioSources(prefs.getBoolean("automatic", false),
                    prefs.getStringSet("trees", emptySet()).orEmpty().sorted())
                if (locations.value.automatic) scheduleDeviceScan()
            }
        }
    }

    @Synchronized private fun scheduleDeviceScan() {
        if (!RuntimeSafety.mode.extensions) return
        debounce?.cancel()
        debounce = scope.launch {
            delay(1800)
            if (locations.value.automatic) operation { if (locations.value.automatic) scanDevice() else null }
        }
    }

    private fun operation(work: suspend () -> String?) {
        scope.launch(CodaLogger.context()) {
            writer.withLock {
                running = currentCoroutineContext().job
                progress.value = ScanStatus(busy = true)
                try {
                    val started = if (CodaLogger.enabled()) System.nanoTime() else 0L
                    progress.value = ScanStatus(message = work())
                    if (started != 0L && CodaLogger.enabled()) {
                        CodaLogger.event(LogModule.LIBRARY, "library.update",
                            elapsedMs = (System.nanoTime() - started) / 1_000_000)
                    }
                } catch (cancelled: CancellationException) {
                    progress.value = ScanStatus(message = "已停止扫描")
                    throw cancelled
                } catch (error: SecurityException) {
                    CodaLogger.event(LogModule.LIBRARY, "library.update", LogLevel.ERROR, error = error)
                    progress.value = ScanStatus(message = "缺少读取权限，请重新授权")
                } catch (error: IllegalArgumentException) {
                    CodaLogger.event(LogModule.LIBRARY, "library.update", LogLevel.ERROR, error = error)
                    progress.value = ScanStatus(message = "文件、标签或歌单无效，或已关联其他文件")
                } catch (error: Exception) {
                    CodaLogger.event(LogModule.LIBRARY, "library.update", LogLevel.ERROR, error = error)
                    progress.value = ScanStatus(message = "操作未完成，请检查文件及访问权限")
                } finally {
                    running = null
                    updates.update { it + 1 }
                }
            }
        }
    }

    fun cancel() { running?.cancel() }
    fun notice(message: String) { if (!progress.value.busy) progress.value = ScanStatus(message = message) }

    fun change(block: LocalMusicIndex.() -> Unit) = operation {
        index.block()
        "已保存到本地曲库"
    }

    /** Unlike scan operations, the sheet awaits the committed result of this particular request. */
    suspend fun editPlaylistTarget(id: String, edit: LocalPlaylistEdit) = withContext(Dispatchers.IO) {
        writer.withLock {
            try {
                index.editPlaylistTarget(id, edit)
                CodaLogger.event(LogModule.LIBRARY, "local.playlist.update")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                CodaLogger.event(LogModule.LIBRARY, "local.playlist.update", LogLevel.ERROR)
                throw error
            } finally {
                updates.update { it + 1 }
            }
        }
    }

    fun resolve(tracks: List<Track>): List<Track> {
        if (tracks.none { it.localUri != null }) return tracks
        return try { index.resolve(tracks) } catch (_: Exception) { tracks }
    }

    private fun scanner() = LocalMusicScanner(context, index, { count -> progress.value = ScanStatus(true, count) })

    fun importAudio(uris: List<Uri>, repair: String? = null) {
        if (uris.isEmpty()) return
        operation { scanner().manual(uris, repair).message() }
    }

    private fun folders(next: Set<String>) {
        prefs.edit { putStringSet("trees", next) }
        locations.value = locations.value.copy(folders = next.sorted())
    }

    fun addTree(uri: Uri) = operation {
        require(DocumentsContract.isTreeUri(uri))
        scanner().grant(uri)
        folders(locations.value.folders.toSet() + uri.toString())
        scanTree(uri)
    }

    fun disconnectTree(path: String) = operation {
        require(path in locations.value.folders)
        folders(locations.value.folders.toSet() - path)
        index.revoke(path)
        val lyricTree = context.getSharedPreferences("coda", Context.MODE_PRIVATE).getString("lyric-sidecar-folder", null)
        if (path != lyricTree) runCatching {
            resolver.releasePersistableUriPermission(path.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        "已停止扫描此文件夹，原文件未变动"
    }

    fun automatic(enabled: Boolean) = operation {
        if (enabled && !context.canScanAudio()) throw SecurityException()
        prefs.edit { putBoolean("automatic", enabled) }
        locations.value = locations.value.copy(automatic = enabled)
        if (enabled) scanDevice() else {
            stopObserving()
            index.revoke(DEVICE_AUDIO)
            "已停用设备音乐扫描"
        }
    }

    private fun stopObserving() {
        if (observing) resolver.unregisterContentObserver(observer)
        observing = false
    }

    private suspend fun scanDevice(): String = try {
        CodaLogger.event(LogModule.LIBRARY, "device.scan")
        if (!context.canScanAudio()) throw SecurityException()
        if (!observing) {
            resolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer)
            observing = true
        }
        scanner().device().message()
    } catch (_: SecurityException) {
        stopObserving()
        index.revoke(DEVICE_AUDIO)
        "设备音乐权限已失效，请重新授权"
    }

    private suspend fun scanTree(uri: Uri): String = try {
        CodaLogger.event(LogModule.LIBRARY, "folder.scan")
        scanner().tree(uri).message()
    } catch (_: SecurityException) {
        index.revoke(uri.toString())
        "文件夹授权已失效，请重新选择文件夹"
    }

    fun verifyAccess() {
        scope.launch {
            writer.withLock {
                val sources = locations.value
                if (sources.folders.isEmpty() && !sources.automatic) return@withLock
                val granted = resolver.persistedUriPermissions.filter { it.isReadPermission }.mapTo(hashSetOf()) { it.uri.toString() }
                val lost = sources.folders.filterNot { it in granted }.toMutableList()
                if (sources.automatic && !context.canScanAudio()) {
                    stopObserving()
                    lost += DEVICE_AUDIO
                }
                if (lost.isNotEmpty()) {
                    try {
                        lost.forEach(index::revoke)
                        notice("部分来源的读取权限已失效，请重新授权")
                        updates.update { it + 1 }
                    } catch (_: Exception) { notice("无法检查音乐来源") }
                }
            }
        }
    }

    fun rescan() = operation {
        val reports = mutableListOf<String>()
        if (index.manualDocuments().isNotEmpty()) {
            try { reports += scanner().manual(null).message() }
            catch (_: IOException) { reports += "文件读取不完整，已保留上次索引" }
        }
        for (tree in locations.value.folders) {
            try { reports += scanTree(tree.toUri()) }
            catch (_: IOException) { reports += "文件夹读取不完整，已保留上次索引" }
        }
        if (locations.value.automatic) reports += scanDevice()
        reports.joinToString("\n").ifEmpty { "请先添加音乐来源" }
    }

    fun importList(uri: Uri) = operation {
        require(uri.scheme == "content")
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
        val text = resolver.openInputStream(uri)?.use(LocalPlaylists::read) ?: throw IOException()
        when (name.substringAfterLast('.').lowercase()) {
            "cue" -> LocalPlaylists.importCue(index, text)
            "m3u", "m3u8" -> LocalPlaylists.importM3u(index, text, name.substringBeforeLast('.'))
            else -> throw IllegalArgumentException()
        }.message()
    }

    fun exportList(pid: String, uri: Uri) = operation {
        require(uri.scheme == "content")
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
        require(name.substringAfterLast('.').lowercase() in setOf("m3u", "m3u8"))
        require(index.readableDatabase.value("SELECT fid FROM links WHERE uri=?", uri.toString()) == null)
        val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException()
        stream.bufferedWriter(Charsets.UTF_8).use { LocalPlaylists.export(index, pid, it) }
        "歌单已导出"
    }

    fun cover(id: String, uri: Uri?) = operation {
        val dir = File(context.filesDir, "local-art")
        val key = uri?.let {
            require(it.scheme == "content")
            val bytes = resolver.openInputStream(it)?.use { input ->
                readLyricBytes(input, LocalArtworkProvider.MAX_ART_BYTES)
            } ?: throw IOException()
            dir.mkdirs()
            UUID.randomUUID().toString().also { key ->
                val file = File(dir, "$key.jpg")
                try { file.outputStream().use { out -> LocalArtworkProvider.thumbnail(bytes, out) } }
                catch (error: Exception) { file.delete(); throw error }
            }
        }
        index.setCover(id, key)?.let { File(dir, "$it.jpg").delete() }
        "曲库封面已更新"
    }
}
