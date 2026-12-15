// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

/** Cookie-map protocol. The profile can supply the missing user ID after QR login.
 * Renewals are scoped to the original login and used only for account status reads. */
internal object CookieSession {
    fun restore(fields: Map<String, String>, account: String) =
        if (!fields["MUSIC_U"].isNullOrBlank() && fields["userid"].isNullOrBlank())
            fields + ("userid" to account) else fields

    fun renewal(fields: Map<String, String>, account: String, raw: String): Map<String, String> {
        val token = fields["MUSIC_U"]?.takeIf { it.isNotBlank() } ?: return fields
        val saved = runCatching { JSONObject(raw) }.getOrNull() ?: return fields
        if (fields["userid"] != account || saved.opt("binding") != Hashing.sha256Hex(token)) return fields
        val cookies = saved.optJSONObject("cookies") ?: return fields
        fun cookie(name: String) = (cookies.opt(name) as? String)?.takeIf { value ->
            value.length in 1..4096 && value.all { it.code in 33..126 && it !in ";,\"" }
        }
        val renewed = cookie("MUSIC_U") ?: return fields
        return fields.toMutableMap().apply {
            put("MUSIC_U", renewed)
            cookie("__csrf")?.let { put("__csrf", it) }
        }
    }
}
