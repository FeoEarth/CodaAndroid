// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

private val urlPattern = Regex("(?i)(?:https?|ftp|content|file)://\\S+")
private val headerPattern = Regex("""(?i)\b(authorization|proxy-authorization|cookie|set-cookie|x-api-key|x-auth-token)\b["']?\s*[:=]\s*[^\r\n]+""")
private val bearerPattern = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/-]+=*")
private val parameterPattern = Regex("""(?i)(\b(?:access_token|refresh_token|id_token|token|sign|signature|sig|secret|password|passwd|auth|cookie|authorization|api[_-]?key)\b["']?\s*[:=]\s*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s&#"']+)""")
private val fingerprintPattern = Regex("(?i)\\b((?:sha256|commit|version-fingerprint)=)([a-f0-9]{12,64})\\b")
private val longTokenPattern = Regex("[A-Za-z0-9+/=_-]{32,}")

/** Business-facing source errors use these redactions. Diagnostics never store the error text. */
internal fun redactSecrets(text: String): String {
    val urls = text.replace(urlPattern) { match ->
        val raw = match.value.trimEnd(')', ',', ';', '"', '\'', ']')
        val host = runCatching { java.net.URI(raw).host }.getOrNull()
        if (host.isNullOrBlank()) "https://redacted" else "https://$host/…"
    }
    val headers = urls.replace(
        headerPattern,
    ) { "${it.groupValues[1]}=[redacted]" }
    val bearer = headers.replace(bearerPattern) { "Bearer [redacted]" }
    val params = bearer.replace(
        parameterPattern,
    ) { "${it.groupValues[1]}[redacted]" }
    val preserved = mutableMapOf<String, String>()
    val marked = params.replace(fingerprintPattern) { match ->
        val marker = "__SAFE_DIAG_${preserved.size}__"
        preserved[marker] = match.value
        marker
    }
    val redacted = marked.replace(longTokenPattern) { "[redacted ${it.value.length}]" }
    return preserved.entries.fold(redacted) { result, (marker, value) -> result.replace(marker, value) }
}

internal fun anonymousSourceLabel(source: String?): String = source?.takeIf(String::isNotBlank)?.let {
    "src-" + Hashing.sha256Hex(it.toByteArray()).take(12)
} ?: "-"

/** Compatibility for existing source adapters. No additional sink or raw detail retention. */
internal object LxLog {
    fun phase(phase: String, source: String?, detail: String = "") {
        if (!CodaLogger.enabled(LogLevel.ERROR)) return
        val failed = phase == "timeout" || detail == "script-failed"
        CodaLogger.source(source, phase, if (failed) "fail" else "ok")
    }

    fun failure(phase: String, source: String?, error: Throwable) {
        CodaLogger.source(source, phase, "fail", error)
    }
}

internal object LxTrace {
    const val EVENT_LIMIT = 40
    const val DETAIL_LIMIT = 12_000

    // Script callbacks, request errors and provider responses can contain arbitrary user data.
    // Only phases owned by the host and typed failure locations are allowed through.
    internal fun stage(value: String): String = when (value) {
        "callback", "compile-script", "console", "declared", "http", "init", "inspect", "load",
        "match", "music-url", "playback", "playback-runtime", "prefetch", "probe", "recover",
        "rejection", "release", "request", "script", "stream", "switch", "thread", "throttle",
        "timeout", "verify" -> value
        else -> "other"
    }

    @Suppress("UNUSED_PARAMETER")
    fun record(source: String, phase: String, outcome: String, type: String = "", detail: String = "") {
        CodaLogger.source(source, phase, outcome)
    }

    fun failure(source: String, phase: String, error: Throwable) {
        CodaLogger.source(source, phase, "fail", error)
    }

    fun section(): String {
        val history = CodaLogger.sourceHistory()
        if (history.isEmpty()) return "实际音源\n（尚无播放或加载记录）\n"
        return buildString {
            appendLine("实际音源")
            history.forEachIndexed { index, event ->
                append('#').append(index + 1).append(" time=").append(event.atMs)
                append(' ').appendLine(event.detail)
            }
        }
    }
}

/** Time budgets shared by script startup, a single call, and a source query. */
internal object LxBudget {
    const val INIT_MS = 12_000L
    const val CALL_MS = 12_000L
    /** Load plus one request, matching the original imported-source budget. */
    const val IMPORTED_MS = 25_000L
    const val SOURCE_MS = 10_000L
}
