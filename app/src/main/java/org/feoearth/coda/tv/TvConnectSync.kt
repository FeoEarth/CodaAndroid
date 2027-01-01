// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class TvSyncExportOptions(
    val includeSettings: Boolean = true,
    val includePlugins: Boolean = true,
    val includePermissions: Boolean = true,
    val includeAccounts: Boolean = false,
)

internal data class TvSyncApplyReport(
    val appliedSettings: Boolean = false,
    val appliedNetwork: Boolean = false,
    val appliedPlugins: Int = 0,
    val appliedLxSources: Int = 0,
    val appliedAccounts: Int = 0,
    val warnings: List<String> = emptyList(),
) {
    fun summaryText(): String = buildList {
        if (appliedSettings) add("已应用设置")
        if (appliedNetwork) add("已更新网络策略")
        if (appliedPlugins > 0) add("已同步 $appliedPlugins 个插件")
        if (appliedLxSources > 0) add("已导入 $appliedLxSources 个自定义音源")
        if (appliedAccounts > 0) add("已导入 $appliedAccounts 个账号")
        if (warnings.isNotEmpty()) add("${warnings.size} 项未生效")
    }.joinToString(" · ").ifBlank { "同步完成" }
}

/**
 * Domain bridge between TV Connect (Phone Coda & Web UI) and Coda's native stores:
 * reuses SyncedSettings, PluginHub/PluginSyncSource, AccountSyncSource, LxSource,
 * NetworkSettings, AppAppearance, and TvPreferences without duplicating storage logic.
 */
internal object TvConnectSync {
    private const val MAX_PLUGIN_ARCHIVE_BYTES = 16 * 1024 * 1024
    private const val MAX_LX_SCRIPT_BYTES = 2 * 1024 * 1024

