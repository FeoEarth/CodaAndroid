// SPDX-License-Identifier: AGPL-3.0-or-later
// Eligibility, integrity, and 5-platform download execution adapted from Coda's OfflineAudio & DownloadManager.
package org.feoearth.coda

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.net.URI

internal data class DownloadResource(
    val uri: URI,
    val bytes: Long,
    val md5: String? = null,
    val referer: String = "",
    val quality: AudioQuality? = null,
    val bitrate: Int? = null,
    val estimatedBitrate: Boolean = false,
    val mime: String? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val durationMs: Long = 0L,
    val localFile: File? = null,
    val fileId: String? = md5,
    val scriptId: String? = null,
    val sourcePlatform: MusicProvider? = null,
    val matchedTrackId: String? = null,
    val sourceRevision: String? = null,
    val requestedToken: String? = null,
    val resourceIdentity: String? = null,
    val resourceIdentityStable: Boolean = false,
    val pluginMedia: PluginMedia? = null,
    val contentIdentity: String? = null,
    val precomputedSha256: String = "",
)

internal data class AutomaticDownloadCandidate(
    val scope: String,
    val provider: MusicProvider,
    val resource: DownloadResource,
    val selection: DownloadSourceSelection,
)

internal fun isSafeOfficialDownloadMatch(original: Track, provider: MusicProvider, candidate: Track): Boolean =
    candidate.playbackProvider == provider && if (original.playbackProvider == provider) {
        candidate.id == original.id
    } else {
        PlaybackIdentity.matches(original, candidate)
    }

internal fun chooseAutomaticDownloadCandidate(
    candidates: List<AutomaticDownloadCandidate>,
    requested: AudioQuality,
    highest: Boolean,
): AutomaticDownloadCandidate? {
    val eligible = candidates.filter { candidate ->
        val quality = candidate.resource.quality ?: return@filter false
        highest || quality.preferenceGroup == requested.preferenceGroup
    }
    return eligible.maxWithOrNull(
        compareBy<AutomaticDownloadCandidate> {
            AudioQualityPolicy.highest.indexOf(it.resource.quality).let { index ->
                if (index < 0) 0 else AudioQualityPolicy.highest.size - index
            }
        }.thenBy { if (it.resource.scriptId == null) 1 else 0 }
            .thenBy { -(it.provider.ordinal) },
    )
}

/** Stable identity for an authorized download descriptor; signed URLs are only a last resort. */
internal fun downloadResourceIdentity(resource: DownloadResource): String {
    resource.resourceIdentity?.takeIf(String::isNotBlank)?.let { return it }
    val contentId = resource.md5?.trim()?.takeIf(String::isNotBlank)
        ?: resource.fileId?.trim()?.takeIf(String::isNotBlank)
        ?: resource.uri.normalize().toASCIIString()
    val facts = listOf(
        resource.quality?.wire.orEmpty(), resource.mime.orEmpty(), resource.bitrate ?: 0,
        resource.sampleRate ?: 0, resource.bitDepth ?: 0, resource.channels ?: 0,
        resource.bytes, resource.durationMs,
    ).joinToString("|")
    return Hashing.sha256Hex("$contentId|$facts".toByteArray())
}

internal fun hasStableDownloadResourceIdentity(resource: DownloadResource): Boolean {
    if (resource.resourceIdentityStable || !resource.md5.isNullOrBlank()) return true
    val fileId = resource.fileId?.trim()?.takeIf(String::isNotBlank) ?: return false
    val uri = resource.uri.normalize()
    return fileId != customPlaybackResourceId(uri) && fileId != uri.toASCIIString() && fileId != uri.rawPath
}

/**
 * Compatibility facade over [OfflineStore] so legacy callers keep working
 * without duplicating storage logic.
 */
internal class OfflineLibrary(private val context: Context) {
    private val store get() = OfflineStore.obtain(context)

    fun directory(account: String, track: String): File = store.trackDirectory(account, track)

    fun playableFile(account: String, track: String): File? = store.playableFile(account, track)

    fun tracks(account: String): List<Track> = store.recordsForScope(account).map(OfflineAudioRecord::track)

