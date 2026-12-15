// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Build
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CancellationException

private const val MaxDocumentBytes = 24 * 1024 * 1024
private val Digest = Regex("[0-9a-fA-F]{64}")
private val ListeningFile = Regex("listening-[A-Za-z0-9_-]{1,128}\\.json")

// Validate the Swift Data envelope without allocating a second decoded copy of a large package.
// The installer independently verifies the archive digest and pinned signature before adoption.
private fun String.isPackageData(): Boolean {
    if (length % 4 != 0) return false
    val end = length - when {
        endsWith("==") -> 2
        endsWith("=") -> 1
        else -> 0
    }
    for (i in 0 until end) when (this[i]) {
        in 'A'..'Z', in 'a'..'z', in '0'..'9', '+', '/' -> Unit
        else -> return false
    }
    return true
}

/** One consistent directory view per round. Both providers implement the same conditional writes. */
internal class SyncRepository(
    private val storage: SyncStorage, private val clock: SyncClock,
    create: Boolean = false, private val active: () -> Boolean = { true },
) : SyncFiles {
    override val deviceID = clock.device
    override val deviceName = Build.MODEL?.take(80)?.ifBlank { null } ?: "Android"
    private val listings = mutableMapOf<String, Map<String, SyncEntry>>()
    private val discovered = linkedMapOf<String, SyncDevice>()
    val devices get() = discovered.values.sortedByDescending { it.updatedAt }
    private val root: SyncEntry
    val folderName get() = storage.root.name.ifBlank { root.name }
    private val folders by lazy {
        val devices = directory(root, "Devices")
        val result = linkedMapOf<String, SyncEntry>()
        for (item in children(devices).values) {
            if (!item.directory || !HandoffCodec.uuid(item.name)) continue
            if (result.put(item.name.uppercase(Locale.ROOT), item) != null) throw IOException("同步设备目录重复")
        }
        result
    }
    private val own by lazy { folders.getOrPut(deviceID) { directory(directory(root, "Devices"), deviceID) } }

    init {
        val base = storage.root
        root = if (base.name == "Coda" || children(base).containsKey("repository.json")) base
            else directory(base, "Coda", create)
        val manifest = children(root)["repository.json"]
        if (manifest == null && create) {
            write(root, "repository.json", JSONObject().put("application", "Coda").put("schemaVersion", 1))
        } else {
            val record = read(manifest ?: throw IOException("同步清单不可用"), 65536)
            if (record.opt("application") != "Coda" || record.opt("schemaVersion") != 1)
                throw IOException("不支持的同步目录或版本")
        }
    }

    override fun checkActive() {
        if (!active() || Thread.currentThread().isInterrupted) throw CancellationException("同步连接已变更")
    }

    private fun children(parent: SyncEntry): Map<String, SyncEntry> = listings.getOrPut(parent.key) {
        checkActive()
        val result = linkedMapOf<String, SyncEntry>()
        for (item in storage.list(parent)) {
            if (result.put(item.name, item) != null) throw IOException("同步目录有重名文件")
        }
        result
    }

    private fun directory(parent: SyncEntry, name: String, create: Boolean = true): SyncEntry {
        require(name.syncComponent())
        val existing = children(parent)[name]
        if (existing != null && existing.directory) return existing
        if (!create || existing != null) throw IOException("同步子目录不可用")
        checkActive()
        val dir = storage.mkdir(parent, name)
        listings[parent.key] = children(parent) + (name to dir)
        return dir
    }

    private fun read(entry: SyncEntry, limit: Int = MaxDocumentBytes): JSONObject {
        checkActive()
        if (entry.directory) throw IOException("同步文件类型无效")
        val bytes = storage.read(entry, limit)
        checkActive()
        return try {
            val input = JSONTokener(bytes.decodeToString(throwOnInvalidSequence = true))
            val data = input.nextValue()
            require(data is JSONObject && input.nextClean() == '\u0000')
            data
        } catch (_: Exception) {
            throw IOException("同步记录损坏")
        } catch (_: StackOverflowError) {
            throw IOException("同步记录层级过深")
        }
    }

    private fun write(parent: SyncEntry, name: String, data: JSONObject) {
        require(name.syncComponent())
        val expected = children(parent)[name]
        if (expected?.directory == true) throw IOException("同步文件名冲突")
        val bytes = data.toString().encodeToByteArray()
        if (bytes.size > MaxDocumentBytes) throw IOException("同步文件过大")
        checkActive()
        storage.replace(parent, name, expected, bytes)
        listings.remove(parent.key)
    }

    private fun record(folder: SyncEntry, domain: SyncDomain): JSONObject? {
        val index = children(folder)
        val pointer = index["${domain.file}.json"] ?: index["${domain.file}.previous.json"] ?: return null
        val data = read(pointer, if (domain == SyncDomain.Playback) 512 * 1024 else MaxDocumentBytes)
        val revision = SettingRevision.decode(data.optJSONObject("revision"))
        val time = (data.opt("updatedAt") as? Number)?.toDouble() ?: throw IOException("同步时间无效")
        if (data.opt("schemaVersion") != 1 || revision == null || !revision.deviceID.equals(folder.name, true) ||
            !time.isFinite() || time !in -978307200.0..253402300799.0 || data.opt("deviceName") !is String ||
            (!data.isNull("payload") && data.optJSONObject("payload") == null)) throw IOException("同步记录版本或设备无效")
        observe(revision)
        val updatedAt = ((time + 978307200) * 1000).toLong()
        if (revision.deviceID != deviceID && updatedAt > (discovered[revision.deviceID]?.updatedAt ?: 0L)) {
            discovered[revision.deviceID] = SyncDevice(revision.deviceID,
                data.getString("deviceName").safeDisplayText().orEmpty().take(80), updatedAt)
        }
        return data
    }

    override fun records(domain: SyncDomain): List<JSONObject> = folders.values.mapNotNull { folder ->
        try { record(folder, domain) }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            // Never overwrite a corrupt local record. Other healthy devices remain usable.
            if (folder.name.equals(deviceID, true) || error is ICloudException || error is SecurityException) throw error
            CodaLogger.event(LogModule.SYNC, "record.unavailable." + domain.file, LogLevel.WARN)
            null
        }
    }

    fun ownRecord(domain: SyncDomain): JSONObject? = folders[deviceID]?.let { record(it, domain) }

    override fun publish(domain: SyncDomain, payload: JSONObject?) =
        writeRecord(domain, deviceRecord(payload))

    fun writeRecord(domain: SyncDomain, value: JSONObject) {
        require(SettingRevision.decode(value.optJSONObject("revision"))?.deviceID == deviceID)
        clock.flush()
        write(own, "${domain.file}.json", value)
    }

    override fun observe(revision: SettingRevision) = clock.see(revision.counter)
    override fun nextRevision() = clock.next()

    fun pointer(device: String) = folders[device.uppercase(Locale.ROOT)]?.let { record(it, SyncDomain.Playback) }
    fun hasQueue(id: String) = children(own)["Queues"]?.takeIf { it.directory }?.let { folder ->
        children(folder).values.any { !it.directory && it.name.equals("$id.json", true) }
    } == true

    fun queue(device: String, revision: String): JSONObject {
        val dir = folders[device.uppercase(Locale.ROOT)] ?: throw IOException("接续设备不可用")
        val folder = directory(dir, "Queues", false)
        val file = children(folder).values.singleOrNull { it.name.equals("$revision.json", true) }
        return read(file ?: throw IOException("播放队列尚未同步"))
    }

    fun writeQueue(revision: String, data: JSONObject, previous: String?) {
        require(HandoffCodec.uuid(revision))
        val folder = directory(own, "Queues")
        val existing = children(folder)
        if (existing.keys.any { it.equals("$revision.json", true) }) throw IOException("播放队列版本冲突")
        write(folder, "$revision.json", data)
        val cutoff = System.currentTimeMillis() - 7L * 86400000
        for (item in existing.values) {
            val id = item.name.removeSuffix(".json")
            if (item.modified in 1 until cutoff && !item.directory && !id.equals(previous, true) &&
                item.name.endsWith(".json") && HandoffCodec.uuid(id)) {
                checkActive()
                try { storage.delete(item) } catch (error: IOException) {
                    if (error is ICloudException) throw error
                    // Unreferenced queues can be removed on the next successful write.
                }
            }
        }
    }

    private fun packageFile(folder: SyncEntry, digest: String): SyncEntry? {
        require(Digest.matches(digest))
        return children(folder)["Packages"]?.takeIf { it.directory }?.let { children(it)["$digest.json"] }
            ?.takeUnless { it.directory }
    }

    override fun hasPackage(digest: String) = packageFile(own, digest) != null

    override fun readPackage(digest: String): JSONObject {
        require(Digest.matches(digest))
        for (device in folders.values) {
            try {
                val entry = packageFile(device, digest) ?: continue
                val data = read(entry)
                if (data.length() > 0 && data.keys().asSequence().all {
                        (data.opt(it) as? String)?.isPackageData() == true
                    }) return data
            } catch (error: IOException) {
                if (error is ICloudException) throw error
                // A damaged or unavailable replica must not hide another device's package.
            }
        }
        throw IOException("插件资源还未同步")
    }

    override fun writePackage(digest: String, data: JSONObject, force: Boolean) {
        require(Digest.matches(digest))
        if (force || !hasPackage(digest)) write(directory(own, "Packages"), "$digest.json", data)
    }

    override fun prunePackages(keep: Set<String>) {
        val directory = children(own)["Packages"]?.takeIf { it.directory } ?: return
        for (file in children(directory).values) {
            val digest = file.name.removeSuffix(".json")
            if (!file.directory && file.name.endsWith(".json") && Digest.matches(digest) && digest !in keep) {
                checkActive()
                storage.delete(file)
                listings.remove(directory.key)
            }
        }
    }

    fun withdrawListening() {
        val file = children(root)["listening-$deviceID.json"]?.takeUnless { it.directory } ?: return
        checkActive()
        storage.delete(file)
        listings.remove(root.key)
    }

    override fun listeningNames() = children(root).values.filter { !it.directory && ListeningFile.matches(it.name) }.map { it.name }
    override fun readListening(name: String): JSONObject {
        require(ListeningFile.matches(name))
        return read(children(root).getValue(name))
    }
    override fun writeListening(name: String, data: JSONObject) {
        require(name == "listening-$deviceID.json")
        write(root, name, data)
    }
}
