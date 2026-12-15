// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.bouncycastle.math.ec.rfc8032.Ed25519
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal data class StagedPlugin(
    val manifest: PluginManifest,
    val directory: File,
    val digest: String,
    val signedBy: String?,
    val origin: String,
    val indexUrl: String?,
)

internal const val PLUGIN_ARCHIVE_LIMIT = 32 * 1024 * 1024
internal const val PLUGIN_DOCUMENT_LIMIT = 1024 * 1024
private const val EXPANDED_LIMIT = PLUGIN_ARCHIVE_LIMIT * 2L
private const val SIGNATURE_FILE = "coda.sig.json"
private const val MAX_ENTRIES = 8192

internal fun InputStream.copyPluginData(output: OutputStream?, limit: Long, transfer: PackageTransfer? = null): Long {
    val buffer = ByteArray(16 * 1024)
    var count = 0L
    while (true) {
        transfer?.checkActive()
        val n = read(buffer)
        if (n < 0) return count
        count += n
        require(count <= limit) { "插件数据超出大小限制" }
        output?.write(buffer, 0, n)
    }
}

/** ZipFile requires a complete central directory. Extract only ordinary files into a fresh directory,
 * never links. Limit the actual stream independently of sizes advertised in the directory. */
internal object PluginArchive {
    fun extract(archive: File, directory: File, transfer: PackageTransfer? = null) {
        require(archive.length() <= PLUGIN_ARCHIVE_LIMIT) { "插件包超过 32 MB" }
        val count = inspectDirectory(archive)
        ZipFile(archive).use { zip ->
            require(zip.size() == count) { "插件包文件数量无效" }
            val entries = zip.entries().asSequence().toList()
            val files = entries.filterNot { it.isDirectory || it.name.startsWith("__MACOSX/") }
            val top = files.map { it.name.substringBefore('/', "") }.filter { it.isNotEmpty() }.distinct().singleOrNull()
            val prefix = if (top != null && files.none { it.name == "plugin.json" } &&
                files.any { it.name == "$top/plugin.json" }) "$top/" else ""
            val paths = mutableSetOf<String>()
            var remaining = EXPANDED_LIMIT
            for (entry in entries) {
                transfer?.checkActive()
                val path = entry.name.removeSuffix("/")
                val parts = path.split('/')
                require(path.length in 1..4096 && parts.size <= 64 && path.none { it.isISOControl() || it == '\\' || it == ':' } &&
                    parts.none { it.isEmpty() || it == "." || it == ".." }) { "插件包含不安全的路径" }
                val key = Normalizer.normalize(path, Normalizer.Form.NFC).lowercase(Locale.ROOT)
                require(paths.add(key)) { "插件包包含重复路径" }
                require(entry.method == ZipEntry.STORED || entry.method == ZipEntry.DEFLATED) { "不支持此压缩方式" }
                require(entry.size in 0..remaining) { "插件包解压后超过 64 MB" }
                if (entry.isDirectory) {
                    require(entry.size == 0L) { "插件目录无效" }
                    continue
                }
                if (path.startsWith("__MACOSX/") || !path.startsWith(prefix)) continue
                val relative = path.removePrefix(prefix)
                if (relative.split('/').any { it.startsWith('.') }) continue
                val target = File(directory, relative)
                val parent = checkNotNull(target.parentFile)
                require((parent.isDirectory || parent.mkdirs()) && target.createNewFile()) { "插件包路径冲突" }
                val crc = CRC32()
                val size = CheckedInputStream(zip.getInputStream(entry), crc).use { stream ->
                    target.outputStream().use { output ->
                        stream.copyPluginData(output, entry.size, transfer).also { output.fd.sync() }
                    }
                }
                require(size == entry.size && crc.value == entry.crc) { "插件包文件校验失败" }
                remaining -= size
            }
        }
    }

    // ZipFile hides Unix mode bits and resolves ZIP64 transparently. Check these before it can
    // allocate a table from untrusted entry counts. This format only supports single-disk ZIP32.
    private fun inspectDirectory(archive: File): Int = RandomAccessFile(archive, "r").use { file ->
        fun read(offset: Long, data: ByteArray): ByteBuffer {
            file.seek(offset)
            file.readFully(data)
            return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        }
        fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xffff
        val start = maxOf(0L, file.length() - 22 - 65535)
        val tail = read(start, ByteArray((file.length() - start).toInt()))
        val end = (tail.limit() - 22 downTo 0).firstOrNull {
            tail.getInt(it) == 0x06054b50 && it + 22 + tail.u16(it + 20) == tail.limit()
        } ?: error("插件包缺少 ZIP 目录")
        val count = tail.u16(end + 10)
        var offset = tail.getInt(end + 16).toLong()
        require(count in 1..MAX_ENTRIES && tail.getInt(end + 4) == 0 && count == tail.u16(end + 8) &&
            offset >= 0 && offset + tail.getInt(end + 12) == start + end) { "插件包目录无效或使用了 ZIP64" }
        val header = ByteArray(46)
        val local = ByteArray(30)
        repeat(count) {
            val entry = read(offset, header)
            require(entry.getInt(0) == 0x02014b50 && entry.u16(8) and 1 == 0 && entry.u16(34) == 0 &&
                entry.getInt(20) >= 0 && entry.getInt(24) >= 0) { "插件包已加密或目录无效" }
            val mode = entry.u16(40) and 0xf000
            require(mode == 0 || mode == 0x4000 || mode == 0x8000) { "插件包含符号链接或特殊文件" }
            val nameSize = entry.u16(28)
            val body = entry.getInt(42).toLong()
            val record = read(body, local)
            require(nameSize in 1..4096 && record.getInt(0) == 0x04034b50 && record.u16(26) == nameSize &&
                record.u16(6) == entry.u16(8) && record.u16(8) == entry.u16(10) &&
                read(body + 30, ByteArray(nameSize)) == read(offset + 46, ByteArray(nameSize))) { "ZIP 文件头不一致" }
            offset += 46 + nameSize + entry.u16(30) + entry.u16(32)
        }
        require(offset == start + end) { "插件包目录大小无效" }
        count
    }

