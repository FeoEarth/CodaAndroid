// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/** Only these fixed, host-defined values can cross the diagnostic boundary. */
internal enum class PluginCryptoStep(val label: String) {
    RsaImport("RSA 公钥导入"), RsaEncrypt("RSA 加密"), Cipher("对称加解密")
}

internal class PluginFailure(
    val code: String, message: String, val details: Any? = null,
    val noResponseCookies: Boolean = false,
    val codeExchange: Boolean = false,
    // App-side evidence only. Never send retry decisions or transport objects through JS.
    val transport: TransportFault? = null,
    val allowResume: Boolean = false,
    val verifyingProfile: Boolean = false,
    // Populated only by the app side, never by details.status from a script.
    val responseStatus: Int? = null,
    val cryptoStep: PluginCryptoStep? = null,
) : IOException(message)

internal enum class SourceMode { Enabled, MatchOnly, Disabled }

internal data class PluginGrants(
    val permissions: Set<String> = emptySet(),
    val hosts: Set<String> = emptySet(),
    val addresses: AddressBook = emptyMap(),
    val deniedFeatures: Set<String> = setOf("prefetch", "automatic", "probe", "reports", "upload"),
    val loginPage: Boolean = false,
    val dynamicMedia: Boolean = false,
) {
    internal val requests = kotlinx.coroutines.flow.MutableStateFlow(emptySet<String>())

    fun validate(manifest: PluginManifest) {
        require(manifest.permissions.containsAll(permissions) && manifest.hosts.containsAll(hosts)) { "权限超出插件声明" }
        require(!loginPage || "ui.web" in permissions && "net" in permissions &&
            manifest.sources.any { "auth@1" in it.requires }) { "交互登录需要网页和网络权限" }
        require(!dynamicMedia || "net" in permissions && "playback" !in deniedFeatures &&
            manifest.sources.any { "playback.audio@1" in it.requires }) { "动态音频需要播放和网络权限" }
        require(addresses.all { (key, grant) -> key == grant.origin &&
            ("net" in permissions || grant.publicAccess != true && grant.localIp == null &&
                grant.cleartext != true && grant.audio != true && !grant.credentials) &&
            (grant.audio != true || manifest.sources.any { "playback.audio@1" in it.requires })
        }) { "网络地址授权超出插件能力范围" }
    }
}

internal fun pluginNonce(): String = UUID.randomUUID().toString()

/** Never include credentials or service tokens in diagnostics or Compose state strings. */
internal class PluginSecret(val value: String) {
    override fun toString() = "[redacted]"
}

internal data class PluginLogin(
    val source: String, val account: String, val name: String, val avatar: String?, val credentials: PluginSecret,
    val membership: String? = null,
)

internal data class PluginRecord(
    val manifest: PluginManifest,
    val digest: String,
    val signedBy: String?,
    val origin: String,
    val indexUrl: String?,
    val approved: Boolean,
    val enabled: Boolean,
    val modes: Map<String, SourceMode>,
    val grants: PluginGrants,
    val services: Map<String, ServiceBinding> = emptyMap(),
    val installation: String = pluginNonce(),
    val dataId: String = pluginNonce(),
    val revision: Long = 1,
    val logins: List<PluginLogin> = emptyList(),
    val selected: Map<String, String> = emptyMap(),
    val registration: String = "{}",
    val previous: PluginRecord? = null,
    // A remote approval is sync metadata only. It never authorizes execution on this device.
    val syncedApproval: Boolean? = null,
) {
    val id get() = manifest.id
    fun owns(source: String) = enabled && approved && modes[source]?.let { it != SourceMode.Disabled } == true
    fun active(source: String) = selected[source]
    fun login(source: String, account: String?) = logins.firstOrNull { it.source == source && it.account == account }
    fun revokeAccounts() = copy(
        selected = emptyMap(), logins = emptyList(), dataId = pluginNonce(),
        services = services.mapValues { it.value.revoke() },
    )
}

internal fun PluginRecord.withReviewedGrants(snapshot: PluginRecord, next: PluginGrants): PluginRecord {
    check(snapshot.installation == installation && snapshot.revision == revision &&
        snapshot.digest == digest && snapshot.grants == grants) {
        "插件或账号已改变，请重新确认权限"
    }
    next.validate(manifest)
    return copy(grants = next).restrictServiceGrants()
}

/** Preserve per-source opt-outs. Explicitly enabling a fully inactive package restores its sources. */
internal fun PluginManifest.sourceModes(prior: Map<String, SourceMode>?, enable: Boolean): Map<String, SourceMode> {
    val modes = sources.associate { it.id to (prior?.get(it.id) ?: SourceMode.Enabled) }
    return if (enable && modes.values.all { it == SourceMode.Disabled }) modes.mapValues { SourceMode.Enabled } else modes
}

internal data class ReviewedOwner(val plugin: String, val installation: String, val revision: Long)

internal fun Map<String, SourceMode>.activeOwners(records: List<PluginRecord>): Map<String, ReviewedOwner> =
    filterValues { it != SourceMode.Disabled }.keys.mapNotNull { source ->
        records.firstOrNull { it.owns(source) }?.let { source to ReviewedOwner(it.id, it.installation, it.revision) }
    }.toMap()

