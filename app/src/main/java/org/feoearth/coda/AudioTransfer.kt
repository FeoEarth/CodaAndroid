// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

internal open class InvalidAudioTransfer(message: String = "下载音频未通过完整性验证") : IOException(message)

internal class ChangedResourceException(message: String = "远端音频资源已变更，断点续传校验未通过") :
    InvalidAudioTransfer(message)

internal data class TransferProgress(
    val receivedBytes: Long,
    val expectedBytes: Long,
    val percent: Int,
    val speedBytesPerSec: Long,
)

internal data class TransferResult(
    val bytes: Long,
    val sha256: String,
    val md5: String?,
    val contentType: String?,
)

internal data class TransferResumeState(
    val fingerprint: String,
    val expectedBytes: Long,
    val etag: String? = null,
    val lastModified: String? = null,
    val contentType: String? = null,
) {
    val ifRangeValidator: String?
        get() = etag?.takeIf { it.isNotBlank() && !it.startsWith("W/", ignoreCase = true) }
            ?: lastModified?.takeIf(String::isNotBlank)

    fun toJson(): JSONObject = JSONObject()
        .put("fingerprint", fingerprint)
        .put("expectedBytes", expectedBytes)
        .put("etag", etag)
        .put("lastModified", lastModified)
        .put("contentType", contentType)

    companion object {
        fun fromJson(json: JSONObject): TransferResumeState? {
            val fp = json.string("fingerprint") ?: return null
            return TransferResumeState(
                fingerprint = fp,
                expectedBytes = json.optLong("expectedBytes", 0L).coerceAtLeast(0L),
                etag = json.string("etag"),
                lastModified = json.string("lastModified"),
                contentType = json.string("contentType"),
            )
        }
    }
}

