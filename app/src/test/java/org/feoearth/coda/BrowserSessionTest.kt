// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsService
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Android dispatch and the one-shot TCP listener, without launching a real browser or a music service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BrowserSessionTest {
    private fun await(ready: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < end) {
            if (ready()) return
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        fail("Login session did not advance")
    }

    @Test fun tabStartsWithBoundReceiverAndOnlyReturnsAnApprovedCallback() {
        val app = RuntimeEnvironment.getApplication()
        val pkg = "example.test.browser"
        val pm = shadowOf(app.packageManager)
        val activity = ComponentName(pkg, "$pkg.WebActivity")
        pm.addActivityIfNotPresent(activity).exported = true
        pm.addIntentFilterForActivity(activity, IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataScheme("https")
        })
        val service = ComponentName(pkg, "$pkg.Tabs")
        pm.addServiceIfNotPresent(service).exported = true
        pm.addIntentFilterForService(service, IntentFilter(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION))

        val port = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val target = "http://127.0.0.1:$port/login"
        val initial = "https://accounts.example.org/authorize?redirect_uri=$target&state=sample_nonce&response_type=code"
        val manifest = PluginManifest.parse(JSONObject("""
            {"id":"test","coda":1,"name":"Test","main":"index.js","version":"1.0.0",
            "permissions":["ui.web","net"],"hosts":["api.example.org"],
            "sources":[{"id":"test","name":"Test","requires":["auth@1"]}]}
        """))
        val record = PluginRecord(manifest, "hash", null, "local", null, true, true,
            mapOf("test" to SourceMode.Enabled), PluginGrants(manifest.permissions, manifest.hosts))
        val access = PluginAccess(record, "test", null, emptyMap(), PluginData(JSONObject()) {}) { true }
        val options = JSONObject().put("url", initial).put("finish", JSONObject().put("urlPrefix", "$target?"))
        val result = CompletableFuture<Any?>()
        PluginPrompts.show(app, PluginWebRequest(access, options, result))
        val start = shadowOf(app).nextStartedActivity
        assertNull(start.data)
        assertEquals(setOf("request"), start.extras!!.keySet())
        val controller = Robolectric.buildActivity(PluginWebActivity::class.java, start).setup()
        try {
            await { shadowOf(app).peekNextStartedActivity() != null || result.isDone }
            val tab = requireNotNull(shadowOf(app).nextStartedActivity)
            assertEquals(pkg, tab.`package`)
            assertTrue(tab.hasExtra(CustomTabsIntent.EXTRA_SESSION))
            assertEquals(initial, tab.dataString)
            val response = CompletableFuture.supplyAsync {
                Socket("127.0.0.1", port).use {
                    it.soTimeout = 3000
                    val message = "GET /login?state=sample_nonce&code=test%2Bvalue HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n"
                    it.getOutputStream().write(message.toByteArray())
                    it.getInputStream().bufferedReader().readLine()
                }
            }
            await { result.isDone }
            assertEquals("HTTP/1.1 200 OK", response.get(4, TimeUnit.SECONDS))
            val answer = result.get() as JSONObject
            assertEquals("$target?state=sample_nonce&code=test%2Bvalue", answer.getString("url"))
            assertEquals(0, answer.getJSONArray("cookies").length())
            assertTrue(controller.get().isFinishing)
            assertFalse(access.allowsHost("accounts.example.org"))
        } finally {
            controller.pause().stop().destroy()
            access.close()
        }
    }
}
