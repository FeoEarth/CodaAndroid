// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// Shared by the account coordinator and the service even while the phone UI is detached.
internal val expiredMusicAccounts = mutableStateMapOf<MusicProvider, String>()

internal class MusicAccounts(
    private val preferences: SharedPreferences,
    private val scope: CoroutineScope,
) {
    private val mutations = Mutex()
    private val checkedAt = mutableMapOf<Pair<MusicProvider, String>, Long>()
    private val profileChecks = mutableMapOf<Pair<MusicProvider, String>, Long>()
    private val membershipChecks = mutableSetOf<Pair<MusicProvider, String>>()
    private val expired = expiredMusicAccounts
    private val providerGenerations = mutableStateMapOf<MusicProvider, Int>()
    private var switchJob: Job? = null
    var directory by mutableStateOf(readPlatformDirectory(preferences))
        private set
    var initialized by mutableStateOf(false)
        private set
    var saved by mutableStateOf<List<SavedMusicAccount>>(emptyList())
        private set
    val statuses = mutableStateMapOf<Pair<MusicProvider, String>, MusicAccountStatus>()
    var accountStatus by mutableStateOf<String?>(null)
        private set
    var switching by mutableStateOf(false)
        private set
    val busy get() = switching || updating
    var updating by mutableStateOf(false)
        private set

    private val liveAccounts get() = saved.filterNot { expired[it.provider] == it.id }
    val enabledAccounts get() = directory.activeAccounts(liveAccounts)
    val providers: List<MusicProvider> get() = directory.providers(liveAccounts)
    val browsingProviders: List<MusicProvider> get() = directory.browsingProviders(liveAccounts)
    val searchProviders: List<MusicProvider> get() = directory.searchProviders
    val hasLibrary: Boolean get() = directory.hasLibrary(liveAccounts)
    val hasCloud: Boolean get() = directory.hasCloud(liveAccounts)
    val defaultRequest get() = directory.defaultRequest(liveAccounts)
    val baseProvider: MusicProvider get() = defaultRequest.provider

    fun generation(provider: MusicProvider): Int = providerGenerations[provider] ?: 0

    private fun bumpGeneration(provider: MusicProvider) {
        checkedAt.keys.removeAll { it.first == provider }
        providerGenerations[provider] = (providerGenerations[provider] ?: 0) + 1
    }

    fun isUsing(account: SavedMusicAccount): Boolean =
        directory.enabled(account) && expired[account.provider] != account.id

    fun isUsingGuest(provider: MusicProvider): Boolean =
        directory.guestEnabled(provider) && liveAccounts.none { it.provider == provider && it.active }

    fun requestContext(provider: MusicProvider): MusicRequestContext = MusicRequestContext(provider,
        directory.activeAccounts(liveAccounts).firstOrNull { it.provider == provider }?.id)

    fun move(provider: MusicProvider, by: Int) = persist(directory.move(provider, by))
    fun setOrder(newOrder: List<MusicProvider>) = persist(directory.setOrder(newOrder))
    fun guest(provider: MusicProvider) {
        persist(directory.toggleGuest(provider))
        bumpGeneration(provider)
    }

    fun enable(provider: MusicProvider) {
        expired.remove(provider)
        persist(directory.setEnabled(provider, true))
        bumpGeneration(provider)
    }

    fun markExpired(provider: MusicProvider, id: String?, expected: PlaybackAccounts.Version = PlaybackAccounts.version(provider)) {
        if (id != null && expired[provider] != id) {
            if (saved.none { it.provider == provider && it.active && it.id == id }) return
            if (!PlaybackAccounts.setExpired(provider, id, expected, true)) return
            DownloadManager.obtainOrNull()?.refreshAccountScopes()
            CodaLogger.event(LogModule.ACCOUNT, "session.expired", LogLevel.WARN)
            expired[provider] = id
            bumpGeneration(provider)
        }
    }

    // A cancelled caller may abandon a read or a network operation. Once an encrypted
    // mutation begins, finish publishing its directory before allowing the next writer.
    private suspend fun <T> commit(block: suspend () -> T): T = mutations.withLock {
        withContext(NonCancellable + CodaLogger.context()) {
            try {
                block()
            } catch (error: Exception) {
                if (error !is CancellationException) {
                    CodaLogger.event(LogModule.ACCOUNT, "session.update", LogLevel.ERROR, error = error)
                }
                throw error
            }
        }
    }

    suspend fun saveScriptLogin(provider: MusicProvider, login: ScriptLogin, addOnly: Boolean): Boolean =
        pluginAction(provider.pluginManifest(), PluginStage.Save) {
            try {
                commit {
                    val activate = withContext(Dispatchers.IO) {
                        if (login.revision != PluginHub.revision(provider)) throw LoginIssue(
                            "平台已更换，请重新登录", reason = LoginReason.SessionLost, errorCode = "login-session-expired")
                        val current = PluginHub.accountId(provider)
                        loginActivatesAccount(current, login.profile.getString("userId"), addOnly).also {
                            PluginHub.saveLogin(provider, login.credentials, login.profile, it, login.revision)
                        }
                    }
                    if (activate) enable(provider)
                    // The confirmation just attempted this lookup, including for legitimate avatar-less users.
                    profileChecks[provider to login.profile.getString("userId")] = android.os.SystemClock.elapsedRealtime()
                    reloadLocked()
                    activate
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LoginIssue) {
                throw e
            } catch (e: Exception) {
                throw loginSaveIssue(e)
            }
        }

    // Compare the first StateFlow emission to the same snapshot used for account restoration.
    // A real installation or revision change during restoration must still be observed.
    private var restoredPlatforms = emptyMap<MusicProvider, PlatformSnapshot>()

    suspend fun observePlatforms(
        serviceChanged: (MusicProvider, ServiceRevision) -> Unit,
        refresh: suspend (Set<MusicProvider>) -> Unit,
    ) {
        var previous = emptyList<PluginRecord>()
        var prior = restoredPlatforms
        PluginHub.installed.collect { records ->
            val next = platformSnapshot(records)
            val services = serviceRevisions(previous, records)
            val changed = changedPlatforms(prior, next) - services.keys
            previous = records
            prior = next
            services.forEach { (provider, revision) -> serviceChanged(provider, revision) }
            if (changed.isNotEmpty()) refresh(changed)
            // Importing an inactive profile preserves the current playback revision.
            else if (initialized && PluginHub.accounts() != saved) reload()
        }
    }

    suspend fun refreshPlatforms(changed: Set<MusicProvider>) = mutations.withLock {
        changed.forEach { provider ->
            bumpGeneration(provider)
            expired.remove(provider)
            statuses.keys.filter { it.first == provider }.forEach(statuses::remove)
        }
        reloadLocked()
    }

    suspend fun clearActive(provider: MusicProvider): Boolean {
        val selected = saved.firstOrNull { it.provider == provider && it.active }?.id
        return commit {
            if (!withContext(Dispatchers.IO) {
                    if (selected == null || selected != PluginHub.accountId(provider)) false
                    else {
                        PluginHub.removeAccount(provider, selected)
                        recordRemoval(provider, selected)
                        true
                    }
                }) return@commit false
            expired.remove(provider)
            CodaLogger.event(LogModule.ACCOUNT, "session.clear")
            bumpGeneration(provider)
            reloadLocked()
            true
        }
    }

    suspend fun reload() = mutations.withLock { reloadLocked() }

    private suspend fun reloadLocked() {
        val (profiles, platforms) = withContext(Dispatchers.IO) {
            if (RuntimeSafety.mode.extensions) CodaApplication.currentOrNull()?.let(PluginHub::configure)
            val platforms = if (!initialized) platformSnapshot(PluginHub.installed.value) else null
            PluginHub.accounts() to platforms
        }
        if (platforms != null) restoredPlatforms = platforms
        saved = profiles
        directory = readPlatformDirectory(preferences)
        val keys = saved.map { it.provider to it.id }.toSet()
        checkedAt.clear()
        statuses.keys.filterNot(keys::contains).forEach(statuses::remove)
        initialized = true
        profileChecks.keys.retainAll(keys)
        enabledAccounts.forEach(::repairProfile)
    }

    private fun repairProfile(item: SavedMusicAccount) {
        if (!item.needsProfile || !isUsing(item)) return
        val key = item.provider to item.id
        val now = android.os.SystemClock.elapsedRealtime()
        if (profileChecks[key]?.let { now - it < 300_000L } == true) return
        profileChecks[key] = now
        scope.launch {
            val changed = withContext(Dispatchers.IO) {
                runRequest { PluginHub.repairProfile(item) }.getOrDefault(false)
            }
            if (changed) mutations.withLock {
                // Publish only the live account. Keep playback, membership and request generations intact.
                val live = PluginHub.accounts().firstOrNull {
                    it.provider == item.provider && it.id == item.id && it.active
                } ?: return@withLock
                saved = saved.map { if (it.active && it.id == live.id && it.provider == live.provider) live else it }
            }
        }
    }

    fun switch(
        provider: MusicProvider,
        id: String?,
        toggle: Boolean,
        apply: () -> Unit,
        onDisabled: (MusicProvider) -> Unit = {},
        failed: () -> Unit,
    ) {
        if (switchJob?.isActive == true || updating) return
        if (!toggle && id != null && saved.any {
                it.provider == provider && it.id == id && it.active && directory.enabled(it)
            }) return
        switching = true
        switchJob = scope.launch {
            try {
                commit {
                    val current = saved.firstOrNull { it.provider == provider && it.id == id }
                    if (toggle && current != null && directory.enabled(current)) {
                        persist(directory.setEnabled(provider, false))
                        bumpGeneration(provider)
                        onDisabled(provider)
                        return@commit
                    }
                    if (id == null && toggle) {
                        val wasEnabled = directory.guestEnabled(provider)
                        guest(provider)
                        if (wasEnabled) onDisabled(provider)
                        return@commit
                    }
                    withContext(Dispatchers.IO) { PluginHub.selectAccount(provider, id) }
                    if (id != null) enable(provider)
                    else if (!directory.guestEnabled(provider)) guest(provider)
                    else bumpGeneration(provider)
                    reloadLocked()
                    apply()
                    CodaLogger.event(LogModule.ACCOUNT, "session.switch")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed()
            } finally {
                switching = false
            }
        }
    }

    suspend fun refreshStatuses(accounts: List<SavedMusicAccount>, reuseRecent: Boolean = false) {
        for (item in accounts) {
            val key = item.provider to item.id
            if (reuseRecent && checkedAt[key]?.let { android.os.SystemClock.elapsedRealtime() - it < 60_000L } == true) continue
            if (!membershipChecks.add(key)) continue
            val previous = statuses[key]
            statuses[key] = MusicAccountStatus(AccountValidity.Checking, previous?.membership)
            try {
                // A successful refreshSession rotates the plugin revision, retiring
                // the old adapter and playback version. Capture both after renewal.
                val ready = withContext(Dispatchers.IO) {
                    runRequest { PluginHub.prepareStatus(item) }.getOrDefault(false)
                }
                val ticket = generation(item.provider)
                val version = PlaybackAccounts.version(item.provider)
                val adapter = item.provider.scriptPlatform()
                val status = withContext(Dispatchers.IO) {
                    if (!ready || adapter == null || PluginHub.accountId(item.provider) != item.id)
                        MusicAccountStatus(AccountValidity.Unknown)
                    else ScriptAccounts(adapter).status()
                }
                if (ticket == generation(item.provider) && version == PlaybackAccounts.version(item.provider)) {
                    val latest = saved.firstOrNull { it.provider == item.provider && it.id == item.id }
                    if (latest != null) {
                        statuses[key] = status
                        checkedAt[key] = android.os.SystemClock.elapsedRealtime()
                    }
                    if (latest?.active == true) {
                        if (status.validity == AccountValidity.Expired) markExpired(item.provider, item.id, version)
                        if (status.validity == AccountValidity.Valid && (version.expired || expired[item.provider] == item.id) &&
                            PlaybackAccounts.setExpired(item.provider, item.id, version, false)) {
                            DownloadManager.obtainOrNull()?.refreshAccountScopes()
                            expired.remove(item.provider)
                            bumpGeneration(item.provider)
                        }
                        if (status.validity != AccountValidity.Expired) repairProfile(latest)
                    }
                }
            } finally {
                if (statuses[key]?.validity == AccountValidity.Checking) {
                    if (previous != null) statuses[key] = previous else statuses.remove(key)
                }
                membershipChecks.remove(key)
            }
        }
    }

    private fun recordRemoval(provider: MusicProvider, id: String) {
        CodaApplication.currentOrNull()?.let {
            SyncRemovals.record(it, SyncDomain.Accounts, "${provider.sourceId}:$id")
        }
    }

    fun revoke(item: SavedMusicAccount) = updateAccount {
        withContext(Dispatchers.IO) {
            check(PluginHub.canRevoke(item.provider, item.id))
            PluginHub.revoke(item.provider, item.id)
            recordRemoval(item.provider, item.id)
        }
        reloadLocked()
        "已撤销登录授权"
    }

    fun removeSaved(item: SavedMusicAccount) = updateAccount {
        withContext(Dispatchers.IO) {
            PluginHub.removeAccount(item.provider, item.id)
            recordRemoval(item.provider, item.id)
        }
        reloadLocked()
        null
    }

    fun transferLogins(clipboard: android.content.ClipboardManager, export: Boolean) = updateAccount {
        try {
            if (export) {
                val result = withContext(Dispatchers.IO) { PluginHub.loginTransfer.export() }
                val clip = android.content.ClipData.newPlainText("Coda", result.text)
                if (android.os.Build.VERSION.SDK_INT >= 24) clip.description.extras = android.os.PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
                clipboard.setPrimaryClip(clip)
                CodaLogger.event(LogModule.ACCOUNT, "login.export", value = result.count.toLong())
                "已复制 ${result.count} 个账号的登录数据，请勿分享" +
                    if (result.unconfirmed > 0) "。${result.unconfirmed} 个账号刷新失败，已使用最近保存的凭证" else ""
            } else {
                val clip = clipboard.primaryClip
                val text = clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString().orEmpty()
                val result = withContext(Dispatchers.IO) { PluginHub.loginTransfer.import(text) }
                reloadLocked()
                result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            CodaLogger.event(LogModule.ACCOUNT, if (export) "login.exportFailed" else "login.importFailed", LogLevel.WARN)
            when {
                e is PluginFailure && e.code == "empty" -> "没有可导出的登录数据，请先登录账号"
                export -> "未能复制登录数据，请检查账号和剪贴板后重试"
                e is IllegalArgumentException || e is ClassCastException || e is org.json.JSONException ||
                    e is android.util.MalformedJsonException -> "剪贴板中没有有效的 Coda 登录数据，或数据版本不受支持"
                else -> "未能导入登录数据，请检查插件、账号和存储空间后重试"
            }
        }
    }

    private fun updateAccount(operation: suspend () -> String?) {
        if (updating || switchJob?.isActive == true) return
        updating = true
        scope.launch {
            try {
                accountStatus = mutations.withLock { operation() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                accountStatus = error.localizedMessage ?: "处理登录数据失败"
            } finally {
                updating = false
            }
        }
    }

    private fun persist(next: PlatformDirectory) {
        if (directory == next) return
        preferences.edit {
            val dormant = storedOrder(preferences).filterNot { it in next.order }
            putString(OrderKey, (next.order + dormant).joinToString(",") { it.name })
            putStringSet(DisabledKey, next.disabled.mapTo(mutableSetOf()) { it.name })
            putStringSet(GuestsKey, next.guests.mapTo(mutableSetOf()) { it.name })
            remove(LegacyFilterKey)
        }
        val prior = directory
        directory = next
        MusicProvider.entries.filter { (it in prior.disabled) != (it in next.disabled) }
            .forEach(PlaybackAccounts::accessChanged)
    }
}

private const val OrderKey = "music-platform-order-v1"
private const val DisabledKey = "music-disabled-platforms-v1"
private const val GuestsKey = "music-guest-platforms-v1"
private const val LegacyFilterKey = "music-page-filter-v1"

internal fun loginActivatesAccount(currentId: String?, incomingId: String, addOnly: Boolean): Boolean =
    !addOnly || currentId == null || currentId == incomingId

private fun storedOrder(preferences: SharedPreferences) =
    preferences.getString(OrderKey, "").orEmpty().split(',').mapNotNull(MusicProvider::decode).distinct()

internal fun readPlatformDirectory(preferences: SharedPreferences): PlatformDirectory {
    val legacy = MusicProvider.decode(preferences.getString("browse-provider", null))
    fun providers(key: String) = preferences.getStringSet(key, emptySet()).orEmpty().mapNotNull(MusicProvider::decode).toSet()
    val known = storedOrder(preferences)
    val ordered = PlatformDirectory.normalize(known.map { it.name })
    return PlatformDirectory(
        order = ordered,
        disabled = providers(DisabledKey),
        guests = if (preferences.contains(GuestsKey)) providers(GuestsKey) + (ordered - known.toSet())
            else MusicProvider.entries.toSet() + setOfNotNull(legacy),
    )
}

internal data class PlatformSnapshot(
    val installation: String, val digest: String, val revision: Long, val registration: String,
)

internal fun platformSnapshot(records: List<PluginRecord>): Map<MusicProvider, PlatformSnapshot> = buildMap {
    records.forEach { record ->
        val stamp = PlatformSnapshot(record.installation, record.digest, record.revision, record.registration)
        record.manifest.sources.filter { record.owns(it.id) }.forEach { put(MusicProvider.of(it.id), stamp) }
    }
}

internal fun changedPlatforms(
    prior: Map<MusicProvider, PlatformSnapshot>, next: Map<MusicProvider, PlatformSnapshot>,
) = (prior.keys + next.keys).filterTo(mutableSetOf()) { prior[it] != next[it] }
