// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

internal class NotAnLxScript : IOException("不是有效的音源脚本")

internal class LxRequestTimeout(message: String = "音源请求超时") : IOException(message)

internal class LxScriptException(message: String) : IOException(message)

/** A script or the JS engine failed in a way that must not escape into the app process. */
internal class LxEngineFault(cause: Throwable) : IOException(describeEngineFault(cause), cause)

internal fun describeEngineFault(cause: Throwable): String {
    val name = cause.javaClass.simpleName
    val detail = cause.message?.trim().orEmpty()
    val text = if (detail.isEmpty() || detail == name) "脚本运行环境异常：$name" else "脚本运行环境异常：$name: $detail"
    return if (text.length <= 2_000) text else text.take(2_000)
}

/**
 * LX script metadata, quality tokens, and platform order. Capability is decided
 * by executing the script; nothing here matches script text against an API name.
 */
internal object CustomSourceScript {
    const val MAX_BYTES = 5 * 1024 * 1024
    val basicTokens = listOf("128k", "320k", "flac", "flac24bit")
    private val legacy = linkedMapOf(
        "wy" to MusicProvider.Netease, "tx" to MusicProvider.QQ, "kg" to MusicProvider.Kugou,
        "kw" to MusicProvider.Bodian, "mg" to MusicProvider.of("migu"), "qs" to MusicProvider.Qishui,
    )
    private val platformNames = mapOf("wy" to "网易云", "tx" to "QQ 音乐", "kg" to "酷狗",
        "kw" to "酷我", "mg" to "咪咕", "qs" to "汽水")
    const val latencyDurationMs = 326_000L

    fun decode(bytes: ByteArray): String {
        if (bytes.isEmpty()) throw IOException("文件为空")
        if (bytes.size > MAX_BYTES) throw IOException("脚本超过 5 MB")
        val decoded = when {
            bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                strict(bytes, "UTF-8", 3)
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> strict(bytes, "UTF-16LE", 2)
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> strict(bytes, "UTF-16BE", 2)
            else -> strict(bytes, "UTF-8")
                ?: bytes.takeIf { it.size % 2 == 0 && looksUtf16Le(it) }?.let { strict(it, "UTF-16LE") }
                ?: bytes.takeIf { it.size % 2 == 0 && looksUtf16Be(it) }?.let { strict(it, "UTF-16BE") }
                ?: strict(bytes, "GB18030")
        }?.removePrefix("\uFEFF") ?: throw NotAnLxScript()
        if (decoded.isBlank()) throw IOException("文件为空")
        return decoded
    }

    fun header(script: String): Map<String, String> {
        val start = script.indexOf("/*")
        if (start < 0 || script.substring(0, start).isNotBlank()) return emptyMap()
        val end = script.indexOf("*/", start + 2)
        if (end < 0) return emptyMap()
        val fields = linkedMapOf<String, String>()
        script.substring(start + 2, end).lineSequence().forEach { line ->
            val trimmed = line.trim { it == '*' || it == ' ' || it == '\t' || it == '!' }
            if (!trimmed.startsWith('@')) return@forEach
            val body = trimmed.drop(1).trim()
            val split = body.indexOfFirst { it.isWhitespace() }
            val key = if (split < 0) body else body.substring(0, split)
            if (key.isEmpty() || fields.containsKey(key)) return@forEach
            fields[key] = if (split < 0) "" else body.substring(split).trim()
        }
        return fields
    }

    fun clip(value: String?, limit: Int): String = value?.trim()?.take(limit).orEmpty()

    fun detail(version: String, author: String): String? {
        val trimmed = version.trim()
        val versionText = trimmed.ifEmpty { null }?.let { if (it.first() == 'v' || it.first() == 'V') it else "v$it" }
        return listOfNotNull(versionText, author.trim().ifEmpty { null }).joinToString(" · ").ifEmpty { null }
    }

    fun capabilitySummary(capabilities: Map<String, List<String>>): String? {
        val supported = capabilities.filterValues { it.isNotEmpty() }
        val platforms = supported.keys.mapNotNull { platform(provider(it)) }.distinct()
            .sortedBy { legacy.keys.indexOf(it).takeIf { rank -> rank >= 0 } ?: Int.MAX_VALUE }
        if (platforms.isEmpty()) return null
        val title = platforms.joinToString("、", transform = ::platformLabel)
        val best = declaredTokens(supported.values.flatten()).firstOrNull { qualityOf(it) != null }
        return if (best == null) title else "$title · 最高 $best"
    }

    // The stable playback/cache identity is independent of the script's actual registration key.
    fun provider(platform: String): MusicProvider? =
        legacy[platform] ?: platform.takeIf(::validCatalogId)?.let(MusicProvider::of)

    fun platform(provider: MusicProvider?): String? {
        provider ?: return null
        return legacy.entries.firstOrNull { it.value == provider }?.key
            ?: provider.sourceId.takeIf { validCatalogId(it) && it !in legacy }
    }

    fun scriptKey(platform: String?, declared: Set<String>): String? {
        val catalog = platform?.let(::provider) ?: return null
        // Prefer an exact catalog id. Kuwo and Bodian can share the wire dialect, never a cache key.
        if (catalog.sourceId in declared) return catalog.sourceId
        val alias = if (catalog.sourceId == "kuwo") "kw" else platform(catalog)
        return alias?.takeIf(declared::contains)
    }

