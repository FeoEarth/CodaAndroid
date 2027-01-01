// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Minimal, hardened RFC 6455 WebSocket codec for LAN-only Coda TV Connect.
 * Supports client-masked text/ping/pong/close frames with strict payload limits and
 * zero external dependencies.
 */
internal object TvWebSocket {
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    internal const val MAX_CLIENT_MESSAGE_BYTES = 64 * 1024

    internal const val OPCODE_CONTINUATION = 0x0
    internal const val OPCODE_TEXT = 0x1
    internal const val OPCODE_BINARY = 0x2
    internal const val OPCODE_CLOSE = 0x8
    internal const val OPCODE_PING = 0x9
    internal const val OPCODE_PONG = 0xA

    internal sealed interface IncomingFrame {
        data class Text(val text: String) : IncomingFrame
        data class Ping(val payload: ByteArray) : IncomingFrame
        data object Pong : IncomingFrame
        data object Close : IncomingFrame
    }

    /** Computes RFC 6455 Sec-WebSocket-Accept from the client's Sec-WebSocket-Key header. */
    fun acceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((clientKey.trim() + WS_GUID).toByteArray(StandardCharsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun isValidClientKey(key: String?): Boolean {
        val clean = key?.trim().orEmpty()
        if (clean.length !in 16..64) return false
        return runCatching { Base64.getDecoder().decode(clean).size == 16 }.getOrDefault(false)
    }

    fun buildUpgradeResponse(clientKey: String): ByteArray {
        val accept = acceptKey(clientKey)
        val headers = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ").append(accept).append("\r\n")
            append("Cache-Control: no-store\r\n\r\n")
        }
        return headers.toByteArray(StandardCharsets.ISO_8859_1)
    }

    fun encodeTextFrame(text: String): ByteArray =
        encodeServerFrame(OPCODE_TEXT, text.toByteArray(StandardCharsets.UTF_8))

    fun encodePingFrame(payload: ByteArray = ByteArray(0)): ByteArray =
        encodeServerFrame(OPCODE_PING, payload.take(125).toByteArray())

    fun encodePongFrame(payload: ByteArray = ByteArray(0)): ByteArray =
        encodeServerFrame(OPCODE_PONG, payload.take(125).toByteArray())

    fun encodeCloseFrame(code: Int = 1000): ByteArray {
        val payload = byteArrayOf(((code ushr 8) and 0xFF).toByte(), (code and 0xFF).toByte())
        return encodeServerFrame(OPCODE_CLOSE, payload)
    }

    fun encodeServerFrame(opcode: Int, payload: ByteArray): ByteArray {
        val len = payload.size
        val headerSize = when {
            len <= 125 -> 2
            len <= 0xFFFF -> 4
            else -> 10
        }
        val frame = ByteArray(headerSize + len)
        frame[0] = (0x80 or (opcode and 0x0F)).toByte()
        when {
            len <= 125 -> {
                frame[1] = len.toByte()
            }
            len <= 0xFFFF -> {
                frame[1] = 126.toByte()
                frame[2] = ((len ushr 8) and 0xFF).toByte()
                frame[3] = (len and 0xFF).toByte()
            }
            else -> {
                frame[1] = 127.toByte()
                val longLen = len.toLong()
                for (i in 0 until 8) {
                    frame[2 + i] = ((longLen ushr ((7 - i) * 8)) and 0xFFL).toByte()
                }
            }
        }
        System.arraycopy(payload, 0, frame, headerSize, len)
        return frame
    }

    private val maskRandom = java.security.SecureRandom()

    fun encodeClientFrame(opcode: Int, payload: ByteArray): ByteArray {
        require(payload.size <= MAX_CLIENT_MESSAGE_BYTES)
        require(opcode == OPCODE_TEXT || (opcode == OPCODE_PONG && payload.size <= 125))
        val frame = encodeServerFrame(opcode, payload)
        val offset = frame.size - payload.size
        val masked = frame.copyOf(frame.size + 4)
        masked[1] = (frame[1].toInt() or 0x80).toByte()
        val mask = ByteArray(4).also(maskRandom::nextBytes)
        mask.copyInto(masked, offset)
        for (i in payload.indices) masked[offset + 4 + i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        return masked
    }

    fun readServerFrame(input: InputStream): IncomingFrame? = readFrame(input, 2 * 1024 * 1024, fromClient = false)

    /**
     * Reads one complete logical message from a client-to-server WebSocket stream.
     * Enforces RFC 6455 client masking and [maxMessageBytes] cap.
     * Returns null on clean EOF.
     */
    @Throws(IOException::class)
    fun readClientFrame(input: InputStream, maxMessageBytes: Int = MAX_CLIENT_MESSAGE_BYTES): IncomingFrame? =
        readFrame(input, maxMessageBytes, fromClient = true)

    private fun readFrame(input: InputStream, maxMessageBytes: Int, fromClient: Boolean): IncomingFrame? {
        var fragmentedOpcode = -1
        var fragmentBuffer: ByteArrayOutputStream? = null

        while (true) {
            val b0 = input.read()
            if (b0 == -1) return null
            val b1 = input.read()
            if (b1 == -1) throw EOFException("Truncated WebSocket frame header")

            val fin = (b0 and 0x80) != 0
            val rsv = b0 and 0x70
            if (rsv != 0) throw IOException("Unsupported WebSocket RSV bits")
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            if (masked != fromClient) throw IOException("Invalid WebSocket mask for sender")

            val payloadLen = when (val len7 = b1 and 0x7F) {
                126 -> {
                    val hi = readByteExact(input)
                    val lo = readByteExact(input)
                    ((hi shl 8) or lo).toLong()
                }
                127 -> {
                    var value = 0L
                    repeat(8) { value = (value shl 8) or readByteExact(input).toLong() }
                    if (value < 0L) throw IOException("Invalid 64-bit WebSocket length")
                    value
                }
                else -> len7.toLong()
            }

            val isControl = opcode >= 0x8
            if (isControl && (!fin || payloadLen > 125L)) {
                throw IOException("Invalid WebSocket control frame")
            }
            val currentBuffered = fragmentBuffer?.size()?.toLong() ?: 0L
            if (payloadLen > maxMessageBytes.toLong() || currentBuffered + payloadLen > maxMessageBytes.toLong()) {
                throw IOException("WebSocket message exceeds size limit")
            }

            val maskKey = if (masked) ByteArray(4).also { readFully(input, it) } else null
            val payload = ByteArray(payloadLen.toInt())
            readFully(input, payload)
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                }
            }

            when (opcode) {
                OPCODE_CLOSE -> return IncomingFrame.Close
                OPCODE_PING -> return IncomingFrame.Ping(payload)
                OPCODE_PONG -> return IncomingFrame.Pong
                OPCODE_TEXT -> {
                    if (fragmentedOpcode != -1) throw IOException("Interleaved text frame during fragmentation")
                    if (fin) return IncomingFrame.Text(String(payload, StandardCharsets.UTF_8))
                    fragmentedOpcode = OPCODE_TEXT
                    fragmentBuffer = ByteArrayOutputStream(payload.size.coerceAtLeast(256)).apply { write(payload) }
                }
                OPCODE_CONTINUATION -> {
                    val buf = fragmentBuffer ?: throw IOException("Unexpected continuation frame")
                    buf.write(payload)
                    if (fin) {
                        val assembled = buf.toByteArray()
                        fragmentedOpcode = -1
                        fragmentBuffer = null
                        return IncomingFrame.Text(String(assembled, StandardCharsets.UTF_8))
                    }
                }
                OPCODE_BINARY -> throw IOException("Unsupported binary WebSocket frame")
                else -> throw IOException("Unknown WebSocket opcode: $opcode")
            }
        }
    }

    private fun readByteExact(input: InputStream): Int {
        val value = input.read()
        if (value == -1) throw EOFException("Unexpected EOF in WebSocket frame")
        return value
    }

    private fun readFully(input: InputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val read = input.read(dest, offset, dest.size - offset)
            if (read == -1) throw EOFException("Unexpected EOF in WebSocket payload")
            offset += read
        }
    }
}
