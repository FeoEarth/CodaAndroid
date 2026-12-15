// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import org.json.JSONObject

/** Swift SyncedAccount. Only the portable credential dictionary participates in the digest. */
internal object SyncedAccountCodec {
    fun encode(item: PluginLogin, current: Map<String, String>): JSONObject {
        require(LoginTransfer.validIdentity(item.source, item.account))
        val fields = LoginTransfer.accountFields(JSONObject(current), item.account)
        return JSONObject().put("provider", item.source).put("userID", item.account)
            .put("nickname", item.name).put("avatarURL", item.avatar).put("credentials", JSONObject(fields))
    }

    fun decode(id: String, value: JSONObject): PluginLogin? {
        val source = value.opt("provider") as? String ?: return null
        val account = value.opt("userID") as? String ?: return null
        if (!LoginTransfer.validIdentity(source, account) || id != "$source:$account") return null
        val name = value.opt("nickname") as? String ?: return null
        val avatar = if (value.isNull("avatarURL")) null else value.opt("avatarURL") as? String ?: return null
        val fields = value.optJSONObject("credentials") ?: return null
        val credentials = try {
            LoginTransfer.importedFields(fields, account)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return PluginLogin(source, account, name, avatar, PluginSecret(JSONObject(credentials).toString()))
    }

    fun digest(value: JSONObject): String {
        val account = value.opt("userID") as? String ?: return ""
        val fields = value.optJSONObject("credentials") ?: return ""
        // Legacy Apple logins may omit userid in the cookie dictionary.
        return try {
            syncDigest(JSONObject(LoginTransfer.importedFields(fields, account)))
        } catch (_: IllegalArgumentException) {
            ""
        }
    }
}

/** All reads and writes go through the existing encrypted plugin installation and session gates. */
internal class SyncedAccounts(private val lifecycle: PluginLifecycle, private val transfer: AccountTransfer) {
    fun items(): Map<String, JSONObject> = buildMap {
        val records = lifecycle.snapshot()
        for (owner in records) for (item in owner.logins) {
            if (!owner.owns(item.source)) continue
            val current = lifecycle.sessions.exportCredentials(owner, item)
            val value = try {
                SyncedAccountCodec.encode(item, current)
            } catch (_: IllegalArgumentException) {
                // Non-portable profiles stay local. Their absence does not request deletion.
                continue
            }
            put("${item.source}:${item.account}", value)
        }
        check(records == lifecycle.snapshot()) { "账号状态已变更，请重试" }
    }

    fun apply(item: PluginLogin): SyncApply {
        val owner = lifecycle.owner(item.source) ?: return SyncApply.Later
        if (owner.manifest.sources.none { it.id == item.source && "auth@1" in it.requires }) return SyncApply.Later
        val checked = try {
            transfer.verify(owner, item)
        } catch (failure: PluginFailure) {
            if (failure.code == "auth-required") return SyncApply.Rejected
            throw failure
        }
        if (owner.active(item.source) == item.account) {
            // Renew this exact account only. A concurrent local switch or edit wins the race.
            lifecycle.change(owner.id) { live ->
                check(live == owner)
                val saved = live.mergeProfile(checked)
                live.copy(logins = live.logins.map {
                    if (it.source == item.source && it.account == item.account) saved else it
                })
            }
        } else {
            // An additional login is saved without taking over the device's active or guest session.
            lifecycle.importProfiles(mapOf(owner to listOf(checked)))
        }
        return SyncApply.Applied
    }

    fun remove(id: String): SyncApply {
        val source = id.substringBefore(':')
        val account = id.substringAfter(':', "")
        if (!LoginTransfer.validIdentity(source, account)) return SyncApply.Rejected
        val owner = lifecycle.owner(source) ?: return if (lifecycle.snapshot().any { it.login(source, account) != null })
            SyncApply.Later else SyncApply.Applied
        if (owner.login(source, account) == null) return SyncApply.Applied
        // A synced deletion is local cleanup only. Never call the service's logout/revoke endpoint twice.
        lifecycle.change(owner.id) { live ->
            check(live == owner)
            live.forget(source, account)
        }
        return SyncApply.Applied
    }
}

internal class AccountSyncSource(private val context: Context) : SyncItemSource {
    private val store by lazy { SyncedAccounts(PluginHub.syncStore(context), PluginHub.loginTransfer) }

    override fun items(): Map<String, JSONObject> = try {
        store.items()
    } catch (_: Exception) {
        // A storage error is not an empty directory. Avoid surfacing parser messages containing secrets.
        throw IllegalStateException("暂时无法读取已保存账号")
    }

    override fun digest(value: JSONObject) = SyncedAccountCodec.digest(value)

    override fun apply(id: String, value: JSONObject, files: SyncFiles): SyncApply {
        val item = SyncedAccountCodec.decode(id, value) ?: return SyncApply.Rejected
        return retryable { store.apply(item) }
    }

    override fun remove(id: String) = retryable { store.remove(id) }

    private inline fun retryable(action: () -> SyncApply): SyncApply = try {
        action()
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        SyncApply.Later
    } catch (_: Exception) {
        SyncApply.Later
    }

    // MusicAccounts observes publication, including imports that preserve the playback revision.
    override fun finish() = Unit
}
