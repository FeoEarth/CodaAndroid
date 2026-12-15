// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.annotation.StringRes
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import java.security.cert.*
import javax.net.ssl.*

internal enum class TransportPath(@param:StringRes val label: Int, val logName: String) {
    Direct(R.string.diag_path_direct, "直连"), Proxy(R.string.diag_path_proxy, "系统代理"),
    Vpn(R.string.diag_path_vpn, "VPN"), VpnProxy(R.string.diag_path_vpnproxy, "VPN 系统代理"),
    FakeProxy(R.string.diag_path_fakeproxy, "可信代理 Fake-IP"), FakeVpn(R.string.diag_path_fakevpn, "VPN Fake-IP")
}

internal enum class TransportFault(val issue: NetworkIssue, @param:StringRes val label: Int) {
    ProxySelection(NetworkIssue.Proxy, R.string.diag_detail_proxyselection),
    ProxyUnsupported(NetworkIssue.Proxy, R.string.diag_detail_proxyunsupported),
    ProxyDns(NetworkIssue.Proxy, R.string.diag_detail_proxydns),
    ProxyConnect(NetworkIssue.Proxy, R.string.diag_detail_proxyconnect),
    ProxyTimeout(NetworkIssue.Proxy, R.string.diag_detail_proxytimeout),
    ProxyClosed(NetworkIssue.Proxy, R.string.diag_detail_proxyclosed),
    ProxyInvalid(NetworkIssue.Proxy, R.string.diag_detail_proxyinvalid),
    ProxyRejected(NetworkIssue.Proxy, R.string.diag_detail_proxyrejected),
    FakeIp(NetworkIssue.FakeIp, R.string.diag_detail_fakeip),
    DnsBlocked(NetworkIssue.Dns, R.string.diag_detail_dnsblocked),
    DnsLookup(NetworkIssue.Dns, R.string.diag_detail_dnslookup),
    DnsNoAddress(NetworkIssue.Dns, R.string.diag_detail_dns_empty),
    DnsNotFound(NetworkIssue.Dns, R.string.diag_detail_dns_name),
    DnsServer(NetworkIssue.Dns, R.string.diag_detail_dns_server),
    DnsTimeout(NetworkIssue.Dns, R.string.diag_detail_dns_timeout),
    DnsChanged(NetworkIssue.Dns, R.string.diag_detail_dns_changed),
    CertificateExpired(NetworkIssue.Tls, R.string.diag_detail_certificateexpired),
    CertificateEarly(NetworkIssue.Tls, R.string.diag_detail_certificateearly),
    CertificateChain(NetworkIssue.Tls, R.string.diag_detail_certificatechain),
    PeerIdentity(NetworkIssue.Tls, R.string.diag_detail_peeridentity),
    SniRejected(NetworkIssue.Tls, R.string.diag_detail_snirejected),
    AlpnRejected(NetworkIssue.Tls, R.string.diag_detail_alpnrejected),
    TlsVersion(NetworkIssue.Tls, R.string.diag_detail_tlsversion),
    TlsNegotiation(NetworkIssue.Tls, R.string.diag_detail_tlsnegotiation),
    HandshakeClosed(NetworkIssue.Tls, R.string.diag_detail_handshakeclosed),
    HandshakeTimeout(NetworkIssue.Timeout, R.string.diag_detail_handshaketimeout),
    Handshake(NetworkIssue.Tls, R.string.diag_detail_handshake),
    TlsRead(NetworkIssue.Tls, R.string.diag_detail_tlsread),
    Timeout(NetworkIssue.Timeout, R.string.diag_detail_timeout),
    Reset(NetworkIssue.Connection, R.string.diag_detail_reset),
    Closed(NetworkIssue.Connection, R.string.diag_detail_closed),
    RefusedStream(NetworkIssue.Connection, R.string.diag_detail_refusedstream),
    Http2Closed(NetworkIssue.Connection, R.string.diag_detail_http2closed),
    Connection(NetworkIssue.Connection, R.string.diag_detail_connection),
}

/** Only fixed vocabulary crosses the diagnostic boundary, including after R8. */
internal enum class TransportType {
    SSLHandshakeException, SSLPeerUnverifiedException, SSLProtocolException, SSLException,
    CertPathValidatorException, CertPathBuilderException, CertificateExpiredException,
    CertificateNotYetValidException, CertificateException, UnknownHostException,
    PluginTunnelFailure, PluginDnsBlocked, SocketTimeoutException, InterruptedIOException,
    EOFException, ConnectException, SocketException, ProtocolException, IOException,
    ConnectionShutdownException, StreamResetException;

