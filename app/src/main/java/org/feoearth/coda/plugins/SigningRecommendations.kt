// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.res.Resources
import org.json.JSONArray
import java.security.MessageDigest

/** Host suggestions are local data, independent of a plugin's dispatch route and preset.
 * They never grant access. Only an explicitly confirmed ServiceBinding reaches the network. */
internal class SigningRecommendations(entries: JSONArray = JSONArray()) {
    private class Migration(val routePin: String, val credentialPin: String)
    private class Destination(val url: String, val migration: Migration?)

    private val endpoints = buildMap {
        for (index in 0 until entries.length()) {
            val row = entries.getJSONObject(index)
            val protocol = row.getString("protocol")
            val target = requireNotNull(signerEndpoint(row.getString("target")))
            val endpoint = requireNotNull(signerEndpoint(row.getString("endpoint")))
            val migration = row.optJSONObject("migration")?.let {
                Migration(it.getString("routePin"), it.getString("credentialPin"))
            }
            require(put(protocol to target, Destination(endpoint.toString(), migration)) == null) { "重复的签名服务推荐" }
        }
    }

    operator fun get(spec: ServiceSpec): String? = endpoints[spec.protocol to spec.target]?.url

    // A reviewed publisher migration, pinned in the application, not in plugin metadata.
    // Both pins bind protocol, target, ORIGINAL dispatch URL and the exact HTTPS successor.
    // The second additionally commits to the public client's complete built-in authorization.
    private fun scope(spec: ServiceSpec, endpoint: String) =
        listOf(spec.protocol, spec.target.toString(), spec.route.toString(), endpoint).joinToString("\n")

    private fun migration(spec: ServiceSpec, endpoint: String?): Migration? {
        val destination = endpoints[spec.protocol to spec.target] ?: return null
        if (endpoint == null || destination.url != endpoint) return null
        return destination.migration?.takeIf { Hashing.sha256Hex(scope(spec, endpoint)) == it.routePin }
    }

    fun hasMigration(spec: ServiceSpec, endpoint: String?) = migration(spec, endpoint) != null

    /** Only called after service, account, payload and network checks. Never relay a plugin header
     * to an arbitrary replacement, store it or use it as a fallback for a rejected manual token. */
    fun bundledCredential(spec: ServiceSpec, endpoint: String, header: Any?): PluginSecret? {
        if (header !is String || header.length !in 8..4103 || !header.startsWith("Bearer ")) return null
        val rule = migration(spec, endpoint) ?: return null
        if (header.drop(7).any { it.code !in 33..126 }) return null
        val pin = Hashing.sha256Hex(scope(spec, endpoint) + "\n" + header)
        if (!MessageDigest.isEqual(pin.toByteArray(), rule.credentialPin.toByteArray())) return null
        return PluginSecret(header.substring(7))
    }

    companion object {
        fun load(resources: Resources): SigningRecommendations = try {
            resources.openRawResource(R.raw.signing_recommendations).bufferedReader().use {
                SigningRecommendations(JSONArray(it.readText()))
            }
        } catch (_: Exception) {
            // Unavailable or ambiguous host data must not prevent manual configuration.
            SigningRecommendations()
        }
    }
}
