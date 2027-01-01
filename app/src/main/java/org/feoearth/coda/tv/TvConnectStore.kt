// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

internal data class TvPairedDevice(
    val id: String,
    val name: String,
    val clientType: String,
    val secretB64: String,
    val pairedAt: Long,
    val lastSeenAt: Long,
    val lastSeq: Long = 0L,
    val tlsOnly: Boolean = false,
) {
    val secretKey: ByteArray get() = TvConnectCrypto.decodeBase64Url(secretB64)

    fun toPublicJson(online: Boolean): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("clientType", clientType)
        .put("pairedAt", pairedAt)
        .put("lastSeenAt", lastSeenAt)
        .put("online", online)
}

/**
 * Sensitive remote mutations that MUST receive explicit user confirmation on the TV screen
 * before modifying accounts, plugins, plugin permissions, custom LX sources, or network policy.
 */
internal sealed interface TvPendingApproval {
    val id: String
    val fromDeviceName: String
    val viaBrowser: Boolean
    val createdAt: Long
    val title: String
    val details: List<String>

    data class SyncPayload(
        override val id: String,
        override val fromDeviceName: String,
        override val viaBrowser: Boolean,
        override val createdAt: Long,
        override val title: String,
        override val details: List<String>,
        val payload: JSONObject,
    ) : TvPendingApproval

    data class PluginFiles(
        override val id: String,
        override val fromDeviceName: String,
        override val viaBrowser: Boolean,
        override val createdAt: Long,
        override val title: String,
        override val details: List<String>,
        val items: List<Pair<File, String>>,
    ) : TvPendingApproval

    data class ImportUrl(
        override val id: String,
        override val fromDeviceName: String,
        override val viaBrowser: Boolean,
        override val createdAt: Long,
        override val title: String,
        override val details: List<String>,
        val url: String,
    ) : TvPendingApproval

    data class PluginPermissionChange(
        override val id: String,
        override val fromDeviceName: String,
        override val viaBrowser: Boolean,
        override val createdAt: Long,
        override val title: String,
        override val details: List<String>,
        val pluginId: String,
        val enable: Boolean?,
        val sourceModes: Map<String, SourceMode>?,
        val permissions: Set<String>?,
        val hosts: Set<String>?,
        val loginPage: Boolean?,
        val dynamicMedia: Boolean?,
    ) : TvPendingApproval

    class LoginImport(
        override val id: String,
        override val fromDeviceName: String,
        override val viaBrowser: Boolean,
        override val createdAt: Long,
        val accounts: List<PluginLogin>,
    ) : TvPendingApproval {
        override val title = "同步登录数据（${accounts.size} 个账号）"
        override val details = listOf(
            "平台：" + accounts.map { it.source }.distinct().joinToString("、", limit = 5),
            "仅导入对应插件验证通过的账号，跳过当前账号。导入后可在账号管理中启用。",
        )
    }

    data class AccountImport(
        override val id: String,
        override val fromDeviceName: String,
        override val viaBrowser: Boolean,
        override val createdAt: Long,
        override val title: String,
        override val details: List<String>,
        val accountRecord: JSONObject,
    ) : TvPendingApproval

    data class NetworkChange(
        override val id: String,
        override val fromDeviceName: String,
        override val viaBrowser: Boolean,
        override val createdAt: Long,
        override val title: String,
        override val details: List<String>,
        val options: NetworkOptions,
    ) : TvPendingApproval

    data class DiagnosticsAccess(
        override val id: String,
        override val fromDeviceName: String,
        override val viaBrowser: Boolean,
        override val createdAt: Long,
        override val title: String,
        override val details: List<String>,
        val deviceId: String,
        val ttlMs: Long = TvRemoteDiagnostics.DEFAULT_GRANT_TTL_MS,
    ) : TvPendingApproval

    data class RemoteLoginConfirm(
        override val id: String,
        override val fromDeviceName: String,
        override val viaBrowser: Boolean,
        override val createdAt: Long,
        override val title: String,
        override val details: List<String>,
        val provider: MusicProvider,
        val nickname: String,
        val login: ScriptLogin,
    ) : TvPendingApproval
}

/**
 * Persists trusted paired devices for TV Connect, tracks replay sequence numbers,
 * manages pairing PIN rotation, and queues sensitive changes awaiting TV user confirmation.
 */
