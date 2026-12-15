// SPDX-License-Identifier: AGPL-3.0-or-later
// Disk layout and lifetimes adapted from Coda 1e8deb62 MotionCoverStore.swift.
package org.feoearth.coda

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Called only on IO, under the store's disk lock. Keys are digests, never song names or playback URLs. */
internal class MotionCoverCache(
    private val directory: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val budget: Long = 300L shl 20,
) {
    private val index = File(directory, "index.json")
    private val records = linkedMapOf<String, Entry>()
    private val failures = linkedMapOf<String, Long>()
    private var loaded = false

    private data class Entry(val id: String?, val size: Long, val expires: Long)
    private fun video(id: String) = File(directory, "$id.mp4")

    private fun read() {
        if (loaded) return
        loaded = true
        if (index.length() in 1L..(1L shl 20)) {
            val data = runCatching { JSONObject(index.readText()) }.getOrNull()
            if (data != null) for (key in data.keys()) {
                if (!KEY.matches(key)) continue
                val value = data.optJSONObject(key) ?: continue
                val id = value.optString("id").takeIf { it.isNotEmpty() }
                val entry = Entry(id, value.optLong("size"), value.optLong("expires"))
                if (id != null) {
                    if (!ID.matches(id) || !valid(video(id), entry.size)) continue
                } else if (entry.expires <= now()) continue
                records[key] = entry
            }
        }
        // A crash may have left a staging file, or committed the movie just before writing the index.
        val kept = records.values.mapNotNull { it.id }.toHashSet()
        directory.listFiles()?.forEach {
            if (it != index && (it.extension != "mp4" || it.nameWithoutExtension !in kept)) it.delete()
        }
    }

    private fun valid(file: File, size: Long) = size in 1..MotionCoverPlaylist.MAX_FILE_BYTES &&
        file.length() == size && file.isFile && !Files.isSymbolicLink(file.toPath())

    fun cached(album: String): File? {
        read()
        val entry = records[album] ?: return null
        val file = video(entry.id ?: return null)
        if (!valid(file, entry.size)) {
            forget(file)
            return null
        }
        file.setLastModified(now())
        return file
    }

    fun suppressed(album: String, song: String): Boolean {
        read()
        val time = now()
        return listOf(album, song).any { (records[it]?.expires ?: 0) > time || (failures[it] ?: 0) > time }
    }

    fun miss(album: String, song: String, matched: Boolean) {
        read()
        val key = if (matched) album else song
        records[key] = Entry(null, 0, now() + if (matched) 7 * DAY else DAY)
        save()
    }

    fun failed(key: String) {
        failures[key] = now() + 300_000L
        if (failures.size > 512) failures.remove(failures.keys.first())
    }

    fun reject(file: File) {
        read()
        if (file.parentFile != directory || !ID.matches(file.nameWithoutExtension)) return
        records.filterValues { it.id == file.nameWithoutExtension }.keys.forEach(::failed)
        forget(file)
        save()
    }

    fun existing(id: String): File? {
        read()
        if (!ID.matches(id)) throw MotionMediaInvalid()
        val entry = records.values.firstOrNull { it.id == id } ?: return null
        return video(id).takeIf { valid(it, entry.size) }
    }

    fun stage(): File {
        directory.mkdirs()
        return File.createTempFile("motion-", ".part", directory)
    }

    fun commit(album: String, id: String, stage: File?): File {
        if (!ID.matches(id)) throw MotionMediaInvalid()
        val target = video(id)
        if (stage != null) {
            if (stage.length() > budget || !valid(stage, stage.length())) throw MotionMediaInvalid()
            Files.move(stage.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
        val size = target.length()
        if (size <= 0) throw IOException("Missing artwork")
        target.setLastModified(now())
        records[album] = Entry(id, size, 0)
        val files = directory.listFiles().orEmpty().filter { it.extension == "mp4" }
        var total = files.sumOf(File::length)
        if (total > budget) for (file in files.sortedBy(File::lastModified)) {
            if (file == target) continue
            val length = file.length()
            if (forget(file)) total -= length
            if (total <= budget) break
        }
        save()
        return target
    }

    private fun forget(file: File): Boolean {
        records.entries.removeAll { it.value.id == file.nameWithoutExtension }
        return file.delete()
    }

    private fun save() {
        val time = now()
        records.entries.removeAll { it.value.id == null && it.value.expires <= time }
        while (records.size > 4096) records.remove(records.keys.first())
        val data = JSONObject()
        for ((key, entry) in records) {
            data.put(key, JSONObject().put("id", entry.id).put("size", entry.size).put("expires", entry.expires))
        }
        val temp = stage()
        try {
            temp.writeText(data.toString())
            Files.move(temp.toPath(), index.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    fun clear(): Boolean {
        records.clear()
        failures.clear()
        loaded = true
        return !directory.exists() || directory.deleteRecursively()
    }

    companion object {
        private const val DAY = 86_400_000L
        private val ID = Regex("[0-9]{1,20}")
        private val KEY = Regex("[0-9a-f]{64}")
    }
}
