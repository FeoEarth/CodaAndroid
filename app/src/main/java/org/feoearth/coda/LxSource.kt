// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

internal data class CustomAudioSource(
    val id: String, val name: String, val importedFrom: String?, val enabled: Boolean,
    val version: String? = null,
    val summary: String = "", val author: String = "", val homepage: String = "",
    val capabilities: Map<String, List<String>> = emptyMap(),
)

internal fun Map<String, List<String>>.lxTokens(platform: String?) =
    CustomSourceScript.scriptKey(platform, keys)?.let(::get).orEmpty()

internal sealed interface SourceLatency {
    data object Measuring : SourceLatency
    data class Ready(val milliseconds: Long) : SourceLatency
    data class Failed(val reason: String) : SourceLatency
}

internal sealed interface SourceStatus {
    data object Idle : SourceStatus
    data object Loading : SourceStatus
    data object Ready : SourceStatus
    data object HttpBlocked : SourceStatus
    data class Failed(val reason: String) : SourceStatus
}

private class LxDeterministicLoadFailure(message: String) : IOException(message)

internal fun <T> captureImportExceptionOrNull(block: () -> T): T? = try {
    block()
} catch (_: Exception) {
    null
}

internal fun reportOpenSessionFailureAndRethrow(
    error: Throwable,
    report: (Exception) -> Unit,
): Nothing {
    report(error as? Exception ?: LxEngineFault(error))
    throw error
}

internal class LxSource private constructor(private val context: Context, private val pool: LxRuntimePool) {
    private val legacy = android.util.AtomicFile(File(context.filesDir, "lx-source.js"))
    private val folder = File(context.filesDir, "audio-sources")
    private val prefs = context.getSharedPreferences("audio-sources", Context.MODE_PRIVATE)
    val access = SourceAccess(prefs)
    val http = SourceHttpTransport(
        grant = { id, url -> access.grant(id).addresses.entry(url) },
        blocked = access::recordBlocked,
        authorizeMedia = { id, uri, downgrade ->
            access.authorize(id, uri, find(id)?.enabled == true, media = true, downgrade = downgrade)
        },
    ) { id, uri -> checkAddress(id, uri) }
    private val gate = Any()
    private val items = MutableStateFlow(read())
    val sources = items.asStateFlow()
    private val calls = mutableMapOf<String, MutableSet<okhttp3.Call>>()
    private val measurements = MutableStateFlow<Map<String, SourceLatency>>(emptyMap())
    val latencies = measurements.asStateFlow()
    private val statusMap = MutableStateFlow<Map<String, SourceStatus>>(emptyMap())
    val statuses = statusMap.asStateFlow()
    private val noticeMap = MutableStateFlow<Map<String, LxUpdateNotice>>(emptyMap())
    val importReports = MutableStateFlow<Map<String, String>>(emptyMap())
    val notices = noticeMap.asStateFlow()
    private val runtimeGate = LxRuntimeGate()
    private val journal = LxAttemptJournal(prefs)
    private val sessions = LxSessionLoader(gate, runtimeGate, journal, access::pendingOrigins, ::publish, { id ->
        statusMap.value = statusMap.value + (id to SourceStatus.HttpBlocked)
    })
    private val measureGeneration = mutableMapOf<String, Int>()
    private val programs = FastLruCache<String, LxProgram>(LxRuntimePool.MAX_RUNTIMES)
    private val deterministicFailures = mutableMapOf<String, String>()
    private val matches = LxCatalogMatches { Library(context).tracks(Library.FAVORITES) }
    private val workers = Executors.newFixedThreadPool(2) { task -> scriptThread(task, "coda-lx-task") }

    init {
        // Keep metadata and offline authorization readable, without migrating or executing scripts.
        if (RuntimeSafety.mode.extensions) recoverSources()
    }

    private fun recoverSources() {
        if (legacy.baseFile.isFile && prefs.getString("items", null) == null) {
            runCatching { install(legacy.readFully(), "LX 自定义音源", null, enabled = true) }
                .onSuccess { legacy.delete() }
        }
        val migrated = items.value.map { source ->
            if (source.author.isNotEmpty() || source.summary.isNotEmpty()) source
            else source.copy(
                summary = headerValue(source.id, "description", 200),
                author = headerValue(source.id, "author", 48),
                homepage = headerValue(source.id, "homepage", 200).ifBlank { source.homepage },
                version = source.version ?: headerValue(source.id, "version", 24).ifBlank { null },
            )
        }
        if (migrated != items.value) save(migrated)
        journal.recover().filter { find(it) != null }.forEach { id ->
            runtimeGate.isolate(id, "上次加载未正常结束，已停止自动加载")
            publish(id)
            LxLog.phase("recover", id, "stopped automatic load after repeated interruptions")
        }
    }

    fun find(id: String): CustomAudioSource? = sources.value.firstOrNull { it.id == id }

    fun sourceRevision(id: String): String? = revisionFor(id, access.grant(id))

    private fun revisionFor(id: String, grant: SourceNetworkGrant): String? {
        val source = find(id) ?: return null
        val script = runCatching { program(id) }.getOrNull() ?: return null
        val grantFingerprint = Hashing.sha256Hex(grant.offlineIdentity().toByteArray())
        val capabilities = source.capabilities.toSortedMap().entries.joinToString("|") { (platform, tokens) ->
            "$platform:${tokens.sorted().joinToString(",")}" }
        val identity = listOf(id, source.enabled.toString(), source.version.orEmpty(), capabilities,
            script.fingerprint, grantFingerprint).joinToString("\u0000")
        return Hashing.sha256Hex(identity.toByteArray())
    }

    fun move(id: String, direction: Int) = synchronized(gate) {
        val list = items.value.toMutableList()
        val from = list.indexOfFirst { it.id == id }
        val to = from + direction
        if (from in list.indices && to in list.indices) {
            val item = list.removeAt(from)
            list.add(to, item)
            save(list, async = true)
        }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        synchronized(gate) {
            save(items.value.map { if (it.id == id) it.copy(enabled = enabled) else it })
            if (!RuntimeSafety.mode.extensions) return
            if (enabled) {
                deterministicFailures.remove(id)
                runtimeGate.clearIsolation(id)
            }
            if (!enabled) {
                LxPlaybackCache.invalidateSource(id)
                measureGeneration[id] = (measureGeneration[id] ?: 0) + 1
                measurements.value = measurements.value - id
                statusMap.value = statusMap.value + (id to SourceStatus.Idle)
                release(id)
            }
        }
        if (enabled) warm(id)
    }

    fun setHttpAllowed(id: String, allowed: Boolean) {
        val retry = synchronized(gate) {
            val source = find(id) ?: return
            if (access.grant(id).allowHttp == allowed && access.grant(id).httpDenied == !allowed) return
            access.setHttpAllowed(id, allowed) { http.cancel(id) }
            val blocked = statusMap.value[id] == SourceStatus.HttpBlocked
            measureGeneration[id] = (measureGeneration[id] ?: 0) + 1
            measurements.value = measurements.value - id
            releaseLocked(id)
            blocked && allowed && source.enabled
        }
        if (retry) warm(id)
    }

    fun updateNetworkAddress(id: String, rule: AddressGrant) {
        val pending = access.updateAddress(id, rule)
        synchronized(gate) { http.cancel(id); cancel(id) }
        LxPlaybackCache.invalidateSource(id)
        applyResume(id, pending)
    }

    fun setDynamicMedia(id: String, allowed: Boolean) {
        if (find(id) == null) return
        access.setDynamicMedia(id, allowed)
        if (!allowed) synchronized(gate) { http.cancel(id); cancel(id) }
        LxPlaybackCache.invalidateSource(id)
    }

    fun allowPublic(id: String, dynamicMedia: Boolean? = null) {
        if (find(id) == null) return
        val pending = access.allowPublic(id, dynamicMedia)
        if (dynamicMedia == false) synchronized(gate) { http.cancel(id); cancel(id) }
        LxPlaybackCache.invalidateSource(id)
        applyResume(id, pending)
    }

    fun useStrict(id: String) {
        if (find(id) == null) return
        val pending = access.useStrict(id)
        synchronized(gate) { http.cancel(id); cancel(id) }
        LxPlaybackCache.invalidateSource(id)
        applyResume(id, pending)
    }

    fun dismissNetworkChoice(id: String) = access.dismissChoice(id)

    fun grantOrigins(id: String, addresses: Collection<String>) {
        if (find(id) == null) return
        val pending = access.grantOrigins(id, addresses)
        LxPlaybackCache.invalidateSource(id)
        applyResume(id, pending)
    }