internal class TvConnectStore(private val prefs: SharedPreferences) {
    private val lock = Any()
    private val devicesFlow = MutableStateFlow(loadDevices())
    val devices: StateFlow<List<TvPairedDevice>> = devicesFlow.asStateFlow()

    private val approvalsFlow = MutableStateFlow<List<TvPendingApproval>>(emptyList())
    val pendingApprovals: StateFlow<List<TvPendingApproval>> = approvalsFlow.asStateFlow()

    private val pinFlow = MutableStateFlow(generatePin())
    val pairingPin: StateFlow<String> = pinFlow.asStateFlow()

    private val qrKeyFlow = MutableStateFlow(TvConnectCrypto.encodeBase64Url(TvConnectCrypto.generateSecretKey()))
    val qrKeyB64: StateFlow<String> = qrKeyFlow.asStateFlow()

    private var failedPinAttempts = 0

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    fun rotatePairingSecrets(): Pair<String, String> = synchronized(lock) {
        val nextPin = generatePin()
        val nextQrKey = TvConnectCrypto.encodeBase64Url(TvConnectCrypto.generateSecretKey())
        failedPinAttempts = 0
        pinFlow.value = nextPin
        qrKeyFlow.value = nextQrKey
        nextPin to nextQrKey
    }

    fun recordPairingFailure() = synchronized(lock) {
        failedPinAttempts++
        if (failedPinAttempts >= MAX_PIN_FAILURES) {
            rotatePairingSecrets()
        }
    }

    fun verifyPin(candidate: String): Boolean = synchronized(lock) {
        val ok = candidate.length == 6 && TvConnectCrypto.constantTimeEquals(candidate, pinFlow.value)
        if (ok) {
            failedPinAttempts = 0
            true
        } else {
            recordPairingFailure()
            false
        }
    }

    fun registerPairedDevice(
        name: String,
        clientType: String,
        tlsOnly: Boolean = false,
        onEvicted: ((String) -> Unit)? = null,
    ): TvPairedDevice {
        val evictedIds = mutableListOf<String>()
        val device = synchronized(lock) {
            val now = System.currentTimeMillis()
            val cleanName = name.trim().take(48).ifEmpty { if (clientType == "android") "Coda 手机" else "手机浏览器" }
            val cleanType = if (clientType == "android") "android" else "web"
            val created = TvPairedDevice(
                id = TvConnectCrypto.generateId("dev"),
                name = cleanName,
                clientType = cleanType,
                secretB64 = TvConnectCrypto.encodeBase64Url(TvConnectCrypto.generateSecretKey()),
                pairedAt = now,
                lastSeenAt = now,
                lastSeq = 0L,
                tlsOnly = tlsOnly,
            )
            val combined = devicesFlow.value + created
            val updated = if (combined.size > MAX_PAIRED_DEVICES) {
                val dropCount = combined.size - MAX_PAIRED_DEVICES
                combined.take(dropCount).forEach { evictedIds += it.id }
                combined.drop(dropCount)
            } else {
                combined
            }
            devicesFlow.value = updated
            saveDevices(updated)
            created
        }
        evictedIds.forEach { onEvicted?.invoke(it) }
        return device
    }

    fun findDevice(id: String): TvPairedDevice? = devicesFlow.value.firstOrNull { it.id == id }

    fun touchDevice(id: String) = synchronized(lock) {
        val now = System.currentTimeMillis()
        val list = devicesFlow.value
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return
        if (now - list[idx].lastSeenAt < 10_000L) return
        val next = list.toMutableList()
        next[idx] = next[idx].copy(lastSeenAt = now)
        devicesFlow.value = next
        saveDevices(next)
    }

    /** Checks whether [seq] is strictly newer than the last committed sequence without mutating persisted state. */
    fun isSequenceFresh(deviceId: String, seq: Long): Boolean = synchronized(lock) {
        if (seq <= 0L) return false
        val device = devicesFlow.value.firstOrNull { it.id == deviceId } ?: return false
        seq > device.lastSeq
    }

