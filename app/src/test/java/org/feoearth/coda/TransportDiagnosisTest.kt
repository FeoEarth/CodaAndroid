// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException

class TransportDiagnosisTest {
    @Test fun retainsOnlyClassifiedHandshakeEvidenceThroughPersistence() {
        val trace = PluginRequestTrace("demo", "recommendations@1.getRecommendedCollections")
        trace.target("https://api.example.org/login?state=private".toHttpUrl())
        trace.routeSelected(InetSocketAddress(InetAddress.getByName("198.18.1.2"), 443), true, true)
        trace.stage = "TLS"
        trace.failed(SSLHandshakeException("code=private").apply {
            initCause(CertPathValidatorException("token=private"))
        })
        val event = trace.finish(PluginFailure("network", "private"))
        val log = PluginLogFields.create(null, PluginStage.Transfer, PluginOutcome.Failed, event.operation, network = event)
        val json = log.json().toString()
        assertFalse(json.contains("private"))
        assertFalse(json.contains("198.18."))
        val row = PluginLogFields.read(JSONObject(json))
        assertEquals("tls", row.code)
        assertEquals("SSLHandshakeException", row.exception)
        assertEquals(TransportFault.CertificateChain, row.fault)
        assertEquals(TransportType.CertPathValidatorException, row.cause)
        assertEquals("可信代理 Fake-IP IPv4 新建", row.route)
        assertNull(PluginLogFields.read(log.json().put("fault", "private")).fault)
    }

    @Test fun closedTunnelHandshakeOnlyReportsConfiguredProtocols() {
        val trace = PluginRequestTrace("demo", "test")
        val request = Request.Builder().url("https://api.example.org/").build()
        val call = OkHttpClient().newCall(request)
        trace.target(request.url)
        trace.protocols = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        trace.routeSelected(InetSocketAddress(InetAddress.getByName("198.18.1.2"), 443), true, true)
        trace.secureConnectStart(call)
        val event = trace.finish(SSLHandshakeException("opaque").apply { initCause(EOFException()) })
        val row = PluginLogFields.create(null, PluginStage.Transfer, PluginOutcome.Failed, network = event)
        assertEquals("TLS", row.phase)
        assertEquals(TransportFault.HandshakeClosed, row.fault)
        assertEquals("可信代理 Fake-IP IPv4 新建 配置 h2+http/1.1", PluginLogFields.read(row.json()).route)
        assertNull(PluginLogFields.read(row.json().put("route", row.route + " private")).route)
    }

    @Test fun separatesProxyRoutingHandshakeAndResponseFailuresWithoutGuessingThePeer() {
        val cases = listOf(
            PluginTunnelFailure(PluginTunnelKind.Rejected, 407) to TransportFault.ProxyRejected,
            PluginTunnelFailure(PluginTunnelKind.Timeout, cause = SocketTimeoutException()) to TransportFault.ProxyTimeout,
            PluginDnsBlocked(true) to TransportFault.FakeIp,
            UnknownHostException("something") to TransportFault.DnsLookup,
            SSLHandshakeException("TLSV1_ALERT_NO_APPLICATION_PROTOCOL") to TransportFault.AlpnRejected,
            SSLHandshakeException("TLSV1_ALERT_PROTOCOL_VERSION") to TransportFault.TlsVersion,
            SSLProtocolException("TLSV1_UNRECOGNIZED_NAME") to TransportFault.SniRejected,
            SSLHandshakeException("alert handshake failure") to TransportFault.TlsNegotiation,
            SSLHandshakeException("unknown reason") to TransportFault.Handshake,
            SSLHandshakeException("opaque").apply { initCause(CertificateExpiredException()) } to TransportFault.CertificateExpired,
            SSLPeerUnverifiedException("opaque") to TransportFault.PeerIdentity,
            SSLHandshakeException("opaque").apply { initCause(EOFException()) } to TransportFault.HandshakeClosed,
            IOException("unexpected end of stream on https://secret.example") to TransportFault.Closed,
        )
        cases.forEach { (error, expected) -> assertEquals(expected, diagnoseTransport(error).fault) }
        assertEquals(TransportFault.HandshakeClosed, diagnoseTransport(EOFException(), handshaking = true).fault)
        assertEquals(TransportFault.Closed, diagnoseTransport(EOFException()).fault)
        assertEquals(TransportFault.HandshakeTimeout, diagnoseTransport(SocketTimeoutException(), handshaking = true).fault)
    }
}
