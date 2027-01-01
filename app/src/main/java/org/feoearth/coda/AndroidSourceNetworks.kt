// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Proxy
import android.net.ProxyInfo
import android.net.RouteInfo
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

internal data class NetworkDescription(val name: String, val proxy: String, val dns: String)

/** No enumeration of underlying networks, process rebinding, custom DNS servers or VPN bypass. */
internal object AndroidSourceNetworks {
    @Volatile private var manager: ConnectivityManager? = null
    val routes = SourceRoutes(::active)

    fun install(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        if (manager != null) return
        // Keep the callback in the app process, never in either isolated JS service.
        try {
            manager = cm
            cm.observeNetworkChanges(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = routes.refresh()
                override fun onLost(network: Network) = routes.refresh()
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = routes.refresh()
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = routes.refresh()
            })
        } catch (_: RuntimeException) {
            manager = null // No way to revoke a stale route, so use only real public DNS.
            routes.refresh()
            return
        }
        // A global proxy change need not alter the default network's LinkProperties.
        // Ignore broadcast extras. Only the current ConnectivityManager state is trusted.
        runCatching {
            ContextCompat.registerReceiver(context.applicationContext, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = routes.refresh()
            }, IntentFilter(Proxy.PROXY_CHANGE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    fun describe(context: Context): NetworkDescription? = try {
        description(context)
    } catch (_: RuntimeException) { null }

    private fun description(context: Context): NetworkDescription? {
        val cm = manager ?: return null
        val network = cm.activeNetwork ?: return null
        val capabilities = cm.getNetworkCapabilities(network) ?: return null
        val properties = cm.getLinkProperties(network) ?: return null
        val name = buildList {
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("Wi-Fi")
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add(context.getString(R.string.diag_link_mobile))
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add(context.getString(R.string.diag_link_ethernet))
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
        }.joinToString(" · ").ifBlank { context.getString(R.string.diag_link_other) }
        val proxy = cm.defaultProxy?.let { if (it.pacFileUrl != android.net.Uri.EMPTY) context.getString(R.string.diag_link_proxy_auto) else context.getString(R.string.diag_link_system_proxy) } ?: context.getString(R.string.diag_link_none)
        return NetworkDescription(name, proxy, properties.dnsServers.mapNotNull { it.hostAddress }.joinToString("、"))
    }

    private fun active(): SourceLink? {
        val cm = manager ?: return null
        return try {
            val network = cm.activeNetwork ?: return null
            if (cm.boundNetworkForProcess?.let { it != network } == true) return null
            val capabilities = cm.getNetworkCapabilities(network) ?: return null
            val properties = cm.getLinkProperties(network) ?: return null
            val vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            val configured = cm.defaultProxy
            val proxy = endpoint(configured)
            val gateway = if (configured == null && properties.httpProxy == null &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) defaultGateway(properties) else null
            val identity = SourceLinkId(network.networkHandle, vpn, proxy,
                vpn && proxy != null && proxy == endpoint(properties.httpProxy),
                config(properties.dnsServers, configured, gateway).let {
                    if (Build.VERSION.SDK_INT >= 28) it.copy(privateDns = properties.isPrivateDnsActive,
                        privateServer = properties.privateDnsServerName) else it
                })
            if (cm.activeNetwork != network) return null
            object : SourceLink {
                override val id = identity
                private fun ensureDefault() {
                    if (cm.activeNetwork != network || cm.boundNetworkForProcess?.let { it != network } == true)
                        throw SourceDnsFailure(TransportFault.DnsChanged)
                }
                override fun resolve(host: String): List<InetAddress> {
                    ensureDefault()
                    // A recovered synthetic answer must still be confirmed against this network.
                    // Read netd's normal cache instead of repeating InetAddress's stale negative hit.
                    val answers = if (Build.VERSION.SDK_INT >= 29 && PluginRouting.requestTrace()?.retriedDns == true)
                        AndroidDnsRetry.lookup(network, host, fresh = false)
                    else network.getAllByName(host).toList()
                    ensureDefault()
                    return answers
                }
                override fun retryResolve(host: String, systemDns: Boolean): List<InetAddress> {
                    ensureDefault()
                    val answers = if (Build.VERSION.SDK_INT >= 29)
                        AndroidDnsRetry.lookup(network.takeUnless { systemDns }, host)
                    else network.getAllByName(host).toList()
                    ensureDefault()
                    return answers
                }
                override fun routes(address: InetAddress) = (vpn || id.viaGateway) &&
                    carries(properties, address, viaGateway = id.viaGateway)
                override fun bind(socket: Socket) {
                    try {
                        ensureDefault()
                        network.bindSocket(socket)
                    } catch (error: SourceDnsFailure) {
                        throw error
                    } catch (error: IOException) {
                        throw PluginDnsBlocked(true, "无法将连接绑定到当前网络").apply { initCause(error) }
                    } catch (error: SecurityException) {
                        throw PluginDnsBlocked(true, "系统拒绝了当前网络的连接绑定").apply { initCause(error) }
                    }
                }
            }
        } catch (_: RuntimeException) { null }
    }

    /** Transparent routers advertise no Android VPN or proxy. Require an unambiguous IPv4 default
     * gateway on this interface. An on-link destination must never become a gateway route. */
    internal fun defaultGateway(properties: LinkProperties): InetAddress? {
        val device = properties.interfaceName?.takeIf { it.isNotBlank() } ?: return null
        val route = properties.routes.singleOrNull { it.isDefaultRoute && it.destination.address is Inet4Address }
            ?: return null
        if (route.`interface` != device || Build.VERSION.SDK_INT >= 33 && route.type != RouteInfo.RTN_UNICAST) return null
        return route.gateway?.takeIf { it is Inet4Address && !it.isAnyLocalAddress && !it.isLoopbackAddress &&
            !it.isMulticastAddress && !SourceAddresses.synthetic(it) }
    }

    /** VPNs may advertise split routes. A transparent gateway must use the default route itself. */
    internal fun carries(properties: LinkProperties, address: InetAddress, viaGateway: Boolean = false): Boolean {
        val device = properties.interfaceName?.takeIf { it.isNotBlank() } ?: return false
        val matching = properties.routes.filter { it.matches(address) }
        val longest = matching.maxOfOrNull { it.destination.prefixLength } ?: return false
        if (viaGateway && (longest != 0 || defaultGateway(properties) == null)) return false
        return matching.filter { it.destination.prefixLength == longest }.all {
            it.`interface` == device && (Build.VERSION.SDK_INT < 33 || it.type == RouteInfo.RTN_UNICAST)
        }
    }

    internal fun config(dns: List<InetAddress>, proxy: ProxyInfo?, gateway: InetAddress? = null) = SourceLinkConfig(
        dns.toList(), proxy?.host, proxy?.port, proxy?.exclusionList?.toList().orEmpty(), proxy?.pacFileUrl?.toString(),
        gateway = gateway,
    )

    // A PAC result or proxy DNS name may change its destination after consent.
    // Only static, numeric OS endpoints can be trusted for delegated resolution.
    internal fun endpoint(info: ProxyInfo?): InetSocketAddress? {
        val host = info?.host?.removeSurrounding("[", "]") ?: return null
        if (info.pacFileUrl != android.net.Uri.EMPTY || info.port !in 1..65535) return null
        val literal = if (':' in host) host.matches(Regex("[a-fA-F0-9:]+"))
            else host.split('.').let { parts ->
                parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it }
            }
        if (!literal) return null
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
        if (address.isAnyLocalAddress || address.isMulticastAddress || SourceAddresses.synthetic(address)) return null
        return InetSocketAddress(address, info.port)
    }
}
