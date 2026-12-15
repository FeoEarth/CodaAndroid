// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI

/**
 * Per-source network grant, pending approvals, remembered denials, and resume
 * requests. This is the only store for that state. [LxSource] loads and cancels
 * scripts; it does not keep a second copy of the grant.
 */
internal class SourceAccess(private val preferences: SharedPreferences) {
    private val lock = Any()
    private val grantsState = MutableStateFlow(load())
    val grants = grantsState.asStateFlow()
    private val pendingState = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val pending = pendingState.asStateFlow()
    // Policy failures are hints for manual review, not pending calls or automatic prompts.
    private val blockedState = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val blocked = blockedState.asStateFlow()
    private val choiceState = MutableStateFlow<Set<String>>(emptySet())
    val choices = choiceState.asStateFlow()
    private val queues = mutableMapOf<String, SourceAccessQueue>()
    private val resumeEvents = MutableSharedFlow<SourceResume>(extraBufferCapacity = 32)
    val resumes = resumeEvents.asSharedFlow()
    @PublishedApi
    internal val requestScope = ThreadLocal<SourceRequestScope?>()

    fun grant(id: String): SourceNetworkGrant = grantsState.value[id] ?: SourceNetworkGrant()

    private class Temporary(val id: String, val snapshot: SourceNetworkGrant, val approved: SourceNetworkGrant)
    private val temporary = ThreadLocal<Temporary>()

    /** Called before dispatch, outside the source and player locks. The same worker performs
     * all checks for this script HTTP exchange, including redirects and socket revalidation. */
    fun reviewRead(id: String, name: String, action: RuntimeOperation, request: okhttp3.Request): AutoCloseable? {
        val before = grantsState.value[id] ?: return null
        val target = request.url
        if (request.method !in setOf("GET", "HEAD") || request.body != null ||
            before.mode == SourceNetworkMode.Unset || !target.isHttps && before.httpDenied) return null
        val origin = target.originKey()
        val previous = before.addresses[origin]
        val allowed = previous?.publicAccess == true ||
            before.mode == SourceNetworkMode.Public && SourceAddresses.domain(target.host)
        val rule = runtimeAddress(target, previous, allowed, before.permitsHttp(target, previous, media = false)) ?: return null
        try {
            request.requireCleartextConsent(previous)
        } catch (_: PluginFailure) {
            recordBlocked(id, origin)
            throw CustomSourceAccessDenied(origin)
        }
        val choice = action.ask("lx/$id", name, origin)
        if (Thread.currentThread().isInterrupted) throw LxQueryCancelled()
        synchronized(lock) {
            if (grantsState.value[id] !== before) return null
            when (choice) {
                AccessChoice.Once -> {
                    temporary.set(Temporary(id, before, before.copy(addresses = before.addresses.changed(rule))))
                    return AutoCloseable { temporary.remove() }
                }
                AccessChoice.Always -> {
                    updateAddress(id, rule)
                    action.remember(id, before, grant(id))
                }
                AccessChoice.Deny -> {
                    updateAddress(id, rule.refusedRuntimeAccess(previous))
                    throw CustomSourceAccessDenied(origin)
                }
                AccessChoice.Dismiss -> throw CustomSourceAccessDenied(origin)
            }
        }
        return null
    }

    fun adopt(id: String, legacy: SourceNetworkGrant) = synchronized(lock) {
        if (grantsState.value.containsKey(id)) return
        grantsState.value = grantsState.value + (id to legacy)
        persist()
    }

    fun prune(live: Set<String>) = synchronized(lock) {
        val stale = grantsState.value.keys - live
        if (stale.isEmpty()) return
        grantsState.value = grantsState.value - stale
        pendingState.value = pendingState.value - stale
        blockedState.value = blockedState.value - stale
        choiceState.value = choiceState.value - stale
        stale.forEach(queues::remove)
        persist()
    }

