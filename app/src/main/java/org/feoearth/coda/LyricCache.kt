// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal data class LyricChoice(val source: LyricSource = LyricSource.Automatic, val recording: Track? = null)

internal data class LyricRequest(
    val track: Track,
    val choice: LyricChoice = LyricChoice(),
    val localNetwork: Boolean = false,
    val folder: String? = null,
    val recording: LyricRecording = LyricRecording(track),
    val pausedRestore: Boolean = false,
) {
    val onlineAllowed get() = track.localUri == null || localNetwork || choice.source in LyricSource.online

    private fun identity(item: Track) = listOf(item.id, item.title, item.artist, item.album, item.duration,
        item.isrc, item.localFilename, item.aliases, item.artists, item.providerSongID, item.mediaMid,
        item.localInfo?.revision, item.localInfo?.startMs, item.localInfo?.endMs, item.localUri, item.privateCloud, item.cloudAccount).joinToString("\u0000")

    val cacheKey = listOf("recording-4", recording.storageId, identity(track), identity(recording.actual),
        choice.source.name, choice.recording?.let(::identity), onlineAllowed, folder.takeIf { track.localUri != null })
        .joinToString("\u0000") + PluginHub.providers(matching = true).joinToString("") { provider ->
            "\u0000${provider.sourceId}/${PluginHub.revision(provider)}"
        } + (recording.resume?.let { "\u0000pending/${it.digest}" } ?: "")
}

// Keep earlier rankings as previews, including offline. Version 3 could skip
// lyric providers when general search or automatic audio selection was off.
private const val RANKING_VERSION = 4

internal data class CachedLyrics(
    val selection: LyricSelection, val savedAt: Long, val outdated: Boolean = false,
    val missingSources: Set<LyricSource> = emptySet(),
    val reviewed: Boolean = false,
    val priorityPending: Boolean = false,
) {
    fun reusable(now: Long, automatic: Boolean): Boolean = fresh(now) &&
        (!automatic || reviewed && (now - savedAt < 90_000L || !priorityPending && selection.canFinishEarly))

    fun fresh(now: Long): Boolean {
        val lifetime = if (selection.canFinishEarly) 7 * 86_400_000L else 15 * 60_000L
        return !outdated && !selection.outdated && savedAt > 0 && now - savedAt in 0 until lifetime
    }
}

