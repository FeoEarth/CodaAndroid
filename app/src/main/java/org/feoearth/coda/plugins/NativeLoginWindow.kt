// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toolbar
import androidx.compose.ui.graphics.toArgb
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

@Stable
internal class WebLoginState {
    var host by mutableStateOf("")
    var ready by mutableStateOf(false)
    var progress by mutableIntStateOf(0)
    var canGoBack by mutableStateOf(false)
    var error by mutableStateOf<PluginFailure?>(null)
        private set

    fun start(view: WebView) {
        error = null
        ready = false
        progress = 0
        canGoBack = view.canGoBack()
    }

    fun ready(view: WebView) {
        progress = 100
        canGoBack = view.canGoBack()
        ready = true
    }

    fun fail(message: String, timeout: Boolean, status: Int?) {
        val code = when {
            timeout -> "timeout"
            status == 429 -> "rate-limited"
            status != null && status in 400..499 -> "rejected"
            else -> "network"
        }
        error = PluginFailure(code, message, status?.let { org.json.JSONObject().put("status", it) })
        ready = false
    }
}

@Composable
internal fun BrowserWaitScreen(host: String, close: () -> Unit) {
    BackHandler(onBack = close)
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Text(stringResource(R.string.login_browser_wait, host), textAlign = TextAlign.Center)
            TextButton(onClick = close) { Text(stringResource(android.R.string.cancel)) }
        }
    }
}

@Composable
internal fun NativeLoginConsent(
    name: String, login: LoginDestination, verificationFailed: Boolean, close: () -> Unit, approve: () -> Unit,
) {
    BackHandler(onBack = close)
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 440.dp).verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(login.initial.originKey(), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                if (verificationFailed) Text(stringResource(R.string.login_verification_failed))
                val message = when {
                    login.finishCookies.isNotEmpty() -> stringResource(R.string.login_share_cookie, name, login.finishCookies.joinToString())
                    login.confirmButton -> stringResource(R.string.login_share_confirmation, name)
                    else -> stringResource(R.string.login_share_return, name)
                }
                Text(message, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                CodaAction(onClick = approve, prominent = true, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.login_open_isolated))
                }
                TextButton(onClick = close) { Text(stringResource(android.R.string.cancel)) }
            }
        }
    }
}

/** No backdrop source or glass sampling anywhere in the credential-bearing window. */
@Composable
internal fun NativeLoginWindow(
    request: PluginWebRequest, state: WebLoginState, view: WebView,
    close: () -> Unit, retry: (() -> Unit)? = null, confirm: (() -> Unit)? = null,
    confirmText: String? = null,
) {
    val interactive = request.window != null
    val back = { if (!interactive && view.canGoBack()) view.goBack() else close() }
    BackHandler(onBack = back)
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding()) {
            BrowserToolbar(state, close, retry, back, interactive)
            request.window?.let { page ->
                Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(page.title, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    Text(stringResource(R.string.login_page_source, request.access.manifest.name),
                        style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
            }
            if (!state.ready && state.error == null) LinearProgressIndicator(
                progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth().height(2.dp))
            else Spacer(Modifier.height(2.dp))
            state.error?.let { error ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error.message.orEmpty(), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium)
                    if (retry != null) TextButton(onClick = retry) { Text(stringResource(R.string.login_reload)) }
                }
            }
            AndroidView(factory = {
                (view.parent as? ViewGroup)?.removeView(view)
                request.window?.attached?.complete(Unit)
                view
            }, modifier = Modifier.fillMaxWidth().weight(1f))
            if (confirm != null) TextButton(onClick = confirm, enabled = state.ready, modifier = Modifier.fillMaxWidth()) {
                Text(confirmText ?: stringResource(R.string.login_finish_verification), maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
}

/** Toolbar centers a custom child in the space left by its (asymmetric) actions.
 * Mirror the larger occupied edge, including the actual system overflow button in RTL. */
internal class DomainToolbar(context: Context) : Toolbar(context) {
    val domain = TextView(context).apply {
        textDirection = View.TEXT_DIRECTION_LTR
        gravity = Gravity.CENTER
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.START
        textSize = 15f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private val gap = (6 * resources.displayMetrics.density).toInt()

    init {
        addView(domain, Toolbar.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        var edge = maxOf(paddingLeft, paddingRight, contentInsetLeft, contentInsetRight)
        for (index in 0 until childCount) {
            val action = getChildAt(index)
            if (action === domain || action.visibility == View.GONE || action.width == 0) continue
            edge = maxOf(edge, minOf(action.right, width - action.left))
        }
        val inset = (edge + gap).coerceAtMost(width / 2)
        domain.measure(MeasureSpec.makeMeasureSpec(width - 2 * inset, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        val y = (height - domain.measuredHeight) / 2
        domain.layout(inset, y, width - inset, y + domain.measuredHeight)
    }
}

/** Platform overflow menu and touch targets. Keep the end of long host names visible
 * and isolate LTR host text from the language direction of the system toolbar. */
@Composable
private fun BrowserToolbar(
    state: WebLoginState, close: () -> Unit, retry: (() -> Unit)?, back: () -> Unit, interactive: Boolean,
) {
    val ink = MaterialTheme.colorScheme.onSurface.toArgb()
    AndroidView(modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), factory = { context ->
        DomainToolbar(context).apply {
            setNavigationIcon(R.drawable.login_close)
            setNavigationContentDescription(if (interactive) R.string.login_page_close else R.string.login_close)
            setNavigationOnClickListener { close() }
            if (retry != null) {
                menu.add(Menu.NONE, R.string.login_reload, 0, R.string.login_reload)
                menu.add(Menu.NONE, R.string.login_back, 1, R.string.login_back)
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        R.string.login_back -> back()
                        R.string.login_reload -> retry()
                        else -> return@setOnMenuItemClickListener false
                    }
                    true
                }
            }
        }
    }, update = { toolbar ->
        val domain = toolbar.domain
        domain.setTextColor(ink)
        val host = state.host.removePrefix("https://")
        if (domain.text.toString() != host) domain.text = host
        toolbar.navigationIcon?.setTint(ink)
        toolbar.overflowIcon?.setTint(ink)
        toolbar.menu.findItem(R.string.login_back)?.isEnabled = state.canGoBack
    })
}
