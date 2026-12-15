// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator

class ICloudSessionTest {
    @Test fun encryptedSessionIsBoundToItsFolderAndUsesFreshNonces() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val session = JSONObject().put("token", "test-session-only").put("china", true)
        val folder = "/音乐/Coda"
        val first = ICloudEnvelope.seal(key, folder, session)
        assertFalse(first.contentEquals(ICloudEnvelope.seal(key, folder, session)))
        assertFalse(String(first, Charsets.ISO_8859_1).contains("test-session-only"))
        val restored = ICloudEnvelope.open(key, folder, first)
        assertTrue(restored.getBoolean("china"))
        assertEquals(session.getString("token"), restored.getString("token"))
        assertThrows(GeneralSecurityException::class.java) { ICloudEnvelope.open(key, "/", first) }
        first[first.lastIndex] = (first.last().toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { ICloudEnvelope.open(key, folder, first) }
        assertThrows(IllegalArgumentException::class.java) {
            ICloudEnvelope.seal(key, folder, session.put("password", "test"))
        }
    }

    @Test fun unknownNativeErrorsNeverExposeResponseText() {
        val failure = assertThrows(ICloudException::class.java) { iCloudFailure("untrusted response") }
        assertEquals("server", failure.kind)
        assertFalse(failure.message.orEmpty().contains("untrusted"))
        assertEquals("conflict", assertThrows(ICloudException::class.java) { iCloudFailure("conflict") }.kind)
    }

    @Test fun directoryBoundaryCannotBeBypassedWithSiblingOrTraversalPaths() {
        assertTrue(inICloudFolder("/", "/"))
        assertTrue(inICloudFolder("/", "/音乐/Coda"))
        assertTrue(inICloudFolder("/音乐", "/音乐"))
        assertTrue(inICloudFolder("/音乐", "/音乐/Coda/repository.json"))
        for (path in listOf("", "音乐", "/音乐备份", "/音乐/", "/音乐//file", "/音乐/../file",
            "/音乐/./file", "/音乐/a\\b", "/音乐/a\u0000b")) {
            assertFalse(inICloudFolder("/音乐", path))
        }
    }
}
