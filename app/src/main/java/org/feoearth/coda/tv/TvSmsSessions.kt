// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap

internal typealias TvAwaitSmsCode = suspend (Int, suspend (String) -> ScriptLogin) -> ScriptLogin

/** Keep the plugin challenge and its provider lock alive between the two HTTP requests. */
internal class TvSmsSessions(private val scope: CoroutineScope) {
    private class Attempt(val code: String, val result: CompletableDeferred<ScriptLogin>)
    private class Session(val owner: String, val country: String, val phone: String) {
        val sent = CompletableDeferred<Int>()
        val attempts = Channel<Attempt>(1)
        lateinit var job: Job
    }

    private val sessions = ConcurrentHashMap<MusicProvider, Session>()

    suspend fun send(
        owner: String, provider: MusicProvider, country: String, phone: String,
        challenge: suspend (TvAwaitSmsCode) -> ScriptLogin,
    ): Int {
        val session = Session(owner, country, phone)
        session.job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var verified: Attempt? = null
            try {
                val login = withTimeout(300_000L) {
                    challenge { seconds, verify ->
                        session.sent.complete(seconds)
                        var success: ScriptLogin? = null
                        while (success == null) {
                            val attempt = session.attempts.receive()
                            try {
                                success = verify(attempt.code)
                                verified = attempt
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                attempt.result.completeExceptionally(error)
                            }
                        }
                        success
                    }
                }
                verified?.result?.complete(login)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                session.sent.completeExceptionally(error)
                verified?.result?.completeExceptionally(error)
            }
        }
        var previous: Session? = null
        val selected = sessions.compute(provider) { _, old ->
            if (old != null && old.owner != owner) return@compute old
            previous = old
            session
        }
        if (selected !== session) {
            session.job.cancel()
            throw LoginIssue("该平台正在其他设备上登录")
        }
        previous?.job?.cancel()
        session.job.invokeOnCompletion {
            sessions.remove(provider, session)
            session.sent.completeExceptionally(expired())
        }
        session.job.start()
        return session.sent.await()
    }

    suspend fun verify(owner: String, provider: MusicProvider, country: String, phone: String, code: String): ScriptLogin {
        val session = sessions[provider]?.takeIf {
            it.owner == owner && it.country == country && it.phone == phone && it.sent.isCompleted
        } ?: throw expired()
        val result = CompletableDeferred<ScriptLogin>()
        val handle = session.job.invokeOnCompletion { result.completeExceptionally(expired()) }
        try {
            if (!session.attempts.trySend(Attempt(code, result)).isSuccess) throw LoginIssue("正在验证，请稍后重试")
            return result.await()
        } finally {
            handle.dispose()
        }
    }

    fun cancel(owner: String? = null, provider: MusicProvider? = null) {
        sessions.forEach { (key, session) ->
            if ((owner == null || owner == session.owner) && (provider == null || key == provider)) session.job.cancel()
        }
    }

    private fun expired() = LoginIssue("请重新获取验证码", reason = LoginReason.SessionLost)
}
