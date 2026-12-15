// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal enum class LoginStage { Input, Sending, Waiting, Verifying, Success, Failed }

/** One login flow owns a channel, a temporary plugin session and all transient inputs.
 * Starting a form does not acquire a login lock until the user takes an action. */
@Stable
internal class PluginLoginForm(val web: Boolean, private val cooldown: MutableState<Long>) {
    private val actions = Channel<Boolean>(capacity = 1)
    val verification = LoginVerification()
    var stage by mutableStateOf(LoginStage.Input)
        private set
    var problem by mutableStateOf<LoginIssue?>(null)
        private set
    var country by mutableStateOf("86")
        private set
    var phone by mutableStateOf("")
        private set
    var code by mutableStateOf("")
        private set
    var sent by mutableStateOf(false)
        private set
    var seconds by mutableIntStateOf(remaining())
        private set
    var retrySave by mutableStateOf(false)
        private set
    val busy get() = stage in setOf(LoginStage.Sending, LoginStage.Verifying, LoginStage.Success)
    val canSend get() = !web && !retrySave && !busy && seconds == 0 && validLoginPhone(country, phone)
    val canSubmit get() = !busy && (problem?.retrySeconds ?: 0) == 0 &&
        (retrySave || web || sent && code.length in 4..8)

    private fun remaining(): Int = ((cooldown.value - SystemClock.elapsedRealtime() + 999) / 1000).coerceIn(0, 3600).toInt()
    private fun waitFor(seconds: Int) {
        cooldown.value = SystemClock.elapsedRealtime() + seconds * 1000L
        this.seconds = remaining()
    }

    suspend fun countDown() {
        while (seconds > 0) {
            delay(1000)
            seconds = remaining()
        }
        if (problem?.retrySeconds?.let { it > 0 } == true) resetError()
    }

    private fun resetError() {
        if (seconds > 0 && (problem?.retrySeconds ?: 0) > 0) return
        problem = null
        stage = if (sent) LoginStage.Waiting else LoginStage.Input
    }

    fun number(prefix: String = country, number: String = phone) {
        if (busy || retrySave) return
        val area = loginDigits(prefix, 4)
        val value = loginPhone(area, number)
        if (area == country && value == phone) return
        country = area
        phone = value
        code = ""
        sent = false
        resetError()
    }

    fun enter(value: String) {
        if (busy || !sent) return
        code = otpInput(value)
        resetError()
    }

    fun submit(login: Boolean) {
        if (if (login) !canSubmit else !canSend) return
        if (actions.trySend(login).isFailure) return
        problem = null
        stage = if (login) LoginStage.Verifying else LoginStage.Sending
    }

    suspend fun run(adapter: ScriptPlatformAdapter, save: suspend (ScriptLogin) -> Unit) {
        while (true) {
            val first = actions.receive()
            try {
                withContext(CodaLogger.context()) {
                    ScriptAccounts(adapter).withLogin { process(first, save) }
                }
                return
            } catch (issue: LoginIssue) {
                if (issue.reason != LoginReason.Cancelled) throw issue
                // Closing a verification page abandons the challenge. Leave the
                // form open for a new attempt without showing a plugin error.
                sent = false
                code = ""
                resetError()
            }
        }
    }

    private suspend fun ScriptAccounts.process(first: Boolean, save: suspend (ScriptLogin) -> Unit) {
        var submit = first
        var verified: ScriptLogin? = null
        val method = if (this@PluginLoginForm.web) "webLogin" else "smsLogin"
        val source = manifest
        while (true) {
            val member = if (retrySave) "save" else if (submit) method else "sendSmsCode"
            val started = System.nanoTime()
            pluginResult(source, PluginStage.Login, "auth@1.$member", outcome = PluginOutcome.Started)

            try {
                if (submit) {
                    val result = verified ?: if (this@PluginLoginForm.web) verification.during { web() }
                        else sms(phone, country, code)
                    verified = result
                    code = ""
                    save(result)
                    stage = LoginStage.Success
                    retrySave = false
                    sent = false
                    phone = ""
                    pluginResult(source, PluginStage.Login, "auth@1.$member", started = started)
                    return
                }
                sent = false
                code = ""
                val retry = sendCode(phone, country)
                sent = true
                waitFor(retry)
                stage = LoginStage.Waiting
                pluginResult(source, PluginStage.Login, "auth@1.$member", started = started, outcome = PluginOutcome.Waiting)
            } catch (e: CancellationException) {
                pluginResult(source, PluginStage.Login, "auth@1.$member", e, started)
                throw e
            } catch (e: Exception) {
                pluginResult(source, PluginStage.Login, "auth@1.$member", e, started, final = false)
                val issue = e as? LoginIssue ?: LoginIssue("未能完成登录，请重试", SettingsPage.PluginDiagnostics)
                if (issue.reason == LoginReason.Cancelled) throw issue
                retrySave = verified != null && issue.reason == LoginReason.SaveFailed
                if (!retrySave) verified = null
                problem = issue
                if (issue.expired) sent = false
                if (issue.expired || issue.wrongCode) code = ""
                if (issue.retrySeconds > 0) waitFor(maxOf(seconds, issue.retrySeconds))
                stage = LoginStage.Failed
            }
            submit = actions.receive()
        }
    }
}
