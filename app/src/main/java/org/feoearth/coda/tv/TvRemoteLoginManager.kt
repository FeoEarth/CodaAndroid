// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

/**
 * Plugin-generic (auth@1) remote login coordinator for TV Connect Web Companion & Phone App.
 * Drives [ScriptAccounts] on the TV without hardcoding any music platform, streams QR state
 * over WebSocket/SSE, accepts AES-256-GCM encrypted SMS credentials, and gates final account
 * persistence behind TV-side [TvPendingApproval.RemoteLoginConfirm] (Option 2.A).
 */
internal class TvRemoteLoginManager(
    private val scope: CoroutineScope,
    private val broadcastEvent: (String, JSONObject) -> Unit,
    private val enqueueConfirmation: (TvPendingApproval.RemoteLoginConfirm) -> Unit,
) {
    val tvQr = MutableStateFlow<AccountQrProgress?>(null)
    val smsSessions = TvSmsSessions(scope)
    private val activeJob = AtomicReference<Job?>(null)
    private val qrState = AtomicReference(emptyQrState())

    fun currentQrStatus(): JSONObject = JSONObject(qrState.get().toString())

    @Synchronized
    fun cancelQrSession() {
        tvQr.value = null
        activeJob.getAndSet(null)?.cancel()
        val prev = qrState.get()
        if (prev.optBoolean("active", false)) {
            val next = emptyQrState().put("phase", "cancelled").put("message", "已取消登录")
            qrState.set(next)
            broadcastEvent("login_qr", next)
            CodaLogger.event(LogModule.TV, "connect.login.qr.cancel")
        }
    }

    @Synchronized
    fun startQrLogin(
        device: TvPairedDevice,
        providerId: String,
        channelId: String?,
        showOnTv: Boolean,
        model: CodaModel?,
    ): JSONObject {
        if (model == null) {
            return JSONObject().put("ok", false).put("error", "电视播放器尚未就绪")
        }
        val provider = MusicProvider.decode(providerId.trim())
            ?: return JSONObject().put("ok", false).put("error", "未识别的音乐平台")
        val script = provider.scriptPlatform()
            ?: return JSONObject().put("ok", false).put("error", "对应平台插件未启用")
        if (PluginLoginMethod.QR !in pluginLoginMethods { script.has("auth@1", it) }) {
            return JSONObject().put("ok", false).put("error", "${provider.label} 暂不支持扫码登录")
        }
        val record = PluginHub.installed.value.firstOrNull { it.owns(provider.sourceId) }
        val restriction = record?.let { loginRestriction(it, PluginLoginMethod.QR) }
        if (restriction != null) {
            return JSONObject().put("ok", false).put("error", restriction)
        }

        smsSessions.cancel(provider = provider)
        tvQr.value = null
        activeJob.getAndSet(null)?.cancel()
        val sessionId = TvConnectCrypto.generateId("qr")
        val initial = JSONObject()
            .put("ok", true)
            .put("active", true)
            .put("sessionId", sessionId)
            .put("provider", provider.sourceId)
            .put("providerLabel", provider.label)
            .put("channel", channelId.orEmpty())
            .put("phase", "loading")
            .put("message", "正在获取 ${provider.label} 登录二维码…")
            .put("qrUrl", "")
            .put("qrDataUrl", "")
            .put("approvalId", JSONObject.NULL)
            .put("updatedAt", System.currentTimeMillis())
        qrState.set(initial)
        broadcastEvent("login_qr", initial)
        CodaLogger.event(LogModule.TV, "connect.login.qr.start")

        val job = scope.launch(Dispatchers.IO) {
            try {
                val login = ScriptAccounts(script).scan(channelId?.takeIf { it.isNotBlank() }, model.loginForeground) { progress ->
                    if (showOnTv) tvQr.value = progress
                    val phase = when (progress.phase) {
                        QrLoginPhase.Idle, QrLoginPhase.Loading -> "loading"
                        QrLoginPhase.Waiting -> "waiting"
                        QrLoginPhase.Confirming -> "confirming"
                        QrLoginPhase.Saving -> "saving"
                        QrLoginPhase.Expired -> "expired"
                        QrLoginPhase.Failed -> "failed"
                    }
                    val dataUrl = progress.image?.let { bytes ->
                        "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)
                    }.orEmpty()
                    val update = JSONObject()
                        .put("ok", true)
                        .put("active", phase == "loading" || phase == "waiting" || phase == "confirming" || phase == "saving")
                        .put("sessionId", sessionId)
                        .put("provider", provider.sourceId)
                        .put("providerLabel", provider.label)
                        .put("channel", channelId.orEmpty())
                        .put("phase", phase)
                        .put("message", progress.message)
                        .put("qrUrl", progress.url.orEmpty())
                        .put("qrDataUrl", dataUrl)
                        .put("approvalId", JSONObject.NULL)
                        .put("updatedAt", System.currentTimeMillis())
                    qrState.set(update)
                    broadcastEvent("login_qr", update)
                }

                val approval = buildConfirmation(device, provider, login, "扫码登录")
                enqueueConfirmation(approval)
                val waitingConfirm = JSONObject()
                    .put("ok", true)
                    .put("active", false)
                    .put("sessionId", sessionId)
                    .put("provider", provider.sourceId)
                    .put("providerLabel", provider.label)
                    .put("channel", channelId.orEmpty())
                    .put("phase", "awaiting_tv_confirm")
                    .put("message", "扫码已通过，请在电视端按确认保存账号")
                    .put("qrUrl", "")
                    .put("qrDataUrl", "")
                    .put("approvalId", approval.id)
                    .put("updatedAt", System.currentTimeMillis())
                qrState.set(waitingConfirm)
                broadcastEvent("login_qr", waitingConfirm)
                CodaLogger.event(LogModule.TV, "connect.login.qr.scanned")
            } catch (_: CancellationException) {
                // Cancelled explicitly or superseded by another session.
            } catch (_: LoginQrExpired) {
                val expired = JSONObject()
                    .put("ok", true)
                    .put("active", false)
                    .put("sessionId", sessionId)
                    .put("provider", provider.sourceId)
                    .put("providerLabel", provider.label)
                    .put("channel", channelId.orEmpty())
                    .put("phase", "expired")
                    .put("message", "二维码已过期，请点击刷新")
                    .put("qrUrl", "")
                    .put("qrDataUrl", "")
                    .put("approvalId", JSONObject.NULL)
                    .put("updatedAt", System.currentTimeMillis())
                qrState.set(expired)
                broadcastEvent("login_qr", expired)
                CodaLogger.event(LogModule.TV, "connect.login.qr.expired")
            } catch (e: Exception) {
                val msg = (e as? LoginIssue)?.message ?: (e as? java.io.IOException)?.message ?: "扫码登录失败，请重试"
                val failed = JSONObject()
                    .put("ok", false)
                    .put("active", false)
                    .put("sessionId", sessionId)
                    .put("provider", provider.sourceId)
                    .put("providerLabel", provider.label)
                    .put("channel", channelId.orEmpty())
                    .put("phase", "failed")
                    .put("message", msg)
                    .put("qrUrl", "")
                    .put("qrDataUrl", "")
                    .put("approvalId", JSONObject.NULL)
                    .put("updatedAt", System.currentTimeMillis())
                qrState.set(failed)
                broadcastEvent("login_qr", failed)
                CodaLogger.event(LogModule.TV, "connect.login.qr.failed", LogLevel.WARN, error = e)
            }
        }
        activeJob.set(job)
        job.invokeOnCompletion {
            synchronized(this) {
                if (activeJob.compareAndSet(job, null)) tvQr.value = null
            }
        }
        return initial
    }

    suspend fun sendSmsCode(
        device: TvPairedDevice,
        providerId: String,
        country: String,
        phone: String,
    ): JSONObject = withContext(Dispatchers.IO) {
        val provider = MusicProvider.decode(providerId.trim())
            ?: return@withContext JSONObject().put("ok", false).put("error", "未识别的音乐平台")
        val script = provider.scriptPlatform()
            ?: return@withContext JSONObject().put("ok", false).put("error", "对应平台插件未启用")
        if (!script.has("auth@1", "sendSmsCode") || !script.has("auth@1", "smsLogin")) {
            return@withContext JSONObject().put("ok", false).put("error", "${provider.label} 暂不支持短信验证码登录")
        }
        val record = PluginHub.installed.value.firstOrNull { it.owns(provider.sourceId) }
        val restriction = record?.let { loginRestriction(it, PluginLoginMethod.SMS) }
        if (restriction != null) {
            return@withContext JSONObject().put("ok", false).put("error", restriction)
        }
        val (area, cleanPhone) = loginPhone(loginDigits(country.ifBlank { "86" }, 4), phone)
        if (!validLoginPhone(area, cleanPhone)) {
            return@withContext JSONObject().put("ok", false).put("error", "手机号格式无效")
        }
        CodaLogger.event(LogModule.TV, "connect.login.sms.send")
        try {
            if (qrState.get().optString("provider") == provider.sourceId) cancelQrSession()
            val retrySeconds = smsSessions.send(device.id, provider, area, cleanPhone) { awaitCode ->
                ScriptAccounts(script).withLogin {
                    awaitCode(sendCode(cleanPhone, area)) { sms(cleanPhone, area, it) }
                }
            }
            JSONObject()
                .put("ok", true)
                .put("retrySeconds", retrySeconds)
                .put("message", "验证码已发送，请查收短信")
        } catch (e: Exception) {
            CodaLogger.event(LogModule.TV, "connect.login.sms.send_failed", LogLevel.WARN, error = e)
            val msg = (e as? LoginIssue)?.message ?: "发送验证码失败，请重试"
            JSONObject().put("ok", false).put("error", msg)
        }
    }

    suspend fun verifySmsCode(
        device: TvPairedDevice,
        providerId: String,
        country: String,
        phone: String,
        code: String,
    ): JSONObject = withContext(Dispatchers.IO) {
        val provider = MusicProvider.decode(providerId.trim())
            ?: return@withContext JSONObject().put("ok", false).put("error", "未识别的音乐平台")
        val script = provider.scriptPlatform()
            ?: return@withContext JSONObject().put("ok", false).put("error", "对应平台插件未启用")
        if (!script.has("auth@1", "smsLogin")) {
            return@withContext JSONObject().put("ok", false).put("error", "${provider.label} 暂不支持短信验证码登录")
        }
        val (area, cleanPhone) = loginPhone(loginDigits(country.ifBlank { "86" }, 4), phone)
        val cleanCode = otpInput(code)
        if (!validLoginPhone(area, cleanPhone) || cleanCode.length !in 4..8) {
            return@withContext JSONObject().put("ok", false).put("error", "请填写完整的手机号和验证码")
        }
        CodaLogger.event(LogModule.TV, "connect.login.sms.verify")
        try {
            val login = smsSessions.verify(device.id, provider, area, cleanPhone, cleanCode)
            val approval = buildConfirmation(device, provider, login, "短信验证码登录")
            enqueueConfirmation(approval)
            CodaLogger.event(LogModule.TV, "connect.login.sms.verified")
            JSONObject()
                .put("ok", true)
                .put("approvalId", approval.id)
                .put("message", "验证成功，请在电视端按确认保存账号")
        } catch (e: Exception) {
            CodaLogger.event(LogModule.TV, "connect.login.sms.verify_failed", LogLevel.WARN, error = e)
            val msg = (e as? LoginIssue)?.message ?: "验证码校验失败，请重试"
            JSONObject().put("ok", false).put("error", msg)
        }
    }

    private fun buildConfirmation(
        device: TvPairedDevice,
        provider: MusicProvider,
        login: ScriptLogin,
        methodLabel: String,
    ): TvPendingApproval.RemoteLoginConfirm {
        val nickname = login.profile.optString("nickname").ifBlank { login.profile.optString("userId") }
        return TvPendingApproval.RemoteLoginConfirm(
            id = TvConnectCrypto.generateId("apr"),
            fromDeviceName = device.name,
            viaBrowser = device.clientType == "web",
            createdAt = System.currentTimeMillis(),
            title = "保存${provider.label}登录账号",
            details = listOf(
                "来源：$methodLabel（由 ${device.name} 发起）",
                "平台：${provider.label}",
                "账号：$nickname",
                "确认后将在电视端加密保存该账号凭证",
            ),
            provider = provider,
            nickname = nickname,
            login = login,
        )
    }

    private fun emptyQrState(): JSONObject = JSONObject()
        .put("ok", true)
        .put("active", false)
        .put("sessionId", "")
        .put("provider", "")
        .put("providerLabel", "")
        .put("channel", "")
        .put("phase", "idle")
        .put("message", "")
        .put("qrUrl", "")
        .put("qrDataUrl", "")
        .put("approvalId", JSONObject.NULL)
        .put("updatedAt", 0L)

    companion object {
        fun readPlatformMethodsJson(provider: MusicProvider): JSONObject {
            val script = provider.scriptPlatform()
            val methods = pluginLoginMethods { script?.has("auth@1", it) == true }
            val methodNames = JSONArray()
            methods.forEach { methodNames.put(it.name.lowercase()) }
            val channels = JSONArray()
            script?.metadata("auth@1")?.optJSONArray("qrChannels")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    channels.put(
                        JSONObject()
                            .put("id", obj.optString("id", ""))
                            .put("name", obj.optString("name", provider.label))
                            .put("prompt", obj.optString("prompt", "")),
                    )
                }
            }
            val record = PluginHub.installed.value.firstOrNull { it.owns(provider.sourceId) }
            val restricted = record?.let { r ->
                methods.firstOrNull()?.let { loginRestriction(r, it) }
            }
            return JSONObject()
                .put("methods", methodNames)
                .put("supportsQr", PluginLoginMethod.QR in methods)
                .put("supportsSms", PluginLoginMethod.SMS in methods)
                .put("supportsWeb", PluginLoginMethod.Web in methods)
                .put("qrChannels", channels)
                .put("restrictedReason", restricted ?: JSONObject.NULL)
        }
    }
}
