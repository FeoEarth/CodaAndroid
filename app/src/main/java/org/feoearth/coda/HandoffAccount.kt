// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Matches PlatformCatalogStore.identifier in Coda 575e364. */
internal fun codaIdentifier(provider: MusicProvider, kind: String, value: String): Long {
    if (provider == MusicProvider.Netease) value.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
    return -(Hashing.sha256Hex("${provider.sourceId}:$kind:$value").take(14).toLong(16) + 1)
}

internal data class HandoffIdentity(val account: Long, val binding: String?)

internal fun handoffIdentity(provider: MusicProvider, id: String): HandoffIdentity? {
    if (id.isBlank() || id.length > 512 || id == "0") return null
    val catalogId = codaIdentifier(provider, "account", id)
    // Only the original positive account IDs are portable without a binding.
    // Android peers additionally support other platforms, whose Swift profile
    // IDs are negative and cannot pass PlaybackCheckpoint.validate verbatim.
    return if (catalogId > 0) HandoffIdentity(catalogId, null)
    else HandoffIdentity(-catalogId, Hashing.sha256Hex("${provider.sourceId}:$id"))
}

private fun activeHandoffIdentity(): HandoffIdentity? {
    val installed = PluginHub.installed.value
    val versions = PlaybackAccounts.updates.value
    // A stable choice across devices regardless of installation order.
    var selected: String? = null
    var result: HandoffIdentity? = null
    for (record in installed) for ((source, account) in record.selected) {
        if (!record.owns(source) || record.modes[source] != SourceMode.Enabled || record.login(source, account) == null) continue
        val provider = MusicProvider.decode(source) ?: continue
        if (versions[provider]?.expired == true) continue
        val identity = handoffIdentity(provider, account) ?: continue
        if (identity.binding == null) return identity
        if (selected == null || source < selected) {
            selected = source
            result = identity
        }
    }
    return result
}

internal fun handoffAccountId(): Long? = activeHandoffIdentity()?.account

internal fun handoffBinding(account: Long): String? =
    activeHandoffIdentity()?.takeIf { it.account == account }?.binding
