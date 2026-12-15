// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Suggestions live only as long as the reviewed grant instance, never in logs or backups.
 * Grant instances with identical contents may belong to different installations. */
internal object NetworkRequests {
    fun pending(grants: PluginGrants): StateFlow<Set<String>> = grants.requests.asStateFlow()

    fun blocked(grants: PluginGrants?, raw: String) {
        if (grants == null || "net" !in grants.permissions) return
        val target = networkOrigin(raw) ?: return
        val origin = target.originKey()
        val rule = grants.addresses[origin]
        if (rule?.publicAccess == false && rule.localIp == null || rule?.cleartext == false) return
        grants.requests.update { if (origin in it) it else (it.takeLastOrigins() + origin) }
    }

    private fun Set<String>.takeLastOrigins() = if (size < 16) this else drop(1).toSet()
}
