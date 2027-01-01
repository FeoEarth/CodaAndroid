// SPDX-License-Identifier: AGPL-3.0-or-later
// Unified offline audio storage adapted from Coda's OfflineStore.swift and OfflineAudio.swift.
package org.feoearth.coda

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal object OfflineScope {
    /** Third-party downloads have their own local namespace and never borrow an official account scope. */
    const val CUSTOM_SOURCE = "custom-source"

    private val pluginScope = Regex("plugin-([a-z0-9._-]{1,64})-[a-f0-9]{64}")
    fun isPlugin(scope: String?) = scope != null && scope.startsWith("plugin-") && pluginScope.matches(scope)

    // Only completed files may use historical directories. Never reuse them as
    // grants for new requests or as a source of account credentials.
    private val legacyScope = Regex("(?:[0-9]+|(?:netease|kugou|qq|qishui|bodian)-[a-zA-Z0-9._-]{1,128})")
    fun isPlatformFile(scope: String?) = isPlugin(scope) || scope != null && legacyScope.matches(scope)

    fun forAccount(provider: MusicProvider?, accountId: String?): String? {
        if (provider == null) return null
        return "plugin-${provider.sourceId}-${Hashing.sha256Hex(accountId?.let { "account:$it" } ?: "guest")}"
    }

    fun activeFor(provider: MusicProvider?): String? {
        if (provider == null || PlaybackAccounts.version(provider).expired || !provider.allowsDownload() ||
            !PluginHub.supports(provider, "playback.audio@1", "getAudioSource")) return null
        return forAccount(provider, PluginHub.accountId(provider))
    }

    fun allActiveScopes(): List<String> = PluginHub.providers(matching = true).mapNotNull(::activeFor).distinct()

    fun providerOf(scope: String) = scopedProvider(scope) ?: MusicProvider.of("unknown")

    // Thousands of rows commonly share a scope. Memoize the parsed identity
    // only. Its label, login state and download permissions remain live.
    private val scopeProviders = FastLruCache<String, MusicProvider>(32, clearOnLowMemory = true)

    fun scopedProvider(scope: String): MusicProvider? = when {
        scope.startsWith("plugin-") -> scopeProviders.getOrPut(scope) {
            if (!isPlugin(scope)) return null
            MusicProvider.of(scope.substring("plugin-".length, scope.lastIndexOf('-')))
        }
        scope.startsWith("kugou-") -> MusicProvider.Kugou
        scope.startsWith("qq-") -> MusicProvider.QQ
        scope.startsWith("qishui-") -> MusicProvider.Qishui
        scope.startsWith("bodian-") -> MusicProvider.Bodian
        scope.startsWith("netease-") || scope.isNotEmpty() && scope.all { it in '0'..'9' } -> MusicProvider.Netease
        else -> null
    }
}

internal enum class OfflineAudioState { Complete, Missing }

internal data class OfflineAudioIdentity(
    val scope: String,
    val trackId: String,
    val provider: MusicProvider,
    val qualityWire: String,
    val format: String,
    val contentHash: String,
) {
    val assetId: String
        get() {
            val fields = listOf(scope, trackId, provider.name.lowercase(Locale.ROOT), qualityWire, format.lowercase(Locale.ROOT), contentHash.lowercase(Locale.ROOT))
            val encoded = fields.joinToString("") { "${it.toByteArray(Charsets.UTF_8).size}:$it" }
            return OfflineStore.sha256Hex(encoded.toByteArray(Charsets.UTF_8))
        }
}

