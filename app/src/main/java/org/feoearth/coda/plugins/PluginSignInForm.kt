// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Credentials and phone numbers are deliberately absent from saved state. */
@Composable
internal fun PluginSignInForm(
    adapter: ScriptPlatformAdapter, method: PluginLoginMethod, enabled: Boolean, onCancel: () -> Unit,
    work: AccountLoginWork, revision: Int,
    save: suspend (ScriptLogin) -> Unit,
) {
    val cooldown = work.smsDeadline(adapter.provider)
    val form = remember { PluginLoginForm(method == PluginLoginMethod.Web, cooldown) }
    val store by rememberUpdatedState(save)
    val focus = LocalFocusManager.current
    LaunchedEffect(form) {
        work.run(adapter.provider, revision) { form.run(adapter) { store(it) } }
    }
    LaunchedEffect(form, cooldown.longValue) { form.countDown() }
    val colors = MaterialTheme.colorScheme
    val provider = adapter.provider
    val pending by form.verification.pending.collectAsState()
    val checking by form.verification.checking.collectAsState()
    val retry = pending
    val tv = LocalTvEnvironment.current.active
    val keyboard = LocalSoftwareKeyboardController.current
    val submit = {
        if (tv) keyboard?.hide() else focus.clearFocus()
        form.submit(true)
    }
    if (!form.web) SmsRows(form, enabled, submit)
    val feedback = when (form.stage) {
        LoginStage.Input, LoginStage.Sending, LoginStage.Success -> ""
        LoginStage.Waiting -> stringResource(R.string.login_sms_sent)
        LoginStage.Verifying -> when {
            retry != null -> stringResource(when (retry.fault.issue) {
                NetworkIssue.Dns -> R.string.login_profile_dns
                NetworkIssue.Proxy -> R.string.login_profile_proxy
                else -> R.string.login_profile_network
            })
            else -> ""
        }
        LoginStage.Failed -> form.problem?.message.orEmpty()
    }
    if (feedback.isNotBlank()) Text(feedback, Modifier.padding(vertical = 10.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall,
        color = if (form.stage == LoginStage.Failed) colors.error else colors.onSurfaceVariant,
        textAlign = TextAlign.Center)
    form.problem?.help?.let { LoginRecovery(provider, it, onCancel) }
    CodaAction(onClick = { if (retry != null) retry.resume() else submit() },
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp), prominent = true,
        enabled = enabled && (retry != null || form.canSubmit)) {
        if (form.stage == LoginStage.Verifying && retry == null)
            CircularProgressIndicator(Modifier.size(16.dp), color = LocalContentColor.current, strokeWidth = 2.dp)
        Text(when {
            retry != null -> stringResource(R.string.login_profile_continue)
            form.stage == LoginStage.Success -> stringResource(R.string.login_success)
            form.stage == LoginStage.Verifying -> stringResource(when {
                !enabled || form.retrySave -> R.string.login_saving
                checking -> R.string.login_profile_loading
                form.web -> R.string.login_web_wait
                else -> R.string.login_verifying
            })
            form.retrySave -> stringResource(R.string.login_save_retry)
            form.web -> stringResource(if (form.stage == LoginStage.Failed) R.string.login_web_retry else R.string.login_web_action)
            else -> stringResource(R.string.login_sms_action)
        })
    }
}