    fun commit(account: String, track: Track, temp: File) {
        val probed = OfficialAudioProbe.local(temp.toURI(), track.duration)
        val meta = OfflineAudioQualityMeta(
            quality = probed?.quality ?: AudioQuality.Standard,
            bitrate = probed?.bitrate,
            estimatedBitrate = probed?.estimatedBitrate == true,
            mime = probed?.specification?.mime,
            sampleRate = probed?.specification?.sampleRate?.takeIf { it > 0 },
            bitDepth = probed?.specification?.bitsPerSample?.takeIf { it > 0 },
            channels = probed?.specification?.channels?.takeIf { it > 0 },
            bytes = temp.length(),
            durationMs = probed?.durationMs ?: track.duration,
        )
        store.commit(account, track, temp, meta)
    }

    fun remove(account: String, track: String) {
        store.remove(account, track)
    }
}

internal object DownloadSpaceGuard {
    const val RESERVE_BYTES = 256L * 1024 * 1024
    const val MINIMUM_UNKNOWN_FREE_BYTES = 512L * 1024 * 1024

    fun check(directory: File, neededBytes: Long) {
        val available = availableBytes(directory)
        val required = if (neededBytes > 0L) neededBytes + RESERVE_BYTES else MINIMUM_UNKNOWN_FREE_BYTES
        if (available < required) throw InsufficientStorageException(required, available)
    }

    fun availableBytes(directory: File): Long = runCatching {
        directory.mkdirs()
        StatFs(directory.path).availableBytes
    }.getOrDefault(0L)
}

/**
 * Per-platform independent download authorization and cache-reuse eligibility policy.
 *
 * Strictly separates playback, streaming cache, and persistent download authorization:
 * a cached playback file is NEVER promoted to a persistent download until the platform's
 * own authorized download check succeeds and content identity matches the authorized resource.
 */
internal object PlatformDownloadAuthorization {
    fun isPlatformEnabled(context: Context, provider: MusicProvider): Boolean =
        provider !in readPlatformDirectory(Library(context).preferences).disabled

    fun isTrackEligible(track: Track, disabledPlatforms: Set<MusicProvider>): Boolean {
        if (track.localUri != null || track.privateCloud) return false
        val provider = track.playbackProvider ?: return false
        return provider !in disabledPlatforms
    }

    fun activeDownloadScope(context: Context, provider: MusicProvider): String? {
        if (!isPlatformEnabled(context, provider)) return null
        return OfflineScope.activeFor(provider)
    }

    /**
     * Determines whether a complete verified streaming cache entry may be copied into
     * offline storage to satisfy an ALREADY-AUTHORIZED [DownloadResource].
     */
    fun canReuseCachedAudio(
        provider: MusicProvider,
        authorized: DownloadResource,
        cached: OfficialAudio,
    ): Boolean {
        if (!cached.verified || cached.preview) return false
        val expectedQuality = authorized.quality ?: return false
        if (cached.quality != expectedQuality) return false
        val cachedBytes = cached.bytes?.takeIf { it > 0L } ?: return false
        if (authorized.bytes > 0L && cachedBytes != authorized.bytes) return false
        if (authorized.durationMs > 0L && cached.durationMs != null &&
            !PlaybackDuration.matches(authorized.durationMs, cached.durationMs)
        ) return false
        if (authorized.sourcePlatform != null && authorized.sourcePlatform != provider) return false
        if (authorized.scriptId != cached.sourceId || authorized.scriptId != null &&
            (authorized.sourceRevision != cached.sourceRevision || authorized.matchedTrackId != cached.matchedTrackId ||
                authorized.requestedToken != cached.requestedToken)) return false
        if (!authorized.contentIdentity.isNullOrBlank() && authorized.md5.isNullOrBlank()) {
            // LX validators are scoped to a URL. Plugin validators are already
            // namespaced by media origin, path and key fingerprint.
            if (authorized.scriptId != null && (authorized.fileId == null || authorized.fileId != cached.fileId)) return false
            return authorized.bytes > 0L && authorized.contentIdentity == cached.contentIdentity
        }
        if (!hasStableDownloadResourceIdentity(authorized)) return false
        val cachedId = cached.fileId?.trim()?.takeIf(String::isNotEmpty) ?: return false
        val md5 = authorized.md5?.takeIf { it.isNotBlank() }
        return if (md5 != null) authorized.bytes > 0L && cachedId.equals(md5, ignoreCase = true)
        else cachedId == authorized.fileId?.trim()
    }
}

@OptIn(UnstableApi::class)
internal object DownloadExecutor {
    private fun officialTrackRouting(directory: PlatformDirectory): PlaybackRouting = PlaybackRouting(
        platformOrder = { directory.order },
        usable = { it.providesAudio() && it !in directory.disabled },
    ) { _, _, _ -> throw TrackUnavailable("下载仅使用此路由匹配官方曲目身份") }

