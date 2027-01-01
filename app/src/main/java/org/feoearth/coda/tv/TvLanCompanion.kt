// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal enum class TvLanCompanionMode { Import, TextInput }

internal sealed interface TvLanSubmission {
    data class Files(val items: List<Pair<File, String>>) : TvLanSubmission
    data class ImportUrl(val url: String) : TvLanSubmission
    data class Text(val value: String) : TvLanSubmission
}

internal data class TvLanAddress(val ip: String, val label: String)

internal fun isPrivateLanIpv4(address: Inet4Address): Boolean {
    if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isMulticastAddress || address.isAnyLocalAddress) {
        return false
    }
    val b = address.address
    val b0 = b[0].toInt() and 0xFF
    val b1 = b[1].toInt() and 0xFF
    return b0 == 10 ||
        (b0 == 172 && b1 in 16..31) ||
        (b0 == 192 && b1 == 168) ||
        (b0 == 100 && b1 in 64..127)
}

internal fun isPrivateLanIpv4(host: String): Boolean = tvLanAddress(host) != null

/** Parse the exact address advertised by TV Connect, without DNS or alternate numeric IP formats. */
internal fun tvLanAddress(host: String): Inet4Address? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for ((i, part) in parts.withIndex()) {
        if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
        if (part.length > 1 && part.startsWith('0')) return null
        val value = part.toInt()
        if (value > 255) return null
        bytes[i] = value.toByte()
    }
    val address = InetAddress.getByAddress(bytes) as Inet4Address
    return address.takeIf { isPrivateLanIpv4(it) }
}

internal fun discoverLanIpv4Addresses(context: Context): List<TvLanAddress> {
    val found = linkedMapOf<String, String>()
    runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val active = cm?.activeNetwork
        if (cm != null && active != null) {
            val caps = cm.getNetworkCapabilities(active)
            val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            if (!isVpn) {
                val label = when {
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "以太网"
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                    else -> "局域网"
                }
                cm.getLinkProperties(active)?.linkAddresses.orEmpty().forEach { link ->
                    val addr = link.address
                    if (addr is Inet4Address && isPrivateLanIpv4(addr)) {
                        addr.hostAddress?.let { found.putIfAbsent(it, label) }
                    }
                }
            }
        }
    }
    runCatching {
        val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val name = iface.name.orEmpty().lowercase(Locale.ROOT)
            if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp") ||
                name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("wg") ||
                name.startsWith("tailscale") || name.startsWith("utun") || name.startsWith("p2p") ||
                name.startsWith("veth") || name.startsWith("dummy")
            ) continue
            val label = when {
                name.startsWith("eth") -> "以太网"
                name.startsWith("wlan") -> "Wi-Fi"
                else -> iface.name.orEmpty().ifBlank { "局域网" }
            }
            for (addr in Collections.list(iface.inetAddresses)) {
                if (addr is Inet4Address && isPrivateLanIpv4(addr)) {
                    addr.hostAddress?.let { found.putIfAbsent(it, label) }
                }
            }
        }
    }
    return found.entries.map { TvLanAddress(it.key, it.value) }
}

/**
 * Ephemeral LAN-only HTTP server for TV QR import (plugins, indexes, LX sources, HTTPS links)
 * and phone-assisted text input.
 *
 * Security boundaries:
 * - Started strictly on demand while the TV dialog is visible and stopped on close/timeout.
 * - Authenticated by a high-entropy URL token (for QR) or a 6-digit PIN (for manual browser entry),
 *   compared in constant time with automatic PIN rotation on repeated failures.
 * - Enforces Host header matching and blocks cross-site Origin / Sec-Fetch-Site requests.
 * - Enforces strict file count and byte size caps; never auto-installs and never handles credentials.
 */
