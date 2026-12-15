// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.*
import kotlinx.coroutines.CompletableDeferred

internal enum class InstallMode { Enable, Individual, Disabled }

/** Snapshot exactly what the user reviewed. Approval never crosses an install, author or owner change. */
internal class PreparedPlugin(val staged: StagedPlugin, installed: List<PluginRecord>) {
    val manifest = staged.manifest
    val previous = installed.singleOrNull { it.id == manifest.id }
    val identical = previous?.takeIf { it.approved && it.digest == staged.digest }
    val unchanged = identical?.let { it.signedBy == staged.signedBy && it.origin == staged.origin &&
        it.indexUrl == staged.indexUrl } == true
    val modes = manifest.sourceModes(previous?.modes, enable = true)
    private val owners = modes.activeOwners(installed)
    val takeover = owners.filterValues { it.plugin != manifest.id }.mapValues { it.value.plugin }
    val additions = previous?.let { manifest.newAccessSince(it.manifest) }.orEmpty()
    val samePublisher = previous != null && staged.samePublisherAs(previous)
    val defaults = when {
        identical != null -> identical.grants
        previous == null -> PluginHub.defaults(manifest)
        samePublisher -> previous.grants.retained(manifest, previous.manifest)
        else -> PluginGrants(deniedFeatures = previous.grants.deniedFeatures + PluginHub.activeFeatures(manifest),
            addresses = previous.grants.addresses.refusals())
    }
    init {
        require(previous?.signedBy == null || previous.signedBy == staged.signedBy) { "作者密钥变更或缺少签名" }
    }

    fun recheck(list: List<PluginRecord>, enable: Boolean) {
        val current = list.singleOrNull { it.id == manifest.id }
        check(current?.installation == previous?.installation && current?.revision == previous?.revision &&
            current?.digest == previous?.digest && current?.signedBy == previous?.signedBy &&
            current?.grants == previous?.grants &&
            current?.origin == previous?.origin && current?.indexUrl == previous?.indexUrl &&
            (!enable || owners == modes.activeOwners(list))) { "插件、授权或来源已改变，请重新审核" }
    }
}

internal data class InstallIssue(val message: Int, val name: String? = null)

internal data class PluginApproval(val item: PreparedPlugin, val enable: Boolean, val grants: PluginGrants)

internal class PluginDecision(val item: PreparedPlugin) {
    var included by mutableStateOf(true)
    var enable by mutableStateOf(item.previous?.enabled ?: true)
    var grants by mutableStateOf(item.defaults)
    var confirmedOwner by mutableStateOf(false)
    var reviewed by mutableStateOf(false)
}

/** Each staged directory has one owner until this transaction finishes or is cancelled. */
internal class PluginBatch(val items: List<PreparedPlugin>) {
    val decisions = items.map(::PluginDecision)
    val result = CompletableDeferred<List<PluginApproval>?>()
    val updating = items.all { it.previous != null }
    val id = pluginNonce()
    var mode by mutableStateOf(if (items.size == 1) InstallMode.Individual else InstallMode.Enable)
        private set
    var editing by mutableIntStateOf(if (items.size == 1) 0 else -1)
    val selected get() = decisions.filter { it.included }
    val current get() = decisions.getOrNull(editing)

    fun choose(next: InstallMode) {
        if (mode == next && next == InstallMode.Individual) {
            editing = decisions.indexOfFirst { it.included && !it.reviewed }
            return
        }
        mode = next
        selected.forEach { d ->
            d.enable = when (next) {
                InstallMode.Disabled -> false
                InstallMode.Individual -> d.enable
                InstallMode.Enable -> true
            }
            d.reviewed = false
        }
        editing = if (next == InstallMode.Individual) decisions.indexOfFirst { it.included } else -1
    }

    fun permit(name: String, allow: Boolean) {
        selected.filter { it.item.identical == null && name in it.item.manifest.permissions }.forEach {
            it.grants = it.grants.withPermission(name, allow)
            it.reviewed = false
        }
    }

    fun grantDeclaredNetwork() {
        selected.filter { it.item.identical == null }.forEach {
            it.grants = it.grants.withDeclaredNetwork(it.item.manifest)
            it.reviewed = false
        }
    }

    fun next(skip: Boolean = false) {
        current?.apply { included = !skip; reviewed = true }
        editing = if (mode == InstallMode.Individual) decisions.indexOfFirst { it.included && !it.reviewed } else -1
    }

    val issue: InstallIssue? get() {
        val set = selected
        if (set.isEmpty()) return InstallIssue(R.string.install_select)
        val sources = mutableSetOf<String>()
        for (choice in set) {
            if (choice.enable) {
                if (choice.item.modes.any { (id, mode) -> mode != SourceMode.Disabled && !sources.add(id) }) return InstallIssue(R.string.install_conflict)
                if (choice.item.takeover.isNotEmpty() && !choice.confirmedOwner)
                    return InstallIssue(R.string.install_check_owner, choice.item.manifest.name)
            }
        }
        if (mode == InstallMode.Individual && items.size > 1 && set.any { !it.reviewed }) return InstallIssue(R.string.install_remaining)
        return null
    }

    fun confirm(installOnly: Boolean = false) {
        if (installOnly) choose(InstallMode.Disabled)
        if (issue != null) return
        result.complete(selected.map { choice ->
            val grants = when {
                choice.enable -> choice.grants
                choice.item.previous != null -> choice.item.defaults
                else -> PluginGrants()
            }
            PluginApproval(choice.item, choice.enable, grants)
        })
    }
}
