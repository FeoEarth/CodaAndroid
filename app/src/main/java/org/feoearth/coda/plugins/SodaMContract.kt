// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Protocol checks are independent of publisher, plugin id, package version and destination. */
internal object SodaMContract {
    private val search = setOf("search/track", "search/artist", "search/playlist", "search/album")
    private val writes = setOf(
        "track_v2", "feed/mode", "feed/radio/tracks", "feed/song-tab",
        "me/playlist", "me/playlist/delete", "me/playlist/update", "me/playlist/media/append",
        "me/playlist/media/delete",
    ) + listOf("media", "playlist", "album", "artist").flatMap { listOf("me/collection/$it", "me/collection/$it/delete") }
    private val cookieNames = setOf(
        "sessionid", "sessionid_ss", "sid_guard", "sid_tt", "uid_tt", "uid_tt_ss",
        "ssid_ucp_v1", "session_tlb_tag", "passport_csrf_token", "passport_csrf_token_default",
    )
    private val versionPattern = Regex("""[0-9]{1,3}(?:\.[0-9]{1,3}){2}""")
    private val buildPattern = Regex("[0-9]{1,12}")
    private val fixedHeaders = mapOf(
        "x-luna-background-type" to "foreground",
        "x-luna-is-background-req" to "0", "x-luna-is-local-user" to "1",
    )
    private val fixedQuery = mapOf(
        "aid" to "386088", "app_name" to "luna_pc", "region" to "cn", "geo_region" to "cn",
        "os_region" to "cn", "sim_region" to "", "cdid" to "",
        "channel" to "official", "build_mode" to "master",
        "network_carrier" to "", "ac" to "wifi", "tz_name" to "Asia/Shanghai", "resolution" to "",
        "device_platform" to "windows", "device_type" to "Windows", "os_version" to "Windows 11",
    )

    /** Anonymous authorization only accepts the exact GET search schema, with no cookie or body. */
    fun validate(origin: HttpUrl, payload: ByteArray, credentials: Map<String, String>): Boolean {
        val prefix = origin.toString() + "luna/pc/"
        val text = payload.decodeToString(throwOnInvalidSequence = true)
        val envelope = document(text)
        verify(envelope.length() == 5)
        val stamp = envelope.opt("ts_ms")
        verify(stamp is Long && stamp in 1_000_000_000_000L..9_999_999_999_999L)
        val raw = envelope.opt("url") as? String ?: deny()
        val path = raw.substringBefore('?').removePrefix(prefix)
        val isSearch = path in search
        verify(raw.startsWith(prefix) && (isSearch || path in writes))
        val method = if (isSearch) "GET" else "POST"
        verify(envelope.opt("method") == method)
        val version = checkQuery(raw.toHttpUrlOrNull() ?: deny(), stamp as Long, isSearch)
        val body = envelope.opt("body") as? String ?: deny()
        val headers = envelope.optJSONObject("headers") ?: deny()
        val agent = headers.opt("User-Agent") as? String ?: deny()
        val lead = "LunaPC/$version("
        verify(agent.startsWith(lead) && agent.endsWith(")") &&
            buildPattern.matches(agent.removePrefix(lead).dropLast(1)))
        val expected = linkedMapOf("User-Agent" to agent).apply { putAll(fixedHeaders) }
        val withAccount = headers.has("Cookie")
        if (withAccount) expected["Cookie"] = accountCookie(credentials)
        if (isSearch) {
            verify(body.isEmpty())
        } else {
            verify(withAccount && body.startsWith('{') && body.endsWith('}'))
            checkBody(path, document(body))
            expected["Content-Type"] = "application/json; charset=utf-8"
            expected["X-SS-STUB"] = Hashing.md5UpperHex(body.toByteArray())
        }
        // Android's JSON parser accepts duplicate keys, trailing documents and non-JSON
        // syntax. Match the exact JSON.stringify envelope before forwarding the original bytes.
        fun quote(value: String) = JSONObject.quote(value).replace("\\/", "/")
        val fields = expected.entries.joinToString(",", "{", "}") { quote(it.key) + ":" + quote(it.value) }
        verify(text == """{"url":${quote(raw)},"method":"$method","body":${quote(body)},"headers":$fields,"ts_ms":$stamp}""")
        return withAccount
    }