    fun denyOrigins(id: String, addresses: Collection<String>) {
        if (find(id) == null) return
        access.denyOrigins(id, addresses)
        LxPlaybackCache.invalidateSource(id)
        synchronized(gate) { http.cancel(id); cancel(id) }
    }

    fun revoke(id: String, origin: String) {
        access.revokeOrigin(id, origin)
        LxPlaybackCache.invalidateSource(id)
        synchronized(gate) { http.cancel(id); cancel(id) }
    }

    fun revokeNetwork(id: String) {
        access.revokeNetwork(id)
        release(id)
    }

    fun remove(id: String) = synchronized(gate) {
        if (find(id) == null) return
        LxPlaybackCache.invalidateSource(id)
        release(id)
        save(items.value.filterNot { it.id == id })
        measurements.value = measurements.value - id
        statusMap.value = statusMap.value - id
        noticeMap.value = noticeMap.value - id
        programs.remove(id)
        scriptFile(id).delete()
        access.remove(id)
    }

    fun diagnose(): String = if (RuntimeSafety.mode.extensions) redactSecrets(LxRuntimeProbe.report(pool)) else "完整安全模式已暂停音源脚本"

    fun reload(id: String) {
        synchronized(gate) {
            deterministicFailures.remove(id)
            runtimeGate.clearIsolation(id)
            releaseLocked(id)
            measureGeneration[id] = (measureGeneration[id] ?: 0) + 1
            measurements.value = measurements.value - id
        }
        warm(id)
    }

    fun isIsolated(id: String): Boolean = synchronized(gate) { runtimeGate.isIsolated(id) }

    fun isolationReason(id: String): String? = synchronized(gate) {
        if (runtimeGate.isIsolated(id)) runtimeGate.reason(id) else null
    }

    fun warm() {
        if (!RuntimeSafety.mode.extensions) return
        val ids = synchronized(gate) { items.value.filter(CustomAudioSource::enabled).map(CustomAudioSource::id) }
        ids.take(LxRuntimePool.MAX_RUNTIMES).forEach(::warm)
    }

    // Use the exact content returned by the shared importer. Reopening a URL or a
    // document after classification could fetch different bytes.
    fun importScript(script: String, fileName: String, address: String?): CustomAudioSource {
        val origin = address?.let { lxHttpsUrl(it.trim()).toASCIIString() }
        return install(script.toByteArray(), fileName, origin, enabled = true, downloaded = origin != null)
    }

    fun importUrl(address: String): CustomAudioSource {
        val uri = lxHttpsUrl(address.trim())
        return install(downloadSource(uri), uri.path.substringAfterLast('/').ifBlank { uri.host }, uri.toASCIIString(), enabled = true, downloaded = true)
    }

    fun update(id: String): Boolean {
        val source = find(id) ?: return false
        val address = source.importedFrom ?: throw IOException("此脚本未提供更新地址")
        val bytes = downloadSource(lxHttpsUrl(address))
        if (scriptFile(id).readFully().contentEquals(bytes)) return false
        install(bytes, source.name, address, replacing = id, enabled = source.enabled, downloaded = true)
        return true
    }

    fun exportData(): String = synchronized(gate) {
        JSONObject().put("format", "coda.custom-sources").put("version", 1)
            .put("sources", JSONArray(items.value.map { source ->
                JSONObject().put("name", source.name).put("script", program(source.id).text)
                    .put("sourceURL", source.importedFrom).put("isEnabled", source.enabled)
            })).toString()
    }

    fun importData(text: CharSequence?): Int {
        val data = text?.toString()?.trim()?.takeIf { it.isNotEmpty() && it.length <= 32 * 1024 * 1024 }
            ?: throw IOException("剪贴板里没有可导入的音源")
        val document = captureImportExceptionOrNull { JSONObject(data) }
        if (document?.string("format") == "coda.custom-sources") {
            if (document.optInt("version") != 1) throw IOException("音源导出格式版本暂不支持")
            val rows = document.optJSONArray("sources").objects().take(16)
            val succeeded = rows.count { row ->
                checkAudioRequest()
                captureImportExceptionOrNull {
                    val script = row.string("script") ?: throw IOException("音源无效")
                    val address = row.string("sourceURL")?.let { lxHttpsUrl(it).toASCIIString() }
                    install(script.toByteArray(), row.string("name") ?: "LX 音源", address, enabled = row.optBoolean("isEnabled"))
                } != null
            }
            if (succeeded == 0) throw IOException("没有成功导入任何音源")
            return succeeded
        }
        val links = data.lineSequence().map(String::trim).filter(String::isNotEmpty).take(17).toList()
        if (links.all { it.startsWith("https://", ignoreCase = true) }) {
            if (links.size > 16) throw IOException("每次最多导入 16 个音源链接")
            val succeeded = links.count { url ->
                checkAudioRequest()
                captureImportExceptionOrNull { importUrl(url) } != null
            }
            if (succeeded == 0) throw IOException("音源链接导入失败")
            return succeeded
        }
        if (links.all { it.startsWith("http://", ignoreCase = true) }) throw IOException("音源只支持公网 HTTPS 地址")
        install(data.toByteArray(), "剪贴板音源", null, enabled = true)
        return 1
    }

