// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class SourceSwitchCursor(val resource: String, val position: Long, val playing: Boolean, val ready: Boolean)

internal class SourceAttachment(val id: String, val load: (position: Long) -> Unit)

internal interface SourceSwitchTransport {
    fun current(): SourceSwitchCursor?
    fun attachment(audio: ResolvedPlayback): SourceAttachment
    fun restore(cursor: SourceSwitchCursor)
    fun finish(playing: Boolean)
}

internal class PlaybackSourceSwitch(
    private val scope: CoroutineScope,
    private val onChange: () -> Unit,
    private val deadlineMs: Long = 16_000,
    private val prepareMs: Long = 5_000,
) {
    private data class Pending(val id: String, val verified: CompletableDeferred<Boolean> = CompletableDeferred())
    private var pending: Pending? = null
    private var requested: Boolean? = null
    private var requestedPosition: Long? = null
    private var cancelledByAccount = false
    private var target: MusicProvider? = null

    fun intent(id: String?): Boolean? = requested.takeIf { id != null && id == pending?.id }

    fun seek(id: String?, position: Long) {
        if (id != null && id == pending?.id && position >= 0) requestedPosition = position
    }

    fun request(id: String?, playing: Boolean): Boolean {
        if (intent(id) == null) return false
        requested = playing
        return true
    }

    fun invalidateAccount(provider: MusicProvider, interrupted: Boolean) {
        if (!active || (!interrupted && target != provider)) return
        cancelledByAccount = interrupted
        job?.cancel()
    }

    fun requestPlayback(play: Boolean) = request(pending?.id, play)
    private var job: Job? = null
    private var owner: String? = null
    private var closed = false
    val active get() = owner != null
    val preparing get() = pending != null
    val pendingResourceId: String? get() = pending?.id
    fun retainedResources() = setOfNotNull(owner, pending?.id)
    fun owns(id: String?) = id != null && (id == owner || id == pending?.id)

    fun currentChanged(id: String?) {
        if (active && !owns(id)) job?.cancel()
    }

    fun prepared(id: String?, complete: Boolean): Boolean {
        val candidate = pending?.takeIf { it.id == id } ?: return false
        candidate.verified.complete(complete)
        return true
    }

    fun close() {
        closed = true
        job?.cancel()
    }

    fun start(
        id: String,
        transport: SourceSwitchTransport,
        find: suspend (RejectedAudio) -> ResolvedPlayback,
        validate: (ResolvedPlayback) -> Unit,
        unchanged: (ResolvedPlayback) -> Boolean,
        attempted: (ResolvedPlayback) -> Boolean,
        retry: Boolean,
        success: (ResolvedPlayback) -> String?,
        done: (String?) -> Unit,
        authority: MusicProvider? = null,
    ) {
        if (active) { done("正在切换播放来源"); return }
        cancelledByAccount = false
        target = authority
        CodaLogger.event(LogModule.PLAYBACK, "source.switch.started")
        owner = id
        onChange()
        val running = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var resume: SourceSwitchCursor? = null
            var applied: String? = null
            var committed = false
            var notice: String? = null
            try {
                val finished = withTimeoutOrNull(deadlineMs) {
                    var rejected = RejectedAudio()
                    repeat(if (retry) 3 else 1) {
                        val resource = find(rejected)
                        validate(resource)
                        val cursor = transport.current()?.takeIf { it.resource == (applied ?: id) }
                            ?: throw CancellationException("The playback item changed")
                        if (resume == null && cursor.ready && unchanged(resource)) {
                            notice = success(resource)
                            return@withTimeoutOrNull true
                        }
                        if (resume == null) {
                            resume = cursor
                            requested = cursor.playing
                        }
                        target = resource.authorityProvider()
                        val attachment = transport.attachment(resource)
                        val waiting = Pending(attachment.id)
                        pending = waiting
                        applied = attachment.id
                        attachment.load(requestedPosition ?: requireNotNull(resume).position)
                        onChange()
                        if (withTimeoutOrNull(prepareMs) { waiting.verified.await() } == true &&
                            transport.current()?.resource == attachment.id && attempted(resource)) {
                            validate(resource)
                            transport.finish(requested ?: requireNotNull(resume).playing)
                            committed = true
                            notice = success(resource)
                            return@withTimeoutOrNull true
                        }
                        val next = rejected.without(resource.audio)
                        if (next == rejected) return@withTimeoutOrNull false
                        rejected = next
                    }
                    false
                }
                when (finished) {
                    true -> CodaLogger.event(LogModule.PLAYBACK, "source.switch.complete")
                    else -> {
                        CodaLogger.event(LogModule.PLAYBACK, if (finished == null) "source.switch.timeout"
                            else "source.switch.rejected", LogLevel.WARN)
                        notice = if (resume == null) "取流超时，请重试" else "切换失败"
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LxLog.failure("switch", null, error)
                notice = playbackFailureMessage(error)
            } finally {
                try {
                    val restore = resume
                    if (!closed && !cancelledByAccount && !committed && restore != null && transport.current()?.resource == applied) {
                        transport.restore(restore.copy(playing = requested ?: restore.playing,
                            position = requestedPosition ?: restore.position))
                        CodaLogger.event(LogModule.PLAYBACK, "source.switch.restore.requested")
                        if (notice == "切换失败") notice = "切换失败，已恢复原音源"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    LxLog.failure("switch", null, error)
                    CodaLogger.event(LogModule.PLAYBACK, "source.switch.restore.failed", LogLevel.WARN)
                    notice = "切换失败，原音源恢复失败"
                } finally {
                    requested = null
                    requestedPosition = null
                    target = null
                    pending = null
                    owner = null
                    if (!closed) onChange()
                    done(notice)
                }
            }
        }
        if (running.isActive) job = running
    }
}
