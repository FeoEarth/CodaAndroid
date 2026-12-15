// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import java.io.IOException

/** How one custom source may use the network. Public is never inferred from older data. */
internal enum class SourceNetworkMode { Unset, Public, Strict }

internal data class SourceNetworkGrant(
    val mode: SourceNetworkMode = SourceNetworkMode.Unset,
    val addresses: AddressBook = emptyMap(),
    val allowHttp: Boolean = false,
    val httpDenied: Boolean = false,
    val dynamicMedia: Boolean = false,
) {
    val origins get() = addresses.filterValues { it.publicAccess == true || it.localIp != null }.keys
    val denied get() = addresses.filterValues { it.publicAccess == false && it.localIp == null }.keys

    // Existing offline downloads use this exact representation as part of their identity.
    // A transport permission only controls new network traffic.
    fun offlineIdentity() = "SourceNetworkGrant(mode=$mode, origins=$origins, denied=$denied)"
}

internal sealed interface SourceAddressDecision {
    data object Allowed : SourceAddressDecision
    data class NeedsApproval(val origin: String) : SourceAddressDecision
    data class Denied(val origin: String, val httpBlocked: Boolean = false) : SourceAddressDecision
}

internal enum class SourceResumeKind { Initialize, Measure, Probe, Playback, Download }

internal data class SourceResume(
    val sourceId: String,
    val kind: SourceResumeKind,
    val trackId: String? = null,
    val customProvider: MusicProvider? = null,
    val requestedQuality: AudioQuality? = null,
    val requestedToken: String? = null,
    val resourceDiscovery: Boolean = false,
    val networkOrigin: String? = null,
    val resourceIdentity: String? = null,
    val requestContext: PlaybackRequestContext? = null,
)

internal fun migrateSourceNetwork(storedMode: String?, origins: Set<String>, denied: Set<String> = emptySet()): SourceNetworkGrant {
    val mode = when (storedMode) {
        "public" -> SourceNetworkMode.Public
        "strict" -> SourceNetworkMode.Strict
        "unset" -> SourceNetworkMode.Unset
        else -> if (origins.isNotEmpty() || denied.isNotEmpty()) SourceNetworkMode.Strict else SourceNetworkMode.Unset
    }
    val addresses = buildMap {
        for (origin in origins + denied) {
            val url = networkOrigin(origin) ?: continue
            if (origin != url.originKey()) continue
            if (origin in denied) put(origin, AddressGrant.deny(origin))
            else if (SourceAddresses.domain(url.host)) put(origin, AddressGrant(origin, publicAccess = true))
        }
    }
    return SourceNetworkGrant(mode, addresses)
}

internal fun SourceNetworkGrant.permitsHttp(url: HttpUrl, rule: AddressGrant?, media: Boolean): Boolean {
    val dynamic = media && dynamicMedia && mode == SourceNetworkMode.Public && url.dynamicMediaHttp(rule)
    return !httpDenied && rule?.cleartext != false && NetworkSettings.current.allowsHttp(
        allowHttp || rule?.cleartext == true || dynamic, rule?.localIp == null && mode != SourceNetworkMode.Unset, media)
}

internal fun decideSourceAddress(grant: SourceNetworkGrant, origin: String, media: Boolean = false): SourceAddressDecision {
    val url = networkOrigin(origin) ?: return SourceAddressDecision.Denied(origin)
    return decideSourceAddress(grant, url, media)
}

internal fun decideSourceAddress(grant: SourceNetworkGrant, url: HttpUrl, media: Boolean): SourceAddressDecision {
    val origin = url.originKey()
    val rule = grant.addresses[origin]
    if (media && rule?.audio == false || rule?.publicAccess == false && rule.localIp == null)
        return SourceAddressDecision.Denied(origin)
    if (!url.isHttps && !grant.permitsHttp(url, rule, media))
        return SourceAddressDecision.Denied(origin, httpBlocked = true)
    if (rule?.localIp != null || SourceAddresses.localName(url.host)) {
        if (!NetworkSettings.current.local || rule?.localIp == null) return SourceAddressDecision.Denied(origin)
        return if (grant.mode == SourceNetworkMode.Unset) SourceAddressDecision.NeedsApproval(origin)
            else SourceAddressDecision.Allowed
    }
    if (grant.mode != SourceNetworkMode.Unset && (rule?.publicAccess == true ||
        grant.mode == SourceNetworkMode.Public && SourceAddresses.domain(url.host)))
        return SourceAddressDecision.Allowed
    return SourceAddressDecision.NeedsApproval(origin)
}

