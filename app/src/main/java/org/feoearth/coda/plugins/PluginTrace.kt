// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.util.concurrent.CancellationException
import kotlinx.coroutines.withContext

internal fun PluginStage.module() = when (this) {
    PluginStage.Dispatch -> LogModule.IPC
    PluginStage.QuickJS, PluginStage.Start, PluginStage.Lost, PluginStage.Recover, PluginStage.Stop -> LogModule.QUICKJS
    PluginStage.Transfer -> LogModule.NETWORK
    PluginStage.Login, PluginStage.Import, PluginStage.Review -> LogModule.UI
    PluginStage.Lyrics -> LogModule.LYRICS
    PluginStage.Audio, PluginStage.Compare -> LogModule.PLAYBACK
    PluginStage.Download -> LogModule.DOWNLOAD
    PluginStage.Home, PluginStage.Search, PluginStage.Library -> LogModule.LIBRARY
    PluginStage.Save, PluginStage.Confirm, PluginStage.Switch, PluginStage.Logout -> LogModule.ACCOUNT
    else -> LogModule.PLUGIN
}

internal fun authStage(member: String): PluginStage? = when (member) {
    "createQr" -> PluginStage.QR
    "checkLogin" -> PluginStage.Poll
    "sendSmsCode" -> PluginStage.SMS
    "smsLogin" -> PluginStage.Submit
    "webLogin" -> PluginStage.Web
    "getProfile" -> PluginStage.Profile
    "restoreSession" -> PluginStage.Restore
    "refreshSession" -> PluginStage.Renew
    "validate" -> PluginStage.Validate
    "revoke" -> PluginStage.Logout
    else -> null
}

internal fun PluginStage.isLogin() = this == PluginStage.QR || this == PluginStage.Poll ||
    this == PluginStage.SMS || this == PluginStage.Submit || this == PluginStage.Web || this == PluginStage.Profile

private val homeCapabilities = setOf("coda.home@1", "coda.browse@1", "coda.charts@1", "recommendations@1", "explore@1")

internal val discoveryCapabilities = homeCapabilities + "search@1"

internal fun Throwable.pluginCancelled() = this is InterruptedException || this is CancellationException ||
    this is PluginFailure && code == "cancelled" || this is LoginIssue && reason == LoginReason.Cancelled

/** Span ownership stays in the app process. JS never supplies a trace, a log key or a detail string. */
internal fun pluginResult(
    manifest: PluginManifest?, stage: PluginStage, member: String? = null, error: Throwable? = null,
    started: Long = 0, final: Boolean = true, trace: LogTrace? = null,
    outcome: PluginOutcome = PluginOutcome.OK, status: Int? = null,
) {
    if (!CodaLogger.enabled(LogLevel.ERROR)) return
    val result = when {
        error == null -> outcome
        error.pluginCancelled() -> PluginOutcome.Cancelled
        error is PluginFailure && error.code in setOf("rejected", "refused") -> PluginOutcome.Rejected
        (error as? PluginFailure)?.code == "auth-required" && (outcome == PluginOutcome.Pending || stage == PluginStage.Home ||
            stage == PluginStage.QuickJS && member?.substringBeforeLast('.') in homeCapabilities) -> PluginOutcome.Pending
        else -> PluginOutcome.Failed
    }
    val level = when (result) {
        PluginOutcome.Failed, PluginOutcome.Expired, PluginOutcome.Rejected -> if (final) LogLevel.ERROR else LogLevel.WARN
        PluginOutcome.Partial -> LogLevel.WARN
        PluginOutcome.Pending, PluginOutcome.Waiting, PluginOutcome.Scanned -> LogLevel.DEBUG
        else -> LogLevel.INFO
    }
    if (!CodaLogger.enabled(level)) return
    val login = if (stage.isLogin() && error is PluginFailure) loginIssue(error) else null
    val fields = PluginLogFields.create(manifest, stage, result, member, error, login, status = status)
    CodaLogger.plugin(stage.module(), fields, level, if (started == 0L) 0 else (System.nanoTime() - started) / 1_000_000, trace)
}

internal inline fun <T> pluginSpan(
    manifest: PluginManifest?, stage: PluginStage, member: String? = null, final: Boolean = true,
    block: () -> T,
): T {
    val trace = CodaLogger.child() ?: return block()
    return CodaLogger.withTrace(trace) {
        val started = System.nanoTime()
        try {
            block().also { pluginResult(manifest, stage, member, started = started) }
        } catch (failure: Exception) {
            pluginResult(manifest, stage, member, failure, started, final)
            throw failure
        }
    }
}

internal suspend inline fun <T> pluginAction(
    manifest: PluginManifest?, stage: PluginStage, member: String? = null,
    guest: Boolean = false, crossinline block: suspend () -> T,
): T {
    val trace = CodaLogger.child() ?: return block()
    return withContext(CodaLogger.context(trace)) {
        val started = System.nanoTime()
        try {
            block().also { pluginResult(manifest, stage, member, started = started) }
        } catch (failure: Exception) {
            val pending = stage == PluginStage.Search && guest && failure.guestLoginRequired(null)
            pluginResult(manifest, stage, member, failure, started,
                outcome = if (pending) PluginOutcome.Pending else PluginOutcome.Failed)
            throw failure
        }
    }
}

internal fun logPluginNetwork(manifest: PluginManifest, event: PluginNetworkEvent) {
    if (!CodaLogger.enabled()) return
    val outcome = event.outcome
    val level = if (outcome == PluginOutcome.Failed) LogLevel.WARN else LogLevel.INFO
    CodaLogger.plugin(LogModule.NETWORK, PluginLogFields.create(manifest, PluginStage.Transfer,
        outcome, event.operation, network = event), level, event.elapsedMs)
}

internal fun MusicProvider.pluginManifest() = PluginHub.installed.value.firstOrNull { it.owns(sourceId) }?.manifest
