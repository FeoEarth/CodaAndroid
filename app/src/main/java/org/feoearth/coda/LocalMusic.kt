// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/** Small, version-tolerant playback snapshot. Track.id identifies a library item across moves.
 * Several items can point at one file (CUE) or suggest the same recording (different editions). */
data class LocalPlaybackInfo(
    val fileId: String,
    val recording: String,
    val revision: String,
    val startMs: Long = 0,
    val endMs: Long? = null,
    val albumArtist: String = "",
    val disc: Int? = null,
    val number: Int? = null,
    val genre: String = "",
    val year: Int? = null,
    val gainDb: Double? = null,
    val peak: Double? = null,
    val albumGainDb: Double? = null,
    val albumPeak: Double? = null,
    val bpm: Double? = null,
) {
    internal fun json() = JSONObject().put("file", fileId).put("recording", recording).put("rev", revision)
        .put("start", startMs).put("end", endMs).put("albumArtist", albumArtist).put("disc", disc)
        .put("albumGain", albumGainDb).put("albumPeak", albumPeak).put("bpm", bpm)
        .put("number", number).put("genre", genre).put("year", year).put("gain", gainDb).put("peak", peak)

    internal companion object {
        fun from(json: JSONObject): LocalPlaybackInfo? {
            val file = json.optString("file").takeIf { it.isNotBlank() } ?: return null
            val start = json.optLong("start").coerceAtLeast(0)
            return LocalPlaybackInfo(file, json.optString("recording"), json.optString("rev"),
                start, json.optLong("end").takeIf { it > start }, json.optString("albumArtist"),
                json.optInt("disc").takeIf { it > 0 }, json.optInt("number").takeIf { it > 0 },
                json.optString("genre"), json.optInt("year").takeIf { it in 1..9999 },
                json.optDouble("gain").takeIf { it.isFinite() }, json.optDouble("peak").takeIf { it.isFinite() },
                json.optDouble("albumGain").takeIf { it.isFinite() }, json.optDouble("albumPeak").takeIf { it.isFinite() },
                json.optDouble("bpm").takeIf { it in 1.0..999.0 })
        }
    }
}

internal enum class LocalField(val label: String) {
    Title("歌曲名称"), Artist("歌手"), Album("专辑"), AlbumArtist("专辑艺术家"), Disc("碟号"), Number("曲号"),
    Genre("流派"), Year("年份"), Composer("作曲"), Author("作词"), Copyright("版权"), Comment("备注"),
    Isrc("ISRC"), Bpm("速度 (BPM)"), Gain("单曲增益 (dB)"), Peak("单曲峰值"), AlbumGain("专辑增益 (dB)"), AlbumPeak("专辑峰值");

    fun valid(text: String): Boolean {
        if (text.isBlank()) return this != Title
        if (text.length > 512 || text.any { it.isISOControl() }) return false
        return when (this) {
            Number, Disc -> text.split('/').let { parts ->
                parts.size <= 2 && parts.all { (it.toIntOrNull() ?: 0) in 1..9999 } &&
                    (parts.size < 2 || parts.first().toInt() <= parts.last().toInt())
            }
            Year -> text.length == 4 && (text.toIntOrNull() ?: 0) in 1..9999
            Isrc -> normalizedIsrc(text) != null
            Bpm -> (text.toDoubleOrNull() ?: 0.0) in 1.0..999.0
            Gain, AlbumGain -> parseGain(text) != null
            Peak, AlbumPeak -> parsePeak(text) != null
            else -> true
        }
    }
}

private val isrcPattern = Regex("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}")
internal fun normalizedIsrc(value: String) = value.replace("-", "").trim().uppercase(Locale.ROOT).takeIf(isrcPattern::matches)
internal fun parseGain(raw: String) = raw.lowercase(Locale.ROOT).removeSuffix("db").trim().toDoubleOrNull()
    ?.takeIf { it in -100.0..100.0 }
internal fun parsePeak(raw: String) = raw.trim().toDoubleOrNull()?.takeIf { it in 0.0..100.0 }

internal fun String.musicKey(): String = Normalizer.normalize(this, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)

internal fun localRecordingKey(title: String, artist: String, isrc: String?, duration: Long, id: String): String =
    when {
        isrc != null -> "isrc:$isrc"
        artist.isNotBlank() && duration > 0 ->
            "suggest:" + Hashing.sha256Hex(listOf(title.musicKey(), artist.musicKey(), (duration + 500) / 1000).joinToString("\u0000"))
        else -> "item:$id"
    }

internal data class LocalTags(
    val values: Map<LocalField, String>,
    val duration: Long,
    val mime: String = "",
    val rate: Int = 0,
    val bits: Int = 0,
    val channels: Int = 0,
    val bitrate: Int = 0,
) {
    operator fun get(field: LocalField) = values[field].orEmpty()
    fun number(field: LocalField) = get(field).substringBefore('/').toIntOrNull()?.takeIf { it > 0 }
    fun json() = fieldsJson(values).put("duration", duration).put("mime", mime).put("rate", rate)
        .put("bits", bits).put("channels", channels).put("bitrate", bitrate)

    fun specification() = listOfNotNull(mime.removePrefix("audio/").ifBlank { null },
        rate.takeIf { it > 0 }?.let { "$it Hz" }, bits.takeIf { it > 0 }?.let { "$it bit" },
        channels.takeIf { it > 0 }?.let { "$it 声道" }, bitrate.takeIf { it > 0 }?.let { "${it / 1000} kbps" }
    ).joinToString(" · ")

    companion object {
        fun read(json: JSONObject) = LocalTags(readFields(json), json.optLong("duration"), json.optString("mime"),
            json.optInt("rate"), json.optInt("bits"), json.optInt("channels"), json.optInt("bitrate"))

        fun fieldsJson(fields: Map<LocalField, String>) = JSONObject().apply {
            fields.forEach { (key, value) -> put(key.name, value) }
        }

        fun readFields(json: JSONObject): Map<LocalField, String> = buildMap {
            for (field in LocalField.entries) if (json.has(field.name)) put(field, json.optString(field.name))
        }
    }
}

internal enum class LocalShelf(@field:androidx.annotation.StringRes val label: Int) {
    Songs(R.string.nav_songs), Albums(R.string.nav_albums), Artists(R.string.nav_artists), Genres(R.string.nav_genres), Folders(R.string.nav_folders),
    Recent(R.string.nav_recently_added), Duplicates(R.string.nav_duplicates), Playlists(R.string.nav_playlists), Images(R.string.nav_cue), Missing(R.string.nav_missing),
}

internal data class LocalQuery(
    val shelf: LocalShelf = LocalShelf.Songs, val group: String? = null, val search: String = "",
) {
    val grouped get() = group == null && shelf !in setOf(LocalShelf.Songs, LocalShelf.Recent, LocalShelf.Images, LocalShelf.Missing)
}

internal data class LocalGroup(val key: String, val title: String, val subtitle: String, val count: Int, val cover: String?)
internal data class LocalSong(val track: Track, val available: Boolean, val position: Long? = null)
internal data class LocalDetails(
    val track: Track, val tags: LocalTags, val fields: Map<LocalField, String>, val edited: Boolean,
    val folder: String, val bytes: Long, val available: Boolean,
)
internal data class LocalPage(
    val songs: List<LocalSong> = emptyList(), val groups: List<LocalGroup> = emptyList(), val more: Boolean = false,
)