    fun measure(id: String) {
        val token = synchronized(gate) {
            if (find(id)?.enabled != true) return
            val next = (measureGeneration[id] ?: 0) + 1
            measureGeneration[id] = next
            measurements.value = measurements.value + (id to SourceLatency.Measuring)
            next
        }
        workers.executeTraced {
            val result = try {
                val requestPriority = LxRequestPriorityState(LxRequestPriority.Measure)
                val requestScope = SourceRequestScope(SourceResumeKind.Measure, null, sourceId = id)
                access.scoped(requestScope) {
                val host = openSession(id, requestPriority = requestPriority) ?: throw access.closed(id, find(id)?.enabled == true) ?: IOException(failureReason(id) ?: "音源脚本未加载")
                val capabilities = synchronized(gate) { find(id)?.capabilities.orEmpty() }
                val platforms = CustomSourceScript.latencyPlatforms(capabilities.keys)
                if (platforms.isEmpty()) throw IOException("脚本不支持可匹配的平台")
                var first: Exception? = null
                var measured: SourceLatency? = null
                for (platform in platforms) {
                    if (synchronized(gate) { measureGeneration[id] != token }) return@executeTraced
                    try {
                        val info = LxRequestScheduler.execute(LxRequestPriority.Measure) {
                            latencyInfo(platform)
                        } ?: throw TrackUnavailable("没有找到可测速的歌曲")
                        val quality = CustomSourceScript.selectToken(AudioQuality.Standard, capabilities.lxTokens(platform), exact = false)
                            ?: capabilities.lxTokens(platform).firstOrNull() ?: continue
                        val started = System.nanoTime()
                        val address = host.musicUrl(platform, quality, info, requestPriority)
                        val latencyTrack = CustomSourceScript.latencySeed(platform)
                        val audio = LxRequestScheduler.execute(LxRequestPriority.Measure) {
                            probe(id, lxNetworkUrl(address), latencyTrack, requestScope)
                        }
                            ?: throw IOException("音频服务器没有返回数据")
                        if (CustomSourceScript.isPreview(audio, latencyTrack.duration)) {
                            throw TrackUnavailable("仅提供试听片段")
                        }
                        measured = SourceLatency.Ready(((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1))
                        break
                    } catch (error: LxRequestTimeout) {
                        throw first ?: error
                    } catch (error: LxServiceLimit) {
                        throw error
                    } catch (error: LxServiceUnavailable) {
                        throw error
                    } catch (error: LxQueryCancelled) {
                        throw error
                    } catch (error: java.io.InterruptedIOException) {
                        throw error.asLxInterruption()
                    } catch (error: Exception) {
                        first = first ?: error
                    }
                }
                measured ?: throw (first ?: IOException("脚本不支持可匹配的平台"))
                }
            } catch (error: Exception) {
                if (classifyPlaybackFailure(error) == PlaybackFailureKind.Cancelled || Thread.currentThread().isInterrupted) {
                    synchronized(gate) {
                        if (measureGeneration[id] == token) measurements.value = measurements.value - id
                    }
                    return@executeTraced
                }
                SourceLatency.Failed(playbackFailureMessage(error))
            }
            synchronized(gate) {
                if (measureGeneration[id] == token && find(id)?.enabled == true) {
                    measurements.value = measurements.value + (id to result)
                }
            }
        }
    }

    fun permits(id: String, uri: URI): Boolean = access.permits(id, uri, find(id)?.enabled == true)

    fun permitsMedia(id: String, uri: URI) = access.permits(id, uri, find(id)?.enabled == true, media = true)

    fun checkMediaAddress(id: String, uri: URI, request: SourceRequestScope? = null) {
        access.authorize(id, uri, find(id)?.enabled == true, request ?: access.requestScope.get(), media = true)
    }

    fun declaredTokens(id: String, provider: MusicProvider): List<String> {
        val platform = CustomSourceScript.platform(provider) ?: return emptyList()
        return CustomSourceScript.declaredTokens(find(id)?.capabilities.orEmpty().lxTokens(platform))
    }

    fun checkAddress(id: String, uri: URI, request: SourceRequestScope? = null) {
        access.authorize(id, uri, find(id)?.enabled == true, request ?: access.requestScope.get())
    }

    fun audioResource(
        id: String, track: Track, quality: AudioQuality, exact: Boolean = false, highest: Boolean = false,
        pinnedProvider: MusicProvider? = null, pinnedToken: String? = null,
        allowedProviders: Set<MusicProvider> = emptySet(),
        allowActualQualityMismatch: Boolean = false,
        resourceDiscovery: Boolean = false,
        requestPriority: LxRequestPriority? = null,
        sharedRequestPriority: LxRequestPriorityState? = null,
        rejected: RejectedAudio = RejectedAudio(),
        requiredResourceIdentity: String? = null,
        requestContext: PlaybackRequestContext? = null,
        preferSpatialAudio: Boolean = false,
        mediaHttpClient: OkHttpClient = lxMediaClient,
        candidateTimeoutMs: Long = CUSTOM_AUDIO_CANDIDATE_TIMEOUT_MS,
        verification: AudioVerificationPolicy = AudioVerificationPolicy.Strict,
    ): OfficialAudio? {
        if (!RuntimeSafety.mode.extensions) return null
        val request = SourceRequestScope(
            kind = when (requestPriority) {
                LxRequestPriority.Download -> SourceResumeKind.Download
                LxRequestPriority.Measure -> SourceResumeKind.Measure
                LxRequestPriority.Probe -> SourceResumeKind.Probe
                else -> SourceResumeKind.Playback
            },
            trackId = track.id, sourceId = id, customProvider = pinnedProvider,
            requestedQuality = quality, requestedToken = pinnedToken,
            resourceDiscovery = resourceDiscovery,
            resourceIdentity = requiredResourceIdentity, requestContext = requestContext,
        )
        return access.scoped(request) {
        if (!track.isPublicRecording()) return@scoped null
        val requestScope = request
        val effectivePriority = requestPriority ?: when (requestScope.kind) {
            SourceResumeKind.Playback -> LxRequestPriority.Playback
            SourceResumeKind.Download -> LxRequestPriority.Download
            SourceResumeKind.Probe -> LxRequestPriority.Probe
            SourceResumeKind.Measure -> LxRequestPriority.Measure
            SourceResumeKind.Initialize -> LxRequestPriority.Initialize
        }
        val priorityState = sharedRequestPriority ?: LxRequestPriorityState(effectivePriority)
        val action = if (resourceDiscovery) null else RuntimeAccess.playback(requestContext, effectivePriority)
        val host = openSession(id, requestPriority = priorityState, action = action)
            ?: throw access.closed(id, find(id)?.enabled == true) ?: IOException(failureReason(id) ?: "此自定义音源已停用")
        val source = find(id) ?: return null
        val ordinaryQualityPlayback = requestScope.kind == SourceResumeKind.Playback &&
            !exact && !highest && !resourceDiscovery && !preferSpatialAudio
        val acceptActualQuality = allowActualQualityMismatch || preferSpatialAudio || ordinaryQualityPlayback
        val originalGrant = access.grant(id)
        val revision = revisionFor(id, originalGrant) ?: throw IOException("无法确认音源版本")
        fun checkedRevision(): String {
            val current = access.grant(id)
            val latest = revisionFor(id, current) ?: throw IOException("音源版本或授权已变更")
            if (latest != revision && !(action?.reviewed(id, originalGrant, current) == true &&
                revisionFor(id, originalGrant) == revision)) throw IOException("音源版本或授权已变更")
            return latest
        }
        val authorizationFingerprint = Hashing.sha256Hex(originalGrant.toString().toByteArray())
        if (source.capabilities.isEmpty()) throw IOException(failureReason(id) ?: "脚本没有声明可用的平台")
        val started = System.nanoTime()
        val allowed = allowedProviders.takeIf { it.isNotEmpty() }
        val platforms = CustomSourceScript.platforms(track.playbackProvider, source.capabilities.keys, pinnedProvider)
            .filter { platform -> allowed == null || CustomSourceScript.provider(platform) in allowed }
        val catalogs = platforms.associateWith { LxCatalogTarget(track, requireNotNull(CustomSourceScript.provider(it))) }
        fun verifyMedia(uri: URI, scope: SourceRequestScope): OfficialAudio? = try {
            val audio = LxRequestScheduler.execute(priorityState) { probe(id, uri, track, scope, mediaHttpClient) }
            if (CodaLogger.enabled(LogLevel.ERROR)) {
                val ok = audio != null && !CustomSourceScript.isPreview(audio, track.duration)
                LxTrace.record(id, "verify", if (ok) "ok" else "fail")
            }
            audio
        } catch (error: Exception) {
            LxTrace.failure(id, "verify", error)
            throw error
        }
        if (pinnedToken != null && platforms.none {
                CustomSourceScript.tokenForQuality(pinnedToken, source.capabilities.lxTokens(it)) != null
            }) {
            throw TrackUnavailable("所选自定义音源音质 token 已不可用")
        }
        val tokensFor: (String) -> List<String> = { platform ->
            val declared = source.capabilities.lxTokens(platform)
            when {
                pinnedToken != null -> listOfNotNull(CustomSourceScript.tokenForQuality(pinnedToken, declared))
                resourceDiscovery -> CustomSourceScript.discoveryTokens(declared).take(MAX_CUSTOM_RESOURCE_TOKENS)
                highest || preferSpatialAudio -> CustomSourceScript.tokens(quality, declared, exact = false,
                    highest = highest, preferSpatial = preferSpatialAudio).take(MAX_CUSTOM_RESOURCE_TOKENS)
                else -> CustomSourceScript.tokens(quality, declared, exact)
            }
        }
        // The fast pass is serial and finishes before any strict candidate is submitted.
        // Replay its failures locally so fallback cannot charge for the same lookup twice.
        val failedMatches = mutableMapOf<String, Exception>()
        val failedTiers = mutableMapOf<Pair<String, String>, Exception>()
        val infoFor: (String) -> CustomAudioMatch? = { platform ->
            failedMatches[platform]?.let { throw it }
            val info = try {
                val matchedTrack = matches.find(catalogs.getValue(platform), sourceId = id, sourceRevision = revision,
                    authorizationFingerprint = authorizationFingerprint, requestPriority = priorityState)
                matchedTrack?.let { matched ->
                    CustomSourceScript.musicInfo(matched, platform)?.let { CustomAudioMatch(it, matched.id) }
                }
            } catch (error: Exception) {
                LxTrace.failure(id, "match", error)
                throw error
            }
            LxTrace.record(id, "match", if (info == null) "fail" else "ok")
            info
        }
        // Share only the paid operation. Validation is a separate, subsequent flight (never
        // block all four producers waiting for work submitted to the same executor).
        fun requestAddress(platform: String, token: String, info: JSONObject): URI {
            if (failedTiers.isNotEmpty()) failedTiers[platform to token]?.let { throw it }
            val catalog = catalogs.getValue(platform)
            val provider = catalog.provider
            catalog.checkCurrent()
            val key = "lx-address:" + Hashing.sha256Hex(JSONArray(listOf(
                tierKey(track, id, revision, provider, token, authorizationFingerprint), info.toString(),
            )).toString())
            val scope = requestScope.copy(customProvider = provider, requestedToken = token,
                requestedQuality = CustomSourceScript.qualityOf(token))
            if (rejected != RejectedAudio()) LxPlaybackCache.forget(key)
            val address = LxPlaybackCache.share(key, id, priorityState.current(), priorityState::promote) {
                access.scoped(scope) {
                    catalog.checkCurrent()
                    CodaLogger.event(LogModule.SOURCE, "tier.address.request")
                    val raw = try {
                        RuntimeAccess.scoped(action) { host.musicUrl(platform, token, info, priorityState) }
                    } catch (stale: LxStaleSession) {
                        // Only a pre-dispatch failure is safe to replay.
                        if (revision != sourceRevision(id)) throw stale
                        val replacement = openSession(id, requestPriority = priorityState) ?: throw stale
                        if (revision != sourceRevision(id)) throw stale
                        RuntimeAccess.scoped(action) { replacement.musicUrl(platform, token, info, priorityState) }
                    }
                    val uri = lxNetworkUrl(raw)
                    checkMediaAddress(id, uri, scope)
                    OfficialAudio(uri, CustomSourceScript.qualityOf(token), verification = AudioVerification.Declared,
                        sourceId = id, sourceRevision = revision, sourcePlatform = platform, requestedToken = token)
                }
            }
            catalog.checkCurrent()
            checkMediaAddress(id, address.url, scope)
            return address.url
        }
        val rejectAudio: (OfficialAudio) -> Boolean = { candidate ->
            val tier = candidate.quality?.wire ?: quality.wire
            !rejected.accepts(candidate.copy(
                fileId = candidate.fileId ?: customPlaybackResourceId(candidate.url),
                tierCode = "lx/$id/$tier",
            ))
        }
        /**
         * Ordinary playback may take this source's own declaration when its identity, matched
         * recording, request token and network grant are all known: one address is requested through
         * the same merged hand-off as the strict path and the player confirms the media. Nothing is
         * probed, no other token is scanned and no extra paid request is made; anything unknown,
         * rejected or already disproved falls back to the strict path below.
         */
        fun declaredResource(): OfficialAudio? {
            if (verification != AudioVerificationPolicy.Fast || !ordinaryQualityPlayback ||
                pinnedToken != null || requiredResourceIdentity != null) return null
            for (platform in platforms) {
                // A script can have a proven quality tier while a cross-catalog
                // match is still provisional. Probe that recording before use.
                if (catalogs.getValue(platform).provider != track.playbackProvider) continue
                val token = tokensFor(platform).firstOrNull() ?: continue
                val tier = CustomSourceScript.qualityOf(token) ?: continue
                if (!fastResolutionAllowed(AudioVerificationPolicy.Fast, id, tier, revision, platform)) continue
                val match = try {
                    infoFor(platform)
                } catch (error: LxQueryCancelled) {
                    throw error
                } catch (error: java.util.concurrent.CancellationException) {
                    throw error.asLxInterruption()
                } catch (error: java.io.InterruptedIOException) {
                    throw error.asLxInterruption()
                } catch (error: Exception) {
                    failedMatches[platform] = error
                    LxTrace.failure(id, "declared", error)
                    continue
                } ?: continue
                val audio = try {
                    cachedTier(track, id, revision, requireNotNull(CustomSourceScript.provider(platform)), token)
                        ?.takeIf { it.matchedTrackId == match.matchedTrackId && !rejectAudio(it) }
                        ?: OfficialAudio(
                            url = requestAddress(platform, token, match.info), quality = tier,
                            verification = AudioVerification.Declared, declaredQuality = tier,
                            sourceId = id, sourcePlatform = platform, matchedTrackId = match.matchedTrackId,
                            sourceRevision = revision, requestedToken = token, requestedQuality = tier,
                        )
                } catch (error: LxQueryCancelled) {
                    throw error
                } catch (error: java.util.concurrent.CancellationException) {
                    throw error.asLxInterruption()
                } catch (error: java.io.InterruptedIOException) {
                    throw error.asLxInterruption()
                } catch (error: LxServiceLimit) {
                    throw error
                } catch (error: CustomSourceApprovalRequired) {
                    throw error
                } catch (error: Exception) {
                    failedTiers[platform to token] = error
                    LxTrace.failure(id, "declared", error)
                    continue
                }
                if (rejectAudio(audio)) continue
                LxTrace.record(id, "declared", "ok")
                return audio
            }
            return null
        }
        val resolved = try {
            declaredResource() ?: resolveCustomAudio(
                platforms,
                tokensFor = tokensFor,
                infoFor = infoFor,
                request = ::requestAddress,
                share = { platform, token, matchedTrackId, load ->
                    val provider = requireNotNull(CustomSourceScript.provider(platform))
                    cachedTier(track, id, revision, provider, token)?.takeIf {
                        it.matchedTrackId == matchedTrackId && !rejectAudio(it) &&
                            (requiredResourceIdentity == null || requiredResourceIdentity == audioResourceIdentity(it))
                    } ?: load().let { audio ->
                        audio.copy(sourceId = id, sourceRevision = revision,
                            declaredQuality = audio.declaredQuality ?: CustomSourceScript.qualityOf(token))
                    }
                },
                shareProbe = { platform, _, matchedTrackId, address, load ->
                    val key = CustomMediaValidationIdentity(
                        sourceId = id,
                        sourceRevision = revision,
                        authorizationFingerprint = authorizationFingerprint,
                        requestedTrackId = track.id,
                        requestedProvider = track.playbackProvider,
                        matchedTrackId = matchedTrackId,
                        sourcePlatform = platform,
                        targetDurationMs = track.duration,
                        resourceAddress = address.toASCIIString(),
                    ).cacheKeyMaterial()
                    LxPlaybackCache.share(key, id, priorityState.current(), priorityState::promote) {
                        load() ?: throw IOException("音频服务器没有返回数据")
                    }
                },
                probe = { uri -> verifyMedia(uri, requestScope) },
                probeWithRequestScope = { uri, platform, token ->
                    verifyMedia(uri, requestScope.copy(
                        customProvider = CustomSourceScript.provider(platform),
                        requestedToken = token,
                        requestedQuality = CustomSourceScript.qualityOf(token),
                    ))
                },
                expectedDurationMs = track.duration,
                allowActualQualityMismatch = acceptActualQuality,
                minimumActualQuality = quality.takeUnless { acceptActualQuality },
                preferHighest = highest || resourceDiscovery || preferSpatialAudio,
                preferSpatialAudio = preferSpatialAudio && !resourceDiscovery && pinnedToken == null,
                spatialFallbackQuality = quality.takeUnless { highest || it == AudioQuality.Spatial },
                targetQuality = quality.takeIf { ordinaryQualityPlayback },
                candidateTimeoutMs = candidateTimeoutMs,
                requestPriority = priorityState.current(),
                rejectAudio = rejectAudio,
            )
        } catch (error: LxQueryCancelled) {
            throw error
        } catch (error: java.util.concurrent.CancellationException) {
            throw error.asLxInterruption()
        } catch (error: java.io.InterruptedIOException) {
            throw error.asLxInterruption()
        } catch (error: Exception) {
            if (error !is CustomSourceAccessDenied) checkedRevision()
            throw error
        } ?: return null
        checkedRevision()
        val audio = resolved.copy(fileId = resolved.fileId ?: customPlaybackResourceId(resolved.url))
        val identity = audioResourceIdentity(audio)
        if (requiredResourceIdentity != null && identity != requiredResourceIdentity) {
            throw TrackUnavailable("所选自定义资源目前不可用")
        }
        try {
            checkMediaAddress(id, audio.url, requestScope.copy(
                customProvider = audio.sourcePlatform?.let(CustomSourceScript::provider),
                requestedToken = audio.requestedToken,
                requestedQuality = audio.requestedQuality,
            ))
        } catch (error: LxQueryCancelled) {
            throw error
        } catch (error: java.util.concurrent.CancellationException) {
            throw error.asLxInterruption()
        } catch (error: java.io.InterruptedIOException) {
            throw error.asLxInterruption()
        } catch (error: Exception) {
            checkedRevision()
            throw error
        }
        val liveRevision = checkedRevision()
        resolved.sourcePlatform?.let { catalogs.getValue(it).checkCurrent() }
        audio.copy(
            fileId = audio.fileId ?: identity,
            resourceIdentity = audio.resourceIdentity ?: identity,
            // The diagnostic field stores whole milliseconds. A verified cache hit
            // can complete within the first millisecond, so round up at this boundary.
            responseMs = (System.nanoTime() - started + 999_999L) / 1_000_000L,
            sourceId = audio.sourceId ?: id,
            sourcePlatform = resolved.sourcePlatform,
            matchedTrackId = resolved.matchedTrackId,
            sourceRevision = liveRevision,
            requestedToken = resolved.requestedToken,
            requestedQuality = audio.requestedQuality ?: resolved.requestedQuality,
        ).also { rememberTier(track, it) }
        }
    }

    private fun tierKey(
        track: Track, id: String, revision: String, provider: MusicProvider, token: String,
        grant: String = Hashing.sha256Hex(access.grant(id).toString().toByteArray()),
    ): String = "lx-tier:" + Hashing.sha256Hex(JSONArray(listOf(
        track.id, track.duration, track.title, track.artist, track.playbackProvider?.name,
        id, revision, grant, provider.name, PlaybackStreams.accountRevision(provider).cacheFingerprint(), token,
    )).toString())

    fun cachedTier(track: Track, id: String, revision: String, provider: MusicProvider, token: String): OfficialAudio? =
        LxPlaybackCache.peek(tierKey(track, id, revision, provider, token), id)

    fun rememberTier(track: Track, audio: OfficialAudio) {
        val id = audio.sourceId ?: return
        val revision = audio.sourceRevision ?: return
        val token = audio.requestedToken ?: return
        val provider = audio.sourcePlatform?.let(CustomSourceScript::provider) ?: return
        if (audio.verified && audio.isFullFor(track, requireProof = true) && audio.matchedTrackId != null &&
            revision == sourceRevision(id)) {
            LxPlaybackCache.remember(tierKey(track, id, revision, provider, token), id, audio)
        }
    }

    fun downloadAudio(
        track: Track,
        quality: AudioQuality,
        highest: Boolean,
        selection: DownloadSourceSelection = DownloadSourceSelection.Automatic,
        mediaHttpClient: OkHttpClient = lxMediaClient,
    ): Pair<String, OfficialAudio>? = access.scoped(SourceResumeKind.Download, track.id) {
        val pinnedId = selection.sourceId
        val enabled = sources.value.filter { it.enabled && (pinnedId == null || it.id == pinnedId) }
        if (pinnedId != null && enabled.isEmpty()) throw TrackUnavailable("所选第三方音源已停用或删除")
        val selectedQuality = selection.actualQuality ?: quality
        val exact = selection.mode == DownloadSelectionMode.Exact || selection.mode == DownloadSelectionMode.Resolved
        val automatic = selection.mode == DownloadSelectionMode.Automatic && pinnedId == null
        val sourceOnly = selection.mode == DownloadSelectionMode.Source && pinnedId != null && selection.provider == null
        val provider = if (automatic || sourceOnly) null else selection.provider ?: track.playbackProvider
        var best: Pair<String, OfficialAudio>? = null
        var authorizationFailure: Exception? = null
        var lastFailure: Exception? = null
        for (source in enabled) {
            val currentRevision = sourceRevision(source.id)
            if (currentRevision == null) {
                val error = TrackUnavailable("无法确认第三方音源版本")
                if (pinnedId != null) throw error
                lastFailure = error
                continue
            }
            if (pinnedId != null && selection.sourceRevision != null && selection.sourceRevision != currentRevision) {
                throw TrackUnavailable("所选第三方音源版本已变化，请重新选择资源")
            }
            if (provider != null && CustomSourceScript.scriptKey(CustomSourceScript.platform(provider), source.capabilities.keys) == null) {
                if (pinnedId != null) throw TrackUnavailable("所选第三方音源不再支持该平台")
                continue
            }
            if (exact && selection.requestedToken.isNullOrBlank()) {
                throw TrackUnavailable("所选精确资源缺少原始音质 token")
            }
            try {
                val audio = audioResource(
                    source.id, track, selectedQuality,
                    exact = if (exact) true else !highest,
                    highest = if (exact) false else highest,
                    pinnedProvider = provider,
                    pinnedToken = selection.requestedToken.takeIf { exact },
                    allowedProviders = setOfNotNull(provider),
                    allowActualQualityMismatch = exact || highest,
                    resourceDiscovery = exact,
                    requestPriority = LxRequestPriority.Download,
                    requiredResourceIdentity = selection.resourceIdentity,
                    mediaHttpClient = mediaHttpClient,
                )
                if (audio != null && audio.verified && !audio.preview) {
                    if (selection.matchedTrackId != null && audio.matchedTrackId != selection.matchedTrackId) {
                        throw TrackUnavailable("所选第三方资源匹配到的歌曲已变化")
                    }
                    if (!automatic) return@scoped source.id to audio
                    val current = best?.second
                    val currentRank = current?.quality?.let(AudioQualityPolicy.highest::indexOf)
                        ?.takeIf { it >= 0 } ?: Int.MAX_VALUE
                    val candidateRank = audio.quality?.let(AudioQualityPolicy.highest::indexOf)
                        ?.takeIf { it >= 0 } ?: Int.MAX_VALUE
                    if (current == null || candidateRank < currentRank) best = source.id to audio
                }
                if (pinnedId != null) throw TrackUnavailable("所选第三方资源目前不可用")
            } catch (error: CustomSourceApprovalRequired) {
                if (!automatic) throw error
                if (authorizationFailure == null) authorizationFailure = error else lastFailure = error
            } catch (error: CustomSourceAccessDenied) {
                if (!automatic) throw error
                if (error is SourceHttpBlocked || authorizationFailure == null) authorizationFailure = error
            } catch (error: LxCatalogFailure) {
                if (!automatic) throw error
                if (classifyPlaybackFailure(error) == PlaybackFailureKind.Authorization && authorizationFailure == null)
                    authorizationFailure = error
                else lastFailure = error
            } catch (error: LxServiceLimit) {
                if (!automatic) throw error
                lastFailure = error
            } catch (error: LxServiceUnavailable) {
                if (!automatic) throw error
                lastFailure = error
            } catch (error: LxQueryCancelled) {
                throw error
            } catch (error: LxRequestTimeout) {
                if (!automatic) throw error
                lastFailure = error
            } catch (error: java.io.InterruptedIOException) {
                val cause = error.asLxInterruption()
                if (!automatic || cause is LxQueryCancelled) throw cause
                lastFailure = cause
            } catch (error: Exception) {
                if (pinnedId != null) throw error
                lastFailure = error
            }
        }
        best ?: authorizationFailure?.let { throw it } ?: lastFailure?.let { throw it } ?: null
        }

    private fun failureReason(id: String): String? = (statusMap.value[id] as? SourceStatus.Failed)?.reason

    private fun warm(id: String) {
        if (!RuntimeSafety.mode.extensions) return
        if (synchronized(gate) { runtimeGate.isIsolated(id) }) {
            synchronized(gate) { publish(id) }
            return
        }
        workers.executeTraced {
            try {
                openSession(id)
            } catch (error: Exception) {
                LxLog.failure("load", id, error)
            }
        }
    }

    private fun openSession(
        id: String,
        force: Boolean = false,
        requestPriority: LxRequestPriorityState = LxRequestPriorityState(LxRequestPriority.Initialize),
        action: RuntimeOperation? = null,
    ): LxScriptHost? {
        if (!RuntimeSafety.mode.extensions) return null
        if (Thread.currentThread().isInterrupted || LxRequestCancellation.current()?.isCancelled() == true) throw LxQueryCancelled()
        val flight = synchronized(gate) {
            val source = find(id) ?: return null
            if (access.grant(id).mode == SourceNetworkMode.Unset || !source.enabled && !force) return null
            val program = program(id)
            if (!force) {
                sessions.live(id, program.fingerprint)?.let { return it }
                if (deterministicFailures[id] == program.fingerprint) {
                    publish(id)
                    return null
                }
            }
            sessions.start(id, program.fingerprint, force, requestPriority.current(),
                create = {
                    LxScriptHost(
                        pool,
                        authorize = { checkAddress(id, it) },
                        beginCall = { uri, call -> begin(id, uri, call) },
                        endCall = { end(id, it) },
                        label = id,
                        httpClient = lxScriptClient.newBuilder().addInterceptor(http.interceptor(id)).build(),
                        reviewRead = { operation, request -> access.reviewRead(id, source.name, operation, request) },
                        onBroken = { sessions.invalidated(id, it) },
                    )
                },
                load = { host, owner ->
                    RuntimeAccess.scoped(action) {
                        host.load(program, scriptInfo(source), owner.deadlineNs, owner.priority) { program(id) }
                    }
                },
                commit = { host, loaded -> acceptLoad(id, program, host, loaded) },
            )
        } ?: return null
        return try {
            sessions.awaitShared(flight)
        } catch (error: CustomSourceApprovalRequired) {
            // The producer records its initialization grant. Each waiting request
            // also needs its own authorized resume action (play, download or probe).
            if (access.requestScope.get() != null && error.origin in access.pendingOrigins(id)) {
                checkAddress(id, URI(error.origin))
            }
            throw error
        }
    }

    /** Called only for the still-current generation, under the same lock as replacement. */
    private fun acceptLoad(id: String, program: LxProgram, host: LxScriptHost, loaded: LxLoad): Boolean {
        val current = find(id) ?: throw LxQueryCancelled()
        if (access.grant(id).mode == SourceNetworkMode.Unset || program(id).fingerprint != program.fingerprint) {
            throw LxQueryCancelled()
        }
        host.updateNotice?.let { noticeMap.value = noticeMap.value + (id to it) }
        if (loaded.failure != null) {
            if (!host.awaitingApproval) deterministicFailures[id] = program.fingerprint
            return false
        }
        deterministicFailures.remove(id)
        if (current.capabilities != loaded.capabilities) {
            // Capabilities are derived, unlike the user's script and authorization.
            // A failed cache write must not leave Ready without an installed host.
            val records = items.value.map { if (it.id == id) it.copy(capabilities = loaded.capabilities) else it }
            try {
                save(records, async = true)
            } catch (failure: Exception) {
                items.value = records
                if (CodaLogger.enabled(LogLevel.WARN)) {
                    CodaLogger.event(LogModule.QUICKJS, "init.capabilities.failed", LogLevel.WARN, error = failure)
                }
            }
        }
        return current.enabled
    }

    private fun install(
        bytes: ByteArray, label: String, address: String?, replacing: String? = null,
        enabled: Boolean = true, downloaded: Boolean = false,
    ): CustomAudioSource {
        val script = CustomSourceScript.decode(bytes)
        val fields = CustomSourceScript.header(script)
        val name = CustomSourceScript.clip(fields["name"]?.takeIf { it.isNotEmpty() } ?: label.substringBeforeLast('.'), 48)
            .ifBlank { "未命名音源" }
        val recordId: String
        val previous: ByteArray?
        val previousRecord: CustomAudioSource?
        var grant = SourceNetworkGrant()
        synchronized(gate) {
            val existing = replacing?.let(::find) ?: items.value.firstOrNull { row ->
                if (address != null && row.importedFrom == address) true
                else row.name == name
            }
            if (existing != null && scriptFile(existing.id).baseFile.isFile && scriptFile(existing.id).readFully().contentEquals(bytes)) {
                return existing
            }
            if (existing == null && items.value.size >= 16) throw IOException("最多保存 16 个自定义音源")
            val id = existing?.id ?: UUID.randomUUID().toString()
            // Files and pasted backups can claim any name or sourceURL. Only the verified
            // HTTPS download path establishes continuity when the bytes have changed.
            val sameSource = downloaded && existing != null && sameCustomSource(
                existing.importedFrom, existing.name, address, name, replacing != null,
            )
            grant = access.retain(id, existing?.let { access.grant(it.id) }, sameSource)
            previous = if (existing != null && scriptFile(id).baseFile.isFile) scriptFile(id).readFully() else null
            previousRecord = existing
            val record = CustomAudioSource(
                id, name, address, enabled = enabled,
                version = CustomSourceScript.clip(fields["version"], 24).ifBlank { null },
                summary = CustomSourceScript.clip(fields["description"], 200),
                author = CustomSourceScript.clip(fields["author"], 48),
                homepage = CustomSourceScript.clip(fields["homepage"], 200),
            )
            check(folder.isDirectory || folder.mkdirs())
            runtimeGate.clearIsolation(id)
            releaseLocked(id)
            measurements.value = measurements.value - id
            noticeMap.value = noticeMap.value - id
            programs.remove(id)
            deterministicFailures.remove(id)
            LxPlaybackCache.invalidateSource(id)
            writeScript(id, bytes)
            programs[id] = LxProgram(script)
            val next = if (existing == null) items.value + record else items.value.map { if (it.id == id) record else it }
            save(next)
            recordId = id
        }
        if (grant.mode == SourceNetworkMode.Unset) return find(recordId) ?: throw IOException("音源保存失败")
        try {
            val loaded = openSession(recordId, force = true)
            val deterministicFailure = if (loaded == null && enabled) synchronized(gate) {
                deterministicFailures[recordId] == LxProgram(script).fingerprint
            } else false
            if (deterministicFailure) {
                val failure = synchronized(gate) { runtimeGate.reason(recordId) ?: "脚本加载失败" }
                throw LxDeterministicLoadFailure(failure)
            }
            if (loaded == null && previous != null && previousRecord != null) {
                throw IOException(synchronized(gate) { runtimeGate.reason(recordId) ?: "脚本加载失败" })
            }
            if (loaded != null) synchronized(gate) { importReports.value = importReports.value - recordId }
        } catch (error: Exception) {
            val reason = redactSecrets(error.message ?: "脚本加载失败")
            synchronized(gate) { importReports.value = importReports.value + (recordId to reason) }
            val rejectInstall = error is NotAnLxScript || error is LxDeterministicLoadFailure ||
                (previous != null && previousRecord != null)
            if (rejectInstall) {
                rollbackInstall(recordId, previous, previousRecord)
            }
            if (rejectInstall) throw error
        }
        return find(recordId) ?: throw IOException("音源保存失败")
    }

    private fun rollbackInstall(id: String, previous: ByteArray?, previousRecord: CustomAudioSource?) {
        val restore = synchronized(gate) {
            runtimeGate.clearIsolation(id)
            releaseLocked(id)
            programs.remove(id)
            deterministicFailures.remove(id)
            if (previous != null && previousRecord != null) {
                writeScript(id, previous)
                save(items.value.map { if (it.id == id) previousRecord else it })
                publish(id)
                previousRecord.enabled
            } else {
                save(items.value.filterNot { it.id == id })
                scriptFile(id).delete()
                statusMap.value = statusMap.value - id
                importReports.value = importReports.value - id
                false
            }
        }
        if (restore) warm(id)
    }

    private fun infoFor(track: Track, platform: String): JSONObject? {
        customMusicInfoOrNull(track, platform)?.let { return it }
        val provider = CustomSourceScript.provider(platform) ?: return null
        val matched = matches.find(LxCatalogTarget(track, provider)) ?: return null
        return CustomSourceScript.musicInfo(matched, platform)
    }

    private fun customMusicInfoOrNull(track: Track, platform: String): JSONObject? = CustomSourceScript.musicInfo(track, platform)

    private fun latencyInfo(platform: String): JSONObject? {
        val seed = CustomSourceScript.latencySeed(platform)
        CustomSourceScript.musicInfo(seed, platform)?.let { return it }
        return infoFor(CustomSourceScript.latencySeed("wy"), platform)
    }

    private fun probe(
        id: String,
        url: URI,
        track: Track,
        requestScope: SourceRequestScope,
        mediaHttpClient: OkHttpClient = lxMediaClient,
    ): OfficialAudio? {
        checkMediaAddress(id, url, requestScope)
        val probeClient = playbackMediaHttpClient(
            authorize = { _, next -> checkMediaAddress(id, next, requestScope) },
            baseClient = mediaHttpClient.newBuilder().callTimeout(6, TimeUnit.SECONDS)
                .addNetworkInterceptor { chain ->
                    val call = chain.call()
                    begin(id, lxHttpsUrl(chain.request().url.toString()), call, mediaScope = requestScope)
                    try { chain.proceed(chain.request()) } finally { end(id, call) }
                }.build(),
            fixedContext = PlaybackDataSourceContext("probe", requestScope.copy(sourceId = id)),
            sources = this,
        )
        return OfficialAudioProbe.remote(url, referer = null, track.duration, importedClient = probeClient)
    }

    private fun scriptInfo(source: CustomAudioSource): JSONObject = JSONObject()
        .put("name", source.name)
        .put("description", source.summary)
        .put("version", source.version.orEmpty())
        .put("author", source.author)
        .put("homepage", source.homepage)

    private fun headerValue(id: String, key: String, limit: Int): String = runCatching {
        val file = scriptFile(id).baseFile
        if (!file.isFile) return ""
        val prefix = file.inputStream().use { input ->
            val buffer = ByteArray(16_384)
            val count = input.read(buffer)
            if (count <= 0) ByteArray(0) else buffer.copyOf(count)
        }
        CustomSourceScript.clip(CustomSourceScript.header(runCatching { CustomSourceScript.decode(prefix) }.getOrDefault("")).get(key), limit)
    }.getOrDefault("")

    private fun program(id: String): LxProgram = synchronized(gate) {
        programs.getOrPut(id) { LxProgram(CustomSourceScript.decode(scriptFile(id).readFully())) }
    }

    private fun downloadSource(uri: URI): ByteArray {
        var current = uri
        repeat(5) {
            var redirect: URI? = null
            val address = current
            val bytes = LxRequestScheduler.execute(LxRequestPriority.Initialize) {
                val ticket = LxServiceCooldown.block(address)
                lxScriptClient.newCall(Request.Builder().url(address.toASCIIString())
                    .header("User-Agent", "Mozilla/5.0").build()).execute().use { response ->
                    if (response.code in 300..399) {
                        val location = response.header("Location") ?: throw IOException("音源下载失败（HTTP ${response.code}）")
                        redirect = lxHttpsUrl(address.resolve(location).toString())
                        return@use null
                    }
                    if (response.code == 429 || response.code in 502..504) {
                        LxServiceCooldown.note(address, response.code, response.header("Retry-After"))
                        throw LxServiceCooldown.denied(address, response.code)
                    }
                    if (!response.isSuccessful) throw IOException("音源下载失败（HTTP ${response.code}）")
                    LxServiceCooldown.recover(address, ticket)
                    val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                    if (type == "text/html" || type == "application/xhtml+xml") throw IOException("音源下载返回网页而非脚本")
                    if (type.isNotEmpty() && type !in setOf("text/plain", "application/javascript", "text/javascript", "application/x-javascript", "application/json")) {
                        throw IOException("音源下载响应类型不受支持")
                    }
                    val bodyBytes = response.body?.byteStream()?.use { lxReadLimited(it, CustomSourceScript.MAX_BYTES) }
                        ?: throw IOException("音源为空")
                    val prefix = bodyBytes.copyOf(minOf(bodyBytes.size, 512)).toString(Charsets.UTF_8)
                        .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                    if (prefix.startsWith("<!doctype html", true) || prefix.startsWith("<html", true) ||
                        prefix.startsWith("<head", true) || prefix.startsWith("<body", true)) {
                        throw IOException("音源下载返回明显 HTML 错误页")
                    }
                    bodyBytes
                }
            }
            if (bytes != null) return bytes
            current = redirect ?: throw IOException("音源重定向无效")
        }
        throw IOException("音源重定向次数过多")
    }

    private fun writeScript(id: String, bytes: ByteArray) {
        val file = scriptFile(id)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    private fun release(id: String) = synchronized(gate) { releaseLocked(id) }

    private fun releaseLocked(id: String) {
        LxPlaybackCache.invalidateSource(id)
        sessions.release(id)
        http.cancel(id)
        cancel(id)
        LxLog.phase("release", id, "session")
    }

    private fun publish(id: String) {
        statusMap.value = when (runtimeGate.phase(id)) {
            LxRuntimeGate.Phase.Idle -> statusMap.value - id
            LxRuntimeGate.Phase.Loading -> statusMap.value + (id to SourceStatus.Loading)
            LxRuntimeGate.Phase.Ready -> statusMap.value + (id to SourceStatus.Ready)
            LxRuntimeGate.Phase.Failed -> statusMap.value + (id to SourceStatus.Failed(runtimeGate.reason(id) ?: "脚本加载失败"))
        }
    }

    private fun begin(
        id: String, uri: URI, call: okhttp3.Call, mediaScope: SourceRequestScope? = null,
    ) = synchronized(gate) {
        if (mediaScope == null) checkAddress(id, uri) else checkMediaAddress(id, uri, mediaScope)
        calls.getOrPut(id, ::linkedSetOf).add(call)
    }

    private fun end(id: String, call: okhttp3.Call) = synchronized(gate) { calls[id]?.remove(call) }

    private fun cancel(id: String) {
        calls.remove(id)?.forEach { runCatching { it.cancel() } }
    }

    private fun scriptFile(id: String) = android.util.AtomicFile(File(folder, "$id.js"))

    private fun read(): List<CustomAudioSource> {
        val data = prefs.getString("items", null) ?: return emptyList()
        return runCatching {
            JSONArray(data).objects().mapNotNull { row ->
                val id = row.string("id")?.takeIf { value -> runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false) }
                    ?: return@mapNotNull null
                if (!scriptFile(id).baseFile.isFile) return@mapNotNull null
                fun hosts(key: String) = row.optJSONArray(key)?.let { array ->
                    (0 until array.length()).mapNotNull { index ->
                        runCatching { lxOrigin(lxHttpsUrl(array.optString(index))) }.getOrNull()
                    }.toSet()
                }.orEmpty()
                access.adopt(id, migrateSourceNetwork(row.string("network"), hosts("origins"), hosts("denied")))
                val capabilities = row.optJSONObject("capabilities")?.let { objectValue ->
                    objectValue.keys().asSequence().associateWith { key ->
                        val values = objectValue.optJSONArray(key) ?: JSONArray()
                        (0 until values.length()).mapNotNull { (values.opt(it) as? String).safeDisplayText() }
                    }
                }.orEmpty()
                CustomAudioSource(
                    id, row.displayText("name").orEmpty(), row.string("address"), row.optBoolean("enabled"), row.string("version"),
                    row.displayText("summary").orEmpty(), row.displayText("author").orEmpty(), row.displayText("homepage").orEmpty(), capabilities,
                )
            }.also { access.prune(it.mapTo(mutableSetOf(), CustomAudioSource::id)) }
        }.getOrElse { emptyList() }
    }

    private fun save(records: List<CustomAudioSource>, async: Boolean = false) {
        val entries = JSONArray(records.map { source ->
            JSONObject().put("id", source.id).put("name", source.name).put("address", source.importedFrom)
                .put("version", source.version).put("enabled", source.enabled)
                .put("summary", source.summary).put("author", source.author).put("homepage", source.homepage)
                .put("capabilities", JSONObject().apply {
                    source.capabilities.forEach { (platform, qualities) -> put(platform, JSONArray(qualities)) }
                })
        })
        val edit = prefs.edit().putString("items", entries.toString())
        if (async) edit.apply() else check(edit.commit())
        items.value = records
    }

    private fun applyResume(id: String, pending: List<SourceResume>) {
        if (!RuntimeSafety.mode.extensions) return
        if (find(id)?.enabled != true || access.grant(id).mode == SourceNetworkMode.Unset) return
        if (pending.any { it.kind == SourceResumeKind.Initialize }) synchronized(gate) {
            // The user can approve while the old JS turn is still processing the
            // denial. Do not let the resumed callers join that generation.
            deterministicFailures.remove(id)
            if (runtimeGate.phase(id) == LxRuntimeGate.Phase.Loading) sessions.release(id)
        }
        warm(id)
        if (pending.any { it.kind == SourceResumeKind.Measure }) measure(id)
        pending.filter { it.kind == SourceResumeKind.Playback || it.kind == SourceResumeKind.Download }
            .distinct()
            .forEach(access::publish)
    }

    companion object {
        private var instance: LxSource? = null
        @Synchronized fun obtain(context: Context, runtimes: LxRuntimePool? = null): LxSource {
            val app = context.applicationContext
            instance?.let { previous ->
                // A service can initialize Binder before a host test installs its worker.
                // Do not carry links or authorizations into another Application or pool.
                if (previous.context === app && (runtimes == null || runtimes === previous.pool)) return previous
                previous.workers.shutdownNow()
                previous.sessions.close()
                synchronized(previous.gate) {
                    previous.sources.value.forEach { previous.releaseLocked(it.id) }
                }
                instance = null
            }
            val pool = runtimes ?: LxRuntimePool(connect = LxBinder(app)::connect)
            return LxSource(app, pool).also { instance = it }
        }
        val mediaHttpClient: OkHttpClient get() = lxMediaClient
    }
}

internal fun <T> runPlatformMatchSearch(search: () -> T): T? = try {
    search()
} catch (error: LxCatalogFailure) {
    throw error
} catch (error: PluginFailure) {
    throw error
} catch (error: LxServiceLimit) {
    throw error
} catch (error: LxServiceCoolingDown) {
    throw error
} catch (error: LxServiceUnavailable) {
    throw error
} catch (error: LxRequestTimeout) {
    throw error
} catch (error: LxQueryCancelled) {
    throw error
} catch (error: java.util.concurrent.CancellationException) {
    throw error.asLxInterruption()
} catch (error: java.io.InterruptedIOException) {
    throw error.asLxInterruption()
} catch (_: Exception) {
    null
}

internal object LxPlaybackCache {
    private const val TTL_MS = 30_000L
    private const val CAPACITY = 64
    private data class Ready(val untilMs: Long, val sourceId: String?, val epoch: Long, val audio: OfficialAudio)
    private class PrioritizedProducer(
        @Volatile var rank: Int,
        private val order: Long,
        task: Runnable,
    ) : FutureTask<Unit>(task, Unit), Comparable<Runnable> {
        override fun compareTo(other: Runnable): Int {
            val queued = other as? PrioritizedProducer ?: return 0
            return compareValues(rank, queued.rank).takeIf { it != 0 } ?: compareValues(order, queued.order)
        }
    }
    private data class Pending(
        val future: CompletableFuture<OfficialAudio>, val sourceId: String?, val epoch: Long,
        var priority: LxRequestPriority, val promotePriority: (LxRequestPriority) -> Unit,
        val cancellation: LxRequestCancellation,
        var subscribers: Int = 0, var task: PrioritizedProducer? = null,
    )
    private val gate = Any()
    private val orderSequence = AtomicLong()
    private val producers = ThreadPoolExecutor(
        4,
        4,
        30L,
        TimeUnit.SECONDS,
        PriorityBlockingQueue(),
        { task -> scriptThread(task, "coda-lx-cache") },
    ).apply { allowCoreThreadTimeOut(true) }
    private val ready = object : LinkedHashMap<String, Ready>(CAPACITY, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Ready>?): Boolean = size > CAPACITY
    }
    private val inflight = HashMap<String, Pending>()
    private val epochs = HashMap<String, Long>()
    private var globalEpoch = 0L
    var clockMs: () -> Long = { System.nanoTime() / 1_000_000 }