    /** Enforces strictly increasing sequence numbers per device to defeat replay attacks. */
    fun acceptSequence(deviceId: String, seq: Long): Boolean = synchronized(lock) {
        if (seq <= 0L) return false
        val list = devicesFlow.value
        val idx = list.indexOfFirst { it.id == deviceId }
        if (idx < 0) return false
        val device = list[idx]
        if (seq <= device.lastSeq) return false
        val next = list.toMutableList()
        next[idx] = device.copy(lastSeq = seq, lastSeenAt = System.currentTimeMillis())
        devicesFlow.value = next
        saveDevices(next)
        true
    }

    fun revokeDevice(id: String): Boolean = synchronized(lock) {
        val before = devicesFlow.value
        val after = before.filterNot { it.id == id }
        if (after.size == before.size) return false
        devicesFlow.value = after
        saveDevices(after)
        true
    }

    fun revokeAllDevices() = synchronized(lock) {
        devicesFlow.value = emptyList()
        saveDevices(emptyList())
    }

    fun enqueueApproval(request: TvPendingApproval) {
        val now = System.currentTimeMillis()
        val dropped = mutableListOf<TvPendingApproval>()
        approvalsFlow.update { current ->
            val (fresh, expired) = current.partition { now - it.createdAt < APPROVAL_TTL_MS }
            dropped += expired
            val combined = fresh + request
            if (combined.size > MAX_PENDING_APPROVALS) {
                val overflow = combined.size - MAX_PENDING_APPROVALS
                dropped += combined.take(overflow)
                combined.drop(overflow)
            } else {
                combined
            }
        }
        cleanupDroppedApprovals(dropped)
    }

    fun removeApproval(id: String): TvPendingApproval? {
        var removed: TvPendingApproval? = null
        approvalsFlow.update { current ->
            removed = current.firstOrNull { it.id == id }
            current.filterNot { it.id == id }
        }
        return removed
    }

    fun clearExpiredApprovals() {
        val now = System.currentTimeMillis()
        val expired = mutableListOf<TvPendingApproval>()
        approvalsFlow.update { current ->
            val (keep, drop) = current.partition { now - it.createdAt < APPROVAL_TTL_MS }
            expired += drop
            keep
        }
        cleanupDroppedApprovals(expired)
    }

    private fun cleanupDroppedApprovals(dropped: List<TvPendingApproval>) {
        dropped.filterIsInstance<TvPendingApproval.PluginFiles>().forEach { req ->
            req.items.forEach { (file, _) -> runCatching { file.delete() } }
        }
    }

    private fun generatePin(): String = "%06d".format(Locale.ROOT, java.security.SecureRandom().nextInt(1_000_000))

    private fun loadDevices(): List<TvPairedDevice> {
        val raw = prefs.getString(KEY_DEVICES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    val secret = obj.optString("secret", "").trim()
                    if (id.isEmpty() || secret.isEmpty()) continue
                    add(
                        TvPairedDevice(
                            id = id,
                            name = obj.optString("name", "已配对设备"),
                            clientType = obj.optString("clientType", "web"),
                            secretB64 = secret,
                            pairedAt = obj.optLong("pairedAt", 0L),
                            lastSeenAt = obj.optLong("lastSeenAt", 0L),
                            tlsOnly = obj.optBoolean("tlsOnly", false),
                            lastSeq = obj.optLong("lastSeq", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveDevices(list: List<TvPairedDevice>) {
        val array = JSONArray()
        for (d in list) {
            array.put(
                JSONObject()
                    .put("id", d.id)
                    .put("name", d.name)
                    .put("clientType", d.clientType)
                    .put("secret", d.secretB64)
                    .put("pairedAt", d.pairedAt)
                    .put("lastSeenAt", d.lastSeenAt)
                    .put("tlsOnly", d.tlsOnly)
                    .put("lastSeq", d.lastSeq),
            )
        }
        prefs.edit { putString(KEY_DEVICES, array.toString()) }
    }

    companion object {
        private const val PREFS_NAME = "coda-tv-connect-devices"
        private const val KEY_DEVICES = "paired-devices"
        internal const val MAX_PIN_FAILURES = 8
        internal const val MAX_PAIRED_DEVICES = 12
        internal const val MAX_PENDING_APPROVALS = 6
        private const val APPROVAL_TTL_MS = 10 * 60 * 1000L
    }
}
