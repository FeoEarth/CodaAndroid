// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Retain the request and socket across configuration changes. Secrets are never put in
 * saved state. Process death also destroys the script's verifier, so restoration fails closed. */
internal class BrowserSession : ViewModel() {
    enum class Step { Preparing, Launch, Waiting, ConfirmNative, Native }
    val step = MutableStateFlow(Step.Preparing)
    var request: PluginWebRequest? = null
        private set
    lateinit var login: LoginDestination
        private set
    private var route = LoginRoute.Native
    private var receiver: Job? = null
    private var registered = false
    var verificationFailed = false
        private set

    fun attach(id: String): PluginWebRequest? {
        request?.let { return it }
        val current = PluginPrompts.web(id) ?: return null
        request = current
        current.result.whenComplete { _, _ ->
            BrowserRedirectActivity.clear(this)
            receiver?.cancel()
        }
        return current
    }

    fun prepare(destination: LoginDestination, selected: LoginRoute) {
        if (::login.isInitialized) return
        val current = requireNotNull(request)
        login = destination
        route = selected
        destination.callback.onRejected = {
            if (current.diagnostics.first("invalid-callback")) current.webEvent(WebEvent.StateRejected)
        }
        when {
            selected == LoginRoute.Native -> step.value = Step.ConfirmNative
            destination.browserTarget?.scheme == "http" -> receiver = viewModelScope.launch {
                try {
                    val raw = receiveLoopback(destination.callback, 270_000) { step.value = Step.Launch }
                    current.returnCallback(raw)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: PluginFailure) {
                    fail(e.code, if (e.code == "timeout") WebEvent.SessionTimeout else WebEvent.CallbackUnavailable)
                } catch (_: Exception) {
                    fail("callback-unavailable", WebEvent.CallbackUnavailable)
                }
            }
            else -> {
                if (selected != LoginRoute.AuthTab) {
                    BrowserRedirectActivity.register(this)
                    registered = true
                    if (current.result.isDone) BrowserRedirectActivity.clear(this)
                }
                step.value = Step.Launch
            }
        }
    }

    fun launch(launchers: BrowserLaunchers) {
        val current = request?.takeUnless { it.result.isDone } ?: return
        if (!step.compareAndSet(Step.Launch, Step.Waiting)) return
        try {
            current.access.check()
            route = launchers.launch(route, login)
            current.webEvent(when (route) {
                LoginRoute.AuthTab -> WebEvent.AuthTab
                LoginRoute.CustomTab -> WebEvent.CustomTab
                else -> WebEvent.SystemBrowser
            }, login.initial)
        } catch (failure: PluginFailure) {
            current.result.completeExceptionally(failure)
        } catch (_: Exception) {
            fail("browser-unavailable", WebEvent.BrowserUnavailable)
        }
    }

    fun receive(raw: String, external: Boolean = false) {
        val current = request?.takeUnless { it.result.isDone } ?: return
        if (step.value != Step.Waiting || external != registered) return
        try {
            if (login.callback.complete(raw)) current.returnCallback(raw)
            else if (!external) fail("callback-invalid", WebEvent.CallbackUnavailable)
        } catch (_: PluginFailure) {
            // Untrusted VIEW intents must not be able to terminate someone else's login.
            if (!external) fail("callback-invalid", WebEvent.CallbackUnavailable)
        }
    }

    fun verificationFailed() {
        if (step.value != Step.Waiting) return
        request?.webEvent(WebEvent.VerificationFailed)
        verificationFailed = true
        step.value = Step.ConfirmNative
    }

    fun browserReturned() {
        // Some standalone browsers start in a different task and immediately send
        // RESULT_CANCELED. Only an actual tab close can imply cancellation.
        if (route == LoginRoute.CustomTab && step.value == Step.Waiting) viewModelScope.launch {
            delay(750)
            if (step.value == Step.Waiting) cancel()
        }
    }

    fun cancel() = fail("cancelled", WebEvent.Cancelled)

    fun fail(code: String, event: WebEvent) {
        val current = request ?: return
        if (current.result.completeExceptionally(PluginFailure(code, "网页登录未完成"))) current.webEvent(event)
    }

    override fun onCleared() {
        BrowserRedirectActivity.clear(this)
        fail("session-lost", WebEvent.SessionLost)
    }
}