    fun forget(key: String) { synchronized(gate) { ready.remove(key) } }

    fun peek(key: String, sourceId: String): OfficialAudio? = synchronized(gate) {
        val cached = ready[key] ?: return null
        cached.audio.takeIf { cached.sourceId == sourceId && cached.epoch == currentEpoch(sourceId) &&
            cached.untilMs > clockMs() && reusable(it, key) && it.verified }
    }

    fun remember(key: String, sourceId: String, audio: OfficialAudio) = synchronized(gate) {
        // Re-reading a cached result must not extend an unknown address lifetime.
        if (!audio.verified || !reusable(audio, key)) return@synchronized
        val old = ready[key]
        val now = clockMs()
        val until = if (old != null && old.audio.url == audio.url && old.untilMs > now)
            minOf(old.untilMs, now + ttlFor(audio)) else now + ttlFor(audio)
        ready[key] = Ready(until, sourceId, currentEpoch(sourceId), audio)
    }

    fun share(key: String, load: () -> OfficialAudio): OfficialAudio =
        share(key, null, LxRequestPriority.Playback, {}, load)

    fun share(key: String, sourceId: String?, load: () -> OfficialAudio): OfficialAudio =
        share(key, sourceId, LxRequestPriority.Playback, {}, load)

    fun share(
        key: String,
        sourceId: String?,
        requestPriority: LxRequestPriority,
        promotePriority: (LxRequestPriority) -> Unit,
        load: () -> OfficialAudio,
    ): OfficialAudio {
        val now = clockMs()
        val created: CompletableFuture<OfficialAudio>
        val pending: Pending
        var leader = false
        var pendingPromotion: ((LxRequestPriority) -> Unit)? = null
        synchronized(gate) {
            ready.entries.removeIf { it.value.untilMs <= now || !reusable(it.value.audio, it.key) }
            ready[key]?.let { cached ->
                if (cached.sourceId == sourceId && cached.epoch == currentEpoch(sourceId)) return cached.audio
                ready.remove(key)
            }
            val existing = inflight[key]
            if (existing != null) {
                pending = existing
                pending.subscribers++
                if (requestPriority.rank < pending.priority.rank) {
                    pending.priority = requestPriority
                    pendingPromotion = pending.promotePriority
                    pending.task?.let { queued ->
                        if (!queued.isDone && requestPriority.rank < queued.rank) {
                            val removed = producers.remove(queued)
                            queued.rank = requestPriority.rank
                            if (removed) producers.execute(queued)
                        }
                    }
                }
                created = existing.future
            } else {
                created = CompletableFuture()
                pending = Pending(created, sourceId, currentEpoch(sourceId), requestPriority, promotePriority,
                    LxRequestCancellation(), subscribers = 1)
                inflight[key] = pending
                leader = true
            }
        }
        pendingPromotion?.invoke(requestPriority)
        if (leader) {
            try {
                val traced = tracedTask {
                    try {
                        val audio = LxRequestCancellation.with(pending.cancellation, load)
                        val stillCurrent = synchronized(gate) {
                            val current = inflight[key] === pending && currentEpoch(sourceId) == pending.epoch
                            if (current && reusable(audio, key) &&
                                (audio.sourceId == null || audio.sourceId == sourceId)) {
                                ready[key] = Ready(clockMs() + ttlFor(audio), sourceId, pending.epoch, audio)
                            }
                            if (inflight[key] === pending) inflight.remove(key)
                            current
                        }
                        if (!stillCurrent) throw IOException("音源版本或授权已变更")
                        created.complete(audio)
                    } catch (error: Throwable) {
                        synchronized(gate) { if (inflight[key] === pending) inflight.remove(key) }
                        created.completeExceptionally(error)
                    }
                }
                val task = PrioritizedProducer(pending.priority.rank, orderSequence.getAndIncrement()) { traced() }
                val shouldExecute = synchronized(gate) {
                    if (inflight[key] === pending && pending.subscribers > 0) {
                        task.rank = pending.priority.rank
                        pending.task = task
                        true
                    } else {
                        false
                    }
                }
                if (shouldExecute) {
                    producers.execute(task)
                } else {
                    pending.cancellation.cancel()
                    task.cancel(true)
                }
            } catch (error: Throwable) {
                synchronized(gate) { if (inflight[key] === pending) inflight.remove(key) }
                created.completeExceptionally(error)
            }
        }
        return try { await(created) } finally { release(key, pending) }
    }

