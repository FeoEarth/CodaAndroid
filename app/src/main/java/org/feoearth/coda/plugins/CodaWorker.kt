// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import com.whl.quickjs.wrapper.QuickJSContext
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.UUID

/** One QuickJS runtime per generation. Only the service's owner thread enters it.
 * IO waits happen between turns, outside both the engine and its interrupt deadline. */
internal class CodaWorker(
    private val prelude: ByteArray,
    private val schedule: (Int, Long?) -> Unit,
    private val request: (String, Int, ByteArray) -> String,
) : AutoCloseable {
    private val secret = UUID.randomUUID().toString()
    private val cx = QuickJSContext.forPlugin(::bridge)
    private var calls = 0
    private var loaded = false

    fun run(operation: String, payload: ByteArray, deadlineNs: Long) {
        require(payload.size <= CodaWire.LIMIT)
        calls = 0
        cx.setExecutionDeadline(deadlineNs)
        if (operation == "load") {
            check(!loaded)
            val packet = ByteBuffer.wrap(payload)
            val size = packet.int
            require(size in 1..packet.remaining())
            val metadata = String(payload, 4, size, Charsets.UTF_8)
            val script = payload.copyOfRange(4 + size, payload.size)
            cx.evaluate(prelude, "coda-host.js")
            cx.setup(secret, metadata, byteArrayOf())
            cx.evaluate(script, "plugin.js")
            loaded = true
            cx.dispatch(secret, "activate", CodaWire.args(1))
        } else {
            check(loaded)
            cx.dispatch(secret, operation, payload)
        }
    }

    private fun bridge(op: String, key: String?, method: String?, raw: String?, sequence: String?): String {
        check(op == "call" && key == secret && method != null && raw != null && ++calls <= 32768)
        val id = requireNotNull(sequence?.toIntOrNull())
        val reply = try {
            when (method) {
                "timer", "clearTimer" -> {
                    val args = CodaWire.array(raw)
                    schedule(args.getInt(0), if (method == "timer") args.optLong(1).coerceIn(0L, 86_400_000L) else null)
                    "{}"
                }
                "log" -> "{}"
                "settle", "sources.register", "storage.get", "storage.set", "storage.keys",
                "secrets.get", "secrets.set", "cookies.list", "cookies.set",
                "cookies.remove", "ui.toast", "net.fetch", "net.upload", "ui.webSession", "ui.page", "ui.openExternal",
                "files.pick", "files.describe", "files.read" -> request(method, id, raw.toByteArray())
                else -> CodaWire.success(CodaCodec.call(method, CodaWire.array(raw)))
            }
        } catch (error: Exception) {
            val step = when (method) {
                "rsa" -> (error as? PluginFailure)?.cryptoStep ?: PluginCryptoStep.RsaEncrypt
                "cipher" -> PluginCryptoStep.Cipher
                else -> null
            }
            val code = when {
                step != null -> "crypto"
                method.startsWith("decrypt.") -> "decrypt"
                else -> "invalid-argument"
            }
            JSONObject().put("error", CodaWire.failure(error, code)).put("cryptoStep", step?.name).toString()
        }
        require(reply.length <= CodaWire.LIMIT)
        // JNI uses modified UTF-8. JSON already escaped embedded zeroes. Escape UTF-16
        // surrogates so neither Android nor desktop JNI can alter supplementary characters.
        if (reply.none(Char::isSurrogate)) return reply
        return buildString(reply.length) {
            for (c in reply) if (c.isSurrogate()) append("\\u").append(c.code.toString(16)) else append(c)
        }
    }

    fun interrupt() = cx.requestInterrupt()

    override fun close() {
        try {
            if (loaded) runCatching { run("deactivate", CodaWire.args(), System.nanoTime() + 300_000_000L) }
        } finally {
            cx.close()
        }
    }
}