    fun contextProvider(
        context: Context,
        track: Track,
        scope: String,
        selection: DownloadSourceSelection,
    ): MusicProvider? {
        selection.provider?.let { return it }
        track.playbackProvider?.let { return it }
        if (scope != OfflineScope.CUSTOM_SOURCE) return null
        val sourceId = selection.sourceId ?: return null
        val source = LxSource.obtain(context).sources.value.firstOrNull { it.id == sourceId && it.enabled } ?: return null
        return resolveCustomDownloadPlatform(source.capabilities.keys, selectedProvider = null, trackProvider = null)
    }

    fun verifyActiveAccount(context: Context, provider: MusicProvider, expectedScope: String): Boolean {
        val actual = PlatformDownloadAuthorization.activeDownloadScope(context, provider)
        return actual != null && actual == expectedScope
    }

    fun verifyDownloadScope(context: Context, provider: MusicProvider, expectedScope: String,
        selection: DownloadSourceSelection, resolvedProvider: MusicProvider? = null,
        resolvedSourceId: String? = null, resolvedSourceRevision: String? = null): Boolean {
        if (expectedScope != OfflineScope.CUSTOM_SOURCE) return verifyActiveAccount(context, provider, expectedScope)
        val lx = LxSource.obtain(context)
        val sources = lx.sources.value.filter(CustomAudioSource::enabled)
        if (selection.sourceId != null && resolvedSourceId != null && selection.sourceId != resolvedSourceId) return false
        val id = resolvedSourceId ?: selection.sourceId
        val target = id?.let { sources.firstOrNull { source -> source.id == it } }
        if (id != null) {
            if (target == null || lx.isIsolated(id)) return false
            val revision = lx.sourceRevision(id) ?: return false
            if (resolvedSourceId != null && resolvedSourceRevision != revision ||
                selection.sourceRevision != null && selection.sourceRevision != revision) return false
        }
        val candidates = listOfNotNull(target).ifEmpty { sources }
        if (resolvedProvider != null) {
            return candidates.any { source ->
                resolvedCustomDownloadPlatformAllowed(source.capabilities.keys, selection.provider, resolvedProvider)
            }
        }
        if (selection.mode == DownloadSelectionMode.Automatic && selection.provider == null) {
            return candidates.any { it.capabilities.isNotEmpty() }
        }
        val supportedPlatforms = candidates.flatMapTo(linkedSetOf()) { it.capabilities.keys }
        val selectedProvider = resolveCustomDownloadPlatform(supportedPlatforms, selection.provider, provider) ?: return false
        val platform = CustomSourceScript.platform(selectedProvider) ?: return false
        return candidates.any { CustomSourceScript.scriptKey(platform, it.capabilities.keys) != null }
    }