internal data class OfflineAudioQualityMeta(
    val quality: AudioQuality,
    val bitrate: Int? = null,
    val estimatedBitrate: Boolean = false,
    val mime: String? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val bytes: Long = 0L,
    val durationMs: Long = 0L,
    val md5: String? = null,
    val sha256: String = "",
    val sourceId: String? = null,
    val sourcePlatform: MusicProvider? = null,
    val matchedTrackId: String? = null,
    val sourceRevision: String? = null,
    val requestedToken: String? = null,
    val resourceIdentity: String? = null,
    val fileId: String? = null,
    /** Missing on records committed before download rights were persisted. */
    val downloadRights: DownloadRights? = null,
) {
    fun toDetectedQuality(): DetectedQuality = DetectedQuality(
        quality = quality,
        bitrate = bitrate,
        estimated = estimatedBitrate,
        mime = mime,
        sampleRate = sampleRate,
        bitDepth = bitDepth,
    )

    fun toSpecification(): AudioSpecification? = mime?.takeIf(String::isNotBlank)?.let {
        AudioSpecification(it, sampleRate ?: 0, bitDepth ?: 0, channels ?: 0, bitrate)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("quality", quality.wire)
        .put("bitrate", bitrate)
        .put("estimatedBitrate", estimatedBitrate)
        .put("mime", mime)
        .put("sampleRate", sampleRate)
        .put("bitDepth", bitDepth)
        .put("channels", channels)
        .put("bytes", bytes)
        .put("durationMs", durationMs)
        .put("md5", md5)
        .put("sha256", sha256)
        .put("sourceId", sourceId)
        .put("sourcePlatform", sourcePlatform?.name)
        .put("matchedTrackId", matchedTrackId)
        .put("sourceRevision", sourceRevision)
        .put("requestedToken", requestedToken)
        .put("resourceIdentity", resourceIdentity)
        .put("fileId", fileId)
        .put("downloadRights", downloadRights?.name)

    companion object {
        fun fromJson(json: JSONObject): OfflineAudioQualityMeta = OfflineAudioQualityMeta(
            quality = AudioQuality.fromWire(json.string("quality")),
            bitrate = json.optInt("bitrate", 0).takeIf { it > 0 },
            estimatedBitrate = json.optBoolean("estimatedBitrate", false),
            mime = json.string("mime"),
            sampleRate = json.optInt("sampleRate", 0).takeIf { it > 0 },
            bitDepth = json.optInt("bitDepth", 0).takeIf { it > 0 },
            channels = json.optInt("channels", 0).takeIf { it > 0 },
            bytes = json.optLong("bytes", 0L).coerceAtLeast(0L),
            durationMs = json.optLong("durationMs", 0L).coerceAtLeast(0L),
            md5 = json.string("md5"),
            sha256 = json.optString("sha256", ""),
            sourceId = json.string("sourceId"),
            sourcePlatform = MusicProvider.decode(json.string("sourcePlatform")),
            matchedTrackId = json.string("matchedTrackId"),
            sourceRevision = json.string("sourceRevision"),
            requestedToken = json.string("requestedToken"),
            resourceIdentity = json.string("resourceIdentity"),
            fileId = json.string("fileId"),
            downloadRights = if (!json.has("downloadRights")) null else
                DownloadRights.entries.find { it.name == json.string("downloadRights") } ?: DownloadRights.Denied,
        )
    }
}

internal fun offlineAudioIdentityProvider(
    scope: String,
    track: Track,
    meta: OfflineAudioQualityMeta,
): MusicProvider = meta.sourcePlatform ?: track.playbackProvider ?: OfflineScope.providerOf(scope)

internal data class OfflineAudioRecord(
    val assetId: String,
    val scope: String,
    val track: Track,
    val relativePath: String,
    val meta: OfflineAudioQualityMeta,
    val state: OfflineAudioState = OfflineAudioState.Complete,
    val collections: Set<String> = emptySet(),
    val downloadedAt: Long = System.currentTimeMillis(),
    val lastPlayedAt: Long? = null,
    val verifiedAt: Long = downloadedAt,
) {
    val trackId: String get() = track.id
    val hasManualDownload get() = collections.isEmpty() || OfflineStore.MANUAL_OWNER in collections

    // Historical platform files already belonged to the device. Old LX files
    // must carry the original validated match, revision and content digest.
    val deviceOwned: Boolean get() {
        if (state != OfflineAudioState.Complete || track.privateCloud || track.localUri != null ||
            meta.downloadRights == DownloadRights.Denied) return false
        if (OfflineScope.isPlatformFile(scope)) return meta.sourceId == null
        return scope == OfflineScope.CUSTOM_SOURCE && !meta.sourceId.isNullOrBlank() &&
            !meta.sourceRevision.isNullOrBlank() && meta.sourcePlatform != null &&
            !meta.matchedTrackId.isNullOrBlank() && meta.bytes > 0 && meta.sha256.length == 64
    }

    val exportable: Boolean get() = deviceOwned && meta.downloadRights == DownloadRights.Export &&
        meta.bytes > 0 && meta.sha256.length == 64 && meta.mime?.startsWith("audio/") == true

    fun toJson(): JSONObject = JSONObject()
        .put("assetId", assetId)
        .put("scope", scope)
        .put("track", track.toJson())
        .put("relativePath", relativePath)
        .put("meta", meta.toJson())
        .put("state", state.name)
        .put("collections", JSONArray(collections.sorted()))
        .put("downloadedAt", downloadedAt)
        .put("lastPlayedAt", lastPlayedAt)
        .put("verifiedAt", verifiedAt)

    companion object {
        fun fromJson(json: JSONObject): OfflineAudioRecord? {
            val scope = json.string("scope") ?: return null
            val track = json.optJSONObject("track")?.let { runCatching { Track.fromJson(it) }.getOrNull() } ?: return null
            val relativePath = json.string("relativePath") ?: return null
            val meta = json.optJSONObject("meta")?.let(OfflineAudioQualityMeta::fromJson) ?: return null
            val assetId = json.string("assetId") ?: OfflineStore.sha256Hex("$scope|${track.id}|$relativePath".toByteArray())
            val state = OfflineAudioState.entries.firstOrNull { it.name == json.string("state") } ?: OfflineAudioState.Complete
            val collections = json.optJSONArray("collections")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }.toSet()
            }.orEmpty()
            val downloadedAt = json.optLong("downloadedAt", 0L)
            val lastPlayedAt = if (json.has("lastPlayedAt") && !json.isNull("lastPlayedAt")) json.optLong("lastPlayedAt") else null
            val verifiedAt = json.optLong("verifiedAt", downloadedAt)
            return OfflineAudioRecord(assetId, scope, track, relativePath, meta, state, collections, downloadedAt, lastPlayedAt, verifiedAt)
        }
    }
}

internal data class OfflinePlaybackLease(
    val token: String,
    val record: OfflineAudioRecord,
    val file: File,
)

