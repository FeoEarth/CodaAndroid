package org.feoearth.coda

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class SavedMusicAccount(
    val provider: MusicProvider, val id: String, val nickname: String, val avatar: String?, val active: Boolean,
    val needsProfile: Boolean = false,
)

internal class PluginCipher {
    // The envelope binds each encrypted file to its host-assigned namespace.
    internal fun sealPlugin(scope: String, payload: JSONObject): ByteArray =
        seal(JSONObject().put("scope", scope).put("payload", payload)).toByteArray(Charsets.US_ASCII)

    internal fun openPlugin(scope: String, bytes: ByteArray): JSONObject {
        val envelope = decryptPayload(Base64.decode(bytes, Base64.NO_WRAP), key())
        check(envelope.getString("scope") == scope)
        return envelope.getJSONObject("payload")
    }

    private fun decryptPayload(bytes: ByteArray, secretKey: SecretKey): JSONObject {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, bytes, 0, 12))
        return JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
    }

    private fun seal(payload: JSONObject): String = try {
        encryptPayload(payload, key())
    } catch (error: java.security.GeneralSecurityException) {
        if (cachedKey != null) {
            invalidateKey()
            encryptPayload(payload, key())
        } else {
            throw error
        }
    }

    private fun encryptPayload(payload: JSONObject, secretKey: SecretKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val encrypted = cipher.doFinal(payload.toString().toByteArray())
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun invalidateKey() {
        synchronized(ACCOUNT_KEY) {
            cachedKey = null
        }
    }

    private fun key(): SecretKey {
        cachedKey?.let { return it }
        return synchronized(ACCOUNT_KEY) {
            cachedKey?.let { return@synchronized it }
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(ACCOUNT_KEY, null) as? SecretKey
            val resolved = existing ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ACCOUNT_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
            cachedKey = resolved
            resolved
        }
    }

    private companion object {
        const val ACCOUNT_KEY = "org.feoearth.coda.account.v1"
        @Volatile var cachedKey: SecretKey? = null
    }
}
