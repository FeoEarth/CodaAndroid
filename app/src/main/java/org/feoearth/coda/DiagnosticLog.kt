// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import java.util.concurrent.ThreadLocalRandom

internal enum class LogMode { OFF, ERRORS, STANDARD, DETAILED }
internal enum class LogLevel { DEBUG, INFO, WARN, ERROR }
internal enum class LogModule {
    APP, PLAYBACK, SOURCE, NETWORK, QUICKJS, IPC, DOWNLOAD, CACHE, LYRICS, UI, GPU,
    ACCOUNT, SYNC, LIBRARY, MEDIA, AUTO, BLUETOOTH, DEVICE, TV, PERFORMANCE, CRASH, PLUGIN,
}
internal enum class LogFormat { TXT, JSONL, ZIP }

internal data class LogConfig(
    val mode: LogMode = LogMode.STANDARD,
    val untilMs: Long = 0,
    val previous: LogMode = LogMode.STANDARD,
    val retentionDays: Int = 7,
    val diskMiB: Int = 20,
    val bufferKiB: Int = 1024,
) {
    val diskBytes get() = diskMiB * 1024L * 1024L
    val bufferBytes get() = bufferKiB * 1024
    fun cutoff(nowMs: Long) = nowMs - retentionDays * 86_400_000L

    fun expired(nowMs: Long) = mode == LogMode.DETAILED && untilMs > 0 && untilMs <= nowMs

    fun modeAt(nowMs: Long) = if (expired(nowMs)) previous else mode

    fun accepts(level: LogLevel): Boolean = when (
        if (untilMs == 0L) mode else modeAt(System.currentTimeMillis())
    ) {
        LogMode.OFF -> false
        LogMode.ERRORS -> level == LogLevel.ERROR
        LogMode.STANDARD -> level != LogLevel.DEBUG
        LogMode.DETAILED -> true
    }

    fun change(newMode: LogMode, minutes: Int, nowMs: Long): LogConfig {
        val restore = if (mode == LogMode.DETAILED) previous else mode
        return copy(
            mode = newMode,
            previous = if (newMode == LogMode.DETAILED) restore else newMode,
            untilMs = if (newMode != LogMode.DETAILED || minutes <= 0) 0 else nowMs + minutes * 60_000L,
        )
    }

    fun limits(days: Int, disk: Int, buffer: Int) = copy(
        retentionDays = days.coerceIn(1, 90), diskMiB = disk.coerceIn(1, 128), bufferKiB = buffer.coerceIn(64, 4096),
    )
}

internal data class LogUsage(val diskBytes: Long, val bufferBytes: Long, val dropped: Long)

/** Opaque IDs generated locally. Never derived from a user, track, address, device, or network header. */
internal data class LogTrace(
    val traceId: String,
    val spanId: String,
    val parentId: String? = null,
    val generation: Long = CodaLogger.generation,
) {
    fun valid() = traceId.id(32) && spanId.id(16) && (parentId == null || parentId.id(16))

    companion object {
        private fun String.id(length: Int) = this.length == length && all { it in '0'..'9' || it in 'a'..'f' }
        private fun id(): String = java.lang.Long.toHexString(ThreadLocalRandom.current().nextLong()).padStart(16, '0')
        fun child(parent: LogTrace?, generation: Long) =
            LogTrace(parent?.traceId ?: (id() + id()), id(), parent?.spanId, parent?.generation ?: generation)
    }
}

