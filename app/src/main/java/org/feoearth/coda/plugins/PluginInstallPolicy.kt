// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

// The inspected flag also includes scripts mentioning openPage. Only a manifest change counts as a new permission request.
private fun PluginManifest.declaresLoginPage() =
    "net" in permissions && "ui.web" in permissions && sources.any { "auth@1" in it.requires } &&
        toJson().optJSONObject("android")?.opt("interactiveLogin") == true

/** Used for new packages or an explicit request when enabling. Updates use retained grants instead. */
internal fun PluginManifest.recommendedGrants(base: PluginGrants = PluginGrants()) = base.copy(
    permissions = permissions,
    loginPage = base.loginPage && "net" in permissions && "ui.web" in permissions,
    dynamicMedia = "net" in permissions && "playback" !in base.deniedFeatures &&
        sources.any { "playback.audio@1" in it.requires },
).withDeclaredNetwork(this)

internal fun PluginGrants.withFeature(feature: String, allow: Boolean) = copy(
    deniedFeatures = deniedFeatures.checked(feature, !allow),
    dynamicMedia = dynamicMedia && (feature != "playback" || allow),
)

internal fun PluginGrants.withPermission(name: String, allow: Boolean): PluginGrants {
    val changed = copy(permissions = permissions.checked(name, allow))
    return when {
        name == "net" && !allow -> changed.copy(loginPage = false, dynamicMedia = false,
            hosts = emptySet(), addresses = addresses.refusals())
        name == "ui.web" && !allow -> changed.copy(loginPage = false)
        else -> changed
    }
}

internal fun Set<String>.checked(key: String, checked: Boolean) = if (checked) this + key else this - key

/** The default review shows additions only. A changed version, a smaller scope or a script hint is not a request. */
internal fun PluginManifest.newAccessSince(old: PluginManifest): Set<Int> = buildSet {
    (permissions - old.permissions).mapTo(this, ::permissionResource)
    if ("secrets" in permissions && !old.secrets.containsAll(secrets)) add(R.string.network_permission_secrets)
    if (declaresLoginPage() && !old.declaresLoginPage()) add(R.string.network_login_page)
    if ("net" in permissions) {
        val before = old.extensions.network
        val after = extensions.network
        if ("*" in hosts && "*" !in old.hosts) add(R.string.network_all_domains)
        for (host in hosts - old.hosts - "*") {
            if (SourceAddresses.localName(host)) add(R.string.install_local)
            else if (!old.hosts.coversHost(host)) add(R.string.install_hosts)
        }
        if (!before.local.containsAll(after.local)) add(R.string.install_local)
        for (origin in after.declared - before.declared) {
            val url = networkOrigin(origin) ?: continue
            when {
                origin in after.local || SourceAddresses.localName(url.host) -> add(R.string.install_local)
                !url.isHttps -> add(R.string.install_http)
                !old.hosts.coversHost(url.host) -> add(R.string.install_hosts)
            }
        }
        if (!before.audio.containsAll(after.audio)) add(R.string.install_audio)
        if (!old.services.containsAll(services)) add(R.string.install_service)
    }
    val former = old.sources.associate { it.id to it.requires }
    if (sources.any { it.id !in former }) add(R.string.install_sources)
    if (sources.any { !former[it.id].orEmpty().containsAll(it.requires) }) add(R.string.install_features)
}
