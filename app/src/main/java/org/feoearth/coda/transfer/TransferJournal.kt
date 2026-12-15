// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import android.database.sqlite.SQLiteDatabase
import org.feoearth.coda.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File

// Read-back is mandatory regardless of the advertised insertion order.
internal data class TransferRoute(
    val source: MusicRequestContext,
    val target: MusicRequestContext,
    val append: Boolean = PluginHub.metadata(target.provider, "mutations@1")?.opt("playlistInsertion") == "append" ||
        PluginHub.installed.value.any { owner ->
            owner.owns(target.provider.sourceId) && owner.manifest.extensions.append == target.provider.sourceId
        },
) {
    init {
        require(!source.accountID.isNullOrBlank() && !target.accountID.isNullOrBlank())
        require(source.provider != target.provider && target.provider.writable)
    }

    val revisions = listOf(source.provider, target.provider).associateWith(PluginHub::revision)
    val key = transferJournalKey(source, target, revisions)
}

// Preserve all pre-plugin journals. A plugin must never inherit another owner's pending writes,
// manual choices or cached matches, even when the provider and account ids happen to coincide.
internal fun transferJournalKey(
    source: MusicRequestContext, target: MusicRequestContext, revisions: Map<MusicProvider, String>,
): String {
    val scope = JSONArray(listOf(source.provider.name, source.accountID, target.provider.name, target.accountID))
    for (provider in listOf(source.provider, target.provider)) {
        val revision = revisions.getValue(provider)
        if (revision != "native:${provider.sourceId}") scope.put(provider.sourceId).put(revision)
    }
    return Hashing.sha256Hex(scope.toString())
}

internal fun canTransfer(write: Boolean, has: (String, String) -> Boolean): Boolean =
    has("auth@1", "validate") && has("library@1", "getUserPlaylists") && has("catalog@1", "getPlaylistDetail") &&
        (!write || has("search@1", "searchSongs") && has("mutations@1", "createPlaylist") &&
            has("mutations@1", "updatePlaylistTracks"))

internal val MusicProvider.transferReadable get() =
    scriptPlatform()?.let { canTransfer(false, it::has) } == true

internal val MusicProvider.writable get() = scriptPlatform()?.let { canTransfer(true, it::has) } == true
internal val CatalogEntry.writable get() = provider.writable && id > 0 && kind == CatalogKind.Playlists &&
    owned && !likedList && !isChart

/** A create intent has no usable ID. Never infer its result by searching for a matching title. */
internal data class Link(
    val targetId: Long? = null,
    val creating: String? = null,
    val pending: Set<String> = emptySet(),
    val confirmed: Set<String> = emptySet(),
    val sentAt: Long = 0,
    val report: String? = null,
)

internal interface TransferRecords {
    operator fun get(key: String): String?
    operator fun set(key: String, value: String)
}

/** One private database per ordered pair of accounts. Every intent is committed before the corresponding RPC. */
internal class TransferDatabase(root: File, route: TransferRoute) : TransferRecords, Closeable {
    private val db = SQLiteDatabase.openOrCreateDatabase(File(root, "transfer-v1-${route.key}.db"), null)

    init {
        db.execSQL("CREATE TABLE IF NOT EXISTS transfer (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
    }

    override fun get(key: String): String? =
        db.rawQuery("SELECT v FROM transfer WHERE k = ?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    override fun set(key: String, value: String) =
        db.execSQL("INSERT OR REPLACE INTO transfer(k,v) VALUES (?,?)", arrayOf(key, value))

    override fun close() = db.close()
}

internal class TransferJournal(val route: TransferRoute, private val records: TransferRecords) {
    var selection: Map<Long, Long?>
        get() = records["selection"]?.let { saved ->
            val array = JSONArray(saved)
            (0 until array.length()).associate { index ->
                val item = array.getJSONObject(index)
                item.getLong("source") to item.optLong("target").takeIf { it > 0 }
            }
        }.orEmpty()
        set(value) {
            records["selection"] = JSONArray(value.map { (source, target) ->
                JSONObject().put("source", source).put("target", target)
            }).toString()
        }

    fun link(id: Long): Link {
        val value = records["link/$id"]?.let(::JSONObject) ?: return Link()
        fun strings(key: String): Set<String> {
            val array = value.getJSONArray(key)
            return (0 until array.length()).mapTo(linkedSetOf(), array::getString)
        }
        return Link(value.optLong("target").takeIf { it > 0 }, value.string("creating"),
            strings("pending"), strings("confirmed"), value.getLong("sentAt"), value.string("report"))
    }

    fun save(id: Long, link: Link) {
        records["link/$id"] = JSONObject().put("target", link.targetId).put("creating", link.creating)
            .put("pending", JSONArray(link.pending)).put("confirmed", JSONArray(link.confirmed))
            .put("sentAt", link.sentAt).put("report", link.report).toString()
    }

    // A correction is specific to this source playlist. Search evidence can be shared within the account pair.
    fun correction(id: Long, key: String): Resolution? {
        val row = records["choice/$id/$key"]?.let(::JSONObject) ?: return null
        if (row.getBoolean("skip")) return Resolution(skip = true)
        val manual = Track.fromJson(row.getJSONObject("track"))
        require(manual.validTarget(route.target.provider))
        return Resolution(manual = manual)
    }

    fun correct(id: Long, key: String, track: Track?) {
        require(track == null || track.validTarget(route.target.provider))
        records["choice/$id/$key"] = JSONObject().put("skip", track == null)
            .put("track", track?.catalogCopy()?.toJson()).toString()
    }

    fun matches(key: String, now: Long): List<Track>? {
        val row = records["hits/$key"]?.let(::JSONObject) ?: return null
        val songs = row.getJSONArray("tracks")
        val ttl = if (songs.length() == 0) 3_600_000L else 30L * 86_400_000
        if (now - row.getLong("time") !in 0L..ttl) return null
        return (0 until songs.length()).map { Track.fromJson(songs.getJSONObject(it)) }
    }

    fun cache(key: String, hits: List<Suggestion>, now: Long) {
        records["hits/$key"] = JSONObject().put("time", now)
            .put("tracks", JSONArray(hits.map { it.track.catalogCopy().toJson() })).toString()
    }
}