/** User imports are independent of the evictable provider cache. */
internal class LyricCache(
    private val root: File,
    private val maxFiles: Int = 160,
    private val maxBytes: Long = 16L * 1024 * 1024,
    private val readOnly: Boolean = false,
) {
    private val results = File(root, "matches-v3")
    private val imports = File(root, "imports")
    private data class IndexedResult(val file: File, var bytes: Long, var persistedTouchAt: Long)
    private val resultLru = LinkedHashMap<String, IndexedResult>(16, 0.75f, true)
    private var resultIndexReady = false
    private var resultIndexAt = 0L
    private var resultBytes = 0L

    fun read(key: String): CachedLyrics? = readDigest(digest(key))

    @Synchronized
    fun readDigest(digest: String): CachedLyrics? {
        require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
        // Playback observers must not touch LRU timestamps, repair files or evict entries.
        if (readOnly) {
            val json = readJson(File(results, "$digest.json")) ?: return null
            return decodeResult(json)
        }
        ensureResultIndex()
        val name = "$digest.json"
        val file = File(results, name)
        val entry = resultLru[name] ?: run {
            if (!file.isFile) return null
            IndexedResult(file, file.length(), file.lastModified()).also {
                resultLru[name] = it
                resultBytes += it.bytes
            }
        }
        val json = readJson(file) ?: run {
            if (file.delete() || !file.exists()) removeIndexedResult(name, entry)
            return null
        }
        val result = decodeResult(json)
        if (result == null) {
            if (file.delete() || !file.exists()) removeIndexedResult(name, entry)
        } else {
            val now = System.currentTimeMillis()
            if (now - entry.persistedTouchAt >= PERSIST_TOUCH_INTERVAL_MS && file.setLastModified(now)) {
                entry.persistedTouchAt = now
            }
        }
        return result
    }

    private fun decodeResult(json: JSONObject): CachedLyrics? = runCatching {
        val names = json.optJSONArray("missingSources")
        val missing = if (names == null) emptySet() else buildSet<LyricSource> {
            for (index in 0 until names.length()) {
                runCatching { LyricSource.valueOf(names.getString(index)) }.getOrNull()?.let { add(it) }
            }
        }
        CachedLyrics(LyricCodec.decodeSelection(json), json.getLong("savedAt"),
            LyricCodec.legacy(json.getJSONObject("lyrics")), missing, json.optInt("ranking") == RANKING_VERSION,
            priorityPending = json.optBoolean("priorityPending"))
    }.getOrNull()?.takeIf { it.selection.document.hasContent }

    @Synchronized
    fun write(
        key: String, selection: LyricSelection, now: Long,
        missingSources: Set<LyricSource> = emptySet(), reviewed: Boolean = false, priorityPending: Boolean = false,
    ) {
        if (readOnly) return
        ensureResultIndex()
        val name = "${digest(key)}.json"
        val file = File(results, name)
        val content = LyricCodec.encodeSelection(selection).put("savedAt", now)
        if (reviewed) content.put("ranking", RANKING_VERSION)
        if (priorityPending) content.put("priorityPending", true)
        if (missingSources.isNotEmpty()) content.put("missingSources", JSONArray(missingSources.map { it.name }))
        writeJson(file, content)
        resultLru.remove(name)?.let { resultBytes -= it.bytes }
        val entry = IndexedResult(file, file.length(), file.lastModified())
        resultLru[name] = entry
        resultBytes += entry.bytes
        val iterator = resultLru.entries.iterator()
        while ((resultLru.size > maxFiles || resultBytes > maxBytes) && iterator.hasNext()) {
            val oldest = iterator.next()
            if (!oldest.value.file.delete() && oldest.value.file.exists()) break
            resultBytes -= oldest.value.bytes
            iterator.remove()
        }
    }

    @Synchronized
    fun imported(trackId: String): LyricDocument? = readJson(File(imports, "${digest(trackId)}.json"))
        ?.let { runCatching { LyricCodec.decodeDocument(it) }.getOrNull() }

    @Synchronized
    fun keepImport(trackId: String, document: LyricDocument) {
        if (!readOnly) writeJson(File(imports, "${digest(trackId)}.json"), LyricCodec.encodeDocument(document))
    }

    @Synchronized
    fun onlineCacheBytes(): Long {
        ensureResultIndex()
        return resultBytes.coerceAtLeast(0L)
    }

    @Synchronized
    fun clearOnlineMatches() {
        if (readOnly) return
        results.listFiles().orEmpty().filter(File::isFile).forEach(File::delete)
        resultLru.clear()
        resultBytes = 0L
        resultIndexReady = false
    }

    private fun ensureResultIndex() {
        val now = System.currentTimeMillis()
        if (resultIndexReady && now - resultIndexAt < RESULT_INDEX_REFRESH_MS) return

        val priorOrder = resultLru.entries.map { it.key to it.value }
        val files = results.listFiles { item -> item.isFile && item.extension == "json" }.orEmpty()
        val filesByName = files.associateByTo(LinkedHashMap()) { it.name }
        val refreshed = LinkedHashMap<String, IndexedResult>(maxOf(16, files.size), 0.75f, true)
        for ((name, previous) in priorOrder) {
            val file = filesByName.remove(name) ?: continue
            refreshed[name] = IndexedResult(file, file.length(), previous.persistedTouchAt)
        }
        filesByName.values.sortedBy(File::lastModified).forEach { file ->
            refreshed[file.name] = IndexedResult(file, file.length(), file.lastModified())
        }
        resultLru.clear()
        resultLru.putAll(refreshed)
        resultBytes = resultLru.values.sumOf(IndexedResult::bytes)
        resultIndexReady = true
        resultIndexAt = now
    }

    private fun removeIndexedResult(name: String, entry: IndexedResult) {
        if (resultLru[name] === entry) {
            resultLru.remove(name)
            resultBytes = (resultBytes - entry.bytes).coerceAtLeast(0L)
        }
    }

    private fun readJson(file: File): JSONObject? {
        if (!file.isFile || file.length() !in 1..MaxEntryBytes) return null
        return runCatching { file.inputStream().use { JSONObject(readLyricBytes(it).toString(Charsets.UTF_8)) } }.getOrNull()
    }

    private fun writeJson(file: File, content: JSONObject) {
        val bytes = content.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MaxEntryBytes || Thread.currentThread().isInterrupted) throw IOException("无法保存歌词缓存")
        val directory = requireNotNull(file.parentFile)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建歌词缓存目录")
        val temp = File.createTempFile("lyrics-", ".tmp", directory)
        try {
            temp.outputStream().use { it.write(bytes) }
            StorageFiles.move(temp, file, allowNonAtomic = true)
        } finally {
            temp.delete()
        }
    }

    private fun digest(raw: String) = Hashing.sha256Hex(raw)

    companion object {
        private const val MaxEntryBytes = 2L * 1024 * 1024
        private const val RESULT_INDEX_REFRESH_MS = 60_000L
        private const val PERSIST_TOUCH_INTERVAL_MS = 60 * 60_000L
        private val instances = java.util.concurrent.ConcurrentHashMap<String, LyricCache>()

        fun obtain(context: android.content.Context): LyricCache {
            val dir = File(context.applicationContext.filesDir, "lyrics")
            val key = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            return instances.getOrPut(key) { LyricCache(dir) }
        }
    }
}

