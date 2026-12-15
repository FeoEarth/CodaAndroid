// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.net.InetAddress

/** These checks apply equally to literal URLs, DNS answers, media and script installs. */
internal object SourceAddresses {
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val special = listOf("local", "localhost", "localdomain", "internal", "lan", "home", "home.arpa",
        "arpa", "onion", "invalid", "test", "alt", "corp", "intranet")

    // Synthetic routes must be tied to a canonical DNS name. In particular don't
    // let legacy numeric spellings or a Host header establish a DNS identity.
    fun domain(host: String): Boolean {
        if (host.length !in 3..253 || '.' !in host || host.split('.').any { !label.matches(it) }) return false
        val suffix = host.substringAfterLast('.')
        if (suffix.length < 2 || !(suffix.startsWith("xn--") || suffix.all { it in 'a'..'z' })) return false
        return special.none { host.endsWith(".$it") }
    }

    fun synthetic(address: InetAddress): Boolean {
        val b = address.address
        return b.size == 4 && (b[0].toInt() and 255) == 198 && b[1].toInt() in 18..19
    }

    // No resolver calls when parsing an address. Avoid legacy inet_aton shorthand and octal literals.
    fun literal(value: String): InetAddress? {
        val host = value.removeSurrounding("[", "]")
        if (':' in host) {
            if (host.any { it !in "0123456789abcdefABCDEF:." }) return null
            return runCatching { InetAddress.getByName(host) }.getOrNull()
        }
        if (host.firstOrNull() !in '0'..'9') return null
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { it.toIntOrNull() !in 0..255 || it.toInt().toString() != it }) return null
        return InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
    }

    fun lan(address: InetAddress): Boolean {
        val bytes = address.address
        return if (bytes.size == 4) address.isSiteLocalAddress && bytes.last().toInt() != -1
        else bytes.size == 16 && (bytes.first().toInt() and 0xfe) == 0xfc
    }

    fun privateLiteral(host: String) = literal(host)?.takeIf(::lan)

    fun localName(host: String) = privateLiteral(host) != null || ':' !in host &&
        ('.' !in host || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".internal") ||
            host.endsWith(".home.arpa") || host.endsWith(".home") || host.endsWith(".intranet"))

    fun validHost(host: String): Boolean {
        literal(host)?.let { return publicAddress(it) || lan(it) }
        if (host == "localhost" || host.endsWith(".localhost") || host.length > 253 ||
            host.split('.').any { !label.matches(it) }) return false
        if (host.split('.').all { it.toLongOrNull() != null || it.startsWith("0x") }) return false
        return host.substringAfterLast('.').any { it in 'a'..'z' }
    }

    fun publicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val b = address.address.map { it.toInt() and 255 }
        if (b.size == 4) return !(
            b[0] == 0 || b[0] == 100 && b[1] in 64..127 || b[0] >= 224 ||
                b == listOf(103, 236, 75, 83) || // retired plaintext signer, including DNS aliases
                b[0] == 192 && (b[1] == 0 && b[2] in setOf(0, 2) || b[1] == 88 && b[2] == 99) ||
                b[0] == 198 && (b[1] in 18..19 || b[1] == 51 && b[2] == 100) ||
                b[0] == 203 && b[1] == 0 && b[2] == 113
            )
        // RFC 6052 well-known NAT64 prefix. Apply the IPv4 policy to the
        // embedded destination, including private and retired signer addresses.
        if (b.size == 16 && b.take(4) == listOf(0, 100, 255, 155) && b.subList(4, 12).all { it == 0 })
            return publicAddress(InetAddress.getByAddress(address.address.copyOfRange(12, 16)))
        // Global unicast only, excluding documentation, transition and special-purpose ranges.
        return b.size == 16 && b[0] in 0x20..0x3f &&
            !(b[0] == 0x20 && (b[1] == 2 || b[1] == 1 && (b[2] <= 1 || b[2] == 13 && b[3] == 184))) &&
            !(b[0] == 0x3f && b[1] == 0xff && b[2] < 16)
    }
}
