// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import okhttp3.Request

private val headerName = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+")
private val transportHeaders = setOf(
    "host", "content-length", "transfer-encoding", "accept-encoding", "connection", "upgrade",
    "proxy-authorization", "proxy-connection", "expect", "te", "trailer", PLAYBACK_DATA_SOURCE_CONTEXT_HEADER.lowercase(),
)

/** A script cannot supply pseudo-headers, change framing, or inject a host or proxy identity. */
internal fun scriptHeaderAllowed(name: String): Boolean {
    require(headerName.matches(name))
    return name.lowercase() !in transportHeaders
}

private val sensitiveField = Regex("(?i)token|auth|cookie|session|password|passwd|secret|credential|verifier|api[_-]?key|access[_-]?key|(^|[^a-z0-9])(code|sid|otp|pwd|bearer)($|[^a-z0-9])")

/** Bodies may be binary or encrypted by a script. Never guess that an opaque body is safe. */
internal fun Request.requireCleartextConsent(grant: AddressGrant?, sensitive: Boolean = false) {
    if (url.isHttps) return
    val privateHeader = headers.any { (name, value) ->
        sensitiveField.containsMatchIn(name) || value.startsWith("Bearer ", true) || value.startsWith("Basic ", true) ||
            name.equals("Referer", true) && sensitiveField.containsMatchIn(value)
    }
    url.requireCleartextConsent(grant, sensitive || body != null || privateHeader)
}

internal fun HttpUrl.requireCleartextConsent(grant: AddressGrant?, sensitive: Boolean = false) {
    if (isHttps || grant?.credentials == true && grant.origin == originKey()) return
    if (sensitive || queryParameterNames.any(sensitiveField::containsMatchIn)) {
        NetworkEvents.record(NetworkIssue.Credentials)
        denyPlugin("明文传输凭证或请求正文需要为该地址单独授权")
    }
}
