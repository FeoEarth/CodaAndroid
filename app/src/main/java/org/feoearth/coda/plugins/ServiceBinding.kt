// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject

/** One encrypted destination per installation and service. Account consent is independent of selection. */
internal data class ServiceBinding(
    val spec: ServiceSpec,
    val digest: String,
    val endpoint: String,
    val token: PluginSecret?,
    val anonymous: Boolean = false,
    val accounts: Set<String> = emptySet(),
) {
    // Excluded from equality, encrypted storage and diagnostic strings.
    val challenges = SignerChallenges()

    fun withConsent(anonymous: Boolean, accounts: Set<String>) =
        copy(anonymous = anonymous, accounts = accounts.toSet()).also { it.challenges.inherit(challenges, accounts) }

    fun revoke() = withConsent(anonymous = false, accounts = emptySet())
    fun encode() = JSONObject().put("id", spec.id).put("digest", digest)
        .put("source", spec.source).put("protocol", spec.protocol).put("route", spec.route.toString())
        .put("target", spec.target.toString()).put("endpoint", endpoint).put("token", token?.value)
        .put("anonymous", anonymous).put("accounts", JSONArray(accounts.toList()))

    companion object {
        // Older installs may have stored the pasted scheme. Never silently
        // downgrade a corrupt credential to an approved tokenless request.
        private fun restore(
            row: JSONObject, spec: ServiceSpec, digest: String, endpoint: String,
            anonymous: Boolean = false, accounts: Set<String> = emptySet(),
        ): ServiceBinding? {
            val token = if (row.isNull("token")) null else {
                val raw = row.opt("token") as? String ?: return null
                try { PluginSecret(serviceToken(raw)) } catch (_: IllegalArgumentException) { return null }
            }
            return ServiceBinding(spec, digest, endpoint, token, anonymous, accounts)
        }

        fun read(manifest: PluginManifest, doc: JSONObject, profiles: List<PluginLogin>): Map<String, ServiceBinding> {
            val digest = doc.getString("digest")
            val rows = doc.optJSONArray("services")
            if (rows == null) {
                // The oldest record had a single configuration slot and no scoped grants.
                val spec = manifest.services.singleOrNull()?.takeIf { it.protocol == "sodam@1" }
                val endpoint = if (spec != null && doc.optLong("serviceRevision", 0) > 0)
                    signerEndpoint(doc.optString("endpoint")) else null
                if (endpoint == null || spec == null) return emptyMap()
                val binding = restore(doc, spec, digest, endpoint.toString()) ?: return emptyMap()
                return mapOf(spec.id to binding)
            }
            return rows.objects().mapNotNull { row ->
                val spec = manifest.services.singleOrNull { it.id == row.opt("id") } ?: return@mapNotNull null
                if (row.opt("digest") != digest || row.opt("source") != spec.source ||
                    row.opt("protocol") != spec.protocol || row.opt("route") != spec.route.toString() ||
                    row.opt("target") != spec.target.toString()) return@mapNotNull null
                val endpoint = signerEndpoint(row.optString("endpoint")) ?: return@mapNotNull null
                val ids = row.optJSONArray("accounts")
                val approved = when {
                    ids != null -> (0 until ids.length()).mapNotNull { ids.opt(it) as? String }.toSet()
                    !row.has("accounts") -> setOfNotNull(row.opt("account") as? String)
                    else -> emptySet()
                }
                val accounts = profiles.filter { it.source == spec.source && it.account in approved }
                    .mapTo(mutableSetOf()) { it.account }
                val binding = restore(row, spec, digest, endpoint.toString(), row.opt("anonymous") == true, accounts)
                    ?: return@mapNotNull null
                spec.id to binding
            }.toMap()
        }
    }
}

internal fun StagedPlugin.samePublisherAs(previous: PluginRecord) = previous.approved && previous.id == manifest.id &&
    previous.signedBy == signedBy && previous.indexUrl == indexUrl && (indexUrl != null || previous.origin == origin)

/** A preset is only a suggestion. Never move a stored token when that suggestion changes. */
internal fun PluginRecord.servicesFor(staged: StagedPlugin): Map<String, ServiceBinding> {
    if (!staged.samePublisherAs(this)) return emptyMap()
    return staged.manifest.services.mapNotNull { spec ->
        val binding = services[spec.id] ?: return@mapNotNull null
        if (binding.digest != digest || binding.spec.copy(preset = spec.preset) != spec) return@mapNotNull null
        val next = binding.copy(spec = spec, digest = staged.digest)
        next.challenges.inherit(binding.challenges, next.accounts)
        spec.id to next
    }.toMap()
}

internal fun PluginRecord.restrictServiceGrants(): PluginRecord {
    if (services.isEmpty()) return this
    return copy(services = services.mapValues { (_, binding) ->
        if (owns(binding.spec.source) && allowsService(binding)) binding else binding.revoke()
    })
}
