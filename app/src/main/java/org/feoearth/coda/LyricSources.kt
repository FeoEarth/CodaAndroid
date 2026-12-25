// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** The original names remain the on-disk values for the five built-in sources. */
class LyricSource private constructor(
    val name: String, private val title: String, internal val provider: MusicProvider? = null,
) : java.io.Serializable {
    val label get() = provider?.label ?: title
    override fun equals(other: Any?) = other is LyricSource && name == other.name
    override fun hashCode() = name.hashCode()
    override fun toString() = name

    companion object {
        val Automatic = LyricSource("Automatic", "自动优选")
        val Netease = LyricSource("Netease", "", MusicProvider.Netease)
        val QQ = LyricSource("QQ", "", MusicProvider.QQ)
        val Kugou = LyricSource("Kugou", "", MusicProvider.Kugou)
        val Bodian = LyricSource("Bodian", "", MusicProvider.Bodian)
        val Qishui = LyricSource("Qishui", "", MusicProvider.Qishui)
        val Amll = LyricSource("Amll", "AMLL TTML")
        val Lrclib = LyricSource("Lrclib", "LRCLIB")
        val Embedded = LyricSource("Embedded", "内嵌歌词")
        val Sidecar = LyricSource("Sidecar", "同名歌词文件")
        val Imported = LyricSource("Imported", "手动导入")
        private val legacy = listOf(QQ, Kugou, Netease, Bodian, Qishui)
        private val fixed = listOf(Automatic, Embedded, Sidecar, Imported, Amll, Lrclib) + legacy
        private fun of(provider: MusicProvider): LyricSource = legacy.firstOrNull { it.provider == provider }
            ?: LyricSource("plugin/${provider.sourceId}", "", provider)
        private val dynamic get() = PluginHub.providers(matching = true).filter {
            PluginHub.supports(it, "lyrics@1", "getLyrics")
        }.map(::of)
        internal val online get() = listOf(Amll) + dynamic + Lrclib
        val entries get() = (fixed + dynamic).distinct()
        fun valueOf(name: String): LyricSource = fixed.firstOrNull { it.name == name }
            ?: if (name.startsWith("plugin/")) of(MusicProvider.of(name.removePrefix("plugin/")))
            else throw IllegalArgumentException("未知歌词源")
        internal fun native(track: Track): LyricSource? = track.playbackProvider?.let(::of)
    }
}

internal data class LyricHit(val source: LyricSource, val recording: Track, val payload: TrackLyrics? = null)

internal interface LyricGateway {
    suspend fun search(source: LyricSource, keyword: String): List<LyricHit>
    suspend fun match(source: LyricSource, query: LyricMatchQuery): List<LyricHit> = search(source, query.keyword)
    suspend fun fetch(hit: LyricHit): TrackLyrics
    suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?): List<String>
}