/** Only one owner per source. Taking one source does not deactivate a package's other sources. */
internal fun selectOwners(records: List<PluginRecord>, next: PluginRecord): List<PluginRecord> {
    val other = records.filter { it.id != next.id }.map { old ->
        val lost = old.modes.keys.filter { old.owns(it) && next.owns(it) }
        if (lost.isEmpty()) old else {
            val modes = old.modes + lost.associateWith { SourceMode.Disabled }
            old.copy(modes = modes, enabled = modes.values.any { it != SourceMode.Disabled },
                services = old.services.mapValues { (_, service) ->
                    if (service.spec.source in lost) service.revoke() else service
                },
                revision = old.revision + 1, selected = old.selected - lost.toSet())
        }
    }
    return other + next
}

internal object PluginFeatures {
    private val controls = mapOf(
        "search" to ("search@1" to setOf("searchSongs", "searchAlbums", "searchArtists", "searchPlaylists", "suggestions")),
        "playback" to ("playback.audio@1" to setOf("getAudioSource")),
        "lyrics" to ("lyrics@1" to setOf("getLyrics")),
        "reports" to ("reports@1" to setOf("reportPlayback", "recentPlay")),
        "upload" to ("coda.cloud@1" to setOf("uploadCloudFile")),
        "mutations" to ("mutations@1" to emptySet<String>()),
    )

    fun control(capability: String, member: String): String? = when {
        capability == "coda.comments@1" && member in setOf("postComment", "likeComment", "deleteComment") -> "mutations"
        capability == "coda.cloud@1" && member == "deleteCloudTrack" -> "mutations"
        capability == "recommendations@1" && member == "dislikeSong" -> "mutations"
        else -> controls.entries.firstOrNull { (_, pair) ->
            pair.first == capability && (pair.second.isEmpty() || member in pair.second)
        }?.key
    }

    fun available(manifest: PluginManifest, actual: JSONObject?): Set<String> = buildSet {
        manifest.sources.forEach { source ->
            val registration = actual?.optJSONObject(source.id)
            source.requires.forEach { cap ->
                if (actual == null) {
                    controls.filterValues { it.first == cap }.keys.forEach(::add)
                } else {
                    val fields = registration?.optJSONObject(cap)
                    fields?.keys()?.forEach { name ->
                        if (fields.opt(name) == true) control(cap, name)?.let(::add)
                    }
                }
            }
        }
        if ("playback" in this) addAll(listOf("prefetch", "automatic", "probe", "download"))
    }
}

internal fun pluginProblem(t: Throwable): String = when ((t as? PluginFailure)?.code) {
    "permission-denied", "permission" -> "访问被阻止，请检查插件权限"
    "page-lost" -> "登录页面已关闭，请重新登录"
    "browser-unavailable" -> "无法打开浏览器，请安装或启用浏览器后重试"
    "callback-unavailable" -> "无法监听本机回调端口，可能已被占用，请稍后重试"
    "callback-invalid" -> "授权回调与当前登录会话不符，请重新登录"
    "session-lost" -> "登录会话已中断，请重新登录"
    "oauth-denied" -> "未获得平台授权，请重新登录并确认授权"
    "auth-required" -> "请先登录插件账号"
    "verification-required", "captcha" -> "平台要求验证，请重新登录"
    in signerProblems -> signerProblems.getValue((t as PluginFailure).code)
    "timeout" -> "请求超时，可稍后重试"
    "no-stream", "not-found" -> "没有可用的完整音源"
    "membership-required" -> "当前账号音质权限不足"
    "decrypt", "decryption" -> "资源解密失败"
    "unsupported" -> "插件未提供此能力"
    "runtime_lost" -> "插件进程已停止，可重试启动"
    "cancelled" -> "请求已取消"
    "crypto" -> "插件加密操作失败，请查看插件诊断"
    "invalid-argument" -> "插件调用参数无效，请检查插件版本"
    "network" -> if ((t as PluginFailure).responseStatus in 500..599)
        "平台服务暂时不可用（HTTP ${t.responseStatus}）" else "网络传输失败，请查看插件网络记录"
    "invalid-response" -> "平台返回的数据格式异常"
    "host-error" -> "宿主处理请求失败，请查看插件网络记录"
    "login-session-expired" -> "登录会话已过期，请重新登录"
    "invalid-code", "incorrect-code", "invalid-otp" -> "验证码不正确"
    "code-expired", "otp-expired", "expired" -> "验证码已失效"
    "outdated" -> "外部服务接口已更改，请检查插件更新"
    "refused", "rejected" -> if ((t as PluginFailure).responseStatus in 200..299)
        "平台已响应，但拒绝了本次业务请求" else "平台拒绝了本次请求"
    "rate-limited" -> "请求过于频繁"
    else -> when (t) {
        is java.net.SocketTimeoutException -> "请求超时，可稍后重试"
        else -> "插件执行失败，请检查接口或更新插件"
    }
}

internal fun denyPlugin(message: String): Nothing = throw PluginFailure("permission-denied", message)