    suspend fun resolveAutomaticSelection(
        context: Context,
        track: Track,
        requested: AudioQuality,
        alwaysHighest: Boolean,
    ): AutomaticDownloadCandidate {
        val candidates = mutableListOf<AutomaticDownloadCandidate>()
        val failures = mutableListOf<Exception>()
        val originalProvider = track.playbackProvider
        val directory = readPlatformDirectory(Library(context).preferences)
        val routing = officialTrackRouting(directory)
        if (track.privateCloud || track.localUri != null) throw DownloadNotAuthorizedException()
        val platforms = (listOfNotNull(originalProvider) + directory.order).distinct()
            .filter { it !in directory.disabled && (it == originalProvider || track.canMatchPlaybackSource()) }
        // Try established identities before issuing any new cross-platform searches.
        val known = platforms.filter { it == originalProvider || playbackVersions.version(track, it) != null }
        suspend fun query(group: List<MusicProvider>) = coroutineScope {
            group.filterNot { it.foreignAudio() }.map { provider ->
                async(Dispatchers.IO) {
                    if (!provider.providesAudio() || provider != originalProvider &&
                        !PluginHub.allowed(provider, "automatic")) return@async null to null
                    val officialScope = PlatformDownloadAuthorization.activeDownloadScope(context, provider)
                        ?: return@async null to null
                    try {
                        val matchedTrack = routing.version(track, provider)
                        if (!isSafeOfficialDownloadMatch(track, provider, matchedTrack)) {
                            throw TrackUnavailable("官方平台没有找到同一录音")
                        }
                        val selection = DownloadSourceSelection(
                            mode = DownloadSelectionMode.Source,
                            provider = provider,
                            matchedTrackId = matchedTrack.id,
                        )
                        val resource = runInterruptible(Dispatchers.IO) {
                            resolveResource(context, provider, officialScope, matchedTrack,
                                requested, alwaysHighest, selection)
                        }
                        candidateFor(officialScope, provider, resource) to null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        null to error
                    }
                }
            }.awaitAll()
        }
        for (group in listOf(known, platforms - known.toSet())) {
            val results = query(group)
            candidates += results.mapNotNull { it.first }
            failures += results.mapNotNull { it.second }
            val best = chooseAutomaticDownloadCandidate(candidates, requested, alwaysHighest)
            val target = if (alwaysHighest) AudioQualityPolicy.highest.first() else requested.preferenceGroup
            if (best?.resource?.quality == target) return best
        }

        val enabledSources = LxSource.obtain(context).sources.value.filter {
            it.enabled && it.capabilities.isNotEmpty()
        }
        if (enabledSources.isNotEmpty()) {
            val contextProvider = originalProvider ?: enabledSources.asSequence()
                .flatMap { it.capabilities.keys.asSequence() }
                .mapNotNull(CustomSourceScript::provider)
                .firstOrNull()
            if (contextProvider != null) {
                try {
                    val resource = runInterruptible(Dispatchers.IO) {
                        resolveResource(context, contextProvider, OfflineScope.CUSTOM_SOURCE, track, requested,
                            alwaysHighest, DownloadSourceSelection.Automatic)
                    }
                    val actualProvider = resource.sourcePlatform ?: contextProvider
                    candidates += candidateFor(OfflineScope.CUSTOM_SOURCE, actualProvider, resource)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failures += error
                }
            }
        }

        chooseAutomaticDownloadCandidate(candidates, requested, alwaysHighest)?.let { return it }
        failures.filterIsInstance<DownloadQualityUnavailable>().firstOrNull()?.let { throw it }
        failures.lastOrNull()?.let { throw it }
        throw TrackUnavailable("没有找到符合音质要求且已授权的下载资源")
    }

    private fun candidateFor(scope: String, provider: MusicProvider, resource: DownloadResource): AutomaticDownloadCandidate {
        val stable = hasStableDownloadResourceIdentity(resource)
        val selection = DownloadSourceSelection(
            mode = if (stable) DownloadSelectionMode.Resolved else DownloadSelectionMode.Source,
            sourceId = resource.scriptId,
            provider = resource.sourcePlatform ?: provider,
            sourceRevision = resource.sourceRevision,
            matchedTrackId = resource.matchedTrackId,
            requestedToken = resource.requestedToken,
            resourceIdentity = if (stable) downloadResourceIdentity(resource) else null,
            actualQuality = resource.quality,
            mime = resource.mime,
            bitrate = resource.bitrate,
            estimatedBitrate = resource.estimatedBitrate,
            sampleRate = resource.sampleRate,
            bitDepth = resource.bitDepth,
            channels = resource.channels,
            bytes = resource.bytes.takeIf { it > 0L },
            durationMs = resource.durationMs.takeIf { it > 0L },
            fileId = resource.fileId ?: resource.md5,
        )
        return AutomaticDownloadCandidate(scope, resource.sourcePlatform ?: provider, resource, selection)
    }

    suspend fun resolveResourceForSelection(
        context: Context,
        provider: MusicProvider,
        scope: String,
        track: Track,
        requested: AudioQuality,
        alwaysHighest: Boolean,
        selection: DownloadSourceSelection,
        mediaHttpClient: OkHttpClient = lxMediaClient,
    ): DownloadResource {
        if (track.localUri != null || track.privateCloud) throw DownloadNotAuthorizedException()
        val resolvedTrack = if (scope == OfflineScope.CUSTOM_SOURCE) {
            track
        } else {
            if (PlatformDownloadAuthorization.activeDownloadScope(context, provider) != scope) {
                throw AccountScopeChangedException(scope)
            }
            if (track.playbackProvider == provider) {
                if (selection.matchedTrackId != null && selection.matchedTrackId != track.id) {
                    throw TrackUnavailable("所选官方曲目身份已变化，请重新查询")
                }
                track
            } else {
                val expectedMatch = selection.matchedTrackId?.takeIf(String::isNotBlank)
                if (selection.isExact && expectedMatch == null) throw TrackUnavailable("精确资源缺少同录音身份")
                val directory = readPlatformDirectory(Library(context).preferences)
                val matched = playbackVersions.candidates(track, provider).firstOrNull { it.id == expectedMatch }
                    ?: officialTrackRouting(directory).version(track, provider)
                if (!isSafeOfficialDownloadMatch(track, provider, matched) || expectedMatch != null && matched.id != expectedMatch) {
                    throw TrackUnavailable("所选官方平台的同录音身份已变化，请重新查询")
                }
                matched
            }
        }
        return runInterruptible(Dispatchers.IO) {
            resolveResource(context, provider, scope, resolvedTrack, requested, alwaysHighest, selection, mediaHttpClient)
        }
    }

