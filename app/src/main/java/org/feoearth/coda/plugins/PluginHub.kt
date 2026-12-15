// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Assembly point for settings, source registration, and the isolated runtime. */
internal object PluginHub {
    private val records = MutableStateFlow<List<PluginRecord>>(emptyList())
    private val messages = MutableStateFlow<Map<String, String>>(emptyMap())
    val installed = records.asStateFlow()
    val status = messages.asStateFlow()
    @Volatile private var app: PluginLifecycle? = null
    private val lifecycle get() = checkNotNull(app) { "插件服务尚未就绪" }
    private lateinit var identity: PluginIdentities
    private lateinit var router: PluginRouter
    lateinit var services: PluginServices
        private set
    val loginTransfer get() = identity.transfer
    val packages get() = lifecycle.packages

    @Synchronized fun configure(context: Context) {
        if (!RuntimeSafety.mode.extensions || app != null) return
        val ctx = context.applicationContext as android.app.Application
        val store = PluginLifecycle(records, messages, ctx)
        identity = PluginIdentities(store)
        router = PluginRouter(store, ctx)
        services = PluginServices(store, store.sessions.signing)
        app = store
        try {
            store.load()
        } catch (e: Exception) {
            app = null
            throw e
        }
    }

    fun owner(source: String): String? = app?.owner(source)?.id
    fun isScript(provider: MusicProvider) = owner(provider.sourceId) != null
    fun revision(provider: MusicProvider): String {
        val r = app?.owner(provider.sourceId) ?: return "missing:${provider.sourceId}"
        return "${r.installation}:${r.digest}:${r.revision}"
    }

    fun providers(matching: Boolean = false) = installed.value.flatMap { item ->
        item.modes.filter { (id, mode) -> item.owns(id) && (matching || mode == SourceMode.Enabled) }
            .keys.map(MusicProvider::of)
    }
    fun metadata(provider: MusicProvider, capability: String) = app?.owner(provider.sourceId)?.let {
        lifecycle.metadata(it, provider.sourceId)?.optJSONObject(capability)
    }
    fun supports(provider: MusicProvider, capability: PlatformCapability) =
        app != null && router.supports(provider, capability)
    fun supports(provider: MusicProvider, capability: String, member: String) =
        app != null && router.supports(provider, capability, member)
    fun allowed(provider: MusicProvider, feature: String) =
        app?.owner(provider.sourceId)?.let { feature !in it.grants.deniedFeatures } == true
    fun call(provider: MusicProvider, capability: String, member: String, args: JSONArray = JSONArray(), expectedRevision: String? = null): Any? =
        router.call(provider, capability, member, args, expectedRevision)
    fun upload(provider: MusicProvider, uri: Uri, expectedRevision: String? = null) = router.upload(provider, uri, expectedRevision)
    fun mediaAccess(provider: MusicProvider) = router.session(provider).access

    fun accountId(provider: MusicProvider) = app?.owner(provider.sourceId)?.active(provider.sourceId)
    fun accounts() = installed.value.flatMap { identity.profiles(it) }
    fun repairProfile(item: SavedMusicAccount) = identity.repairProfile(item)
    fun prepareStatus(item: SavedMusicAccount) = identity.prepareStatus(item)
    fun saveLogin(provider: MusicProvider, credentials: JSONObject, profile: JSONObject, activate: Boolean = true, expectedRevision: String? = null) =
        identity.save(provider, credentials, profile, activate, expectedRevision)
    fun finishLogin(provider: MusicProvider, revision: String) {
        val r = app?.owner(provider.sourceId) ?: return
        if (revision == this.revision(provider)) lifecycle.sessions.finishLogin(r, provider.sourceId)
    }
    fun selectAccount(provider: MusicProvider, id: String?) = identity.select(provider, id)
    fun canRevoke(provider: MusicProvider, account: String) =
        app?.owner(provider.sourceId)?.let { r ->
            r.active(provider.sourceId) == account && r.login(provider.sourceId, account) != null &&
                supports(provider, "auth@1", "revoke")
        } == true
    fun revoke(provider: MusicProvider, account: String) = identity.revoke(provider, account)
    fun removeAccount(provider: MusicProvider, id: String) = identity.remove(provider, id)

    fun defaults(manifest: PluginManifest) = manifest.recommendedGrants()
    fun activeFeatures(manifest: PluginManifest) = PluginFeatures.available(manifest, null)
    fun activeFeatures(record: PluginRecord) =
        PluginFeatures.available(record.manifest, JSONObject(record.registration).takeIf { it.length() > 0 })
    fun install(staged: StagedPlugin, enable: Boolean, grants: PluginGrants) = lifecycle.install(staged, enable, grants)
    fun installReviewed(approval: PluginApproval) = lifecycle.installReviewed(approval)
    fun enableReviewed(snapshot: PluginRecord, grants: PluginGrants, owners: Map<String, ReviewedOwner>) =
        lifecycle.enableReviewed(snapshot, grants, owners)
    fun enabled(id: String, value: Boolean) = lifecycle.enable(id, value)
    fun mode(id: String, source: String, mode: SourceMode) {
        val r = lifecycle.record(id)
        require(source in r.modes)
        val next = r.modes + (source to mode)
        lifecycle.enable(id, next.values.any { it != SourceMode.Disabled }, next)
    }

    fun grant(record: PluginRecord, grants: PluginGrants) = identity.grant(record, grants)
    fun reviewAddress(record: PluginRecord, previous: AddressGrant?, rule: AddressGrant) =
        lifecycle.reviewAddress(record, previous, rule)
    fun health(record: PluginRecord) = lifecycle.sessions.health(record).state
    fun retry(id: String) = lifecycle.enable(id, true)
    fun clearCache(id: String) = lifecycle.clear(id)
    fun reset(id: String) = lifecycle.change(id) {
        it.revokeAccounts().copy(enabled = false, grants = PluginGrants(), services = emptyMap(), previous = null, registration = "{}", installation = pluginNonce())
    }
    fun uninstall(id: String) = lifecycle.uninstall(id)
    fun removeIndex(url: String) = lifecycle.removeIndex(url)

    fun syncStore(context: Context): PluginLifecycle {
        check(RuntimeSafety.mode.extensions) { "当前模式未启用插件" }
        configure(context)
        return lifecycle
    }
}