    fun platformLabel(platform: String): String = platformNames[platform] ?: provider(platform)?.label ?: platform

    fun platformProviders(origin: MusicProvider?): List<MusicProvider> =
        (listOfNotNull(origin) + legacy.values + PluginHub.providers(matching = true)).distinct()

    fun platforms(provider: MusicProvider?, declared: Set<String>, exactProvider: MusicProvider? = null): List<String> {
        val providers = if (exactProvider != null) listOf(exactProvider) else platformProviders(provider)
        return providers.mapNotNull(::platform).filter { scriptKey(it, declared) != null }
    }

    fun latencyPlatforms(declared: Set<String>): List<String> = platforms(null, declared)

    // Prefer native LX spellings but always send the script's original, case-sensitive token.
    private val tierTokens = linkedMapOf(
        AudioQuality.Master to listOf("master", "jymaster"),
        AudioQuality.Spatial to listOf("atmos_plus", "atmos", "sky", "spatial"),
        AudioQuality.Effect to listOf("jyeffect"),
        AudioQuality.HiRes to listOf("flac24bit", "24bit", "hires", "hi-res", "hi_res"),
        AudioQuality.Lossless to listOf("flac", "lossless", "ape"),
        AudioQuality.Extra to listOf("320k", "exhigh", "high"),
        AudioQuality.Higher to listOf("192k", "higher"),
        AudioQuality.Standard to listOf("128k", "standard", "low"),
    )
    private val qualityByToken = tierTokens.flatMap { (quality, tokens) -> tokens.map { it to quality } }.toMap()
    private val tokenRanks = qualityByToken.keys.withIndex().associate { it.value to it.index }

    fun qualityOf(token: String): AudioQuality? = qualityByToken[token.lowercase()]

    /** Explicit rows and saved pins keep every original spelling, including unknown extensions. */
    fun declaredTokens(declared: List<String>): List<String> =
        declared.asSequence().map(String::trim).filter { it.length in 1..128 }.distinct()
            .sortedBy { tokenRanks[it.lowercase()] ?: Int.MAX_VALUE }.toList()

    fun discoveryTokens(declared: List<String>): List<String> = declaredTokens(declared)

    fun qualityTiers(declared: List<String>): List<AudioQuality> =
        declaredTokens(declared).mapNotNull(::qualityOf).distinctBy(AudioQuality::preferenceGroup)

    fun tokenForQuality(token: String, declared: List<String>): String? =
        token.takeIf { it in declaredTokens(declared) }

    fun wantedToken(quality: AudioQuality): String = tierTokens.getValue(quality).first()

    fun selectToken(quality: AudioQuality, declared: List<String>, exact: Boolean): String? =
        tokens(quality, declared, exact).firstOrNull { qualityOf(it) != null }

    /** Automatic requests pay at most once per tier. Effect and spatial mixes are opt-in. */
    fun tokens(
        quality: AudioQuality, declared: List<String>, exact: Boolean, highest: Boolean = false,
        preferSpatial: Boolean = false,
    ): List<String> {
        val usable = declaredTokens(declared)
        val byQuality = mutableMapOf<AudioQuality, String>()
        val unknown = mutableListOf<String>()
        for (token in usable) {
            val tier = qualityOf(token)
            if (tier == null) unknown += token else byQuality.putIfAbsent(tier, token)
        }
        if (exact) return listOfNotNull(byQuality[quality])
        val ladder = listOf(AudioQuality.Master) + AudioQualityPolicy.basic
        val target = when {
            highest -> AudioQuality.Master
            quality == AudioQuality.Effect || quality == AudioQuality.Spatial -> AudioQuality.HiRes
            quality == AudioQuality.Higher && quality !in byQuality -> AudioQuality.Extra
            else -> quality
        }
        val ordinary = ladder.dropWhile { it != target }.mapNotNull(byQuality::get)
            .ifEmpty { listOfNotNull(ladder.asReversed().firstNotNullOfOrNull(byQuality::get)) }
        return buildList {
            if (preferSpatial || quality == AudioQuality.Spatial) byQuality[AudioQuality.Spatial]?.let(::add)
            if (quality == AudioQuality.Effect) byQuality[AudioQuality.Effect]?.let(::add)
            addAll(ordinary)
            addAll(unknown)
        }
    }

    fun musicInfo(track: Track, platform: String) = LxCatalog.musicInfo(track, platform)

    fun latencySeed(platform: String): Track = when (platform) {
        "kw" -> Track("bodian:5886682", "海阔天空", "Beyond", "海阔天空", duration = latencyDurationMs)
        else -> Track("347230", "海阔天空", "Beyond", "海阔天空", duration = latencyDurationMs)
    }

    fun isPreview(audio: OfficialAudio, expectedDurationMs: Long): Boolean {
        if (audio.preview) return true
        val actual = audio.durationMs?.takeIf { it > 0 } ?: return false
        if (audio.durationEvidence != AudioHeader.DurationEvidence.Actual || expectedDurationMs <= 0) return false
        return !PlaybackDuration.matches(expectedDurationMs, actual)
    }