    fun resolveResource(
        context: Context,
        provider: MusicProvider,
        scope: String,
        track: Track,
        requested: AudioQuality,
        alwaysHighest: Boolean,
        selection: DownloadSourceSelection = DownloadSourceSelection.Automatic,
        mediaHttpClient: OkHttpClient = lxMediaClient,
        probe: Boolean = false,
    ): DownloadResource {
        if (track.localUri != null || track.privateCloud) throw DownloadNotAuthorizedException()
        if (scope != OfflineScope.CUSTOM_SOURCE && !PlatformDownloadAuthorization.isPlatformEnabled(context, provider)) {
            throw TrackUnavailable("该音乐平台已停用，无法下载")
        }
        val customScope = scope == OfflineScope.CUSTOM_SOURCE
        if (selection.sourceId != null && !customScope) {
            throw DownloadNotAuthorizedException("第三方来源不能写入官方账号的离线范围")
        }
        if (!customScope && !isSafeOfficialDownloadMatch(track, provider, track)) {
            throw TrackUnavailable("官方下载必须使用已验证的同平台曲目身份")
        }
        if (!customScope && selection.matchedTrackId != null && selection.matchedTrackId != track.id) {
            throw TrackUnavailable("所选官方曲目身份已变化，请重新查询")
        }
        if (customScope) {
            val sources = LxSource.obtain(context).sources.value
            val customSelection = if (selection.sourceId == null) selection else {
                val source = sources.firstOrNull { it.id == selection.sourceId && it.enabled }
                    ?: throw TrackUnavailable("所选第三方音源已停用或删除")
                normalizeCustomSourceSelection(selection, track.playbackProvider, source.capabilities.keys)
                    ?: throw TrackUnavailable("所选第三方音源不支持已固定的平台")
            }
            val custom = LxSource.obtain(context).downloadAudio(
                track, requested, alwaysHighest, customSelection, mediaHttpClient,
            )
                ?: throw TrackUnavailable("所选第三方来源没有可校验的完整下载资源")
            val (scriptId, audio) = custom
            val actualProvider = audio.sourcePlatform?.let(CustomSourceScript::provider) ?: customSelection.provider ?: provider
            if (!verifyDownloadScope(context, actualProvider, scope, customSelection, actualProvider, scriptId, audio.sourceRevision)) {
                throw TrackUnavailable("所选第三方音源已停用或授权范围已变化")
            }
            return fromOfficialAudio(audio, track, audio.url.scheme + "://" + audio.url.host + "/",
                requested, alwaysHighest, scriptId = scriptId).copy(
                sourcePlatform = actualProvider,
                matchedTrackId = audio.matchedTrackId,
                sourceRevision = audio.sourceRevision,
                requestedToken = audio.requestedToken,
                resourceIdentity = audioResourceIdentity(audio),
            )
        }
        if (!verifyActiveAccount(context, provider, scope)) {
            throw AccountScopeChangedException(scope)
        }
        val authorized = run {
            if (probe && !provider.canProbeAudio()) throw TrackUnavailable("插件未授权音质探测")
            val priority = if (probe) LxRequestPriority.Probe else LxRequestPriority.Download
            val audio = resolvePluginDownload(PlaybackOrigin(track, requestPriority = priority),
                requested, alwaysHighest, selection, QishuiAudioCache.obtain(context.cacheDir), probe)
            val local = if (audio.url.scheme == "file") File(audio.url) else null
            val resource = fromOfficialAudio(audio, track, "", requested, alwaysHighest, local)
            resource.copy(
                sourcePlatform = provider,
                matchedTrackId = track.id,
                requestedToken = audio.requestedQuality?.wire,
                resourceIdentity = audio.contentIdentity?.takeIf { it.isNotBlank() }?.let {
                    Hashing.sha256Hex("${provider.sourceId}|${track.id}|${audio.quality?.wire}|${resource.bytes}|$it")
                } ?: downloadResourceIdentity(resource),
                resourceIdentityStable = resource.resourceIdentityStable || !audio.contentIdentity.isNullOrBlank(),
            )
        }

        if (selection.isExact && selection.resourceIdentity != null &&
            downloadResourceIdentity(authorized) != selection.resourceIdentity) {
            throw TrackUnavailable("所选官方资源身份已变化，请重新查询并选择")
        }

        if (!verifyActiveAccount(context, provider, scope)) {
            throw AccountScopeChangedException(scope)
        }

        authorized.pluginMedia?.checkDownload()
        return authorized
    }

