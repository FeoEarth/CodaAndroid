// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.setContent
import android.view.WindowManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import org.json.JSONArray
import org.json.JSONObject
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

internal class PluginWebRequest(
    val access: PluginAccess,
    val options: JSONObject,
    val result: CompletableFuture<Any?>,
    val window: PluginPageWindow? = null,
    val web: Boolean = true,
    val claimed: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(),
) {
    val diagnostics = WebDiagnostics()
}

internal object PluginPrompts {
    private val pending = ConcurrentHashMap<String, PluginWebRequest>()
    fun web(requestId: String) = pending[requestId]?.takeIf { it.claimed.compareAndSet(false, true) }

    fun cancelNetwork(http: Boolean, local: Boolean) {
        pending.values.forEach { request ->
            if (request.window == null) return@forEach
            if (http && request.access.grants.addresses.values.any { it.credentials } ||
                local && request.access.grants.addresses.values.any { it.localIp != null }) {
                if (request.result.completeExceptionally(PluginFailure("cancelled", "网络授权已变更")) && request.web)
                    request.webEvent(WebEvent.PermissionRevoked)
            }
        }
    }

    fun cancel(access: PluginAccess) {
        pending.values.filter { it.access === access }.forEach {
            if (it.result.completeExceptionally(PluginFailure("cancelled", "插件会话已结束")) && it.web)
                it.webEvent(WebEvent.Interrupted)
        }
    }

    fun show(ctx: Context, request: PluginWebRequest) {
        val id = pluginNonce()
        pending[id] = request
        request.result.whenComplete { _, _ -> pending.remove(id) }
        ctx.startActivity(Intent(ctx, PluginWebActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("request", id))
    }

    fun await(ctx: Context, access: PluginAccess, options: JSONObject, web: Boolean, timeoutMs: Long = 300_000L): Any? {
        val id = pluginNonce()
        val request = PluginWebRequest(access, options, CompletableFuture(), web = web)
        pending[id] = request
        return try {
            access.check()
            val screen = if (web) PluginWebActivity::class.java else PluginDocumentActivity::class.java
            ctx.startActivity(Intent(ctx, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("request", id))
            request.result.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            val failure = PluginFailure("timeout", "操作已超时")
            if (web && request.result.completeExceptionally(failure)) {
                NetworkEvents.record(NetworkIssue.Timeout, NetworkStage.Web)
                request.webEvent(WebEvent.SessionTimeout)
            }
            throw failure
        } catch (e: InterruptedException) {
            if (web && request.result.completeExceptionally(e)) request.webEvent(WebEvent.Interrupted)
            throw e
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            pending.remove(id)
            request.result.cancel(false)
        }
    }
}

/** No paths, credentials or script-supplied activity names cross the intent boundary. */
internal class PluginDocumentActivity : ComponentActivity() {
    private var pending: PluginWebRequest? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pending?.result?.complete(uri?.takeIf { it.scheme == "content" })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = intent.getStringExtra("request")?.let(PluginPrompts::web)
        if (request == null || request.result.isDone) { finish(); return }
        pending = request
        request.result.whenComplete { _, _ -> runOnUiThread { if (!isFinishing) finish() } }
        val external = request.options.opt("external") as? String
        if (external != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val host = external.toUri().host ?: return finish()
            setContent {
                CodaTheme {
                    ProvideGlassController {
                        LiquidGlassAlertDialog(onDismissRequest = { finish() }, title = "在浏览器中继续？",
                            message = "${request.access.manifest.name} 请求访问 $host。外部浏览器使用自己的登录会话，完成后请返回 Coda。",
                            actions = listOf(
                                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { finish() },
                                LiquidDialogAction("打开") {
                                    try {
                                        request.access.check()
                                        if (!request.result.isDone) {
                                            LoginBrowser(this@PluginDocumentActivity).open(external) { startActivity(it) }
                                            request.result.complete(null)
                                        }
                                    } catch (_: Exception) {
                                        request.result.completeExceptionally(PluginFailure("unsupported", "无法打开浏览器"))
                                    }
                                },
                            ))
                    }
                }
            }
        } else if (savedInstanceState == null) {
            val types = request.options.optJSONArray("types")
            val mime = (0 until (types?.length() ?: 0)).mapNotNull { types?.optString(it) }
                .filter { '/' in it }.take(16).toTypedArray()
            picker.launch(mime.ifEmpty { arrayOf("*/*") })
        }
    }

    override fun onDestroy() {
        if (isFinishing) pending?.result?.completeExceptionally(PluginFailure("cancelled", "已取消"))
        super.onDestroy()
    }
}

internal class PluginInteractions(
    private val ctx: Context, private val access: PluginAccess, pageScript: ((String) -> String)?,
) {
    private val pages = pageScript?.let { PluginLoginPages(ctx, access, it) }
    fun cancel() {
        pages?.cancel()
        PluginPrompts.cancel(access)
    }

    private val signingIn = java.util.concurrent.atomic.AtomicBoolean()
    fun login(options: JSONObject, timeoutMs: Long): Any? {
        access.requirePermission("ui.web")
        if (!signingIn.compareAndSet(false, true)) throw PluginFailure("busy", "已打开登录会话")
        try {
            return PluginPrompts.await(ctx, access, options, true, timeoutMs).also { access.check() }
        } finally {
            signingIn.set(false)
        }
    }

    fun call(method: String, args: JSONArray): Any? {
        access.check()
        if (method.startsWith("files.")) access.requirePermission("files.pick")
        return when (method) {
            "files.pick" -> {
                // Only forward MIME filters. A plugin cannot turn a file prompt into a browser intent.
                val options = JSONObject().put("types", args.optJSONObject(0)?.optJSONArray("types"))
                val uri = PluginPrompts.await(ctx, access, options, false) as? Uri
                uri?.let { access.check(); access.handles.register(ctx, it) }
            }
            "files.describe" -> access.handles.describe(ctx, args.getString(0), access::check)
            "files.read" -> access.file(args.getString(0)).readSlice(args.getLong(1), args.getLong(2), access::check)
            "ui.page" -> if (pages != null) pages.call(args) else denyPlugin("仅在登录流程中允许交互页面")
            "ui.openExternal" -> {
                access.requirePermission("net")
                val url = browserUrl(args.getString(0))
                if (access.manifest.services.any { it.reserves(url) }) denyPlugin("不能在浏览器中打开签名请求")
                PluginPrompts.await(ctx, access, JSONObject().put("external", url.toString()), false)
            }
            "ui.toast" -> {
                val text = args.getString(0).take(150)
                Handler(Looper.getMainLooper()).post {
                    runCatching { access.check(); Toast.makeText(ctx, "${access.manifest.name} · $text", Toast.LENGTH_SHORT).show() }
                }
                null
            }
            else -> throw PluginFailure("unsupported", "未知交互操作")
        }
    }
}
