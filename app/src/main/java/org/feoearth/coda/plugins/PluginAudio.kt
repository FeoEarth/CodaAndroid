// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val CAPABILITY = "playback.audio@1"

internal fun MusicProvider.previewOnly(): Boolean =
    PluginHub.metadata(this, "playback.audio@1")?.opt("previewOnly") == true ||
        PluginHub.installed.value.any { it.owns(sourceId) && it.manifest.extensions.preview == sourceId }

internal fun previewDuration(attempt: PlaybackAttempt, priority: LxRequestPriority, declared: Long?): Long {
    if (attempt != PlaybackAttempt.Preview || priority != LxRequestPriority.Playback || declared == null || declared !in 1L..30_000L)
        throw TrackUnavailable("仅可手动播放最长 30 秒的试听")
    return declared
}

internal fun pluginAudioKey(
    provider: MusicProvider, revision: String, track: Track, quality: AudioQuality?, foreign: Boolean,
): String = "plugin-audio:" + Hashing.sha256Hex(JSONArray(listOf(
    provider.sourceId, revision, track.sourceKey.value, track.remoteKey,
    track.privateCloud, track.cloudAccount, quality?.wire, foreign,
)).toString())

internal fun MusicProvider.foreignAudio(): Boolean = PluginHub.isScript(this) &&
    PluginHub.metadata(this, CAPABILITY)?.optBoolean("foreignSongs") == true

internal fun PlaybackSourceMode.allowsProvider(provider: MusicProvider): Boolean = when (this) {
    PlaybackSourceMode.Automatic -> true
    PlaybackSourceMode.Official -> !provider.foreignAudio()
    PlaybackSourceMode.ThirdParty -> provider.foreignAudio()
}

internal fun MusicProvider.providesAudio() = PluginHub.supports(this, "playback.audio@1", "getAudioSource")

internal fun MusicProvider.declaredQualities() =
    PluginHub.metadata(this, CAPABILITY)?.opt("qualities").scriptStrings().mapNotNull(AudioQuality::parse)
        .distinct().map { DetectedQuality(it) }

internal fun MusicProvider.canProbeAudio(): Boolean =
    !previewOnly() && PluginHub.allowed(this, "probe")

internal fun pluginQualityOrder(
    metadata: JSONObject?, quality: AudioQuality, highest: Boolean, spatial: Boolean,
): List<AudioQuality> {
    val choices = metadata?.opt("qualities").scriptStrings().mapNotNull(AudioQuality::parse).distinct()
    val order = AudioQualityPolicy.order(quality, highest, spatial).let {
        if (!highest && !spatial && quality == AudioQuality.Higher) (listOf(quality) + it).distinct() else it
    }
    return if (choices.isEmpty()) order else order.filter { it in choices }.ifEmpty { choices.take(1) }
}

internal fun pluginQualityOptions(response: JSONArray): List<DetectedQuality> =
    response.objects().take(32).mapNotNull { item ->
        val requested = AudioQuality.parse(item.string("quality")) ?: return@mapNotNull null
        val actual = AudioQuality.parse(item.string("actual"))
        val restriction = item.displayText("restriction")?.take(120)
        DetectedQuality(requested, pluginTitle = item.displayText("title")?.take(96),
            restriction = restriction, offeredQuality = actual)
    }.distinctBy(DetectedQuality::quality)

/** Keep successful SDK resolutions across adjacent consumers. The owner is an
 * activation, so account, permission and service changes discard its URLs and
 * keys immediately. SDK v1 does not promise a URL lifetime. */
internal class PluginAudioResults(private val now: () -> Long = System::nanoTime) {
    private class Answer(val at: Long, val json: String) {
        var probe: Pair<String, OfficialAudio>? = null
        var failed = false
    }
    private val entries = LinkedHashMap<String, Answer>(32, .75f, true)
    private var stopped = false

    private fun active(key: String): Answer? {
        val answer = entries[key] ?: return null
        if (now() - answer.at in 0 until TimeUnit.SECONDS.toNanos(15)) return answer
        entries.remove(key)
        return null
    }

