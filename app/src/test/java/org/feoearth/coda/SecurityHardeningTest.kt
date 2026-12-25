// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import com.whl.quickjs.wrapper.QuickJSContext
import com.whl.quickjs.wrapper.QuickJSException
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.bouncycastle.asn1.ASN1EncodableVector
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERTaggedObject
import org.bouncycastle.asn1.DERUTCTime
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.Socket
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import java.util.Base64
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class SecurityHardeningTest {
    // Public test certificates from OkHttp CVE-2026-111943 (emSign Root TLS CA - G3 and compromised
    // EM OV TLS CA - G3C whose secp384r1 private key was 4).
    private val emsignRootPem = """
        -----BEGIN CERTIFICATE-----
        MIICKTCCAa+gAwIBAgIQDnYGcvFDRZ/I/gqwvAXjlDAKBggqhkjOPQQDAzBWMQsw
        CQYDVQQGEwJJTjElMCMGA1UECgwcZU11ZGhyYSBUZWNobm9sb2dpZXMgTGltaXRl
        ZDEgMB4GA1UEAwwXZW1TaWduIFJvb3QgVExTIENBIC0gRzMwHhcNMjQwMjA4MDgx
        OTMyWhcNNDkwMjA3MDgxOTMyWjBWMQswCQYDVQQGEwJJTjElMCMGA1UECgwcZU11
        ZGhyYSBUZWNobm9sb2dpZXMgTGltaXRlZDEgMB4GA1UEAwwXZW1TaWduIFJvb3Qg
        VExTIENBIC0gRzMwdjAQBgcqhkjOPQIBBgUrgQQAIgNiAARfD9w/q1cWxL6D9bMG
        H6CQ4u+gAV6GN9s+PwQx9Bl4hC+0iU8QOk8mWO/RwXQy10DCSxT8vSIJClHKp+Ao
        4qJKdYeV0SwZ7LMQziyLfxIUOY6Grja/sQFwLKYf8EdDXAyjQjBAMB0GA1UdDgQW
        BBThOqshfPHjTVSu1HK3/YtZQiCQVDAOBgNVHQ8BAf8EBAMCAQYwDwYDVR0TAQH/
        BAUwAwEB/zAKBggqhkjOPQQDAwNoADBlAjBhCFTkly7Yl7+s4hiw+k6ZJTXT2AiI
        rvmsmfqPr5E7ecwXb6kXA5LTFd6rjwTuV3sCMQC9w6ZSbVq1mveMO6dKFziOzClT
        KCT2RFT6yXtq6nzgRICgBmiXbJAXsmZ8yAwjyWc=
        -----END CERTIFICATE-----
    """.trimIndent()

    private val compromisedIntermediatePem = """
        -----BEGIN CERTIFICATE-----
        MIIDaDCCAu6gAwIBAgIPKWkmwiejoVJjkrGUgqUEMAoGCCqGSM49BAMDMFYxCzAJ
        BgNVBAYTAklOMSUwIwYDVQQKDBxlTXVkaHJhIFRlY2hub2xvZ2llcyBMaW1pdGVk
        MSAwHgYDVQQDDBdlbVNpZ24gUm9vdCBUTFMgQ0EgLSBHMzAeFw0yNTA0MzAxNTM3
        NDFaFw00MDA0MjgxODMwMDBaMEAxCzAJBgNVBAYTAlVTMRQwEgYDVQQKDAtlTXVk
        aHJhIEluYzEbMBkGA1UEAwwSRU0gT1YgVExTIENBIC0gRzNDMHYwEAYHKoZIzj0C
        AQYFK4EEACIDYgAEE4JRzVKskpjByKrZdzId65fnCb0LTKCspV3IrVHc/J0ViaFZ
        fjpRIOHv1jHGPhg1ysrimGmmLhYx6KKBgatWYW3EXZGKvAnzqw5jz3kqpNztc4e+
        N7ulaVSfHAKycO1no4IBljCCAZIwHwYDVR0jBBgwFoAU4TqrIXzx401UrtRyt/2L
        WUIgkFQwHQYDVR0OBBYEFDTq6gzryQra+dDF4u2beMmHnhtsMB0GA1UdJQQWMBQG
        CCsGAQUFBwMBBggrBgEFBQcDAjBdBgNVHSAEVjBUMDkGCysGAQQBg44hAQABMCow
        KAYIKwYBBQUHAgEWHGh0dHA6Ly9yZXBvc2l0b3J5LmVtc2lnbi5jb20wDQYLKwYB
        BAGDjiEBAm4wCAYGZ4EMAQICMHUGCCsGAQUFBwEBBGkwZzAkBggrBgEFBQcwAYYY
        aHR0cDovL29jc3AtYy5lbXNpZ24uY29tMD8GCCsGAQUFBzAChjNodHRwOi8vcmVw
        b3NpdG9yeS5lbXNpZ24uY29tL2NlcnRzL0VNT1ZUTFNDQUczQy5wN2MwNwYDVR0f
        BDAwLjAsoCqgKIYmaHR0cDovL2NybC5lbXNpZ24uY29tLz9yb290dGxzY2FnMy5j
        cmwwDgYDVR0PAQH/BAQDAgEGMBIGA1UdEwEB/wQIMAYBAf8CAQAwCgYIKoZIzj0E
        AwMDaAAwZQIxAMSZt2xsPeumRdeSMSQ3CbzIZeQ/q7GDCWfeE1Pq+mhgA6gRM44c
        NVF3xJ+wsxJk+wIwFJbaDMokD8Ei6eNOiA8yUMYvfzQyngmrhZQMdPCK1SewrR79
        4rSb9vGqxZzelQth
        -----END CERTIFICATE-----
    """.trimIndent()

    private fun parsePemCert(pem: String): X509Certificate {
        val der = Base64.getDecoder().decode(
            pem.lineSequence().filterNot { it.startsWith("-----") }.joinToString("")
        )
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    private fun ecKeyPair(curve: String = "secp256r1"): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    private fun signLeafCertificate(
        host: String,
        leafPublicKey: ByteArray,
        issuerName: X500Name,
        issuerPrivateKey: java.security.PrivateKey,
        sigOid: String,
        sigAlg: String,
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val sigAlgId = DERSequence(ASN1ObjectIdentifier(sigOid))
        val sanSeq = DERSequence(DERTaggedObject(false, 2, DEROctetString(host.toByteArray(Charsets.US_ASCII))))
        val sanExt = DERSequence(ASN1EncodableVector().apply {
            add(ASN1ObjectIdentifier("2.5.29.17"))
            add(DEROctetString(sanSeq.encoded))
        })
        val tbs = DERSequence(ASN1EncodableVector().apply {
            add(DERTaggedObject(true, 0, ASN1Integer(2))) // v3
            add(ASN1Integer(BigInteger.valueOf(now)))
            add(sigAlgId)
            add(issuerName)
            add(DERSequence(ASN1EncodableVector().apply {
                add(DERUTCTime(Date(now - 3_600_000L)))
                add(DERUTCTime(Date(now + 86_400_000L)))
            }))
            add(X500Name("CN=$host"))
            add(SubjectPublicKeyInfo.getInstance(leafPublicKey))
            add(DERTaggedObject(true, 3, DERSequence(sanExt)))
        }).encoded

        val sigBytes = Signature.getInstance(sigAlg).run {
            initSign(issuerPrivateKey)
            update(tbs)
            sign()
        }
        val certDer = DERSequence(ASN1EncodableVector().apply {
            add(org.bouncycastle.asn1.ASN1Primitive.fromByteArray(tbs))
            add(sigAlgId)
            add(DERBitString(sigBytes))
        }).encoded
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun sslContexts(
        serverKey: java.security.PrivateKey,
        serverChain: Array<java.security.cert.Certificate>,
        trustedRoot: X509Certificate,
    ): Pair<SSLContext, Pair<SSLContext, X509TrustManager>> {
        val password = "changeit".toCharArray()
        val serverKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, password)
            setKeyEntry("server", serverKey, password, serverChain)
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(serverKs, password)
        }
        val serverCtx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }

        val trustKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, password)
            setCertificateEntry("root", trustedRoot)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustKs)
        }
        val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().single()
        val clientCtx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
        return serverCtx to (clientCtx to trustManager)
    }

    @Test fun compromisedIntermediateIsRejectedByVerifiedTlsAndOkHttp() {
        val root = parsePemCert(emsignRootPem)
        val intermediate = parsePemCert(compromisedIntermediatePem)
        assertThrows(SSLPeerUnverifiedException::class.java) {
            SharedHttp.rejectCompromisedPeerCertificates(arrayOf(intermediate))
        }
        SharedHttp.rejectCompromisedPeerCertificates(arrayOf(root))

        val secp384r1 = AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec("secp384r1"))
            getParameterSpec(ECParameterSpec::class.java)
        }
        val compromisedKey = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger.valueOf(4), secp384r1))
        val leafKeys = ecKeyPair()
        val leaf = signLeafCertificate(
            host = "bank.secure",
            leafPublicKey = leafKeys.public.encoded,
            issuerName = X500Name.getInstance(intermediate.subjectX500Principal.encoded),
            issuerPrivateKey = compromisedKey,
            sigOid = "1.2.840.10045.4.3.3", // ecdsa-with-SHA384
            sigAlg = "SHA384withECDSA",
        )
        val (serverCtx, clientPair) = sslContexts(leafKeys.private, arrayOf(leaf, intermediate), root)
        val (clientCtx, trustManager) = clientPair

        val server = serverCtx.serverSocketFactory.createServerSocket(0, 8, InetAddress.getLoopbackAddress()) as SSLServerSocket
        val executor = Executors.newSingleThreadExecutor()
        try {
            val acceptLoop = executor.submit {
                repeat(2) {
                    runCatching {
                        (server.accept() as javax.net.ssl.SSLSocket).use { sock ->
                            sock.startHandshake()
                        }
                    }
                }
            }
            val client = OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress())
                })
                .sslSocketFactory(clientCtx.socketFactory, trustManager)
                .build()

            // 1. Direct SharedHttp.verifiedTls (used by SourceHttpTransport / HttpCore5 & TLS probes)
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { raw ->
                assertThrows(SSLException::class.java) {
                    SharedHttp.verifiedTls(client, raw, "https://bank.secure:${server.localPort}/".toHttpUrl())
                }
            }

            // 2. Pooled OkHttp 4.12.1 call
            assertThrows(SSLException::class.java) {
                client.newCall(Request.Builder().url("https://bank.secure:${server.localPort}/").build()).execute()
            }
            acceptLoop.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun healthyCertificatePassesVerifiedTls() {
        val keys = ecKeyPair()
        val selfSigned = signLeafCertificate(
            host = "healthy.example",
            leafPublicKey = keys.public.encoded,
            issuerName = X500Name("CN=healthy.example"),
            issuerPrivateKey = keys.private,
            sigOid = "1.2.840.10045.4.3.2", // ecdsa-with-SHA256
            sigAlg = "SHA256withECDSA",
        )
        val (serverCtx, clientPair) = sslContexts(keys.private, arrayOf(selfSigned), selfSigned)
        val (clientCtx, trustManager) = clientPair

        val server = serverCtx.serverSocketFactory.createServerSocket(0, 4, InetAddress.getLoopbackAddress()) as SSLServerSocket
        val executor = Executors.newSingleThreadExecutor()
        try {
            val done = executor.submit {
                (server.accept() as javax.net.ssl.SSLSocket).use { sock ->
                    sock.startHandshake()
                }
            }
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCtx.socketFactory, trustManager)
                .build()
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { raw ->
                SharedHttp.verifiedTls(client, raw, "https://healthy.example:${server.localPort}/".toHttpUrl()).use { tls ->
                    assertEquals(1, tls.session.peerCertificates.size)
                }
            }
            done.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    @Test fun quickJsBackportedSecurityAndInterruptFixesHold() {
        // 1. Atomics.store OOB error path does not leak or crash across repeated calls
        QuickJSContext.create().use { cx ->
            val result = cx.evaluate(
                """
                (() => {
                    const arr = new Int32Array(new ArrayBuffer(16));
                    let errors = 0;
                    for (let i = 0; i < 64; i++) {
                        try {
                            Atomics.store(arr, 100, { valueOf() { return 1; } });
                        } catch (e) {
                            if (e instanceof RangeError) errors++;
                        }
                    }
                    return errors;
                })()
                """.trimIndent(),
                "atomics-oob.js",
            )
            assertEquals("64", result)
        }

        // 2. Deeply chained Function.prototype.bind with instanceof raises JS stack overflow cleanly
        QuickJSContext.create().use { cx ->
            val caught = cx.evaluate(
                """
                (() => {
                    let f = function() {};
                    for (let i = 0; i < 6000; i++) {
                        f = f.bind(null);
                        Object.defineProperty(f, "name", { value: "" });
                    }
                    try {
                        return ({} instanceof f) ? "unexpected" : "no-overflow";
                    } catch (e) {
                        return e.name + ":" + String(e.message);
                    }
                })()
                """.trimIndent(),
                "bound-instanceof.js",
            ) as String
            assertTrue("Expected stack overflow error, got: $caught", caught.contains("stack overflow", ignoreCase = true))
        }

        // 3. Long array search polls interrupts promptly instead of stalling the worker
        val started = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val interrupted = executor.submit<Boolean> {
                QuickJSContext.create().use { cx ->
                    val interrupter = Thread {
                        started.await(2, TimeUnit.SECONDS)
                        Thread.sleep(60)
                        cx.requestInterrupt()
                    }.apply { start() }
                    try {
                        started.countDown()
                        cx.evaluate("new Array(100000000).indexOf(1)", "array-interrupt.js")
                        false
                    } catch (e: QuickJSException) {
                        e.message.orEmpty().contains("interrupted", ignoreCase = true)
                    } finally {
                        interrupter.join(2_000)
                    }
                }
            }
            assertTrue("Array.prototype.indexOf should stop on interrupt", interrupted.get(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }
}