    fun readSettingsJson(context: Context): JSONObject {
        val app = context.applicationContext
        val prefs = Library(app).preferences
        val tvPrefs = app.getSharedPreferences(TvPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        val playback = PlaybackPreferenceStore.read(prefs, app)
        val appearance = prefs.getString("appearance.theme", AppAppearance.System.name) ?: AppAppearance.System.name
        val net = NetworkSettings.current
        return JSONObject()
            .put("wifiQuality", playback.wifi.quality.wire)
            .put("wifiHighest", playback.wifi.highest)
            .put("preferSpatialAudio", playback.preferSpatialAudio)
            .put("showLyricsTranslation", prefs.getBoolean("lyrics-translation", true))
            .put("showLyricsRomanization", prefs.showLyricRomanization)
            .put("stayAwake", prefs.getBoolean("stay-awake", false))
            .put("appearance", appearance)
            .put("tvCoverFlow", TvPreferences.readCoverFlow(tvPrefs))
            .put("tvConnectEnabled", tvPrefs.getBoolean("tv-connect-enabled", true))
            .put("tvPureLyricsScale", TvPreferences.readPureLyricsScale(tvPrefs).name)
            .put("tvOverscanPreset", TvPreferences.readOverscanPreset(tvPrefs).name)
            .put("logMode", CodaLogger.config.value.mode.name)
            .put(
                "network",
                JSONObject()
                    .put("http", net.http.name)
                    .put("audio", net.audio)
                    .put("local", net.local)
                    .put("direct", net.direct)
                    .put("systemDns", net.systemDns)
                    .put("fakeIp", net.fakeIp),
            )
    }

    fun applyNonSensitiveSettings(context: Context, json: JSONObject, model: CodaModel? = null): Boolean {
        val app = context.applicationContext
        val prefs = Library(app).preferences
        val tvPrefs = app.getSharedPreferences(TvPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        var changed = false

        val currentPlayback = PlaybackPreferenceStore.read(prefs, app)
        var playbackPrefsChanged = false
        val rawQuality = json.optString("wifiQuality", "").takeIf(String::isNotBlank)
        val hasHighest = json.has("wifiHighest")
        if (rawQuality != null || hasHighest) {
            val nextQuality = rawQuality?.let(AudioQuality::fromWire) ?: currentPlayback.wifi.quality
            val nextHighest = if (hasHighest) json.optBoolean("wifiHighest", currentPlayback.wifi.highest) else currentPlayback.wifi.highest
            val target = PlaybackQualityTarget(nextQuality, nextHighest)
            if (target != currentPlayback.wifi) {
                PlaybackPreferenceStore.writeTarget(prefs, PlaybackNetwork.Wifi, target)
                playbackPrefsChanged = true
                changed = true
            }
        }
        if (json.has("preferSpatialAudio")) {
            val spatial = json.optBoolean("preferSpatialAudio", currentPlayback.preferSpatialAudio)
            if (spatial != currentPlayback.preferSpatialAudio) {
                PlaybackPreferenceStore.writePreferSpatial(prefs, spatial)
                playbackPrefsChanged = true
                changed = true
            }
        }
        var nextTranslation: Boolean? = null
        if (json.has("showLyricsTranslation")) {
            val value = json.optBoolean("showLyricsTranslation", true)
            if (value != prefs.getBoolean("lyrics-translation", true)) {
                prefs.edit().putBoolean("lyrics-translation", value).apply()
                nextTranslation = value
                changed = true
            }
        }
        var nextRomanization: Boolean? = null
        if (json.has("showLyricsRomanization")) {
            val value = json.optBoolean("showLyricsRomanization", false)
            if (value != prefs.showLyricRomanization) {
                prefs.edit().putBoolean("lyrics-romanization", value).apply()
                nextRomanization = value
                changed = true
            }
        }
        var nextStayAwake: Boolean? = null
        if (json.has("stayAwake")) {
            val value = json.optBoolean("stayAwake", false)
            if (value != prefs.getBoolean("stay-awake", false)) {
                prefs.edit().putBoolean("stay-awake", value).apply()
                nextStayAwake = value
                changed = true
            }
        }
        json.optString("appearance", "").takeIf(String::isNotBlank)?.let { raw ->
            val target = AppAppearance.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            if (target != null && prefs.getString("appearance.theme", AppAppearance.System.name) != target.name) {
                prefs.edit().putString("appearance.theme", target.name).apply()
                changed = true
            }
        }
        if (json.has("tvCoverFlow")) {
            val value = json.optBoolean("tvCoverFlow", TvPreferences.readCoverFlow(tvPrefs))
            if (value != TvPreferences.readCoverFlow(tvPrefs)) {
                tvPrefs.edit().putBoolean(TvPreferences.KEY_TV_COVER_FLOW, value).apply()
                changed = true
            }
        }
        json.optString("tvPureLyricsScale", "").takeIf(String::isNotBlank)?.let { raw ->
            val target = TvPureLyricsScale.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            if (target != null && target != TvPreferences.readPureLyricsScale(tvPrefs)) {
                tvPrefs.edit().putString(TvPreferences.KEY_TV_PURE_LYRICS_SCALE, target.name).apply()
                changed = true
            }
        }
        json.optString("tvOverscanPreset", "").takeIf(String::isNotBlank)?.let { raw ->
            val target = TvOverscanPreset.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            if (target != null && target != TvPreferences.readOverscanPreset(tvPrefs)) {
                tvPrefs.edit().putString(TvPreferences.KEY_TV_OVERSCAN_PRESET, target.name).apply()
                changed = true
            }
        }
        json.optString("logMode", "").takeIf(String::isNotBlank)?.let { raw ->
            val target = LogMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
            if (target != null && target != CodaLogger.config.value.mode) {
                CodaLogger.setMode(target, minutes = if (target == LogMode.DETAILED) 15 else 0)
                changed = true
            }
        }
        if (model != null && (playbackPrefsChanged || nextTranslation != null || nextRomanization != null || nextStayAwake != null)) {
            val applyModel: () -> Unit = {
                if (playbackPrefsChanged) model.playbackSources.refreshPreferences()
                nextTranslation?.let(model::changeLyricTranslation)
                nextRomanization?.let(model::changeLyricRomanization)
                nextStayAwake?.let(model::changeStayAwake)
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                applyModel()
            } else {
                android.os.Handler(android.os.Looper.getMainLooper()).post(applyModel)
            }
        }
        return changed
    }

    fun parseNetworkOptions(json: JSONObject): NetworkOptions? {
        val net = json.optJSONObject("network") ?: json
        if (!net.has("http") && !net.has("direct") && !net.has("local") && !net.has("audio") && !net.has("systemDns") && !net.has("fakeIp")) {
            return null
        }
        val current = NetworkSettings.current
        val policy = HttpPolicy.entries.firstOrNull { it.name.equals(net.optString("http", current.http.name), ignoreCase = true) }
            ?: current.http
        return NetworkOptions(
            http = policy,
            audio = net.optBoolean("audio", current.audio),
            local = net.optBoolean("local", current.local),
            direct = net.optBoolean("direct", current.direct),
            systemDns = net.optBoolean("systemDns", current.systemDns),
            fakeIp = net.optBoolean("fakeIp", current.fakeIp),
        )
    }

    fun readPluginsStatusJson(context: Context): JSONObject {
        val pluginsArr = JSONArray()
        val indexesArr = JSONArray()
        val lxArr = JSONArray()
        if (RuntimeSafety.mode.extensions) {
            runCatching {
                val store = PluginHub.syncStore(context)
                for (record in store.snapshot()) {
                    val modes = JSONObject()
                    record.modes.forEach { (sourceId, mode) -> modes.put(sourceId, mode.name) }
                    pluginsArr.put(
                        JSONObject()
                            .put("id", record.id)
                            .put("name", record.manifest.name)
                            .put("version", record.manifest.version)
                            .put("enabled", record.enabled)
                            .put("approved", record.approved)
                            .put("declaredPermissions", JSONArray(record.manifest.permissions.toList()))
                            .put("grantedPermissions", JSONArray(record.grants.permissions.toList()))
                            .put("declaredHosts", JSONArray(record.manifest.hosts.toList()))
                            .put("grantedHosts", JSONArray(record.grants.hosts.toList()))
                            .put("loginPage", record.grants.loginPage)
                            .put("dynamicMedia", record.grants.dynamicMedia)
                            .put("modes", modes),
                    )
                }
                for (index in store.packages.indexes()) {
                    indexesArr.put(JSONObject().put("url", index.url).put("name", index.name))
                }
            }
            runCatching {
                for (src in LxSource.obtain(context).sources.value) {
                    lxArr.put(
                        JSONObject()
                            .put("id", src.id)
                            .put("name", src.name)
                            .put("version", src.version ?: "")
                            .put("enabled", src.enabled)
                            .put("author", src.author),
                    )
                }
            }
        }
        return JSONObject()
            .put("plugins", pluginsArr)
            .put("indexes", indexesArr)
            .put("lxSources", lxArr)
    }

    fun readAccountsStatusJson(model: CodaModel?): JSONArray {
        val arr = JSONArray()
        if (model == null) return arr
        val accounts = model.musicAccounts
        val enabledByProvider = accounts.enabledAccounts.associateBy { it.provider }
        for (provider in accounts.directory.order) {
            val saved = enabledByProvider[provider]
            val state = model.providerAccounts[provider]
            val caps = TvRemoteLoginManager.readPlatformMethodsJson(provider)
            val mark = PluginHub.installed.value.firstOrNull { it.owns(provider.sourceId) }
                ?.manifest?.sources?.firstOrNull { it.id == provider.sourceId }?.mark
            arr.put(
                JSONObject()
                    .put("provider", provider.sourceId)
                    .put("label", provider.label)
                    .put("palette", JSONArray(mark?.palette.orEmpty()))
                    .put("signedIn", saved != null)
                    .put("nickname", state?.nickname ?: saved?.nickname ?: "")
                    .put("userId", saved?.id ?: "")
                    .put("supportsQr", caps.optBoolean("supportsQr", false))
                    .put("supportsSms", caps.optBoolean("supportsSms", false))
                    .put("supportsWeb", caps.optBoolean("supportsWeb", false))
                    .put("methods", caps.optJSONArray("methods") ?: JSONArray())
                    .put("qrChannels", caps.optJSONArray("qrChannels") ?: JSONArray())
                    .put("restrictedReason", caps.opt("restrictedReason") ?: JSONObject.NULL),
            )
        }
        return arr
    }

    /**
     * Exports selected domains from the current device (typically Phone Coda)
     * into a portable JSON snapshot ready for encrypted LAN transfer or .coda-sync bundle export.
     */
    fun exportSyncSnapshot(context: Context, options: TvSyncExportOptions): JSONObject {
        val app = context.applicationContext
        val root = JSONObject()
            .put("v", 1)
            .put("exportedAt", System.currentTimeMillis())

        if (options.includeSettings) {
            val settings = readSettingsJson(app)
            // Keep TV-local settings untouched unless explicitly targeted.
            settings.remove("tvCoverFlow")
            settings.remove("tvConnectEnabled")
            settings.remove("tvPureLyricsScale")
            settings.remove("tvOverscanPreset")
            settings.remove("logMode")
            root.put("settings", settings)
        }

        if ((options.includePlugins || options.includePermissions) && RuntimeSafety.mode.extensions) {
            val store = PluginHub.syncStore(app)
            val pluginsArr = JSONArray()
            for (record in store.snapshot()) {
                val obj = JSONObject()
                    .put("id", record.id)
                    .put("name", record.manifest.name)
                    .put("version", record.manifest.version)
                    .put("digest", record.digest)
                    .put("origin", syncedPluginAddress(record.origin) ?: "${record.id}.zip")
                    .put("indexUrl", syncedPluginAddress(record.indexUrl) ?: JSONObject.NULL)
                if (options.includePlugins) {
                    val syncedFiles = runCatching { store.packages.syncFiles(record) }.getOrNull()
                    if (syncedFiles != null && estimateJsonBytes(syncedFiles) <= MAX_PLUGIN_ARCHIVE_BYTES) {
                        obj.put("files", syncedFiles)
                    }
                }
                if (options.includePermissions) {
                    val modes = JSONObject()
                    record.modes.forEach { (sourceId, mode) -> modes.put(sourceId, mode.name) }
                    obj.put("enabled", record.enabled)
                        .put("approved", record.approved)
                        .put("modes", modes)
                        .put("permissions", JSONArray(record.grants.permissions.toList()))
                        .put("hosts", JSONArray(record.grants.hosts.toList()))
                        .put("loginPage", record.grants.loginPage)
                        .put("dynamicMedia", record.grants.dynamicMedia)
                }
                pluginsArr.put(obj)
            }
            if (pluginsArr.length() > 0) root.put("plugins", pluginsArr)

            if (options.includePlugins) {
                val indexes = JSONArray()
                for (index in store.packages.indexes()) {
                    syncedPluginAddress(index.url)?.let { indexes.put(JSONObject().put("url", it).put("name", index.name)) }
                }
                if (indexes.length() > 0) root.put("indexes", indexes)

                val lxArr = JSONArray()
                val scriptsFolder = File(app.filesDir, "audio-sources")
                for (src in LxSource.obtain(app).sources.value) {
                    val file = File(scriptsFolder, "${src.id}.js")
                    if (!file.isFile || file.length() > MAX_LX_SCRIPT_BYTES) continue
                    val script = runCatching {
                        androidx.core.util.AtomicFile(file).readFully().toString(Charsets.UTF_8)
                    }.getOrNull() ?: continue
                    lxArr.put(
                        JSONObject()
                            .put("name", src.name)
                            .put("enabled", src.enabled)
                            .put("importedFrom", src.importedFrom ?: JSONObject.NULL)
                            .put("script", script),
                    )
                }
                if (lxArr.length() > 0) root.put("lxSources", lxArr)
            }
        }

        if (options.includeAccounts && RuntimeSafety.mode.extensions) {
            val store = PluginHub.syncStore(app)
            val syncedAccounts = SyncedAccounts(store, PluginHub.loginTransfer).items()
            val accountsArr = JSONArray()
            for ((key, value) in syncedAccounts) {
                accountsArr.put(JSONObject(value.toString()).put("key", key))
            }
            if (accountsArr.length() > 0) root.put("accounts", accountsArr)
        }

        return root
    }

    fun summarizeSyncPayload(payload: JSONObject): List<String> = buildList {
        payload.optJSONObject("settings")?.let { settings ->
            val parts = mutableListOf<String>()
            if (settings.has("wifiQuality")) parts += "音质"
            if (settings.has("showLyricsTranslation") || settings.has("showLyricsRomanization")) parts += "歌词显示"
            if (settings.has("appearance")) parts += "外观"
            if (settings.has("network")) parts += "网络策略"
            if (parts.isNotEmpty()) add("应用配置：${parts.joinToString("、")}")
        }
        payload.optJSONArray("plugins")?.let { arr ->
            if (arr.length() > 0) {
                val names = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
                val permsCount = (0 until arr.length()).sumOf { arr.optJSONObject(it)?.optJSONArray("permissions")?.length() ?: 0 }
                val preview = names.take(4).joinToString("、") + if (names.size > 4) " 等 ${names.size} 个" else ""
                val permText = if (permsCount > 0) "（含 $permsCount 项权限授权）" else ""
                add("插件：$preview$permText")
            }
        }
        payload.optJSONArray("indexes")?.let { arr ->
            if (arr.length() > 0) add("插件源订阅：${arr.length()} 个")
        }
        payload.optJSONArray("lxSources")?.let { arr ->
            if (arr.length() > 0) {
                val names = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
                add("LX 自定义音源：${names.take(3).joinToString("、")}" + if (names.size > 3) " 等 ${names.size} 个" else "")
            }
        }
        payload.optJSONArray("accounts")?.let { arr ->
            if (arr.length() > 0) {
                val labels = (0 until arr.length()).mapNotNull { idx ->
                    val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                    val provider = obj.optString("provider", "")
                    val nick = obj.optString("nickname", "").ifBlank { obj.optString("userID", "") }
                    if (provider.isBlank()) null else "$provider（$nick）"
                }
                add("账号凭证（需审核）：${labels.take(4).joinToString("、")}" + if (labels.size > 4) " 等 ${labels.size} 个" else "")
            }
        }
    }

    /**
     * Applies a TV-user-approved sync payload using Coda's native validated stores.
     */
    fun applyApprovedSyncPayload(
        context: Context,
        payload: JSONObject,
        model: CodaModel? = null,
    ): TvSyncApplyReport {
        val app = context.applicationContext
        val warnings = mutableListOf<String>()
        var appliedSettings = false
        var appliedNetwork = false
        var appliedPlugins = 0
        var appliedLx = 0
        var appliedAccounts = 0

        payload.optJSONObject("settings")?.let { settings ->
            appliedSettings = applyNonSensitiveSettings(app, settings, model)
            parseNetworkOptions(settings)?.let { net ->
                NetworkSettings.update(net)
                appliedNetwork = true
            }
        }

        if (RuntimeSafety.mode.extensions) {
            val store = PluginHub.syncStore(app)
            payload.optJSONArray("indexes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val address = syncedPluginAddress(obj.optString("url", "")) ?: continue
                    if (store.packages.indexes().none { it.url == address }) {
                        val name = obj.optString("name", "").ifBlank { lxHttpsUrl(address).host }
                        runCatching {
                            store.packages.subscribe(PluginIndex(address, name, emptyList(), System.currentTimeMillis()))
                        }.onFailure { warnings += "插件源订阅失败：$address" }
                    }
                }
            }

            payload.optJSONArray("plugins")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    if (id.isEmpty()) continue
                    runCatching {
                        val existing = store.snapshot().firstOrNull { it.id == id }
                        val filesJson = obj.optJSONObject("files")
                        val staged = if (filesJson != null && existing?.digest != obj.optString("digest", "")) {
                            require(estimateJsonBytes(filesJson) <= MAX_PLUGIN_ARCHIVE_BYTES) { "插件包过大" }
                            val origin = syncedPluginAddress(obj.optString("origin", "")) ?: "$id.zip"
                            val indexUrl = if (obj.isNull("indexUrl")) null else syncedPluginAddress(obj.optString("indexUrl", ""))
                            store.packages.stageSynced(filesJson, origin, indexUrl)
                        } else null
                        try {
                            val manifest = staged?.manifest ?: existing?.manifest ?: return@runCatching
                            val baseGrants = existing?.grants ?: PluginGrants()
                            val requestedPerms = jsonStringSet(obj.optJSONArray("permissions")).intersect(manifest.permissions)
                            val requestedHosts = jsonStringSet(obj.optJSONArray("hosts")).intersect(manifest.hosts)
                            val loginPage = obj.optBoolean("loginPage", baseGrants.loginPage) &&
                                "ui.web" in requestedPerms && "net" in requestedPerms &&
                                manifest.sources.any { "auth@1" in it.requires }
                            val dynamicMedia = obj.optBoolean("dynamicMedia", baseGrants.dynamicMedia) &&
                                "net" in requestedPerms && "playback" !in baseGrants.deniedFeatures &&
                                manifest.sources.any { "playback.audio@1" in it.requires }
                            val grants = if (obj.has("permissions") || obj.has("hosts")) {
                                baseGrants.copy(
                                    permissions = requestedPerms,
                                    hosts = requestedHosts,
                                    addresses = sanitizeAddressesForPermissions(baseGrants.addresses, requestedPerms),
                                    loginPage = loginPage,
                                    dynamicMedia = dynamicMedia,
                                )
                            } else baseGrants
                            val desiredEnable = obj.optBoolean("enabled", existing?.enabled ?: false)
                            val desiredModes = parseSourceModes(obj.optJSONObject("modes"), manifest)
                            if (staged != null) {
                                store.install(staged, desiredEnable, grants)
                                if (desiredModes != null) {
                                    store.enable(id, desiredEnable, desiredModes)
                                }
                                appliedPlugins++
                            } else if (existing != null && (obj.has("permissions") || obj.has("enabled") || obj.has("modes"))) {
                                store.change(id) { live ->
                                    live.copy(grants = grants, approved = true, syncedApproval = null).restrictServiceGrants()
                                }
                                if (obj.has("enabled") || desiredModes != null) {
                                    store.enable(id, desiredEnable, desiredModes ?: existing.modes)
                                }
                                appliedPlugins++
                            }
                        } finally {
                            if (staged != null) store.packages.discard(staged)
                        }
                    }.onFailure {
                        warnings += "插件同步失败：$id"
                    }
                }
            }

            payload.optJSONArray("lxSources")?.let { arr ->
                val lx = LxSource.obtain(app)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val script = obj.optString("script", "")
                    if (script.isBlank() || script.length > MAX_LX_SCRIPT_BYTES) continue
                    val name = obj.optString("name", "source.js").ifBlank { "source.js" }
                    val enabled = obj.optBoolean("enabled", true)
                    runCatching {
                        // Synced script bytes are not a verified direct HTTPS download; never inherit prior network grants.
                        val imported = lx.importScript(script, if (name.endsWith(".js")) name else "$name.js", null)
                        lx.setEnabled(imported.id, enabled)
                        appliedLx++
                    }.onFailure { warnings += "自定义音源导入失败：$name" }
                }
            }

