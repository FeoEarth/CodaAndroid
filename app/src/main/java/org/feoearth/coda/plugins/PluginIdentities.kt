// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject

internal class PluginIdentities(private val lifecycle: PluginLifecycle) {
    val transfer by lazy { AccountTransfer(lifecycle, lifecycle::snapshot) }

    private fun owner(provider: MusicProvider) =
        lifecycle.owner(provider.sourceId) ?: denyPlugin("平台未启用")

    fun profiles(r: PluginRecord): List<SavedMusicAccount> {
        if (!r.enabled) return emptyList()
        return r.logins.filter { r.owns(it.source) }.map {
            val profile = it.profile(r.profileLabels(it.source))
            SavedMusicAccount(MusicProvider.of(it.source), it.account, profile.nickname ?: "账号 · " + it.account.takeLast(4),
                profile.avatar, r.active(it.source) == it.account, needsProfile = !profile.complete)
        }
    }

    fun repairProfile(item: SavedMusicAccount): Boolean {
        val source = item.provider.sourceId
        val record = lifecycle.owner(source) ?: return false
        if (record.active(source) != item.id ||
            lifecycle.metadata(record, source)?.optJSONObject("auth@1")?.optBoolean("getProfile") != true ||
            PluginFeatures.control("auth@1", "getProfile") in record.grants.deniedFeatures) return false
        val login = record.login(source, item.id) ?: return false
        if (login.profile(record.profileLabels(source)).complete) return false
        // The active session owns the latest renewed credentials. Never use the pending sign-in session.
        val session = lifecycle.sessions.get(record, source, false) { lifecycle.current(record) }
        if (session.account != item.id) return false
        val args = JSONArray().put(JSONObject(session.validationCredentials()))
        val profile = session.invoke("auth@1", "getProfile", args) as? JSONObject ?: return false
        return lifecycle.updateProfile(record, source, item.id, profile)
    }

    // Status reads receive credentials only through the active session's router.
    // A refresh can retire that session, so complete it before acquiring an adapter.
    fun prepareStatus(item: SavedMusicAccount): Boolean {
        val source = item.provider.sourceId
        val r = lifecycle.owner(source) ?: return false
        if (r.active(source) != item.id) return false
        if (lifecycle.metadata(r, source)?.optJSONObject("auth@1")?.optBoolean("refreshSession") == true) {
            val session = lifecycle.sessions.get(r, source, false) { lifecycle.current(r) }
            if (session.refresh(automatic = true) != null) {
                lifecycle.change(r.id) { current ->
                    check(current.revision == r.revision && current.installation == r.installation)
                    current.copy(revision = r.revision + 1)
                }
            }
        }
        return true
    }

    fun save(provider: MusicProvider, credentials: JSONObject, profile: JSONObject, active: Boolean, expectedRevision: String?) {
        val source = provider.sourceId
        val account = profile.getString("userId")
        require(account.isNotBlank() && account.length <= 512 && credentials.length() > 0)
        val incoming = PluginLogin(source, account, profile.displayText("nickname").orEmpty(),
            profile.string("avatarUrl", "avatarURL", "avatar"), PluginSecret(credentials.toString()))
        lifecycle.change(owner(provider).id) { r ->
            check(r.owns(source) && (expectedRevision == null || expectedRevision == PluginHub.revision(provider)))
            val saved = r.mergeProfile(incoming)
            val next = r.copy(logins = r.logins.filterNot { it.source == source && it.account == account } + saved)
            if (active) next.select(source, account) else next
        }
    }

    private fun PluginRecord.select(source: String, account: String?): PluginRecord {
        require(account == null || login(source, account) != null)
        return copy(selected = if (account == null) selected - source else selected + (source to account))
    }

    fun select(provider: MusicProvider, account: String?) {
        val source = provider.sourceId
        lifecycle.change(owner(provider).id) { r ->
            r.select(source, account)
        }
    }

    fun revoke(provider: MusicProvider, account: String) {
        val source = provider.sourceId
        val r = owner(provider)
        require(PluginHub.canRevoke(provider, account))
        val session = lifecycle.sessions.get(r, source, false) { lifecycle.current(r) }
        val credentials = requireNotNull(r.login(source, account)).credentials
        session.invoke("auth@1", "revoke", JSONArray().put(JSONObject(credentials.value)))
        lifecycle.change(r.id) { old ->
            check(old.revision == r.revision && old.installation == r.installation)
            old.forget(source, account)
        }
    }

    fun remove(provider: MusicProvider, account: String) {
        val source = provider.sourceId
        val revision = PluginHub.revision(provider)
        val before = owner(provider)
        if (before.login(source, account) != null && before.active(source) == account &&
            PluginHub.supports(provider, "auth@1", "logout")) {
            runCatching { PluginHub.call(provider, "auth@1", "logout", expectedRevision = revision) }
        }
        lifecycle.change(before.id) { r ->
            check(r.revision == before.revision && r.installation == before.installation)
            r.forget(source, account)
        }
    }

    fun grant(snapshot: PluginRecord, grants: PluginGrants) = lifecycle.change(snapshot.id) {
        it.withReviewedGrants(snapshot, grants)
    }
}

internal fun PluginRecord.forget(source: String, account: String) = copy(
    selected = if (active(source) == account) selected - source else selected,
    logins = logins.filterNot { it.source == source && it.account == account },
    services = services.mapValues { (_, binding) ->
        if (binding.spec.source == source) binding.withConsent(binding.anonymous, binding.accounts - account) else binding
    },
    dataId = pluginNonce(),
)
