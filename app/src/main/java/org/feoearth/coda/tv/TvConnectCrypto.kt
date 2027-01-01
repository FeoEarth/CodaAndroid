// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives for Coda TV Connect:
 * - AES-256-GCM authenticated encryption with AAD and monotonic sequence anti-replay.
 * - HMAC-SHA256 request signing (100% interoperable with zero-dependency browser crypto.js).
 * - Ephemeral ECDH P-256 key agreement for native Phone Coda <-> TV pairing.
 * - Encrypted .coda-sync transfer bundle format for cross-browser/device configuration import.
 */
internal object TvConnectCrypto {
    private val random = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder = Base64.getUrlDecoder()
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12
    private const val KEY_BYTES = 32
    internal const val BUNDLE_AAD = "coda-sync-bundle-v1"
    internal const val BUNDLE_ITERATIONS = 10_000

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    fun generateSecretKey(): ByteArray = randomBytes(KEY_BYTES)

    fun generateId(prefix: String): String = "${prefix}_${encodeBase64Url(randomBytes(12))}"

    fun encodeBase64Url(bytes: ByteArray): String = urlEncoder.encodeToString(bytes)

    fun decodeBase64Url(text: String): ByteArray {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "Empty base64url input" }
        return urlDecoder.decode(clean)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = KEY_BYTES): ByteArray {
        require(length in 1..255 * 32)
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val input = ByteArray(t.size + info.size + 1)
            System.arraycopy(t, 0, input, 0, t.size)
            System.arraycopy(info, 0, input, t.size, info.size)
            input[t.size + info.size] = counter.toByte()
            t = hmacSha256(prk, input)
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, copyLen)
            offset += copyLen
            counter++
        }
        return out
    }

    /**
     * Deterministic key stretching matching pure-JS crypto.js byte-for-byte
     * so .coda-sync bundles work identically on Android and non-HTTPS LAN browsers.
     */
    fun deriveBundleKey(passphrase: String, salt: ByteArray, iterations: Int = BUNDLE_ITERATIONS): ByteArray {
        val passBytes = passphrase.trim().toByteArray(StandardCharsets.UTF_8)
        var state = hmacSha256(salt, passBytes)
        repeat(iterations.coerceAtLeast(1) - 1) {
            state = hmacSha256(state, salt)
        }
        return state
    }

    fun signRequest(secretKey: ByteArray, method: String, path: String, timestampSec: Long): String {
        val payload = "${method.uppercase()}\n$path\n$timestampSec".toByteArray(StandardCharsets.UTF_8)
        return encodeBase64Url(hmacSha256(secretKey, payload))
    }

    fun verifyRequestSignature(
        secretKey: ByteArray,
        method: String,
        path: String,
        timestampSec: Long,
        signature: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        maxSkewSec: Long = 180L,
    ): Boolean {
        if (kotlin.math.abs(nowSec - timestampSec) > maxSkewSec) return false
        val expected = signRequest(secretKey, method, path, timestampSec)
        return constantTimeEquals(expected, signature)
    }

    data class EncryptedEnvelope(val iv: String, val ct: String) {
        fun toJson(): JSONObject = JSONObject().put("iv", iv).put("ct", ct)

        companion object {
            fun fromJson(obj: JSONObject): EncryptedEnvelope? {
                val iv = obj.optString("iv", "").trim()
                val ct = obj.optString("ct", "").trim()
                if (iv.isEmpty() || ct.isEmpty()) return null
                return EncryptedEnvelope(iv, ct)
            }
        }
    }

    fun encryptAesGcm(key: ByteArray, plaintext: ByteArray, aad: String): EncryptedEnvelope {
        require(key.size == KEY_BYTES) { "Expected 256-bit AES key" }
        val iv = randomBytes(GCM_IV_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        val ct = cipher.doFinal(plaintext)
        return EncryptedEnvelope(encodeBase64Url(iv), encodeBase64Url(ct))
    }

    fun encryptAesGcmText(key: ByteArray, plaintext: String, aad: String): EncryptedEnvelope =
        encryptAesGcm(key, plaintext.toByteArray(StandardCharsets.UTF_8), aad)

    fun decryptAesGcm(key: ByteArray, envelope: EncryptedEnvelope, aad: String): ByteArray {
        require(key.size == KEY_BYTES) { "Expected 256-bit AES key" }
        val iv = decodeBase64Url(envelope.iv)
        require(iv.size == GCM_IV_BYTES) { "Invalid GCM IV length" }
        val ct = decodeBase64Url(envelope.ct)
        require(ct.size >= 16) { "Ciphertext shorter than GCM tag" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        return cipher.doFinal(ct)
    }

    fun decryptAesGcmText(key: ByteArray, envelope: EncryptedEnvelope, aad: String): String =
        decryptAesGcm(key, envelope, aad).toString(StandardCharsets.UTF_8)

    fun generateEcdhKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        return generator.generateKeyPair()
    }

    fun deriveEcdhPairingKey(ownPair: KeyPair, peerPublicKeyB64: String, pin: String): ByteArray {
        val peerSpec = X509EncodedKeySpec(decodeBase64Url(peerPublicKeyB64))
        val peerPublic = KeyFactory.getInstance("EC").generatePublic(peerSpec)
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(ownPair.private)
        agreement.doPhase(peerPublic, true)
        val shared = agreement.generateSecret()
        return hkdfSha256(
            ikm = shared,
            salt = pin.trim().toByteArray(StandardCharsets.UTF_8),
            info = "coda-tv-ecdh-pair-v1".toByteArray(StandardCharsets.UTF_8),
            length = KEY_BYTES,
        )
    }

    fun encryptSyncBundle(payloadJson: String, passphrase: String): String {
        val salt = randomBytes(16)
        val key = deriveBundleKey(passphrase, salt)
        val envelope = encryptAesGcmText(key, payloadJson, BUNDLE_AAD)
        return JSONObject()
            .put("format", "coda-sync")
            .put("v", 1)
            .put("alg", "A256GCM")
            .put("iter", BUNDLE_ITERATIONS)
            .put("salt", encodeBase64Url(salt))
            .put("iv", envelope.iv)
            .put("ct", envelope.ct)
            .toString()
    }

    fun decryptSyncBundle(bundleText: String, passphrase: String): String {
        val obj = JSONObject(bundleText)
        require(obj.optString("format") == "coda-sync" && obj.optInt("v") == 1) { "不支持的同步包格式" }
        val iter = obj.optInt("iter", BUNDLE_ITERATIONS).coerceIn(1_000, 100_000)
        val salt = decodeBase64Url(obj.optString("salt"))
        val envelope = EncryptedEnvelope.fromJson(obj) ?: throw IllegalArgumentException("同步包内容不完整")
        val key = deriveBundleKey(passphrase, salt, iter)
        return decryptAesGcmText(key, envelope, BUNDLE_AAD)
    }
}
