// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** Native WebView is responsible for requests, redirects, forms, cookies, workers and TLS.
 * This client only controls top-level navigation and reads the consented completion signal. */
internal class PluginWebClient(
    private val context: android.content.Context,
    private val session: PluginWebRequest,
    private val policy: PluginWebPolicy,
    private val jar: CookieManager,
    private val scope: CoroutineScope,
    private val screen: WebLoginState,
) : WebViewClient() {
    private var deadline: Job? = null
    private var polling: Job? = null
    private var current = policy.initial
    private val reported = mutableSetOf<WebEvent>()
    private var stopped = false
    private val active get() = !stopped && !session.result.isDone

    fun stop() {
        stopped = true
        deadline?.cancel()
        polling?.cancel()
    }

    fun open(view: WebView) {
        begin(view, policy.initial)
        view.loadUrl(requireNotNull(policy.login).raw)
    }

    private fun begin(view: WebView, target: HttpUrl) {
        current = target
        screen.host = target.originKey()
        screen.start(view)
        reported.clear()
        session.webEvent(WebEvent.Started, target)
        deadline?.cancel()
        deadline = scope.launch {
            delay(30_000)
            if (active && !screen.ready) {
                loadError(timeout = true)
                view.stopLoading()
            }
        }
    }

    private fun intercept(raw: String): Boolean {
        if (!active) return true
        try {
            session.access.check()
            if (policy.callback.complete(raw)) {
                session.returnCallback(raw)
                return true
            }
            val target = browserUrl(raw)
            if (policy.reached(target)) {
                session.returnCallback(raw)
                return true
            }
        } catch (error: PluginFailure) {
            if (policy.callback.declared(raw)) {
                session.result.completeExceptionally(PluginFailure("callback-invalid", "授权回调无效"))
            } else {
                session.webEvent(WebEvent.AddressBlocked)
                if (error.code == "cancelled") session.result.completeExceptionally(error)
            }
            return true
        }
        return false
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        request.isForMainFrame && intercept(request.url.toString())

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        if (intercept(url)) return view.stopLoading()
        val target = browserUrl(url)
        if (target != current || deadline == null || screen.ready || screen.error != null) begin(view, target)
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        if (!active || url != view.url) return
        if (intercept(url)) return view.stopLoading()
        current = browserUrl(url)
        screen.host = current.originKey()
        screen.canGoBack = view.canGoBack()
    }

    override fun onPageCommitVisible(view: WebView, url: String) = visible(view, url)
    override fun onPageFinished(view: WebView, url: String) = visible(view, url)

    private fun visible(view: WebView, url: String) {
        if (!active || url != view.url || screen.error != null || intercept(url)) return
        val target = browserUrl(url)
        if (target != current) return
        deadline?.cancel()
        if (!screen.ready) session.webEvent(WebEvent.Visible, current)
        screen.ready(view)
        poll()
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        session.webEvent(WebEvent.RendererGone, current)
        session.result.completeExceptionally(PluginFailure("page-lost", "登录页面已关闭"))
        return true
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (!active) return
        val url = parseNetworkAddress(request.url.toString())
        if (!request.isForMainFrame) {
            session.webEvent(WebEvent.ResourceError, url, request.method, main = false)
        } else if (url == current) {
            loadError(timeout = error.errorCode == ERROR_TIMEOUT, tls = error.errorCode == ERROR_FAILED_SSL_HANDSHAKE)
        }
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        if (!active) return
        val url = parseNetworkAddress(request.url.toString())
        session.webEvent(WebEvent.Response, url, request.method, response.statusCode, request.isForMainFrame)
        if (request.isForMainFrame && url == current) loadError(status = response.statusCode)
    }

    private fun loadError(timeout: Boolean = false, tls: Boolean = false, status: Int? = null) {
        if (screen.error != null) return
        deadline?.cancel()
        if (timeout) NetworkEvents.record(NetworkIssue.Timeout, NetworkStage.Web)
        if (tls) NetworkEvents.record(NetworkIssue.Tls, NetworkStage.Web)
        session.webEvent(if (timeout) WebEvent.LoadTimeout else WebEvent.LoadError, current, status = status)
        val label = when {
            timeout -> R.string.login_page_timeout
            tls -> R.string.login_tls_failed
            status != null -> R.string.login_http_failed
            else -> R.string.login_page_failed
        }
        screen.fail(context.getString(label, status ?: 0), timeout, status)
    }

    fun consoleError(event: WebEvent) {
        if (active && reported.add(event)) session.webEvent(event, current)
    }

    fun retry(view: WebView) {
        if (!active) return
        session.webEvent(WebEvent.Retry, current)
        view.stopLoading()
        // Never synthesize a GET from a failed form submission or replay an authorization code.
        if (screen.error != null) open(view) else view.reload()
    }

    fun poll(manual: Boolean = false) {
        if (!active || screen.error != null) return
        if (manual && policy.confirmButton && screen.ready) {
            session.access.checkOrClose() ?: return
            // A challenge completion is a signal. Do not expose the user's last navigation.
            session.result.complete(JSONObject().put("url", policy.initial.originKey()).put("cookies", JSONArray()))
            return
        }
        if (policy.finishCookies.isEmpty() || polling?.isActive == true) return
        polling = scope.launch {
            try {
                val rows = withContext(Dispatchers.IO) {
                    session.access.check()
                    val initial = policy.initial
                    val fields = if (WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
                        CookieManagerCompat.getCookieInfo(jar, initial.toString())
                    else jar.getCookie(initial.toString())?.split("; ").orEmpty()
                    policy.loginCookies(fields)
                }
                if (rows.length() != 0 && active && screen.error == null) {
                    session.access.check()
                    session.result.complete(JSONObject().put("url", policy.initial.originKey()).put("cookies", rows))
                }
            } catch (e: PluginFailure) {
                session.result.completeExceptionally(e)
            } catch (_: RuntimeException) {
                if (active) session.result.completeExceptionally(PluginFailure("session-lost", "读取登录会话失败"))
            }
        }
    }

    private fun PluginAccess.checkOrClose(): Unit? = try {
        check()
    } catch (error: PluginFailure) {
        session.result.completeExceptionally(error)
        null
    }
}

/** Cookie names are a return allowlist, not just a signal to dump the profile. */
internal fun PluginWebPolicy.loginCookies(fields: List<String>): JSONArray {
    val rows = JSONArray()
    val returned = mutableSetOf<String>()
    for (field in fields) {
        val cookie = Cookie.parse(initial, field) ?: continue
        if (cookie.name !in finishCookies || cookie.value.isEmpty() || !exportable(initial, cookie) ||
            !returned.add(cookie.name)) continue
        rows.put(JSONObject().put("name", cookie.name).put("value", cookie.value)
            .put("domain", cookie.domain).put("path", cookie.path))
    }
    return rows
}