internal data class LogFilter(
    val query: String = "",
    val level: LogLevel? = null,
    val module: LogModule? = null,
    val traceId: String? = null,
    val sinceMs: Long = 0,
    val untilMs: Long = Long.MAX_VALUE,
    val errorsOnly: Boolean = false,
    val performanceOnly: Boolean = false,
    val pluginId: String? = null,
) {
    // Cheap candidate selection for sparse searches in a large store. Always validate decoded
    // fields as well, even if an unrelated substring happens to match a key.
    private val moduleHint = module?.let { if (it == LogModule.PLUGIN) "\"plugin\":{" else "\"module\":\"$it\"" }
    private val pluginHint = pluginId?.let { "\"id\":\"$it\"" }
    private val levelHint = (if (errorsOnly) LogLevel.ERROR else level)?.let { "\"level\":\"$it\"" }
    private val traceHint = traceId?.let { "\"traceId\":\"$it\"" }
    fun candidate(line: String): Boolean =
        (moduleHint == null || line.contains(moduleHint)) &&
            (pluginHint == null || line.contains(pluginHint)) &&
            (levelHint == null || line.contains(levelHint)) &&
            (traceHint == null || line.contains(traceHint)) &&
            (!performanceOnly || line.contains("\"elapsedMs\":") || line.contains("\"PERFORMANCE\"") || line.contains("\"GPU\""))

    fun matches(entry: LogEntry): Boolean =
        entry.atMs in sinceMs..untilMs &&
            (level == null || level == entry.level) &&
            (module == null || module == entry.module || module == LogModule.PLUGIN && entry.plugin != null) &&
            (pluginId == null || pluginId == entry.plugin?.id) &&
            (traceId == null || traceId == entry.traceId) &&
            (!errorsOnly || entry.level == LogLevel.ERROR) &&
            (!performanceOnly || entry.module == LogModule.PERFORMANCE || entry.module == LogModule.GPU ||
                entry.elapsedMs != null) &&
            (query.isEmpty() || entry.text().contains(query, ignoreCase = true))
}

/**
 * Only code-defined event keys, numbers, generated trace IDs and explicitly constructed metadata
 * cross this boundary. There is deliberately no free-form logging API, even in debug builds.
 */
