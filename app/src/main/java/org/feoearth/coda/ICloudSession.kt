// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun Context.iCloudFolder(): String? = getSharedPreferences("coda", Context.MODE_PRIVATE)
    .getString("sync-directory", null)?.takeIf { it.startsWith("icloud:") }?.removePrefix("icloud:")

internal fun iCloudName(name: String) = name.isNotEmpty() && name != "." && name != ".." &&
    name.none { it == '/' || it == '\\' || it.isISOControl() }

internal fun iCloudPath(path: String) = path == "/" ||
    path.startsWith('/') && path.drop(1).split('/').all(::iCloudName)

internal fun inICloudFolder(folder: String, path: String) = iCloudPath(folder) && iCloudPath(path) &&
    (folder == "/" || path == folder || path.startsWith("$folder/"))

/** One native client per process. All entry points run on IO and serialize access to its cookie jar. */
internal object ICloudSession {
    @Volatile var generation = 0L
        private set
    private var owner: ICloudAttempt? = null
    private var pending: JSONObject? = null
    private var liveFolder: String? = null
    private var validating = false

    @Synchronized
    fun begin(context: Context, token: ICloudAttempt, user: String, password: String, china: Boolean) {
        if (token.cancelled) iCloudFailure("changed")
        if (context.iCloudFolder() != null) iCloudFailure("connected")
        if (owner != null || liveFolder != null) logout(context)
        owner = token
        val request = JSONObject().put("op", "login").put("user", user).put("password", password).put("china", china)
        try {
            pending = ICloudNative.call(context, request).optJSONObject("session") ?: iCloudFailure("expired")
        } finally {
            request.remove("password")
        }
    }

    private fun checkOwner(context: Context, token: ICloudAttempt) {
        if (token.cancelled || token !== owner || context.iCloudFolder() != null) iCloudFailure("changed")
    }

    @Synchronized
    fun verify(context: Context, token: ICloudAttempt, code: String) {
        checkOwner(context, token)
        pending = ICloudNative.call(context, JSONObject().put("op", "verify").put("code", code))
            .optJSONObject("session") ?: iCloudFailure("expired")
    }

    @Synchronized
    fun folders(context: Context, token: ICloudAttempt, path: String): List<String> {
        checkOwner(context, token)
        if (pending == null || !iCloudPath(path)) iCloudFailure("changed")
        val reply = ICloudNative.call(context, JSONObject().put("op", "list").put("path", path))
        reply.optJSONObject("session")?.let { pending = it }
        val items = reply.optJSONArray("items") ?: iCloudFailure("server")
        return buildList {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val name = item.opt("name") as? String ?: continue
                if (item.opt("dir") == true && iCloudName(name)) add(name)
            }
        }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    @Synchronized
    fun choose(context: Context, token: ICloudAttempt, folder: String) {
        checkOwner(context, token)
        if (!iCloudPath(folder)) iCloudFailure("changed")
        ICloudVault.save(context, folder, pending ?: iCloudFailure("expired"))
        generation++
        pending = null
        liveFolder = folder
        // The repository must be validated before sync-directory is committed.
        validating = true
    }

    @Synchronized
    fun abandon(context: Context, token: ICloudAttempt) {
        if (token === owner && context.iCloudFolder() == null) logout(context)
    }

    @Synchronized
    fun call(context: Context, request: JSONObject, generation: Long = this.generation): JSONObject {
        if (Build.VERSION.SDK_INT < 28) iCloudFailure("unsupported")
        // Two Apple accounts may both use the same absolute directory.
        if (generation != this.generation) iCloudFailure("changed")
        val selected = context.iCloudFolder()
        val folder = selected ?: liveFolder?.takeIf { validating } ?: iCloudFailure("changed")
        val operation = request.opt("op") as? String ?: iCloudFailure("changed")
        if (operation !in setOf("list", "mkdir", "read", "write", "delete") ||
            !inICloudFolder(folder, request.opt("path") as? String ?: "")) iCloudFailure("changed")
        if (selected != null) {
            if (owner != null && !validating) iCloudFailure("changed")
            validating = false
            owner = null
        }
        try {
            if (liveFolder == null) {
                // Never decrypt an existing session before the pinned module is ready.
                ICloudModule.load(context)
                val session = ICloudVault.load(context, folder)
                val restored = ICloudNative.call(context, JSONObject().put("op", "restore").put("session", session))
                restored.optJSONObject("session")?.let { ICloudVault.save(context, folder, it) }
                liveFolder = folder
            }
            if (folder != liveFolder || context.iCloudFolder() != selected) iCloudFailure("changed")
            val result = ICloudNative.call(context, request)
            (result.remove("session") as? JSONObject)?.let { ICloudVault.save(context, folder, it) }
            return result
        } catch (e: ICloudException) {
            if (e.kind in setOf("auth", "expired", "two_factor")) {
                logout(context)
                iCloudFailure("expired")
            }
            throw e
        }
    }

    @Synchronized
    fun logout(context: Context) {
        generation++
        owner = null
        pending = null
        liveFolder = null
        validating = false
        ICloudVault.clear(context)
        if (Build.VERSION.SDK_INT >= 28) runCatching { ICloudNative.call(context, JSONObject().put("op", "logout")) }
    }
}

/** Dedicated key and non-backed-up atomic file. Only the native session and its selected path go on disk. */
private object ICloudVault {
    private const val alias = "org.feoearth.coda.icloud.v1"
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "icloud-session.v1"))
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun key(): SecretKey = store().getKey(alias, null) as? SecretKey ?:
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()

    fun clear(context: Context) {
        file(context).delete()
        runCatching { store().deleteEntry(alias) }
    }

    fun save(context: Context, folder: String, session: JSONObject) {
        try {
            val bytes = ICloudEnvelope.seal(key(), folder, session)
            val target = file(context)
            val output = target.startWrite()
            try {
                output.write(bytes)
                target.finishWrite(output)
            } catch (failure: Exception) {
                target.failWrite(output)
                throw failure
            }
            // AtomicFile can report a failed rename only through a system log.
            check(bytes.contentEquals(target.readFully()))
        } catch (_: Exception) {
            iCloudFailure("storage")
        }
    }

    fun load(context: Context, folder: String): JSONObject = try {
        val key = store().getKey(alias, null) as? SecretKey ?: iCloudFailure("expired")
        ICloudEnvelope.open(key, folder, file(context).readFully())
    } catch (_: Exception) {
        iCloudFailure("expired")
    }
}

internal object ICloudEnvelope {
    // Only bridge.go's savedSession is portable across process restarts. Never persist a request.
    private val allowed = setOf("china", "token", "trust", "country", "cookies")

    fun seal(key: SecretKey, folder: String, session: JSONObject): ByteArray {
        require(!(session.opt("token") as? String).isNullOrBlank())
        require(session.keys().asSequence().all { it in allowed })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        require(cipher.iv.size == 12)
        cipher.updateAAD(folder.toByteArray())
        val plain = session.toString().toByteArray()
        return try { cipher.iv + cipher.doFinal(plain) } finally { plain.fill(0) }
    }

    fun open(key: SecretKey, folder: String, bytes: ByteArray): JSONObject {
        require(bytes.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(folder.toByteArray())
        val plain = cipher.doFinal(bytes, 12, bytes.size - 12)
        return try { JSONObject(String(plain, Charsets.UTF_8)) } finally { plain.fill(0) }
    }
}
