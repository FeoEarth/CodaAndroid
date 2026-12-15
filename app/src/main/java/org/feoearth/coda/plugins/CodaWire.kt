// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

internal interface CodaBridge {
    val deviceId: String
    fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any?
    // Attribution only. Activation and work started after a call has settled have no member.
    fun callAsync(capability: String?, member: String?, method: String, args: JSONArray,
                  progress: (Long, Long) -> Unit): Any? = call(method, args, progress)
    fun changed(source: String)
    fun cancel() {}
}

internal object CodaWire {
    const val LIMIT = 24 * 1024 * 1024

    /** Array frames preserve empty strings, embedded NULs, nulls and arbitrary JSON scalars. */
    fun args(vararg values: Any?): ByteArray {
        val array = JSONArray()
        for (value in values) array.put(value ?: JSONObject.NULL)
        return array.toString().toByteArray().also { require(it.size <= LIMIT) }
    }

    fun asyncReply(sequence: Int, method: String, call: () -> Any?): ByteArray {
        val result = try {
            call()
        } catch (error: Exception) {
            val fallback = when (error) {
                is InterruptedException, is CancellationException -> "cancelled"
                is TimeoutException, is SocketTimeoutException -> "timeout"
                is IOException -> if (method.startsWith("net.")) "network" else "script"
                else -> "script"
            }
            return args(sequence, false, failure(error, fallback))
        }
        return try {
            args(sequence, true, result)
        } catch (error: Exception) {
            args(sequence, false, failure(error, "invalid-response"))
        }
    }

    fun success(value: Any?): String = when (value) {
        null -> "{}" // JS undefined, distinct from a stored JSON null
        is ByteArray -> JSONObject().put("bytes", Base64.getEncoder().encodeToString(value)).toString()
        else -> JSONObject().put("value", value).toString()
    }

    fun failure(error: Exception, code: String): JSONObject = if (error is PluginFailure)
        JSONObject().put("code", error.code).put("message", error.message).put("details", error.details)
    else JSONObject().put("code", code).put("message", "插件操作失败 ($code)")

    /** Never give Android's recursive, permissive JSONTokener an unbounded script document. */
    fun array(text: String): JSONArray {
        require(text.length <= LIMIT && text.startsWith('[') && text.endsWith(']'))
        var depth = 0
        var entries = 0
        var quoted = false
        var escaped = false
        for (c in text) {
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '[', '{' -> require(++depth <= 64 && ++entries <= 262144)
                ']', '}' -> require(--depth >= 0)
                ',' -> require(++entries <= 262144)
                '/', '#', '\'', ';', '\\' -> throw IllegalArgumentException("Invalid JSON")
            }
        }
        require(!quoted && depth == 0)
        return JSONArray(text)
    }

    /** Use separate UTF-8 ranges for setup and code. No interpolation of untrusted source into JS. */
    fun load(manifest: PluginManifest, directory: File, device: JSONObject): ByteArray {
        val declarations = JSONObject()
        for (source in manifest.sources) declarations.put(source.id, JSONObject().put("requires", JSONArray(source.requires.toList())))
        val locales = JSONObject()
        fun local(path: String) = File(directory, path).canonicalFile.also {
            require(it.toPath().startsWith(directory.canonicalFile.toPath()))
        }
        var remaining = LIMIT.toLong()
        manifest.locales?.let { folder ->
            for (file in local(folder).listFiles().orEmpty()) {
                if (file.extension == "json" && file.isFile && file.canonicalFile == file) {
                    remaining -= file.length()
                    require(remaining >= 0)
                    val table = runCatching { array("[${file.readText()}]").getJSONObject(0) }.getOrNull()
                    if (table != null) locales.put(file.nameWithoutExtension, table)
                }
            }
        }
        val setup = JSONObject().put("pluginID", manifest.id).put("pluginVersion", manifest.version)
            .put("hostVersion", CODA_PLUGIN_HOST_VERSION).put("sources", declarations)
            .put("language", device.getString("language")).put("device", device).put("locales", locales)
            .toString().toByteArray()
        val source = local(manifest.main)
        require(source.length() + setup.size + 4 <= LIMIT)
        val script = source.readBytes()
        return ByteBuffer.allocate(4 + setup.size + script.size).putInt(setup.size).put(setup).put(script).array()
    }
}
