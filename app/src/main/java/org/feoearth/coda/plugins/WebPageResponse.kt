// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.webkit.WebResourceResponse
import okhttp3.Response
import java.io.ByteArrayInputStream

internal fun Response.webPageResponse(): WebResourceResponse {
    val type = body?.contentType()
    val returned = headers.names().filter { it.lowercase() !in
        setOf("set-cookie", "set-cookie2", "connection", "transfer-encoding", "content-encoding", "content-length") }
        .associateWith { headers(it).joinToString(", ") }.toMutableMap()
    // An additional policy intersects the site's policy. WebSocket and worker
    // requests are not covered by WebViewClient's per-request authorization.
    val csp = returned.keys.firstOrNull { it.equals("Content-Security-Policy", true) }
        ?: "Content-Security-Policy"
    val connections = if (request.url.isHttps) "https:" else "https: http:"
    returned[csp] = listOfNotNull(returned[csp],
        "connect-src $connections; worker-src 'none'; object-src 'none'").joinToString(", ")
    returned["X-DNS-Prefetch-Control"] = "off"
    val bytes = body?.source()?.let {
        require(!it.request(8L * 1024 * 1024 + 1))
        it.readByteArray()
    } ?: byteArrayOf()
    return WebResourceResponse(type?.let { "${it.type}/${it.subtype}" } ?: "application/octet-stream",
        type?.charset()?.name(), code, "Response", returned, ByteArrayInputStream(bytes))
}
