// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Android extension for a single HTTPS resource. Never sign arbitrary origins or arbitrary headers. */
internal object HttpSignatureContract {
    private val queryKeys = setOf("q", "cursor", "count")

    fun validate(spec: ServiceSpec, payload: ByteArray, credentials: Map<String, String>): Boolean {
        val text = payload.decodeToString(throwOnInvalidSequence = true)
        val doc = JSONObject(text)
        val raw = doc.pluginString("url")
        val url = requireNotNull(raw.toHttpUrlOrNull())
        require(raw == url.toString() && url.newBuilder().query(null).build() == spec.target)
        require(url.querySize == url.queryParameterNames.size && queryKeys.containsAll(url.queryParameterNames))
        val method = doc.pluginString("method")
        val body = doc.get("body") as String
        val headers = doc.getJSONObject("headers")
        val account = headers.has("Cookie")
        val stamp = doc.get("ts_ms")
        require(stamp is Long && stamp in 1_000_000_000_000L..9_999_999_999_999L)
        require(method == "GET" && body.isEmpty() || account && method == "POST")
        fun quote(value: String) = JSONObject.quote(value).replace("\\/", "/")
        val fields = if (account) {
            val cookie = requireNotNull(credentials["cookie"])
            require(cookie.isNotBlank() && cookie.length <= 16384 && cookie.all { it.code in 32..126 })
            """{"Cookie":${quote(cookie)}}"""
        } else "{}"
        require(text == """{"url":${quote(raw)},"method":"$method","body":${quote(body)},"headers":$fields,"ts_ms":$stamp}""")
        return account
    }

    fun result(bytes: ByteArray): ByteArray = try {
        require(bytes.size in 1..32768)
        val signature = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true)).get("signature") as String
        require(signature.length in 1..16384 && signature.all { it.code in 33..126 })
        JSONObject().put("signature", signature).toString().toByteArray()
    } catch (_: Exception) {
        signerFailure("signer-protocol")
    }
}
