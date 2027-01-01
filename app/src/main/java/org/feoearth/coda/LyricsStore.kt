// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject
import java.io.IOException

internal enum class LyricStatus { Idle, Loading, Ready, NoLyrics, Instrumental, Failed }

internal data class LyricsState(
    val trackId: String? = null,
    val choice: LyricChoice = LyricChoice(),
    val status: LyricStatus = LyricStatus.Idle,
    val selection: LyricSelection? = null,
    val message: String? = null,
    val recordingId: String? = trackId,
    val revalidateOnReconnect: Boolean = false,
    val sourceChecks: Map<LyricSource, Boolean> = emptyMap(),
) {
    val document get() = selection?.document
    val resolved get() = status !in setOf(LyricStatus.Idle, LyricStatus.Loading)
    fun sourceEnabled(source: LyricSource) = source == LyricSource.Automatic || sourceChecks[source] != false ||
        source == selection?.source || selection?.supplementalSources?.contains(source) == true

    fun checked(check: LyricSourceCheck): LyricsState {
        if (check.cached && check.source in sourceChecks) return this
        return copy(sourceChecks = sourceChecks + (check.source to check.available))
    }

    val sourceStatus get() = when {
        status == LyricStatus.Loading && choice.source == LyricSource.Automatic -> "自动优选中…"
        selection != null -> "当前：$subtitle"
        status == LyricStatus.Loading -> "正在检索歌词"
        else -> message
    }

    val subtitle get() = selection?.let {
        val mode = when {
            choice.recording != null -> "手动匹配"
            choice.source == LyricSource.Automatic -> LyricSource.Automatic.label
            else -> null
        }
        val supplements = (it.supplementalSources - it.source).takeIf { sources -> sources.isNotEmpty() }
            ?.joinToString("、", prefix = "补充 ") { source -> source.label }
        listOfNotNull(it.source.label, it.document.type, mode, it.contributor, supplements,
            "含推算时间".takeIf { _ -> it.document.hasInferredTiming }).joinToString(" · ")
    } ?: choice.source.label
}

internal interface LyricPreferences {
    var resumeHint: LyricResumeHint?
        get() = null
        set(value) = Unit
    var localNetwork: Boolean
    var folder: String?
    fun choice(trackId: String): LyricChoice
    fun save(trackId: String, choice: LyricChoice)
}

internal class AndroidLyricPreferences(
    private val preferences: SharedPreferences,
    private val runtimePreferences: SharedPreferences = preferences,
) : LyricPreferences {
    override var resumeHint: LyricResumeHint?
        get() = LyricResumeHint.decode(
            runtimePreferences.getString("lyric-resume-hint", null)
                ?: preferences.getString("lyric-resume-hint", null),
        )
        set(value) {
            val encoded = value?.encode()
            if (runtimePreferences.getString("lyric-resume-hint", null) != encoded) {
                runtimePreferences.edit().putString("lyric-resume-hint", encoded).apply()
            }
            if (runtimePreferences !== preferences && preferences.contains("lyric-resume-hint")) {
                preferences.edit().remove("lyric-resume-hint").apply()
            }
        }
    override var localNetwork: Boolean
        get() = preferences.getBoolean("lyric-local-online", false)
        set(value) { preferences.edit().putBoolean("lyric-local-online", value).apply() }
    override var folder: String?
        get() = preferences.getString("lyric-sidecar-folder", null)
        set(value) { preferences.edit().putString("lyric-sidecar-folder", value).apply() }

    override fun choice(trackId: String): LyricChoice {
        val source = preferences.getString("lyric-source:$trackId", null)?.let { raw ->
            LyricSource.entries.firstOrNull { it.name == raw }
        } ?: LyricSource.Automatic
        val match = if (source in LyricSource.online) preferences.getString("lyric-match:$trackId", null)
            ?.let { runCatching { Track.fromJson(JSONObject(it)) }.getOrNull() } else null
        return LyricChoice(source, match)
    }

    override fun save(trackId: String, choice: LyricChoice) {
        preferences.edit().putString("lyric-source:$trackId", choice.source.name.takeUnless { choice.source == LyricSource.Automatic })
            .putString("lyric-match:$trackId", choice.recording?.lyricReference()?.toJson()?.toString()).apply()
    }
}

/** A read-only consumer can follow the exact manual choice and progressive result already
 * selected on the phone. The store owns the document and releases it with its scope. */
internal object PlaybackLyricDocuments {
    class Active(val owner: Any, val key: String, val document: LyricDocument?)
    private val latest = MutableStateFlow<Active?>(null)
    val current = latest.asStateFlow()

    fun publish(owner: Any, request: LyricRequest?, state: LyricsState) {
        if (request == null) release(owner)
        else latest.value = Active(owner, request.cacheKey, state.document)
    }

    fun release(owner: Any) {
        latest.update { it?.takeUnless { active -> active.owner === owner } }
    }
}

