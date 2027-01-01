// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@Composable
internal fun PlaybackSourcePicker(model: CodaModel, track: Track, onDismiss: () -> Unit) {
    val opened = remember { track.id }
    if (opened != track.id) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    val controls = model.playbackSources
    val musicAccounts = model.musicAccounts
    val plugins by PluginHub.installed.collectAsStateWithLifecycle()
    val accounts by PlaybackAccounts.updates.collectAsStateWithLifecycle()
    val scripts by controls.customSources.collectAsStateWithLifecycle()
    val grants by controls.grants.collectAsStateWithLifecycle()
    val settings by controls.preferenceSettings.collectAsStateWithLifecycle()
    val list = rememberLazyListState()
    SettingsSheet(settingsBackground(false), atRoot = true, dismiss = onDismiss, title = "音源优选",
        wideTv = LocalTvEnvironment.current.active) { close ->
        key(plugins, accounts, scripts, grants, musicAccounts.directory.disabled) {
            // Keep the unfiltered inventory for the mode switch. A mode change
            // cancels old probes and discards their comparison results.
            val inventory = remember { mutableStateOf<List<PlaybackSourceOption>?>(null) }
            key(settings.sourceMode) {
                PlaybackPickerContent(controls, track, model.playbackQuality, musicAccounts, scripts, settings, inventory, list,
                    qualitySettings = { PlaybackQualitySettings(model) }, onDismiss = close)
            }
        }
    }
}

