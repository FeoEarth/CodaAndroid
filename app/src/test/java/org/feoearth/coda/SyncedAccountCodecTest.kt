// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SyncedAccountCodecTest {
    private val user = "007"
    private val id = "test.dynamic:$user"
    private fun apple() = JSONObject().put("provider", "test.dynamic").put("userID", user)
        .put("nickname", "Music").put("credentials", JSONObject().put("session", "sample/path"))

    @Test fun swiftDigestRestoresMissingUseridAndIgnoresDisplayMetadata() {
        val value = apple()
        val expected = Hashing.sha256Hex("""{"session":"sample\/path","userid":"007"}""")
        assertEquals(expected, SyncedAccountCodec.digest(value))
        value.put("nickname", "New").put("avatarURL", "https://example.org/avatar")
        value.getJSONObject("credentials").put("userid", user)
        assertEquals(expected, SyncedAccountCodec.digest(value))
        value.getJSONObject("credentials").put("session", "changed")
        assertNotEquals(expected, SyncedAccountCodec.digest(value))
    }

    @Test fun rejectsMismatchedIdentitiesAndDeviceOnlyFieldsBeforeValidation() {
        assertNull(SyncedAccountCodec.decode("other:$user", apple()))
        assertNull(SyncedAccountCodec.decode("test.dynamic:0", apple().put("userID", "0")))
        for ((key, field) in listOf("userid" to "other", "token" to 123, "devicePrivateKey" to "invalid")) {
            val value = apple()
            value.getJSONObject("credentials").put(key, field)
            assertNull(SyncedAccountCodec.decode(id, value))
        }
    }

    @Test fun onlyBoundPortableSessionFieldsAreWrittenToTheSyncValue() {
        val item = requireNotNull(SyncedAccountCodec.decode(id, apple()))
        val value = SyncedAccountCodec.encode(item, mapOf("session" to "renewed", "deviceBindingKey" to "device",
            "signerToken" to "private", "networkGrants" to "private"))
        assertEquals(setOf("provider", "userID", "nickname", "credentials"), value.keys().asSequence().toSet())
        val fields = value.getJSONObject("credentials")
        assertEquals(setOf("userid", "session"), fields.keys().asSequence().toSet())
        assertEquals(user, fields.getString("userid"))
        assertEquals("renewed", fields.getString("session"))
    }
}