internal class ProviderLyricGateway(
    val amll: AmllLyrics? = null,
    private val lrclibClient: OkHttpClient? = null,
) : LyricGateway {
    private companion object {
        val calls = Semaphore(3)
        val defaultLrclibClient: OkHttpClient by lazy {
            SharedHttp.base.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }

    override suspend fun match(source: LyricSource, query: LyricMatchQuery): List<LyricHit> {
        val provider = source.provider ?: return search(source, query.keyword)
        return call {
            if (!PluginHub.canMatchLyrics(provider)) return@call emptyList()
            ScriptPlatformAdapter(provider).lyricCandidates(query).map { LyricHit(source, it) }
        }
    }

    override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
        if (source == LyricSource.Amll) return amll?.search(keyword).orEmpty()
        return catalogue(source, keyword)
    }

    private suspend fun catalogue(source: LyricSource, keyword: String): List<LyricHit> = call {
        if (source == LyricSource.Lrclib) return@call lrclibSearch(keyword)
        val provider = source.provider
        if (provider != null && PluginHub.isScript(provider)) {
            if (!PluginHub.supports(provider, "lyrics@1", "getLyrics") ||
                !PluginHub.supports(provider, "search@1", "searchSongs")) return@call emptyList()
            return@call ScriptPlatformAdapter(provider).search(keyword, CatalogKind.Songs, 20, 0)
                .tracks.take(20).map { LyricHit(source, it) }
        }
        emptyList()
    }

    override suspend fun fetch(hit: LyricHit): TrackLyrics {
        hit.payload?.let { return it }
        val track = hit.recording
        val id = track.id.substringAfter(':', track.id)
        return call {
            val provider = hit.source.provider
            if (provider != null && PluginHub.isScript(provider)) {
                if (provider != track.playbackProvider) throw IOException("歌词平台不匹配")
                val answer = PluginHub.call(provider, "lyrics@1", "getLyrics", JSONArray().put(track.scriptSong()))
                return@call (answer as? JSONObject)?.pluginLyrics() ?: throw LyricException(LyricFailure.Parse)
            }
            when (hit.source) {
                LyricSource.Lrclib -> {
                    val key = id.toLongOrNull() ?: throw IOException("无效的 LRCLIB 歌词")
                    lrclibRow(JSONObject(requestLrclib("get/$key")))?.payload ?: TrackLyrics("", "", "", "")
                }
                else -> throw IOException("歌词来源当前不可用")
            }
        }
    }

    override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?): List<String> = call {
        if (PluginHub.supports(provider, "catalog@1", "getArtistAliases")) ScriptPlatformAdapter(provider).artistAliases(
            CatalogEntry(id, "", "", null, CatalogKind.Artists, provider, remoteId = remoteId),
        ) else emptyList()
    }

    private suspend fun <T> call(block: () -> T): T = calls.withPermit {
        withTimeout(12_000) {
            // Interrupt alone cannot unblock some blocking reads. Cancel
            // the active call when the provider loses its last observer.
            val signal = LxRequestCancellation()
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { signal.cancel() }
            }
            try {
                runInterruptible(Dispatchers.IO) { LxRequestCancellation.with(signal, block) }
            } finally {
                watcher.cancel()
            }
        }
    }

    private fun lrclibSearch(keyword: String): List<LyricHit> =
        JSONArray(requestLrclib("search?q=${URLEncoder.encode(keyword, "UTF-8")}")).objects().take(30).mapNotNull(::lrclibRow)

    internal fun lrclibRow(row: JSONObject): LyricHit? {
        val title = row.displayText("trackName", "name") ?: return null
        val artist = row.displayText("artistName") ?: return null
        val id = row.optLong("id").takeIf { it > 0 } ?: return null
        val duration = row.optDouble("duration", 0.0).takeIf { it in .001..86_400.0 } ?: 0.0
        val track = Track("lrclib:$id", title, artist, row.displayText("albumName").orEmpty(), duration = (duration * 1000).toLong())
        val synced = row.displayText("syncedLyrics")
        val lyric = if (synced != null && Lyrics.hasTimedText(synced)) synced
            else row.displayText("plainLyrics")?.takeUnless(Lyrics::unavailable).orEmpty()
        val instrumental = row.optBoolean("instrumental")
        val payload = if (instrumental || lyric.isNotBlank()) TrackLyrics(lyric, "", "", "", instrumental) else null
        return LyricHit(LyricSource.Lrclib, track, payload)
    }

    private fun requestLrclib(path: String): String {
        val request = Request.Builder()
            .url("https://lrclib.net/api/$path")
            .header("User-Agent", "Coda Android ($androidRepository)")
            .build()
        val call = (lrclibClient ?: defaultLrclibClient).newCall(request)
        val detach = LxRequestCancellation.track { call.cancel() }
        try {
            call.execute().use { response ->
                val status = response.code
                if (status == 404) return if (path.startsWith("search")) "[]" else "{}"
                if (status == 429) throw MusicRateLimit(response.header("Retry-After"))
                if (status in 400..499) throw LyricException(LyricFailure.Rejected)
                if (status != 200) throw IOException("LRCLIB 暂时不可用")
                val body = response.body ?: throw IOException("LRCLIB 暂时不可用")
                return body.byteStream().use { readLyricBytes(it, 1_048_576).toString(Charsets.UTF_8) }
            }
        } finally {
            detach()
        }
    }
}

internal fun readLyricBytes(input: java.io.InputStream, limit: Int = 2 * 1024 * 1024): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val count = input.read(buffer)
        if (count < 0) break
        if (output.size() + count > limit) throw IOException("歌词数据过大")
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
