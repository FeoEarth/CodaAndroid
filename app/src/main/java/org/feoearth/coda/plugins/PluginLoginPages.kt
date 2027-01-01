// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

internal class PluginPageWindow(val view: WebView, val host: String, title: String) {
    var title by mutableStateOf(title)
    val attached = CompletableFuture<Unit>()
}

internal fun <T> CompletableFuture<T>.awaitPage(seconds: Long): T = try {
    get(seconds, TimeUnit.SECONDS)
} catch (e: ExecutionException) {
    throw (e.cause as? PluginFailure ?: PluginFailure("page-lost", "登录页面已关闭"))
} catch (_: TimeoutException) {
    throw PluginFailure("timeout", "登录页面超时")
}

/** Present only in a host-created login session. A page handle cannot address another context. */
internal class PluginLoginPages(
    private val context: Context, private val access: PluginAccess, private val script: (String) -> String,
) {
    private val active = AtomicReference<PluginLoginPage?>()

    fun cancel() { active.getAndSet(null)?.close() }

    fun call(args: JSONArray): Any? {
        access.requireLoginPage()
        val action = args.getString(0)
        val id = if (action == "open") pluginNonce() else args.getString(1)
        val current = active.get()?.takeIf { it.id == id }
        if (action == "close") {
            if (current != null && active.compareAndSet(current, null)) current.close().awaitPage(10)
            return null
        }
        if (action == "open" || action == "load") {
            val policy = if (action == "open") PluginPagePolicy(access.hosts, access.manifest.services, args.getJSONObject(2), access.grants)
                else current?.policy ?: throw pageClosed()
            val asset = context.assets.open("coda-page.js").bufferedReader().use { it.readText() }
            val page = if (action == "open") {
                PluginLoginPage(context, access, id, policy).also { active.getAndSet(it)?.close() }
            } else {
                val previous = current ?: throw pageClosed()
                previous.session.checkOpen()
                val next = PluginLoginPage(context, access, id, policy, previous.session)
                if (!active.compareAndSet(previous, next)) throw pageClosed()
                previous.stop()
                next
            }
            try {
                access.requireLoginPage()
                page.open(asset)
                return if (action == "open") id else null
            } catch (e: Exception) {
                if (action == "open" && active.compareAndSet(page, null)) page.close()
                else page.stop()
                throw e
            }
        }
        val page = current ?: throw pageClosed()
        page.session.checkOpen()
        return try {
            when (action) {
                "cookies" -> page.cookies()
                "script" -> page.evaluate(script(args.getString(2)), JSONObject(), true)
                "evaluate" -> page.evaluate(args.getString(2), args.getJSONObject(3), false)
                "show" -> { page.show(args.opt(2) as? String); null }
                "hide" -> { page.hide(); null }
                else -> throw PluginFailure("unsupported", "不支持该网页操作")
            }
        } catch (e: Exception) {
            if (e is InterruptedException || e is PluginFailure && e.code == "timeout") {
                if (active.compareAndSet(page, null)) page.close()
            }
            throw e
        }
    }
}