/** The MediaController's track, not a composable, owns the lyric request lifetime. */
internal class LyricsStore(
    private val scope: CoroutineScope,
    private val resolver: LyricResolver,
    private val preferences: LyricPreferences,
    private val context: Context? = null,
) {
    private val owner = Any().also { token ->
        scope.coroutineContext[Job]?.invokeOnCompletion { PlaybackLyricDocuments.release(token) }
    }
    private var snapshot by mutableStateOf(LyricsState())
    var state: LyricsState
        get() = snapshot
        private set(value) {
            snapshot = value
            PlaybackLyricDocuments.publish(owner, currentRequest, value)
        }
    var localNetwork by mutableStateOf(preferences.localNetwork)
        private set
    var folder by mutableStateOf(preferences.folder)
        private set

    private var recording: LyricRecording? = null
    private val current get() = recording?.queue
    private var resourceId: String? = null
    private var slotId: String? = null
    private var awaitingRecording = false
    private var revalidateWhenReady = false
    val storageId get() = recording?.storageId
    private var currentRequest: LyricRequest? = null
    private var job: Job? = null
    private var revision = 0L

    fun forTrack(track: Track?): LyricsState {
        val value = state
        return if (track?.id == value.trackId && (current == null || track == current)) value
            else LyricsState(trackId = track?.id, recordingId = null)
    }

    fun setTrack(track: Track?) = bind(track, null, PlaybackQualityState())

    /** The controller and service can arrive in either order. Never apply a previous resource's facts. */
    fun bind(
        track: Track?, resource: String?, quality: PlaybackQualityState,
        slot: String? = null, pausedRestore: Boolean = false,
    ): Boolean {
        val changed = resourceId != resource || slotId != slot || state.trackId != track?.id
        val confirmed = track?.let { LyricRecording.from(it, resource, quality) }
        val pending = track != null && confirmed == null && pausedRestore &&
            !(quality.item == resource && quality.switching)
        val next = when {
            track == null -> null
            confirmed != null -> confirmed
            // Loading and late quality updates cannot replace a confirmed or provisional binding.
            !changed && recording != null && resource != null -> return false
            pending -> {
                val hint = if (slot == null) null else preferences.resumeHint?.takeIf { it.matches(slot, track) }
                LyricRecording(track, resume = hint)
            }
            resource == null -> LyricRecording(track)
            else -> null
        }
        val previous = recording
        val promoted = awaitingRecording && confirmed != null
        if (!changed && previous == next && !promoted) return false
        resourceId = resource
        slotId = slot
        awaitingRecording = pending
        recording = next
        if (previous != next || track == null || next == null) {
            revision++
            job?.cancel()
            currentRequest = null
            val keep = previous?.resume != null && previous.binding == next?.binding &&
                (state.selection?.binding == previous.binding || state.choice.source == LyricSource.Imported)
            if (!keep) state = if (track == null) LyricsState() else
                LyricsState(track.id, status = LyricStatus.Loading, recordingId = next?.storageId)
            if (next != null) request(next.queue, refresh = false)
        } else if (confirmed != null) {
            if (promoted && revalidateWhenReady) resumeValidation(confirmed.queue)
            else currentRequest?.let(::rememberConfirmed)
        }
        return true
    }

    private fun resumeValidation(track: Track) {
        currentRequest = null
        request(track, refresh = false)
    }

    private fun rememberConfirmed(request: LyricRequest) {
        val slot = slotId ?: return
        if (!awaitingRecording && resourceId != null) {
            preferences.resumeHint = LyricResumeHint.forRequest(slot, request)
        }
    }

    fun select(track: Track, source: LyricSource, recording: Track? = null) {
        val choice = LyricChoice(source, recording?.lyricReference())
        val target = this.recording?.takeIf { it.queue == track } ?: return
        preferences.save(target.storageId, choice)
        request(target.queue, refresh = source == LyricSource.Imported || state.status == LyricStatus.Failed)
    }

    fun networkReconnected() {
        val needsUpdate = state.revalidateOnReconnect || state.status in setOf(LyricStatus.Failed, LyricStatus.NoLyrics)
        if (needsUpdate && currentRequest?.onlineAllowed == true && job?.isActive != true) {
            current?.let { request(it, refresh = true) }
        }
    }

    fun refresh(track: Track) {
        current?.takeIf { it == track }?.let { request(it, refresh = true) }
    }

    fun changeLocalNetwork(enabled: Boolean) {
        if (localNetwork == enabled) return
        localNetwork = enabled
        preferences.localNetwork = enabled
        val track = current?.takeIf { it.localUri != null } ?: return
        if (preferences.choice(track.id).source == LyricSource.Automatic) request(track, refresh = enabled)
    }

    fun changeFolder(uri: Uri?) {
        val value = uri?.toString()
        val previous = folder
        if (previous == value) return
        folder = value
        preferences.folder = value
        if (previous != null && context != null) {
            SharedTreePermissions.releaseUnused(context, Uri.parse(previous), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        current?.takeIf { it.localUri != null }?.let { request(it, refresh = true) }
    }

    suspend fun search(track: Track, source: LyricSource, query: String): List<LyricHit> {
        if (source !in LyricSource.online || query.isBlank()) return emptyList()
        val target = recording?.takeIf { it.queue == track } ?: return emptyList()
        val hits = resolver.manualSearch(target.actual, source, query)
        return hits.takeIf { recording?.binding == target.binding }.orEmpty()
    }

    private fun request(track: Track, refresh: Boolean) {
        val target = recording ?: return
        val choice = preferences.choice(target.storageId)
        val next = LyricRequest(track, choice, localNetwork && track.localUri != null, folder.takeIf { track.localUri != null },
            target, pausedRestore = awaitingRecording)
        if (!refresh && currentRequest?.cacheKey == next.cacheKey && currentRequest?.onlineAllowed == next.onlineAllowed) return
        val expected = ++revision
        job?.cancel()
        currentRequest = next
        revalidateWhenReady = false
        rememberConfirmed(next)
        // A retry may reuse its previous document. A new source or manual
        // recording must not present another choice's lyrics as its own.
        state = LyricsState(track.id, choice, LyricStatus.Loading,
            state.selection.takeIf { state.recordingId == target.storageId && state.choice == choice },
            recordingId = target.storageId,
            sourceChecks = when {
                state.recordingId != target.storageId || refresh && choice.source == LyricSource.Automatic -> emptyMap()
                refresh || choice.recording != null -> state.sourceChecks - choice.source
                else -> state.sourceChecks
            })
        job = scope.launch {
            var remainingRetries = if (next.onlineAllowed) 1 else 0
            var result: LyricResolution
            var force = refresh
            do {
                result = try {
                    resolver.observe(next, force, { check ->
                        // Menu-only changes must not restart Bluetooth document observers.
                        if (expected == revision) snapshot = state.checked(check)
                    }) { interim ->
                        if (expected == revision) state = state.copy(selection = interim)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val kind = LyricFailure.from(error)
                    lyricEvent(choice.source, "load.${kind.name.lowercase()}", level = LogLevel.WARN)
                    LyricResolution(failed = true, failure = kind)
                }
                currentCoroutineContext().ensureActive()
                if (expected != revision) return@launch
                if (!result.failed || result.failure != LyricFailure.Network || result.selection != null || remainingRetries == 0) break
                remainingRetries--
                force = true
                delay(2_000)
            } while (true)
            revalidateWhenReady = result.revalidateWhenReady
            if (revalidateWhenReady && next.pausedRestore && !awaitingRecording) {
                resumeValidation(track)
                return@launch
            }
            val actual = result.selection ?: state.selection
            val status = when {
                result.failed -> LyricStatus.Failed
                result.selection == null -> LyricStatus.NoLyrics
                actual?.document?.instrumental == true -> LyricStatus.Instrumental
                else -> LyricStatus.Ready
            }
            val message = when {
                result.failed -> result.failure?.label ?: "歌词加载失败"
                result.selection == null && choice.source != LyricSource.Automatic -> "${choice.source.label}未找到匹配的歌词"
                else -> null
            }
            val checks = if (actual == null) state.sourceChecks else
                state.sourceChecks + (actual.supplementalSources + actual.source).associateWith { true }
            state = state.copy(status = status, selection = actual, message = message, sourceChecks = checks,
                revalidateOnReconnect = result.revalidateOnReconnect)
        }
    }
}

internal class LyricFileActions(
    private val scope: CoroutineScope,
    private val files: LocalLyrics,
    private val cache: LyricCache,
    private val store: LyricsStore,
) {
    suspend fun hasImport(track: Track): Boolean {
        val id = store.forTrack(track).recordingId ?: return false
        return runInterruptible(Dispatchers.IO) { cache.imported(id) != null }
    }

    fun import(track: Track, uri: Uri?, report: (String) -> Unit) {
        if (uri == null) return
        val id = store.forTrack(track).recordingId ?: return
        scope.launch {
            try {
                runInterruptible(Dispatchers.IO) {
                    runCatching { files.grantRead(uri) }
                    val document = files.readFile(uri, track.duration)
                    if (!document.hasContent) throw IOException("文件中没有可读取的歌词")
                    cache.keepImport(id, document)
                }
                if (store.storageId == id) store.select(track, LyricSource.Imported)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                report("无法导入歌词，请检查文件格式和读取权限")
            }
        }
    }

    fun authorize(uri: Uri?, report: (String) -> Unit) {
        if (uri == null) return
        scope.launch {
            try {
                runInterruptible(Dispatchers.IO) { files.grantRead(uri) }
                store.changeFolder(uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                report("无法保存歌词目录的读取权限")
            }
        }
    }
}

internal class LyricConnectivity(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private var observer: ConnectivityManager.NetworkCallback? = null

    fun connected() = manager == null || runCatching { manager.activeNetwork != null }.getOrDefault(true)

    fun observe(scope: CoroutineScope, store: LyricsStore) {
        if (observer != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch { store.networkReconnected() }
            }
        }
        if (manager != null && runCatching { manager.observeNetworkChanges(callback) }.isSuccess) observer = callback
    }

    fun close() {
        observer?.let { callback -> runCatching { manager?.unregisterNetworkCallback(callback) } }
        observer = null
    }
}