@Composable
private fun PlaybackPickerContent(
    controls: PlaybackSourceControls, track: Track, quality: PlaybackQualityState,
    musicAccounts: MusicAccounts, scripts: List<CustomAudioSource>,
    settings: PlaybackPreferenceSettings, inventory: MutableState<List<PlaybackSourceOption>?>,
    list: androidx.compose.foundation.lazy.LazyListState, qualitySettings: @Composable () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val openPlugin = LocalPluginAction.current
    val routeIssue = PlaybackFailures.issue(quality.item, quality.sourceFailure)
        ?.takeIf { quality.trackId == track.id && RuntimeSafety.mode.extensions }
    val profiles = remember(musicAccounts.saved) { musicAccounts.saved.filter { it.active }.associateBy { it.provider } }
    var loadedClaims by remember { mutableStateOf(emptySet<MusicProvider>()) }
    val report = rememberCodaToast()
    val generation = remember { nextPlaybackSourceQueryGeneration() }
    val coordinator = remember {
        PlaybackSourceQueryCoordinator(track, PlaybackSourceGeneration(track.id, generation.toInt()), generation) { request ->
            controls.options(track, request.platforms, request.detail, request.detailed, request.requestQuality,
                request.queryGeneration)
        }
    }
    var snapshot by remember { mutableStateOf(PlaybackSourceQuerySnapshot()) }
    var local by remember { mutableStateOf(emptyList<PlaybackSourceOption>()) }
    var choosing by remember { mutableStateOf<PlaybackSelection?>(null) }
    var failed by remember { mutableStateOf(false) }
    var batch by remember { mutableStateOf(false) }
    val actual = quality.resource.takeIf { quality.trackId == track.id }
    val latestPlayback by rememberUpdatedState(actual)
    var excluded by remember { mutableStateOf(emptySet<String>()) }
    var showRange by remember { mutableStateOf(false) }
    var compared by remember { mutableStateOf(false) }
    val query = remember(snapshot, actual) { snapshot.tree?.showPlaying(actual) }
    val rows = query?.options().orEmpty()
    val current = { row: PlaybackSourceOption -> row.matchesCurrentPlayback(actual) }
    val selectable = rows.filter { it.state != PlaybackSourceState.AuthorizationRequired }
    val selected = comparisonEntries(selectable, excluded)
    val custom = inventory.value.orEmpty().any { it.isCustomTier() && it.state != PlaybackSourceState.AuthorizationRequired }
    val busy = quality.switching || choosing != null
    val loading = !failed && query == null || batch || snapshot.tree?.options().orEmpty().any { it.state == PlaybackSourceState.Loading }
    val best = bestPlaybackSource(local + selected, track, settings.preferSpatialAudio, actual)
    val incomplete = query?.canQueryRemaining(excluded, customOnly = false) == true || selected.any {
        it.state == PlaybackSourceState.Timeout || it.state == PlaybackSourceState.Failed ||
            it.state == PlaybackSourceState.RateLimited || it.state == PlaybackSourceState.Available &&
            (it.facts?.verifiedQuality == null || it.facts.durationEvidence != AudioHeader.DurationEvidence.Actual)
    }
    val reduced = LocalReducedMotion.current
    val publish: (PlaybackSourceQuerySnapshot) -> Unit = { snapshot = it }
    LaunchedEffect(coordinator, failed) {
        if (failed) return@LaunchedEffect
        if (track.localUri != null) {
            coordinator.queryInitial(emptyList(), publish = publish)
            return@LaunchedEffect
        }
        val available = inventory.value ?: controls.options(track, platforms = true, queryGeneration = generation)?.options
        if (available == null) {
            failed = true
            return@LaunchedEffect
        }
        inventory.value = available
        val (copies, online) = available.filter(settings.sourceMode::allowsOption).partition { it.localKey != null }
        local = copies
        val initial = PlaybackSourceQueryTree.seed(PlaybackSourceGeneration(track.id, generation.toInt()), online,
            online.mapNotNull(::selectionPlatform).distinct())
        // The current stream is evidence even if the address has expired.
        val known = initial.showPlaying(actual?.takeIf { it.verifiedQuality != null &&
            (it.scriptId != null || it.platform?.foreignAudio() == true) })
        coordinator.queryInitial(known.options(), publish = publish)
    }
    fun compare(customOnly: Boolean, platformsOnly: Boolean = false) {
        batch = true
        scope.launch(CodaLogger.context()) {
            val started = System.nanoTime()
            try {
                val skip = if (platformsOnly) excluded + rows.filter { it.isCustomTier() }.map {
                    selectionSourceId(it.selection)
                } else excluded
                coordinator.queryRemaining(skip, customOnly, playing = { latestPlayback }, publish = publish)
                compared = true
                val results = comparisonEntries(snapshot.tree?.options().orEmpty(), excluded)
                val failed = results.none { it.state == PlaybackSourceState.Available } &&
                    results.any { it.state == PlaybackSourceState.Failed || it.state == PlaybackSourceState.Timeout }
                pluginResult(track.playbackProvider?.pluginManifest(), PluginStage.Compare, started = started,
                    outcome = if (failed) PluginOutcome.Failed else PluginOutcome.OK)
            } finally {
                batch = false
            }
        }
    }
    fun switchSource(selection: PlaybackSelection, network: PlaybackNetwork?) {
        if (quality.switching || choosing != null) return
        choosing = selection
        scope.launch(CodaLogger.context()) {
            try {
                val target = PlaybackPreference(settings.active.quality, settings.active.highest,
                    sourceMode = settings.sourceMode, preferSpatialAudio = settings.preferSpatialAudio)
                report(controls.switch(track, selection, target, network) ?: "歌曲或播放连接已变化")
            } finally {
                choosing = null
            }
        }
    }
    fun choose(row: PlaybackSourceOption, official: Boolean = false) {
        if (busy) return
        if (row.canQuery && !row.directPlatformChoice()) {
            scope.launch(CodaLogger.context()) { coordinator.queryTier(row, publish) }
            return
        }
        val network = settings.activeNetwork.takeIf { official }
        if (official && current(row) && row.facts?.verifiedQuality != null) {
            controls.setNetworkPreference(settings.activeNetwork, row.facts.verifiedQuality)
            return
        }
        switchSource(row.selection, network)
    }
    val tv = LocalTvEnvironment.current.active
    val preferences: LazyListScope.() -> Unit = {
        item("current") {
            SettingsSection {
                PlayingSourceHeader(track, quality, scripts, busy)
            }
        }
        if (custom || settings.sourceMode == PlaybackSourceMode.ThirdParty && query != null) {
            item("mode") {
                SettingsSection("音源", footer = playbackSourceNote(settings.sourceMode).takeIf { custom }) {
                    if (custom) PlaybackSourcePreferenceRows(settings.sourceMode, controls::setSourceMode)
                    else SourceActionRow("恢复自动选择", "当前没有可用的自定义音源", enabled = true) {
                        controls.setSourceMode(PlaybackSourceMode.Automatic)
                    }
                }
            }
        }
        if (tv || routeIssue == null) item("quality") { qualitySettings() }
    }
    val sources: LazyListScope.() -> Unit = {
        if (tv && custom && settings.sourceMode != PlaybackSourceMode.Official &&
            query?.canQueryRemaining(excluded) == true) {
            item("remaining") {
                SettingsSection {
                    SettingsLine("查询其余自定义音源", enabled = !busy && !loading, accent = true) { compare(true) }
                }
            }
        }
        item("best") {
            SettingsSection(footer = if (incomplete) "部分音源尚未比对，仅比较已验证的整曲。切换只影响当前歌曲。"
                else "仅切换当前歌曲，同音质优先本地。") {
                val bestPlatform = best?.let { it.facts?.platform ?: selectionPlatform(it) }
                val detail = when {
                    failed -> "查询失败，选择重试"
                    loading && best == null -> "正在比对本地与平台音源…"
                    best == null -> "暂无已验证的完整音源"
                    else -> listOfNotNull(best.title, bestPlatform?.label, best.qualityTitle()).distinct().joinToString(" · ")
                }
                if (!showRange && query?.canQueryRemaining(excluded, customOnly = false) == true &&
                    selected.any { !it.isCustomTier() && it.state == PlaybackSourceState.Unqueried }) {
                    SettingsLine("比对平台音源", value = "按需查询", enabled = !busy && !loading, accent = true,
                        action = { compare(false, platformsOnly = true) })
                    SettingsDivider()
                }
                val playingBest = best != null && current(best)
                SourceActionRow("切换到最佳音源", detail, if (playingBest) "播放中" else "", loading = loading && best == null,
                    icon = best?.let { PlatformMarks[bestPlatform] }, highlighted = playingBest,
                    enabled = !busy && (failed || best != null && !playingBest)) {
                    if (failed) failed = false else best?.let { choose(it) }
                }
            }
        }
        if (local.isNotEmpty()) item("local") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SourceLabelRow(null, Modifier.padding(horizontal = 16.dp)) { SettingsHeading("本地") }
                SettingsSection(footer = "已下载和已缓存的文件，无需联网即可播放。") {
                    SourceTierRows(local, best, current, !busy, choosing) { choose(it) }
                }
            }
        }
        query?.sources?.forEach { source ->
            source.platforms.forEach { platform ->
                item("tier/${source.id}/${platform.platform.name}") {
                    val provider = platform.platform
                    val own = source.official && provider == track.playbackProvider
                    val heading = when {
                        !source.official -> listOf(source.title, platform.platform.label).distinct().joinToString(" · ")
                        platform.platform == track.playbackProvider -> "所属平台 · ${source.title}"
                        else -> "其他平台 · ${source.title}"
                    }
                    Column(if (tv || reduced) Modifier else Modifier.animateItem(placementSpec = null),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (source.official) {
                            val account = profiles[provider]
                            val status = account?.let { musicAccounts.statuses[provider to it.id] }
                            SourceAccountHeader(provider, heading, account, status)
                        } else {
                            SourceLabelRow(provider, Modifier.padding(horizontal = 16.dp)) { SettingsHeading(heading) }
                        }
                        SettingsSection(footer = if (own) "选择所属平台的音质会同时设为当前网络的期望音质。" else null) {
                            if (provider.foreignAudio() && provider !in loadedClaims && provider.canProbeAudio() &&
                                PluginHub.supports(provider, "playback.audio@1", "qualityOptions")) {
                                SettingsLine("查询此曲可用音质", subtitle = "可能消耗服务额度", enabled = !busy && !loading,
                                    accent = true, action = {
                                        batch = true
                                        scope.launch(CodaLogger.context()) {
                                            try {
                                                if (coordinator.queryClaims(provider, publish)) loadedClaims += provider
                                                else report("未能取得此曲音质，仍可逐档查询")
                                            } finally { batch = false }
                                        }
                                    })
                                SettingsDivider()
                            }
                            val cached = local.mapNotNull { copy -> copy.facts?.takeIf {
                                it.cached && it.platform == provider && (it.scriptId ?: source.id) == source.id
                            }?.verifiedQuality }.toSet()
                            SourceTierRows(platform.rows.map { it.option }, best, current, !busy, choosing,
                                preferred = settings.active.takeIf { own }, cached = cached) { choose(it, own) }
                            if (routeIssue != null && !own && source.official && openPlugin != null &&
                                (!PluginHub.allowed(provider, "automatic") || routeIssue == PlaybackRouteIssue.NoSearch)) {
                                val owner = PluginHub.owner(provider.sourceId)
                                if (owner != null) {
                                    SettingsDivider()
                                    SettingsLine("插件权限", value = if (!PluginHub.allowed(provider, "automatic"))
                                        "未开启自动选源" else "检查搜索权限", kind = SettingsRowKind.Page, enabled = !busy) {
                                        if (RuntimeSafety.mode.extensions && owner == PluginHub.owner(provider.sourceId)) {
                                            onDismiss()
                                            openPlugin(owner, SettingsPage.PluginPermissions)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!tv && routeIssue != null) item("quality") { qualitySettings() }
        if (selectable.isNotEmpty()) item("range") {
            SettingsSection {
                SettingsLine("比对范围", value = "${selected.distinctBy { selectionSourceId(it.selection) }.size} 个来源",
                    enabled = !busy && !loading, action = { showRange = !showRange })
            }
            if (showRange) CompareSources(selectable, selected, excluded, failed, busy || loading, compared,
                { failed = false }, { excluded = it }, { compare(false) })
        }
    }
    if (tv) {
        TvSourcePicker(list, onDismiss, preferences, sources)
        return
    }
    Column(Modifier.fillMaxSize()) {
        CenteredActionToolbar("音源优选", Modifier.fillMaxWidth().padding(horizontal = 12.dp), start = {
            if (custom && settings.sourceMode != PlaybackSourceMode.Official)
                TextButton(enabled = !busy && !loading && query?.canQueryRemaining(excluded) == true,
                onClick = { compare(true) }) { Text("查询其余") }
        }, end = { TextButton(onClick = onDismiss) { Text("完成") } })
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp), state = list,
            contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            preferences()
            sources()
        }
    }
}

/** Reuse the account snapshot. Opening the picker never refreshes membership or credentials. */
@Composable
private fun SourceAccountHeader(
    provider: MusicProvider, title: String, account: SavedMusicAccount?, status: MusicAccountStatus?,
) {
    SourceLabelRow(provider, Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
        SettingsHeading(title, Modifier.weight(1f))
        if (account != null) AccountAvatar(account, Modifier.size(19.dp))
        val identity = listOfNotNull(account?.nickname?.takeIf(String::isNotBlank) ?: "未登录",
            status?.membership, status?.validity?.takeIf { it == AccountValidity.Expired }?.title)
        Text(identity.joinToString(" · "), fontSize = 12.sp, lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth(.45f))
    }
}

@Composable
private fun PlayingSourceHeader(
    track: Track, quality: PlaybackQualityState, scripts: List<CustomAudioSource>, busy: Boolean,
) {
    val active = quality.takeIf { it.trackId == track.id }
    val facts = active?.resource
    val served = active?.served
    val origin = active?.origin
    val source = when {
        track.localUri != null -> "本地音乐"
        facts?.local == true -> "已下载的文件"
        facts?.cached == true -> "播放缓存"
        origin?.scriptId != null -> scripts.firstOrNull { it.id == origin.scriptId }?.name ?: "自定义音源"
        else -> null
    }
    val nominal = facts?.declaredQuality ?: facts?.requestedQuality
    val provider = facts?.platform ?: origin?.customProvider ?: origin?.track?.playbackProvider ?: track.playbackProvider
    val detail = listOfNotNull(source, provider?.label,
        served?.let(PlayerQuality::label) ?: "实际音质待确认", served?.let(PlayerQuality::specDetail)).distinct().joinToString(" · ")
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(track.title, fontWeight = FontWeight.SemiBold, maxLines = 2)
        SourceLabelRow(provider, selected = !busy) {
            Text(if (busy) "正在切换音源…" else "当前 · $detail", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val notice = when {
            facts?.preview == true -> "当前为试听片段"
            nominal != null && served != null && nominal != served.quality ->
                (if (facts?.declaredQuality != null) "标称 " else "请求 ") + nominal.label + "，实际 " + served.quality.label
            else -> active?.sourceFailure?.let { redactSecrets(it.take(180)) }
        }
        if (notice != null) Text(notice, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
    }
}