    fun remove(id: String) = synchronized(lock) {
        grantsState.value = grantsState.value - id
        pendingState.value = pendingState.value - id
        blockedState.value = blockedState.value - id
        choiceState.value = choiceState.value - id
        queues.remove(id)
        persist()
    }

    fun retain(id: String, previous: SourceNetworkGrant?, sameSource: Boolean): SourceNetworkGrant = synchronized(lock) {
        val grant = if (sameSource || previous == null) retainedSourceNetwork(previous, sameSource)
            else SourceNetworkGrant(addresses = previous.addresses.refusals(), httpDenied = previous.httpDenied)
        grantsState.value = grantsState.value + (id to grant)
        pendingState.value = pendingState.value - id
        blockedState.value = blockedState.value - id
        queues.remove(id)
        choiceState.value = if (grant.mode == SourceNetworkMode.Unset) choiceState.value + id else choiceState.value - id
        persist()
        grant
    }

    fun setHttpAllowed(id: String, allowed: Boolean, onRevoked: () -> Unit = {}) = synchronized(lock) {
        val current = grantsState.value[id] ?: return
        if (current.allowHttp == allowed && current.httpDenied == !allowed) return
        grantsState.value = grantsState.value + (id to current.copy(allowHttp = allowed, httpDenied = !allowed,
            addresses = if (allowed) current.addresses else current.addresses.mapValues { it.value.copy(credentials = false) }))
        if (!allowed) {
            // Publish denial before closing sockets so interrupted reads report the policy error.
            onRevoked()
            val blocked = pendingOrigins(id).filter { it.startsWith("http:") }.toSet()
            queues[id]?.let { queue ->
                val remaining = queue.pending - blocked
                queues[id] = queue.copy(pending = remaining, waiting = waitingAfterDenial(queue.waiting, blocked))
                pendingState.value = if (remaining.isEmpty()) pendingState.value - id else pendingState.value + (id to remaining)
            }
        }
        persist()
    }

    fun updateAddress(id: String, rule: AddressGrant): List<SourceResume> = synchronized(lock) {
        val grant = grantsState.value[id] ?: return emptyList()
        val selected = rule.publicAccess == true || rule.localIp != null
        val mode = if (grant.mode == SourceNetworkMode.Unset && selected) SourceNetworkMode.Strict else grant.mode
        val next = grant.copy(mode = mode, addresses = grant.addresses.changed(rule))
        grantsState.value = grantsState.value + (id to next)
        blockedState.value = blockedState.value + (id to (blockedState.value[id].orEmpty() - rule.origin))
        if (mode != SourceNetworkMode.Unset) choiceState.value = choiceState.value - id
        if (!selected && rule.publicAccess != false) {
            persist()
            return emptyList()
        }
        val remaining = pendingOrigins(id) - rule.origin
        pendingState.value = if (remaining.isEmpty()) pendingState.value - id else pendingState.value + (id to remaining)
        val ready = if (mode == SourceNetworkMode.Unset) emptyList() else take(id, setOf(rule.origin))
        persist()
        if (decideSourceAddress(next, rule.origin) == SourceAddressDecision.Allowed) ready else emptyList()
    }

    fun setDynamicMedia(id: String, allowed: Boolean) = synchronized(lock) {
        val current = grantsState.value[id] ?: return
        if (current.mode != SourceNetworkMode.Public || current.dynamicMedia == allowed) return
        grantsState.value = grantsState.value + (id to current.copy(dynamicMedia = allowed))
        persist()
    }

    fun allowPublic(id: String, dynamicMedia: Boolean? = null): List<SourceResume> = synchronized(lock) {
        val current = grantsState.value[id] ?: return emptyList()
        val updated = current.copy(mode = SourceNetworkMode.Public, dynamicMedia = dynamicMedia ?: current.dynamicMedia)
        grantsState.value = grantsState.value + (id to updated)
        choiceState.value = choiceState.value - id
        // Public mode covers DNS names only. Keep literal addresses awaiting explicit review.
        val allowed = pendingOrigins(id).filter { decideSourceAddress(updated, it) == SourceAddressDecision.Allowed }.toSet()
        val ready = take(id, allowed)
        val remaining = queues[id]?.pending.orEmpty()
        pendingState.value = if (remaining.isEmpty()) pendingState.value - id else pendingState.value + (id to remaining)
        persist()
        ready
    }