internal fun rememberPending(current: List<String>, origin: String): List<String> =
    if (origin in current) current else current + origin

/** A script update keeps the grant only when it is still the same source. A different source starts unset. */
internal fun retainedSourceNetwork(existing: SourceNetworkGrant?, sameSource: Boolean): SourceNetworkGrant =
    if (sameSource && existing != null) existing else SourceNetworkGrant()

internal fun sameCustomSource(
    existingAddress: String?, existingName: String, incomingAddress: String?, incomingName: String, replacing: Boolean,
): Boolean = when {
    replacing -> incomingAddress == existingAddress
    incomingAddress != null -> incomingAddress == existingAddress
    else -> existingAddress == null && existingName == incomingName
}

internal class CustomSourceApprovalRequired(val origin: String) : IOException("请先授权音源访问 $origin")

internal open class CustomSourceAccessDenied(val origin: String, message: String = "已拒绝音源访问 $origin") : IOException(message)

internal class SourceHttpBlocked(origin: String) : CustomSourceAccessDenied(
    origin, "已阻止 HTTP 请求，请检查「网络」和该音源的「网络地址授权」。",
)

internal fun isolateLoadFailure(error: Exception, awaitingApproval: Boolean): Boolean {
    if (awaitingApproval || error is CustomSourceApprovalRequired || error is CustomSourceAccessDenied) return false
    return error is LxEngineFault || error is LxRequestTimeout
}

internal data class SourceRequestScope(
    val kind: SourceResumeKind,
    val trackId: String?,
    val sourceId: String? = null,
    val customProvider: MusicProvider? = null,
    val requestedQuality: AudioQuality? = null,
    val requestedToken: String? = null,
    val resourceDiscovery: Boolean = false,
    val resourceIdentity: String? = null,
    val requestContext: PlaybackRequestContext? = null,
)

internal data class PendingSourceCall(val origin: String, val request: SourceRequestScope)

/** In-memory authorization queue for one source. Grants are persisted separately. */
internal data class SourceAccessQueue(
    val pending: List<String> = emptyList(),
    val waiting: List<PendingSourceCall> = emptyList(),
    val choosing: Boolean = false,
)

internal fun queueApproval(queue: SourceAccessQueue, origin: String, request: SourceRequestScope): SourceAccessQueue {
    val pending = rememberPending(queue.pending, origin)
    val call = PendingSourceCall(origin, request)
    val waiting = if (queue.waiting.any { it == call }) queue.waiting else queue.waiting + call
    return queue.copy(pending = pending, waiting = waiting)
}

internal fun queueModeChoice(queue: SourceAccessQueue, request: SourceRequestScope): SourceAccessQueue {
    val call = PendingSourceCall("", request)
    val waiting = if (queue.waiting.any { it == call }) queue.waiting else queue.waiting + call
    return queue.copy(choosing = true, waiting = waiting)
}

internal fun resumesFor(sourceId: String, waiting: List<PendingSourceCall>, origins: Set<String>?): List<SourceResume> =
    waiting.filter { origins == null || it.origin.isEmpty() || it.origin in origins }
        .map { call ->
            val request = call.request
            SourceResume(
                sourceId = sourceId, kind = request.kind, trackId = request.trackId,
                customProvider = request.customProvider, requestedQuality = request.requestedQuality,
                requestedToken = request.requestedToken, resourceDiscovery = request.resourceDiscovery,
                networkOrigin = call.origin, resourceIdentity = request.resourceIdentity,
                requestContext = request.requestContext,
            )
        }
        .distinct()

internal fun waitingAfterGrant(waiting: List<PendingSourceCall>, origins: Set<String>?): List<PendingSourceCall> =
    if (origins == null) emptyList() else waiting.filterNot { it.origin.isEmpty() || it.origin in origins }

internal fun waitingAfterDenial(waiting: List<PendingSourceCall>, origins: Set<String>): List<PendingSourceCall> =
    waiting.filterNot { it.origin in origins }
