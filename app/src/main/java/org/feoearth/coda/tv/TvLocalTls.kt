// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import okhttp3.tls.HeldCertificate
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

internal data class TvHttpsEndpoint(val port: Int, val fingerprint: String)

/** Local server identity only. Never replace the app's client trust store or export a signing key. */
internal class TvLocalTls private constructor(val context: SSLContext, val certificate: X509Certificate) {
    val fingerprint = TvConnectCrypto.sha256(certificate.encoded).joinToString(":") { "%02X".format(it) }

    companion object {
        private const val ALIAS = "coda.tv.lan.tls.v1"
        private const val DAY = 86_400_000L

        @Synchronized
        fun load(app: Context, addresses: Set<String>): TvLocalTls {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val pair = if (store.containsAlias(ALIAS)) {
                KeyPair(store.getCertificate(ALIAS).publicKey, store.getKey(ALIAS, null) as PrivateKey)
            } else {
                val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // Conscrypt signs pre-hashed TLS handshake data using NONEwithECDSA.
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                    .apply { initialize(spec) }.generateKeyPair()
            }
            return identity(pair, File(app.noBackupFilesDir, "tv-lan.cer"), addresses)
        }

        // DHCP changes the IP SAN, not the device key. Reuse the exact DER until renewal is necessary.
        internal fun identity(pair: KeyPair, file: File, addresses: Set<String>): TvLocalTls {
            require(addresses.isNotEmpty() && addresses.all { isPrivateLanIpv4(it) || it == "127.0.0.1" })
            val now = System.currentTimeMillis()
            val cached = runCatching {
                val cert = file.inputStream().use {
                    CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
                }
                cert.checkValidity()
                cert.checkValidity(Date(now + DAY))
                require(cert.publicKey.encoded.contentEquals(pair.public.encoded))
                cert.verify(pair.public)
                cert.takeIf { it.subjectAlternativeNames?.map { item -> item[1] }?.toSet() == addresses }
            }.getOrNull()
            val cert = cached ?: HeldCertificate.Builder().keyPair(pair).commonName("Coda TV")
                .serialNumber(BigInteger(1, TvConnectCrypto.randomBytes(16)))
                .validityInterval(now - DAY, now + 365 * DAY)
                .apply { addresses.sorted().forEach { addSubjectAlternativeName(it) } }
                .build().certificate.also {
                    val temp = File(file.parentFile, file.name + ".new")
                    temp.writeBytes(it.encoded)
                    StorageFiles.move(temp, file)
                }
            val manager = object : X509ExtendedKeyManager() {
                override fun chooseServerAlias(type: String, issuers: Array<out Principal>?, socket: Socket?) =
                    ALIAS.takeIf { type == "EC" }
                override fun chooseEngineServerAlias(type: String, issuers: Array<out Principal>?, engine: SSLEngine?) =
                    ALIAS.takeIf { type == "EC" }
                override fun getServerAliases(type: String, issuers: Array<out Principal>?) =
                    arrayOf(ALIAS).takeIf { type == "EC" }
                override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
                override fun getClientAliases(type: String, issuers: Array<out Principal>?) = null
                override fun getPrivateKey(alias: String?) = pair.private.takeIf { alias == ALIAS }
                override fun getCertificateChain(alias: String?) = arrayOf(cert).takeIf { alias == ALIAS }
            }
            return TvLocalTls(SSLContext.getInstance("TLS").apply { init(arrayOf(manager), null, null) }, cert)
        }
    }
}