    @Synchronized fun get(key: String): JSONObject? {
        val response = active(key)?.takeUnless { it.failed }?.let { JSONObject(it.json) } ?: return null
        val raw = response.opt("url") as? String ?: return response
        val expiry = runCatching { playbackResourceExpiryMs(java.net.URI(raw)) }.getOrNull()
        if (expiry == null || expiry > System.currentTimeMillis()) return response
        entries.remove(key)
        return null
    }

    // Bind an error to this answer only. A late error must not evict a
    // replacement, even if both resolutions happened to return the same URL.
    @Synchronized fun rejection(key: String, answer: JSONObject): () -> Unit {
        val current = active(key)?.takeIf { it.json == answer.toString() } ?: return {}
        return {
            synchronized(this) {
                if (entries[key] === current) {
                    current.failed = true
                    current.probe = null
                }
            }
        }
    }

    @Synchronized fun refreshRanges(key: String): Boolean =
        active(key)?.let { it.failed && JSONObject(it.json).opt("boundedRanges") == true } == true

    // The media proof expires with the SDK answer. Never reuse an authorization, HTTP client,
    // or decrypted file binding. Callers still validate their own live media grant.
    @Synchronized fun inspected(key: String, probeKey: String): OfficialAudio? =
        active(key)?.probe?.takeIf { it.first == probeKey }?.second

    @Synchronized fun recordInspection(key: String, probeKey: String, audio: OfficialAudio) {
        if (audio.verified && !audio.preview) active(key)?.takeUnless { it.failed }?.probe = probeKey to audio.copy(pluginMedia = null)
    }

    @Synchronized fun put(key: String, response: JSONObject) {
        if (stopped) return
        val json = response.toString()
        if (json.length > 32768) return
        entries[key] = Answer(now(), json)
        if (entries.size > 24) entries.remove(entries.keys.first())
    }

    @Synchronized fun close() {
        stopped = true
        entries.clear()
    }
}

/** The shared operation is the SDK request. A download, media probe and player may have
 * different inspection policies and deadlines, and never share a mutable player request. */
internal object PluginAudio {
    fun options(origin: PlaybackOrigin): List<DetectedQuality> {
        val provider = origin.track.playbackProvider ?: return emptyList()
        val revision = PluginHub.revision(provider)
        if (!PluginHub.supports(provider, CAPABILITY, "getAudioSource")) return emptyList()
        val metadata = PluginHub.metadata(provider, CAPABILITY)
        if (!provider.canProbeAudio() || !PluginHub.supports(provider, CAPABILITY, "qualityOptions")) {
            return provider.declaredQualities()
        }
        val song = origin.foreignTrack ?: origin.track
        val key = pluginAudioKey(provider, revision, song, null, origin.foreignTrack != null)
        return LxRequestScheduler.executeCoalesced(key, LxRequestPriorityState(LxRequestPriority.Probe),
            deadline(metadata)) {
            requireCurrent(provider, revision)
            val reuse = PluginHub.mediaAccess(provider).audioResults
            reuse.get(key)?.optJSONArray("tiers")?.let { return@executeCoalesced pluginQualityOptions(it) }
            val dto = if (origin.foreignTrack != null) song.foreignSong() else song.scriptSong()
            val response = PluginHub.call(provider, CAPABILITY, "qualityOptions", JSONArray().put(dto), revision)
            if (response !is JSONArray) throw IOException("插件音质列表无效")
            requireCurrent(provider, revision)
            pluginQualityOptions(response).also { reuse.put(key, JSONObject().put("tiers", response)) }
        }.also { requireCurrent(provider, revision) }
    }

