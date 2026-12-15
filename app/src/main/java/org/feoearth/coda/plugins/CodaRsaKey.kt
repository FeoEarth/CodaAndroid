// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.KeySpec
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Accept the SDK's hex modulus, SubjectPublicKeyInfo and bare PKCS#1, with or without PEM.
 * Never probe with a deliberately wrong KeySpec. After JCA exhausts its providers an Android
 * KeyFactory can remain bound to AndroidKeyStore, which cannot import the corrected spec. */
internal fun pluginRsaPublicKey(text: String): RSAPublicKey {
    require(text.length <= 16_384)
    val hex = text.trim().lowercase().removePrefix("0x")
    val spec = if (hex.length in 32..2048 && hex.all { it.digitToIntOrNull(16) != null }) {
        RSAPublicKeySpec(BigInteger(hex, 16), BigInteger.valueOf(65537))
    } else {
        val body = text.trim().lineSequence().filterNot { it.trimStart().startsWith("-----") }
            .joinToString("").filterNot(Char::isWhitespace)
        RsaDer(Base64.getDecoder().decode(body)).spec()
    }
    val key = KeyFactory.getInstance("RSA").generatePublic(spec) as RSAPublicKey
    require(key.modulus.bitLength() <= 8192 && key.publicExponent.bitLength() <= 64)
    return key
}

/** Only parse the two positive integers of RSAPublicKey. The provider validates SPKI itself. */
private class RsaDer(private val bytes: ByteArray) {
    private var position = 0

    fun spec(): KeySpec {
        val size = length(0x30)
        require(size > 0 && position + size == bytes.size)
        if (bytes[position].toInt() == 0x30) return X509EncodedKeySpec(bytes)
        val modulus = integer(1024)
        val exponent = integer(8)
        require(position == bytes.size)
        return RSAPublicKeySpec(modulus, exponent)
    }

    private fun octet(): Int {
        require(position < bytes.size)
        return bytes[position++].toInt() and 0xff
    }

    private fun length(tag: Int): Int {
        require(octet() == tag)
        return when (val first = octet()) {
            in 0..127 -> first
            0x81 -> octet().also { require(it >= 128) }
            0x82 -> (octet() * 256 + octet()).also { require(it >= 256) }
            else -> throw IllegalArgumentException("Invalid RSA DER length")
        }
    }

    private fun integer(maxBytes: Int): BigInteger {
        val size = length(0x02)
        require(size in 1..(maxBytes + 1) && size <= bytes.size - position)
        val start = position
        position += size
        // Zero padding is valid only to prevent a positive value looking negative.
        if (bytes[start].toInt() == 0) require(size > 1 && bytes[start + 1] < 0)
        else require(size <= maxBytes && bytes[start] > 0)
        return BigInteger(bytes.copyOfRange(start, position))
    }
}
