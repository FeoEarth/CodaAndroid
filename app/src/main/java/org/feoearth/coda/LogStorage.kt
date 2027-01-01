// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.File
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Mutations run on the logger's serial IO dispatcher. Queries/export use snapshots of filenames
 * and lengths, so a slow document provider never blocks the writer or pins an unbounded list.
 */
internal class LogStorage(private val dir: File) {
    private val fileName = Regex("[0-9]+\\.jsonl")
    private var current: File? = null
    private var lastId = 0L
    private var nextPrune = 0L
    private var available = 0L

    data class Segment(val file: File, val bytes: Long) {
        fun lines(filter: LogFilter): List<String> {
            // Historical exit reports can predate the segment. No record can have been captured
            // later than its last append (allow for filesystems with coarse timestamp granularity).
            if (bytes !in 1..SEGMENT_BYTES || file.lastModified() + 2_000L < filter.sinceMs) return emptyList()
            return try {
                file.inputStream().use { input ->
                    val data = ByteArray(bytes.toInt())
                    var read = 0
                    while (read < data.size) {
                        val n = input.read(data, read, data.size - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(data, 0, read, Charsets.UTF_8).lines()
                }
            } catch (_: FileNotFoundException) {
                // A segment can roll out while older pages are visible.
                emptyList()
            }
        }
    }

    fun snapshot(): List<Segment> = dir.listFiles().orEmpty()
        .filter { fileName.matches(it.name) }
        .map { Segment(it, it.length()) }
        .sortedBy { it.file.nameWithoutExtension.toLongOrNull() ?: 0L }

    fun clear() {
        current = null
        available = 0
        nextPrune = 0
        var failed = false
        for (segment in snapshot()) {
            if (!segment.file.delete() && segment.file.exists()) failed = true
        }
        if (failed) throw IOException("Unable to remove diagnostic segments")
    }

    fun prune(config: LogConfig, now: Long, reserve: Int = 0) {
        val files = snapshot()
        val cutoff = config.cutoff(now)
        var remaining = config.diskBytes - CRASH_RESERVED - files.sumOf { it.bytes }
        for (segment in files) {
            val start = segment.file.nameWithoutExtension.toLongOrNull() ?: 0L
            lastId = maxOf(lastId, start)
            if (start < cutoff || segment.bytes > SEGMENT_BYTES || remaining < reserve) {
                if (!segment.file.delete() && segment.file.exists()) throw IOException("Diagnostic storage unavailable")
                if (current == segment.file) current = null
                remaining += segment.bytes
            }
        }
        available = remaining
        nextPrune = now + 3_600_000L
    }

    fun append(entries: List<LogEntry>, config: LogConfig, active: () -> Boolean) {
        if (entries.isEmpty() || !active()) return
        val now = System.currentTimeMillis()
        val batch = buildString {
            for (entry in entries) {
                if (!active()) return
                append(entry.json()).append('\n')
            }
        }.toByteArray()
        check(batch.size <= SEGMENT_BYTES)
        if (!active()) return
        if (available < batch.size || now >= nextPrune) prune(config, now, batch.size)
        val file = current?.takeIf {
            it.length() + batch.size <= SEGMENT_BYTES && now - lastId in 0..3_600_000
        } ?: run {
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Diagnostic storage unavailable")
            lastId = maxOf(now, lastId + 1L)
            File(dir, lastId.toString() + ".jsonl").also { current = it }
        }
        if (!active()) return
        try {
            java.io.FileOutputStream(file, true).use { output ->
                if (!active()) return
                output.write(batch)
                available -= batch.size
            }
        } catch (failure: IOException) {
            current = null
            nextPrune = 0
            throw failure
        }
    }

    companion object {
        const val SEGMENT_BYTES = 128 * 1024L
        const val CRASH_RESERVED = 4096L

        fun page(
            snapshot: List<Segment>, filter: LogFilter, limit: Int, offset: Int, valid: () -> Boolean,
        ): List<LogEntry> {
            val count = limit.coerceIn(1, 500)
            var skip = offset.coerceAtLeast(0)
            val results = ArrayList<LogEntry>(count)
            for (segment in snapshot.asReversed()) {
                if (!valid()) return emptyList()
                for (line in segment.lines(filter).asReversed()) {
                    if (!filter.candidate(line)) continue
                    val entry = LogEntry.parse(line) ?: continue
                    if (!filter.matches(entry)) continue
                    if (skip > 0) {
                        skip--
                        continue
                    }
                    results.add(entry)
                    if (results.size == count) return if (valid()) results else emptyList()
                }
            }
            return if (valid()) results else emptyList()
        }

        fun export(
            snapshot: List<Segment>, filter: LogFilter, format: LogFormat, output: OutputStream,
            header: String? = null, attachments: Map<String, String> = emptyMap(), valid: () -> Boolean,
        ): Int {
            var count = 0
            val sink = object : FilterOutputStream(output) {
                override fun close() = flush()
                override fun write(bytes: ByteArray, off: Int, len: Int) = out.write(bytes, off, len)
            }
            val zip = if (format == LogFormat.ZIP) ZipOutputStream(sink) else null
            (zip ?: sink).use { stream ->
                zip?.putNextEntry(ZipEntry("coda.jsonl"))
                val writer = stream.bufferedWriter()
                if (!valid()) throw IOException("Log cleared during export")
                if (header != null) writer.appendLine(header)
                for (segment in snapshot) {
                    for (line in segment.lines(filter)) {
                        if (!valid()) throw IOException("Log cleared during export")
                        if (!filter.candidate(line)) continue
                        val entry = LogEntry.parse(line) ?: continue
                        if (!filter.matches(entry)) continue
                        writer.appendLine(if (format == LogFormat.TXT) entry.text() else entry.json())
                        count++
                    }
                }
                if (!valid()) throw IOException("Log cleared during export")
                writer.flush()
                zip?.closeEntry()
                if (zip != null && attachments.isNotEmpty()) {
                    for ((entryName, body) in attachments) {
                        if (!valid()) throw IOException("Log cleared during export")
                        zip.putNextEntry(ZipEntry(entryName))
                        zip.write(body.toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                    }
                }
            }
            return count
        }
    }
}
