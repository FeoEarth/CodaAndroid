// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import org.json.JSONObject
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** A private page for a single, explicitly initiated login. WebView objects live on main.
 * Only the bridge worker waits for a page reply. No Java object is exported to the document. */
internal class PluginLoginPage(
    private val ctx: Context, private val access: PluginAccess, val id: String, val policy: PluginPagePolicy,
    val session: PluginPageProfile = PluginPageProfile(),
) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val document = PluginPageDocument()
    private val window = AtomicReference<PluginWebRequest?>()
    @Volatile private var view: WebView? = null
    @Volatile private var transport: PluginPageTransport? = null

    companion object {
        fun supported() = android.os.Build.VERSION.SDK_INT >= 24 && runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        }.getOrDefault(false)
    }

    private fun check() {
        access.requireLoginPage()
        session.checkOpen()
        document.failure?.let { throw it }
    }

    private fun dispatch(action: () -> Unit) {
        main.post {
            if (document.failure == null) try {
                check()
                action()
            } catch (e: Exception) {
                stop(e as? PluginFailure ?: PluginFailure("unavailable", "无法创建或显示独立验证页面"))
            }
        }
    }

    fun open(asset: String) {
        if (android.os.Build.VERSION.SDK_INT < 24 || !supported()) throw PluginFailure("unsupported", "当前 WebView 不支持独立登录页面或安全读取 Cookie，请更新 Android System WebView")
        dispatch { create(asset) }
        document.ready.awaitPage(20)
        check()
    }

    @SuppressLint("SetJavaScriptEnabled")
    @androidx.annotation.RequiresApi(24)
    private fun create(asset: String) {
        val browser = WebView(ctx)
        view = browser
        val isolated = session.attach(browser)
        isolated.serviceWorkerController.serviceWorkerWebSettings.apply {
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
        }
        browser.settings.apply {
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            policy.userAgent?.let { userAgentString = it }
        }
        browser.isSaveEnabled = false
        browser.setDownloadListener { _, _, _, _, _ -> if (document.failure == null) close() }
        val origin = policy.origin.originKey()
        val jar = isolated.cookieManager
        val loading = PluginPageTransport(policy, jar, browser.settings.userAgentString, {
            access.requireLoginPage()
            session.checkOpen()
        }, session.observed)
        transport = loading
        browser.webChromeClient = LoginChromeClient()
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                if (request.isForMainFrame) null else loading.resource(request)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                stop(PluginFailure("page-lost", "系统已中断登录页面，请重新加载"))
                return true
            }
        }
        WebViewCompat.addWebMessageListener(browser, "codaAndroid", setOf(origin)) { _, event, from, top, reply ->
            if (top && networkOrigin(from.toString())?.originKey() == origin && document.failure == null) {
                try {
                    check()
                    receive(requireNotNull(event.data), reply)
                } catch (_: Exception) {
                    close()
                }
            }
        }
        // No navigation, forms, workers, frames, WebSockets or unproxied HTTP. Only
        // domain-checked GET subresources and the bounded request bridge below.
        val schemes = if (policy.origin.isHttps) "https:" else "https: http:"
        val html = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none';
            script-src 'unsafe-inline' 'unsafe-eval' $schemes; style-src 'unsafe-inline' $schemes; img-src data: $schemes; font-src $schemes">
            <body><script data-fetch="${policy.fetchOrigins.isNotEmpty()}">$asset</script></body>"""
        browser.loadDataWithBaseURL(policy.origin.toString(), html, "text/html", "UTF-8", null)
    }

    private fun receive(text: String, reply: JavaScriptReplyProxy) {
        require(text.length <= 1_048_576)
        val envelope = CodaWire.array("[$text]").getJSONObject(0)
        val key = envelope.getString("id")
        require(key.length <= 64)
        when (val type = envelope.getString("type")) {
            "ready" -> document.ready.complete(Unit)
            "ok" -> document.resolve(key, envelope.opt("data"))
            "error" -> document.reject(key)
            "cancelRequest" -> document.cancelRequest(key)
            "fetch", "request" -> {
                val request = document.startRequest(key)
                if (request == null) {
                    reply.postMessage(JSONObject().put("id", key).put("error", "busy").toString())
                    return
                }
                scope.launch {
                    try {
                        val response = JSONObject().put("id", key)
                        try {
                            response.put("data", transport?.fetch(envelope.getJSONObject("data"), type == "fetch", request))
                        } catch (e: Exception) {
                            response.put("error", if (e is PluginFailure && e.code == "permission-denied" ||
                                e is IllegalArgumentException) "rejected" else "network")
                        }
                        if (!request.cancelled) dispatch { reply.postMessage(response.toString()) }
                    } finally { document.finishRequest(key, request) }
                }
            }
        }
    }

    fun evaluate(script: String, values: JSONObject, global: Boolean): Any? {
        check()
        require(script.length <= 1_048_576 && values.length() <= 64)
        val key = pluginNonce()
        val answer = document.begin(key)
        try {
            check()
            val args = JSONObject.quote(values.toString())
            val code = "window.codaEvaluate('$key',${JSONObject.quote(script)},JSON.parse($args),$global)"
            dispatch { view?.evaluateJavascript(code, null) }
            return answer.awaitPage(if (window.get() != null) 240 else 45).also { check() }
        } finally { document.forget(key) }
    }

    // CookieManager belongs to the profile and survives renderer termination.
    fun cookies() = (transport ?: throw PluginFailure("page-lost", "登录页面尚未就绪")).cookies()

    fun show(title: String?) {
        check()
        val label = title?.trim()?.take(120)?.takeIf { it.isNotEmpty() } ?: access.manifest.name
        window.get()?.window?.let { existing ->
            dispatch { existing.title = label }
            return
        }
        val visible = PluginPageWindow(view ?: throw (document.failure ?: PluginFailure("page-lost", "登录页面尚未就绪")),
            policy.origin.originKey(), label)
        val request = PluginWebRequest(access, JSONObject(), CompletableFuture(), visible)
        require(window.compareAndSet(null, request))
        request.result.whenComplete { result, error ->
            if (!window.compareAndSet(request, null)) return@whenComplete
            if (error != null) {
                visible.attached.completeExceptionally(error)
                if (document.failure == null) close()
            } else if (result == Unit) {
                visible.attached.complete(Unit)
                dispatch { view?.evaluateJavascript("window.dispatchEvent(new Event('coda:dismiss'))", null) }
            }
        }
        document.failure?.let { request.result.completeExceptionally(it) }
        dispatch { if (!request.result.isDone) PluginPrompts.show(ctx, request) }
        visible.attached.awaitPage(10)
    }

    fun hide() {
        window.getAndSet(null)?.let {
            it.window?.attached?.complete(Unit)
            it.result.complete(null)
        }
    }

    @Synchronized
    fun stop(reason: PluginFailure = pageClosed()) {
        if (!document.stop(reason)) return
        window.getAndSet(null)?.let {
            it.window?.attached?.completeExceptionally(reason)
            it.result.completeExceptionally(reason)
        }
        scope.cancel()
        transport?.stop()
        main.post {
            view?.let { browser ->
                (browser.parent as? ViewGroup)?.removeView(browser)
                browser.destroy()
            }
            view = null
        }
    }

    fun close(): CompletableFuture<Unit> {
        stop()
        return session.close(main)
    }
}

/** A reload replaces this state. Late messages cannot settle calls on the new document. */
internal class PluginPageDocument {
    val ready = CompletableFuture<Unit>()
    private val evaluations = mutableMapOf<String, CompletableFuture<Any?>>()
    private val requests = mutableMapOf<String, LoginPageRequest>()
    @Volatile var failure: PluginFailure? = null
        private set

    @Synchronized fun begin(key: String): CompletableFuture<Any?> {
        failure?.let { throw it }
        if (evaluations.size >= 8) throw PluginFailure("busy", "验证页面正在处理其他请求")
        return CompletableFuture<Any?>().also { evaluations[key] = it }
    }

    @Synchronized fun forget(key: String) { evaluations.remove(key) }

    @Synchronized fun startRequest(key: String): LoginPageRequest? {
        if (failure != null || key in requests || requests.size >= 6) return null
        return LoginPageRequest().also { requests[key] = it }
    }

    @Synchronized fun cancelRequest(key: String) { requests[key]?.cancel() }

    // Keep the slot until the worker exits, including when the page repeatedly aborts.
    @Synchronized fun finishRequest(key: String, request: LoginPageRequest) {
        if (requests[key] === request) requests.remove(key)
    }

    @Synchronized fun resolve(key: String, value: Any?) {
        evaluations.remove(key)?.complete(value)
    }

    @Synchronized fun reject(key: String) {
        evaluations.remove(key)?.completeExceptionally(PluginFailure("page-script", "验证页面脚本执行失败"))
    }

    @Synchronized fun stop(reason: PluginFailure): Boolean {
        if (failure != null) return false
        failure = reason
        ready.completeExceptionally(reason)
        evaluations.values.forEach { it.completeExceptionally(reason) }
        evaluations.clear()
        requests.values.forEach(LoginPageRequest::cancel)
        requests.clear()
        return true
    }
}

internal fun pageClosed() = PluginFailure("cancelled", "登录页面已关闭")

/** Shared only by successive documents of one handle. The profile is never reused by a new openPage. */
internal class PluginPageProfile {
    val observed = ConcurrentHashMap.newKeySet<HttpUrl>()
    private val name = "codaLogin" + pluginNonce().replace("-", "")
    private var profile: Profile? = null
    private val disposal = AtomicReference<CompletableFuture<Unit>?>()

    fun checkOpen() {
        if (disposal.get() != null) throw pageClosed()
    }

    fun attach(view: WebView): Profile {
        checkOpen()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
            throw PluginFailure("unsupported", "当前 WebView 不支持独立登录页面，请更新 Android System WebView")
        WebViewCompat.setProfile(view, name)
        val isolated = WebViewCompat.getProfile(view)
        require(isolated.name == name)
        profile = isolated
        return isolated
    }

    fun close(main: Handler): CompletableFuture<Unit> {
        val done = CompletableFuture<Unit>()
        if (!disposal.compareAndSet(null, done)) return requireNotNull(disposal.get())
        main.post {
            try {
                profile?.let { isolated ->
                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
                        throw PluginFailure("unsupported", "独立登录页面不可用")
                    isolated.cookieManager.removeAllCookies(null)
                    isolated.webStorage.deleteAllData()
                    check(ProfileStore.getInstance().deleteProfile(name))
                }
                done.complete(Unit)
            } catch (_: Exception) {
                done.completeExceptionally(PluginFailure("unavailable", "独立登录页面清理失败"))
            } finally {
                profile = null
            }
        }
        return done
    }
}