@Composable
private fun SmsRows(form: PluginLoginForm, enabled: Boolean, submit: () -> Unit) {
    val phone = remember { FocusRequester() }
    val otp = remember { FocusRequester() }
    val editable = enabled && !form.busy && !form.retrySave
    val next = {
        if (form.canSend) form.submit(false) else if (form.sent && editable) otp.requestFocus()
        Unit
    }
    LaunchedEffect(form.sent, form.problem) {
        if (form.sent && editable && (form.code.isEmpty() || form.problem?.wrongCode == true)) otp.requestFocus()
    }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.onSurface.copy(alpha = .045f), ContinuousGlassShape(14.dp))) {
        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("+")
            LoginInput(form.country, { form.number(prefix = it) }, stringResource(R.string.login_sms_country), ContentType.PhoneCountryCode, editable,
                Modifier.widthIn(max = 96.dp).weight(1f), action = { phone.requestFocus() })
            VerticalDivider(Modifier.height(22.dp).padding(horizontal = 9.dp))
            LoginInput(form.phone, { form.number(number = it) }, stringResource(R.string.login_sms_number), ContentType.PhoneNumberNational,
                editable, Modifier.weight(2.6f).focusRequester(phone), action = next)
        }
        HorizontalDivider(Modifier.padding(start = 14.dp), color = MaterialTheme.colorScheme.outlineVariant)
        BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp)) {
            val compact = maxWidth < 238.dp * LocalDensity.current.fontScale
            @Composable fun Code(modifier: Modifier) = LoginInput(form.code, form::enter, stringResource(R.string.login_sms_otp), ContentType.SmsOtpCode,
                editable && form.sent, modifier.heightIn(min = 52.dp).focusRequester(otp), secret = true,
                action = { if (form.canSubmit) submit() })
            @Composable fun Send() {
                TextButton(onClick = { form.submit(false) }, enabled = enabled && form.canSend) {
                    Text(when {
                        form.stage == LoginStage.Sending -> stringResource(R.string.login_sms_sending)
                        form.seconds > 0 -> stringResource(R.string.login_sms_countdown, form.seconds)
                        form.sent -> stringResource(R.string.login_sms_resend)
                        else -> stringResource(R.string.login_sms_send)
                    })
                }
            }
            if (compact) Column(horizontalAlignment = Alignment.End) { Code(Modifier.fillMaxWidth()); Send() }
            else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Code(Modifier.weight(1f)); Send() }
        }
    }
}

@Composable
private fun LoginInput(
    value: String, change: (String) -> Unit, label: String, type: ContentType, enabled: Boolean,
    modifier: Modifier, secret: Boolean = false, action: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tv = LocalTvEnvironment.current.active
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    if (tv) {
        val bridge = LocalTvRemoteInputBridge.current
        val fieldId = remember(label) { "login-input:${label.hashCode()}:${System.identityHashCode(interaction)}" }
        val latestChange by rememberUpdatedState(change)
        val latestAction by rememberUpdatedState(action)
        LaunchedEffect(focused, value, bridge, enabled, secret) {
            if (bridge != null) {
                if (focused && enabled && !secret) {
                    bridge.focus(
                        TvInputTarget(
                            id = fieldId,
                            label = label,
                            value = value,
                            submitLabel = "确认",
                            isSecret = false,
                            onValue = { latestChange(it) },
                            onSubmit = { latestChange(it); latestAction() },
                        ),
                    )
                } else {
                    bridge.blur(fieldId)
                }
                CodaApplication.currentOrNull()?.tvConnect?.notifyInputFocusChanged()
            }
        }
        DisposableEffect(bridge, fieldId) {
            onDispose {
                bridge?.blur(fieldId)
                CodaApplication.currentOrNull()?.tvConnect?.notifyInputFocusChanged()
            }
        }
    }
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp)
    val frame = if (tv && focused) {
        Modifier.border(2.dp, colors.primary, shape).padding(horizontal = 8.dp)
    } else Modifier
    BasicTextField(value, change, modifier.tvFieldNavigation().semantics { contentType = type; contentDescription = label },
        enabled = enabled, singleLine = true, interactionSource = interaction,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.NumberPassword else KeyboardType.Phone,
            imeAction = if (secret) ImeAction.Done else ImeAction.Next),
        keyboardActions = KeyboardActions(onNext = { action() }, onDone = { action() }),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        decorationBox = { input ->
            Box(Modifier.heightIn(min = 48.dp).then(frame).padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(label, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                input()
            }
        })
}