    private fun release(key: String, pending: Pending) {
        var task: PrioritizedProducer? = null
        var cancelProducer = false
        synchronized(gate) {
            if (inflight[key] !== pending) return
            pending.subscribers = (pending.subscribers - 1).coerceAtLeast(0)
            if (pending.subscribers == 0 && !pending.future.isDone) {
                inflight.remove(key)
                task = pending.task
                cancelProducer = true
                pending.future.completeExceptionally(LxQueryCancelled())
            }
        }
        if (cancelProducer) {
            pending.cancellation.cancel()
            task?.let {
                it.cancel(true)
                producers.remove(it)
            }
        }
    }

    private fun await(future: CompletableFuture<OfficialAudio>): OfficialAudio = try {
        future.get(TTL_MS, TimeUnit.MILLISECONDS)
    } catch (error: TimeoutException) {
        throw LxRequestTimeout("等待音频地址超时")
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw LxQueryCancelled()
    } catch (error: java.util.concurrent.ExecutionException) {
        val cause = error.cause
        if (cause is Exception) throw cause
        throw IOException("音频地址解析失败", cause)
    }

    private fun reusable(audio: OfficialAudio, key: String): Boolean =
        (audio.verified || key.startsWith("lx-address:") && audio.verification == AudioVerification.Declared) &&
        !audio.preview &&
        audio.expiresAtMs?.let { it > System.currentTimeMillis() } != false &&
        (playbackResourceExpiryMs(audio.url)?.let { it > System.currentTimeMillis() } ?: true)

