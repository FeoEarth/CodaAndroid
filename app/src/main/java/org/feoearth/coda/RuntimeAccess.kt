// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal enum class AccessChoice { Once, Always, Deny, Dismiss }

internal class AccessPrompt(val owner: String, val name: String, val origin: String, val post: Boolean) {
    val result = CompletableFuture<AccessChoice>()
    val claimed = java.util.concurrent.atomic.AtomicBoolean()
    var waiting = 0
}

/** Only the visible activity can host requests. A worker leaving on cancellation or deadline
 * releases its own subscription. No paths, headers, query parameters or JS callbacks enter UI state. */
internal class AccessPrompts {
    private val queue = mutableListOf<AccessPrompt>()
    private val state = MutableStateFlow<AccessPrompt?>(null)
    val current = state.asStateFlow()
    private var visible = false

    @Synchronized fun foreground(active: Boolean) {
        visible = active
        if (!active) {
            queue.forEach { it.result.complete(AccessChoice.Dismiss) }
            queue.clear()
            state.value = null
        }
    }

    @Synchronized fun answer(prompt: AccessPrompt, choice: AccessChoice) {
        if (queue.firstOrNull() !== prompt) return
        prompt.result.complete(choice)
        queue.removeAt(0)
        state.value = queue.firstOrNull()
    }

    fun ask(attempts: MutableMap<String, AccessPrompt>, owner: String, name: String, origin: String, post: Boolean): AccessChoice {
        val prompt = synchronized(this) {
            if (!visible) return AccessChoice.Dismiss
            val request = attempts[owner] ?: queue.find { it.owner == owner } ?: run {
                if (queue.size >= 4) return AccessChoice.Dismiss
                val label = name.filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
                AccessPrompt(owner, label.take(80), origin, post).also {
                    queue.add(it)
                    state.value = queue.first()
                }
            }
            if (request.origin != origin || request.post != post) return AccessChoice.Dismiss
            attempts[owner] = request
            request.waiting++
            request
        }
        return try {
            val decision = prompt.result.get(18, TimeUnit.SECONDS)
            if (post && decision == AccessChoice.Once && !prompt.claimed.compareAndSet(false, true))
                AccessChoice.Dismiss else decision
        } catch (_: TimeoutException) {
            AccessChoice.Dismiss
        } finally {
            synchronized(this) {
                if (--prompt.waiting == 0 && queue.remove(prompt)) {
                    prompt.result.complete(AccessChoice.Dismiss)
                    state.value = queue.firstOrNull()
                }
            }
        }
    }
}

/** One explicit search, sign-in or playback selection, shared across concurrent host jobs.
 * Limit each owner to one origin per action. An approval never re-invokes a JS method. */
internal class RuntimeOperation(private val prompts: AccessPrompts = RuntimeAccess.prompts) {
    private val attempts = mutableMapOf<String, AccessPrompt>()
    private val expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    @Volatile private var cancelled = false

    fun cancel() { cancelled = true }
    fun active() = !cancelled && System.nanoTime() < expires

    // A permanent LX origin changes the offline identity. Only accept the exact transition
    // performed by this request, never a concurrent edit, replacement or revocation.
    private val changes = mutableMapOf<String, Pair<SourceNetworkGrant, SourceNetworkGrant>>()
    @Synchronized fun remember(id: String, before: SourceNetworkGrant, after: SourceNetworkGrant) {
        changes[id] = before to after
    }
    @Synchronized fun reviewed(id: String, before: SourceNetworkGrant, after: SourceNetworkGrant) =
        changes[id]?.let { it.first === before && it.second === after } == true

    fun ask(owner: String, name: String, origin: String, post: Boolean = false): AccessChoice {
        if (!active()) return AccessChoice.Dismiss
        val choice = prompts.ask(attempts, owner, name, origin, post)
        return if (active()) choice else AccessChoice.Dismiss
    }
}

internal object RuntimeAccess {
    val prompts = AccessPrompts()
    val operation = ThreadLocal<RuntimeOperation?>()

    private class Playback(val slot: String) {
        val operation = RuntimeOperation()
    }
    @Volatile private var playback: Playback? = null

    fun selected(slot: String?) {
        playback?.operation?.cancel()
        playback = slot?.let(::Playback)
    }

    fun playback(context: PlaybackRequestContext?, priority: LxRequestPriority): RuntimeOperation? =
        playback?.takeIf { priority == LxRequestPriority.Playback && it.slot == context?.queueSlotId &&
            it.operation.active() }?.operation

    inline fun <T> scoped(action: RuntimeOperation?, block: () -> T): T {
        val previous = operation.get()
        operation.set(action)
        return try { block() } finally {
            if (previous == null) operation.remove() else operation.set(previous)
        }
    }
}

/** Only offer a missing public origin or ordinary HTTP access. A more specific refusal,
 * a local pin, strict transport policy or sensitive cleartext requires manual review. */
internal fun runtimeAddress(
    url: HttpUrl, existing: AddressGrant?, publicAllowed: Boolean, httpAllowed: Boolean,
    options: NetworkOptions = NetworkSettings.current,
): AddressGrant? {
    if (existing?.publicAccess == false || existing?.localIp != null || existing?.cleartext == false ||
        !SourceAddresses.domain(url.host) && SourceAddresses.literal(url.host)?.let(SourceAddresses::publicAddress) != true ||
        !url.isHttps && options.http == HttpPolicy.Strict) return null
    if (publicAllowed && (url.isHttps || httpAllowed)) return null
    val rule = existing ?: AddressGrant(url.originKey())
    return rule.copy(
        publicAccess = if (publicAllowed) rule.publicAccess else true,
        cleartext = if (!url.isHttps && !httpAllowed) true else rule.cleartext,
    )
}

internal fun AddressGrant.refusedRuntimeAccess(previous: AddressGrant?): AddressGrant =
    if (publicAccess == true && previous?.publicAccess != true) AddressGrant.deny(origin)
    else copy(cleartext = false, credentials = false)

@Composable
internal fun RuntimeAccessDialog() {
    val prompts = RuntimeAccess.prompts
    LifecycleResumeEffect(prompts) {
        prompts.foreground(true)
        onPauseOrDispose {
            prompts.foreground(false)
            RuntimeAccess.selected(null)
        }
    }
    val pending by prompts.current.collectAsStateWithLifecycle()
    val request = pending ?: return
    val warning = when {
        request.post -> R.string.access_runtime_post
        request.origin.startsWith("http:") -> R.string.access_runtime_http
        else -> R.string.access_runtime_public
    }
    LiquidGlassAlertDialog(
        onDismissRequest = { prompts.answer(request, AccessChoice.Dismiss) },
        title = stringResource(R.string.access_runtime_title),
        message = stringResource(warning, request.name, request.origin),
        actions = listOf(
            LiquidDialogAction(stringResource(R.string.access_runtime_once)) { prompts.answer(request, AccessChoice.Once) },
            LiquidDialogAction(stringResource(R.string.access_runtime_always)) { prompts.answer(request, AccessChoice.Always) },
            LiquidDialogAction(stringResource(R.string.access_runtime_deny), LiquidDialogActionRole.Cancel) {
                prompts.answer(request, AccessChoice.Deny)
            },
        ),
    )
}