    fun resolve(
        origin: PlaybackOrigin, quality: AudioQuality, highest: Boolean, spatial: Boolean,
        cache: QishuiAudioCache, rejected: RejectedAudio, streaming: Boolean,
        download: Boolean = false,
    ): ResolvedPlayback {
        val provider = origin.track.playbackProvider ?: throw TrackUnavailable()
        val revision = PluginHub.revision(provider)
        val preview = provider.previewOnly()
        if (preview != (origin.attempt == PlaybackAttempt.Preview) ||
            preview && (origin.foreignTrack != null || origin.track.privateCloud ||
                origin.requestPriority != LxRequestPriority.Playback) ||
            !PluginHub.supports(provider, CAPABILITY, "getAudioSource")) throw TrackUnavailable("插件没有可用播放能力")
        val metadata = PluginHub.metadata(provider, CAPABILITY)
        if (download && (!provider.allowsDownload() || origin.foreignTrack != null ||
                origin.track.privateCloud || origin.track.localUri != null)) throw DownloadNotAuthorizedException()
        val member = if (download && PluginHub.supports(provider, CAPABILITY, "getDownloadSource"))
            "getDownloadSource" else "getAudioSource"
        val order = if (download) listOf(quality) else pluginQualityOrder(metadata, quality, highest, spatial)
        val tier = order.firstOrNull { variant(provider, it) !in rejected.variants } ?: throw TrackUnavailable()
        val song = origin.foreignTrack ?: origin.track
        val started = System.nanoTime()
        val priority = origin.sharedRequestPriority ?: LxRequestPriorityState(origin.requestPriority)
        val key = pluginAudioKey(provider, revision, song, tier, origin.foreignTrack != null)
            .let { if (member == "getAudioSource") it else "download:$it" }
        // Share only the descriptor. Each consumer checks rights before constructing
        // PluginMedia (which can otherwise read an embedded key from the server).
        val answer = LxRequestScheduler.executeCoalesced(key, priority, deadline(metadata)) {
            requireCurrent(provider, revision)
            val access = PluginHub.mediaAccess(provider)
            access.requirePermission("net")
            requireCurrent(provider, revision)
            val reuse = access.audioResults
            if (rejected == RejectedAudio()) reuse.get(key)?.let {
                return@executeCoalesced it
            }
            val dto = if (origin.foreignTrack != null) song.foreignSong() else song.scriptSong()
            if (!download && reuse.refreshRanges(key)) dto.put("refreshAudio", true)
            val action = if (download || origin.resourceDiscovery) null
                else RuntimeAccess.playback(origin.requestContext, origin.requestPriority)
            val response = RuntimeAccess.scoped(action) {
                PluginHub.call(provider, CAPABILITY, member, JSONArray().put(dto).put(tier.wire), revision)
            }
            if (response !is JSONObject) throw TrackUnavailable("插件未返回音频")
            requireCurrent(provider, revision)
            response.also { if (it.opt("url") is String) reuse.put(key, response) }
        }
        requireCurrent(provider, revision)
        val rights = if (download) pluginDownloadRights(metadata, answer) else DownloadRights.Denied
        if (download && rights == DownloadRights.Denied) throw DownloadNotAuthorizedException("该资源限制下载或含受保护内容")
        val access = PluginHub.mediaAccess(provider)
        val resource = parse(provider, revision, answer, access, rights, key, !download && !preview)
        val media = resource.media
        if (download) media.checkDownload()
        val duration = if (preview) previewDuration(origin.attempt, priority.current(), resource.duration)
            else song.duration.takeIf { it > 0 } ?: resource.duration ?: 0L
        if (resource.duration != null && !PlaybackDuration.matches(duration, resource.duration)) {
            throw TrackUnavailable("插件音频时长不匹配")
        }
        val uri = media.url.toUri()
        val declared = resource.declared
        val inspected = when {
            resource.playAuth != null -> qishui(resource, duration, cache, streaming, priority.current())
            !preview && fastResolutionAllowed(origin.verification, provider.name, declared, revision, provider.name) ->
                OfficialAudio(uri, declared, resource.size, resource.bitrate, durationMs = resource.duration,
                    verification = AudioVerification.Declared)
            else -> {
                val probeKey = "$key:probe:" + Hashing.sha256Hex("${media.url}|${resource.keyFingerprint}|$duration")
                val proofs = PluginHub.mediaAccess(provider).audioResults
                LxRequestScheduler.executeCoalesced(probeKey, priority, System.nanoTime() + TimeUnit.SECONDS.toNanos(8)) {
                    if (!preview && rejected == RejectedAudio()) proofs.inspected(key, probeKey)?.let {
                        return@executeCoalesced it
                    }
                    val audio = OfficialAudioProbe.remote(uri, null, duration, resource.bitrate, media.client, declared, media.ranges)
                        ?: throw TrackUnavailable("音频服务器未提供可核验整曲")
                    media.check()
                    if (!preview) proofs.recordInspection(key, probeKey, audio)
                    audio
                }
            }
        }
        media.check()
        val audio = inspected.copy(
            pluginMedia = media,
            preview = preview,
            fileId = null,
            tierCode = variant(provider, tier),
            requestedQuality = tier,
            declaredQuality = declared,
            pluginTitle = if (inspected.quality == declared && inspected.verified && declared != null) {
                val format = resource.format?.uppercase()
                val title = resource.title ?: declared.label
                if (format == null || title.contains(format, ignoreCase = true)) resource.title else "$title · $format"
            } else null,
            verification = if (preview) AudioVerification.Unknown else audioVerification(inspected.verified, declared, inspected.quality),
            responseMs = (System.nanoTime() - started) / 1_000_000,
            expiresAtMs = playbackResourceExpiryMs(uri),
            contentIdentity = inspected.contentIdentity?.let {
                Hashing.sha256Hex("${media.url.host}|${media.url.encodedPath}|${resource.keyFingerprint}|$it")
            },
        )
        if (!rejected.accepts(audio) || inspected.preview || audio.specification?.hasDecoder() == false ||
            audio.expiresAtMs?.let { it <= System.currentTimeMillis() } == true) throw TrackUnavailable()
        return ResolvedPlayback(origin.copy(requestedQuality = tier, verifiedQuality = audio.actualQuality),
            audio, accepted = order.takeUnless { preview })
    }

