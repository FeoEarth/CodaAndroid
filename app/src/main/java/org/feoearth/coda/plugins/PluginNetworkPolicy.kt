// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import java.net.InetAddress
import java.io.IOException

/** Authorization is checked against the canonical host actually used on the wire. */
internal object PluginNetworkPolicy {
    fun url(
        raw: String, allowed: (String) -> Boolean, exact: Set<String> = emptySet(),
        grants: PluginGrants? = null, media: Boolean = false, downgrade: Boolean = false,
    ): HttpUrl = try {
        authorizedUrl(raw, allowed, exact, grants, media, downgrade)
    } catch (failure: PluginFailure) {
        if (failure.code == "permission-denied") NetworkRequests.blocked(grants, raw)
        throw failure
    }

    private fun authorizedUrl(
        raw: String, allowed: (String) -> Boolean, exact: Set<String>,
        grants: PluginGrants?, media: Boolean, downgrade: Boolean,
    ): HttpUrl {
        val target = parseNetworkAddress(raw) ?: run {
            if (raw.toHttpUrlOrNull()?.let { !SourceAddresses.validHost(it.host) } == true) denied()
            invalid()
        }
        val host = target.host
        if (grants != null && "net" !in grants.permissions) denied()
        val rule = grants?.addresses?.entry(target)
        val literal = SourceAddresses.literal(host)
        val local = rule?.localIp != null
        if (local || SourceAddresses.localName(host)) {
            if (!local || !NetworkSettings.current.local || media && rule?.audio != true) {
                NetworkEvents.record(NetworkIssue.Local)
                denyPlugin("本地服务需开启本地网络并确认具体地址")
            }
        } else {
            val explicit = if (media) rule?.audio else rule?.publicAccess
            if (rule?.publicAccess == false || explicit == false ||
                explicit != true && (!allowed(host) || literal != null && host !in exact)) denied()
        }
        if (!target.isHttps) {
            val compatible = !local && grants != null &&
                (grants.hosts.coversHost(host) || rule?.publicAccess == true)
            val permission = if (media) rule?.audio == true ||
                !downgrade && grants?.dynamicMedia == true && target.dynamicMediaHttp(rule)
            else rule?.cleartext == true
            if (rule?.cleartext == false || local && rule?.cleartext != true ||
                !NetworkSettings.current.allowsHttp(permission, compatible, media)) {
                NetworkEvents.record(NetworkIssue.Http)
                denyPlugin("HTTP 访问已阻止，请检查网络策略和网络地址授权")
            }
            if (media) target.requireCleartextConsent(rule)
        }
        return target
    }

    fun publicAddress(address: InetAddress) = SourceAddresses.publicAddress(address)

    private val dns = PluginRouting.dns

    // Proxy selection happens in the socket factory, after destination resolution.
    val client: OkHttpClient by lazy {
        SharedHttp.base.newBuilder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(true)
            .connectionSpecs(listOf(okhttp3.ConnectionSpec.MODERN_TLS))
            .build()
    }

    /** User-triggered TLS probe. No HTTP message, cookie, token or signing payload. */
    fun verifyTls(endpoint: String, check: () -> Unit) {
        val parsed = signerEndpoint(endpoint) ?: invalid()
        val target = url(endpoint, { it == parsed.host }, setOf(parsed.host))
        check()
        val addresses = dns.lookup(target.host)
        val deadline = System.nanoTime() + 6_000_000_000L
        for ((index, address) in addresses.withIndex()) PluginRouting.sockets.createSocket().use { socket ->
            check()
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0) throw java.net.SocketTimeoutException()
            try {
                socket.connect(java.net.InetSocketAddress(address, target.port),
                    if (index == addresses.lastIndex) left.toInt() else minOf(3000, left.toInt()))
            } catch (e: IOException) {
                if (index == addresses.lastIndex) throw e
                return@use
            }
            check()
            socket.soTimeout = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1).toInt()
            SharedHttp.verifiedTls(client, socket, target).close()
            check()
            return
        }
    }

    /** A single already validated target. The transport cannot be redirected to another URL. */
    fun clientFor(url: HttpUrl, getBody: RequestBody? = null, check: () -> Unit): OkHttpClient =
        clientFor(url, getBody, null, check)

    fun clientFor(url: HttpUrl, getBody: RequestBody?, grant: AddressGrant?, check: () -> Unit): OkHttpClient {
        val builder = client.newBuilder()
        if (url.isHttps && getBody == null && grant?.localIp == null) {
            builder.addNetworkInterceptor { chain ->
                if (chain.request().url != url) denied()
                check()
                chain.proceed(chain.request())
            }
        } else {
            val transport = SourceHttpTransport({ PluginRouting.RoutedSocket(url.scheme) },
                if (url.isHttps) dns else PluginRouting.publicDns, grant = { _, _ -> grant }) { _, _ -> check() }
            builder.addInterceptor { chain ->
                if (chain.request().url != url) denied()
                transport.pluginHop(chain, client, getBody)
            }
        }
        return builder.build()
    }

    private fun invalid(): Nothing = throw PluginFailure("invalid-argument", "插件网址无效")
    private fun denied(): Nothing {
        NetworkEvents.record(NetworkIssue.Permission)
        denyPlugin("插件无权访问此地址")
    }
}
