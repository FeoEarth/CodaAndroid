// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.whl.quickjs.wrapper.QuickJSException
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One batch per JS turn. No Bundles, object deserialization, or unbounded arrays. */
internal class LxEvents {
    private val bytes = ByteArrayOutputStream()
    private val output = DataOutputStream(bytes)
    private var count = 0

    fun append(kind: String, payload: String) {
        if (++count > MAX_EVENTS || kind.length > 32 || payload.length > MAX_CHARS) throw LxRequestTimeout()
        val data = payload.toByteArray()
        if (bytes.size() + data.size + 128 > LxIpc.MAX_REPLY) throw LxRequestTimeout()
        output.writeUTF(kind)
        output.writeInt(data.size)
        output.write(data)
    }

    fun encode(): ByteArray = bytes.toByteArray()

    companion object {
        const val MAX_CHARS = 1_048_576
        private const val MAX_EVENTS = 512

        // JSON.stringify emits strict JSON. Bound nesting and element count
        // before Android's recursive JSONTokener sees script-controlled input.
        fun json(payload: String): JSONObject {
            var depth = 0
            var entries = 0
            var quoted = false
            var escaped = false
            for (ch in payload) {
                if (quoted) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') quoted = false
                } else when (ch) {
                    '"' -> quoted = true
                    '{', '[' -> if (++depth > 64) throw LxRequestTimeout()
                    '}', ']' -> if (--depth < 0) throw LxDisconnected()
                    ',' -> if (++entries > 16_384) throw LxRequestTimeout()
                    '/', '#', '\'', ';' -> throw LxDisconnected()
                }
            }
            if (quoted || depth != 0) throw LxDisconnected()
            return try {
                JSONObject(payload)
            } catch (_: org.json.JSONException) {
                throw LxDisconnected()
            }
        }

        fun read(data: ByteArray, accept: (String, String) -> Unit) {
            if (data.size > LxIpc.MAX_REPLY) throw LxDisconnected()
            val input = DataInputStream(ByteArrayInputStream(data))
            var count = 0
            while (input.available() > 0) {
                if (input.available() < 6) throw LxDisconnected()
                val kind = try { input.readUTF() } catch (_: IOException) { throw LxDisconnected() }
                if (input.available() < 4) throw LxDisconnected()
                val size = input.readInt()
                if (++count > MAX_EVENTS || kind.length > 32 || size !in 0..minOf(input.available(), 3 * MAX_CHARS))
                    throw LxDisconnected()
                val payload = String(data, data.size - input.available(), size, Charsets.UTF_8)
                if (payload.length > MAX_CHARS || input.skipBytes(size) != size) throw LxDisconnected()
                accept(kind, payload)
            }
        }
    }
}

internal object LxIpc {
    const val INLINE = 32 * 1024
    // UTF-16/GB18030 sources expand on decoding. A 2 MB HTTP response may also
    // expand to six bytes per input byte after JSON escaping.
    const val MAX_INPUT = 16 * 1024 * 1024
    const val MAX_REPLY = 4 * 1024 * 1024
    const val OK = 0
    const val SCRIPT = 1
    const val TIMEOUT = 2
    const val ENGINE = 3
    const val DISCONNECTED = 4

    fun result(status: Int, data: ByteArray): ByteArray {
        if (status == OK) return data
        val detail = String(data, 0, minOf(data.size, 48_000), Charsets.UTF_8)
        throw when (status) {
            SCRIPT -> QuickJSException(detail)
            TIMEOUT -> LxRequestTimeout()
            ENGINE -> LxEngineFault(IOException(detail))
            else -> LxDisconnected()
        }
    }

    fun send(bytes: ByteArray, deadlineNs: Long, alive: () -> Boolean,
             deliver: (Int, ByteArray?, ParcelFileDescriptor?) -> Unit) {
        if (bytes.size <= INLINE) {
            deliver(bytes.size, bytes, null)
            return
        }
        // Send the read end first. The peer reads on its worker, never on a
        // Binder thread, so large data needs neither a temp file nor an I/O pool.
        val (read, write) = ParcelFileDescriptor.createPipe()
        write.use {
            read.use { deliver(bytes.size, null, it) }
            transfer(write, bytes, true, deadlineNs, alive)
        }
    }

    // EOF before the announced length can be a writer cancelling this frame.
    class TruncatedFrame : LxDisconnected()

    class Packet(val status: Int, private val length: Int, private val small: ByteArray?,
                 private val pipe: ParcelFileDescriptor?) : AutoCloseable {
        fun read(max: Int, deadlineNs: Long, alive: () -> Boolean): ByteArray {
            if (length !in 0..max) throw LxDisconnected()
            if (length <= INLINE) {
                if (pipe != null || small == null || small.size != length) throw LxDisconnected()
                return small
            }
            if (small != null || pipe == null) throw LxDisconnected()
            return ByteArray(length).also { transfer(pipe, it, false, deadlineNs, alive) }
        }
        override fun close() { pipe?.close() }
    }

    private fun transfer(pipe: ParcelFileDescriptor, bytes: ByteArray, writing: Boolean,
                         deadlineNs: Long, alive: () -> Boolean) {
        val fd = pipe.fileDescriptor
        if (!OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) throw LxDisconnected()
        // fcntlInt became public in API 30. Earlier versions have a single writer
        // and limit each write after POLLOUT to Linux PIPE_BUF.
        val chunk = if (Build.VERSION.SDK_INT >= 30) {
            Os.fcntlInt(fd, OsConstants.F_SETFL, Os.fcntlInt(fd, OsConstants.F_GETFL, 0) or OsConstants.O_NONBLOCK)
            65536
        } else 4096
        val poll = arrayOf(StructPollfd().apply {
            this.fd = fd
            events = (if (writing) OsConstants.POLLOUT else OsConstants.POLLIN).toShort()
        })
        var offset = 0
        while (offset < bytes.size) {
            if (Thread.interrupted()) throw InterruptedException()
            if (!alive()) throw LxDisconnected()
            val ns = deadlineNs - System.nanoTime()
            if (ns <= 0) throw LxRequestTimeout()
            val ms = TimeUnit.NANOSECONDS.toMillis(ns).coerceIn(1, 100).toInt()
            if (Os.poll(poll, ms) == 0) continue
            val count = if (writing) Os.write(fd, bytes, offset, minOf(chunk, bytes.size - offset))
                        else Os.read(fd, bytes, offset, bytes.size - offset)
            if (!writing && count == 0) throw TruncatedFrame()
            if (count <= 0) throw LxDisconnected()
            offset += count
        }
    }
}
