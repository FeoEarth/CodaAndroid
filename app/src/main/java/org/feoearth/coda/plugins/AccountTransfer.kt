// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject

internal class AccountTransfer(
    private val lifecycle: PluginLifecycle,
    private val snapshot: () -> List<PluginRecord>,
) {
    class Export(val text: String, val count: Int, val unconfirmed: Int)

    fun export(): Export {
        val records = snapshot()
        var unconfirmed = 0
        val accounts = records.flatMap { owner ->
            owner.logins.filter { owner.owns(it.source) }.map { item ->
                val source = item.source
                if (item.account == owner.active(source) &&
                    lifecycle.metadata(owner, source)?.optJSONObject("auth@1")?.optBoolean("refreshSession") == true) {
                    try {
                        val live = lifecycle.sessions.get(owner, source, false) { lifecycle.current(owner) }
                        live.refresh()
                    } catch (failure: PluginFailure) {
                        if (failure.code == "cancelled") throw failure
                        unconfirmed++
                    }
                }
                val current = lifecycle.sessions.exportCredentials(owner, item)
                item.copy(credentials = PluginSecret(JSONObject(current).toString()))
            }
        }
        if (accounts.isEmpty()) throw PluginFailure("empty", "没有可导出的登录数据，请先登录账号。")
        check(records == snapshot())
        return Export(LoginTransfer.encode(accounts), accounts.size, unconfirmed)
    }

    fun import(text: String): String = importAccounts(LoginTransfer.decode(text)).message

    class ImportResult(val imported: Int, val message: String)

    fun importAccounts(items: List<PluginLogin>): ImportResult {
        val records = snapshot()
        val verified = mutableMapOf<PluginRecord, MutableList<PluginLogin>>()
        val missing = linkedSetOf<String>()
        var active = 0
        var invalid = 0
        var unknown = 0
        for (item in items) {
            val owner = records.singleOrNull { it.owns(item.source) }
            if (owner == null || owner.manifest.sources.none { it.id == item.source && "auth@1" in it.requires }) {
                missing += item.source
                continue
            }
            if (owner.active(item.source) == item.account) {
                active++
                continue
            }
            try {
                val checked = verify(owner, item)
                verified.getOrPut(owner) { mutableListOf() }.add(checked)
            } catch (e: PluginFailure) {
                if (e.code == "cancelled") throw e
                if (e.code == "auth-required") invalid++ else unknown++
            } catch (_: Exception) {
                unknown++
            }
        }
        lifecycle.importProfiles(verified)
        val count = verified.values.sumOf { it.size }
        CodaLogger.event(LogModule.ACCOUNT, "login.import", value = count.toLong())
        if (invalid + unknown > 0) CodaLogger.event(LogModule.ACCOUNT, "login.unverified", LogLevel.WARN, (invalid + unknown).toLong())
        val message = buildList {
            if (count > 0) add("已导入 $count 个账号，可在列表中启用")
            if (active > 0) add("已跳过 $active 个当前账号")
            if (invalid > 0) add("$invalid 个账号凭证失效或身份不符")
            if (unknown > 0) add("$unknown 个账号无法验证，请检查插件与网络后重试")
            if (missing.isNotEmpty()) add("请先安装并启用支持登录的插件（${missing.joinToString("、", limit = 5)}），再从剪贴板导入")
        }.joinToString("。")
        return ImportResult(count, message)
    }

    // A separate worker, in-memory cookie jar and empty secrets prevent the active profile
    // from being used as proof of a different account. Never reuse the login dialog's session.
    internal fun verify(owner: PluginRecord, item: PluginLogin): PluginLogin =
        lifecycle.sessions.validateImport(owner, item.source, { lifecycle.current(owner) }) { session ->
            val auth = session.start().getJSONObject(item.source).getJSONObject("auth@1")
            var fields = JSONObject(item.credentials.value)
            fun call(member: String) = session.invoke("auth@1", member, JSONArray().put(fields))
            fun invalid(): Nothing = throw PluginFailure("auth-required", "凭证失效或账号不符")
            require(auth.optBoolean("restoreSession"))
            call("restoreSession")
            var valid = false
            if (auth.optBoolean("validate")) when (scriptValidity(call("validate"))) {
                AccountValidity.Valid -> valid = true
                AccountValidity.Expired -> invalid()
                else -> Unit
            }
            var verified = item
            if (auth.optBoolean("getProfile")) {
                val profile = call("getProfile") as? JSONObject ?: error("profile")
                if (profile.optString("userId") != item.account) invalid()
                val labels = owner.profileLabels(item.source)
                val info = AccountProfile.from(profile, labels).filling(item.profile(labels))
                verified = item.copy(name = info.nickname.orEmpty(), avatar = info.avatar)
                valid = true
            }
            require(valid)
            if (auth.optBoolean("refreshSession")) {
                val renewed = (call("refreshSession") as? JSONObject)?.optJSONObject("credentials")
                if (renewed != null) fields = JSONObject(LoginTransfer.accountFields(renewed, item.account))
            }
            verified.copy(credentials = PluginSecret(fields.toString()))
        }
}