            payload.optJSONArray("accounts")?.let { arr ->
                val accounts = SyncedAccounts(store, PluginHub.loginTransfer)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    runCatching {
                        if (applyApprovedAccountImport(app, obj, accounts)) appliedAccounts++
                        else warnings += "账号未生效：${obj.optString("provider")}"
                    }.onFailure {
                        warnings += "账号导入失败：${obj.optString("provider")}"
                    }
                }
            }
        }

        return TvSyncApplyReport(
            appliedSettings = appliedSettings,
            appliedNetwork = appliedNetwork,
            appliedPlugins = appliedPlugins,
            appliedLxSources = appliedLx,
            appliedAccounts = appliedAccounts,
            warnings = warnings,
        )
    }

    fun applyApprovedPluginPermissionChange(
        context: Context,
        change: TvPendingApproval.PluginPermissionChange,
    ): Boolean {
        if (!RuntimeSafety.mode.extensions) return false
        val store = PluginHub.syncStore(context.applicationContext)
        val live = store.snapshot().firstOrNull { it.id == change.pluginId } ?: return false
        val manifest = live.manifest
        val nextPerms = (change.permissions ?: live.grants.permissions).intersect(manifest.permissions)
        val nextHosts = (change.hosts ?: live.grants.hosts).intersect(manifest.hosts)
        val nextLoginPage = (change.loginPage ?: live.grants.loginPage) &&
            "ui.web" in nextPerms && "net" in nextPerms && manifest.sources.any { "auth@1" in it.requires }
        val nextDynamic = (change.dynamicMedia ?: live.grants.dynamicMedia) &&
            "net" in nextPerms && "playback" !in live.grants.deniedFeatures &&
            manifest.sources.any { "playback.audio@1" in it.requires }
        val nextGrants = live.grants.copy(
            permissions = nextPerms,
            hosts = nextHosts,
            addresses = sanitizeAddressesForPermissions(live.grants.addresses, nextPerms),
            loginPage = nextLoginPage,
            dynamicMedia = nextDynamic,
        )
        store.change(change.pluginId) { record ->
            record.copy(grants = nextGrants, approved = true, syncedApproval = null).restrictServiceGrants()
        }
        val nextEnable = change.enable ?: live.enabled
        if (change.enable != null || change.sourceModes != null) {
            store.enable(change.pluginId, nextEnable, change.sourceModes ?: live.modes)
        }
        return true
    }

    internal fun sanitizeAddressesForPermissions(addresses: AddressBook, permissions: Set<String>): AddressBook =
        if ("net" in permissions) addresses
        else addresses.filterValues { grant ->
            grant.publicAccess != true && grant.localIp == null &&
                grant.cleartext != true && grant.audio != true && !grant.credentials
        }

    private fun estimateJsonBytes(filesJson: JSONObject): Long {
        var total = 2L
        val keys = filesJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            total += key.length + 6L
            val value = filesJson.opt(key)
            total += when (value) {
                is String -> value.length.toLong()
                is JSONObject -> estimateJsonBytes(value)
                else -> value?.toString()?.length?.toLong() ?: 4L
            }
        }
        return total
    }

    fun applyApprovedAccountImport(
        context: Context,
        record: JSONObject,
        existingAccounts: SyncedAccounts? = null,
    ): Boolean {
        if (!RuntimeSafety.mode.extensions) return false
        val provider = record.optString("provider", "").trim()
        val userId = record.optString("userID", "").trim()
        val key = record.optString("key", "").ifBlank { "$provider:$userId" }
        val decoded = SyncedAccountCodec.decode(key, record) ?: return false
        val accounts = existingAccounts ?: SyncedAccounts(PluginHub.syncStore(context.applicationContext), PluginHub.loginTransfer)
        return accounts.apply(decoded) == SyncApply.Applied
    }

    fun exportSingleProviderAccount(context: Context, providerId: String): JSONObject? {
        if (!RuntimeSafety.mode.extensions) return null
        val clean = providerId.trim()
        if (clean.isEmpty()) return null
        val store = PluginHub.syncStore(context.applicationContext)
        val items = SyncedAccounts(store, PluginHub.loginTransfer).items()
        val matching = items.entries.filter { (_, value) ->
            value.optString("provider", "").equals(clean, ignoreCase = true)
        }
        val chosen = matching.firstOrNull { (_, value) -> value.optBoolean("active", false) }
            ?: matching.firstOrNull()
            ?: return null
        return JSONObject(chosen.value.toString()).put("key", chosen.key)
    }

    private fun jsonStringSet(array: JSONArray?): Set<String> {
        if (array == null) return emptySet()
        return buildSet {
            for (i in 0 until array.length()) {
                array.optString(i, "").trim().takeIf(String::isNotEmpty)?.let(::add)
            }
        }
    }

    private fun parseSourceModes(obj: JSONObject?, manifest: PluginManifest): Map<String, SourceMode>? {
        if (obj == null) return null
        return manifest.sources.associate { source ->
            val raw = obj.optString(source.id, "")
            val mode = SourceMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: SourceMode.Disabled
            source.id to mode
        }
    }
}
