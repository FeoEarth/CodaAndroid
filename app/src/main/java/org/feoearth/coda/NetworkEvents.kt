// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException

internal enum class NetworkIssue(@androidx.annotation.StringRes val label: Int) {
    SigningConfig(R.string.diag_sign_config), SigningConsent(R.string.diag_sign_consent),
    TokenRequired(R.string.diag_token_required), TokenRejected(R.string.diag_token_rejected),
    Protocol(R.string.diag_sign_protocol), Http(R.string.diag_http), Credentials(R.string.diag_credentials), Permission(R.string.diag_permission),
    Local(R.string.diag_local), Dns(R.string.diag_dns), FakeIp(R.string.diag_fakeip), Proxy(R.string.diag_proxy),
    Tls(R.string.diag_tls), Timeout(R.string.diag_timeout), Server(R.string.diag_server), Rejected(R.string.diag_rejected),
    Connection(R.string.diag_connection), Callback(R.string.diag_callback), Host(R.string.diag_host), Package(R.string.diag_package)
}

internal enum class NetworkStage(@androidx.annotation.StringRes val label: Int) {
    Signing(R.string.diag_signing), Request(R.string.diag_request), Install(R.string.diag_install), Web(R.string.diag_web), OAuth(R.string.diag_oauth), Media(R.string.diag_media), Source(R.string.diag_source)
}

// Deliberately no string fields. Do not accept URLs, free-form exceptions, headers or plugin messages.
internal data class NetworkIncident(
    val time: Long, val stage: NetworkStage, val issue: NetworkIssue, val status: Int?,
    val diagnosis: TransportDiagnosis? = null, val path: TransportPath? = null,
) {
    fun details(context: android.content.Context) = listOfNotNull(
        java.time.Instant.ofEpochMilli(time).toString(), context.getString(stage.label),
        path?.let { context.getString(it.label) }, diagnosis?.let { context.getString(it.fault.label) },
        diagnosis?.type?.name, diagnosis?.cause?.name,
        if (diagnosis?.fault == TransportFault.HandshakeClosed && path != null && path != TransportPath.Direct)
            context.getString(R.string.diag_check_route_rules) else null,
    ).joinToString(" · ")

    fun summary(context: android.content.Context) = details(context) + " · " + context.getString(issue.label) +
        (status?.let { " (HTTP $it)" } ?: "")
}

internal object NetworkEvents {
    private val recent = MutableStateFlow<List<NetworkIncident>>(emptyList())
    val errors = recent.asStateFlow()

    fun clear() { recent.value = emptyList() }

    fun record(
        issue: NetworkIssue, stage: NetworkStage = NetworkStage.Request, status: Int? = null,
        diagnosis: TransportDiagnosis? = null, path: TransportPath? = null,
    ) {
        if (!CodaLogger.enabled(LogLevel.ERROR)) return
        val event = NetworkIncident(System.currentTimeMillis(), stage, issue, status?.takeIf { it in 400..599 }, diagnosis, path)
        recent.update { listOf(event) + it.take(63) }
    }

    fun response(status: Int, stage: NetworkStage = NetworkStage.Request) {
        if (status in 400..599) record(if (status >= 500) NetworkIssue.Server else NetworkIssue.Rejected, stage, status)
    }

    fun signing(error: PluginFailure, status: Int?) {
        val issue = when (error.code) {
            "signer-config" -> NetworkIssue.SigningConfig
            "signer-account", "signer-permission" -> NetworkIssue.SigningConsent
            "signer-token-required" -> NetworkIssue.TokenRequired
            "signer-token-rejected" -> NetworkIssue.TokenRejected
            "signer-protocol" -> NetworkIssue.Protocol
            "signer-unavailable" -> NetworkIssue.Server
            "signer-forbidden", "rate-limited" -> NetworkIssue.Rejected
            "permission-denied" -> NetworkIssue.Permission
            else -> return // Transport failures are already recorded with a diagnosis.
        }
        record(issue, NetworkStage.Signing, status)
    }

    fun failure(
        error: Throwable, stage: NetworkStage = NetworkStage.Request,
        diagnosis: TransportDiagnosis? = null, path: TransportPath? = null,
    ) {
        if (!CodaLogger.enabled(LogLevel.ERROR) || error.pluginCancelled()) return
        val issue = when (error) {
            is SourceHttpBlocked -> NetworkIssue.Http
            is CustomSourceAccessDenied, is CustomSourceApprovalRequired -> NetworkIssue.Permission
            is PluginFailure -> when (error.code) {
                "permission-denied", "permission" -> NetworkIssue.Permission
                "timeout" -> NetworkIssue.Timeout
                "refused", "rejected" -> NetworkIssue.Rejected
                else -> NetworkIssue.Connection
            }
            is IOException -> {
                val detail = diagnosis ?: diagnoseTransport(error)
                if (detail.fault != TransportFault.Connection || stage != NetworkStage.Install) {
                    record(detail.fault.issue, stage, (error as? PluginTunnelFailure)?.status, detail, path)
                    return
                }
                NetworkIssue.Package
            }
            else -> if (stage == NetworkStage.Install) NetworkIssue.Package else NetworkIssue.Connection
        }
        record(issue, stage)
    }
}
