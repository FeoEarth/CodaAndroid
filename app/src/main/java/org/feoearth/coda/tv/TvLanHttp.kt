// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okio.BufferedSource
import okio.buffer
import okio.source
import org.apache.hc.core5.http.config.Http1Config
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnection
import org.apache.hc.core5.http.io.entity.ByteArrayEntity
import org.apache.hc.core5.http.message.BasicClassicHttpRequest
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

/**
 * The TV serves a LAN-only HTTP/1.1 protocol. Keep Android's app-wide cleartext ban:
 * frame one request on a socket pinned to the selected numeric address. No DNS, redirects,
 * proxy, cookie store or shared connections with internet, media or plugin clients.
 */
internal class TvLanHttp(private val newSocket: () -> Socket = { Socket(Proxy.NO_PROXY) }) {
    suspend fun json(
        host: String, port: Int, target: String, body: String? = null, headers: Map<String, String> = emptyMap(),
    ): Pair<Int, String> = exchange(host, port, target, body, headers, events = false) { code, source, length ->
        // TV Connect always sends Content-Length for JSON, including error responses.
        if (length !in 0L..MAX_RESPONSE) throw IOException("电视响应长度无效")
        code to source.readUtf8(length)
    }

    suspend fun events(
        host: String, port: Int, query: String, receive: (String, String) -> Unit,
    ): Int = exchange(host, port, "/api/events?$query", null, emptyMap(), events = true) { code, source, _ ->
        if (code == 200) readEvents(source, receive)
        code
    }

    suspend fun download(
        host: String,
        port: Int,
        target: String,
        headers: Map<String, String>,
        dest: java.io.File,
    ): Pair<Int, String?> = exchange(
        host = host,
        port = port,
        target = target,
        body = null,
        headers = headers,
        events = false,
        accept = "*/*",
        allowedContentTypes = DOWNLOAD_CONTENT_TYPES,
    ) { code, source, length ->
        if (code !in 200..299) {
            val errLen = if (length in 0L..MAX_RESPONSE) length else 0L
            return@exchange code to if (errLen > 0L) source.readUtf8(errLen) else null
        }
        if (length !in 0L..MAX_DOWNLOAD) throw IOException("诊断文件过大")
        dest.parentFile?.mkdirs()
        dest.outputStream().use { out ->
            val buf = ByteArray(16 * 1024)
            var remaining = length
            while (remaining > 0L) {
                val want = minOf(remaining, buf.size.toLong()).toInt()
                val read = source.read(buf, 0, want)
                if (read <= 0) throw IOException("诊断文件传输中断")
                out.write(buf, 0, read)
                remaining -= read
            }
        }
        code to null
    }

    private suspend fun <T> exchange(
        host: String,
        port: Int,
        target: String,
        body: String?,
        headers: Map<String, String>,
        events: Boolean,
        accept: String? = null,
        allowedContentTypes: Set<String>? = null,
        consume: (Int, BufferedSource, Long) -> T,
    ): T = withContext(Dispatchers.IO) {
        val address = requireNotNull(tvLanAddress(host)) { "请输入电视显示的局域网 IPv4 地址" }
        require(port in 1..65535) { "电视端口无效" }
        require(target.startsWith("/api/") && target.all { it in '!'..'~' && it != '#' })
        val request = BasicClassicHttpRequest(if (body == null) "GET" else "POST", target)
        request.setHeader("Host", "$host:$port")
        request.setHeader("Connection", if (events) "keep-alive" else "close")
        request.setHeader("Accept", accept ?: if (events) "text/event-stream" else "application/json")
        request.setHeader("Accept-Encoding", "identity")
        for ((name, value) in headers) {
            require(name in AUTH_HEADERS && value.all { it in '!'..'~' })
            request.setHeader(name, value)
        }
        if (body != null) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            request.entity = ByteArrayEntity(bytes, null)
            request.setHeader("Content-Length", bytes.size.toString())
            request.setHeader("Content-Type", "application/json; charset=utf-8")
        }
        suspendCancellableCoroutine { continuation ->
            val socket = newSocket()
            // Cancellation must unblock a pending SSE read immediately on disconnect or TV switch.
            continuation.invokeOnCancellation { runCatching { socket.close() } }
            continuation.resumeWith(runCatching {
                socket.use {
                    it.soTimeout = if (events) 35_000 else 30_000
                    it.connect(InetSocketAddress(address, port), if (events) 6_000 else 8_000)
                    val connection = DefaultBHttpClientConnection(CONFIG)
                    connection.bind(it)
                    connection.sendRequestHeader(request)
                    if (request.entity != null) connection.sendRequestEntity(request)
                    connection.flush()
                    val response = connection.receiveResponseHeader()
                    if (response.code in 300..399) throw IOException("电视地址发生重定向，请核对局域网地址")
                    connection.receiveResponseEntity(response)
                    val entity = response.entity ?: throw IOException("电视没有返回数据")
                    val mime = entity.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                    val allowed = allowedContentTypes ?: setOf(
                        if (events && response.code == 200) "text/event-stream" else "application/json",
                    )
                    if (mime !in allowed) {
                        throw IOException("此地址未提供 Coda 电视服务")
                    }
                    entity.content.source().buffer().use { input ->
                        consume(response.code, input, entity.contentLength)
                    }
                }
            })
        }
    }

    private fun readEvents(input: BufferedSource, receive: (String, String) -> Unit) {
        var type = "message"
        val data = StringBuilder()
        while (!input.exhausted()) {
            val line = input.readUtf8LineStrict(MAX_RESPONSE)
            when {
                line.isEmpty() -> {
                    if (data.isNotEmpty()) receive(type, data.toString())
                    data.setLength(0)
                    type = "message"
                }
                line.startsWith("event:") -> type = line.substring(6).trim()
                line.startsWith("data:") -> {
                    if (data.length + line.length > MAX_RESPONSE) throw IOException("电视事件过大")
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substring(5).trim())
                }
            }
        }
    }

    private companion object {
        const val MAX_RESPONSE = 16L * 1024 * 1024
        const val MAX_DOWNLOAD = 32L * 1024 * 1024
        val CONFIG: Http1Config = Http1Config.custom().setMaxHeaderCount(64).setMaxLineLength(16_384).build()
        val AUTH_HEADERS = setOf("X-Coda-Device", "X-Coda-Ts", "X-Coda-Sig")
        val DOWNLOAD_CONTENT_TYPES = setOf("application/zip", "application/x-ndjson", "text/plain", "application/json")
    }
}
