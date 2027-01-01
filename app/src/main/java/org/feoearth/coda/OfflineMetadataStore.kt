// SPDX-License-Identifier: AGPL-3.0-or-later
// Independent offline metadata (artwork + full lyrics) isolated from evictable caches.
package org.feoearth.coda

import android.content.Context
import coil3.annotation.ExperimentalCoilApi
import coil3.imageLoader
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class OfflineMetadataStore internal constructor(
    internal val rootDir: File,
    http: OkHttpClient? = null,
    private val artworkIndexExecutor: Executor = ARTWORK_INDEX_EXECUTOR,
    private val artworkDirectoryLister: (File) -> Array<String>? = { it.list() },
) {
    private val httpClient: OkHttpClient by lazy { http ?: defaultHttpClient() }
    private val lyricsDir = File(rootDir, "lyrics")
    private val artworkDir = File(rootDir, "artwork")
    private val presentArtworkNames: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private data class LyricStatusCacheEntry(
        val length: Long,
        val lastModified: Long,
        val recordingId: String,
        val complete: Boolean,
        val validUntilMs: Long,
    )
    private val lyricStatusCache = ConcurrentHashMap<String, LyricStatusCacheEntry>()
    @Volatile private var artworkIndexReady = false
    @Volatile private var artworkIndexLoading = false
    private val artworkIndexLock = Any()
    @Volatile private var bytesSnapshot: Long? = null
    @Volatile private var bytesSnapshotAt = 0L

    private fun ensureArtworkIndex() {
        if (artworkIndexReady || artworkIndexLoading) return
        synchronized(artworkIndexLock) {
            if (artworkIndexReady || artworkIndexLoading) return
            artworkIndexLoading = true
            try {
                artworkIndexExecutor.execute {
                    try {
                        synchronized(artworkIndexLock) {
                            runCatching { artworkDirectoryLister(artworkDir) }.getOrNull()?.forEach { name ->
                                if (name.startsWith("art-") && name.endsWith(".img")) {
                                    presentArtworkNames.add(name)
                                }
                            }
                            artworkIndexReady = true
                        }
                    } finally {
                        artworkIndexLoading = false
                    }
                }
            } catch (_: RuntimeException) {
                artworkIndexLoading = false
            }
        }
    }

    @Synchronized
    fun saveLyrics(trackId: String, selection: LyricSelection) {
        if (selection.outdated || !selection.document.hasContent) return
        lyricsDir.mkdirs()
        val file = lyricsFile(trackId)
        val payload = LyricCodec.encodeSelection(selection).put("savedAt", System.currentTimeMillis())
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_LYRIC_BYTES) throw IOException("离线歌词过大")
        writeAtomic(file, bytes)
        lyricStatusCache.remove(trackId)
        invalidateBytesSnapshot()
    }

    fun readLyrics(trackId: String): LyricSelection? = lyrics(trackId, repair = true)
    fun peekLyrics(trackId: String): LyricSelection? = lyrics(trackId, repair = false)

    @Synchronized
    private fun lyrics(trackId: String, repair: Boolean): LyricSelection? {
        val file = lyricsFile(trackId)
        if (!file.isFile) {
            lyricStatusCache.remove(trackId)
            return null
        }
        if (file.length() !in 1..MAX_LYRIC_BYTES) {
            if (repair && file.delete()) {
                lyricStatusCache.remove(trackId)
                invalidateBytesSnapshot()
            }
            return null
        }
        val decoded = runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            LyricCodec.decodeSelection(json)
        }.getOrNull()
        if (repair && decoded == null) {
            // Self-heal corrupted/truncated offline lyrics file so recovery can backfill it cleanly
            if (file.delete()) {
                lyricStatusCache.remove(trackId)
                invalidateBytesSnapshot()
            }
        }
        return decoded
    }

    fun needsLyrics(trackId: String, recording: LyricRecording): Boolean {
        val file = lyricsFile(trackId)
        if (!file.isFile) {
            lyricStatusCache.remove(trackId)
            return true
        }
        val length = file.length()
        val modified = file.lastModified()
        val now = System.currentTimeMillis()
        val recordingId = recording.storageId
        val cached = lyricStatusCache[trackId]
        if (cached != null && cached.length == length && cached.lastModified == modified &&
            cached.recordingId == recordingId && now < cached.validUntilMs
        ) {
            return !cached.complete
        }
        val selection = readLyrics(trackId) ?: return true
        if (!recording.accepts(selection) || selection.outdated || !selection.document.hasContent) return true
        // Keep the playable offline copy while revalidating incomplete results.
        val complete = selection.canFinishEarly || CachedLyrics(selection, modified).fresh(now)
        val validUntil = if (selection.canFinishEarly) Long.MAX_VALUE else modified + 15 * 60_000L
        lyricStatusCache[trackId] = LyricStatusCacheEntry(length, modified, recordingId, complete, validUntil)
        return !complete
    }

    @Synchronized
    fun hasLyrics(trackId: String): Boolean = readLyrics(trackId) != null

    @Synchronized
    fun saveArtwork(artworkUrl: String, bytes: ByteArray): File? {
        if (bytes.isEmpty() || bytes.size > MAX_ARTWORK_BYTES || looksLikeTextError(bytes)) return null
        ensureArtworkIndex()
        artworkDir.mkdirs()
        val file = artworkFileForUrl(artworkUrl) ?: return null
        writeAtomic(file, bytes)
        presentArtworkNames.add(file.name)
        invalidateBytesSnapshot()
        return file
    }

    /**
     * Warm misses need no file access. Hits and cold lookups verify the file on disk,
     * so callers on the main thread use peekIndexedArtworkFile first and verify on IO.
     */
    fun artworkFile(artworkUrl: String?): File? {
        if (artworkUrl.isNullOrBlank()) return null
        ensureArtworkIndex()
        val indexed = artworkIndexReady
        if (indexed && presentArtworkNames.isEmpty()) return null
        val name = artworkFileNameForUrl(artworkUrl) ?: return null
        val known = name in presentArtworkNames
        if (indexed && !known) return null
        val file = File(artworkDir, name)
        if (!file.isFile) {
            if (!known) return null
            synchronized(this) {
                if (!file.isFile) {
                    presentArtworkNames.remove(name)
                    invalidateBytesSnapshot()
                    return null
                }
            }
        }
        if (!known) presentArtworkNames.add(name)
        val length = file.length()
        if (length !in 1..MAX_ARTWORK_BYTES) {
            synchronized(this) {
                val rechecked = file.length()
                if (!file.isFile || rechecked !in 1..MAX_ARTWORK_BYTES) {
                    presentArtworkNames.remove(name)
                    if (file.delete()) invalidateBytesSnapshot()
                    return null
                }
            }
        }
        return file
    }

    val isArtworkIndexReady: Boolean get() = artworkIndexReady

    fun peekIndexedArtworkFile(artworkUrl: String?): File? {
        if (!artworkIndexReady || presentArtworkNames.isEmpty()) return null
        val name = artworkFileNameForUrl(artworkUrl) ?: return null
        return if (name in presentArtworkNames) File(artworkDir, name) else null
    }

    fun hasArtwork(artworkUrl: String?): Boolean = artworkFile(artworkUrl) != null

    @OptIn(ExperimentalCoilApi::class)
    fun cacheArtwork(context: Context, artworkUrl: String?): File? {
        val url = artworkUrl?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return null
        artworkFile(url)?.let { return it }
        // First try reusing already-cached artwork from Coil disk cache to avoid redundant network transfer
        runCatching {
            context.imageLoader.diskCache?.openSnapshot(url)?.use { snapshot ->
                val data = snapshot.data.toFile()
                if (data.isFile && data.length() in 1..MAX_ARTWORK_BYTES) {
                    data.inputStream().use { input ->
                        saveArtwork(url, input, data.length())?.let { return it }
                    }
                }
            }
        }
        val secureUrl = url.replaceFirst("http://", "https://")
        val request = Request.Builder().url(secureUrl).build()
        return runCatching {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
                if (contentType != null && !contentType.startsWith("image/") && contentType != "application/octet-stream") {
                    return@use null
                }
                val body = response.body ?: return@use null
                body.byteStream().use { saveArtwork(url, it, body.contentLength()) }
            }
        }.getOrNull()
    }

    /** Network and Coil snapshots can be several MiB each. Stream into the
     * same filesystem without holding the metadata lock or publishing partial files.
     * GC sweeps the artwork directory, so stage in its parent until the final move. */
    internal fun saveArtwork(artworkUrl: String, input: InputStream, declaredLength: Long): File? {
        if (declaredLength == 0L || declaredLength > MAX_ARTWORK_BYTES) return null
        val target = artworkFileForUrl(artworkUrl) ?: return null
        rootDir.mkdirs()
        val temp = File.createTempFile("meta-", ".tmp", rootDir)
        try {
            val buffer = ByteArray(16 * 1024)
            val header = ByteArray(64)
            var total = 0
            temp.outputStream().use { output ->
                while (true) {
                    var count = input.read(buffer, 0, minOf(buffer.size, MAX_ARTWORK_BYTES - total + 1))
                    if (count < 0) break
                    if (count == 0) {
                        val one = input.read()
                        if (one < 0) break
                        buffer[0] = one.toByte()
                        count = 1
                    }
                    if (count > MAX_ARTWORK_BYTES - total) return null
                    if (total < header.size) {
                        buffer.copyInto(header, total, 0, minOf(count, header.size - total))
                        if (total + count >= header.size && !isValidImageBytes(header)) return null
                    }
                    output.write(buffer, 0, count)
                    total += count
                }
            }
            if (declaredLength >= 0L && total.toLong() != declaredLength) return null
            if (total < header.size && !isValidImageBytes(header.copyOf(total))) return null
            synchronized(this) {
                ensureArtworkIndex()
                OfflineStore.moveAtomically(temp, target)
                presentArtworkNames.add(target.name)
                invalidateBytesSnapshot()
            }
            return target
        } finally {
            temp.delete()
        }
    }

    fun missingMetadataTracks(
        records: Collection<OfflineAudioRecord>,
        limit: Int = Int.MAX_VALUE,
    ): List<OfflineAudioRecord> {
        if (limit <= 0 || records.isEmpty()) return emptyList()
        val missing = ArrayList<OfflineAudioRecord>(minOf(limit, records.size))
        for (rec in records) {
            val needsArt = rec.track.artwork?.trim()?.let { it.startsWith("http://") || it.startsWith("https://") } == true &&
                !hasArtwork(rec.track.artwork)
            val needsLyrics = if (needsArt) false else needsLyrics(rec.trackId, LyricRecording.offline(rec))
            if (needsArt || needsLyrics) {
                missing += rec
                if (missing.size >= limit) break
            }
        }
        return missing
    }

    @Synchronized
    fun cleanupTempFiles() {
        val cutoff = System.currentTimeMillis() - 600_000L
        var removed = false
        listOf(rootDir, lyricsDir, artworkDir).forEach { dir ->
            dir.listFiles().orEmpty()
                .filter { it.isFile && it.extension == "tmp" && it.lastModified() < cutoff }
                .forEach { if (it.delete()) removed = true }
        }
        if (removed) invalidateBytesSnapshot()
    }

    @Synchronized
    fun garbageCollect(retainedTracks: Collection<Track>) {
        ensureArtworkIndex()
        val protectedLyrics = retainedTracks.mapTo(HashSet()) { lyricsFile(it.id).name }
        val protectedArtwork = retainedTracks.mapNotNullTo(HashSet()) { artworkFileNameForUrl(it.artwork) }
        var removed = false
        lyricsDir.listFiles().orEmpty()
            .filter { it.isFile && it.name !in protectedLyrics }
            .forEach { if (it.delete()) removed = true }
        if (removed) {
            val keepIds = retainedTracks.mapTo(HashSet(), Track::id)
            lyricStatusCache.keys.retainAll(keepIds)
        }
        synchronized(artworkIndexLock) {
            artworkDir.listFiles().orEmpty()
                .filter { it.isFile && it.name !in protectedArtwork }
                .forEach { file ->
                    presentArtworkNames.remove(file.name)
                    if (file.delete()) removed = true
                }
            presentArtworkNames.retainAll(protectedArtwork)
        }
        if (removed) invalidateBytesSnapshot()
    }

    @Synchronized
    fun bytes(): Long {
        val now = System.currentTimeMillis()
        bytesSnapshot?.let { cached ->
            if (now - bytesSnapshotAt < BYTES_RESCAN_INTERVAL_MS) return cached
        }
        val measured = rootDir.walkTopDown().filter(File::isFile).sumOf(File::length)
        bytesSnapshot = measured
        bytesSnapshotAt = now
        return measured
    }

    @Synchronized
    private fun invalidateBytesSnapshot() {
        bytesSnapshot = null
    }

    private fun lyricsFile(trackId: String): File =
        File(lyricsDir, "lyrics-${Hashing.sha256Hex(trackId)}.json")

    private fun artworkFileForUrl(raw: String?): File? =
        artworkFileNameForUrl(raw)?.let { File(artworkDir, it) }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File.createTempFile("meta-", ".tmp", target.parentFile)
        try {
            temp.writeBytes(bytes)
            OfflineStore.moveAtomically(temp, target)
        } finally {
            temp.delete()
        }
    }

    companion object {
        private const val MAX_LYRIC_BYTES = 2L * 1024 * 1024
        private const val MAX_ARTWORK_BYTES = 8 * 1024 * 1024
        private const val BYTES_RESCAN_INTERVAL_MS = 60_000L
        private val ARTWORK_INDEX_EXECUTOR = java.util.concurrent.ThreadPoolExecutor(
            1,
            1,
            15L,
            TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(),
            { task -> Thread(task, "coda-offline-artwork-index").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }
        private val urlFileNameCache = FastLruCache<String, String>(1024, clearOnLowMemory = true)
        @Volatile
        private var instance: OfflineMetadataStore? = null

        fun obtain(context: Context): OfflineMetadataStore =
            instance ?: synchronized(this) {
                instance ?: OfflineMetadataStore(File(context.applicationContext.filesDir, "offline-metadata"))
                    .also { instance = it }
            }

        private fun artworkFileNameForUrl(raw: String?): String? {
            if (raw.isNullOrEmpty()) return null
            if (raw.length <= 512) {
                urlFileNameCache.get(raw)?.let { return it.ifEmpty { null } }
                val computed = normalizeArtworkKey(raw)?.let { "art-${Hashing.sha256Hex(it)}.img" }.orEmpty()
                urlFileNameCache.put(raw, computed)
                return computed.ifEmpty { null }
            }
            val normalized = normalizeArtworkKey(raw) ?: return null
            return "art-${Hashing.sha256Hex(normalized)}.img"
        }

        internal fun normalizeArtworkKey(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
            val uri = runCatching { URI(trimmed.replaceFirst("http://", "https://")) }.getOrNull() ?: return trimmed
            val query = uri.rawQuery?.split('&')
                ?.filterNot { it.startsWith("param=", ignoreCase = true) }
                ?.filter(String::isNotBlank)
                ?.joinToString("&")
                ?.takeIf(String::isNotEmpty)
            return buildString(trimmed.length) {
                append("https://")
                append(uri.rawAuthority.orEmpty().lowercase(Locale.ROOT))
                append(uri.rawPath.orEmpty())
                if (query != null) append('?').append(query)
            }
        }

        internal fun isValidImageBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 4 || looksLikeTextError(bytes)) return false
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            // JPEG
            if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
            // PNG
            if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
            // GIF
            if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
            // WebP (RIFF....WEBP)
            if (bytes.size >= 12 && b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
                bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
            ) return true
            // AVIF/HEIF (....ftyp)
            if (bytes.size >= 12 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
            ) return true
            // BMP
            if (b0 == 0x42 && b1 == 0x4D) return true
            return false
        }

        internal fun looksLikeTextError(bytes: ByteArray): Boolean {
            val head = String(bytes, 0, minOf(bytes.size, 64), Charsets.UTF_8).trimStart().lowercase(Locale.ROOT)
            return head.startsWith("<html") || head.startsWith("<!doctype") || head.startsWith("<?xml") ||
                (head.startsWith("{") && head.contains("\""))
        }

        private fun defaultHttpClient(): OkHttpClient = SharedHttp.imageClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