    fun failure(reasons: List<Pair<String, String>>): String =
        reasons.take(3).joinToString("；") { (name, reason) -> "「$name」$reason" }.ifBlank { "没有可播放的完整音频" }

    private fun strict(bytes: ByteArray, charset: String, offset: Int = 0): String? {
        if (!Charset.isSupported(charset) || offset > bytes.size) return null
        val decoder = Charset.forName(charset).newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun looksUtf16Le(bytes: ByteArray): Boolean = nulRatio(bytes, odd = true)

    private fun looksUtf16Be(bytes: ByteArray): Boolean = nulRatio(bytes, odd = false)

    private fun nulRatio(bytes: ByteArray, odd: Boolean): Boolean {
        val sample = minOf(bytes.size, 64)
        if (sample < 8) return false
        var zeros = 0
        var index = if (odd) 1 else 0
        var checked = 0
        while (index < sample) {
            if (bytes[index] == 0.toByte()) zeros++
            checked++
            index += 2
        }
        return checked > 0 && zeros * 2 >= checked
    }
}

internal data class CustomAudioMatch(val info: JSONObject, val matchedTrackId: String)

internal val actualAudioQualityComparator: Comparator<OfficialAudio> =
    compareBy<OfficialAudio> {
        AudioQualityPolicy.highest.indexOf(it.quality).takeIf { rank -> rank >= 0 } ?: Int.MAX_VALUE
    }.thenByDescending { it.bitrate ?: 0 }
        .thenByDescending { it.specification?.sampleRate ?: 0 }
        .thenByDescending { it.specification?.bitsPerSample ?: 0 }
        .thenByDescending { it.specification?.channels ?: 0 }
        .thenBy { it.specification?.mime.orEmpty() }
        .thenBy { it.sourcePlatform.orEmpty() }
        .thenBy { it.matchedTrackId.orEmpty() }
        .thenBy { it.fileId ?: it.url.toASCIIString() }
        .thenBy { it.requestedToken.orEmpty() }

private const val MAX_PARALLEL_CUSTOM_AUDIO_PLAYBACK_CANDIDATES = 2
private const val MAX_PARALLEL_CUSTOM_AUDIO_BACKGROUND_CANDIDATES = 3
private const val CUSTOM_AUDIO_CANDIDATE_QUEUE_SIZE = 128
// Includes one bounded cross-platform match, musicUrl call, and media/range verification.
internal const val CUSTOM_AUDIO_CANDIDATE_TIMEOUT_MS = LxBudget.SOURCE_MS + LxBudget.CALL_MS + 6_000L
internal const val CUSTOM_AUDIO_TARGET_WAIT_MS = 650L

private val customAudioPlaybackDiscoveryExecutor = ThreadPoolExecutor(
    MAX_PARALLEL_CUSTOM_AUDIO_PLAYBACK_CANDIDATES,
    MAX_PARALLEL_CUSTOM_AUDIO_PLAYBACK_CANDIDATES,
    0L,
    TimeUnit.MILLISECONDS,
    ArrayBlockingQueue(CUSTOM_AUDIO_CANDIDATE_QUEUE_SIZE),
    { task -> Thread(task, "coda-playback-audio-discovery").apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy(),
)

private val customAudioBackgroundDiscoveryExecutor = ThreadPoolExecutor(
    MAX_PARALLEL_CUSTOM_AUDIO_BACKGROUND_CANDIDATES,
    MAX_PARALLEL_CUSTOM_AUDIO_BACKGROUND_CANDIDATES,
    0L,
    TimeUnit.MILLISECONDS,
    ArrayBlockingQueue(CUSTOM_AUDIO_CANDIDATE_QUEUE_SIZE),
    { task -> Thread(task, "coda-custom-audio-discovery").apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy(),
)

private val customAudioPlaybackCandidateExecutor = ThreadPoolExecutor(
    MAX_PARALLEL_CUSTOM_AUDIO_PLAYBACK_CANDIDATES,
    MAX_PARALLEL_CUSTOM_AUDIO_PLAYBACK_CANDIDATES,
    0L,
    TimeUnit.MILLISECONDS,
    ArrayBlockingQueue(CUSTOM_AUDIO_CANDIDATE_QUEUE_SIZE),
    { task -> Thread(task, "coda-playback-audio-candidate").apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy(),
)

private val customAudioBackgroundCandidateExecutor = ThreadPoolExecutor(
    MAX_PARALLEL_CUSTOM_AUDIO_BACKGROUND_CANDIDATES,
    MAX_PARALLEL_CUSTOM_AUDIO_BACKGROUND_CANDIDATES,
    0L,
    TimeUnit.MILLISECONDS,
    ArrayBlockingQueue(CUSTOM_AUDIO_CANDIDATE_QUEUE_SIZE),
    { task -> Thread(task, "coda-custom-audio-candidate").apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy(),
)

private fun discoveryExecutorFor(priority: LxRequestPriority): ThreadPoolExecutor =
    if (priority == LxRequestPriority.Playback) customAudioPlaybackDiscoveryExecutor
    else customAudioBackgroundDiscoveryExecutor

private fun candidateExecutorFor(priority: LxRequestPriority): ThreadPoolExecutor =
    if (priority == LxRequestPriority.Playback) customAudioPlaybackCandidateExecutor
    else customAudioBackgroundCandidateExecutor

private data class CustomAudioCandidateRequest(val index: Int, val platform: String, val token: String, val initialStage: Boolean = false)
private data class CustomAudioCandidateOutcome(
    val request: CustomAudioCandidateRequest,
    val audio: OfficialAudio? = null,
    val failure: Exception? = null,
)
private class LxCandidateDispatchStopped : Exception()
private data class CustomAudioDiscoveryOutcome(
    val platformIndex: Int,
    val platform: String,
    val match: CustomAudioMatch? = null,
    val tokens: List<String> = emptyList(),
    val failure: Exception? = null,
)
private data class CustomAudioResolverEvent(
    val discovery: CustomAudioDiscoveryOutcome? = null,
    val candidate: CustomAudioCandidateOutcome? = null,
)
internal fun resolveCustomAudio(
    platforms: List<String>,
    tokensFor: (String) -> List<String>,
    infoFor: (String) -> CustomAudioMatch?,
    request: (platform: String, token: String, info: JSONObject) -> java.net.URI,
    probe: (java.net.URI) -> OfficialAudio?,
    share: (platform: String, token: String, matchedTrackId: String, load: () -> OfficialAudio) -> OfficialAudio =
        { _, _, _, load -> load() },
    shareProbe: (platform: String, token: String, matchedTrackId: String, address: java.net.URI,
        load: () -> OfficialAudio?) -> OfficialAudio? = { _, _, _, _, load -> load() },
    expectedDurationMs: Long = 0,
    allowActualQualityMismatch: Boolean = false,
    minimumActualQuality: AudioQuality? = null,
    supportsDecoder: (AudioSpecification) -> Boolean = AudioSpecification::hasDecoder,
    preferHighest: Boolean = false,
    preferSpatialAudio: Boolean = false,
    spatialFallbackQuality: AudioQuality? = null,
    targetQuality: AudioQuality? = null,
    candidateTimeoutMs: Long = CUSTOM_AUDIO_CANDIDATE_TIMEOUT_MS,
    requestPriority: LxRequestPriority = LxRequestPriority.Probe,
    rejectAudio: (OfficialAudio) -> Boolean = { false },
    probeWithRequestScope: ((java.net.URI, String, String) -> OfficialAudio?)? = null,
): OfficialAudio? {
    val candidateTargetQuality = targetQuality.takeUnless { preferHighest }
    val candidates = resolveCustomAudioCandidates(
        platforms = platforms,
        tokensFor = tokensFor,
        infoFor = infoFor,
        request = request,
        probe = probe,
        probeWithRequestScope = probeWithRequestScope,
        share = share,
        shareProbe = shareProbe,
        expectedDurationMs = expectedDurationMs,
        allowActualQualityMismatch = allowActualQualityMismatch,
        minimumActualQuality = minimumActualQuality,
        supportsDecoder = supportsDecoder,
        rejectAudio = rejectAudio,
        stopAfterFirst = !preferHighest && targetQuality == null,
        targetQuality = candidateTargetQuality,
        stagedTargetQuality = candidateTargetQuality,
        candidateTimeoutMs = candidateTimeoutMs,
        requestPriority = requestPriority,
    )
    if (!preferHighest) {
        if (targetQuality == null) return candidates.firstOrNull()
        return candidates.firstOrNull { targetQuality.fulfilledBy(it.quality) }
            ?: candidates.minWithOrNull(actualAudioQualityComparator)
    }
    val comparator = if (preferSpatialAudio) {
        compareBy<OfficialAudio> { it.quality != AudioQuality.Spatial }
            .thenBy { spatialFallbackQuality?.fulfilledBy(it.quality) == false }
            .then(actualAudioQualityComparator)
    } else actualAudioQualityComparator
    return candidates.minWithOrNull(comparator)
}

/**
 * Resolves every candidate explicitly declared by the script. A request token is
 * retained as a re-resolution mapping, but does not classify or filter the media.
 */
internal fun resolveCustomAudioCandidates(
    platforms: List<String>,
    tokensFor: (String) -> List<String>,
    infoFor: (String) -> CustomAudioMatch?,
    request: (platform: String, token: String, info: JSONObject) -> java.net.URI,
    probe: (java.net.URI) -> OfficialAudio?,
    share: (platform: String, token: String, matchedTrackId: String, load: () -> OfficialAudio) -> OfficialAudio =
        { _, _, _, load -> load() },
    shareProbe: (platform: String, token: String, matchedTrackId: String, address: java.net.URI,
        load: () -> OfficialAudio?) -> OfficialAudio? = { _, _, _, _, load -> load() },
    expectedDurationMs: Long = 0,
    allowActualQualityMismatch: Boolean = true,
    minimumActualQuality: AudioQuality? = null,
    stopAfterFirst: Boolean = false,
    targetQuality: AudioQuality? = null,
    stagedTargetQuality: AudioQuality? = null,
    candidateTimeoutMs: Long = CUSTOM_AUDIO_CANDIDATE_TIMEOUT_MS,
    supportsDecoder: (AudioSpecification) -> Boolean = AudioSpecification::hasDecoder,
    rejectAudio: (OfficialAudio) -> Boolean = { false },
    probeWithRequestScope: ((java.net.URI, String, String) -> OfficialAudio?)? = null,
    parentCancellation: LxRequestCancellation? = LxRequestCancellation.current(),
    requestPriority: LxRequestPriority = LxRequestPriority.Probe,
): List<OfficialAudio> {
    if (platforms.isEmpty()) throw IOException("脚本不支持可匹配的平台")
    val events = LinkedBlockingQueue<CustomAudioResolverEvent>()
    val failures = mutableListOf<CustomAudioCandidateOutcome>()
    val byResource = linkedMapOf<String, Pair<Int, OfficialAudio>>()
    val probedByAddress = ConcurrentHashMap<String, CompletableFuture<OfficialAudio?>>()
    val activeCancellations = CopyOnWriteArrayList<LxRequestCancellation>()
    val detachHooks = CopyOnWriteArrayList<() -> Unit>()
    val activeFutures = CopyOnWriteArrayList<Future<*>>()
    val parentCancelled = AtomicBoolean(false)
    val candidateDispatchStopped = AtomicBoolean(false)
    val requestDispatchGate = Any()
    val tokenOrderByPlatform = ConcurrentHashMap<String, Map<String, Int>>()
    val parentDetach = parentCancellation?.register {
        parentCancelled.set(true)
        activeCancellations.forEach(LxRequestCancellation::cancel)
        activeFutures.forEach { it.cancel(true) }
    } ?: {}
    val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(candidateTimeoutMs.coerceAtLeast(1L))
    val deadlineNanos = System.nanoTime() + timeoutNanos
    var discoveriesRemaining = platforms.size
    var candidatesRemaining = 0
    val stagedPlayback = stagedTargetQuality != null && !stopAfterFirst
    val targetWaitWindowNanos = TimeUnit.MILLISECONDS.toNanos(CUSTOM_AUDIO_TARGET_WAIT_MS)
        .coerceAtMost(timeoutNanos)
    val fallbackDiscoveries = mutableListOf<Pair<CustomAudioDiscoveryOutcome, CustomAudioMatch>>()
    val blockedPlatforms = mutableSetOf<String>()
    var fallbackDispatched = false
    val targetCandidateReady = AtomicBoolean(false)
    var initialCandidatesRemaining = 0
    var targetWaitDeadlineNanos: Long? = null

    fun addFailure(request: CustomAudioCandidateRequest, error: Exception) {
        failures += CustomAudioCandidateOutcome(request, failure = error)
    }

    fun isExplicitCancellation(error: InterruptedIOException): Boolean =
        Thread.currentThread().isInterrupted || error.message.orEmpty().let {
            it.contains("取消") || it.contains("cancel", ignoreCase = true)
        }

    fun orderedMappings(mappings: List<CustomAudioToken>): List<CustomAudioToken> = mappings.distinct().sortedWith(
        compareBy<CustomAudioToken> { platforms.indexOf(it.platform).let { index -> if (index < 0) Int.MAX_VALUE else index } }
            .thenBy { tokenOrderByPlatform[it.platform]?.get(it.token) ?: Int.MAX_VALUE }
            .thenBy(CustomAudioToken::token),
    )

    fun validate(audio: OfficialAudio, token: String) {
        if (CustomSourceScript.isPreview(audio, expectedDurationMs)) throw TrackUnavailable("仅提供试听片段")
        if (!audio.verified) throw TrackUnavailable("音频未通过完整资源校验")
        if (audio.specification?.let(supportsDecoder) == false) throw TrackUnavailable("设备不支持此音频格式")
        val expected = CustomSourceScript.qualityOf(token)
        if (!allowActualQualityMismatch && expected != null && !expected.fulfilledBy(audio.quality)) {
            throw TrackUnavailable("「$token」实际是${audio.quality?.label ?: "未知音质"} ${audio.bitrate ?: 0} bps")
        }
        if (!allowActualQualityMismatch && expected == null && minimumActualQuality != null &&
            !minimumActualQuality.fulfilledBy(audio.quality)) {
            throw TrackUnavailable("「$token」实际是${audio.quality?.label ?: "未知音质"} ${audio.bitrate ?: 0} bps")
        }
    }

    fun cancelOutstanding() {
        activeCancellations.forEach(LxRequestCancellation::cancel)
        activeFutures.forEach { it.cancel(true) }
        detachHooks.forEach { runCatching(it) }
    }

    fun dispatchCandidate(
        discovery: CustomAudioDiscoveryOutcome,
        match: CustomAudioMatch,
        tokenIndex: Int,
        token: String,
        initialStage: Boolean,
    ) {
        if (parentCancelled.get()) throw LxQueryCancelled()
        val candidateRequest = CustomAudioCandidateRequest(
            discovery.platformIndex * 10_000 + tokenIndex,
            discovery.platform,
            token,
            initialStage,
        )
        val localCancellation = LxRequestCancellation()
        val localCancelled = AtomicBoolean(false)
        val detachLocalState = localCancellation.register { localCancelled.set(true) }
        val detachParentForCandidate = parentCancellation?.register {
            localCancelled.set(true)
            localCancellation.cancel()
        } ?: {}
        activeCancellations += localCancellation
        detachHooks += detachParentForCandidate
        candidatesRemaining++
        if (initialStage) initialCandidatesRemaining++
        try {
            val candidateFuture = candidateExecutorFor(requestPriority).submitTraced {
                val result = try {
                    if (parentCancelled.get() || localCancelled.get()) throw LxQueryCancelled()
                    val mapping = CustomAudioToken(discovery.platform, token, match.matchedTrackId)
                val audio = LxRequestCancellation.with(localCancellation) {
                    share(discovery.platform, token, match.matchedTrackId) {
                            if (parentCancelled.get() || localCancelled.get()) throw LxQueryCancelled()
                            synchronized(requestDispatchGate) {
                                if (parentCancelled.get() || localCancelled.get()) throw LxQueryCancelled()
                                if (candidateDispatchStopped.get()) throw LxCandidateDispatchStopped()
                            }
                            val uri = try {
                                request(discovery.platform, token, match.info)
                            } catch (error: LxServiceLimit) {
                                candidateDispatchStopped.set(true)
                                throw error
                            } catch (error: LxQueryCancelled) {
                                candidateDispatchStopped.set(true)
                                throw error
                            } catch (error: CancellationException) {
                                if (classifyPlaybackFailure(error) == PlaybackFailureKind.Cancelled) candidateDispatchStopped.set(true)
                                throw error
                            } catch (error: InterruptedIOException) {
                                if (isExplicitCancellation(error)) candidateDispatchStopped.set(true)
                                throw error
                            }
                            val probeKey = listOf(
                                discovery.platform,
                                match.matchedTrackId,
                                uri.toASCIIString(),
                            ).joinToString("\u0000")
                            val cached = CompletableFuture<OfficialAudio?>()
                            val existing = probedByAddress.putIfAbsent(probeKey, cached)
                            val found = if (existing == null) {
                                try {
                                    val loaded = shareProbe(
                                        discovery.platform,
                                        token,
                                        match.matchedTrackId,
                                        uri,
                                    ) {
                                        if (probeWithRequestScope != null) {
                                            probeWithRequestScope(uri, discovery.platform, token)
                                        } else probe(uri)
                                    }
                                    cached.complete(loaded)
                                    loaded
                                } catch (error: Exception) {
                                    cached.completeExceptionally(error)
                                    throw error
                                }
                            } else {
                                try {
                                    existing.get()
                                } catch (error: ExecutionException) {
                                    when (val cause = error.cause) {
                                        is Exception -> throw cause
                                        is Error -> throw cause
                                        else -> throw IOException("音频验证失败", cause)
                                    }
                                } catch (error: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    throw LxQueryCancelled()
                                }
                            } ?: throw IOException("音频服务器没有返回数据")
                            validate(found, token)
                            val expected = CustomSourceScript.qualityOf(token)
                            found.copy(
                                sourcePlatform = discovery.platform,
                                matchedTrackId = match.matchedTrackId,
                                requestedToken = token,
                                requestedQuality = expected,
                                requestMappings = listOf(mapping),
                            )
                        }
                    }
                    validate(audio, token)
                    val expected = CustomSourceScript.qualityOf(token)
                    val resolved = audio.copy(
                        sourcePlatform = discovery.platform,
                        matchedTrackId = match.matchedTrackId,
                        requestedToken = audio.requestedToken ?: token,
                        requestedQuality = audio.requestedQuality ?: expected,
                        requestMappings = (audio.requestMappings + mapping).distinct(),
                    )
                    if (rejectAudio(resolved)) {
                        throw TrackUnavailable("此音频资源已被播放器拒绝")
                    }
                    if (stagedPlayback && stagedTargetQuality?.fulfilledBy(resolved.quality) == true) {
                        targetCandidateReady.set(true)
                    }
                    CustomAudioCandidateOutcome(candidateRequest, audio = resolved)
                } catch (error: LxCandidateDispatchStopped) {
                    CustomAudioCandidateOutcome(candidateRequest, failure = error)
                } catch (error: LxServiceLimit) {
                    candidateDispatchStopped.set(true)
                    CustomAudioCandidateOutcome(candidateRequest, failure = error)
                } catch (error: LxServiceCoolingDown) {
                    candidateDispatchStopped.set(true)
                    CustomAudioCandidateOutcome(candidateRequest, failure = error)
                } catch (error: LxQueryCancelled) {
                    candidateDispatchStopped.set(true)
                    CustomAudioCandidateOutcome(candidateRequest, failure = error)
                } catch (error: CancellationException) {
                    val failure = error.asLxInterruption()
                    if (failure is LxQueryCancelled) candidateDispatchStopped.set(true)
                    CustomAudioCandidateOutcome(candidateRequest, failure = failure)
                } catch (error: InterruptedIOException) {
                    if (isExplicitCancellation(error)) {
                        candidateDispatchStopped.set(true)
                        CustomAudioCandidateOutcome(candidateRequest, failure = LxQueryCancelled())
                    } else {
                        CustomAudioCandidateOutcome(candidateRequest, failure = error)
                    }
                } catch (error: Exception) {
                    CustomAudioCandidateOutcome(candidateRequest, failure = error)
                } finally {
                    activeCancellations.remove(localCancellation)
                    detachHooks.remove(detachParentForCandidate)
                    detachLocalState()
                    detachParentForCandidate()
                }
                events.offer(CustomAudioResolverEvent(candidate = result))
            }
            activeFutures += candidateFuture
        } catch (error: RejectedExecutionException) {
            candidatesRemaining--
            if (initialStage) initialCandidatesRemaining--
            activeCancellations.remove(localCancellation)
            detachHooks.remove(detachParentForCandidate)
            detachLocalState()
            detachParentForCandidate()
            addFailure(candidateRequest, IOException("音源候选验证队列已满", error))
        }
    }

    fun dispatchFallbacks() {
        if (!stagedPlayback || fallbackDispatched || candidateDispatchStopped.get() || targetCandidateReady.get()) return
        fallbackDispatched = true
        fallbackDiscoveries.forEach { (discovery, match) ->
            if (discovery.platform in blockedPlatforms) return@forEach
            for (tokenIndex in 1 until discovery.tokens.size) {
                dispatchCandidate(
                    discovery,
                    match,
                    tokenIndex,
                    discovery.tokens[tokenIndex],
                    initialStage = false,
                )
            }
        }
    }

    try {
        platforms.forEachIndexed { platformIndex, platform ->
            if (parentCancelled.get()) throw LxQueryCancelled()
            val localCancellation = LxRequestCancellation()
            val detachLocalState = localCancellation.register { }
            val detachParentForDiscovery = parentCancellation?.register { localCancellation.cancel() } ?: {}
            activeCancellations += localCancellation
            detachHooks += detachParentForDiscovery
            val future = try {
                discoveryExecutorFor(requestPriority).submitTraced {
                    val outcome = try {
                        LxRequestCancellation.with(localCancellation) {
                            checkAudioRequest()
                            val match = infoFor(platform)
                            if (match == null) {
                                CustomAudioDiscoveryOutcome(
                                    platformIndex,
                                    platform,
                                    failure = TrackUnavailable("${CustomSourceScript.platformLabel(platform)} 没有找到同一录音"),
                                )
                            } else {
                                val tokens = tokensFor(platform).distinct()
                                CustomAudioDiscoveryOutcome(
                                    platformIndex,
                                    platform,
                                    match,
                                    tokens,
                                    if (tokens.isEmpty()) TrackUnavailable("${CustomSourceScript.platformLabel(platform)} 没有可用音质候选") else null,
                                )
                            }
                        }
                    } catch (error: CustomSourceAccessDenied) {
                        CustomAudioDiscoveryOutcome(platformIndex, platform, failure = error)
                    } catch (error: CancellationException) {
                        CustomAudioDiscoveryOutcome(platformIndex, platform, failure = error.asLxInterruption())
                    } catch (error: LxQueryCancelled) {
                        CustomAudioDiscoveryOutcome(platformIndex, platform, failure = error)
                    } catch (error: InterruptedIOException) {
                        CustomAudioDiscoveryOutcome(platformIndex, platform, failure = error.asLxInterruption())
                    } catch (error: Exception) {
                        CustomAudioDiscoveryOutcome(platformIndex, platform, failure = error)
                    } finally {
                        activeCancellations.remove(localCancellation)
                        detachHooks.remove(detachParentForDiscovery)
                        detachLocalState()
                        detachParentForDiscovery()
                    }
                    events.offer(CustomAudioResolverEvent(discovery = outcome))
                }
            } catch (error: RejectedExecutionException) {
                activeCancellations.remove(localCancellation)
                detachHooks.remove(detachParentForDiscovery)
                detachLocalState()
                detachParentForDiscovery()
                events.offer(CustomAudioResolverEvent(discovery = CustomAudioDiscoveryOutcome(
                    platformIndex, platform, failure = IOException("音源候选发现队列已满", error),
                )))
                null
            }
            if (future != null) activeFutures += future
        }

        fun hasPendingFallbackTokens(): Boolean =
            fallbackDiscoveries.any { (discovery, _) -> discovery.tokens.size > 1 }

        while (discoveriesRemaining > 0 || candidatesRemaining > 0 ||
            (stagedPlayback && !fallbackDispatched && !candidateDispatchStopped.get() &&
                !targetCandidateReady.get() && discoveriesRemaining == 0 &&
                initialCandidatesRemaining == 0 && hasPendingFallbackTokens())
        ) {
            if (stagedPlayback && !fallbackDispatched && !candidateDispatchStopped.get() &&
                !targetCandidateReady.get()
            ) {
                val waitExpired = targetWaitDeadlineNanos?.let { System.nanoTime() >= it } == true
                val initialWaveFinished = discoveriesRemaining == 0 && initialCandidatesRemaining == 0
                if (waitExpired || initialWaveFinished) dispatchFallbacks()
            }
            if (parentCancelled.get()) throw LxQueryCancelled()
            try {
                checkAudioRequest()
            } catch (error: CancellationException) {
                throw LxQueryCancelled(error.message ?: "音质查询已取消")
            } catch (_: InterruptedIOException) {
                throw LxQueryCancelled()
            }
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) {
                if (discoveriesRemaining > 0 || candidatesRemaining > 0) {
                    addFailure(
                        CustomAudioCandidateRequest(Int.MAX_VALUE, "", ""),
                        LxRequestTimeout("自定义音源候选验证超时"),
                    )
                }
                break
            }
            val event = try {
                events.poll(minOf(remainingNanos, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw LxQueryCancelled()
            } ?: continue

            val discovery = event.discovery
            if (discovery != null) {
                discoveriesRemaining--
                val failure = discovery.failure
                if (failure != null) {
                    if (failure is CancellationException) throw LxQueryCancelled(failure.message ?: "音质查询已取消")
                    if (failure is LxQueryCancelled) throw failure
                    addFailure(
                        CustomAudioCandidateRequest(discovery.platformIndex * 10_000, discovery.platform, ""),
                        failure,
                    )
                }
                val match = discovery.match ?: continue
                tokenOrderByPlatform[discovery.platform] = discovery.tokens.withIndex().associate { it.value to it.index }
                if (candidateDispatchStopped.get()) continue
                if (discovery.tokens.isEmpty()) continue
                if (stagedPlayback) {
                    fallbackDiscoveries += discovery to match
                    if (fallbackDispatched) {
                        discovery.tokens.forEachIndexed { tokenIndex, token ->
                            dispatchCandidate(discovery, match, tokenIndex, token, initialStage = false)
                        }
                    } else {
                        dispatchCandidate(discovery, match, 0, discovery.tokens.first(), initialStage = true)
                        if (targetWaitDeadlineNanos == null) {
                            targetWaitDeadlineNanos = minOf(
                                deadlineNanos,
                                System.nanoTime() + targetWaitWindowNanos,
                            )
                        }
                    }
                } else {
                    discovery.tokens.forEachIndexed { tokenIndex, token ->
                        dispatchCandidate(discovery, match, tokenIndex, token, initialStage = false)
                    }
                }
                continue
            }

            val candidate = event.candidate ?: continue
            candidatesRemaining--
            if (candidate.request.initialStage) initialCandidatesRemaining--
            val failure = candidate.failure
            if (failure != null) {
                if (failure is LxCandidateDispatchStopped) continue
                if (failure is CancellationException) throw LxQueryCancelled(failure.message ?: "音质查询已取消")
                if (failure is LxQueryCancelled) throw failure
                if (failure is LxScriptException || failure is CustomSourceApprovalRequired ||
                    failure is PluginFailure && classifyPlaybackFailure(failure) == PlaybackFailureKind.Authorization) {
                    // Don't repeat an authorization prompt or a failed script call. A denied
                    // media address is narrower: another tier may already have permission.
                    blockedPlatforms += candidate.request.platform
                }
                addFailure(candidate.request, failure)
                continue
            }
            val audio = candidate.audio ?: continue
            val key = listOf(
                audio.sourcePlatform.orEmpty(), audio.matchedTrackId.orEmpty(),
                audio.fileId ?: audio.url.toASCIIString(), audio.bytes?.toString().orEmpty(),
                audio.specification?.mime.orEmpty(), audio.specification?.sampleRate?.toString().orEmpty(),
                audio.specification?.bitsPerSample?.toString().orEmpty(), audio.specification?.channels?.toString().orEmpty(),
                audio.bitrate?.toString().orEmpty(), audio.durationMs?.toString().orEmpty(),
                audio.durationEvidence.name,
            ).joinToString("\u0000")
            val previous = byResource[key]
            byResource[key] = if (previous == null) {
                candidate.request.index to audio
            } else {
                val (previousIndex, previousAudio) = previous
                val canonical = if (candidate.request.index < previousIndex) {
                    candidate.request.index to audio
                } else previous
                canonical.first to canonical.second.copy(
                    requestMappings = orderedMappings(previousAudio.requestMappings + audio.requestMappings),
                )
            }
            if (stopAfterFirst || targetQuality?.fulfilledBy(audio.quality) == true) {
                return byResource.values.map { it.second }
            }
        }

        if (parentCancelled.get()) throw LxQueryCancelled()
        if (byResource.isNotEmpty()) {
            return byResource.values.map { it.second }.sortedWith(actualAudioQualityComparator)
        }
        throw selectCustomAudioCandidateFailure(failures)
    } finally {
        parentDetach()
        cancelOutstanding()
    }
}

private fun selectCustomAudioCandidateFailure(failures: List<CustomAudioCandidateOutcome>): Exception {
    if (failures.isEmpty()) return IOException("音源服务器没有返回数据")
    val ordered = failures.sortedBy { it.request.index }.mapNotNull(CustomAudioCandidateOutcome::failure)
    val primary = ordered.firstOrNull { it is SourceHttpBlocked }
        ?: ordered.firstOrNull { it is CustomSourceApprovalRequired }
        ?: ordered.firstOrNull { classifyPlaybackFailure(it) == PlaybackFailureKind.Authorization }
        ?: ordered.firstOrNull { it is LxServiceLimit || it is LxServiceCoolingDown }
        ?: ordered.firstOrNull { classifyPlaybackFailure(it) == PlaybackFailureKind.Timeout }
        ?: ordered.firstOrNull { it !is TrackUnavailable }
        ?: ordered.firstOrNull()
        ?: IOException("音源服务器没有返回数据")
    ordered.filter { it !== primary }.distinct().forEach { error ->
        runCatching { primary.addSuppressed(error) }
    }
    return primary
}