internal class OfflineStore internal constructor(
    internal val rootDir: File,
    private val metadataStore: OfflineMetadataStore? = null,
    internal val onBeforePersistIndex: (() -> Unit)? = null,
) {
    private val indexFile = File(rootDir, "index-v2.json")
    private val stagingDir = File(rootDir, "staging")
    private val records = LinkedHashMap<Pair<String, String>, OfflineAudioRecord>()
    private val leases = LinkedHashMap<String, String>() // token -> canonical file path
    private val deferredDeletes = LinkedHashSet<String>() // canonical file paths pending unlink after lease release
    private data class FileContentSignature(
        val canonicalPath: String,
        val size: Long,
        val modifiedAtMillis: Long,
        val fileKey: String?,
    )
    private data class VerifiedFileContent(val signature: FileContentSignature, val sha256: String)
    private val verifiedFileContent = HashMap<String, VerifiedFileContent>()
    private var loaded = false
    private var legacyMigrated = false
    @Volatile var hasDeviceCustomFiles = false
        private set
    private var devicePlatforms = emptySet<String>()

    @Synchronized
    fun devicePlatformScopes(trackId: String): List<String> {
        ensureLoaded()
        return devicePlatforms.filter { records[it to trackId]?.deviceOwned == true }
    }

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        rootDir.mkdirs()
        val hadIndex = indexFile.isFile
        loadIndex()
        var dirty = !hadIndex
        if (!legacyMigrated) {
            if (migrateLegacy()) dirty = true
            legacyMigrated = true
            dirty = true
        }
        if (verifyFilesOnStartup()) dirty = true
        cleanupStaleStaging()
        if (dirty) persistIndex() else refreshDeviceScopeCache()
        loaded = true
    }

    @Synchronized
    fun records(scopes: Collection<String>): List<OfflineAudioRecord> {
        ensureLoaded()
        val allowed = scopes.toSet()
        return records.values
            .filter { it.scope in allowed && it.state == OfflineAudioState.Complete && resolveFile(it).isFile }
            .sortedByDescending(OfflineAudioRecord::downloadedAt)
    }

    @Synchronized
    fun recordsForScope(scope: String): List<OfflineAudioRecord> = records(listOf(scope))

    @Synchronized
    fun allRecords(): List<OfflineAudioRecord> {
        ensureLoaded()
        return records.values.toList()
    }

    fun record(scope: String, trackId: String): OfflineAudioRecord? {
        ensureLoaded()
        val key = scope to trackId
        repeat(2) {
            val entry = synchronized(this) {
                records[key]?.takeIf { it.state == OfflineAudioState.Complete }
            } ?: return null
            val file = resolveFile(entry)
            val size = if (file.isFile) file.length() else 0L
            val sizeOk = size > 0L && (entry.meta.bytes <= 0L || size == entry.meta.bytes)
            var changedWhileChecking = false
            val result = synchronized(this) {
                val current = records[key]
                if (current != entry) {
                    changedWhileChecking = true
                    null
                } else if (!sizeOk) {
                    records[key] = entry.copy(state = OfflineAudioState.Missing)
                    try {
                        persistIndex()
                    } catch (error: Throwable) {
                        // Keep the in-memory view aligned with the still-authoritative disk index.
                        records[key] = entry
                        throw error
                    }
                    null
                } else {
                    entry
                }
            }
            if (!changedWhileChecking) return result
        }
        // A concurrent replacement changed the asset while its file was being checked. Let the
        // caller retry rather than returning a record whose file has not been verified here.
        return null
    }

    /**
     * Verifies on-disk integrity of an offline audio file:
     * checks existence, exact expected byte count, optional audio header readability,
     * and optional full SHA-256 checksum. Marks corrupted/truncated files as [OfflineAudioState.Missing].
     */
    @Synchronized
    fun verifyIntegrity(scope: String, trackId: String, deepHash: Boolean = false): Boolean {
        ensureLoaded()
        val entry = records[scope to trackId] ?: return false
        val file = resolveFile(entry)
        val sizeOk = file.isFile && file.length() > 0L &&
            (entry.meta.bytes <= 0L || file.length() == entry.meta.bytes)
        if (!sizeOk) {
            markMissingLocked(scope, trackId, entry)
            return false
        }
        if (deepHash && entry.meta.sha256.isNotBlank()) {
            val actualSha = runCatching { computeSha256(file) }.getOrNull()
            if (!actualSha.equals(entry.meta.sha256, ignoreCase = true)) {
                markMissingLocked(scope, trackId, entry)
                return false
            }
        }
        records[scope to trackId] = entry.copy(state = OfflineAudioState.Complete, verifiedAt = System.currentTimeMillis())
        persistIndex()
        return true
    }

    private fun markMissingLocked(scope: String, trackId: String, entry: OfflineAudioRecord) {
        if (entry.state != OfflineAudioState.Missing) {
            records[scope to trackId] = entry.copy(state = OfflineAudioState.Missing)
            persistIndex()
        }
    }

    /**
     * Hashes each offline file on first playback use, then reuses that result only while the
     * canonical path, size, modification time, and filesystem file key remain unchanged.
     * A before/after signature check prevents caching a digest computed during a concurrent write.
     */
    private fun matchesStoredSha256(file: File, expectedSha256: String): Boolean {
        val expected = expectedSha256.trim().takeIf(String::isNotEmpty) ?: return true
        val path = runCatching { file.canonicalPath }.getOrNull() ?: return false
        repeat(2) {
            val before = fileContentSignature(file) ?: return false
            val cached = verifiedFileContent[path]
            if (cached?.signature == before && cached.sha256.equals(expected, ignoreCase = true)) return true

            val actual = runCatching { computeSha256(file) }.getOrNull() ?: return false
            val after = fileContentSignature(file) ?: return false
            if (before != after) {
                verifiedFileContent.remove(path)
                return@repeat
            }
            if (!actual.equals(expected, ignoreCase = true)) {
                verifiedFileContent.remove(path)
                return false
            }
            verifiedFileContent[path] = VerifiedFileContent(before, expected.lowercase(Locale.ROOT))
            return true
        }
        return false
    }

    private fun fileContentSignature(file: File): FileContentSignature? {
        if (!file.isFile) return null
        if (!StorageFiles.platformNio()) return runCatching {
            val stat = android.system.Os.stat(file.path)
            if (!android.system.OsConstants.S_ISREG(stat.st_mode)) return null
            FileContentSignature(
                canonicalPath = file.canonicalPath,
                size = stat.st_size,
                modifiedAtMillis = file.lastModified(),
                fileKey = "${stat.st_dev}:${stat.st_ino}:${stat.st_ctime}",
            )
        }.getOrNull()
        val attributes = runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        }.getOrNull() ?: return null
        if (!attributes.isRegularFile) return null
        val canonicalPath = runCatching { file.canonicalPath }.getOrNull() ?: return null
        return FileContentSignature(
            canonicalPath = canonicalPath,
            size = attributes.size(),
            modifiedAtMillis = attributes.lastModifiedTime().toMillis(),
            fileKey = attributes.fileKey()?.toString(),
        )
    }

    @Synchronized
    fun playableFile(scope: String, trackId: String): File? {
        val entry = record(scope, trackId) ?: return null
        return resolveFile(entry).takeIf { it.isFile && it.length() > 0L }
    }

    fun acquireLease(scope: String, trackId: String, markPlayed: Boolean = true): OfflinePlaybackLease? {
        repeat(2) {
            val entry = record(scope, trackId) ?: return null
            val file = resolveFile(entry)
            val expected = entry.meta.sha256.trim().takeIf(String::isNotEmpty)
            val before = if (expected != null) fileContentSignature(file) ?: run {
                synchronized(this) {
                    if (records[scope to trackId] == entry) markMissingLocked(scope, trackId, entry)
                }
                return null
            } else null

            val fastHit = if (expected == null) true else synchronized(this) {
                if (records[scope to trackId] != entry) return@repeat
                val cached = verifiedFileContent[before!!.canonicalPath]
                cached?.signature == before && cached.sha256.equals(expected, ignoreCase = true)
            }

            if (!fastHit && expected != null) {
                val actual = runCatching { computeSha256(file) }.getOrNull()
                val after = fileContentSignature(file)
                if (before != after) {
                    synchronized(this) { verifiedFileContent.remove(before!!.canonicalPath) }
                    return@repeat
                }
                if (actual == null || !actual.equals(expected, ignoreCase = true)) {
                    synchronized(this) {
                        verifiedFileContent.remove(before!!.canonicalPath)
                        if (records[scope to trackId] == entry) markMissingLocked(scope, trackId, entry)
                    }
                    return null
                }
            }

            val canonical = runCatching { before?.canonicalPath ?: file.canonicalPath }.getOrNull() ?: return null
            synchronized(this) {
                if (records[scope to trackId] != entry) return@repeat
                if (!file.isFile || file.length() <= 0L) {
                    markMissingLocked(scope, trackId, entry)
                    return null
                }
                if (!fastHit && expected != null && before != null) {
                    verifiedFileContent[before.canonicalPath] = VerifiedFileContent(before, expected.lowercase(Locale.ROOT))
                }
                val token = UUID.randomUUID().toString()
                leases[token] = canonical
                deferredDeletes.remove(canonical)
                val finalRecord = if (markPlayed) {
                    val now = System.currentTimeMillis()
                    if (entry.lastPlayedAt == null || now - entry.lastPlayedAt >= LAST_PLAYED_PERSIST_DEBOUNCE_MS) {
                        entry.copy(lastPlayedAt = now).also { updated ->
                            records[scope to trackId] = updated
                            persistIndex(notifyChanges = false)
                        }
                    } else entry
                } else entry
                return OfflinePlaybackLease(token, finalRecord, file)
            }
        }
        return null
    }

    @Synchronized
    fun markPlayed(scope: String, trackId: String) {
        ensureLoaded()
        val key = scope to trackId
        val entry = records[key] ?: return
        val now = System.currentTimeMillis()
        if (entry.lastPlayedAt != null && now - entry.lastPlayedAt < LAST_PLAYED_PERSIST_DEBOUNCE_MS) return
        records[key] = entry.copy(lastPlayedAt = now)
        runCatching { persistIndex(notifyChanges = false) }
    }

    @Synchronized
    fun releaseLease(token: String) {
        val path = leases.remove(token) ?: return
        if (path !in leases.values && deferredDeletes.remove(path)) {
            val file = File(path)
            if (file.delete()) verifiedFileContent.remove(path)
            pruneEmptyParent(file.parentFile)
        }
    }

    @Synchronized
    fun hasActiveLease(file: File): Boolean = runCatching { file.canonicalPath in leases.values }.getOrDefault(false)

    @Synchronized
    internal fun activeLeaseCount(): Int = leases.size

    fun commit(
        scope: String,
        track: Track,
        stagingFile: File,
        meta: OfflineAudioQualityMeta,
        collections: Set<String> = emptySet(),
    ): OfflineAudioRecord {
        if (!stagingFile.isFile || stagingFile.length() <= 0L) throw IOException("待提交离线音频无效")
        val precomputedSha256 = meta.sha256.ifBlank { computeSha256(stagingFile) }
        return synchronized(this) {
            ensureLoaded()
            if (!stagingFile.isFile || stagingFile.length() <= 0L) throw IOException("待提交离线音频无效")
            val actualBytes = stagingFile.length()
            val sha256 = if (meta.sha256.isNotBlank()) meta.sha256 else precomputedSha256
            val ext = audioExtensionForMime(meta.mime)
            val provider = offlineAudioIdentityProvider(scope, track, meta)
            val identity = OfflineAudioIdentity(
                scope = scope,
                trackId = track.id,
                provider = provider,
                qualityWire = meta.quality.wire,
                format = ext,
                contentHash = meta.md5?.takeIf(String::isNotBlank) ?: sha256.take(32),
            )
            val assetId = identity.assetId
            val trackDir = trackDirectory(scope, track.id)
            if (!trackDir.isDirectory && !trackDir.mkdirs()) throw IOException("无法创建离线存储目录")

            val key = scope to track.id
            val existing = records[key]
            val existingFile = existing?.let(::resolveFile)
            val baseTarget = File(trackDir, "audio-${assetId.take(12)}.$ext")
            // Never overwrite a file that is actively leased or currently referenced by existing record
            val targetFile = if (
                baseTarget.exists() &&
                (hasActiveLease(baseTarget) || (existingFile != null && baseTarget.canonicalPath == existingFile.canonicalPath))
            ) {
                File(trackDir, "audio-${assetId.take(12)}-${UUID.randomUUID().toString().take(6)}.$ext")
            } else {
                baseTarget
            }

            val now = System.currentTimeMillis()
            val cleanedCollections = collections.filter(String::isNotBlank).toSet()
            val mergedCollections = when {
                existing != null -> (existing.collections + cleanedCollections).ifEmpty { setOf(MANUAL_OWNER) }
                cleanedCollections.isNotEmpty() -> cleanedCollections
                else -> setOf(MANUAL_OWNER)
            }
            val finalMeta = meta.copy(bytes = actualBytes, sha256 = sha256)

            moveAtomically(stagingFile, targetFile)
            runCatching { verifiedFileContent.remove(targetFile.canonicalPath) }
            val relative = relativePathOf(targetFile)
            val updated = OfflineAudioRecord(
                assetId = assetId,
                scope = scope,
                track = track,
                relativePath = relative,
                meta = finalMeta,
                state = OfflineAudioState.Complete,
                collections = mergedCollections,
                downloadedAt = now,
                lastPlayedAt = existing?.lastPlayedAt,
                verifiedAt = now,
            )
            try {
                records[key] = updated
                // Keep legacy metadata.json synchronized for resilience and backward compatibility
                writeLegacyMetadata(trackDir, track)
                persistIndex()
            } catch (error: Throwable) {
                // Transactional rollback: restore previous index entry and remove newly moved file
                if (existing != null) {
                    records[key] = existing
                    runCatching { writeLegacyMetadata(trackDir, existing.track) }
                } else {
                    records.remove(key)
                }
                if (existingFile == null || targetFile.canonicalPath != existingFile.canonicalPath) {
                    targetFile.delete()
                    pruneEmptyParent(trackDir)
                }
                throw error
            }

            // Safely unlink old audio file if replaced; defer deletion if actively leased by playback
            if (existingFile != null && existingFile.canonicalPath != targetFile.canonicalPath) {
                deleteOrDefer(existingFile)
            }
            updated
        }
    }

    @Synchronized
    fun retainCollection(scope: String, trackId: String, collectionId: String): Boolean {
        return retainOwners(scope, trackId, setOf(collectionId)) != null
    }

    @Synchronized
    fun retainOwners(scope: String, trackId: String, owners: Set<String>): OfflineAudioRecord? {
        val key = scope to trackId
        return retainOwnersBatch(mapOf(key to owners))[key]
    }

    @Synchronized
    fun retainOwnersBatch(claims: Map<Pair<String, String>, Set<String>>): Map<Pair<String, String>, OfflineAudioRecord> {
        val retained = buildMap {
            for ((key, owners) in claims) {
                val existing = record(key.first, key.second) ?: continue
                val base = existing.collections.ifEmpty { setOf(MANUAL_OWNER) }
                put(key, existing.copy(collections = base + owners.filter(String::isNotBlank)))
            }
        }
        applyRemovals(retained.filter { (key, record) -> records[key] != record })
        return retained
    }

    @Synchronized
    fun releaseCollection(scope: String, trackId: String, collectionId: String): Boolean {
        return releaseCollectionAll(listOf(scope), collectionId, setOf(trackId)) > 0
    }

    @Synchronized
    fun releaseCollectionAll(scopes: Collection<String>, collectionId: String, trackIds: Set<String>? = null): Int {
        ensureLoaded()
        if (collectionId.isBlank()) return 0
        val allowed = scopes.toSet()
        val updates = records.values.filter {
            it.scope in allowed && collectionId in it.collections && (trackIds == null || it.trackId in trackIds)
        }.associate { record ->
            val remaining = record.collections - collectionId
            (record.scope to record.trackId) to record.copy(collections = remaining).takeIf { remaining.isNotEmpty() }
        }
        return applyRemovals(updates)
    }

    /** A song menu owns only the manual claim. Recheck ownership and the exact asset
     * under the store lock, since a collection or replacement can arrive during the alert. */
    @Synchronized
    fun releaseManualDownload(expected: OfflineAudioRecord): Boolean {
        ensureLoaded()
        val key = expected.scope to expected.trackId
        val current = records[key] ?: return false
        if (current.assetId != expected.assetId || current.downloadedAt != expected.downloadedAt ||
            current.relativePath != expected.relativePath || !current.hasManualDownload) return false
        val owners = current.collections - MANUAL_OWNER
        // A shared-file prompt did not authorize removing the last remaining copy.
        if (owners.isEmpty() && expected.collections.any { it != MANUAL_OWNER }) return false
        applyRemovals(mapOf(key to current.copy(collections = owners).takeIf { owners.isNotEmpty() }))
        return true
    }

    @Synchronized
    fun remove(scope: String, trackId: String): Boolean {
        return removeBatch(listOf(scope to trackId)) > 0
    }

    @Synchronized
    fun removeBatch(keys: Collection<Pair<String, String>>): Int {
        ensureLoaded()
        return applyRemovals(keys.filter(records::containsKey).associateWith { null })
    }

    private fun applyRemovals(updates: Map<Pair<String, String>, OfflineAudioRecord?>): Int {
        if (updates.isEmpty()) return 0
        val before = updates.keys.associateWith(records::getValue)
        updates.forEach { (key, record) -> if (record == null) records.remove(key) else records[key] = record }
        try {
            persistIndex()
        } catch (error: Throwable) {
            records.putAll(before)
            throw error
        }
        val removed = updates.filterValues { it == null }.keys
        for (key in removed) {
            val prior = before.getValue(key)
            deleteOrDefer(resolveFile(prior))
            val directory = trackDirectory(prior.scope, prior.trackId)
            File(directory, "metadata.json").delete()
            pruneEmptyParent(directory)
        }
        if (removed.isNotEmpty()) {
            metadataStore?.garbageCollect(records.values.map(OfflineAudioRecord::track))
        }
        return removed.size
    }

    @Synchronized
    fun updateVerifiedMeta(scope: String, trackId: String, meta: OfflineAudioQualityMeta) {
        ensureLoaded()
        val existing = records[scope to trackId] ?: return
        records[scope to trackId] = existing.copy(meta = meta, verifiedAt = System.currentTimeMillis())
        persistIndex()
    }

    /**
     * Reconciles on-disk offline directories against persisted records and active download tasks:
     * deletes orphan audio files (never touching leased files), orphan partial/resume/lock files
     * not belonging to any active/paused task, stale staging files, and empty directories.
     */
    @Synchronized
    fun reconcileAndCleanupResiduals(
        activeTaskKeys: Set<Pair<String, String>> = emptySet(),
        activeTaskIds: Set<String> = emptySet(),
    ): Int {
        ensureLoaded()
        var deleted = 0
        val referencedPaths = records.values.mapNotNull { runCatching { resolveFile(it).canonicalPath }.getOrNull() }.toSet()
        val activeTaskDirs = activeTaskKeys.mapNotNull { (scope, trackId) ->
            runCatching { trackDirectory(scope, trackId).canonicalPath }.getOrNull()
        }.toSet()

        // 1. Clean orphan staging files not belonging to any active task
        val staleCutoff = System.currentTimeMillis() - 600_000L
        stagingDir.listFiles().orEmpty().forEach { file ->
            if (!file.isFile) return@forEach
            val keep = activeTaskIds.any { id -> file.name.contains(id) } && file.lastModified() >= staleCutoff
            if (!keep && !hasActiveLease(file) && file.delete()) deleted++
        }

        // 2. Clean orphan .tmp files directly under rootDir
        rootDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "tmp" && it.lastModified() < staleCutoff }
            .forEach { if (it.delete()) deleted++ }

        // 3. Walk scope/track directories to remove unreferenced audio, stale locks, and orphan partials
        val scopeDirs = rootDir.listFiles()?.filter { it.isDirectory && it.name != "staging" }.orEmpty()
        for (scopeDir in scopeDirs) {
            val trackDirs = scopeDir.listFiles()?.filter(File::isDirectory).orEmpty()
            for (trackDir in trackDirs) {
                val trackDirCanonical = runCatching { trackDir.canonicalPath }.getOrNull()
                val hasActiveTask = trackDirCanonical != null && trackDirCanonical in activeTaskDirs
                val children = trackDir.listFiles().orEmpty()
                val hasRecord = children.any { child ->
                    runCatching { child.canonicalPath in referencedPaths }.getOrDefault(false)
                }
                children.forEach { child ->
                    if (!child.isFile) return@forEach
                    val canonical = runCatching { child.canonicalPath }.getOrNull() ?: return@forEach
                    if (canonical in referencedPaths || hasActiveLease(child)) return@forEach
                    val shouldDelete = when {
                        child.name == "metadata.json" -> !hasRecord && !hasActiveTask
                        child.name == "transfer.lock" -> !hasActiveTask
                        child.name.endsWith(".part") || child.name.endsWith(".part.meta.json") -> !hasActiveTask
                        child.extension == "tmp" -> child.lastModified() < staleCutoff || !hasActiveTask
                        child.name.startsWith("audio-") || child.name == "audio" -> true
                        else -> false
                    }
                    if (shouldDelete && child.delete()) deleted++
                }
                pruneEmptyParent(trackDir)
            }
            pruneEmptyParent(scopeDir)
        }
        metadataStore?.cleanupTempFiles()
        metadataStore?.garbageCollect(records.values.map(OfflineAudioRecord::track))
        return deleted
    }

    @Synchronized
    fun totalBytes(): Long {
        ensureLoaded()
        val audioBytes = rootDir.walkTopDown().filter(File::isFile).sumOf(File::length)
        val metaBytes = metadataStore?.bytes() ?: 0L
        return audioBytes + metaBytes
    }

    fun stagingFile(taskId: String): File {
        stagingDir.mkdirs()
        return File(stagingDir, "dl-$taskId.part")
    }

    fun trackDirectory(scope: String, trackId: String): File =
        File(File(rootDir, sanitizeSegment(scope)), sanitizeTrackFolder(trackId))

    private fun resolveFile(record: OfflineAudioRecord): File = File(rootDir, record.relativePath)

    private fun relativePathOf(file: File): String =
        file.canonicalPath.removePrefix(rootDir.canonicalPath).trimStart(File.separatorChar)

    private fun deleteOrDefer(file: File) {
        if (!file.exists()) return
        val canonical = file.canonicalPath
        if (canonical in leases.values) {
            deferredDeletes += canonical
        } else {
            if (file.delete()) verifiedFileContent.remove(canonical)
            pruneEmptyParent(file.parentFile)
        }
    }

    private fun pruneEmptyParent(dir: File?) {
        var current = dir
        val rootCanonical = rootDir.canonicalPath
        while (current != null && current.canonicalPath != rootCanonical && current.canonicalPath.startsWith(rootCanonical)) {
            if (current.isDirectory && current.listFiles().orEmpty().isEmpty()) {
                current.delete()
                current = current.parentFile
            } else break
        }
    }

    private fun loadIndex() {
        records.clear()
        legacyMigrated = false
        if (!indexFile.isFile) return
        val json = runCatching { JSONObject(indexFile.readText(Charsets.UTF_8)) }.getOrNull() ?: return
        legacyMigrated = json.optBoolean("legacyMigrated", false)
        val items = json.optJSONArray("records") ?: return
        for (i in 0 until items.length()) {
            val record = items.optJSONObject(i)?.let(OfflineAudioRecord::fromJson) ?: continue
            records[record.scope to record.trackId] = record
        }
    }

    /**
     * Lossless migration from legacy layout:
     * `filesDir/offline/<scope>/<trackId>/audio` + `metadata.json`
     */
    private fun migrateLegacy(): Boolean {
        var migrated = false
        val scopeDirs = rootDir.listFiles()?.filter { it.isDirectory && it.name != "staging" }.orEmpty()
        for (scopeDir in scopeDirs) {
            val scope = scopeDir.name
            val trackDirs = scopeDir.listFiles()?.filter(File::isDirectory).orEmpty()
            for (trackDir in trackDirs) {
                val legacyAudio = File(trackDir, "audio")
                val legacyMeta = File(trackDir, "metadata.json")
                if (!legacyAudio.isFile || legacyAudio.length() <= 0L || !legacyMeta.isFile) continue
                val track = runCatching {
                    Track.fromJson(JSONObject(legacyMeta.readText(Charsets.UTF_8)))
                }.getOrNull() ?: continue
                if ((scope to track.id) in records) continue
                val headerSpec = runCatching {
                    legacyAudio.inputStream().use { input ->
                        val buf = ByteArray(65536)
                        var read = 0
                        while (read < buf.size) {
                            val n = input.read(buf, read, buf.size - read)
                            if (n < 0) break
                            read += n
                        }
                        val slice = buf.copyOf(read)
                        AudioHeader.specification(slice) ?: QishuiAudio.inspectHeader(slice, legacyAudio.length())?.specification
                    }
                }.getOrNull()
                val estBitrate = estimatedBitrate(legacyAudio.length(), track.duration)
                val tier = headerSpec?.tier(estBitrate) ?: estBitrate?.let(AudioHeader::lossyTier) ?: AudioQuality.Standard
                val sha = runCatching { computeSha256(legacyAudio) }.getOrDefault("")
                val provider = track.playbackProvider ?: OfflineScope.providerOf(scope)
                val identity = OfflineAudioIdentity(
                    scope = scope,
                    trackId = track.id,
                    provider = provider,
                    qualityWire = tier.wire,
                    format = audioExtensionForMime(headerSpec?.mime),
                    contentHash = sha.take(32),
                )
                val meta = OfflineAudioQualityMeta(
                    quality = tier,
                    bitrate = headerSpec?.bitrate ?: estBitrate,
                    estimatedBitrate = headerSpec?.bitrate == null && estBitrate != null,
                    mime = headerSpec?.mime,
                    sampleRate = headerSpec?.sampleRate?.takeIf { it > 0 },
                    bitDepth = headerSpec?.bitsPerSample?.takeIf { it > 0 },
                    channels = headerSpec?.channels?.takeIf { it > 0 },
                    bytes = legacyAudio.length(),
                    durationMs = track.duration,
                    sha256 = sha,
                )
                records[scope to track.id] = OfflineAudioRecord(
                    assetId = identity.assetId,
                    scope = scope,
                    track = track,
                    relativePath = relativePathOf(legacyAudio),
                    meta = meta,
                    state = OfflineAudioState.Complete,
                    collections = setOf(MANUAL_OWNER),
                    downloadedAt = legacyAudio.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                )
                migrated = true
            }
        }
        return migrated
    }

    private fun verifyFilesOnStartup(): Boolean {
        var changed = false
        for ((key, record) in records.entries.toList()) {
            val file = resolveFile(record)
            val ok = file.isFile && file.length() > 0L &&
                (record.meta.bytes <= 0L || file.length() == record.meta.bytes)
            val nextState = if (ok) OfflineAudioState.Complete else OfflineAudioState.Missing
            if (record.state != nextState) {
                records[key] = record.copy(state = nextState)
                changed = true
            }
        }
        return changed
    }

    private fun cleanupStaleStaging() {
        val cutoff = System.currentTimeMillis() - 3_600_000L
        stagingDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "tmp" && it.lastModified() < cutoff }
            .forEach(File::delete)
    }

    private fun refreshDeviceScopeCache() {
        val deviceScopes = records.values.asSequence().filter { it.deviceOwned }.map { it.scope }.toMutableSet()
        hasDeviceCustomFiles = deviceScopes.remove(OfflineScope.CUSTOM_SOURCE)
        devicePlatforms = deviceScopes
    }

    private fun persistIndex(notifyChanges: Boolean = true) {
        onBeforePersistIndex?.invoke()
        rootDir.mkdirs()
        val payload = JSONObject()
            .put("version", 2)
            .put("legacyMigrated", legacyMigrated)
            .put("records", JSONArray(records.values.map(OfflineAudioRecord::toJson)))
        val temp = File.createTempFile("index-", ".tmp", rootDir)
        try {
            temp.writeText(payload.toString(), Charsets.UTF_8)
            moveAtomically(temp, indexFile)
            refreshDeviceScopeCache()
            if (loaded && notifyChanges) indexChanges.tryEmit(Unit)
        } finally {
            temp.delete()
        }
    }

    private fun writeLegacyMetadata(trackDir: File, track: Track) {
        val metaFile = File(trackDir, "metadata.json")
        val temp = File.createTempFile("meta-", ".tmp", trackDir)
        try {
            temp.writeText(track.toJson().toString(), Charsets.UTF_8)
            moveAtomically(temp, metaFile)
        } finally {
            temp.delete()
        }
    }

    companion object {
        const val MANUAL_OWNER = "manual"
        private const val LAST_PLAYED_PERSIST_DEBOUNCE_MS = 60_000L
        val indexChanges = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        private var instance: OfflineStore? = null

        @Synchronized
        fun obtain(context: Context): OfflineStore {
            val app = context.applicationContext
            return instance ?: OfflineStore(
                File(app.filesDir, "offline"),
                OfflineMetadataStore.obtain(app),
            ).also { instance = it }
        }

        internal fun audioExtensionForMime(mime: String?): String = when (mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)) {
            "audio/flac" -> "flac"
            "audio/mp4a-latm", "audio/aac", "audio/mp4", "audio/alac" -> "m4a"
            "audio/mpeg" -> "mp3"
            "audio/ogg", "audio/vorbis", "audio/opus" -> "ogg"
            "audio/wav", "audio/x-wav", "audio/raw" -> "wav"
            else -> "audio"
        }

        internal fun moveAtomically(source: File, target: File) {
            target.parentFile?.mkdirs()
            StorageFiles.move(source, target, allowNonAtomic = true)
        }

        private val sanitizeSegmentRegex = Regex("[^a-zA-Z0-9._:-]")
        private val safeTrackFolderRegex = Regex("[a-zA-Z0-9:_-]{1,96}")

        internal fun computeSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered(64 * 1024).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buf)
                    if (count < 0) break
                    digest.update(buf, 0, count)
                }
            }
            return Hex.lower(digest.digest())
        }

        internal fun sha256Hex(bytes: ByteArray): String = Hashing.sha256Hex(bytes)

        private fun sanitizeSegment(raw: String): String =
            sanitizeSegmentRegex.replace(raw, "_").ifBlank { "default" }

        private fun sanitizeTrackFolder(trackId: String): String =
            // Preserve exact legacy Netease numeric & kugou:<hex> folder names, sanitize any unusual chars
            if (safeTrackFolderRegex.matches(trackId)) trackId else Hashing.sha256Hex(trackId)
    }
}
