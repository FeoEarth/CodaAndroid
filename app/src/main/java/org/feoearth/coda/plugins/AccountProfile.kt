// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

/** Credentials establish identity. These two fields can be refreshed independently. */
internal data class AccountProfile(val nickname: String?, val avatar: String?) {
    val complete get() = nickname != null && avatar != null
    fun filling(previous: AccountProfile) = AccountProfile(nickname ?: previous.nickname, avatar ?: previous.avatar)

    override fun toString() = "AccountProfile([redacted])"

    companion object {
        fun from(name: String?, avatar: String?, labels: Set<String>) = AccountProfile(
            name.safeDisplayText()?.takeUnless { value ->
                value.equals("null", true) || value.equals("undefined", true) ||
                    labels.any { it.trim().equals(value, ignoreCase = true) }
            },
            scriptArtwork(avatar),
        )

        fun from(row: JSONObject?, labels: Set<String>) =
            from(row?.text("nickname"), row?.string("avatarUrl", "avatarURL", "avatar"), labels)
    }
}

internal fun PluginDeclaration.profileLabels() = names + listOfNotNull(name, shortName)

internal fun PluginRecord.profileLabels(source: String) =
    manifest.sources.single { it.id == source }.profileLabels()

internal fun PluginLogin.profile(labels: Set<String>) = AccountProfile.from(name, avatar, labels)

/** Retain only the prior profile for this exact source and user. No credential or account switch. */
internal fun PluginRecord.mergeProfile(incoming: PluginLogin): PluginLogin {
    val labels = profileLabels(incoming.source)
    val previous = login(incoming.source, incoming.account)
    val supplied = incoming.profile(labels)
    val profile = if (previous != null) supplied.filling(previous.profile(labels)) else supplied
    return incoming.copy(name = profile.nickname.orEmpty(), avatar = profile.avatar,
        membership = incoming.membership ?: previous?.membership)
}
