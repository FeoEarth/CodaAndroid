// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import android.webkit.WebChromeClient
import androidx.core.view.doOnAttach
import androidx.lifecycle.lifecycleScope
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

// A page may write credentials or a callback URL to the console.
internal fun consoleErrorKind(message: String): WebEvent {
    val prefix = message.take(240)
    return when {
        prefix.contains("CORS policy", true) -> WebEvent.CorsBlocked
        prefix.contains("Content Security Policy", true) || prefix.startsWith("Refused to", true) -> WebEvent.ContentBlocked
        prefix.contains("Uncaught (in promise)", true) -> WebEvent.PromiseRejected
        prefix.contains("SyntaxError:") -> WebEvent.SyntaxError
        prefix.contains("ReferenceError:") -> WebEvent.ReferenceError
        prefix.contains("TypeError:") -> WebEvent.TypeError
        prefix.startsWith("Failed to load resource", true) -> WebEvent.ResourceError
        else -> WebEvent.ScriptError
    }
}

internal open class LoginChromeClient(private val report: ((WebEvent) -> Unit)? = null) : WebChromeClient() {
    final override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
        if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR)
            report?.invoke(consoleErrorKind(consoleMessage.message().orEmpty()))
        return true
    }
}

/** Only an opaque, one-use request identifier crosses the activity boundary. */
class PluginWebActivity : ComponentActivity() {
    private val session by viewModels<BrowserSession>()
    private lateinit var launchers: BrowserLaunchers
    private var web: WebView? = null
    private var isolated: Profile? = null
    private var client: PluginWebClient? = null
    private val profileName = "codaTemp" + pluginNonce().replace("-", "")
    private val screen = WebLoginState()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("request") ?: return finish()
        val request = session.attach(id) ?: return finish()
        launchers = BrowserLaunchers(this, session)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        val owner = java.lang.ref.WeakReference(this)
        request.result.whenComplete { _, _ -> owner.get()?.let { activity ->
            activity.runOnUiThread {
                activity.client?.stop()
                if (!activity.isFinishing && !activity.isDestroyed) activity.finish()
            }
        } }
        if (request.result.isDone) return
        try {
            request.access.requirePermission("ui.web")
            request.window?.let {
                request.access.requireLoginPage()
                displayPage(request, it)
                return
            }
            if (session.step.value == BrowserSession.Step.Preparing) launchers.prepare(LoginDestination(request.options))
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    session.step.collect { step ->
                        if (request.result.isDone) return@collect
                        when (step) {
                            BrowserSession.Step.Launch -> session.launch(launchers)
                            BrowserSession.Step.Preparing -> Unit
                            BrowserSession.Step.Waiting -> setContent {
                                CodaTheme { BrowserWaitScreen(session.login.initial.host, session::cancel) }
                            }
                            BrowserSession.Step.ConfirmNative -> setContent {
                                CodaTheme {
                                    NativeLoginConsent(request.access.manifest.name, session.login,
                                        session.verificationFailed, session::cancel) {
                                        session.step.value = BrowserSession.Step.Native
                                    }
                                }
                            }
                            BrowserSession.Step.Native -> if (web == null) openNative(request)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            request.result.completeExceptionally(error as? PluginFailure
                ?: PluginFailure("invalid-argument", "登录地址或回调声明无效"))
        }
    }

    private fun openNative(request: PluginWebRequest) {
        try {
            request.access.requirePermission("ui.web")
            val policy = PluginWebPolicy(request.access.hosts, request.options, request.access.manifest.services,
                grants = request.access.grants, login = session.login)
            open(request, policy)
        } catch (e: Exception) {
            request.webEvent(WebEvent.LoadError)
            request.result.completeExceptionally(e as? PluginFailure ?: PluginFailure("page-lost", "无法打开独立登录页"))
        }
    }

    private fun displayPage(request: PluginWebRequest, page: PluginPageWindow) {
        screen.host = page.host
        screen.ready(page.view)
        setContent { CodaTheme { NativeLoginWindow(request, screen, page.view, ::cancel) } }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun open(request: PluginWebRequest, policy: PluginWebPolicy) {
        if (android.os.Build.VERSION.SDK_INT < 24 || !runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false))
            throw PluginFailure("webview-unavailable", "当前 WebView 不支持独立登录窗口")
        val view = WebView(this)
        web = view
        WebViewCompat.setProfile(view, profileName)
        val profile = WebViewCompat.getProfile(view)
        check(profile.name == profileName)
        isolated = profile
        profile.serviceWorkerController.serviceWorkerWebSettings.apply {
            blockNetworkLoads = false
            allowFileAccess = false
            allowContentAccess = false
        }
        val jar = profile.cookieManager
        jar.setAcceptThirdPartyCookies(view, true)
        view.settings.apply {
            blockNetworkLoads = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            (request.options.opt("userAgent") as? String)?.let { agent ->
                require(agent.length <= 512 && agent.none { it.isISOControl() })
                userAgentString = agent
            }
        }
        view.isSaveEnabled = false
        view.setDownloadListener { _, _, _, _, _ ->
            request.result.completeExceptionally(PluginFailure("unsupported", "登录窗口不支持下载"))
        }
        val browser = PluginWebClient(this, request, policy, jar, lifecycleScope, screen)
        client = browser
        request.webEvent(WebEvent.NativeView, policy.initial)
        view.webViewClient = browser
        view.webChromeClient = object : LoginChromeClient(browser::consoleError) {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (!request.result.isDone) screen.progress = newProgress.coerceIn(0, 100)
            }
        }
        screen.host = policy.initial.originKey()
        setContent {
            CodaTheme {
                NativeLoginWindow(request, screen, view, ::cancel, retry = { browser.retry(view) },
                    confirmText = policy.login?.confirmationLabel, confirm = if (policy.confirmButton) ({ browser.poll(manual = true) }) else null)
            }
        }
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    policy.seeds.forEach { (url, cookie) ->
                        request.access.check()
                        jar.setCookie(url.toString(), cookie.toString())
                    }
                }
                if (request.result.isDone) return@launch
                view.doOnAttach {
                    if (!request.result.isDone) {
                        try {
                            browser.open(view)
                        } catch (_: Exception) {
                            request.result.completeExceptionally(PluginFailure("page-lost", "无法加载登录页面"))
                        }
                    }
                }
            } catch (e: Exception) {
                request.result.completeExceptionally(e as? PluginFailure ?: PluginFailure("page-lost", "无法初始化登录页面"))
                return@launch
            }
            while (policy.finishCookies.isNotEmpty() && !request.result.isDone) {
                delay(700)
                if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) browser.poll()
            }
        }
    }

    private fun cancel() {
        val request = session.request ?: return
        if (request.result.isDone) return
        // A user dismisses the overlay. Permission revocation and session cancellation
        // still complete exceptionally and must never be converted to a dismiss event.
        if (request.window != null) {
            request.result.complete(Unit)
            return
        }
        val error = screen.error
        if (request.result.completeExceptionally(error ?: PluginFailure("cancelled", "已取消网页验证")))
            request.webEvent(if (error == null) WebEvent.Cancelled else WebEvent.Closed)
    }

    override fun onDestroy() {
        client?.stop()
        if (!isChangingConfigurations) session.fail("session-lost", WebEvent.SessionLost)
        web?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                // Never touch the default profile if creating our own failed.
                isolated?.let { profile ->
                    runCatching { profile.cookieManager.removeAllCookies(null) }
                    runCatching { profile.webStorage.deleteAllData() }
                }
            }
            view.stopLoading()
            view.webChromeClient = null
            view.destroy()
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                runCatching { ProfileStore.getInstance().deleteProfile(profileName) }
            }
            isolated = null
        }
        web = null
        client = null
        super.onDestroy()
    }
}
