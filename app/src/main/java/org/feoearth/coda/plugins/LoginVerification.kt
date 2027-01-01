// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Owned by one visible form. Only an opaque signal reaches Compose. The existing
 * QuickJS promise keeps the grant in its isolated login context until it settles.
 * Do not extract secrets, replay a callback, or create a provisional account.
 */
internal class LoginVerification {
    class Pause(val fault: TransportFault) {
        internal val decision = CompletableFuture<Unit>()
        fun resume() = decision.complete(Unit)
    }

    private val mutable = MutableStateFlow<Pause?>(null)
    val pending = mutable.asStateFlow()
    val checking = MutableStateFlow(false)

    suspend fun <T> during(block: suspend () -> T): T = try {
        withContext(current.asContextElement(this)) { block() }
    } finally {
        mutable.value?.decision?.cancel(false)
        mutable.value = null
        checking.value = false
    }

    // A web login has a ten-minute outer deadline. Wait only on an interactive
    // worker, never in the HTTP client, JS thread, or search / playback pool.
    fun awaitRetry(fault: TransportFault): Boolean {
        val pause = Pause(fault)
        if (!mutable.compareAndSet(null, pause)) return false
        try {
            pause.decision.get(120, TimeUnit.SECONDS)
            return CodaHostJob.stillAwaited() && !Thread.currentThread().isInterrupted
        } catch (_: TimeoutException) {
            throw PluginFailure("login-session-expired", "登录验证已超时")
        } finally {
            mutable.compareAndSet(pause, null)
            pause.decision.cancel(false)
        }
    }

    companion object {
        val current = ThreadLocal<LoginVerification>()
    }
}

/** Track only this invocation's exchange, never token contents or a plugin-provided error description. */
internal class WebLoginProgress(
    private val directProfile: Boolean = false,
    private val verification: LoginVerification? = LoginVerification.current.get(),
) {
    enum class Step { Waiting, Denied, Returned, Exchange, Profile }
    @Volatile private var step = if (directProfile) Step.Profile else Step.Waiting
    @Volatile private var exchanged = false
    @Volatile private var fault: TransportFault? = null
    private var resumes = 0
    val exchanging get() = step == Step.Exchange
    val verifying get() = step == Step.Profile

    fun begin(method: String, request: JSONObject?): Step {
        fault = null
        if (method == "ui.webSession") {
            step = Step.Waiting
            exchanged = false
            verification?.checking?.value = false
        }
        if (step == Step.Waiting || step == Step.Denied) return step
        // A plugin may fetch its own profile before returning credentials. Require
        // both an accepted exchange and a later authenticated request for that case.
        val headers = request?.optJSONObject("headers")
        val authorization = headers?.keys()?.asSequence()?.firstOrNull { it.equals("Authorization", true) }
        step = when {
            method != "net.fetch" || request == null -> Step.Returned
            request.opt("method") == "POST" && request.opt("codeExchange") == true -> Step.Exchange
            directProfile || exchanged && authorization != null &&
                headers.optString(authorization).startsWith("Bearer ", true) -> Step.Profile
            else -> Step.Returned
        }
        if (verifying) verification?.checking?.value = true
        return step
    }

    fun <T> execute(started: Step, action: () -> T): T {
        while (true) {
            try {
                val result = action()
                if (step == started) {
                    fault = null
                    if (started == Step.Exchange)
                        exchanged = (result as? JSONObject)?.optInt("status") in 200..299
                }
                return result
            } catch (error: PluginFailure) {
                if (step != started) throw error
                fault = error.transport
                val reason = error.transport
                if (started != Step.Profile || verification == null || !error.allowResume || reason == null ||
                    !reason.transientForLogin() || !CodaHostJob.stillAwaited() || resumes >= 3 ||
                    !verification.awaitRetry(reason)) throw error
                resumes++
            }
        }
    }

    fun returned(response: JSONObject?) {
        val callback = response?.opt("url") as? String ?: return
        step = if (oauthError(callback) == "access_denied") Step.Denied else Step.Returned
    }

    fun transport(code: String) = fault.takeIf { code == "network" || code == "timeout" }
    fun failureCode(code: String) =
        if (step == Step.Denied && code in setOf("cancelled", "refused", "rejected")) "oauth-denied" else code
}

private fun TransportFault.transientForLogin() = when (this) {
    TransportFault.DnsLookup, TransportFault.DnsServer, TransportFault.DnsTimeout, TransportFault.DnsNoAddress,
    TransportFault.DnsNotFound, TransportFault.DnsChanged, TransportFault.ProxyDns, TransportFault.ProxyConnect,
    TransportFault.ProxyTimeout, TransportFault.ProxyClosed, TransportFault.Timeout, TransportFault.Closed,
    TransportFault.Reset, TransportFault.Connection, TransportFault.Http2Closed, TransportFault.RefusedStream,
    TransportFault.HandshakeClosed, TransportFault.HandshakeTimeout -> true
    else -> false
}