internal class LogEntry(
    val atMs: Long,
    val module: LogModule,
    val level: LogLevel,
    val name: String,
    val value: Long?,
    val traceId: String,
    val spanId: String,
    val parentId: String?,
    val detail: String,
    val elapsedMs: Long? = null,
    val plugin: PluginLogFields? = null,
) {
    val description get() = plugin?.summary() ?: detail
    // Covers the queue node, JVM object and String overhead, UTF-16 content and encoded line.
    val weight get() = 768 + (name.length + detail.length) * 2 + (if (plugin == null) 0 else 1536)

    fun text(): String = buildString {
        append(atMs).append(' ').append(level).append(' ').append(module).append(' ').append(name)
        if (value != null) append(" value=").append(value)
        if (elapsedMs != null) append(" elapsedMs=").append(elapsedMs)
        append(" trace=").append(traceId).append(" span=").append(spanId)
        if (parentId != null) append(" parent=").append(parentId)
        if (description.isNotEmpty()) append(' ').append(description)
    }

    fun json(): String = JSONObject()
        .put("atMs", atMs).put("module", module.name).put("level", level.name)
        .put("name", name).put("value", value).put("elapsedMs", elapsedMs)
        .put("traceId", traceId).put("spanId", spanId).put("parentId", parentId)
        .put("detail", detail).put("plugin", plugin?.json()).toString()

    companion object {
        private val keyPattern = Regex("[a-zA-Z][a-zA-Z0-9._-]{0,79}")
        private val credentials = Regex("(?i)(?:bearer|password|passwd|authorization|cookie|secret|token|api[_-]?key|[a-z0-9_]{26,})")
        private val typePattern = Regex("(?:org\\.feoearth\\.coda|java|android|androidx|kotlin|com\\.whl\\.quickjs)(?:\\.[a-zA-Z0-9_$]+){1,20}")
        private val framePattern = Regex("[a-zA-Z0-9_$.<>-]{1,160}")
        private val sourcePattern = Regex("source=(?:-|src-[a-f0-9]{12})")
        private val counterPattern = Regex("(?:threads?|status)=-?[0-9]{1,20}")
        private val frameToken = Regex("org\\.feoearth\\.coda\\.[a-zA-Z0-9_$.<>-]{1,320}(?::[0-9]+)?")
        const val MAX_DETAIL = 1600

        /** Only the grammar emitted by host collectors is accepted from persisted metadata. */
        fun safeMetadata(text: String): String {
            if (text.isEmpty() || text.length > MAX_DETAIL) return ""
            for (word in text.split(' ')) {
                when {
                    word.isEmpty() || word == "at" -> continue
                    word.startsWith("type=") || word.startsWith("causedBy=") -> {
                        val type = word.substringAfter('=')
                        if (type != "Throwable" && !typePattern.matches(type)) return ""
                    }
                    word.startsWith("phase=") -> {
                        val phase = word.substringAfter('=')
                        if (LxTrace.stage(phase) != phase) return ""
                    }
                    word.startsWith("state=") -> if (Thread.State.values().none { word == "state=$it" }) return ""
                    word == "outcome=start" || word == "outcome=fail" || word == "outcome=ok" ||
                        word == "outcome=cancelled" || word == "outcome=other" ||
                        word == "outcome=timeout" || word == "outcome=unavailable" ||
                        word == "reason=load-timeout" || word == "reason=probe" || word == "reason=other" -> continue
                    sourcePattern.matches(word) || counterPattern.matches(word) || frameToken.matches(word) -> continue
                    NativeExitSummary.accepts(word) -> continue
                    else -> return ""
                }
            }
            return text
        }

        fun safeKey(name: String): String =
            if (keyPattern.matches(name) && !credentials.containsMatchIn(name)) name else "redacted"

        fun type(problem: Throwable): String = problem.javaClass.name
            .takeIf { it.length <= 180 && typePattern.matches(it) } ?: "Throwable"

        fun bounded(text: String): String =
            if (text.length <= MAX_DETAIL) text else text.take(MAX_DETAIL).substringBeforeLast(' ', "")

        /** Errors may include complete URLs, user input or script bodies. Never inspect messages. */
        fun describe(error: Throwable): String = bounded(buildString {
            var current: Throwable? = error
            repeat(4) {
                val cause = current ?: return@buildString
                if (isNotEmpty()) append(" causedBy=") else append("type=")
                append(type(cause))
                if (cause is OutOfMemoryError) return@buildString
                frames(cause.stackTrace)
                current = cause.cause
            }
        })

        fun StringBuilder.frames(stack: Array<StackTraceElement>) {
            var count = 0
            for (frame in stack) {
                if (count == 6 || length >= MAX_DETAIL) break
                if (!frame.className.startsWith("org.feoearth.coda.") || !framePattern.matches(frame.className) ||
                    !framePattern.matches(frame.methodName)) continue
                append(" at ").append(frame.className).append('.').append(frame.methodName)
                if (frame.lineNumber > 0) append(':').append(frame.lineNumber)
                count++
            }
        }

        // A process can die during append. Reconstruct only recognized fields and reject malformed
        // records before displaying, copying, or exporting them.
        fun parse(line: String): LogEntry? {
            if (line.length > 4096 || line.firstOrNull() != '{' || line.lastOrNull() != '}') return null
            return try {
                val row = JSONObject(line)
                val key = row.getString("name")
                val trace = LogTrace(
                    row.getString("traceId"), row.getString("spanId"),
                    if (row.has("parentId")) row.getString("parentId") else null, 0,
                )
                val detail = row.getString("detail")
                if (safeKey(key) != key || !trace.valid() || safeMetadata(detail) != detail) return null
                LogEntry(
                    row.getLong("atMs"), LogModule.valueOf(row.getString("module")),
                    LogLevel.valueOf(row.getString("level")), key,
                    if (row.has("value")) row.getLong("value") else null,
                    trace.traceId, trace.spanId, trace.parentId, detail,
                    if (row.has("elapsedMs")) row.getLong("elapsedMs") else null,
                    row.optJSONObject("plugin")?.let(PluginLogFields::read),
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
