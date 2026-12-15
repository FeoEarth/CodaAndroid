// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

/** One origin. A null attribute inherits the caller's existing scope. False is a remembered refusal.
 * A private DNS name is pinned to one user-reviewed literal, never to its next DNS answer. */
internal data class AddressGrant(
    val origin: String,
    val publicAccess: Boolean? = null,
    val localIp: String? = null,
    val cleartext: Boolean? = null,
    val audio: Boolean? = null,
    val credentials: Boolean = false,
) {
    val target = requireNotNull(networkOrigin(origin))
    init {
        require(target.originKey() == origin)
        require(!target.isHttps || cleartext == null && !credentials)
        require(!credentials || cleartext == true)
        require(localIp == null || publicAccess != true)
        require(localIp == null || SourceAddresses.privateLiteral(localIp) != null &&
            (SourceAddresses.literal(target.host) == null || target.host == localIp))
        require(publicAccess != true || !SourceAddresses.localName(target.host))
    }

    fun encode() = JSONObject().put("origin", origin).put("public", publicAccess).put("local", localIp)
        .put("http", cleartext).put("audio", audio).put("credentials", credentials)

    companion object {
        fun allow(url: HttpUrl, audio: Boolean? = null): AddressGrant {
            val privateIp = SourceAddresses.privateLiteral(url.host)
            return AddressGrant(url.originKey(), publicAccess = !SourceAddresses.localName(url.host),
                localIp = url.host.takeIf { privateIp != null }, cleartext = true.takeUnless { url.isHttps }, audio = audio)
        }

        fun deny(origin: String) = AddressGrant(origin, publicAccess = false, audio = false)
    }
}

internal typealias AddressBook = Map<String, AddressGrant>

internal fun AddressBook.encodeAddresses() = JSONArray(values.map(AddressGrant::encode))

internal fun JSONArray.readAddresses(): AddressBook = objects().map { row ->
    AddressGrant(row.getString("origin"), row.opt("public") as? Boolean, row.opt("local") as? String,
        row.opt("http") as? Boolean, row.opt("audio") as? Boolean, row.optBoolean("credentials"))
}.associateBy { it.origin }

internal fun AddressBook.changed(grant: AddressGrant) = this + (grant.origin to grant)

// Revoking a source or plugin must never discard explicit refusals. A removed pin cannot
// fall back to a public DNS answer, even after the parent permission is enabled again.
internal fun AddressBook.refusals(): AddressBook = buildMap {
    for ((origin, grant) in this@refusals) {
        if (grant.publicAccess == false || grant.localIp != null) put(origin, AddressGrant.deny(origin))
        else if (grant.cleartext == false || grant.audio == false) put(origin, AddressGrant(origin,
            cleartext = false.takeIf { grant.cleartext == false }, audio = false.takeIf { grant.audio == false }))
    }
}

internal fun AddressBook.entry(url: HttpUrl): AddressGrant? = if (isEmpty()) null else get(url.originKey())

internal fun HttpUrl.originKey() = newBuilder().encodedPath("/").query(null).fragment(null).build()
    .toString().removeSuffix("/")

/** Bare names and bracketed IPv6 default to HTTP, including port 80. Display the canonical
 * result before saving. Paths, fragments and query parameters never enter the permission store. */
internal fun networkOrigin(input: String, defaultScheme: String = "http"): HttpUrl? =
    parseNetworkAddress(input, defaultScheme)?.newBuilder()?.encodedPath("/")?.query(null)?.fragment(null)?.build()

internal fun parseNetworkAddress(input: String, defaultScheme: String? = null): HttpUrl? {
    val raw = if (defaultScheme == null) input else input.trim()
    if (raw.isEmpty() || defaultScheme != null && raw.length > 16384 ||
        raw.any { it.isISOControl() || it == '\\' }) return null
    val first = raw.takeWhile { it !in "/?#" }
    val full = when {
        first.endsWith(':') && raw.startsWith("$first//") -> raw
        defaultScheme == null -> return null
        first.count { it == ':' } > 1 && !first.startsWith("[") ->
            "$defaultScheme://[$first]" + raw.drop(first.length)
        else -> "$defaultScheme://$raw"
    }
    val authority = full.substringAfter("://").takeWhile { it !in "/?#" }
    if (authority.isEmpty() || authority.endsWith(':') || authority.any { it in "@%* " }) return null
    // OkHttp also accepts a leading '+' in ports. Only accept decimal digits.
    val port = authority.substringAfterLast(']').substringAfterLast(':', "")
    if (port.any { it !in '0'..'9' }) return null
    val url = full.toHttpUrlOrNull() ?: return null
    if (!SourceAddresses.validHost(url.host)) return null
    return url
}

internal fun Set<String>.coversHost(host: String) = host in this ||
    (SourceAddresses.literal(host) == null && any {
        it == "*" || it.startsWith("*.") && (host == it.drop(2) || host.endsWith(it.drop(1)))
    })

/** Only legacy, verified host names, never wildcards, IP addresses or new ports. */
internal fun migratePluginAddresses(hosts: Set<String>, api: Set<String>, media: Set<String>): AddressBook = buildMap {
    for (host in api + media) {
        val url = networkOrigin(host) ?: continue
        if (url.host != host || url.port != 80 || !SourceAddresses.domain(host)) continue
        val http = true.takeIf { host in api && hosts.coversHost(host) }
        val audio = true.takeIf { host in media }
        if (http != null || audio != null) put(url.originKey(), AddressGrant(url.originKey(), cleartext = http, audio = audio))
    }
}

internal fun AddressGrant.localDestination(resolver: (String) -> List<InetAddress>): InetAddress {
    val expected = localIp?.let(SourceAddresses::privateLiteral) ?: throw PluginDnsBlocked(false)
    if (!NetworkSettings.current.local) denyPlugin("本地网络访问已关闭")
    val addresses = SourceAddresses.literal(target.host)?.let(::listOf) ?: resolver(target.host)
    if (expected !in addresses || addresses.any { !SourceAddresses.lan(it) }) {
        NetworkEvents.record(NetworkIssue.Local)
        denyPlugin("本地服务地址发生变化，请重新确认网络地址授权")
    }
    return InetAddress.getByAddress(target.host, expected.address)
}
