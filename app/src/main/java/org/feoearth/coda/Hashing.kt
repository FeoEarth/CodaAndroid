// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.security.MessageDigest
import java.util.Base64

internal object Hex {
    private val LOWER = "0123456789abcdef".toCharArray()
    private val UPPER = "0123456789ABCDEF".toCharArray()

    fun lower(bytes: ByteArray): String = encode(bytes, LOWER)

    fun upper(bytes: ByteArray): String = encode(bytes, UPPER)

    private fun encode(bytes: ByteArray, alphabet: CharArray): String {
        val out = CharArray(bytes.size shl 1)
        var j = 0
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out[j++] = alphabet[v ushr 4]
            out[j++] = alphabet[v and 0x0F]
        }
        return String(out)
    }
}

internal object Hashing {
    private val sha256Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
    private val md5Local = ThreadLocal.withInitial { MessageDigest.getInstance("MD5") }
    private val sha1Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-1") }

    fun sha256Bytes(input: ByteArray): ByteArray {
        val md = sha256Local.get()!!
        md.reset()
        return md.digest(input)
    }

    fun sha256Hex(input: ByteArray): String = Hex.lower(sha256Bytes(input))

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun sha256Base64(text: String): String = Base64.getEncoder().encodeToString(sha256Bytes(text.toByteArray(Charsets.UTF_8)))

    fun md5Bytes(input: ByteArray): ByteArray {
        val md = md5Local.get()!!
        md.reset()
        return md.digest(input)
    }

    fun md5Hex(input: ByteArray): String = Hex.lower(md5Bytes(input))

    fun md5Hex(text: String): String = md5Hex(text.toByteArray(Charsets.UTF_8))

    fun md5UpperHex(input: ByteArray): String = Hex.upper(md5Bytes(input))

    fun sha1Bytes(input: ByteArray): ByteArray {
        val md = sha1Local.get()!!
        md.reset()
        return md.digest(input)
    }
}
