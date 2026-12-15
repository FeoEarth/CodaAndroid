// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import kotlin.coroutines.resumeWithException

/** Bind before opening the browser. Neither the plugin nor DNS selects a network interface. */
internal suspend fun receiveLoopback(
    callback: WebSessionCallback, timeoutMillis: Long, onListening: suspend () -> Unit,
): String = listenForCallback(callback, timeoutMillis) { withContext(Dispatchers.Main) { onListening() } }

internal suspend fun listenForCallback(
    callback: WebSessionCallback, timeoutMillis: Long, onListening: suspend () -> Unit,
): String = withContext(Dispatchers.IO) {
    val target = callback.externalTarget?.takeIf { it.scheme == "http" }
        ?: unavailable()
    val address = when (target.host) {
        "127.0.0.1", "localhost" -> byteArrayOf(127, 0, 0, 1)
        "[::1]" -> ByteArray(16).apply { this[15] = 1 }
        else -> unavailable()
    }
    try {
        withTimeoutOrNull(timeoutMillis) {
            ServerSocket().use { server ->
                server.bind(InetSocketAddress(InetAddress.getByAddress(address), target.port), 8)
                onListening()
                var result: String? = null
                while (result == null) {
                    ensureActive()
                    server.nextConnection().use { client ->
                        val raw = try {
                            withTimeoutOrNull(1_000) { client.readCallback(target) }
                        } catch (_: IOException) {
                            null // A speculative browser connection may close before sending anything.
                        }
                        ensureActive()
                        val accepted = try {
                            raw != null && callback.complete(raw)
                        } catch (_: PluginFailure) {
                            false // Reject foreign state without ending the legitimate browser session.
                        }
                        if (accepted) result = raw
                        try {
                            client.respond(accepted)
                        } catch (_: IOException) {
                            // A closed tab cannot invalidate an already accepted result.
                        }
                    }
                }
                result
            }
        } ?: run {
            NetworkEvents.record(NetworkIssue.Timeout, NetworkStage.OAuth)
            throw PluginFailure("timeout", "等待浏览器授权回调超时，请重新登录")
        }
    } catch (error: PluginFailure) {
        throw error
    } catch (_: IOException) {
        currentCoroutineContext().ensureActive()
        unavailable()
    } catch (_: SecurityException) {
        unavailable()
    }
}

private fun unavailable(): Nothing {
    NetworkEvents.record(NetworkIssue.Callback, NetworkStage.OAuth)
    throw PluginFailure("callback-unavailable", "无法监听本机授权回调端口，端口可能已被占用，请稍后重试")
}

// Interrupting a thread does not reliably unblock accept() or read() on Android. Close the socket instead.
private suspend fun ServerSocket.nextConnection(): Socket = suspendCancellableCoroutine { waiting ->
    waiting.invokeOnCancellation { runCatching { close() } }
    try {
        waiting.resume(accept()) { _, socket, _ -> runCatching { socket.close() } }
    } catch (error: IOException) {
        waiting.resumeWithException(error)
    }
}

private suspend fun Socket.readCallback(target: URI): String? = suspendCancellableCoroutine { waiting ->
    waiting.invokeOnCancellation { runCatching { close() } }
    waiting.resumeWith(runCatching { parseRequest(target) })
}

private fun Socket.parseRequest(target: URI): String? {
    if (!inetAddress.isLoopbackAddress) return null
    val input = getInputStream().buffered()
    fun line(limit: Int): String? {
        val text = StringBuilder()
        while (text.length <= limit) {
            val c = input.read()
            if (c == 13) return if (input.read() == 10) text.toString() else null
            if (c !in 32..126) return null
            text.append(c.toChar())
        }
        return null
    }
    val parts = line(MAX_CALLBACK_LENGTH)?.split(' ', limit = 4) ?: return null
    if (parts.size != 3 || parts[0] != "GET" || parts[2] !in setOf("HTTP/1.0", "HTTP/1.1") ||
        parts[1].substringBefore('?') != target.rawPath) return null

    var hostSeen = false
    var remaining = 16_384
    while (true) {
        val header = line(remaining - 2) ?: return null
        if (header.isEmpty()) break
        remaining -= header.length + 2
        val name = header.substringBefore(':')
        if (':' !in header || name.isEmpty() || name.any { !it.isLetterOrDigit() && it != '-' }) return null
        when (name.lowercase()) {
            "host" -> {
                if (hostSeen || header.substringAfter(':').trim() != target.rawAuthority) return null
                hostSeen = true
            }
            "transfer-encoding", "content-length" -> return null
        }
    }
    return if (hostSeen) "http://${target.rawAuthority}${parts[1]}" else null
}

private fun Socket.respond(accepted: Boolean) {
    val status = if (accepted) "200 OK" else "400 Bad Request"
    val message = if (accepted) "已收到授权结果，请返回 Coda。" else "无效的授权回调。"
    val body = message.toByteArray()
    val headers = "HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\n" +
        "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nContent-Security-Policy: default-src 'none'\r\n" +
        "X-Content-Type-Options: nosniff\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n"
    getOutputStream().apply { write(headers.toByteArray()); write(body); flush() }
}
