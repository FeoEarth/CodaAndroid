// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

internal data class NetworkTargets(
    val declared: Set<String> = emptySet(),
    val audio: Set<String> = emptySet(),
    val inferred: Set<String> = emptySet(),
    val local: Set<String> = emptySet(),
) {
    val all get() = declared + audio + inferred + local

    companion object {
        private val authority = Regex("""(?i)\bhttps?://(?:[a-z0-9.-]{1,253}|\[[0-9a-f:.]{2,45}])(?::[0-9]{1,5})?(?=[/?#"'\x60\s]|$)""")

        fun inspect(json: JSONObject, script: String, services: List<ServiceSpec>): NetworkTargets {
            val declared = linkedSetOf<String>()
            val media = linkedSetOf<String>()
            val local = linkedSetOf<String>()
            val hints = linkedSetOf<String>()
            val networks = listOfNotNull(json.optJSONObject("network"),
                json.optJSONObject("android")?.optJSONObject("network"))
            fun read(field: String, into: MutableSet<String>, http: Boolean = false) {
                for (network in networks) {
                    val list = network.optJSONArray(field) ?: continue
                    for (i in 0 until minOf(64, list.length())) {
                        val raw = list.opt(i) as? String ?: continue
                        val url = networkOrigin(raw, if (http) "http" else "https") ?: continue
                        if (http && url.isHttps) continue
                        if (field == "local" && SourceAddresses.literal(url.host)?.let { !SourceAddresses.lan(it) } == true) continue
                        into += url.originKey()
                    }
                }
            }
            read("origins", declared)
            read("http", declared, true)
            read("local", local)
            read("mediaHttp", media, true)
            val patterns = mutableSetOf<String>()
            json.optJSONArray("hosts")?.let { list ->
                for (i in 0 until list.length()) {
                    val host = list.getString(i)
                    if (host.isOriginDeclaration()) networkOrigin(host, "https")?.let { declared += it.originKey() }
                    else {
                        patterns += host.lowercase()
                        val target = networkOrigin(host, "https") ?: continue
                        if (SourceAddresses.localName(target.host)) local += target.originKey()
                    }
                }
            }
            // Never evaluate a script, infer a credential grant or retain paths and parameters.
            val seen = mutableSetOf<String>()
            for (match in authority.findAll(script).take(512)) {
                if (!seen.add(match.value)) continue
                val url = networkOrigin(match.value) ?: continue
                if (services.any { it.route.originKey() == url.originKey() }) continue
                if (!url.isHttps || url.port != 443 || SourceAddresses.localName(url.host) ||
                    SourceAddresses.literal(url.host) != null || !patterns.coversHost(url.host)) hints += url.originKey()
                if (hints.size >= 32) break
            }
            return NetworkTargets(declared, media, hints - declared - media - local, local)
        }
    }
}

internal fun String.isOriginDeclaration() = "://" in this || ':' in this && SourceAddresses.literal(this) == null

/** Only grants explicit public declarations. Neither inference nor an unrestricted host is consent. */
internal fun PluginGrants.withDeclaredNetwork(manifest: PluginManifest): PluginGrants {
    if ("net" !in manifest.permissions) return this
    val targets = manifest.extensions.network
    val playback = manifest.sources.any { "playback.audio@1" in it.requires }
    val next = addresses.toMutableMap()
    val reserved = manifest.services.flatMap { service ->
        listOfNotNull(service.route, service.preset?.let { networkOrigin(it) })
    }
    val serviceOnly = reserved.map { it.host }.toSet() - manifest.services.map { it.target.host }
    val reservedOrigins = reserved.map { it.originKey() }.toSet()
    for (origin in targets.declared + targets.audio) {
        if (origin in targets.local || origin in reservedOrigins) continue
        val url = networkOrigin(origin) ?: continue
        if (!SourceAddresses.domain(url.host) && SourceAddresses.literal(url.host)?.let(SourceAddresses::publicAddress) != true) continue
        val old = next[origin]
        if (old?.publicAccess == false || old?.localIp != null) continue
        val audio = old?.audio ?: true.takeIf { playback && origin in targets.audio }
        if (origin in targets.declared) {
            next[origin] = AddressGrant.allow(url, audio).copy(cleartext = old?.cleartext ?: true.takeUnless { url.isHttps },
                credentials = old?.credentials == true)
        } else if (audio == true) next[origin] = (old ?: AddressGrant(origin)).copy(audio = true)
    }
    val publicHosts = manifest.hosts.filter { it !in serviceOnly && SourceAddresses.domain(it.removePrefix("*.")) }
    return copy(permissions = permissions + "net", hosts = hosts + publicHosts, addresses = next)
}

internal fun PluginGrants.retained(manifest: PluginManifest, previous: PluginManifest): PluginGrants {
    val permissions = permissions.intersect(manifest.permissions).let {
        // Secret access covers every named slot. A larger set requires a new choice.
        if (previous.secrets.containsAll(manifest.secrets)) it else it - "secrets"
    }
    val added = PluginFeatures.available(manifest, null) - PluginFeatures.available(previous, null)
    val keep = copy(permissions = permissions, hosts = hosts.intersect(manifest.hosts),
        deniedFeatures = deniedFeatures + added)
    if ("net" !in permissions) return keep.withPermission("net", false)
    val media = manifest.sources.any { "playback.audio@1" in it.requires }
    val old = previous.extensions.network
    val next = manifest.extensions.network
    val removed = (old.declared + old.local) - next.declared - next.local
    val retained = addresses.refusals().toMutableMap()
    for ((origin, value) in addresses) {
        val audio = value.audio?.takeIf { !it || media && (origin !in old.audio || origin in next.audio) }
        if (origin in removed) {
            if (audio == true && value.localIp == null && value.publicAccess != false)
                retained[origin] = AddressGrant(origin, audio = true, cleartext = value.cleartext?.takeUnless { it })
        } else {
            val rule = value.copy(audio = audio)
            if (rule != AddressGrant(origin)) retained[origin] = rule
        }
    }
    return keep.copy(addresses = retained,
        dynamicMedia = dynamicMedia && media && "playback" !in keep.deniedFeatures,
        loginPage = loginPage && "ui.web" in permissions && manifest.sources.any { "auth@1" in it.requires })
}
