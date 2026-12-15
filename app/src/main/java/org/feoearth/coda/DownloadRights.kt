// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

/** SDK v1 has no export grant. Older plugins may provide a clear, full file for
 * device storage, subject to the user's separate download permission. Never
 * infer an export grant from a playback URL, a cache entry or a decryption key. */
internal enum class DownloadRights { Denied, Device, Export }

private val downloadFlags = listOf("download", "downloadable", "canDownload", "allowDownload", "downloadAllowed",
    "offline", "allowOffline", "offlineAllowed", "canSaveOffline", "deviceOwned")
private val exportFlags = listOf("export", "exportable", "canExport", "allowExport", "exportAllowed")
private val negativeValues = setOf("false", "0", "none", "")
private val restrictedFlags = listOf("drm", "drmProtected", "protected", "encrypted", "preview", "previewOnly",
    "trial", "streamOnly", "streamingOnly", "playbackOnly", "accountBound", "downloadRestricted")

internal fun pluginDownloadRights(metadata: JSONObject?, answer: JSONObject?): DownloadRights {
    val declarations = listOfNotNull(metadata, answer).flatMap {
        listOfNotNull(it, it.optJSONObject("rights"), it.optJSONObject("permissions"))
    }
    fun JSONObject.enabled(key: String) = optBoolean(key, false) || opt(key) == 1
    if (declarations.any { item ->
            !item.isNull("encryption") || !item.string("downloadRestriction").isNullOrBlank() ||
                downloadFlags.any { !item.isNull(it) && !item.enabled(it) } ||
                restrictedFlags.any { !item.isNull(it) && item.opt(it)?.toString()?.lowercase().orEmpty() !in negativeValues }
        }) return DownloadRights.Denied
    val exports = declarations.flatMap { item -> exportFlags.filterNot(item::isNull).map { item.enabled(it) } }
    return if (exports.isNotEmpty() && exports.all { it }) DownloadRights.Export else DownloadRights.Device
}

internal fun MusicProvider.allowsDownload(): Boolean =
    PluginHub.allowed(this, "download") && !previewOnly() && !foreignAudio() &&
        pluginDownloadRights(PluginHub.metadata(this, "playback.audio@1"), null) != DownloadRights.Denied

/** A URL-only source cannot describe container protection. Skip media payloads
 * and inspect MP4 metadata even when the movie box follows the audio data. */
internal fun requireClearDownload(file: java.io.File) {
    java.io.RandomAccessFile(file, "r").use { input ->
        val length = input.length()
        if (length < 8) return
        input.seek(4)
        if (input.readInt() != 0x66747970) return // ftyp
        var movie = false
        var remaining = 4096
        fun boxes(start: Long, end: Long, depth: Int) {
            if (depth > 10 || start > end) throw InvalidAudioTransfer("音频容器结构异常")
            var position = start
            while (position <= end - 8) {
                if (--remaining < 0) throw InvalidAudioTransfer("音频容器结构异常")
                input.seek(position)
                val size = input.readInt().toLong() and 0xffffffffL
                val type = input.readInt()
                val boxSize = when (size) {
                    0L -> end - position
                    1L -> input.readLong()
                    else -> size
                }
                val payload = input.filePointer
                if (boxSize < payload - position || boxSize > end - position)
                    throw InvalidAudioTransfer("音频容器不完整")
                position += boxSize
                when (type) {
                    // Protected audio entries and protection-system boxes (enca, sinf, pssh, tenc, drms).
                    0x656e6361, 0x73696e66, 0x70737368, 0x74656e63, 0x64726d73 ->
                        throw DownloadNotAuthorizedException("不能保存受保护的音频")
                    0x6d6f6f76 -> { // moov
                        movie = true
                        boxes(payload, position, depth + 1)
                    }
                    // trak, mdia, minf, stbl, moof, traf. Skip artwork, text metadata and payload bytes.
                    0x7472616b, 0x6d646961, 0x6d696e66, 0x7374626c, 0x6d6f6f66, 0x74726166 ->
                        boxes(payload, position, depth + 1)
                    0x73747364 -> boxes(payload + 8, position, depth + 1) // stsd version, flags and count
                }
            }
            if (position != end) throw InvalidAudioTransfer("音频容器不完整")
        }
        boxes(0L, length, 0)
        if (!movie) throw InvalidAudioTransfer("无法检查音频容器")
    }
}
