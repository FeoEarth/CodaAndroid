// SPDX-License-Identifier: AGPL-3.0-or-later
// Download task catalog, quality preferences, and network policy models adapted from Coda's DownloadModels.swift.
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal enum class DownloadStatus(val label: String) {
    Queued("排队中"),
    Resolving("获取下载地址"),
    Downloading("下载中"),
    WaitingNetwork("等待可用网络"),
    WaitingAccount("等待原账号"),
    Paused("已暂停"),
    Verifying("校验中"),
    Complete("已下载"),
    Failed("下载失败"),
    Unavailable("暂不可下载"),
    Cancelled("已取消");

    val isWorking: Boolean get() = this == Resolving || this == Downloading || this == Verifying
    val isInProgress: Boolean get() = this == Queued || isWorking || this == WaitingNetwork
    val isActiveOrPending: Boolean get() = this != Complete && this != Cancelled
    val canPause: Boolean get() = this == Queued || this == Resolving || this == Downloading || this == WaitingNetwork
    val canResume: Boolean get() = this == Paused || this == Failed || this == Unavailable || this == WaitingNetwork
}

internal data class DownloadQualityPreference(
    val quality: AudioQuality = AudioQuality.Lossless,
    val alwaysHighest: Boolean = true,
    val followPlayback: Boolean = false,
) {
    val targetLabel: String get() = if (alwaysHighest) "总是最高" else quality.label
    val label: String get() = if (followPlayback) "跟随播放音质 · $targetLabel" else targetLabel
}

internal enum class DownloadSelectionMode { Automatic, Source, Exact, Resolved }

/**
 * Durable download intent. Only stable, non-secret identity and media facts are stored;
 * signed URLs and provider credentials are always resolved again at execution time.
 */
internal data class DownloadSourceSelection(
    val mode: DownloadSelectionMode = DownloadSelectionMode.Automatic,
    val sourceId: String? = null,
    val provider: MusicProvider? = null,
    val sourceRevision: String? = null,
    val matchedTrackId: String? = null,
    val requestedToken: String? = null,
    val resourceIdentity: String? = null,
    val actualQuality: AudioQuality? = null,
    val mime: String? = null,
    val bitrate: Int? = null,
    val estimatedBitrate: Boolean = false,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val bytes: Long? = null,
    val durationMs: Long? = null,
    val fileId: String? = null,
) {
    val isExact: Boolean get() = mode == DownloadSelectionMode.Exact || mode == DownloadSelectionMode.Resolved

    fun toJson(): JSONObject = JSONObject()
        .put("mode", mode.name)
        .put("sourceId", sourceId)
        .put("provider", provider?.name)
        .put("sourceRevision", sourceRevision)
        .put("matchedTrackId", matchedTrackId)
        .put("requestedToken", requestedToken)
        .put("resourceIdentity", resourceIdentity)
        .put("actualQuality", actualQuality?.wire)
        .put("mime", mime)
        .put("bitrate", bitrate)
        .put("estimatedBitrate", estimatedBitrate)
        .put("sampleRate", sampleRate)
        .put("bitDepth", bitDepth)
        .put("channels", channels)
        .put("bytes", bytes)
        .put("durationMs", durationMs)
        .put("fileId", fileId)

    companion object {
        val Automatic = DownloadSourceSelection()

        fun fromJson(json: JSONObject?): DownloadSourceSelection {
            if (json == null) return Automatic
            val mode = DownloadSelectionMode.entries.firstOrNull { it.name == json.optString("mode") }
                ?: DownloadSelectionMode.Automatic
            return DownloadSourceSelection(
                mode = mode,
                sourceId = json.string("sourceId"),
                provider = MusicProvider.decode(json.string("provider")),
                sourceRevision = json.string("sourceRevision"),
                matchedTrackId = json.string("matchedTrackId"),
                requestedToken = json.string("requestedToken"),
                resourceIdentity = json.string("resourceIdentity"),
                actualQuality = AudioQuality.parse(json.string("actualQuality")),
                mime = json.string("mime"),
                bitrate = json.optInt("bitrate", 0).takeIf { it > 0 },
                estimatedBitrate = json.optBoolean("estimatedBitrate", false),
                sampleRate = json.optInt("sampleRate", 0).takeIf { it > 0 },
                bitDepth = json.optInt("bitDepth", 0).takeIf { it > 0 },
                channels = json.optInt("channels", 0).takeIf { it > 0 },
                bytes = json.optLong("bytes", 0L).takeIf { it > 0L },
                durationMs = json.optLong("durationMs", 0L).takeIf { it > 0L },
                fileId = json.string("fileId"),
            )
        }
    }
}

internal data class DownloadSettingsState(
    val preference: DownloadQualityPreference = DownloadQualityPreference(),
    val allowMetered: Boolean = false,
    val maxConcurrency: Int = 2,
)

internal data class DownloadNetworkState(
    val connected: Boolean,
    val metered: Boolean,
    val constrained: Boolean = false,
    val known: Boolean = true,
) {
    fun permits(allowsMetered: Boolean): Boolean = connected && (allowsMetered || (!metered && !constrained))
    fun needsMeteredConfirmation(bulk: Boolean): Boolean = connected && (if (bulk) (metered || constrained) else constrained)

    companion object {
        val Unknown = DownloadNetworkState(connected = false, metered = false, constrained = false, known = false)
    }
}