    fun useStrict(id: String): List<SourceResume> = synchronized(lock) {
        val current = grantsState.value[id] ?: return emptyList()
        grantsState.value = grantsState.value + (id to current.copy(mode = SourceNetworkMode.Strict, dynamicMedia = false))
        choiceState.value = choiceState.value - id
        val ready = take(id, emptySet())
        val stillPending = queues[id]?.pending.orEmpty()
        pendingState.value = if (stillPending.isEmpty()) pendingState.value - id
            else pendingState.value + (id to stillPending)
        persist()
        ready
    }

    fun grantOrigins(id: String, addresses: Collection<String>): List<SourceResume> = synchronized(lock) {
        val current = grantsState.value[id] ?: return emptyList()
        val origins = addresses.map { lxOrigin(lxNetworkUrl(it.trim())) }.filter { origin ->
            val url = requireNotNull(networkOrigin(origin))
            val old = current.addresses[origin]
            !SourceAddresses.localName(url.host) && old?.localIp == null && old?.publicAccess != false
        }.toSet()
        if (origins.isEmpty()) return emptyList()
        val mode = if (current.mode == SourceNetworkMode.Public) current.mode else SourceNetworkMode.Strict
        grantsState.value = grantsState.value + (id to current.copy(mode = mode,
            addresses = current.addresses + origins.associateWith { (current.addresses[it] ?: AddressGrant(it)).copy(publicAccess = true) }))
        val pending = pendingState.value[id].orEmpty().filterNot { it in origins }
        pendingState.value = if (pending.isEmpty()) pendingState.value - id else pendingState.value + (id to pending)
        val ready = take(id, origins)
        persist()
        ready
    }

    fun denyOrigins(id: String, addresses: Collection<String>) = synchronized(lock) {
        val current = grantsState.value[id] ?: return
        val origins = addresses.map { lxOrigin(lxNetworkUrl(it.trim())) }.toSet()
        if (origins.isEmpty()) return
        val mode = if (current.mode == SourceNetworkMode.Unset) SourceNetworkMode.Strict else current.mode
        grantsState.value = grantsState.value + (id to current.copy(mode = mode,
            addresses = current.addresses + origins.associateWith(AddressGrant::deny)))
        val pending = pendingState.value[id].orEmpty().filterNot { it in origins }
        pendingState.value = if (pending.isEmpty()) pendingState.value - id else pendingState.value + (id to pending)
        val queue = queues[id]
        if (queue != null) {
            val waiting = waitingAfterDenial(queue.waiting, origins)
            if (waiting.isEmpty() && queue.pending.isEmpty()) queues.remove(id) else queues[id] = queue.copy(pending = queue.pending.filterNot { it in origins }, waiting = waiting)
        }
        persist()
    }

    fun revokeOrigin(id: String, origin: String) = synchronized(lock) {
        val current = grantsState.value[id] ?: return
        grantsState.value = grantsState.value + (id to current.copy(addresses = current.addresses - origin))
        val pending = pendingState.value[id].orEmpty().filterNot { it == origin }
        pendingState.value = if (pending.isEmpty()) pendingState.value - id else pendingState.value + (id to pending)
        queues[id]?.let { queue ->
            val waiting = waitingAfterDenial(queue.waiting, setOf(origin))
            queues[id] = queue.copy(pending = queue.pending.filterNot { it == origin }, waiting = waiting)
        }
        persist()
    }

    fun revokeNetwork(id: String) = synchronized(lock) {
        val current = grantsState.value[id] ?: return
        grantsState.value = grantsState.value + (id to current.copy(mode = SourceNetworkMode.Unset, allowHttp = false, dynamicMedia = false,
            addresses = current.addresses.refusals()))
        choiceState.value = choiceState.value - id
        pendingState.value = pendingState.value - id
        blockedState.value = blockedState.value - id
        queues.remove(id)
        persist()
    }

