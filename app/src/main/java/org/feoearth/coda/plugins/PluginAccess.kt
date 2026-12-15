// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

private fun livePluginGrants(installation: String, revision: Long, initial: PluginGrants): () -> PluginGrants = {
    PluginHub.installed.value.firstOrNull { it.installation == installation && it.revision == revision }?.grants ?: initial
}

/** A capability is minted by the host for a single activation. No JS argument
 * can select a different package, account, storage partition, or service. */
internal class PluginAccess(
    private val record: PluginRecord,
    val source: String,
    val account: String?,
    val credentials: Map<String, String>,
    private val data: PluginData,
    val signing: SigningRecommendations? = null,
    private val current: () -> Boolean,
) {
    val manifest = record.manifest
    val digest = record.digest
    val hosts = record.grants.hosts.intersect(manifest.hosts)
    // Runtime decisions can change a single address within this activation. Media
    // readers keep only the grant lookup, never the record, credentials or handles.
    val liveGrants = livePluginGrants(record.installation, record.revision, record.grants)
    val grants get() = liveGrants()

    fun reviewAddress(action: RuntimeOperation, previous: AddressGrant?, rule: AddressGrant, post: Boolean): AddressGrant? {
        val choice = action.ask("plugin/${record.installation}/${record.revision}", manifest.name, rule.origin, post)
        check()
        if (!CodaHostJob.stillAwaited()) throw PluginFailure("cancelled", "插件请求已结束")
        return when (choice) {
            AccessChoice.Once -> rule
            AccessChoice.Always, AccessChoice.Deny -> {
                PluginHub.reviewAddress(record, previous,
                    if (choice == AccessChoice.Deny) rule.refusedRuntimeAccess(previous) else rule)
                null
            }
            AccessChoice.Dismiss -> null
        }
    }

    val handles = PluginHandles()
    val audioResults = PluginAudioResults()
    val mediaCancellation = LxRequestCancellation()
    private val closed = AtomicBoolean()

    fun check() {
        if (!record.owns(source)) denyPlugin("尚未批准此插件执行该来源")
        if (closed.get() || !current() || Thread.currentThread().isInterrupted)
            throw PluginFailure("cancelled", "插件、授权或当前账号已变更")
    }

    fun close() {
        closed.set(true)
        handles.clear()
        audioResults.close()
        mediaCancellation.cancel()
        data.close()
    }

    fun requirePermission(name: String) {
        check()
        if (name !in manifest.permissions || name !in record.grants.permissions)
            denyPlugin("请在插件权限中允许 $name")
    }

    fun requireLoginPage() {
        requirePermission("net")
        if ("ui.web" !in record.grants.permissions || !record.grants.loginPage || account != null ||
            manifest.sources.none { it.id == source && "auth@1" in it.requires })
            denyPlugin("请在插件权限中开启交互登录页面")
        requirePermission("ui.web")
    }

    fun allowsHost(host: String) = record.allowsHost(host)

    fun service(spec: ServiceSpec, accountRequired: Boolean): ServiceBinding {
        requirePermission("net")
        if (source != spec.source || spec !in manifest.services) denyPlugin("服务不属于当前来源")
        val binding = record.reviewedBinding(spec)
            ?: signerFailure("signer-config")
        if (accountRequired) {
            if (account == null || account != record.active(source) || account !in binding.accounts)
                signerFailure("signer-account")
        } else if (!binding.anonymous) signerFailure("signer-permission")
        // Runtime address decisions can revoke access without replacing the session.
        val currentGrants = grants
        val snapshot = if (currentGrants === record.grants) record else record.copy(grants = currentGrants)
        snapshot.checkServiceNetwork(binding)
        return binding
    }

    fun readCookies(): JSONArray {
        requirePermission("net")
        return data.read("cookies").optJSONArray("jar") ?: JSONArray()
    }

    fun writeCookies(value: JSONArray) {
        requirePermission("net")
        data.edit("cookies") { it.put("jar", value) }
    }

    fun validationCredentials(): Map<String, String> {
        check()
        if (account == null || account != record.active(source) ||
            "secrets" !in record.grants.permissions || "session" !in manifest.secrets) return credentials
        val raw = stored("secrets.get", JSONArray().put("session")) as? String ?: return credentials
        return CookieSession.renewal(credentials, account, raw)
    }

    fun file(handle: String): PluginFile {
        requirePermission("files.pick")
        return handles[handle]
    }

    fun stored(method: String, args: JSONArray): Any? {
        val section = method.substringBefore('.')
        requirePermission(section)
        if (method == "storage.keys") return JSONArray(data.read("storage").keys().asSequence().toList())
        val key = args.getString(0)
        if (key.startsWith("__coda.") || key.length > 1024) throw PluginFailure("invalid-argument", "保留的存储键")
        if (section == "secrets" && key !in manifest.secrets) denyPlugin("密钥槽未在插件中声明")
        return when (method) {
            "storage.get" -> data.read(section).opt(key)
            "secrets.get" -> data.read(section).opt(key) ?: JSONObject.NULL
            "storage.set", "secrets.set" -> {
                val raw = args.opt(1) as? String
                val value = if (section == "storage" && raw != null) CodaWire.array("[$raw]").get(0) else raw
                data.edit(section) { if (value == null) it.remove(key) else it.put(key, value) }
                null
            }
            else -> throw PluginFailure("unsupported", "未知存储操作")
        }
    }
}