internal data class DownloadTaskRecord(
    val id: String,
    val scope: String,
    val track: Track,
    val requestedQuality: AudioQuality,
    val alwaysHighest: Boolean,
    val selection: DownloadSourceSelection = DownloadSourceSelection.Automatic,
    val status: DownloadStatus = DownloadStatus.Queued,
    val allowsMetered: Boolean = false,
    val receivedBytes: Long = 0L,
    val expectedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val errorMessage: String? = null,
    val retries: Int = 0,
    val retainedBy: Set<String> = setOf(OfflineStore.MANUAL_OWNER),
    val replaceExisting: Boolean = false,
    val replacementSourceScope: String? = null,
    val attemptId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val followPlayback: Boolean = false,
    // Preserve the user's source choice separately from the result of automatic matching.
    val originalSelection: DownloadSourceSelection? = null,
) {
    val progressFraction: Float?
        get() = when {
            status == DownloadStatus.Verifying || status == DownloadStatus.Complete -> 1f
            expectedBytes > 0L -> (receivedBytes.toDouble() / expectedBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            else -> null
        }

    val percent: Int get() = ((progressFraction ?: 0f) * 100f).toInt().coerceIn(0, 100)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("scope", scope)
        .put("track", track.toJson())
        .put("requestedQuality", requestedQuality.wire)
        .put("alwaysHighest", alwaysHighest)
        .put("selection", selection.toJson())
        .put("followPlayback", followPlayback)
        .put("originalSelection", originalSelection?.toJson())
        .put("status", status.name)
        .put("allowsMetered", allowsMetered)
        .put("receivedBytes", receivedBytes)
        .put("expectedBytes", expectedBytes)
        .put("errorMessage", errorMessage)
        .put("retries", retries)
        .put("retainedBy", JSONArray(retainedBy.sorted()))
        .put("replaceExisting", replaceExisting)
        .put("replacementSourceScope", replacementSourceScope)
        .put("attemptId", attemptId)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)

    companion object {
        fun taskId(scope: String, trackId: String): String = "$scope:$trackId"

        fun fromJson(json: JSONObject): DownloadTaskRecord? {
            val id = json.string("id") ?: return null
            val scope = json.string("scope") ?: return null
            val track = json.optJSONObject("track")?.let { runCatching { Track.fromJson(it) }.getOrNull() } ?: return null
            val requested = AudioQuality.fromWire(json.string("requestedQuality"))
            val alwaysHighest = json.optBoolean("alwaysHighest", false)
            val status = DownloadStatus.entries.firstOrNull { it.name == json.string("status") } ?: DownloadStatus.Queued
            val createdAt = json.optLong("createdAt", 0L)
            return DownloadTaskRecord(
                id = id,
                scope = scope,
                track = track,
                requestedQuality = requested,
                alwaysHighest = alwaysHighest,
                selection = DownloadSourceSelection.fromJson(json.optJSONObject("selection")),
                followPlayback = json.optBoolean("followPlayback", false),
                originalSelection = json.optJSONObject("originalSelection")?.let { DownloadSourceSelection.fromJson(it) },
                status = status,
                allowsMetered = json.optBoolean("allowsMetered", false),
                receivedBytes = json.optLong("receivedBytes", 0L).coerceAtLeast(0L),
                expectedBytes = json.optLong("expectedBytes", 0L).coerceAtLeast(0L),
                errorMessage = json.string("errorMessage"),
                retries = json.optInt("retries", 0).coerceAtLeast(0),
                retainedBy = json.optJSONArray("retainedBy").objectsOfStrings().ifEmpty {
                    setOf(json.string("collectionId") ?: OfflineStore.MANUAL_OWNER)
                },
                replaceExisting = json.optBoolean("replaceExisting", false),
                replacementSourceScope = json.string("replacementSourceScope"),
                attemptId = json.string("attemptId"),
                createdAt = createdAt,
                updatedAt = json.optLong("updatedAt", createdAt),
            )
        }
    }
}

internal data class DownloadCollectionRecord(
    val id: String,
    val title: String,
    val provider: MusicProvider,
    val kind: CatalogKind,
    val trackIds: List<String>,
    val savedAt: Long = System.currentTimeMillis(),
    val scope: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("provider", provider.name)
        .put("kind", kind.name)
        .put("trackIds", JSONArray(trackIds))
        .put("savedAt", savedAt)
        .put("scope", scope)

    companion object {
        fun fromJson(json: JSONObject): DownloadCollectionRecord? {
            val id = json.string("id") ?: return null
            val title = json.string("title") ?: return null
            val provider = MusicProvider.decode(json.string("provider")) ?: return null
            val kind = CatalogKind.entries.firstOrNull { it.name == json.string("kind") } ?: CatalogKind.Playlists
            val arr = json.optJSONArray("trackIds")
            val ids = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf(String::isNotBlank)?.let(::add)
                    }
                }
            }
            return DownloadCollectionRecord(id, title, provider, kind, ids, json.optLong("savedAt", 0L), json.string("scope"))
        }
    }
}