internal class AudioTransfer(
    private val resource: DownloadResource,
    private val partial: File,
    private val resourceFingerprint: String = defaultFingerprint(resource),
    private val authorize: ((java.net.URI) -> Unit)? = null,
    private val mediaHttpClient: OkHttpClient = lxMediaClient,
    private val checkSpace: ((Long) -> Unit)? = null,
) {
    private val metaFile: File = File(partial.parentFile, "${partial.name}.meta.json")

    suspend fun download(progress: suspend (Int) -> Unit) {
        downloadDetailed { progress(it.percent) }
    }

    private data class ReceiveOutcome(
        val state: TransferResumeState?,
        val inlineSha256: String? = null,
        val inlineMd5: String? = null,
    )

    suspend fun downloadDetailed(onProgress: suspend (TransferProgress) -> Unit): TransferResult {
        val expected = resource.bytes
        val expectedMd5 = resource.md5?.trim()?.takeIf(String::isNotEmpty)
        var state = loadResumeState()

        // Validate existing partial file against sidecar resource identity before resuming
        if (partial.isFile && partial.length() > 0L) {
            val sizeMismatch = expected > 0L && partial.length() > expected
            val sidecarMismatch = state != null && (
                state.fingerprint != resourceFingerprint ||
                    (expected > 0L && state.expectedBytes > 0L && state.expectedBytes != expected) ||
                    (state.expectedBytes > 0L && partial.length() > state.expectedBytes)
                )
            // Without a cryptographic MD5 checksum, never resume a partial file lacking verified identity metadata
            val unverifiedNonMd5Partial = expectedMd5 == null && state == null
            if (sizeMismatch || sidecarMismatch || unverifiedNonMd5Partial) {
                resetPartial()
                state = null
            }
        } else {
            metaFile.delete()
            state = null
        }

        val effectiveExpected = expected.takeIf { it > 0L } ?: state?.expectedBytes ?: 0L
        var inlineSha256: String? = null
        var inlineMd5: String? = null
        if (effectiveExpected <= 0L || partial.length() < effectiveExpected) {
            val outcome = receiveWithRecovery(state, computeMd5 = expectedMd5 != null, onProgress = onProgress)
            state = outcome.state
            inlineSha256 = outcome.inlineSha256
            inlineMd5 = outcome.inlineMd5
        }

        val finalSize = partial.length()
        val authoritativeExpected = expected.takeIf { it > 0L } ?: state?.expectedBytes?.takeIf { it > 0L } ?: 0L
        if (finalSize <= 0L || (authoritativeExpected > 0L && finalSize != authoritativeExpected)) {
            throw InvalidAudioTransfer("下载文件长度校验失败")
        }

        val (sha256, computedMd5) = if (inlineSha256 != null && (expectedMd5 == null || inlineMd5 != null)) {
            inlineSha256 to inlineMd5
        } else {
            computeHashes(partial, computeMd5 = expectedMd5 != null)
        }
        if (expectedMd5 != null && !computedMd5.equals(expectedMd5, ignoreCase = true)) {
            throw InvalidAudioTransfer("音频 MD5 校验失败")
        }
        val contentType = state?.contentType
        metaFile.delete()
        onProgress(TransferProgress(finalSize, if (authoritativeExpected > 0L) authoritativeExpected else finalSize, 100, 0L))
        return TransferResult(bytes = finalSize, sha256 = sha256, md5 = expectedMd5 ?: computedMd5, contentType = contentType)
    }

    private suspend fun receiveWithRecovery(
        initialState: TransferResumeState?,
        computeMd5: Boolean,
        onProgress: suspend (TransferProgress) -> Unit,
    ): ReceiveOutcome {
        return try {
            receive(initialState, computeMd5, onProgress)
        } catch (changed: ChangedResourceException) {
            // Remote representation changed or 416 occurred during resume: cleanly restart from byte 0 once
            resetPartial()
            receive(null, computeMd5, onProgress)
        }
    }

    private suspend fun receive(
        existingState: TransferResumeState?,
        computeMd5: Boolean,
        onProgress: suspend (TransferProgress) -> Unit,
    ): ReceiveOutcome {
        val offset = if (partial.isFile) partial.length() else 0L
        val expected = resource.bytes
        val remainingNeeded = if (expected > 0L) (expected - offset).coerceAtLeast(0L) else 0L
        checkSpace?.invoke(remainingNeeded)

        val connection = openWithSafeRedirects(resource.uri, offset, existingState?.ifRangeValidator)
        try {
            val code = connection.code
            val contentLength = connection.contentLengthLong.takeIf { it > 0L }
            val contentRange = connection.header("Content-Range")
            val responseEtag = connection.header("ETag")?.trim()?.takeIf(String::isNotEmpty)
            val responseLastModified = connection.header("Last-Modified")?.trim()?.takeIf(String::isNotEmpty)
            val responseContentType = connection.header("Content-Type")
                ?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)

            if (code == 416) {
                val rangeTotal = parseUnsatisfiableTotal(contentRange)
                if (rangeTotal != null && rangeTotal == offset && offset > 0L &&
                    (expected <= 0L || expected == rangeTotal) &&
                    (existingState == null || existingState.fingerprint == resourceFingerprint)
                ) {
                    return ReceiveOutcome(
                        existingState ?: TransferResumeState(resourceFingerprint, rangeTotal, responseEtag, responseLastModified, responseContentType),
                    )
                }
                throw ChangedResourceException("断点位置与远端文件大小不匹配（HTTP 416）")
            }

            if (code in setOf(200, 206) && isRejectedContentType(responseContentType)) {
                throw InvalidAudioTransfer("服务器返回了非音频内容（$responseContentType）")
            }

            val rangeTotal = if (code == 206) parseRangeTotal(contentRange) else null
            val totalExpected = when {
                expected > 0L -> expected
                code == 206 -> rangeTotal ?: 0L
                code == 200 -> contentLength ?: 0L
                else -> 0L
            }

            val start = when (code) {
                200 -> {
                    if (expected > 0L && contentLength != null && contentLength != expected) {
                        throw InvalidAudioTransfer("响应文件大小与预期不符")
                    }
                    0L
                }
                206 -> {
                    if (offset <= 0L) throw InvalidAudioTransfer("意外的分段响应（HTTP 206）")
                    if (totalExpected > 0L) {
                        if (!matchesRange(contentRange, offset, totalExpected)) {
                            throw ChangedResourceException("远端分段范围不匹配")
                        }
                        if (contentLength != null && contentLength != totalExpected - offset) {
                            throw ChangedResourceException("远端分段内容长度与范围不一致")
                        }
                    } else if (contentRange?.startsWith("bytes $offset-") != true) {
                        throw ChangedResourceException("远端分段头无效")
                    }
                    if (existingState != null && !validatorsMatch(existingState, responseEtag, responseLastModified)) {
                        throw ChangedResourceException("远端文件标识已变化，禁止拼接续传")
                    }
                    offset
                }
                else -> throw IOException("下载服务器暂时不可用（HTTP $code）")
            }

            if (totalExpected > 0L) {
                checkSpace?.invoke((totalExpected - start).coerceAtLeast(0L))
            }

            val updatedState = TransferResumeState(
                fingerprint = resourceFingerprint,
                expectedBytes = totalExpected,
                etag = responseEtag ?: existingState?.etag?.takeIf { start > 0L },
                lastModified = responseLastModified ?: existingState?.lastModified?.takeIf { start > 0L },
                contentType = responseContentType ?: existingState?.contentType?.takeIf { start > 0L },
            )
            saveResumeState(updatedState)

            val shaDigest = if (start == 0L) MessageDigest.getInstance("SHA-256") else null
            val md5Digest = if (start == 0L && computeMd5) MessageDigest.getInstance("MD5") else null
            var downloaded = start
            var lastReportMs = System.nanoTime() / 1_000_000L
            var lastReportBytes = start
            var lastPercent = if (totalExpected > 0L) (start * 100L / totalExpected).toInt() - 5 else -1
            connection.inputStream().use { input ->
                FileOutputStream(partial, start > 0L).use { rawOut ->
                    val output = rawOut.buffered(RESUME_CHUNK_BYTES)
                    val buffer = ByteArray(RESUME_CHUNK_BYTES)
                    var count = input.read(buffer)
                    while (count != -1) {
                        currentCoroutineContext().ensureActive()
                        resource.pluginMedia?.check()
                        downloaded += count
                        if (totalExpected > 0L && downloaded > totalExpected) throw InvalidAudioTransfer()
                        if (downloaded > MAX_DOWNLOAD_BYTES) throw InvalidAudioTransfer("下载音频超出大小限制")
                        shaDigest?.update(buffer, 0, count)
                        md5Digest?.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        val nowMs = System.nanoTime() / 1_000_000L
                        val elapsedMs = nowMs - lastReportMs
                        val percent = if (totalExpected > 0L) (downloaded * 100L / totalExpected).toInt().coerceAtMost(99) else 0
                        if (elapsedMs >= 250L || (totalExpected > 0L && percent >= lastPercent + 3)) {
                            val speed = if (elapsedMs > 0L) ((downloaded - lastReportBytes) * 1000L / elapsedMs).coerceAtLeast(0L) else 0L
                            onProgress(TransferProgress(downloaded, totalExpected, percent, speed))
                            lastReportMs = nowMs
                            lastReportBytes = downloaded
                            lastPercent = percent
                        }
                        count = input.read(buffer)
                    }
                    output.flush()
                    runCatching { rawOut.fd.sync() }
                }
            }
            if (totalExpected > 0L && downloaded != totalExpected) throw IOException("音频传输中断")
            return ReceiveOutcome(
                state = updatedState.copy(expectedBytes = if (totalExpected > 0L) totalExpected else downloaded),
                inlineSha256 = shaDigest?.let { Hex.lower(it.digest()) },
                inlineMd5 = md5Digest?.let { Hex.lower(it.digest()) },
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun openWithSafeRedirects(initialUri: java.net.URI, offset: Long, ifRange: String?): TransferBody {
        val gate = authorize
        return if (gate != null) openApproved(initialUri, offset, ifRange, gate) else openPlatform(initialUri, offset, ifRange)
    }

    private fun openApproved(
        initialUri: java.net.URI,
        offset: Long,
        ifRange: String?,
        gate: (java.net.URI) -> Unit,
    ): TransferBody {
        var current = lxNetworkUrl(initialUri.toString())
        var secure = false
        val client = mediaHttpClient.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
        repeat(MAX_REDIRECTS + 1) { hop ->
            gate(current)
            val request = Request.Builder().url(current.toASCIIString()).afterSecureMedia(secure)
                .header("Accept-Encoding", "identity")
                .apply { if (lxOrigin(current) == lxOrigin(initialUri)) header("Referer", resource.referer) }
            if (offset > 0L) {
                request.header("Range", "bytes=$offset-")
                ifRange?.let { request.header("If-Range", it) }
            }
            val response = client.newCall(request.build()).execute()
            if (response.code in setOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")
                response.close()
                if (hop >= MAX_REDIRECTS || location.isNullOrBlank()) throw InvalidAudioTransfer("下载重定向次数过多或地址无效")
                secure = secure || current.scheme == "https"
                current = lxNetworkUrl(current.resolve(location.trim()).toString())
                return@repeat
            }
            val body = response.body
            return TransferBody(
                response.code,
                body?.contentLength() ?: -1L,
                { response.header(it) },
                { body?.byteStream() ?: java.io.ByteArrayInputStream(ByteArray(0)) },
                { response.close() },
            )
        }
        throw InvalidAudioTransfer("下载重定向次数过多")
    }

    private fun openPlatform(initialUri: java.net.URI, offset: Long, ifRange: String?): TransferBody {
        var currentUri = initialUri
        val requireHttps = initialUri.scheme.equals("https", ignoreCase = true)
        resource.pluginMedia?.checkDownload()
        val client = (resource.pluginMedia?.client ?: mediaHttpClient).newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        repeat(MAX_REDIRECTS + 1) { hop ->
            if (resource.pluginMedia == null && !isSafeRedirectTarget(currentUri, requireHttps)) {
                throw InvalidAudioTransfer("拒绝不安全的下载地址")
            }
            val request = Request.Builder()
                .url(currentUri.toASCIIString())
                .header("Accept-Encoding", "identity")
                .apply { if (lxOrigin(currentUri) == lxOrigin(initialUri)) header("Referer", resource.referer) }
            if (offset > 0L) {
                request.header("Range", "bytes=$offset-")
                if (ifRange != null) request.header("If-Range", ifRange)
            }
            val response = client.newCall(request.build()).execute()
            val code = response.code
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")
                response.close()
                if (hop >= MAX_REDIRECTS || location.isNullOrBlank()) {
                    throw InvalidAudioTransfer("下载重定向次数过多或地址无效")
                }
                val next = runCatching { currentUri.resolve(location.trim()) }.getOrNull()
                    ?: throw InvalidAudioTransfer("下载重定向地址无效")
                if (!isSafeRedirectTarget(next, requireHttps)) {
                    throw InvalidAudioTransfer("拒绝不安全的下载重定向目标")
                }
                currentUri = next
                return@repeat
            }
            val body = response.body
            return TransferBody(
                code,
                body?.contentLength() ?: -1L,
                { response.header(it) },
                { body?.byteStream() ?: java.io.ByteArrayInputStream(ByteArray(0)) },
                { response.close() },
            )
        }
        throw InvalidAudioTransfer("下载重定向次数过多")
    }

    private class TransferBody(
        val code: Int,
        val contentLengthLong: Long,
        private val headers: (String) -> String?,
        private val stream: () -> InputStream,
        private val release: () -> Unit,
    ) {
        fun header(name: String): String? = headers(name)
        fun inputStream(): InputStream = stream()
        fun disconnect() = release()
    }

    private fun resetPartial() {
        partial.delete()
        metaFile.delete()
    }

    private fun loadResumeState(): TransferResumeState? {
        if (!metaFile.isFile) return null
        return runCatching {
            TransferResumeState.fromJson(JSONObject(metaFile.readText(Charsets.UTF_8)))
        }.getOrNull()
    }

    private fun saveResumeState(state: TransferResumeState) {
        val dir = metaFile.parentFile ?: return
        dir.mkdirs()
        val temp = File.createTempFile("resume-", ".tmp", dir)
        try {
            temp.writeText(state.toJson().toString(), Charsets.UTF_8)
            OfflineStore.moveAtomically(temp, metaFile)
        } finally {
            temp.delete()
        }
    }

    private suspend fun computeHashes(file: File, computeMd5: Boolean): Pair<String, String?> {
        val shaDigest = MessageDigest.getInstance("SHA-256")
        val md5Digest = if (computeMd5) MessageDigest.getInstance("MD5") else null
        file.inputStream().buffered(64 * 1024).use { input ->
            val buffer = ByteArray(64 * 1024)
            var count = input.read(buffer)
            while (count != -1) {
                currentCoroutineContext().ensureActive()
                shaDigest.update(buffer, 0, count)
                md5Digest?.update(buffer, 0, count)
                count = input.read(buffer)
            }
        }
        val sha = Hex.lower(shaDigest.digest())
        val md5 = md5Digest?.let { Hex.lower(it.digest()) }
        return sha to md5
    }

    companion object {
        private const val MAX_DOWNLOAD_BYTES = 2_000_000_000L
        private const val MAX_REDIRECTS = 3
        internal const val RESUME_CHUNK_BYTES = 64 * 1024

        internal fun isSafeRedirectTarget(target: java.net.URI, requireHttps: Boolean): Boolean {
            val scheme = target.scheme?.lowercase(Locale.ROOT) ?: return false
            if (requireHttps && scheme != "https") return false
            if (scheme !in setOf("https", "http")) return false
            val host = target.host?.removeSurrounding("[", "]")?.takeIf(String::isNotBlank) ?: return false
            if (target.userInfo != null) return false
            val isAddressLiteral = ':' in host || host.all { it.isDigit() || it == '.' }
            if (isAddressLiteral) {
                val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
                if (lxLocalAddress(address)) return false
            }
            return true
        }

        internal fun defaultFingerprint(resource: DownloadResource): String {
            val identity = resource.pluginMedia?.let {
                "${it.provider.sourceId}|${it.revision}|${downloadResourceIdentity(resource)}"
            } ?: resource.md5?.lowercase(Locale.ROOT)
                ?: resource.fileId
                ?: resource.uri.rawPath.orEmpty()
            return OfflineStore.sha256Hex(
                listOf(identity, resource.quality?.wire.orEmpty(), resource.bytes.toString())
                    .joinToString("|")
                    .toByteArray(Charsets.UTF_8)
            ).take(32)
        }

        fun matchesRange(header: String?, start: Long, bytes: Long) =
            bytes > 0 && start in 0 until bytes && header == "bytes $start-${bytes - 1}/$bytes"

        internal fun parseRangeTotal(header: String?): Long? {
            if (header == null || !header.startsWith("bytes ")) return null
            return header.substringAfterLast('/', "").toLongOrNull()?.takeIf { it > 0L }
        }

        internal fun parseUnsatisfiableTotal(header: String?): Long? {
            if (header == null || !header.startsWith("bytes */")) return null
            return header.removePrefix("bytes */").trim().toLongOrNull()?.takeIf { it > 0L }
        }

        internal fun validatorsMatch(
            saved: TransferResumeState,
            responseEtag: String?,
            responseLastModified: String?,
        ): Boolean {
            if (saved.etag != null && responseEtag != null) {
                if (normalizeEtag(saved.etag) != normalizeEtag(responseEtag)) return false
            }
            if (saved.lastModified != null && responseLastModified != null) {
                if (saved.lastModified != responseLastModified) return false
            }
            return true
        }

        private fun normalizeEtag(raw: String): String =
            raw.trim().removePrefix("W/").removePrefix("w/").trim()

        internal fun isRejectedContentType(mime: String?): Boolean {
            if (mime == null) return false
            return mime.startsWith("text/") ||
                mime == "application/json" ||
                mime == "application/xml" ||
                mime == "application/xhtml+xml"
        }
    }
}
