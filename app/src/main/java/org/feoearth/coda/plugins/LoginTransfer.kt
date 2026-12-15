// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject

/** Swift MusicAccountManager.LoginTransfer v1. The clipboard is untrusted and JSONTokener
 * accepts comments, bare keys and duplicate identities. Parse strictly before touching a plugin. */
internal object LoginTransfer {
    private const val limit = 5_000_000
    private val source = Regex("[a-z0-9._-]{1,64}")

    // v1 decodes this field as a closed Codable enum, unlike the dynamic provider id.
    private val membershipLabels = setOf("会员状态未知", "非会员", "汽水会员", "波点会员", "波点大会员", "音乐包",
        "黑胶VIP", "黑胶SVIP", "绿钻", "豪华绿钻", "超级会员", "VIP会员", "豪华VIP", "超级VIP")
    private val nonPortable = setOf("devicebindingkey", "devicekey", "deviceprivatekey", "privatekey",
        "signingkey", "signertoken", "signingservicetoken", "networkgrants", "pkceverifier", "codeverifier")

    private fun portable(name: String): Boolean =
        name.lowercase().filter(Char::isLetterOrDigit) !in nonPortable

    fun validIdentity(provider: String, id: String) =
        source.matches(provider) && id.isNotBlank() && id != "0" && id.length <= 512 && id.none(Char::isISOControl)

    fun importedFields(fields: JSONObject, id: String): Map<String, String> {
        require(fields.keys().asSequence().all { portable(it) && fields.get(it) is String })
        return accountFields(fields, id)
    }

    private fun JsonReader.value(depth: Int): Any {
        require(depth <= 4)
        return when (peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().also {
                beginObject()
                while (hasNext()) {
                    val name = nextName()
                    require(!it.has(name) && it.length() < 2048 && name.isNotBlank())
                    it.put(name, value(depth + 1))
                }
                endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().also {
                require(depth == 1)
                beginArray()
                while (hasNext()) {
                    require(it.length() < 100)
                    it.put(value(depth + 1))
                }
                endArray()
            }
            JsonToken.STRING -> nextString()
            JsonToken.NUMBER -> nextString().let { it.toLongOrNull() ?: it.toDouble().also { n -> require(n.isFinite()) } }
            JsonToken.NULL -> { nextNull(); JSONObject.NULL }
            else -> error("invalid field")
        }
    }

    fun decode(text: String): List<PluginLogin> {
        require(text.length <= limit && text.toByteArray().size <= limit)
        val doc = JsonReader(text.reader()).use {
            (it.value(0) as JSONObject).also { _ -> require(it.peek() == JsonToken.END_DOCUMENT) }
        }
        require(doc.opt("format") == "coda-login" && doc.opt("version") == 1L)
        val accounts = doc.getJSONArray("accounts")
        require(accounts.length() in 1..100)
        val seen = hashSetOf<String>()
        return List(accounts.length()) { i ->
            val row = accounts.getJSONObject(i)
            val provider = row.get("provider") as String
            val id = row.get("userID") as String
            require(validIdentity(provider, id))
            require(row.get("id") == "$provider:$id" && seen.add("$provider:$id"))
            val credentials = importedFields(row.getJSONObject("credentials"), id)
            val membership = if (row.isNull("membership")) null else row.getJSONObject("membership").let {
                val label = it.get("membership") as String
                require(label in membershipLabels && it.get("checkedAt") is Number)
                JSONObject().put("membership", label).put("checkedAt", it.get("checkedAt")).toString()
            }
            val avatar = if (row.isNull("avatarURL")) null else row.get("avatarURL") as String
            PluginLogin(provider, id, row.get("nickname") as String, avatar,
                PluginSecret(JSONObject(credentials).toString()), membership)
        }
    }

    fun encode(items: List<PluginLogin>): String {
        require(items.size in 1..100)
        val entries = items.map { item ->
            val fields = accountFields(JSONObject(item.credentials.value), item.account)
            JSONObject().put("id", "${item.source}:${item.account}").put("provider", item.source)
                .put("userID", item.account).put("nickname", item.name).put("avatarURL", item.avatar)
                .put("credentials", JSONObject(fields)).put("membership", item.membership?.let(::JSONObject))
        }
        return JSONObject().put("format", "coda-login").put("version", 1).put("accounts", JSONArray(entries))
            .toString(2).also { require(it.toByteArray().size <= limit) }
    }

    // Swift uses [String: String]. Preserve existing strings (including leading zeros).
    fun accountFields(raw: JSONObject, account: String): Map<String, String> {
        require(account.isNotBlank() && account != "0" && raw.length() in 1..2048)
        val fields = raw.keys().asSequence().filter(::portable).filterNot(raw::isNull).associateWith {
            require(it.isNotBlank() && it.none(Char::isISOControl))
            raw.get(it).toString()
        }.toMutableMap()
        require(fields.any { (key, value) -> key != "userid" && value.isNotBlank() })
        require(fields["userid"].isNullOrEmpty() || fields["userid"] == account)
        fields["userid"] = account
        return fields
    }
}