    fun dismissChoice(id: String) {
        choiceState.value = choiceState.value - id
    }

    // Script API calls may also run under a playback or download scope. Only the
    // host media path sets media=true, never infer it from the caller's priority.
    fun authorize(id: String, uri: URI, enabled: Boolean, request: SourceRequestScope? = requestScope.get(),
        media: Boolean = false, downgrade: Boolean = false) =
        decide(id, uri, enabled, record = true, request = request ?: SourceRequestScope(SourceResumeKind.Initialize, null, id),
            media = media, downgrade = downgrade)

    fun permits(id: String, uri: URI, enabled: Boolean, request: SourceRequestScope? = requestScope.get(),
        media: Boolean = false): Boolean = try {
        decide(id, uri, enabled, record = false, request = request ?: SourceRequestScope(SourceResumeKind.Initialize, null, id),
            media = media)
        true
    } catch (_: Exception) {
        false
    }

    private fun decide(id: String, uri: URI, enabled: Boolean, record: Boolean, request: SourceRequestScope,
        media: Boolean, downgrade: Boolean = false) {
        if (!enabled) throw IOException("此自定义音源已停用")
        val target = parseNetworkAddress(uri.toASCIIString()) ?: throw IOException("音源网络地址无效")
        val origin = target.originKey()
        synchronized(lock) {
            val stored = grantsState.value[id] ?: SourceNetworkGrant()
            val grant = temporary.get()?.takeIf { !media && it.id == id && it.snapshot === stored }?.approved ?: stored
            val rule = grant.addresses[origin]
            val local = SourceAddresses.localName(target.host) || rule?.localIp != null
            if (rule?.publicAccess == false && rule.localIp == null || media && rule?.audio == false)
                throw CustomSourceAccessDenied(origin)
            val decision = decideSourceAddress(grant, target, media)
            val httpBlocked = decision is SourceAddressDecision.Denied && decision.httpBlocked ||
                downgrade && !grant.permitsHttp(target, rule, media = false)
            if (record && (local && rule?.localIp == null ||
                    httpBlocked && !grant.httpDenied && rule?.cleartext != false)) {
                recordBlocked(id, origin)
            }
            if (local && !NetworkSettings.current.local) {
                if (record) NetworkEvents.record(NetworkIssue.Local, NetworkStage.Source)
                throw CustomSourceAccessDenied(origin, "本地网络访问已关闭")
            }
            if (httpBlocked) {
                if (record) NetworkEvents.record(NetworkIssue.Http, NetworkStage.Source)
                throw SourceHttpBlocked(origin)
            }
            if (grant.mode == SourceNetworkMode.Unset) {
                if (origin in grant.denied) throw CustomSourceAccessDenied(origin)
                if (record) {
                    choiceState.value = choiceState.value + id
                    queues[id] = queueModeChoice(queues[id] ?: SourceAccessQueue(), request)
                }
                throw CustomSourceApprovalRequired(origin)
            }
            when (decision) {
                SourceAddressDecision.Allowed -> {
                    if (!media || target.isHttps) return
                    try {
                        target.requireCleartextConsent(rule)
                    } catch (_: PluginFailure) {
                        if (record) recordBlocked(id, origin)
                        throw CustomSourceAccessDenied(origin, "请在网络地址授权中确认明文凭证")
                    }
                }
                is SourceAddressDecision.Denied -> throw CustomSourceAccessDenied(decision.origin)
                is SourceAddressDecision.NeedsApproval -> {
                    if (record) {
                        val queued = queueApproval(queues[id] ?: SourceAccessQueue(), origin, request)
                        queues[id] = queued
                        pendingState.value = pendingState.value + (id to queued.pending)
                    }
                    throw CustomSourceApprovalRequired(origin)
                }
            }
        }
    }