    /** Only materialize the chosen candidate, after both automatic ranking and
     * task admission. A picker probe must never create or leak a staging file. */
    fun withCompleteCache(context: Context, track: Track, authorized: DownloadResource): DownloadResource {
        authorized.pluginMedia?.checkDownload()
        val provider = authorized.sourcePlatform ?: return authorized
        val id = authorized.matchedTrackId ?: return authorized
        if (authorized.localFile != null || authorized.contentIdentity.isNullOrBlank() &&
            !hasStableDownloadResourceIdentity(authorized)) return authorized
        val script = authorized.scriptId
        val account = if (script == null) {
            if (authorized.pluginMedia == null) return authorized
            PlaybackStreams.accountRevision(provider)
        } else {
            val lx = LxSource.obtain(context)
            if (authorized.sourceRevision == null || lx.sourceRevision(script) != authorized.sourceRevision ||
                lx.isIsolated(script)) throw DownloadNotAuthorizedException()
            lx.checkMediaAddress(script, authorized.uri, SourceRequestScope(SourceResumeKind.Download, track.id, script))
            PlaybackAccount(null, "")
        }
        val scope = (if (script == null) officialAudioCacheScope(provider, account)
            else customAudioCacheScope(script, authorized.sourceRevision, provider)) ?: return authorized
        val cache = StreamingAudioCache.obtain(context)
        val match = if (id == track.id || script != null) track else
            playbackVersions.candidates(track, provider).firstOrNull { it.id == id } ?: track
        val (key, cached) = cache.pickerEntries(scope, match, provider, account, script, authorized.sourceRevision, id)
            .firstOrNull { (_, audio) -> PlatformDownloadAuthorization.canReuseCachedAudio(provider, authorized, audio) }
            ?: return authorized
        val store = OfflineStore.obtain(context)
        DownloadSpaceGuard.check(store.rootDir, cached.bytes ?: 0L)
        val staging = store.stagingFile("cache-${java.util.UUID.randomUUID()}")
        val sha256 = cache.exportToFileWithSha256(key, staging)
        if (sha256 == null) {
            staging.delete()
            return authorized
        }
        return authorized.copy(
            uri = staging.toURI(),
            localFile = staging,
            bytes = staging.length(),
            precomputedSha256 = sha256,
        )
    }

    private fun fromOfficialAudio(
        audio: OfficialAudio,
        track: Track,
        referer: String,
        requested: AudioQuality,
        alwaysHighest: Boolean,
        localFile: File? = null,
        scriptId: String? = null,
    ): DownloadResource {
        if (!audio.verified || audio.preview) throw TrackUnavailable("平台未提供可核验的完整授权音频")
        if (track.duration > 0L && audio.durationMs != null && !PlaybackDuration.matches(track.duration, audio.durationMs)) {
            throw TrackUnavailable("音频时长与歌曲信息不符")
        }
        val actual = audio.quality ?: throw TrackUnavailable("无法识别音频音质")
        if (!alwaysHighest && actual.preferenceGroup != requested.preferenceGroup) {
            throw DownloadQualityUnavailable(requested, actual)
        }
        return DownloadResource(
            uri = audio.url,
            bytes = localFile?.length() ?: (audio.bytes ?: 0L),
            md5 = null,
            referer = referer,
            quality = actual,
            bitrate = audio.bitrate,
            estimatedBitrate = audio.estimatedBitrate,
            mime = audio.specification?.mime,
            sampleRate = audio.specification?.sampleRate?.takeIf { it > 0 },
            bitDepth = audio.specification?.bitsPerSample?.takeIf { it > 0 },
            channels = audio.specification?.channels?.takeIf { it > 0 },
            durationMs = audio.durationMs ?: track.duration,
            localFile = localFile,
            fileId = audio.fileId,
            scriptId = scriptId,
            sourcePlatform = audio.sourcePlatform?.let(CustomSourceScript::provider),
            matchedTrackId = audio.matchedTrackId,
            sourceRevision = audio.sourceRevision,
            requestedToken = audio.requestedToken,
            resourceIdentity = audioResourceIdentity(audio),
            resourceIdentityStable = hasStableDownloadResourceIdentity(audio),
            pluginMedia = audio.pluginMedia,
            contentIdentity = audio.contentIdentity,
        )
    }

