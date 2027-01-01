// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates TV-approved LAN access to sanitized diagnostic logs and diagnostic bundle exports.
 * Each paired device must receive explicit TV-side approval ([TvPendingApproval.DiagnosticsAccess])
 * before reading log entries or downloading bundles; grants expire automatically after [DEFAULT_GRANT_TTL_MS].
 */
internal class TvRemoteDiagnostics(private val app: Context) {
    private val grants = ConcurrentHashMap<String, Long>()

    fun grantAccess(deviceId: String, ttlMs: Long = DEFAULT_GRANT_TTL_MS) {
        val expiresAt = System.currentTimeMillis() + ttlMs.coerceIn(60_000L, MAX_GRANT_TTL_MS)
        grants[deviceId] = expiresAt
        CodaLogger.event(LogModule.TV, "connect.diagnostics.granted", value = ttlMs / 1000L)
    }

    fun hasAccess(deviceId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val expiresAt = grants[deviceId] ?: return false
        if (expiresAt <= nowMs) {
            grants.remove(deviceId, expiresAt)
            return false
        }
        return true
    }

    fun remainingSeconds(deviceId: String, nowMs: Long = System.currentTimeMillis()): Long {
        val expiresAt = grants[deviceId] ?: return 0L
        val left = (expiresAt - nowMs) / 1000L
        if (left <= 0L) {
            grants.remove(deviceId, expiresAt)
            return 0L
        }
        return left
    }

    fun revokeAccess(deviceId: String) {
        if (grants.remove(deviceId) != null) {
            CodaLogger.event(LogModule.TV, "connect.diagnostics.revoked")
        }
    }

    fun revokeAll() {
        if (grants.isNotEmpty()) {
            grants.clear()
            CodaLogger.event(LogModule.TV, "connect.diagnostics.revoked_all")
        }
    }

    suspend fun buildSummaryJson(deviceId: String): JSONObject {
        CodaLogger.awaitReady()
        DiagnosticEnvironment.captureTvProfile(app)
        val config = CodaLogger.config.value
        val usage = runCatching { CodaLogger.usage() }.getOrNull()
        val env = JSONObject()
        DiagnosticEnvironment.fields().forEach { (k, v) -> env.put(k, v) }
        val granted = hasAccess(deviceId)
        return JSONObject()
            .put("ok", true)
            .put("mode", config.mode.name)
            .put("untilMs", config.untilMs)
            .put("retentionDays", config.retentionDays)
            .put("diskMiB", config.diskMiB)
            .put("bufferKiB", config.bufferKiB)
            .put("diskBytes", usage?.diskBytes ?: 0L)
            .put("bufferBytes", usage?.bufferBytes ?: 0L)
            .put("dropped", usage?.dropped ?: 0L)
            .put("accessGranted", granted)
            .put("accessRemainingSeconds", if (granted) remainingSeconds(deviceId) else 0L)
            .put("environment", env)
    }

    suspend fun readEntriesJson(
        query: String?,
        moduleName: String?,
        levelName: String?,
        sinceMinutes: Long,
        limit: Int,
        offset: Int,
    ): JSONObject {
        CodaLogger.awaitReady()
        val filter = buildFilter(query, moduleName, levelName, sinceMinutes)
        val safeLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        val rows = if (safeOffset == 0 && sinceMinutes <= 0L && query.isNullOrBlank() && moduleName.isNullOrBlank() && levelName.isNullOrBlank()) {
            CodaLogger.readLive(filter, safeLimit + 1)
        } else {
            CodaLogger.read(filter, safeLimit + 1, safeOffset)
        }
        val hasOlder = rows.size > safeLimit
        val items = JSONArray()
        for (entry in rows.take(safeLimit)) {
            items.put(
                JSONObject()
                    .put("atMs", entry.atMs)
                    .put("module", entry.module.name)
                    .put("moduleTitle", entry.module.title)
                    .put("level", entry.level.name)
                    .put("name", entry.name)
                    .put("value", entry.value ?: JSONObject.NULL)
                    .put("elapsedMs", entry.elapsedMs ?: JSONObject.NULL)
                    .put("traceId", entry.traceId)
                    .put("spanId", entry.spanId)
                    .put("parentId", entry.parentId ?: JSONObject.NULL)
                    .put("description", entry.description)
                    .put("text", entry.text()),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("count", items.length())
            .put("hasOlder", hasOlder)
            .put("offset", safeOffset)
            .put("entries", items)
    }

    suspend fun exportToStream(
        format: LogFormat,
        output: OutputStream,
        query: String?,
        moduleName: String?,
        levelName: String?,
        sinceMinutes: Long,
    ): Int {
        CodaLogger.awaitReady()
        DiagnosticEnvironment.captureTvProfile(app)
        val filter = buildFilter(query, moduleName, levelName, sinceMinutes)
        val count = CodaLogger.export(format, output, filter)
        CodaLogger.event(LogModule.TV, "connect.diagnostics.export", value = count.toLong())
        return count
    }

    fun updateLogMode(modeName: String, minutes: Int): JSONObject {
        val target = LogMode.entries.firstOrNull { it.name.equals(modeName.trim(), ignoreCase = true) }
            ?: return JSONObject().put("ok", false).put("error", "不支持的日志模式")
        val clampedMinutes = if (target == LogMode.DETAILED) minutes.coerceIn(0, 120) else 0
        CodaLogger.setMode(target, clampedMinutes)
        CodaLogger.event(LogModule.TV, "connect.diagnostics.mode", value = target.ordinal.toLong())
        return JSONObject()
            .put("ok", true)
            .put("mode", target.name)
            .put("untilMs", CodaLogger.config.value.untilMs)
    }

    private fun buildFilter(
        query: String?,
        moduleName: String?,
        levelName: String?,
        sinceMinutes: Long,
    ): LogFilter {
        val module = moduleName?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            LogModule.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        }
        val level = levelName?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            LogLevel.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        }
        val now = System.currentTimeMillis()
        val since = if (sinceMinutes > 0L) (now - sinceMinutes.coerceAtMost(90L * 24L * 60L) * 60_000L).coerceAtLeast(0L) else 0L
        return LogFilter(
            query = query.orEmpty().trim().take(100),
            module = module,
            level = level,
            sinceMs = since,
            untilMs = now,
        )
    }

    companion object {
        const val DEFAULT_GRANT_TTL_MS = 15 * 60_000L
        const val MAX_GRANT_TTL_MS = 60 * 60_000L

        fun parseFormat(raw: String?): LogFormat = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "txt" -> LogFormat.TXT
            "jsonl" -> LogFormat.JSONL
            else -> LogFormat.ZIP
        }
    }
}