    fun closed(id: String, enabled: Boolean): CustomSourceApprovalRequired? {
        if (!enabled || grant(id).mode != SourceNetworkMode.Unset) return null
        synchronized(lock) {
            choiceState.value = choiceState.value + id
            queues[id] = queueModeChoice(queues[id] ?: SourceAccessQueue(), currentRequest().copy(sourceId = id))
        }
        return CustomSourceApprovalRequired("网络权限")
    }

    inline fun <T> scoped(kind: SourceResumeKind, trackId: String?, block: () -> T): T {
        return scoped(SourceRequestScope(kind, trackId), block)
    }

    inline fun <T> scoped(request: SourceRequestScope, block: () -> T): T {
        val outer = requestScope.get()
        requestScope.set(request)
        try {
            return block()
        } finally {
            if (outer == null) requestScope.remove() else requestScope.set(outer)
        }
    }

    fun publish(resume: SourceResume) {
        resumeEvents.tryEmit(resume)
    }

    fun recordBlocked(id: String, origin: String) = synchronized(lock) {
        val key = networkOrigin(origin)?.originKey() ?: return
        val grant = grantsState.value[id] ?: return
        val rule = grant.addresses[key]
        if (rule?.publicAccess == false && rule.localIp == null || rule?.cleartext == false) return
        val previous = blockedState.value[id].orEmpty()
        if (key !in previous) blockedState.value = blockedState.value + (id to (previous + key).takeLast(16))
    }

    fun pendingOrigins(id: String): List<String> = pendingState.value[id].orEmpty()

    private fun take(id: String, origins: Set<String>?): List<SourceResume> {
        val queue = queues[id] ?: return emptyList()
        val ready = resumesFor(id, queue.waiting, origins)
        val remain = waitingAfterGrant(queue.waiting, origins)
        val pending = if (origins == null) emptyList() else queue.pending.filterNot { it in origins }
        if (remain.isEmpty() && pending.isEmpty()) queues.remove(id) else queues[id] = queue.copy(pending = pending, waiting = remain)
        return ready
    }

    private fun currentRequest(): SourceRequestScope = requestScope.get() ?: SourceRequestScope(SourceResumeKind.Initialize, null)

    private fun load(): Map<String, SourceNetworkGrant> {
        val raw = preferences.getString(KEY, null) ?: return emptyMap()
        return runCatching {
            JSONArray(raw).objects().mapNotNull { row ->
                val id = row.string("id") ?: return@mapNotNull null
                val migrated = migrateSourceNetwork(row.string("network"), hosts(row, "origins"), hosts(row, "denied"))
                id to migrated.copy(allowHttp = row.opt("allowHttp") == true, httpDenied = row.opt("httpDenied") == true,
                    dynamicMedia = migrated.mode == SourceNetworkMode.Public && row.opt("dynamicMedia") == true,
                    addresses = row.optJSONArray("networkAddresses")?.readAddresses() ?: migrated.addresses)
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    private fun persist() {
        if (!RuntimeSafety.mode.extensions) return
        val entries = JSONArray(grantsState.value.map { (id, grant) ->
            JSONObject().put("id", id)
                .put("network", when (grant.mode) {
                    SourceNetworkMode.Public -> "public"
                    SourceNetworkMode.Strict -> "strict"
                    SourceNetworkMode.Unset -> "unset"
                })
                .put("allowHttp", grant.allowHttp).put("httpDenied", grant.httpDenied)
                .put("dynamicMedia", grant.dynamicMedia)
                .put("networkAddresses", grant.addresses.encodeAddresses())
        })
        check(preferences.edit().putString(KEY, entries.toString()).commit())
    }

    private companion object {
        const val KEY = "network-grants"

        fun hosts(row: JSONObject, key: String): Set<String> = row.optJSONArray(key)?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                runCatching { lxOrigin(lxNetworkUrl(array.optString(index))) }.getOrNull()
            }.toSet()
        }.orEmpty()
    }
}
