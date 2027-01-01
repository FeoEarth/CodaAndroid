// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okio.BufferedSource
import okio.buffer
import okio.source
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64

internal fun TvPointerEvent.signedFrame(nonce: String, key: ByteArray, seq: Int): String {
    val signature = TvConnectCrypto.signRequest(key, "POINTER", "$nonce/$action/$dx/$dy/$smoothing", seq.toLong())
    return JSONObject().put("type", "pointer").put("action", action).put("dx", dx).put("dy", dy)
        .put("smooth", smoothing).put("seq", seq).put("sig", signature).toString()
}

/** One authenticated pointer stream for the visible remote. Keep SSE and ordinary keys
 * independent so an older TV or a dropped socket still has a usable directional pad. */
internal class TvPointerLink(
    private val tv: SavedTvEndpoint, private val newSocket: () -> Socket = { Socket(Proxy.NO_PROXY) },
) {
    private val outgoing = Channel<TvPointerEvent>(12)

    fun send(event: TvPointerEvent) = outgoing.trySend(event).isSuccess

    suspend fun run(ready: suspend () -> Unit) = withContext(Dispatchers.IO) {
        val address = requireNotNull(tvLanAddress(tv.host))
        require(tv.port in 1..65535)
        val key = TvConnectCrypto.decodeBase64Url(tv.secretB64)
        val socket = newSocket()
        // A coroutine cancellation alone cannot unblock a socket read.
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { runCatching { socket.close() } }
        }
        try {
            socket.use {
                socket.soTimeout = 6000
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(address, tv.port), 5000)
                val input = socket.getInputStream().source().buffer()
                val output = socket.getOutputStream()
                val challenge = Base64.getEncoder().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
                val time = System.currentTimeMillis() / 1000L
                val signature = TvConnectCrypto.signRequest(key, "GET", "/api/ws", time)
                val query = "d=${URLEncoder.encode(tv.deviceId, "UTF-8")}&ts=$time&sig=${URLEncoder.encode(signature, "UTF-8")}"
                output.write(("GET /api/ws?$query HTTP/1.1\r\nHost: ${tv.host}:${tv.port}\r\n" +
                    "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n" +
                    "Sec-WebSocket-Key: $challenge\r\n\r\n").toByteArray(Charsets.US_ASCII))
                input.requireUpgrade(challenge)
                val stream = input.inputStream()
                val hello = TvWebSocket.readServerFrame(stream) as? TvWebSocket.IncomingFrame.Text
                    ?: throw IOException("电视未返回指针会话")
                val nonce = JSONObject(hello.text).getString("pointerNonce")
                require(nonce.matches(Regex("[a-fA-F0-9-]{36}")))
                socket.soTimeout = 35000
                fun write(bytes: ByteArray) = synchronized(output) { output.write(bytes) }
                val writer = launch {
                    var seq = 0
                    for (event in outgoing) {
                        val frame = event.signedFrame(nonce, key, ++seq)
                        write(TvWebSocket.encodeClientFrame(TvWebSocket.OPCODE_TEXT, frame.toByteArray()))
                    }
                }
                try {
                    ready()
                    while (isActive) {
                        when (val frame = TvWebSocket.readServerFrame(stream)) {
                            null, TvWebSocket.IncomingFrame.Close -> throw IOException("电视已断开指针连接")
                            is TvWebSocket.IncomingFrame.Ping ->
                                write(TvWebSocket.encodeClientFrame(TvWebSocket.OPCODE_PONG, frame.payload))
                            is TvWebSocket.IncomingFrame.Text -> if (frame.text.contains("pointer_pause")) {
                                val json = JSONObject(frame.text)
                                if (json.optString("type") == "pointer_pause" &&
                                    json.optJSONObject("data")?.optString("connection") == nonce) break
                            }
                            TvWebSocket.IncomingFrame.Pong -> Unit
                        }
                    }
                } finally {
                    writer.cancel()
                }
            }
        } catch (error: IOException) {
            ensureActive()
            throw error
        } finally {
            outgoing.cancel()
            closer.cancel()
        }
    }
}

private fun BufferedSource.requireUpgrade(challenge: String) {
    require(readUtf8LineStrict(512).split(' ').take(2) == listOf("HTTP/1.1", "101"))
    val headers = mutableMapOf<String, String>()
    for (i in 0..32) {
        val line = readUtf8LineStrict(2048)
        if (line.isEmpty()) {
            require(headers["upgrade"].equals("websocket", true) && headers["connection"].equals("upgrade", true))
            require(headers["sec-websocket-accept"] == TvWebSocket.acceptKey(challenge))
            return
        }
        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
    }
    throw IOException("无效的电视响应")
}
