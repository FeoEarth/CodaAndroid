// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import java.net.URI
import java.util.concurrent.atomic.AtomicReference

/** Only general-purpose browser handlers are candidates. Never resolve the plugin's
 * authorization URL to an app that just happens to claim that specific domain. */
internal class LoginBrowser(private val context: Context) {
    private val browsers by lazy {
        val generic = Intent(Intent.ACTION_VIEW, "https://".toUri())
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val pm = context.packageManager
        val candidates = pm.queryIntentActivities(generic, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER)
            .filter { it.filter?.countDataAuthorities() == 0 && it.activityInfo.exported }
            .map { it.activityInfo.packageName }.distinct()
        val preferred = pm.resolveActivity(generic, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        candidates.sortedBy { it != preferred }
    }
    private val provider by lazy {
        CustomTabsClient.getPackageName(context, browsers, true)
    }

    fun route(target: URI?): LoginRoute {
        if (target == null) return LoginRoute.Native
        val tab = provider
        val auth = target.scheme != "http" && tab != null && CustomTabsClient.isAuthTabSupported(context, tab)
        val link = when (target.scheme) {
            "coda" -> target.host == "oauth" && target.port == -1
            "https" -> {
                // An App Link is usable only if the OS resolves this exact URL to our receiver.
                val intent = Intent(Intent.ACTION_VIEW, target.toASCIIString().toUri())
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                val handler = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                handler?.activityInfo?.packageName == context.packageName &&
                    handler.activityInfo.name == BrowserRedirectActivity::class.java.name
            }
            else -> false
        }
        return loginRoute(target, tab != null, auth, link)
    }

    fun launchAuth(launch: ActivityResultLauncher<Intent>, login: LoginDestination) {
        val target = requireNotNull(login.browserTarget)
        val tab = AuthTabIntent.Builder().build()
        tab.intent.setPackage(requireNotNull(provider))
        val uri = login.raw.toUri()
        if (target.scheme == "https") tab.launch(launch, uri, target.host, target.rawPath)
        else tab.launch(launch, uri, target.scheme)
    }

    fun open(raw: String, custom: Boolean = true, start: (Intent) -> Unit): LoginRoute {
        browserUrl(raw)
        val uri = raw.toUri()
        if (custom && provider != null) {
            val tab = CustomTabsIntent.Builder().setColorScheme(CustomTabsIntent.COLOR_SCHEME_SYSTEM).build()
            try {
                start(tab.intent.setPackage(provider).setData(uri))
                return LoginRoute.CustomTab
            } catch (_: android.content.ActivityNotFoundException) {
                // A provider may be disabled between discovery and launch.
            }
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        val browser = browsers.firstOrNull()
        if (browser != null) intent.setPackage(browser)
        else {
            // The system browser selector also works when package visibility is restricted.
            intent.selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
        }
        start(intent)
        return LoginRoute.SystemBrowser
    }
}

/** An exported redirect can only finish the currently waiting session. No plugin identifier,
 * URL or return intent is accepted from the caller to select or start a session. */
class BrowserRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_VIEW) intent.dataString?.let { active.get()?.receive(it, external = true) }
        finish()
    }

    companion object {
        private val active = AtomicReference<BrowserSession?>()
        internal fun register(session: BrowserSession) {
            if (!active.compareAndSet(null, session)) throw PluginFailure("busy", "另一个登录会话正在等待授权")
        }
        internal fun clear(session: BrowserSession) { active.compareAndSet(session, null) }
    }
}

internal class BrowserLaunchers(activity: ComponentActivity, private val session: BrowserSession) {
    private val browser = LoginBrowser(activity)
    private val auth = AuthTabIntent.registerActivityResultLauncher(activity) { result ->
        when (result.resultCode) {
            AuthTabIntent.RESULT_OK -> session.receive(result.resultUri?.toString().orEmpty())
            AuthTabIntent.RESULT_CANCELED -> session.cancel()
            AuthTabIntent.RESULT_VERIFICATION_FAILED, AuthTabIntent.RESULT_VERIFICATION_TIMED_OUT ->
                session.verificationFailed()
            else -> session.fail("callback-invalid", WebEvent.CallbackUnavailable)
        }
    }
    private val tab = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        session.browserReturned()
    }

    fun prepare(login: LoginDestination) = session.prepare(login, browser.route(login.browserTarget))

    fun launch(route: LoginRoute, login: LoginDestination): LoginRoute = when (route) {
        LoginRoute.AuthTab -> {
            browser.launchAuth(auth, login)
            route
        }
        LoginRoute.CustomTab, LoginRoute.SystemBrowser ->
            browser.open(login.raw, route == LoginRoute.CustomTab) { tab.launch(it) }
        LoginRoute.Native -> error("Native sessions never launch browser intents")
    }
}