    /**
     * Validates a staged audio file before committing to [OfflineStore]:
     * checks non-empty exact byte length, decodable audio header/container, duration match,
     * and enforces no silent downgrade if `!alwaysHighest`.
     */
    fun validateStagedAudio(
        file: File,
        track: Track,
        resource: DownloadResource,
        requested: AudioQuality,
        alwaysHighest: Boolean,
        sha256: String = "",
    ): OfflineAudioQualityMeta {
        resource.pluginMedia?.checkDownload()
        if (track.localUri != null || track.privateCloud) throw DownloadNotAuthorizedException()
        if (!file.isFile || file.length() <= 0L) throw InvalidAudioTransfer("下载文件为空")
        if (resource.bytes > 0L && file.length() != resource.bytes) {
            throw InvalidAudioTransfer("下载文件大小与平台声明不一致")
        }
        requireClearDownload(file)
        val probed = OfficialAudioProbe.local(file.toURI(), 0L)
        val header = if (probed?.specification == null || probed.durationMs == null) readHeader(file) else null
        val headerSpec = probed?.specification ?: header?.first
        if (headerSpec == null && probed == null) throw InvalidAudioTransfer("无法识别下载音频编码格式")
        if (headerSpec != null && !headerSpec.hasDecoder()) throw InvalidAudioTransfer("设备不支持解码该音频格式")
        val measured = probed?.durationMs ?: header?.second
        val duration = measured ?: resource.durationMs.takeIf { it > 0L } ?: track.duration
        if (track.duration > 0L && measured != null && !PlaybackDuration.matches(track.duration, measured)) {
            throw InvalidAudioTransfer("下载音频时长校验失败")
        }
        val bitrate = probed?.bitrate ?: resource.bitrate ?: estimatedBitrate(file.length(), duration)
        val actualQuality = probed?.quality ?: headerSpec?.tier(bitrate)
            ?: throw InvalidAudioTransfer("无法核验下载文件的实际音质")
        if (alwaysHighest && resource.quality != null && audioRank(actualQuality.preferenceGroup) <
            audioRank(resource.quality.preferenceGroup)) throw DownloadQualityUnavailable(resource.quality, actualQuality)
        if (!alwaysHighest && actualQuality.preferenceGroup != requested.preferenceGroup) {
            throw DownloadQualityUnavailable(requested, actualQuality)
        }
        return OfflineAudioQualityMeta(
            quality = actualQuality,
            bitrate = bitrate,
            estimatedBitrate = probed?.estimatedBitrate ?: resource.estimatedBitrate,
            mime = headerSpec?.mime ?: resource.mime,
            sampleRate = headerSpec?.sampleRate?.takeIf { it > 0 } ?: resource.sampleRate,
            bitDepth = headerSpec?.bitsPerSample?.takeIf { it > 0 } ?: resource.bitDepth,
            channels = headerSpec?.channels?.takeIf { it > 0 } ?: resource.channels,
            bytes = file.length(),
            durationMs = duration,
            md5 = resource.md5,
            sha256 = sha256,
            sourceId = resource.scriptId,
            sourcePlatform = resource.sourcePlatform,
            matchedTrackId = resource.matchedTrackId,
            sourceRevision = resource.sourceRevision,
            requestedToken = resource.requestedToken,
            resourceIdentity = resource.resourceIdentity,
            fileId = resource.fileId,
            downloadRights = resource.pluginMedia?.downloadRights ?: if (resource.scriptId != null)
                DownloadRights.Export else DownloadRights.Device,
        )
    }

    private fun readHeader(file: File): Pair<AudioSpecification?, Long?>? = runCatching {
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            var read = 0
            while (read < buf.size) {
                val count = input.read(buf, read, buf.size - read)
                if (count < 0) break
                read += count
            }
            val slice = buf.copyOf(read)
            val spec = AudioHeader.specification(slice) ?: QishuiAudio.inspectHeader(slice, file.length())?.specification
            val duration = AudioHeader.duration(slice, file.length())
            spec to duration.milliseconds.takeIf { duration.evidence == AudioHeader.DurationEvidence.Actual }
        }
    }.getOrNull()
}

class AudioDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // Leave the existing request and its partial file intact until normal execution resumes.
        if (!RuntimeSafety.mode.extensions) return@withContext Result.retry()
        val scope = inputData.getString("scope") ?: inputData.getLong("account", 0).takeIf { it > 0 }?.toString()
            ?: return@withContext failure("缺少账号上下文")
        val track = runCatching { Track.fromJson(JSONObject(inputData.getString("track").orEmpty())) }.getOrNull()
            ?: return@withContext failure("歌曲信息无效")
        val requested = AudioQuality.fromWire(inputData.getString("quality"))
        val alwaysHighest = inputData.getBoolean("alwaysHighest", false)
        val replaceExisting = inputData.getBoolean("replaceExisting", false)
        val selection = DownloadSourceSelection.fromJson(runCatching {
            JSONObject(inputData.getString("selection").orEmpty())
        }.getOrNull())
        val taskId = inputData.getString("taskId") ?: DownloadTaskRecord.taskId(scope, track.id)
        val attemptId = inputData.getString("attemptId")?.takeIf(String::isNotBlank)
        val canPromoteForeground = Build.VERSION.SDK_INT < 31 || (
            Build.VERSION.SDK_INT < 34 && (
                DownloadManager.obtainOrNull()?.isAppInForeground
                    ?: runCatching {
                        ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).let {
                            it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
                                it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                        }
                    }.getOrDefault(false)
                )
            )
        val useForeground = inputData.getBoolean("useForeground", Build.VERSION.SDK_INT < 31) && canPromoteForeground

        if (useForeground) {
            publishWorkState("worker.foreground") { setForeground(buildForegroundInfo()) }
        }

        val spec = DownloadRunSpec(
            taskId = taskId,
            attemptId = attemptId,
            scope = scope,
            track = track,
            requestedQuality = requested,
            alwaysHighest = alwaysHighest,
            replaceExisting = replaceExisting,
            selection = selection,
            runAttemptCount = runAttemptCount,
        )
        var lastWorkProgressMs = 0L
        var lastWorkPercent = -1
        val (outcome, message) = DownloadTaskRunner.execute(applicationContext, spec) { percent, received, expected, speed ->
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (lastWorkPercent < 0 || percent >= 95 || (percent != lastWorkPercent && nowMs - lastWorkProgressMs >= 2_000L)) {
                lastWorkProgressMs = nowMs
                lastWorkPercent = percent
                publishWorkState("worker.progress") {
                    setProgress(workDataOf(
                        "percent" to percent,
                        "received" to received,
                        "expected" to expected,
                        "speed" to speed,
                    ))
                }
            }
        }
        when (outcome) {
            DownloadRunOutcome.Succeeded -> Result.success()
            DownloadRunOutcome.RetryableFailure -> Result.retry()
            DownloadRunOutcome.PermanentFailure, DownloadRunOutcome.Suspended -> failure(message ?: "下载失败")
        }
    }

    private suspend fun publishWorkState(event: String, update: suspend () -> Unit) {
        try {
            update()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            CodaLogger.event(LogModule.DOWNLOAD, event, LogLevel.WARN)
        }
    }

    override suspend fun getForegroundInfo(): androidx.work.ForegroundInfo = buildForegroundInfo()

    private fun buildForegroundInfo(): androidx.work.ForegroundInfo {
        val tasks = DownloadManager.obtainOrNull()?.tasks?.value.orEmpty()
        val snapshot = DownloadNotificationFormatter.summarize(tasks)
        val notification = if (snapshot != null) {
            DownloadNotificationManager.buildProgressNotification(applicationContext, snapshot)
        } else {
            DownloadNotificationManager.buildBootstrapNotification(applicationContext)
        }
        return if (android.os.Build.VERSION.SDK_INT >= 29) {
            androidx.work.ForegroundInfo(
                DownloadNotificationManager.NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            androidx.work.ForegroundInfo(DownloadNotificationManager.NOTIFICATION_ID, notification)
        }
    }

    private fun failure(message: String): Result = Result.failure(workDataOf("message" to message))

    companion object {
        const val TAG = "netease-download"
        fun name(account: String, id: String) = "$TAG:$account:$id"
        fun attemptTag(attemptId: String) = "attempt:$attemptId"
    }
}