    companion object {
        fun of(t: Throwable): TransportType? = when (t) {
            is javax.net.ssl.SSLHandshakeException -> SSLHandshakeException
            is javax.net.ssl.SSLPeerUnverifiedException -> SSLPeerUnverifiedException
            is javax.net.ssl.SSLProtocolException -> SSLProtocolException
            is javax.net.ssl.SSLException -> SSLException
            is java.security.cert.CertPathValidatorException -> CertPathValidatorException
            is java.security.cert.CertPathBuilderException -> CertPathBuilderException
            is java.security.cert.CertificateExpiredException -> CertificateExpiredException
            is java.security.cert.CertificateNotYetValidException -> CertificateNotYetValidException
            is java.security.cert.CertificateException -> CertificateException
            is org.feoearth.coda.PluginTunnelFailure -> PluginTunnelFailure
            is org.feoearth.coda.PluginDnsBlocked -> PluginDnsBlocked
            is java.net.UnknownHostException -> UnknownHostException
            is java.net.SocketTimeoutException -> SocketTimeoutException
            is java.io.InterruptedIOException -> InterruptedIOException
            is java.io.EOFException -> EOFException
            is java.net.ConnectException -> ConnectException
            is java.net.SocketException -> SocketException
            is java.net.ProtocolException -> ProtocolException
            is java.io.IOException -> when (t.javaClass.name) {
                "okhttp3.internal.http2.ConnectionShutdownException" -> ConnectionShutdownException
                "okhttp3.internal.http2.StreamResetException" -> StreamResetException
                else -> IOException
            }
            else -> null
        }
    }
}

internal data class TransportDiagnosis(
    val fault: TransportFault, val type: TransportType?, val cause: TransportType?,
) {
    val code get() = when (fault.issue) {
        NetworkIssue.Tls -> "tls"
        NetworkIssue.Dns -> "dns"
        NetworkIssue.FakeIp -> "fake-ip"
        NetworkIssue.Proxy -> "proxy"
        NetworkIssue.Timeout -> "timeout"
        else -> "connection"
    }
}

private fun PluginTunnelKind.fault() = when (this) {
    PluginTunnelKind.Selection -> TransportFault.ProxySelection
    PluginTunnelKind.Unsupported -> TransportFault.ProxyUnsupported
    PluginTunnelKind.Resolution -> TransportFault.ProxyDns
    PluginTunnelKind.Connect -> TransportFault.ProxyConnect
    PluginTunnelKind.Timeout -> TransportFault.ProxyTimeout
    PluginTunnelKind.Closed -> TransportFault.ProxyClosed
    PluginTunnelKind.InvalidResponse -> TransportFault.ProxyInvalid
    PluginTunnelKind.Rejected -> TransportFault.ProxyRejected
}

/** Provider-specific messages are inspected locally for standard TLS alerts / errno.
 * No message, certificate name, address, or substring is returned or persisted. */
internal fun diagnoseTransport(error: Throwable, handshaking: Boolean = false): TransportDiagnosis {
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    val type = TransportType.of(error)
    val root = causes.asReversed().firstNotNullOfOrNull(TransportType::of)
    fun has(vararg tokens: String) = causes.any { ex ->
        val text = ex.message?.take(2048) ?: return@any false
        tokens.any { text.contains(it, ignoreCase = true) }
    }
    val tunnel = causes.filterIsInstance<PluginTunnelFailure>().firstOrNull()
    val blocked = causes.filterIsInstance<PluginDnsBlocked>().firstOrNull()
    val resolution = causes.filterIsInstance<SourceDnsFailure>().firstOrNull()
    val handshake = handshaking || causes.any { it is SSLHandshakeException }
    val tls = handshake || causes.any { it is SSLException }
    val fault = when {
        tunnel != null -> tunnel.kind.fault()
        blocked != null -> if (blocked.synthetic) TransportFault.FakeIp else TransportFault.DnsBlocked
        resolution != null -> resolution.fault
        causes.any { it is UnknownHostException } -> TransportFault.DnsLookup
        causes.any { it is CertificateExpiredException } -> TransportFault.CertificateExpired
        causes.any { it is CertificateNotYetValidException } -> TransportFault.CertificateEarly
        causes.any { it is SSLPeerUnverifiedException } || tls && has("no subject alternative", "hostname mismatch", "doesn't match", "does not match") -> TransportFault.PeerIdentity
        causes.any { it is CertificateException || it is CertPathValidatorException || it is CertPathBuilderException } ||
            tls && has("trust anchor", "certification path", "certificate_verify_failed", "certificate verify failed", "unknown ca") -> TransportFault.CertificateChain
        tls && has("unrecognized_name", "unrecognized name", "unrecognised name") -> TransportFault.SniRejected
        tls && has("no_application_protocol", "no application protocol") -> TransportFault.AlpnRejected
        tls && has("protocol_version", "protocol version", "unsupported protocol", "wrong_version_number") -> TransportFault.TlsVersion
        tls && has("handshake_failure", "handshake failure", "no shared cipher") -> TransportFault.TlsNegotiation
        causes.any { it is InterruptedIOException } -> if (handshake) TransportFault.HandshakeTimeout else TransportFault.Timeout
        type == TransportType.ConnectionShutdownException -> TransportFault.Http2Closed
        type == TransportType.StreamResetException && has("REFUSED_STREAM") -> TransportFault.RefusedStream
        has("connection reset", "econnreset", "broken pipe", "epipe") -> if (handshake) TransportFault.HandshakeClosed else TransportFault.Reset
        causes.any { it is EOFException } || has("unexpected end of stream", "unexpected eof", "socket closed",
            "connection closed", "closed by peer", "terminated the handshake", "ssl_error_zero_return") ->
            if (handshake) TransportFault.HandshakeClosed else TransportFault.Closed
        causes.any { it is SSLProtocolException } -> TransportFault.TlsNegotiation
        handshake -> TransportFault.Handshake
        tls -> TransportFault.TlsRead
        else -> TransportFault.Connection
    }
    return TransportDiagnosis(fault, type, root?.takeUnless { it == type })
}