    private fun ttlFor(audio: OfficialAudio): Long {
        val wallNow = System.currentTimeMillis()
        val expiresAt = listOfNotNull(audio.expiresAtMs, playbackResourceExpiryMs(audio.url)).minOrNull()
        return expiresAt?.let { (it - wallNow).coerceIn(0L, TTL_MS) } ?: TTL_MS
    }

    private fun Long?.orZero(): Long = this ?: 0L

    private fun currentEpoch(sourceId: String?): Long = if (sourceId == null) globalEpoch else epochs[sourceId].orZero()

    internal fun inFlightSubscriberCount(key: String): Int = synchronized(gate) {
        inflight[key]?.subscribers ?: 0
    }

    private fun detachPendingLocked(predicate: (Pending) -> Boolean): List<Pending> {
        val detached = mutableListOf<Pending>()
        val iterator = inflight.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (predicate(entry.value)) {
                detached += entry.value
                iterator.remove()
            }
        }
        return detached
    }

    fun invalidateSource(sourceId: String) {
        val detached = synchronized(gate) {
            epochs[sourceId] = epochs[sourceId].orZero() + 1
            ready.entries.removeIf { it.value.sourceId == sourceId }
            detachPendingLocked { it.sourceId == sourceId }
        }
        detached.forEach {
            it.cancellation.cancel()
            it.future.completeExceptionally(IOException("音源版本或授权已变更"))
            it.task?.cancel(true)
        }
    }

    fun clear() {
        val detached = synchronized(gate) {
            ready.clear()
            globalEpoch++
            epochs.keys.toList().forEach { epochs[it] = epochs[it].orZero() + 1 }
            detachPendingLocked { true }
        }
        detached.forEach {
            it.cancellation.cancel()
            it.future.completeExceptionally(IOException("音频地址缓存已失效"))
            it.task?.cancel(true)
        }
    }
}
