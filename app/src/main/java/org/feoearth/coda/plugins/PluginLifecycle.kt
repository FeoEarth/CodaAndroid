// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Single writer for the encrypted installation pointer. Readers never block
 * the main looper on activation, network work or a synchronous host callback. */
internal class PluginLifecycle(
    private val records: MutableStateFlow<List<PluginRecord>>,
    private val messages: MutableStateFlow<Map<String, String>>,
    private val context: Context,
    engine: PluginEngine = CodaRuntime(context),
) {
    private val home = File(context.noBackupFilesDir, "coda-v1")
    private val vault = PluginCipher()
    val packages = PluginPackages(home)
    private val persistence = PluginPersistence(home, vault)
    val sessions = PluginSessions(context, persistence, packages, ::report, engine, ::changed)
    private val capabilities = ConcurrentHashMap<String, JSONObject>()

    private fun report(record: PluginRecord, error: Throwable?) {
        messages.update {
            if (!current(record)) it else it + (record.id to if (error == null) "已激活" else "激活失败 · ${pluginProblem(error)}")
        }
    }

    @Volatile private var active = emptyMap<String, Long>()

    private fun changed(snapshot: PluginRecord, source: String, registration: JSONObject) {
        if (!current(snapshot)) return
        val id = snapshot.id
        val owner = owner(source) ?: return
        if (id != owner.id || owner.revision != snapshot.revision || owner.installation != snapshot.installation) return
        val key = stamp(owner, source)
        if (capabilities.put(key, registration)?.toString() == registration.toString()) return
        records.update { list ->
            list.map { current ->
                if (current.id != id || current.revision != owner.revision) current
                else current.copy(registration = JSONObject(current.registration).put(source, registration).toString())
            }
        }
        publishDirectory(records.value)
    }

    fun load() {
        val saved = persistence.load(packages::verify)
        packages.recover(saved.map { it.id }.toSet())
        active = saved.associate { it.installation to it.revision }
        publish(saved)
        persistence.prune(saved)
        saved.forEach { cleanup(it.id) }
    }

    private fun stamp(record: PluginRecord, source: String) = "${record.installation}/${record.revision}/$source"

    fun metadata(record: PluginRecord, source: String): JSONObject? {
        val key = stamp(record, source)
        return capabilities[key] ?: JSONObject(record.registration).optJSONObject(source)?.also { capabilities[key] = it }
    }

    fun record(id: String) = records.value.firstOrNull { it.id == id } ?: throw PluginFailure("not-found", "插件未安装")
    fun owner(source: String) = records.value.firstOrNull { it.owns(source) }
    fun snapshot() = records.value

    fun current(record: PluginRecord) = active[record.installation] == record.revision

    private fun publishDirectory(list: List<PluginRecord>) {
        val labels = list.flatMap { record -> record.manifest.sources.filter { source ->
            record.owns(source.id) && record.modes[source.id] == SourceMode.Enabled &&
                metadata(record, source.id)?.let { actual ->
                    source.requires.any { capability ->
                        capability !in setOf("playback.audio@1", "lyrics@1", "covers@1", "coda.settingsSync@1") &&
                            !capability.startsWith("x.") && (!actual.optBoolean("_unavailable") || capability == "auth@1") &&
                            actual.optJSONObject(capability)?.let { members ->
                                members.keys().asSequence().any { members.opt(it) == true }
                            } == true
                    }
                } == true
        } }.associate { it.id to it.name }
        MusicProvider.publish(labels)
    }

    private fun publish(list: List<PluginRecord>) {
        val old = records.value
        sessions.retain(list)
        messages.update { it.filterKeys { id -> old.any { it.id == id && current(it) } } }
        publishDirectory(list)
        records.value = list
        capabilities.keys.forEach { key -> if (list.none { key.startsWith("${it.installation}/${it.revision}/") }) capabilities.remove(key) }
        (old + list).flatMap { it.modes.keys }.distinct().forEach { source ->
            val before = old.firstOrNull { it.owns(source) }
            val after = owner(source)
            if (before?.revision != after?.revision || before?.installation != after?.installation)
                PlaybackAccounts.accessChanged(MusicProvider.of(source))
        }
    }

    private fun cleanup(id: String) {
        val retained = records.value.firstOrNull { it.id == id }
        packages.prune(id, listOfNotNull(retained?.digest, retained?.previous?.digest).toSet())
        persistence.prune(records.value)
    }

    private fun switch(recordsToKeep: List<PluginRecord>, candidate: PluginSessions.Session? = null) {
        val old = records.value
        persistence.commit(recordsToKeep)
        active = recordsToKeep.associate { it.installation to it.revision }
        old.filter { item -> recordsToKeep.none { it.installation == item.installation && it.revision == item.revision } }
            .forEach { sessions.stop(it.id) }
        candidate?.let { sessions.accept(it) }
        publish(recordsToKeep)
    }

    @Synchronized fun installReviewed(approval: PluginApproval) {
        approval.item.recheck(records.value, approval.enable)
        install(approval.item.staged, approval.enable, approval.grants)
    }

    @Synchronized fun install(staged: StagedPlugin, enable: Boolean, grants: PluginGrants) {
        val old = records.value.find { it.id == staged.manifest.id }
        pluginSpan(staged.manifest, if (old == null) PluginStage.Install else PluginStage.Update) {
            commitPackage(staged, enable, grants, old)
        }
    }

    @Synchronized fun applySynced(
        id: String, expected: PluginRecord?, staged: StagedPlugin?, modes: Map<String, SourceMode>, approved: Boolean,
    ): SyncApply {
        val old = records.value.find { it.id == id }
        if (old != expected) return SyncApply.Later
        if (staged != null) {
            require(staged.manifest.id == id)
            commitPackage(staged, false, PluginGrants(), old, modes, approved)
        } else {
            requireNotNull(old)
            if (!old.approved) {
                change(id) { it.copy(modes = modes, syncedApproval = approved) }
            } else if (old.modes != modes || !old.enabled && modes.values.any { it != SourceMode.Disabled }) {
                // Do not take a source away from another provider without a local takeover review.
                if (modes.activeOwners(records.value).values.any { it.plugin != id }) return SyncApply.Rejected
                val enable = approved && modes.values.any { it != SourceMode.Disabled }
                setEnabled(old, enable, modes)
            }
        }
        return SyncApply.Applied
    }

    private fun commitPackage(
        staged: StagedPlugin, enable: Boolean, grants: PluginGrants, old: PluginRecord?,
        syncedModes: Map<String, SourceMode>? = null, syncedApproval: Boolean? = null,
    ) {
        val id = staged.manifest.id
        grants.validate(staged.manifest)
        pluginSpan(staged.manifest, PluginStage.Verify) { packages.promote(staged, old?.signedBy) }
        // Signing and ZIP metadata do not invalidate byte-identical execution approval.
        if (old?.digest == staged.digest && old.approved) {
            // Execution approval covers the bytes. A different publisher must not
            // inherit a signer token via an identical intermediate release.
            val retain = old.services.isEmpty() || staged.samePublisherAs(old)
            val next = old.copy(origin = staged.origin, signedBy = staged.signedBy, indexUrl = staged.indexUrl,
                services = if (retain) old.services else emptyMap(),
                revision = if (retain) old.revision else old.revision + 1)
            switch(records.value.map { if (it.id == id) next else it })
            if (next.enabled != enable) enable(id, enable)
            return
        }
        val candidate = PluginRecord(staged.manifest, staged.digest, staged.signedBy, staged.origin, staged.indexUrl,
            syncedApproval == null, enable, syncedModes ?: staged.manifest.sourceModes(old?.modes, enable), grants,
            syncedApproval = syncedApproval,
            installation = old?.installation ?: pluginNonce(), revision = (old?.revision ?: 0L) + 1L,
            // Keep profiles across updates. No account is activated until the user selects it.
            logins = old?.logins.orEmpty(),
            services = if (syncedApproval == null) old?.servicesFor(staged).orEmpty() else emptyMap(),
            previous = old?.previous ?: old).restrictServiceGrants()
        try {
            if (enable) activate(candidate) else switch(selectOwners(records.value, candidate))
        } finally {
            cleanup(id)
        }
    }

    /** The current owner and data remain usable while the candidate is checked.
     * No JS, storage or network callback takes this transaction's monitor. */
    private fun activate(candidate: PluginRecord) = pluginSpan(candidate.manifest, PluginStage.Activate) {
        val validating = java.util.concurrent.atomic.AtomicBoolean(true)
        var prepared: PluginSessions.Session? = null
        try {
            val (session, registration) = sessions.prepare(candidate) { validating.get() || current(candidate) }
            prepared = session
            val next = candidate.copy(registration = registration.toString(), previous = null)
            switch(selectOwners(records.value, next), session)
            report(next, null)
        } catch (e: Throwable) {
            prepared?.stop()
            throw e
        } finally {
            validating.set(false)
        }
    }

    @Synchronized fun enableReviewed(snapshot: PluginRecord, grants: PluginGrants, owners: Map<String, ReviewedOwner>) {
        val candidate = record(snapshot.id).withReviewedGrants(snapshot, grants)
        val modes = candidate.manifest.sourceModes(candidate.modes, enable = true)
        check(owners == modes.activeOwners(records.value)) { "来源已改变，请重新确认接管" }
        require(candidate.approved || candidate.syncedApproval != null)
        setEnabled(candidate.copy(approved = true, syncedApproval = null), true, modes)
    }

    @Synchronized fun enable(id: String, value: Boolean, modes: Map<String, SourceMode>? = null) {
        val old = record(id)
        require(!value || old.approved) { "请先确认启用同步的插件" }
        setEnabled(old, value, old.manifest.sourceModes(modes ?: old.modes, value))
    }

    private fun setEnabled(old: PluginRecord, value: Boolean, selected: Map<String, SourceMode>) =
        pluginSpan(old.manifest, if (value) PluginStage.Enable else PluginStage.Disable) {
            applyEnabled(old, value, selected)
        }

    private fun applyEnabled(old: PluginRecord, value: Boolean, selected: Map<String, SourceMode>) {
        val id = old.id
        val next = old.copy(enabled = value, revision = old.revision + 1, modes = selected,
            services = old.services.mapValues { (_, binding) ->
                if (!value || selected[binding.spec.source] == SourceMode.Disabled) binding.revoke() else binding
            })
        if (!value) {
            switch(selectOwners(records.value, next))
            messages.update { it - id }
            return
        }
        try {
            activate(next)
        } catch (e: Exception) {
            if (e.pluginCancelled()) throw e
            // A previously staged (disabled) update failed its first activation.
            old.previous?.let { previous ->
                val restored = previous.copy(revision = next.revision + 1)
                switch(selectOwners(records.value, restored))
            }
            throw e
        } finally {
            cleanup(id)
        }
    }

    // A pending request has sent no bytes to this origin. Commit just its reviewed address
    // without tearing down the waiting invocation, or accepting a stale permission editor.
    @Synchronized fun reviewAddress(snapshot: PluginRecord, previous: AddressGrant?, rule: AddressGrant) {
        val live = record(snapshot.id)
        if (live.installation != snapshot.installation || live.revision != snapshot.revision ||
            live.digest != snapshot.digest || !current(live)) throw PluginFailure("cancelled", "插件或授权已变更")
        val current = live.grants.addresses[rule.origin]
        if (current == rule) return
        if (current != previous) throw PluginFailure("cancelled", "网络授权已变更")
        val grants = live.grants.copy(addresses = live.grants.addresses.changed(rule))
        grants.validate(live.manifest)
        grants.requests.value = live.grants.requests.value - rule.origin
        fun replace(list: List<PluginRecord>) = list.map { if (it.id == live.id) it.copy(grants = grants) else it }
        persistence.commit(replace(records.value))
        records.update(::replace)
        pluginResult(live.manifest, PluginStage.Permission)
    }

    @Synchronized fun change(id: String, edit: (PluginRecord) -> PluginRecord) {
        val before = record(id)
        val updated = edit(before)
        updated.grants.validate(before.manifest)
        if (updated == before) return
        val next = updated.copy(revision = before.revision + 1)
        switch(selectOwners(records.value, next))
        if (before.grants != next.grants) pluginResult(before.manifest, PluginStage.Permission)
        if (before.services != next.services) pluginResult(before.manifest, PluginStage.Service)
        if (before.selected != next.selected || before.logins.size > next.logins.size) {
            val logout = before.logins.size > next.logins.size || before.selected.keys.any { it !in next.selected }
            pluginResult(before.manifest, if (logout) PluginStage.Logout else PluginStage.Switch)
        }
        messages.update { it - id }
        if (next.dataId != before.dataId) cleanup(id)
    }

    // A profile read may finish after logout, replacement or token rotation. Never resurrect
    // its snapshot or advance the playback revision just to publish display metadata.
    @Synchronized fun updateProfile(snapshot: PluginRecord, source: String, account: String, profile: JSONObject): Boolean {
        val live = owner(source) ?: return false
        if (live.installation != snapshot.installation || live.revision != snapshot.revision ||
            !current(live) || live.active(source) != account || profile.string("userId") != account) return false
        val old = live.login(source, account) ?: return false
        val updated = live.mergeProfile(old.copy(name = profile.text("nickname").orEmpty(),
            avatar = profile.string("avatarUrl", "avatarURL", "avatar")))
        if (updated == old) return false
        fun replace(list: List<PluginRecord>) = list.map { record ->
            if (record.id != live.id) record else record.copy(logins = record.logins.map { if (it == old) updated else it })
        }
        persistence.commit(replace(records.value))
        records.update(::replace)
        return true
    }

    // Inactive profiles change no execution context. Commit all platforms atomically without
    // advancing revision, stopping playback or disturbing a concurrent account selection.
    @Synchronized fun importProfiles(verified: Map<PluginRecord, List<PluginLogin>>) {
        if (verified.isEmpty()) return
        val next = records.value.toMutableList()
        for ((owner, incoming) in verified) {
            val live = record(owner.id)
            check(owner == live && incoming.all { live.owns(it.source) && live.active(it.source) != it.account })
            val retained = live.logins.filter { old -> incoming.none { it.source == old.source && it.account == old.account } }
            next[next.indexOf(live)] = live.copy(logins = retained + incoming.map(live::mergeProfile))
        }
        persistence.commit(next)
        records.value = next
    }

    @Synchronized fun clear(id: String) {
        val old = record(id)
        switch(selectOwners(records.value, old.copy(revision = old.revision + 1)))
        messages.update { it - id }
    }

    fun removeIndex(url: String) {
        packages.remove(url)
        syncedPluginAddress(url)?.let { SyncRemovals.record(context, SyncDomain.Plugins, "index:$it") }
    }

    @Synchronized fun uninstall(id: String, synced: Boolean = false) {
        val before = record(id)
        pluginSpan(before.manifest, PluginStage.Uninstall) {
            switch(records.value.filterNot { it.id == before.id })
            messages.update { it - id }
            if (!synced) SyncRemovals.record(context, SyncDomain.Plugins, id)
            cleanup(before.id)
        }
    }
}
