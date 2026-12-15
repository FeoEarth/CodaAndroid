// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import okhttp3.Request
import java.io.IOException

// Only the host media reader can use this grant. Public DNS and socket checks still run
// at connection time. IP literals, other ports and LAN pins need separate authorization.
internal fun HttpUrl.dynamicMediaHttp(rule: AddressGrant?): Boolean =
    !isHttps && port == 80 && rule?.localIp == null && rule?.publicAccess != false &&
        rule?.cleartext != false && rule?.audio != false && SourceAddresses.domain(host)

// Local OkHttp metadata only. After TLS, a redirect chain cannot bootstrap
// permission for a plaintext destination from the dynamic media grant.
internal object SecureMediaOrigin

internal fun Request.Builder.afterSecureMedia(secure: Boolean) = apply {
    if (secure) tag(SecureMediaOrigin::class.java, SecureMediaOrigin)
}

/** Build from scratch on both transports. Never copy a cookie, authorization, source
 * context, script header or upload body into a player or download request. */
internal fun Request.mediaRead(): Request {
    if (method != "GET" || body != null) throw IOException("音频请求只允许读取")
    val safe = Request.Builder().url(url).header("Accept-Encoding", "identity")
        .header("User-Agent", "Coda Android")
        .afterSecureMedia(tag(SecureMediaOrigin::class.java) != null)
    header("Range")?.let { safe.header("Range", it) }
    header("If-Range")?.let { safe.header("If-Range", it) }
    return safe.build()
}