// Source URLs, account tokens, local locations and artwork never belong to a
// stored cross-platform match. Keep only the fields needed to identify it again.
internal fun Track.lyricReference() = copy(artwork = null, providerToken = null,
    qualityHashes = emptyMap(), localUri = null, localFilename = null, localInfo = null)

/** Provider cache, offline metadata and user imports must preserve the same timing provenance. */
internal object LyricCodec {
    private const val PARSER = 3
    fun legacy(document: JSONObject) = document.optInt("parser") < PARSER

    fun encodeSelection(item: LyricSelection) = JSONObject()
        .put("source", item.source.name).put("binding", item.binding).put("recording", item.recording?.lyricReference()?.toJson())
        .put("contributor", item.contributor).put("confidence", item.match.confidence.name).put("match", item.match.score)
        .put("delta", item.match.durationDifference).put("lyrics", encodeDocument(item.document))
        .put("quality", JSONObject().put("words", item.quality.wordCoverage).put("text", item.quality.completeness)
            .put("units", item.quality.units).put("timing", item.quality.timeline).put("annotations", item.quality.annotations).put("lines", item.quality.lineCount))
        .put("bodyFused", item.bodyFused)
        .put("supplemental", JSONArray(item.supplementalSources.map(LyricSource::name)))

    fun decodeSelection(json: JSONObject): LyricSelection {
        val quality = json.getJSONObject("quality")
        val lyrics = json.getJSONObject("lyrics")
        val recording = json.optJSONObject("recording")?.let(Track::fromJson)
        val document = decodeDocument(lyrics, recording)
        val extras = json.optJSONArray("supplemental").lyricNames().mapNotNull { name ->
            runCatching { LyricSource.valueOf(name) }.getOrNull()
        }.toSet()
        return LyricSelection(
            LyricSource.valueOf(json.getString("source")), recording, document,
            LyricMatch(json.getDouble("match"), LyricConfidence.valueOf(json.getString("confidence")),
                json.optLong("delta").takeIf { json.has("delta") }),
            if (legacy(lyrics) || !quality.has("units")) LyricQuality.evaluate(document, recording?.duration ?: 0L)
            else LyricQuality(quality.getDouble("words"), quality.getDouble("text"), quality.getDouble("timing"),
                quality.getDouble("annotations"), quality.getInt("lines"), quality.getInt("units")),
            // Old files credited even a clock-only reference. Retain their
            // content offline but only display verified contributions.
            if (json.has("bodyFused")) extras else emptySet(), json.string("binding"),
            outdated = legacy(lyrics), contributor = json.string("contributor"),
            bodyFused = json.optBoolean("bodyFused", extras.isNotEmpty()),
        )
    }

    private fun words(parts: List<LyricSyllable>) = JSONArray(parts.map { word ->
        JSONArray(listOf(word.time, word.duration, word.text, word.timing.name, word.authoredOnset))
    })

    private fun words(parts: JSONArray?): List<LyricSyllable> = (0 until (parts?.length() ?: 0)).mapNotNull { index ->
        parts?.optJSONArray(index)?.let { word ->
            val origin = LyricTimingOrigin.entries.firstOrNull { it.name == word.optString(3) } ?: LyricTimingOrigin.Original
            LyricSyllable(word.getLong(0), word.getLong(1), word.getString(2), origin,
                word.optBoolean(4, origin == LyricTimingOrigin.Original))
        }
    }

    fun encodeDocument(document: LyricDocument) = JSONObject().put("parser", PARSER).put("plain", document.plain)
        .put("instrumental", document.instrumental).put("rows", JSONArray(document.lines.map { row ->
            JSONObject().put("at", row.time).put("text", row.text).put("duration", row.duration)
                .put("translation", row.translation).put("reading", row.romanization)
                .put("words", words(row.syllables)).apply {
                    if (row.background) put("background", true)
                    row.agent?.let { put("agent", JSONArray(listOf(it.id, it.name, it.group, it.flipped))) }
                    if (row.romanizationSyllables.isNotEmpty()) put("ruby", words(row.romanizationSyllables))
                }
        }))

    fun decodeDocument(json: JSONObject, recording: Track? = null): LyricDocument = LyricDocument(
        json.optJSONArray("rows").objects().map { row ->
            val agent = row.optJSONArray("agent")?.let { LyricAgent(it.getString(0), it.getString(1), it.getBoolean(2), it.getBoolean(3)) }
            LyricLine(row.getLong("at"), row.getString("text"), row.string("translation"), row.string("reading"),
                words(row.optJSONArray("words")), row.optLong("duration").takeUnless { row.isNull("duration") },
                agent, row.optBoolean("background"), words(row.optJSONArray("ruby")))
        },
        json.string("plain"), json.optBoolean("instrumental"),
    ).let { if (legacy(json)) LyricRepair.clean(it, legacy = true, track = recording) else it }
}