    private fun variant(provider: MusicProvider, tier: AudioQuality) = "plugin/${provider.sourceId}/${tier.wire}"

    private fun deadline(metadata: JSONObject?) = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
        (metadata?.optLong("timeoutMs", 15000L) ?: 15000L).coerceIn(1000L, 30000L),
    )

    private fun requireCurrent(provider: MusicProvider, revision: String) {
        checkAudioRequest()
        if (!PluginHub.isScript(provider) || PluginHub.revision(provider) != revision)
            throw TrackUnavailable("音频插件或账号授权已变更")
    }

    private class Resource(
        val media: PluginMedia, val declared: AudioQuality?, val bitrate: Int?, val size: Long?, val duration: Long?,
        val playAuth: String?, val keyFingerprint: String, val title: String?, val format: String?,
    )

    private fun parse(
        provider: MusicProvider, revision: String, answer: JSONObject, access: PluginAccess, rights: DownloadRights,
        cacheKey: String, playback: Boolean,
    ): Resource {
        val url = answer.opt("url") as? String ?: throw TrackUnavailable("插件未提供音频地址")
        val encryption = answer.optJSONObject("encryption")
        val scheme = encryption?.string("scheme")
        val key = encryption?.opt("key") as? String
        if (!answer.isNull("encryption") && (scheme != "qmc" && scheme != "qishui" ||
                key == null || key.length > 16384 || scheme == "qishui" && key.isBlank())) {
            throw TrackUnavailable("音频加密信息无效")
        }
        access.check()
        val size = answer.optLong("size").takeIf { it > 0 }
        val ranges = if (playback && encryption == null && answer.opt("boundedRanges") == true &&
            url.startsWith("https://") && size != null) PluginByteRanges(size) else null
        val media = PluginMedia(provider, revision, url, access.liveGrants, access.mediaCancellation,
            key.takeIf { scheme == "qmc" }, rights, access.manifest.services,
            ranges = ranges, rejectAddress = access.audioResults.rejection(cacheKey, answer))
        return Resource(media, AudioQuality.parse(answer.string("quality")),
            bitrateBps(answer.optLong("bitrate")), answer.optLong("size").takeIf { it > 0 },
            answer.optLong("durationMs").takeIf { it in 1..86_400_000L },
            key.takeIf { scheme == "qishui" }, Hashing.sha256Hex(key.orEmpty()),
            answer.displayText("title")?.take(96),
            answer.string("format")?.lowercase()?.takeIf { it in setOf("flac", "mp3", "aac", "m4a", "opus", "ogg", "wav", "alac", "ape") })
    }

    private fun qishui(
        resource: Resource, duration: Long, cache: QishuiAudioCache, streaming: Boolean, priority: LxRequestPriority,
    ): OfficialAudio {
        val media = resource.media
        val stream = QishuiStream(media.url.toUri(), resource.bitrate?.toLong() ?: 0L, resource.playAuth,
            resource.declared, resource.size, duration, pluginMedia = media)
        return cache.resolve(stream, streaming, allowWholeFile = priority != LxRequestPriority.Probe)
    }
}
