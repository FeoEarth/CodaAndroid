// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException

internal sealed interface PluginImport {
    data class Bundle(val staged: StagedPlugin) : PluginImport
    data class Subscription(val index: PluginIndex) : PluginImport
    data class Lx(val script: String) : PluginImport
}

/** All calls are blocking. Download and review happen before the registry's install transaction.
 * The registry commits by pointing at a verified digest, retaining its prior version until activation. */
internal class PluginPackages(
    base: File,
    private val hostVersion: String = CODA_PLUGIN_HOST_VERSION,
    private val download: ((url: String, fresh: Boolean) -> InputStream)? = null,
) {
    private val root = base.canonicalFile
    private val staging = File(root, "staging")
    private val versions = File(root, "packages")
    private val subscriptions = PluginSubscriptions(File(root, "indexes"))

    /** Called before intake opens on cold start. The encrypted registry decides what survived. */
    fun recover(installed: Set<String>) {
        staging.removePackageTree()
        versions.listFiles().orEmpty().filter { it.name !in installed }.forEach { it.removePackageTree() }
    }

    fun indexes(): List<PluginIndex> = subscriptions.list()
    fun subscribe(index: PluginIndex) = subscriptions.save(index)
    fun remove(url: String) = subscriptions.remove(url)

    private fun read(
        address: String, fresh: Boolean, transfer: PackageTransfer?, limit: Int = PLUGIN_ARCHIVE_LIMIT,
    ): PackageInput {
        transfer?.checkActive()
        return download?.invoke(address, fresh)?.let { PackageInput(it, transfer, limit = limit) }
            ?: openPluginUrl(address, fresh, transfer, limit)
    }

    fun refresh(url: String, transfer: PackageTransfer? = null): PluginIndex {
        val previous = indexes().firstOrNull { it.url == url } ?: error("此插件源已移除")
        require(!url.startsWith("local:")) { "本地插件源需要重新导入" }
        val fresh = fetchIndex(previous, transfer)
        transfer?.checkActive()
        subscriptions.save(fresh, replacing = previous)
        return fresh
    }

    // Only keep the outcome of a manual check, scoped to the exact installed package.
    private data class Offer(val installation: String, val digest: String, val entry: PluginIndexEntry)
    private val updates = java.util.concurrent.ConcurrentHashMap<String, Offer>()

    fun manifestUpdate(record: PluginRecord) = updates[record.id]
        ?.takeIf { it.installation == record.installation && it.digest == record.digest }?.entry
    fun hasManifestUpdate(record: PluginRecord) = manifestUpdate(record) != null

    fun checkManifest(record: PluginRecord, transfer: PackageTransfer? = null): PluginIndexEntry? {
        val offer = offer(record.manifest, transfer)
        transfer?.checkActive()
        if (offer == null) updates.remove(record.id)
        else updates[record.id] = Offer(record.installation, record.digest, offer)
        return offer
    }

    fun offer(manifest: PluginManifest, transfer: PackageTransfer? = null): PluginIndexEntry? {
        val address = manifest.updateURL ?: return null
        val json = fetchDocument(address, transfer)
        require(json.pluginOptional("id")?.let { it == manifest.id } != false) { "更新的插件 id 不符" }
        val entry = PluginIndexEntry.parse(json.put("id", manifest.id).put("name", manifest.name), null)
        requirePluginHost(entry.host, hostVersion)
        return entry.takeIf { isNewerPluginVersion(it.version, manifest.version) }
    }

    private fun fetchIndex(previous: PluginIndex, transfer: PackageTransfer?): PluginIndex {
        val url = previous.url
        val json = fetchDocument(url, transfer)
        val fresh = parsePackageIndex { PluginIndex.parse(url, json) }
        val pinned = previous.entries.filter { it.sha256 != null }.mapTo(hashSetOf()) { it.id }
        fresh.entries.firstOrNull { it.id in pinned && it.sha256 == null }?.let {
            throw PackageReadFailure("package-hash", "插件源缺少原有 SHA-256，已保留原插件源").forEntry(it)
        }
        return fresh
    }

    private fun fetchDocument(address: String, transfer: PackageTransfer?) =
        read(lxHttpsUrl(address).toASCIIString(), true, transfer, PLUGIN_DOCUMENT_LIMIT).use {
            val bytes = lxReadLimited(it, PLUGIN_DOCUMENT_LIMIT)
            parsePackageIndex { pluginDocument(bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")) }
        }

    fun inspectUrl(url: String, transfer: PackageTransfer? = null): PluginImport {
        val address = lxHttpsUrl(url).toASCIIString()
        fun load(fresh: Boolean) = read(address, fresh, transfer).use { sniff(it, address, address, transfer, fresh) }
        return try {
            load(false)
        } catch (failure: PackageReadFailure) {
            transfer?.checkActive()
            if (!failure.interruptedBody) throw failure
            pluginResult(null, PluginStage.Read, "retryBody", failure, final = false)
            load(true)
        }
    }

    fun inspect(input: InputStream, fileName: String, transfer: PackageTransfer? = null): PluginImport =
        sniff(PackageInput(input, transfer), fileName, "local:$fileName", transfer)

    private fun sniff(input: PackageInput, origin: String, indexUrl: String, transfer: PackageTransfer?, fresh: Boolean = false): PluginImport {
        val source = input.buffered()
        if (source.hasZipHeader()) {
            val result = unpack(source, origin, null, transfer)
            verified(result, pinned = false, input.status, fresh)
            return PluginImport.Bundle(result)
        }
        val bytes = lxReadLimited(source, CustomSourceScript.MAX_BYTES)
        val text = CustomSourceScript.decode(bytes)
        val body = text.trimStart()
        if (body.startsWith("<") || '\u0000' in text) {
            throw PackageReadFailure("package-kind", "不支持的文件或网页，请使用插件包或插件源直链")
        }
        if (body.startsWith("{")) {
            if (bytes.size > PLUGIN_DOCUMENT_LIMIT) throw PackageReadFailure("package-size", "插件源超过 1 MB")
            // Different documents often share the display name "index.json" in the document picker.
            val key = if (indexUrl.startsWith("local:")) "$indexUrl#${Hashing.sha256Hex(bytes).take(16)}" else indexUrl
            return parsePackageIndex { PluginImport.Subscription(PluginIndex.parse(key, pluginDocument(text))) }
        }
        return PluginImport.Lx(text)
    }

    fun stage(entry: PluginIndexEntry, transfer: PackageTransfer? = null): StagedPlugin {
        try {
            return stageEntry(entry, false, transfer)
        } catch (error: PackageReadFailure) {
            transfer?.checkActive()
            if (error.interruptedBody) {
                pluginResult(null, PluginStage.Read, "retryBody", error, final = false)
                return stageEntry(entry, true, transfer)
            }
            if (error.code != "package-hash") throw error
            val url = entry.indexUrl?.takeUnless { it.startsWith("local:") }
            val previous = url?.let { indexes().firstOrNull { it.url == url } }
            if (previous == null) {
                // Local catalogs and manifest offers can retry only the original, pinned bytes.
                pluginResult(null, PluginStage.Read, "retryPinned", error, final = false)
                return stageEntry(entry, true, transfer)
            }
            // A mutable CDN branch can serve different revisions at the two URLs. Recheck
            // exactly once, and only publish the refreshed catalog after verifying the retry.
            pluginResult(null, PluginStage.Read, "refreshIndex", error, final = false)
            val fresh = fetchIndex(previous, transfer)
            val updated = fresh.entries.singleOrNull {
                it.id == entry.id && it.sha256 != null &&
                    (it.version == entry.version || isNewerPluginVersion(it.version, entry.version))
            } ?: throw error
            val staged = stageEntry(updated, true, transfer)
            try {
                transfer?.checkActive()
                subscriptions.save(fresh, replacing = previous)
                return staged
            } catch (failure: Throwable) {
                discard(staged)
                throw failure
            }
        }
    }

    private fun stageEntry(entry: PluginIndexEntry, fresh: Boolean, transfer: PackageTransfer?): StagedPlugin {
        requirePluginHost(entry.host, hostVersion)
        val address = lxHttpsUrl(entry.url).toASCIIString()
        var status: Int? = null
        try {
            return read(address, fresh, transfer).use { stream ->
                status = stream.status
                val source = stream.buffered()
                if (!source.hasZipHeader()) throw PackageReadFailure("package-kind", "下载内容不是 ZIP 插件包，请检查插件源")
                unpack(source, address, entry, transfer).also {
                    verified(it, entry.sha256 != null, status, fresh)
                }
            }
        } catch (failure: PackageReadFailure) {
            throw failure.forEntry(entry, status)
        }
    }

    private fun verified(staged: StagedPlugin, pinned: Boolean, status: Int?, recovered: Boolean) {
        pluginResult(staged.manifest, PluginStage.Verify, if (pinned) "archiveAndSha256" else "archive",
            status = status, outcome = if (recovered) PluginOutcome.Recovered else PluginOutcome.OK)
    }

    private fun unpack(
        input: InputStream, origin: String, entry: PluginIndexEntry?, transfer: PackageTransfer?,
    ): StagedPlugin {
        require(staging.isDirectory || staging.mkdirs()) { "无法创建插件暂存目录" }
        val archive = File.createTempFile("package", ".zip", staging)
        val directory = File(staging, UUID.randomUUID().toString())
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            archive.outputStream().use { DigestInputStream(input, sha).copyPluginData(it, PLUGIN_ARCHIVE_LIMIT.toLong(), transfer) }
            transfer?.checkActive()
            if (entry?.sha256 != null && Hex.lower(sha.digest()) != entry.sha256) {
                throw PackageReadFailure("package-hash", "插件包 SHA-256 与插件源不符，请稍后刷新插件源")
            }
            require(directory.mkdir()) { "无法创建插件目录" }
            try {
                PluginArchive.extract(archive, directory, transfer)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                transfer?.checkActive()
                throw PackageReadFailure("package-archive", "插件包损坏或格式不受支持", failure)
            }
            transfer?.checkActive()
            val result = PluginArchive.inspect(directory, hostVersion, origin, entry?.indexUrl)
            transfer?.checkActive()
            if (entry != null && (result.manifest.id != entry.id || result.manifest.version != entry.version)) {
                throw PackageReadFailure("package-identity", "插件 id 或版本与插件源不符")
            }
            return result
        } catch (error: Throwable) {
            directory.removePackageTree()
            throw error
        } finally {
            archive.delete()
        }
    }

    fun stageSynced(files: org.json.JSONObject, origin: String, indexUrl: String?): StagedPlugin {
        require(staging.isDirectory || staging.mkdirs())
        val directory = File(staging, UUID.randomUUID().toString())
        require(directory.mkdir())
        try {
            PluginArchive.restoreFiles(files, directory)
            return PluginArchive.inspect(directory, hostVersion, origin, indexUrl)
        } catch (error: Throwable) {
            directory.removePackageTree()
            throw error
        }
    }

    @Synchronized fun syncFiles(record: PluginRecord): org.json.JSONObject {
        verify(record.id, record.digest, record.signedBy)
        val root = directory(record.id, record.digest)
        val files = org.json.JSONObject()
        val encoder = java.util.Base64.getEncoder()
        root.walkTopDown().onFail { _, error -> throw error }.forEach { entry ->
            require(!Files.isSymbolicLink(entry.toPath()))
            if (entry.isFile) files.put(entry.relativeTo(root).invariantSeparatorsPath, encoder.encodeToString(entry.readBytes()))
        }
        return files
    }

    fun discard(staged: StagedPlugin) {
        require(staged.directory.parentFile == staging)
        staged.directory.removePackageTree()
    }

    fun directory(id: String, digest: String): File {
        validatePluginId(id)
        require(pluginHashPattern.matches(digest)) { "插件摘要无效" }
        return File(File(versions, id), digest)
    }

    fun pageScript(record: PluginRecord, path: String): String {
        require(safePluginPath(path) && path.endsWith(".js")) { "无效的网页脚本路径" }
        val root = directory(record.id, record.digest)
        val file = File(root, path)
        require(file.isFile && file.canonicalFile == file && file.length() in 1..1_048_576)
        val bytes = file.readBytes()
        verify(record.id, record.digest, record.signedBy)
        require(file.readBytes().contentEquals(bytes))
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    fun verify(id: String, digest: String, pinnedKey: String?): PluginManifest {
        val actual = PluginArchive.inspect(directory(id, digest), hostVersion, "", null)
        require(actual.digest == digest && actual.manifest.id == id) { "插件内容已变更，请重新安装" }
        require(pinnedKey == null || actual.signedBy == pinnedKey) { "插件作者签名不匹配" }
        return actual.manifest
    }

    @Synchronized
    fun promote(staged: StagedPlugin, pinnedKey: String?): File {
        require(staged.directory.parentFile == staging)
        require(pinnedKey == null || staged.signedBy == pinnedKey) { "插件作者签名与已安装版本不符" }
        val checked = PluginArchive.inspect(staged.directory, hostVersion, staged.origin, staged.indexUrl)
        require(checked == staged) { "插件在确认后发生变化，请重新导入" }
        val target = directory(staged.manifest.id, staged.digest)
        val parent = checkNotNull(target.parentFile)
        require(parent.isDirectory || parent.mkdirs()) { "无法创建安装目录" }
        require(parent.canonicalFile == parent) { "插件安装目录无效" }
        if (target.exists()) {
            verify(staged.manifest.id, staged.digest, pinnedKey)
            // Signing a previously unsigned package does not change its content digest.
            if (staged.signedBy != null && pinnedKey == null) {
                Files.move(File(staged.directory, "coda.sig.json").toPath(), File(target, "coda.sig.json").toPath(), ATOMIC_MOVE)
            }
            discard(staged)
        } else {
            Files.move(staged.directory.toPath(), target.toPath(), ATOMIC_MOVE)
        }
        return target
    }

    @Synchronized
    fun prune(id: String, keep: Set<String>) {
        validatePluginId(id)
        val folder = File(versions, id)
        require(folder.canonicalFile == folder)
        folder.listFiles().orEmpty().filter { it.name !in keep }.forEach { it.removePackageTree() }
        if (keep.isEmpty()) folder.delete()
    }
}

// Never follow a link while cleaning up a failed revalidation or abandoned staging directory.
private fun File.removePackageTree() {
    if (!Files.isSymbolicLink(toPath())) listFiles()?.forEach { it.removePackageTree() }
    delete()
}

private fun BufferedInputStream.hasZipHeader(): Boolean {
    mark(4)
    val zip = read() == 0x50 && read() == 0x4b && read() == 3 && read() == 4
    reset()
    return zip
}

private inline fun <T> parsePackageIndex(parse: () -> T): T = try {
    parse()
} catch (cancel: CancellationException) {
    throw cancel
} catch (failure: PackageReadFailure) {
    throw failure
} catch (error: Exception) {
    throw PackageReadFailure("package-index", "插件源格式无效，请检查插件源地址或文件", error)
}
