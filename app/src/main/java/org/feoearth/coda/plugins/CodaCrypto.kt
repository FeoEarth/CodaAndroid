// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/** Only SDK algorithms and modes may reach the provider. No keys or Java objects enter JS. */
internal object CodaCrypto {
    private val random = SecureRandom()

    fun call(method: String, args: JSONArray): Any = when (method) {
        "hash" -> MessageDigest.getInstance(hashName(args.getString(0))).digest(CodaCodec.bytes(args.get(1)))
        "hmac" -> {
            val name = "Hmac" + hashName(args.getString(0)).replace("-", "")
            val key = CodaCodec.bytes(args.get(1))
            Mac.getInstance(name).run {
                // HMAC pads short keys with zeros. SecretKeySpec rejects zero-length keys.
                init(SecretKeySpec(if (key.isEmpty()) byteArrayOf(0) else key, name))
                doFinal(CodaCodec.bytes(args.get(2)))
            }
        }
        "cipher" -> cipher(args.getJSONObject(0))
        "rsa" -> rsa(CodaCodec.bytes(args.get(0)), args.getString(1), args.getString(2))
        "random" -> ByteArray(args.optInt(0).coerceIn(0, 65536)).also(random::nextBytes)
        "uuid" -> UUID.randomUUID().toString()
        else -> throw IllegalArgumentException("Unsupported crypto method")
    }

    private fun hashName(name: String) = when (name.lowercase()) {
        "md5" -> "MD5"
        "sha1" -> "SHA-1"
        "sha256" -> "SHA-256"
        "sha384" -> "SHA-384"
        "sha512" -> "SHA-512"
        else -> throw IllegalArgumentException("Unsupported hash")
    }

    private fun cipher(options: JSONObject): ByteArray {
        fun optional(name: String) = if (options.isNull(name)) byteArrayOf() else CodaCodec.bytes(options.get(name))
        val key = CodaCodec.bytes(options.get("key"))
        val algorithm = when (options.getString("algorithm")) {
            "aes" -> "AES".also { require(key.size in listOf(16, 24, 32)) }
            "des" -> "DES".also { require(key.size == 8) }
            "3des" -> "DESede".also { require(key.size == 24) }
            else -> throw IllegalArgumentException("Unsupported cipher")
        }
        val mode = options.getString("mode").uppercase()
        require(mode == "CBC" || mode == "ECB" || (algorithm == "AES" && (mode == "CTR" || mode == "GCM")))
        val padded = options.getBoolean("padding") && (mode == "CBC" || mode == "ECB")
        val cipher = Cipher.getInstance("$algorithm/$mode/" + if (padded) "PKCS5Padding" else "NoPadding")
        val encrypt = options.getBoolean("encrypt")
        val operation = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
        val secret = SecretKeySpec(key, algorithm)
        val iv = optional("iv")
        val input = CodaCodec.bytes(options.get("data"))
        when (mode) {
            "ECB" -> cipher.init(operation, secret)
            "GCM" -> {
                require(iv.size >= 12)
                cipher.init(operation, secret, GCMParameterSpec(128, iv))
                cipher.updateAAD(optional("aad"))
                val tag = optional("tag")
                if (!encrypt && tag.isNotEmpty()) {
                    require(tag.size == 16)
                    return cipher.doFinal(input + tag)
                }
            }
            else -> cipher.init(operation, secret, IvParameterSpec(if (iv.isEmpty()) ByteArray(cipher.blockSize) else iv))
        }
        return cipher.doFinal(input)
    }

    private fun rsa(data: ByteArray, pem: String, padding: String): ByteArray {
        val key = try {
            pluginRsaPublicKey(pem)
        } catch (_: Exception) {
            // A provider message can include key material. Only the operation crosses the bridge.
            throw PluginFailure("crypto", "RSA 公钥无效或不受支持", cryptoStep = PluginCryptoStep.RsaImport)
        }
        val block = (key.modulus.bitLength() + 7) / 8
        val type = padding.lowercase()
        return when (type) {
            "none", "raw" -> Cipher.getInstance("RSA/ECB/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, key)
                val size = minOf(data.size, block)
                doFinal(data.copyInto(ByteArray(block), block - size, data.size - size))
            }
            "pkcs1" -> Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
                init(Cipher.ENCRYPT_MODE, key)
                doFinal(data)
            }
            "oaep", "oaep-sha1", "oaep-sha256" -> {
                val hash = if (type == "oaep-sha256") "SHA-256" else "SHA-1"
                Cipher.getInstance("RSA/ECB/OAEPWith${hash}AndMGF1Padding").run {
                    init(Cipher.ENCRYPT_MODE, key, OAEPParameterSpec(hash, "MGF1", MGF1ParameterSpec(hash), PSource.PSpecified.DEFAULT))
                    doFinal(data)
                }
            }
            else -> throw IllegalArgumentException("Unsupported RSA padding")
        }
    }
}
