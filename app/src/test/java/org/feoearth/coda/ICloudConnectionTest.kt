// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.content.Context
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ICloudConnectionTest {
    @Test @Config(sdk = [27])
    fun api27DoesNotAttemptNativeSignInOrRestore() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val cloud = ICloudConnection(context, this) { error("unexpected connection") }
        cloud.start()
        assertFalse(cloud.supported)
        assertEquals(ICloudStage.Idle, cloud.stage)
        val failure = assertThrows(ICloudException::class.java) {
            ICloudSession.call(context, JSONObject().put("op", "list").put("path", "/"))
        }
        assertEquals("unsupported", failure.kind)
        assertEquals("unsupported", assertThrows(ICloudException::class.java) {
            ICloudNative.call(context, JSONObject().put("op", "logout"))
        }.kind)
    }

    @Test fun existingAccountRequiresDisconnectAndRejectsOldPathsBeforeRestore() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("coda", Context.MODE_PRIVATE)
        prefs.edit().putString("sync-directory", "icloud:/selected").commit()
        val cloud = ICloudConnection(context, this) { error("unexpected connection") }
        cloud.start()
        assertTrue(cloud.connected)
        assertEquals(ICloudStage.Idle, cloud.stage)
        assertNotNull(cloud.error)
        val failure = assertThrows(ICloudException::class.java) {
            ICloudSession.call(context, JSONObject().put("op", "write").put("path", "/old/Coda/item"))
        }
        assertEquals("changed", failure.kind)
        val stale = ICloudSession.generation - 1
        assertEquals("changed", assertThrows(ICloudException::class.java) {
            ICloudSession.call(context, JSONObject().put("op", "write").put("path", "/selected/Coda/item"), stale)
        }.kind)
        prefs.edit().remove("sync-directory").commit()
        cloud.refresh()
        assertFalse(cloud.connected)
        cloud.start()
        withTimeout(6000) { while (cloud.module.busy) delay(5) }
        assertFalse(ICloudModule.ready)
        assertEquals(cloud.module.failure?.toString(), ModulePrompt.Download, cloud.module.prompt)
        assertEquals(ICloudStage.Idle, cloud.stage)
        assertTrue(cloud.module.status!!.asset.compressedSize > 0)
        cloud.login("placeholder", "unused", false)
        assertFalse(cloud.working)
        cloud.module.cancel()
        assertNull(cloud.module.prompt)
        assertEquals(ICloudStage.Idle, cloud.stage)
    }
}