internal class TvLanCompanionServer(
    private val mode: TvLanCompanionMode,
    private val stagingDir: File,
    private val bindHost: String,
    private val httpsOnlyText: Boolean = false,
    private val promptLabel: String = "",
    private val inactivityTimeoutMs: Long = DEFAULT_INACTIVITY_TIMEOUT_MS,
    private val onSubmission: (TvLanSubmission) -> Unit,
    private val onPinRotated: (String) -> Unit = {},
    private val onTimeout: () -> Unit = {},
) : AutoCloseable {
    private val random = SecureRandom()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var closed = false
    @Volatile var sessionToken: String = generateToken()
        private set
    @Volatile var pairingPin: String = generatePin()
        private set
    private val failedPins = AtomicInteger(0)
    private val lastActivityMs = AtomicLong(System.currentTimeMillis())
    private val batchLock = Any()
    private val stagedBatch = mutableListOf<Pair<File, String>>()
    private var stagedBytes = 0L
    private var acceptJob: Job? = null
    private var watchdogJob: Job? = null

    val port: Int get() = server?.localPort ?: 0
    val shortUrl: String get() = "http://$bindHost:$port"
    val qrUrl: String get() = "$shortUrl/?t=$sessionToken"

    fun start(): Int {
        check(!closed) { "Companion server already closed" }
        stagingDir.mkdirs()
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName(bindHost), 0), 16)
        }
        server = socket
        touch()
        acceptJob = scope.launch { acceptLoop(socket) }
        if (inactivityTimeoutMs > 0L) {
            watchdogJob = scope.launch {
                while (isActive && !closed) {
                    delay(5_000L)
                    if (!closed && System.currentTimeMillis() - lastActivityMs.get() >= inactivityTimeoutMs) {
                        close()
                        onTimeout()
                        break
                    }
                }
            }
        }
        return socket.localPort
    }

    fun rotatePin(): String {
        val next = generatePin()
        pairingPin = next
        failedPins.set(0)
        touch()
        onPinRotated(next)
        return next
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { server?.close() }
        server = null
        acceptJob?.cancel()
        watchdogJob?.cancel()
        scope.cancel()
        discardPendingBatch()
    }

    private fun discardPendingBatch() {
        val toDelete = synchronized(batchLock) {
            val copy = stagedBatch.toList()
            stagedBatch.clear()
            stagedBytes = 0L
            copy
        }
        toDelete.forEach { (file, _) -> runCatching { file.delete() } }
    }

    private fun touch() {
        lastActivityMs.set(System.currentTimeMillis())
    }

    private fun generateToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun generatePin(): String = "%06d".format(Locale.ROOT, random.nextInt(1_000_000))

    private fun acceptLoop(socket: ServerSocket) {
        while (!closed && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                break
            }
            scope.launch {
                client.use { handleClient(it) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 15_000
        val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
        val output = socket.getOutputStream()
        val request = try {
            readRequestHead(input)
        } catch (_: RequestTooLargeException) {
            writeJson(output, 413, "Payload Too Large", """{"error":"请求头过大"}""")
            return
        } catch (_: IOException) {
            return
        } ?: return

        if (!isAllowedHost(request.headers["host"])) {
            writeJson(output, 403, "Forbidden", """{"error":"无效的主机头"}""")
            return
        }

        if (request.method == "POST") {
            if (!isAllowedOrigin(request.headers["origin"], request.headers["sec-fetch-site"])) {
                writeJson(output, 403, "Forbidden", """{"error":"拒绝跨站请求"}""")
                return
            }
        }

        touch()
        when {
            request.method == "GET" && (request.path == "/" || request.path == "/index.html") -> {
                val queryToken = request.query["t"]
                val prePaired = queryToken != null && constantTimeEquals(queryToken, sessionToken)
                writeHtml(output, buildCompanionHtml(prePaired))
            }
            request.method == "POST" && request.path == "/api/pair" -> handlePair(request, input, output)
            request.method == "POST" && request.path == "/api/upload" -> handleUpload(request, input, output)
            request.method == "POST" && request.path == "/api/commit" -> handleCommit(request, output)
            request.method == "POST" && request.path == "/api/url" -> handleImportUrl(request, input, output)
            request.method == "POST" && request.path == "/api/text" -> handleTextInput(request, input, output)
            request.method == "GET" && request.path == "/api/status" -> {
                val authorized = isAuthorized(request)
                val body = JSONObject().put("ok", true).put("mode", mode.name).put("authorized", authorized).toString()
                writeJson(output, 200, "OK", body)
            }
            else -> writeJson(output, 404, "Not Found", """{"error":"未找到路径"}""")
        }
    }

    private fun handlePair(request: HttpRequestHead, input: InputStream, output: OutputStream) {
        val body = readBoundedBody(input, request.contentLength, MAX_JSON_BYTES) ?: run {
            writeJson(output, 413, "Payload Too Large", """{"error":"内容过大"}""")
            return
        }
        val pin = runCatching { JSONObject(body).optString("pin", "").trim() }.getOrDefault("")
        if (pin.length == 6 && constantTimeEquals(pin, pairingPin)) {
            failedPins.set(0)
            val json = JSONObject().put("ok", true).put("token", sessionToken).toString()
            writeJson(output, 200, "OK", json)
        } else {
            val failures = failedPins.incrementAndGet()
            if (failures >= MAX_PIN_FAILURES) {
                rotatePin()
                writeJson(output, 429, "Too Many Requests", """{"error":"配对码错误次数过多，电视端已刷新新配对码"}""")
            } else {
                writeJson(output, 401, "Unauthorized", """{"error":"配对码不正确"}""")
            }
        }
    }

    private fun handleUpload(request: HttpRequestHead, input: InputStream, output: OutputStream) {
        if (mode != TvLanCompanionMode.Import) {
            writeJson(output, 405, "Method Not Allowed", """{"error":"当前窗口仅接收文本输入"}""")
            return
        }
        if (!isAuthorized(request)) {
            writeJson(output, 401, "Unauthorized", """{"error":"请先完成配对"}""")
            return
        }
        val length = request.contentLength
        if (length <= 0L || length > MAX_SINGLE_FILE_BYTES) {
            writeJson(output, 413, "Payload Too Large", """{"error":"单个文件大小需在 1 B 到 32 MiB 之间"}""")
            return
        }
        val currentCheck = synchronized(batchLock) {
            stagedBatch.size < MAX_BATCH_FILES && stagedBytes + length <= MAX_BATCH_TOTAL_BYTES
        }
        if (!currentCheck) {
            writeJson(output, 413, "Payload Too Large", """{"error":"单次最多传输 16 个文件且总大小不超过 64 MiB"}""")
            return
        }
        val rawHeaderName = request.headers["x-coda-filename"].orEmpty()
        val decodedName = runCatching { URLDecoder.decode(rawHeaderName, "UTF-8") }.getOrDefault(rawHeaderName)
        val safeName = sanitizeUploadFilename(decodedName)
        val tempFile = File(stagingDir, "lan-${UUID.randomUUID()}.bin")
        try {
            copyExactBytes(input, tempFile, length)
            synchronized(batchLock) {
                if (stagedBatch.size >= MAX_BATCH_FILES || stagedBytes + length > MAX_BATCH_TOTAL_BYTES) {
                    tempFile.delete()
                    writeJson(output, 413, "Payload Too Large", """{"error":"超出单次传输上限"}""")
                    return
                }
                stagedBatch += tempFile to safeName
                stagedBytes += length
            }
            val count = synchronized(batchLock) { stagedBatch.size }
            val json = JSONObject().put("ok", true).put("staged", count).put("name", safeName).toString()
            writeJson(output, 200, "OK", json)
        } catch (_: IOException) {
            runCatching { tempFile.delete() }
            writeJson(output, 400, "Bad Request", """{"error":"文件传输中断"}""")
        }
    }

    private fun handleCommit(request: HttpRequestHead, output: OutputStream) {
        if (mode != TvLanCompanionMode.Import) {
            writeJson(output, 405, "Method Not Allowed", """{"error":"当前窗口仅接收文本输入"}""")
            return
        }
        if (!isAuthorized(request)) {
            writeJson(output, 401, "Unauthorized", """{"error":"请先完成配对"}""")
            return
        }
        val files = synchronized(batchLock) {
            val copy = stagedBatch.toList()
            stagedBatch.clear()
            stagedBytes = 0L
            copy
        }
        if (files.isEmpty()) {
            writeJson(output, 400, "Bad Request", """{"error":"尚未上传任何文件"}""")
            return
        }
        onSubmission(TvLanSubmission.Files(files))
        writeJson(output, 200, "OK", JSONObject().put("ok", true).put("count", files.size).toString())
    }

    private fun handleImportUrl(request: HttpRequestHead, input: InputStream, output: OutputStream) {
        if (mode != TvLanCompanionMode.Import) {
            writeJson(output, 405, "Method Not Allowed", """{"error":"当前窗口仅接收文本输入"}""")
            return
        }
        if (!isAuthorized(request)) {
            writeJson(output, 401, "Unauthorized", """{"error":"请先完成配对"}""")
            return
        }
        val body = readBoundedBody(input, request.contentLength, MAX_JSON_BYTES) ?: run {
            writeJson(output, 413, "Payload Too Large", """{"error":"链接过长"}""")
            return
        }
        val url = runCatching { JSONObject(body).optString("url", "").trim() }.getOrDefault("")
        val validated = validateHttpsImportUrl(url)
        if (validated == null) {
            writeJson(output, 400, "Bad Request", """{"error":"仅支持有效的公网 HTTPS 链接（不超过 4096 字符）"}""")
            return
        }
        onSubmission(TvLanSubmission.ImportUrl(validated))
        writeJson(output, 200, "OK", JSONObject().put("ok", true).toString())
    }

    private fun handleTextInput(request: HttpRequestHead, input: InputStream, output: OutputStream) {
        if (mode != TvLanCompanionMode.TextInput) {
            writeJson(output, 405, "Method Not Allowed", """{"error":"当前窗口仅用于插件与音源导入"}""")
            return
        }
        if (!isAuthorized(request)) {
            writeJson(output, 401, "Unauthorized", """{"error":"请先完成配对"}""")
            return
        }
        val body = readBoundedBody(input, request.contentLength, MAX_JSON_BYTES) ?: run {
            writeJson(output, 413, "Payload Too Large", """{"error":"文本过长"}""")
            return
        }
        val raw = runCatching { JSONObject(body).optString("text", "") }.getOrDefault("")
        val cleaned = raw.replace("\u0000", "").trim()
        if (cleaned.isEmpty() || cleaned.length > MAX_TEXT_LENGTH) {
            writeJson(output, 400, "Bad Request", """{"error":"内容不能为空且不超过 4096 字符"}""")
            return
        }
        if (httpsOnlyText && validateHttpsImportUrl(cleaned) == null) {
            writeJson(output, 400, "Bad Request", """{"error":"此输入框仅接受有效的 HTTPS 链接"}""")
            return
        }
        onSubmission(TvLanSubmission.Text(cleaned))
        writeJson(output, 200, "OK", JSONObject().put("ok", true).toString())
    }

    private fun isAuthorized(request: HttpRequestHead): Boolean {
        val token = request.headers["x-coda-token"] ?: request.query["t"] ?: return false
        return constantTimeEquals(token, sessionToken)
    }

    internal fun isAllowedHost(hostHeader: String?): Boolean {
        if (hostHeader.isNullOrBlank()) return false
        val expected = "$bindHost:$port"
        return hostHeader.equals(expected, ignoreCase = true) ||
            (port == 80 && hostHeader.equals(bindHost, ignoreCase = true))
    }

    internal fun isAllowedOrigin(origin: String?, secFetchSite: String?): Boolean {
        if (!secFetchSite.isNullOrBlank()) {
            val s = secFetchSite.lowercase(Locale.ROOT)
            if (s != "same-origin" && s != "none") return false
        }
        if (!origin.isNullOrBlank()) {
            val expected = "http://$bindHost:$port"
            if (!origin.equals(expected, ignoreCase = true)) return false
        }
        return true
    }

    private fun buildCompanionHtml(prePaired: Boolean): String {
        val title = if (mode == TvLanCompanionMode.Import) "Coda TV · 扫码导入" else "Coda TV · 手机输入"
        val subtitle = if (mode == TvLanCompanionMode.Import) {
            "选择 Coda 插件包、插件源 JSON 或 LX 脚本上传，或粘贴公网 HTTPS 导入链接。所有安装与权限均需在电视端亲自确认。"
        } else {
            val hint = promptLabel.ifBlank { "搜索关键词或链接" }
            "输入「${escapeHtml(hint)}」并发送到电视端。此通道仅在局域网临时生效，请勿发送密码或账号凭证。"
        }
        val preTokenJson = if (prePaired) JSONObject.quote(sessionToken) else "null"
        val isImportJs = if (mode == TvLanCompanionMode.Import) "true" else "false"
        val httpsOnlyJs = if (httpsOnlyText) "true" else "false"
        return """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>$title</title>
<style>
:root{color-scheme:dark;--bg:#0d0d10;--card:#1a1a20;--stroke:rgba(255,255,255,.12);--red:#ec4949;--text:#f5f5f7;--muted:#a1a1aa}
*{box-sizing:border-box}body{margin:0;padding:20px 16px 40px;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;background:radial-gradient(circle at top left,rgba(236,73,73,.22),transparent 42%),var(--bg);color:var(--text);min-height:100vh}
.wrap{max-width:520px;margin:0 auto}.badge{display:inline-flex;align-items:center;gap:8px;padding:6px 12px;border-radius:999px;background:rgba(236,73,73,.16);border:1px solid rgba(236,73,73,.4);color:#ff8f8a;font-size:13px;font-weight:600}
h1{font-size:24px;margin:12px 0 8px}.desc{color:var(--muted);font-size:14px;line-height:1.55;margin:0 0 18px}
.card{background:var(--card);border:1px solid var(--stroke);border-radius:18px;padding:16px;margin-bottom:14px}
.card h2{font-size:16px;margin:0 0 10px}
input[type=text],input[type=url],input[type=tel],textarea{width:100%;padding:12px 14px;border-radius:12px;border:1px solid var(--stroke);background:#111116;color:var(--text);font-size:15px;outline:none}
input:focus,textarea:focus{border-color:var(--red)}
.btn{width:100%;margin-top:10px;padding:13px 16px;border-radius:12px;border:0;background:var(--red);color:#fff;font-size:15px;font-weight:600;cursor:pointer}
.btn:disabled{opacity:.45;cursor:not-allowed}
.filebox{display:block;border:1.5px dashed rgba(255,255,255,.24);border-radius:14px;padding:18px;text-align:center;color:var(--muted);cursor:pointer;background:rgba(255,255,255,.02)}
.filebox input{display:none}.list{margin-top:10px;font-size:13px;color:var(--muted);line-height:1.6}
.status{margin-top:12px;padding:11px 13px;border-radius:12px;font-size:14px;display:none}.status.ok{display:block;background:rgba(34,197,94,.16);border:1px solid rgba(34,197,94,.4);color:#86efac}
.status.err{display:block;background:rgba(239,68,68,.16);border:1px solid rgba(239,68,68,.4);color:#fca5a5}
.hidden{display:none}.note{font-size:12px;color:var(--muted);line-height:1.5;margin-top:10px}
</style>
</head>
<body>
<div class="wrap">
  <div class="badge">Coda TV 局域网助手</div>
  <h1>$title</h1>
  <p class="desc">$subtitle</p>

  <div id="pairCard" class="card">
    <h2>输入电视端 6 位配对码</h2>
    <input id="pinInput" type="tel" inputmode="numeric" maxlength="6" placeholder="例如 123456" autocomplete="one-time-code">
    <button id="pairBtn" class="btn" type="button">配对连接</button>
    <div id="pairStatus" class="status"></div>
  </div>

  <div id="importArea" class="hidden">
    <div class="card">
      <h2>方式一：上传文件（最多 16 个）</h2>
      <label class="filebox">
        点击选择 .codaplugin、.json 或 .js 文件
        <input id="fileInput" type="file" multiple>
      </label>
      <div id="fileList" class="list"></div>
      <button id="uploadBtn" class="btn" type="button" disabled>发送到电视审核</button>
      <div id="uploadStatus" class="status"></div>
    </div>
    <div class="card">
      <h2>方式二：发送公网 HTTPS 链接</h2>
      <input id="urlInput" type="url" placeholder="https://..." autocomplete="off">
      <button id="urlBtn" class="btn" type="button">发送链接到电视</button>
      <div id="urlStatus" class="status"></div>
    </div>
  </div>

  <div id="textArea" class="hidden">
    <div class="card">
      <h2>发送到电视输入框</h2>
      <textarea id="textInput" rows="3" placeholder="输入搜索词或 HTTPS 链接"></textarea>
      <button id="textBtn" class="btn" type="button">发送到电视</button>
      <div id="textStatus" class="status"></div>
    </div>
  </div>

  <p class="note">仅在同一局域网临时通信。关闭电视弹窗后服务即刻停止，不上传云端，不传输账号密码或 Cookie。</p>
</div>
<script>
let token = $preTokenJson;
const isImport = $isImportJs;
const httpsOnly = $httpsOnlyJs;
const pairCard = document.getElementById('pairCard');
const importArea = document.getElementById('importArea');
const textArea = document.getElementById('textArea');
function showStatus(id, ok, msg){const el=document.getElementById(id);el.className='status '+(ok?'ok':'err');el.textContent=msg;}
function unlock(){pairCard.classList.add('hidden');(isImport?importArea:textArea).classList.remove('hidden');}
if(token){unlock();if(history.replaceState)history.replaceState(null,'','/');}

document.getElementById('pairBtn').onclick = async () => {
  const pin = document.getElementById('pinInput').value.trim();
  const r = await fetch('/api/pair',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pin})});
  const d = await r.json().catch(()=>({}));
  if(r.ok && d.token){token=d.token;unlock();} else showStatus('pairStatus',false,d.error||'配对失败');
};

const fileInput = document.getElementById('fileInput');
const uploadBtn = document.getElementById('uploadBtn');
fileInput.onchange = () => {
  const files = Array.from(fileInput.files || []).slice(0, 16);
  document.getElementById('fileList').textContent = files.length ? files.map(f => f.name + ' (' + Math.max(1, Math.round(f.size/1024)) + ' KB)').join('\n') : '';
  uploadBtn.disabled = files.length === 0;
};

uploadBtn.onclick = async () => {
  const files = Array.from(fileInput.files || []).slice(0, 16);
  if(!files.length) return;
  uploadBtn.disabled = true;
  try {
    for(let i=0;i<files.length;i++){
      const f = files[i];
      showStatus('uploadStatus',true,'正在发送 '+(i+1)+'/'+files.length+': '+f.name);
      const r = await fetch('/api/upload',{method:'POST',headers:{'X-Coda-Token':token,'X-Coda-Filename':encodeURIComponent(f.name),'Content-Type':'application/octet-stream'},body:f});
      const d = await r.json().catch(()=>({}));
      if(!r.ok) throw new Error(d.error || '文件发送失败');
    }
    const c = await fetch('/api/commit',{method:'POST',headers:{'X-Coda-Token':token}});
    const cd = await c.json().catch(()=>({}));
    if(!c.ok) throw new Error(cd.error || '提交失败');
    showStatus('uploadStatus',true,'已发送 '+cd.count+' 个文件，请在电视端查看并确认权限。');
    fileInput.value='';document.getElementById('fileList').textContent='';
  } catch(e){ showStatus('uploadStatus',false,e.message||'发送失败'); }
  finally { uploadBtn.disabled = false; }
};

document.getElementById('urlBtn').onclick = async () => {
  const url = document.getElementById('urlInput').value.trim();
  if(!url.toLowerCase().startsWith('https://')){showStatus('urlStatus',false,'请输入以 https:// 开头的公网链接');return;}
  const r = await fetch('/api/url',{method:'POST',headers:{'Content-Type':'application/json','X-Coda-Token':token},body:JSON.stringify({url})});
  const d = await r.json().catch(()=>({}));
  if(r.ok){showStatus('urlStatus',true,'链接已发送，请在电视端查看审核结果。');document.getElementById('urlInput').value='';}
  else showStatus('urlStatus',false,d.error||'发送失败');
};

document.getElementById('textBtn').onclick = async () => {
  const text = document.getElementById('textInput').value.trim();
  if(!text){showStatus('textStatus',false,'请输入内容');return;}
  if(httpsOnly && !text.toLowerCase().startsWith('https://')){showStatus('textStatus',false,'此输入框仅接受 https:// 链接');return;}
  const r = await fetch('/api/text',{method:'POST',headers:{'Content-Type':'application/json','X-Coda-Token':token},body:JSON.stringify({text})});
  const d = await r.json().catch(()=>({}));
  if(r.ok){showStatus('textStatus',true,'已发送到电视输入框。');}
  else showStatus('textStatus',false,d.error||'发送失败');
};
</script>
</body>
</html>"""
    }

    private class RequestTooLargeException : IOException()

    private data class HttpRequestHead(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val contentLength: Long,
    )

    private fun readRequestHead(input: InputStream): HttpRequestHead? {
        val line = readHeaderLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase(Locale.ROOT)
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()
        val headers = linkedMapOf<String, String>()
        var headerBytes = line.length
        while (true) {
            val h = readHeaderLine(input) ?: break
            if (h.isEmpty()) break
            headerBytes += h.length
            if (headerBytes > MAX_HEADER_BYTES) throw RequestTooLargeException()
            val colon = h.indexOf(':')
            if (colon > 0) {
                val key = h.substring(0, colon).trim().lowercase(Locale.ROOT)
                val value = h.substring(colon + 1).trim()
                headers[key] = value
            }
        }
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        return HttpRequestHead(method, path, query, headers, contentLength)
    }

    private fun readHeaderLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                out.write(b)
                if (out.size() > MAX_HEADER_BYTES) throw RequestTooLargeException()
            }
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private fun readBoundedBody(input: InputStream, contentLength: Long, maxBytes: Int): String? {
        if (contentLength <= 0L || contentLength > maxBytes) return null
        val bytes = ByteArray(contentLength.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val n = input.read(bytes, offset, bytes.size - offset)
            if (n <= 0) return null
            offset += n
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun copyExactBytes(input: InputStream, target: File, length: Long) {
        val buffer = ByteArray(32 * 1024)
        var remaining = length
        target.outputStream().use { out ->
            while (remaining > 0L) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n <= 0) throw IOException("Unexpected EOF")
                out.write(buffer, 0, n)
                remaining -= n
            }
        }
    }

    private fun writeHtml(output: OutputStream, html: String) {
        val body = html.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "X-Frame-Options: DENY\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun writeJson(output: OutputStream, status: Int, reason: String, json: String) {
        val body = json.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n"
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    companion object {
        const val DEFAULT_INACTIVITY_TIMEOUT_MS = 5 * 60 * 1000L
        const val MAX_BATCH_FILES = 16
        const val MAX_SINGLE_FILE_BYTES = 32L * 1024L * 1024L
        const val MAX_BATCH_TOTAL_BYTES = 64L * 1024L * 1024L
        const val MAX_JSON_BYTES = 16 * 1024
        const val MAX_HEADER_BYTES = 16 * 1024
        const val MAX_TEXT_LENGTH = 4096
        const val MAX_PIN_FAILURES = 8

        internal fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))

        internal fun sanitizeUploadFilename(raw: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\')
                .filterNot { it.isISOControl() }
                .trim()
                .take(160)
            return base.ifBlank { "coda-upload.bin" }
        }

        internal fun validateHttpsImportUrl(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_TEXT_LENGTH) return null
            if (trimmed.any { it.isISOControl() || it.isWhitespace() }) return null
            val parsed = parseNetworkAddress(trimmed) ?: return null
            if (!parsed.isHttps) return null
            val host = parsed.host.lowercase(Locale.ROOT)
            if (!SourceAddresses.validHost(host) || SourceAddresses.localName(host)) return null
            val literal = SourceAddresses.literal(host)
            if (literal != null && !SourceAddresses.publicAddress(literal)) return null
            return trimmed
        }

        private fun parseQuery(raw: String): Map<String, String> = raw.split('&')
            .mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrNull() ?: return@mapNotNull null
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrNull() ?: ""
                k to v
            }.toMap()

        private fun escapeHtml(text: String): String = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