private fun JSONArray?.objectsOfStrings(): Set<String> = if (this == null) emptySet() else buildSet {
    for (index in 0 until length()) optString(index).takeIf(String::isNotBlank)?.let(::add)
}

internal data class DownloadClaimChange(val remaining: List<DownloadTaskRecord>, val cancelled: List<DownloadTaskRecord>)

internal fun removeDownloadClaims(tasks: List<DownloadTaskRecord>, scopes: Set<String>,
    selected: Map<String, Set<String>>?, collectionId: String?,
): DownloadClaimChange {
    val cancelled = mutableListOf<DownloadTaskRecord>()
    val remaining = tasks.mapNotNull { task ->
        if (task.scope !in scopes || selected != null && task.track.id !in selected[task.scope].orEmpty() ||
            collectionId != null && collectionId !in task.retainedBy) return@mapNotNull task
        val owners = if (collectionId == null) emptySet() else task.retainedBy - collectionId
        if (owners.isEmpty()) {
            cancelled += task
            null
        } else task.copy(retainedBy = owners)
    }
    return DownloadClaimChange(remaining, cancelled)
}

internal fun pruneDownloadCollections(collections: List<DownloadCollectionRecord>,
    retained: List<Pair<Pair<String, String>, Set<String>>>, scopes: Set<String>,
    selected: Map<String, Set<String>>?, collectionId: String?,
): List<DownloadCollectionRecord> {
    val remaining = retained.flatMap { (key, owners) -> owners.map { it to key } }.groupBy({ it.first }, { it.second })
    return collections.mapNotNull { collection ->
        if (collectionId != null && collection.id != collectionId || collection.scope != null && collection.scope !in scopes) return@mapNotNull collection
        val claims = remaining[collection.id].orEmpty().filter { collection.scope == null || it.first == collection.scope }
        if (selected == null) return@mapNotNull collection.takeIf { claims.isNotEmpty() }
        val affected = if (collection.scope == null) selected.values.flatten().toSet() else selected[collection.scope].orEmpty()
        val retainedIds = claims.mapTo(mutableSetOf()) { it.second }
        val ids = collection.trackIds.filter { it !in affected || it in retainedIds }
        collection.copy(trackIds = ids).takeIf { ids.isNotEmpty() || claims.isNotEmpty() }
    }
}

internal data class DownloadCatalog(
    val version: Int = 1,
    val revision: Long = 0L,
    val tasks: List<DownloadTaskRecord> = emptyList(),
    val collections: List<DownloadCollectionRecord> = emptyList(),
)

internal class DownloadCatalogStore(private val directory: File) {
    private val file = File(directory, "downloads-catalog.json")
    private var lastRevision = 0L

    @Synchronized
    fun load(): DownloadCatalog {
        if (!file.isFile) return DownloadCatalog()
        val json = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return DownloadCatalog()
        val revision = json.optLong("revision", 0L)
        val arr = json.optJSONArray("tasks")
        val tasks = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(DownloadTaskRecord::fromJson)?.let(::add)
                }
            }
        }
        val colArr = json.optJSONArray("collections")
        val collections = buildList {
            if (colArr != null) {
                for (i in 0 until colArr.length()) {
                    colArr.optJSONObject(i)?.let(DownloadCollectionRecord::fromJson)?.let(::add)
                }
            }
        }
        lastRevision = revision
        return DownloadCatalog(
            version = json.optInt("version", 1),
            revision = revision,
            tasks = tasks,
            collections = collections,
        )
    }

    @Synchronized
    fun save(catalog: DownloadCatalog) {
        if (catalog.revision < lastRevision) return
        directory.mkdirs()
        val payload = JSONObject()
            .put("version", catalog.version)
            .put("revision", catalog.revision)
            .put("tasks", JSONArray(catalog.tasks.map(DownloadTaskRecord::toJson)))
            .put("collections", JSONArray(catalog.collections.map(DownloadCollectionRecord::toJson)))
        val temp = File.createTempFile("catalog-", ".tmp", directory)
        try {
            temp.writeText(payload.toString(), Charsets.UTF_8)
            OfflineStore.moveAtomically(temp, file)
            lastRevision = catalog.revision
        } finally {
            temp.delete()
        }
    }
}

internal class DownloadQualityUnavailable(
    val requested: AudioQuality,
    val highestAvailable: AudioQuality?,
) : IOException(
    if (highestAvailable != null) {
        "平台未提供所选音质（${requested.label}），当前仅提供${highestAvailable.label}，未静默降级"
    } else {
        "平台未提供所选音质（${requested.label}），未静默降级"
    }
)

internal class DownloadNotAuthorizedException(
    message: String = "当前账号无此歌曲的下载授权",
) : IOException(message)

internal class InsufficientStorageException(
    val requiredBytes: Long,
    val availableBytes: Long,
) : IOException("设备剩余存储空间不足，已暂停下载")

internal class AccountScopeChangedException(
    val expectedScope: String,
) : IOException("原下载账号未登录，已等待原账号恢复")
