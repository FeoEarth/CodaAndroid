// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal enum class TokenEdit(val label: Int) {
    Keep(R.string.signing_keep), Replace(R.string.signing_replace), Clear(R.string.signing_clear)
}

/** One in-memory form for one destination. Neither the input nor a stored secret belongs in saved state. */
internal class ServiceDraft(val address: String?, saved: ServiceBinding?, val supportsBundled: Boolean = false) {
    val same = saved?.takeIf { it.endpoint == address }
    val switching = saved != null && same == null && address != null
    var confirmed by mutableStateOf(false)
    var anonymous by mutableStateOf(same?.anonymous == true)
    var grants by mutableStateOf(same?.accounts.orEmpty())
    var edit by mutableStateOf(if (same?.token != null) TokenEdit.Keep else TokenEdit.Replace)
        private set
    var token by mutableStateOf("")
        private set
    private var overflow by mutableStateOf(false)

    fun choose(mode: TokenEdit) {
        input("")
        edit = mode
    }

    fun input(raw: String) {
        // Reject the entire paste. Leaving the previous valid text here silently submits a stale token.
        overflow = raw.length > 4112
        token = if (overflow) "" else raw
    }

    private fun replacement() = if (edit != TokenEdit.Replace || token.isEmpty()) null
        else runCatching { serviceToken(token) }.getOrNull()

    enum class Status(val hint: Int? = null) {
        Ready, Unchanged, InvalidAddress,
        Empty(R.string.signing_empty), ConfirmSwitch(R.string.signing_switch),
        InvalidToken(R.string.signing_invalid_token), NeedToken(R.string.signing_need_token),
        SameRejected(R.string.signing_same_rejected), RevokeFirst(R.string.signing_clear_note)
    }

    fun status(challenged: Boolean): Status {
        if (address == null) return Status.InvalidAddress
        val value = replacement()
        if (overflow || token.isNotEmpty() && value == null) return Status.InvalidToken
        val clear = edit == TokenEdit.Clear
        val access = anonymous || grants.isNotEmpty()
        val adding = anonymous && same?.anonymous != true || !same?.accounts.orEmpty().containsAll(grants)
        if (edit == TokenEdit.Replace && same?.token != null && value == null) return Status.NeedToken
        if (challenged) {
            if (clear && access && (!supportsBundled || adding)) return Status.RevokeFirst
            if (value != null && value == same?.token?.value) return Status.SameRejected
            if (adding && value == null) return Status.NeedToken
        }
        if (same == null && value == null && !access) return Status.Empty
        if (switching && !confirmed) return Status.ConfirmSwitch
        if (same != null && !clear && (value == null || value == same.token?.value) &&
            anonymous == same.anonymous && grants == same.accounts) return Status.Unchanged
        return Status.Ready
    }

    /** Freeze all fields before the intake hands the operation to its background dispatcher. */
    fun prepare(services: PluginServices, record: PluginRecord, spec: ServiceSpec): (() -> Unit)? {
        val url = address ?: return null
        if (status(same?.challenges?.state?.value?.isNotEmpty() == true) != Status.Ready) return null
        val value = replacement()
        val clear = edit == TokenEdit.Clear
        val allowAnonymous = anonymous
        val allowedAccounts = grants.toSet()
        return { services.review(record, spec, url, value, clear, allowAnonymous, allowedAccounts) }
    }
}