    /** Swift PluginArchive.files is a flat relative-path to Data dictionary, not a ZIP. */
    fun restoreFiles(files: JSONObject, directory: File) {
        require(files.length() in 1..MAX_ENTRIES)
        val seen = mutableSetOf<String>()
        var remaining = EXPANDED_LIMIT
        for (name in files.keys()) {
            require(safePluginPath(name) && name.count { it == '/' } < 64)
            require(seen.add(Normalizer.normalize(name, Normalizer.Form.NFC).lowercase(Locale.ROOT)))
            val encoded = files.opt(name) as? String ?: error("插件文件编码无效")
            require(encoded.length <= (remaining + 2) / 3 * 4)
            val data = Base64.getDecoder().decode(encoded)
            require(data.size <= remaining)
            remaining -= data.size
            val target = File(directory, name)
            val parent = checkNotNull(target.parentFile)
            require((parent.isDirectory || parent.mkdirs()) && target.createNewFile())
            target.outputStream().use { it.write(data); it.fd.sync() }
        }
    }

    fun inspect(directory: File, hostVersion: String, origin: String, indexUrl: String?): StagedPlugin {
        val digest = digest(directory)
        val manifest = PluginManifest.parse(File(directory, "plugin.json").document(), hostVersion)
        require(File(directory, manifest.main).isFile) { "缺少插件入口脚本" }
        val signature = File(directory, SIGNATURE_FILE)
        val key = if (signature.exists()) verifySignature(signature.document(), digest) else null
        val file = File(directory, manifest.main)
        val inspected = if (file.length() <= 2_097_152L) manifest.inspectEntry(file.readText()) else manifest
        return StagedPlugin(inspected, directory, digest, key, origin, indexUrl)
    }

    /** Mirrors PluginSDK: sorted UTF-8 relative path, NUL, lowercase file SHA-256, joined with LF.
     * Hidden files are never extracted and are forbidden on revalidation, even if added after review. */
    private fun digest(directory: File): String {
        require(directory.isDirectory && directory.canonicalFile == directory.absoluteFile) { "找不到插件目录" }
        val lines = sortedMapOf<String, String>()
        var remaining = EXPANDED_LIMIT
        directory.walkTopDown().onFail { _, error -> throw error }.forEach { file ->
            require(!Files.isSymbolicLink(file.toPath())) { "插件包含符号链接" }
            if (file.isDirectory) return@forEach
            val relative = file.relativeTo(directory).invariantSeparatorsPath
            require(file.isFile && safePluginPath(relative) && lines.size < MAX_ENTRIES) { "插件文件无效" }
            if (relative == SIGNATURE_FILE) return@forEach
            val sha = MessageDigest.getInstance("SHA-256")
            remaining -= DigestInputStream(file.inputStream(), sha).use { it.copyPluginData(null, remaining) }
            // Swift orders by normalized Unicode scalar values. UTF-8 has the same byte order;
            // map each unsigned byte to one code unit when building the sort key.
            val normalized = Normalizer.normalize(relative, Normalizer.Form.NFC)
            val key = String(normalized.toByteArray(), Charsets.ISO_8859_1)
            require(lines.put(key, relative + '\u0000' + Hex.lower(sha.digest())) == null) { "插件包包含重复路径" }
        }
        return Hashing.sha256Hex(lines.values.joinToString("\n"))
    }

    private fun verifySignature(json: JSONObject, digest: String): String {
        val key = Base64.getDecoder().decode(json.pluginString("publicKey"))
        val signature = Base64.getDecoder().decode(json.pluginString("signature"))
        val message = digest.toByteArray()
        require(key.size == Ed25519.PUBLIC_KEY_SIZE && signature.size == Ed25519.SIGNATURE_SIZE &&
            Ed25519.validatePublicKeyFull(key, 0) &&
            Ed25519.verify(signature, 0, key, 0, message, 0, message.size)) { "插件作者签名校验失败" }
        return Base64.getEncoder().encodeToString(key)
    }

    private fun File.document(): JSONObject {
        require(isFile && length() in 1..PLUGIN_DOCUMENT_LIMIT) { "缺少插件清单或文件大小无效" }
        return pluginDocument(readBytes().decodeToString(throwOnInvalidSequence = true))
    }
}

/** Android's recursive JSONTokener has no nesting limit and accepts comments. Bound it before parsing. */
internal fun pluginDocument(text: String): JSONObject {
    var quoted = false
    var escaped = false
    var depth = 0
    var entries = 0
    for (c in text) {
        if (quoted) {
            if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
        } else when (c) {
            '"' -> quoted = true
            '[', '{' -> require(++depth <= 32) { "插件 JSON 嵌套过深" }
            ']', '}' -> require(--depth >= 0) { "插件 JSON 无效" }
            ',' -> require(++entries <= 32768) { "插件 JSON 字段过多" }
            '/', '#', '\'', ';' -> error("插件 JSON 无效")
        }
    }
    require(!quoted && depth == 0) { "插件 JSON 无效" }
    val input = JSONTokener(text.removePrefix("\uFEFF"))
    val result = input.nextValue()
    require(result is JSONObject && input.nextClean() == '\u0000') { "插件 JSON 无效" }
    return result
}