    /** Only the values consumed by the reviewed JS cross back to the worker.
     * A custom service may echo its own authorization headers or diagnostics. */
    fun result(bytes: ByteArray): ByteArray {
        try {
            require(bytes.size in 1..262_144)
            val json = document(bytes.decodeToString(throwOnInvalidSequence = true))
            if (json.opt("ok") == false && json.optString("code") == "RATE_LIMITED") PluginSignerRoute.checkStatus(429)
            require(json.opt("ok") != false)
            val result = JSONObject()
            for (section in listOfNotNull(json, json.optJSONObject("headers"))) {
                for (key in section.keys().asSequence().filterIsInstance<String>()) {
                    val field = key.lowercase()
                    if (field == "x-helios" || field == "x-medusa") result.put(field, section.opt(key))
                }
            }
            for (name in listOf("x-helios", "x-medusa")) {
                val value = result.opt(name) as? String
                require(!value.isNullOrBlank() && value.length <= 16_384 && value.all { it.code in 32..126 })
            }
            for (name in listOf("ms_token", "a_bogus")) {
                val value = json.opt(name) as? String ?: continue
                if (value.isNotEmpty()) result.put(name, value)
            }
            return result.toString().toByteArray()
        } catch (error: Exception) {
            if (error is PluginFailure && error.code == "rate-limited") throw error
            signerFailure("signer-protocol")
        }
    }

    private fun document(text: String): JSONObject {
        val frame = CodaWire.array("[$text]")
        verify(frame.length() == 1)
        return frame.getJSONObject(0)
    }

    private fun checkBody(path: String, body: JSONObject) {
        val required = when (path) {
            "track_v2" -> setOf("track_id", "media_type", "queue_type", "scene_name")
            "feed/mode" -> emptySet()
            "feed/radio/tracks" -> setOf("played_media", "radio_id", "cursor", "flow_type", "trigger_info")
            "feed/song-tab" -> setOf("played_media", "did_first_use_time", "is_first_request",
                "is_did_first_request", "feed_counts")
            "me/playlist" -> setOf("name", "is_private")
            "me/playlist/delete" -> setOf("playlist_ids")
            "me/playlist/update" -> setOf("playlist_id", "name")
            "me/playlist/media/append", "me/playlist/media/delete" -> setOf("playlist_id", "media")
            "me/collection/media" -> setOf("media", "scene")
            "me/collection/media/delete" -> setOf("media")
            else -> setOf(path.removeSuffix("/delete").substringAfterLast('/') + "_ids")
        }
        val extra = if (path == "feed/song-tab" && body.has("feed_preference")) 1 else 0
        verify(required.all(body::has) && body.length() == required.size + extra)
    }

    private fun checkQuery(url: HttpUrl, stamp: Long, search: Boolean): String {
        verify(url.fragment == null)
        val version = url.queryParameter("version_name") ?: deny()
        verify(versionPattern.matches(version) && buildPattern.matches(url.queryParameter("version_code") ?: deny()))
        val fields = fixedQuery + mapOf("device_id" to "$stamp", "iid" to "${stamp + 1}", "fp" to "$stamp")
        verify(fields.all { (k, value) -> url.queryParameter(k) == value })
        if (search) {
            verify(url.queryParameter("count") == "20" && url.queryParameter("q") != null &&
                url.queryParameter("cursor") != null)
        }
        verify(url.querySize == fields.size + 2 + if (search) 3 else 0)
        return version
    }

    private fun accountCookie(credentials: Map<String, String>): String {
        fun valid(value: String) = value.length in 1..4096 && value.none { it <= ' ' || it.isWhitespace() || it == ';' || it.code == 127 }
        val session = credentials["sessionid"] ?: deny()
        verify(valid(session) && !credentials["userid"].isNullOrBlank())
        val values = sortedMapOf<String, String>()
        for (part in credentials["cookie"].orEmpty().split(';')) {
            val name = part.substringBefore('=').trim()
            val value = part.substringAfter('=', "").trim()
            if (name in cookieNames && valid(value)) values[name] = value
        }
        if ("sessionid" in values) verify(values["sessionid"] == session)
        return if (values.isEmpty()) "sessionid=$session;" else values.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun verify(condition: Boolean) { if (!condition) deny() }
    private fun deny(): Nothing = throw PluginFailure("permission-denied", "SodaM 签名请求不符合服务授权范围")
}
