// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 0.1.7 AggregateHomeView.swift.
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AggregateHomeView(
    model: CodaModel,
    bottom: Dp,
    wide: Boolean,
    openPage: (PhonePage, MusicProvider?) -> Unit,
    openCategory: (String, MusicProvider?) -> Unit,
    openCollection: (CatalogEntry) -> Unit,
    openSongs: (MusicProvider, String) -> Unit,
    openAccount: () -> Unit,
) {
    val accounts = model.musicAccounts
    val browsingProviders = accounts.browsingProviders
    val visible = LocalPhoneTabVisible.current
    val inset = catalogInset(wide)
    var refreshing by remember { mutableStateOf(false) }
    val list = rememberLazyListState()

    LaunchedEffect(visible, browsingProviders, accounts.directory.order, model.subscriptionSessionVersion) {
        if (!visible) return@LaunchedEffect
        model.aggregateHome.loadAll()
        model.aggregateExplore.loadCharts()
    }
    LaunchedEffect(refreshing, model.aggregateHome.isLoading, model.aggregateExplore.chartsLoading) {
        if (refreshing && !model.aggregateHome.isLoading && !model.aggregateExplore.chartsLoading) {
            refreshing = false
        }
    }

    val featuredRow = rememberLazyListState()
    val featuredProviders = browsingProviders.joinToString { it.name }
    LaunchedEffect(featuredProviders) { featuredRow.scrollToItem(0) }
    val homesSnapshot = model.aggregateHome.homes.toMap()
    val featuredSlots by remember(model, browsingProviders, homesSnapshot) {
        derivedStateOf {
            buildAggregateFeaturedSlots(browsingProviders, homesSnapshot) { provider ->
                val home = homesSnapshot[provider]
                if (home?.accountId != null && home.generation == accounts.generation(provider) &&
                    home.accountId == accounts.requestContext(provider).accountID
                ) model.accountPlaylists(provider) else emptyList()
            }
        }
    }
    val featuredCoverKeys = remember(featuredSlots) {
        featuredSlots.filterIsInstance<AggregateFeaturedSlot.Cover>().mapTo(HashSet()) { it.entry.searchKey() }
    }
    val sections = remember(
        browsingProviders,
        homesSnapshot,
        featuredCoverKeys,
    ) {
        buildAggregateHomeSections(
            order = browsingProviders,
            homes = homesSnapshot,
            featuredCoverKeys = featuredCoverKeys,
        )
    }
    val charts = model.aggregateExplore.interleavedCharts
    val queue = model.listeningQueue
    val sceneLinks = sections.filterIsInstance<AggregateHomeSection.ListeningScenes>().mapNotNull { section ->
        val issue = section.shelf.displayIssue(queue.sceneIssue.takeIf { queue.provider == section.provider })
        if (issue == SceneIssue.Service) PluginHub.owner(section.provider.sourceId)?.let { it to section.provider }
        else null
    }.distinctBy { it.first }.toMap()

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                if (visible && !refreshing && browsingProviders.isNotEmpty()) {
                    refreshing = true
                    model.aggregateHome.loadAll(force = true)
                    model.aggregateExplore.loadCharts(force = true)
                }
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().clipToBounds(),
                state = list,
                contentPadding = PaddingValues(top = if (wide) TabletTopClearance + 16.dp else 0.dp, bottom = bottom + inset),
                verticalArrangement = Arrangement.spacedBy(32.dp),
            ) {
                if (!wide) {
                    item(key = "home-title") {
                        Box(Modifier.padding(horizontal = inset)) { PageTitle(PhoneTab.Home.title) }
                    }
                }

                if (browsingProviders.isEmpty()) {
                    item(key = "home-empty") {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = inset, vertical = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                if (wide || !accounts.directory.localLibraryOnly) Icons.Default.AccountCircle else PlayerIcons.Note,
                                contentDescription = null,
                                modifier = Modifier.size(40.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            PlatformPrompt(accounts, PlatformArea.Home, openAccount, wide)
                            TextButton(onClick = { openPage(PhonePage.Files, null) }) { Text(stringResource(R.string.nav_local_music)) }
                        }
                    }
                    return@LazyColumn
                }

                // 1. Featured Row
                val featuredShown = when {
                    featuredSlots.isNotEmpty() -> featuredSlots
                    browsingProviders.isNotEmpty() && model.aggregateHome.isLoading ->
                        List(5) { AggregateFeaturedSlot.Pending(browsingProviders.first(), it) }
                    else -> emptyList()
                }
                if (featuredShown.isNotEmpty()) {
                    item(key = "aggregate-featured") {
                        val scope = rememberCoroutineScope()
                        val artwork = remember(scope) { FeaturedArtworkLoader(scope) }
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                stringResource(R.string.nav_featured),
                                Modifier.padding(horizontal = inset).semantics { heading() },
                                fontSize = 22.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            LazyRow(
                                state = featuredRow,
                                contentPadding = PaddingValues(horizontal = inset),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                items(featuredShown, key = AggregateFeaturedSlot::key) { slot ->
                                    AggregateFeaturedCard(
                                        slot = slot,
                                        artwork = artwork,
                                        model = model,
                                        onOpenDaily = { openPage(PhonePage.Daily, slot.provider) },
                                        onCollection = openCollection,
                                    )
                                }
                            }
                        }
                    }
                }

                val interrupted = browsingProviders.filter {
                    homesSnapshot[it]?.interrupted == true && it !in model.aggregateHome.loadingProviders
                }
                val failures = buildList<Pair<MusicProvider, SettingsPage>> {
                    for (provider in browsingProviders) {
                        if (provider !in model.aggregateHome.loadingProviders)
                            homesSnapshot[provider]?.failedStages()?.values?.forEach { add(provider to it) }
                        if (provider !in model.aggregateExplore.loadingChartsProviders)
                            model.aggregateExplore.chartRecovery(provider)?.let { add(provider to it) }
                    }
                }
                val action = homeAction(failures, sceneLinks.keys) { PluginHub.owner(it.sourceId) }
                // If the only issue already has an action on its scene shelf, omit the
                // entire second message, including its generic retry button.
                if (action != null || interrupted.isNotEmpty()) item(key = "home-retry") {
                    val settings = LocalPluginAction.current
                    Row(Modifier.fillMaxWidth().padding(horizontal = inset), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (action == null) "推荐加载已中断"
                            else if (sections.isEmpty() && charts.isEmpty() && featuredSlots.isEmpty()) "推荐加载失败" else "部分推荐加载失败",
                            Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        if (settings != null && action != null) TextButton(onClick = {
                            if (action.page == SettingsPage.Overview) openAccount()
                            else settings(action.plugin, action.page)
                        }) {
                            Text(if (action.page == SettingsPage.Overview) stringResource(R.string.nav_sign_in) else action.page.displayTitle(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                        TextButton(onClick = {
                            for (provider in browsingProviders) {
                                val sceneOwnsService = PluginHub.owner(provider.sourceId)?.let(sceneLinks::containsKey) == true
                                val data = homesSnapshot[provider]
                                if (provider in interrupted || data?.failedStages()?.values?.any {
                                        !sceneOwnsService || it != SettingsPage.PluginService
                                    } == true) model.aggregateHome.retryFailed(provider)
                                val chart = model.aggregateExplore.chartRecovery(provider)
                                if (chart != null && (!sceneOwnsService || chart != SettingsPage.PluginService))
                                    model.aggregateExplore.retryFailedCharts(provider)
                            }
                        }) { Text(stringResource(R.string.nav_retry), maxLines = 1) }
                    }
                }

                val awaitingLogin = browsingProviders.any { homesSnapshot[it]?.awaitingLogin == true } ||
                    model.aggregateExplore.chartsAwaitingLogin()
                if (awaitingLogin && interrupted.isEmpty() && failures.isEmpty() && charts.isEmpty() && featuredSlots.isEmpty() &&
                    sections.isEmpty() && !model.aggregateHome.isLoading && !model.aggregateExplore.chartsLoading) {
                    item(key = "home-login") {
                        TextButton(onClick = openAccount, modifier = Modifier.padding(horizontal = inset)) {
                            Text(stringResource(R.string.nav_sign_home), maxLines = 1)
                        }
                    }
                }

                // 2. Five-tier Aggregate Sections
                items(sections, key = AggregateHomeSection::key) { section ->
                    when (section) {
                        is AggregateHomeSection.ListeningScenes -> {
                            val same = section.provider == queue.provider
                            SceneShelf(section.provider, section.shelf, inset,
                                pending = queue.pendingMode.takeIf { same }, active = queue.activeMode.takeIf { same },
                                playbackIssue = queue.sceneIssue.takeIf { same }, playing = { model.playing },
                                showService = section.provider in sceneLinks.values,
                                playbackCode = queue.sceneFailureCode.takeIf { same },
                                retry = { model.aggregateHome.retryScenes(section.provider) }, login = openAccount,
                            ) { scene -> model.startListeningFeed(ListeningFeed.Scene(scene), section.provider) }
                        }
                        is AggregateHomeSection.SongShelf -> {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                AggregateSectionHeader(
                                    provider = section.provider,
                                    title = section.title,
                                    inset = inset,
                                    onClick = section.page?.let { target -> { openPage(target, section.provider) } }
                                        ?: { openSongs(section.provider, section.slot) },
                                )
                                when {
                                    section.tracks.isNotEmpty() -> {
                                        CatalogTrackShelf(
                                            tracks = section.tracks,
                                            model = model,
                                            wide = wide,
                                            rowsPerColumn = 3,
                                            fixedColumnWidth = 340.dp,
                                        )
                                    }
                                    section.loading -> FeedStatus(true, false, "") {}
                                    else -> Box(Modifier.padding(horizontal = inset)) {
                                        MutedText(stringResource(R.string.nav_no_recs))
                                    }
                                }
                            }
                        }
                        is AggregateHomeSection.PlaylistShelf -> {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                AggregateSectionHeader(
                                    provider = section.provider,
                                    title = section.title,
                                    inset = inset,
                                    onClick = section.page?.let { target -> { openPage(target, section.provider) } },
                                )
                                if (section.entries.isNotEmpty()) {
                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = inset),
                                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    ) {
                                        val entryKeys = stableLazyKeys(section.entries.map(CatalogEntry::searchKey))
                                        itemsIndexed(section.entries, key = { index, _ -> entryKeys[index] }) { _, rawEntry ->
                                            val entry = model.catalogCard(rawEntry)
                                            CatalogCoverCard(
                                                entry = entry,
                                                modifier = Modifier.width(CatalogCoverSize),
                                                open = { clicked ->
                                                    if (section.isSceneRadio) {
                                                        val radio = clicked.qishuiRadio
                                                        if (accounts.requestContext(section.provider).accountID == null) openAccount()
                                                        else if (radio != null) model.startListeningFeed(ListeningFeed.Radio(radio), section.provider)
                                                        else openCollection(clicked)
                                                    } else {
                                                        openCollection(clicked)
                                                    }
                                                },
                                                subtitle = entry.subtitle,
                                                reserveTitleSpace = true,
                                            )
                                        }
                                    }
                                } else if (section.loading) {
                                    FeedStatus(true, false, "") {}
                                }
                            }
                        }
                        is AggregateHomeSection.AlbumShelf -> {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                AggregateSectionHeader(
                                    provider = section.provider,
                                    title = stringResource(R.string.nav_new_albums),
                                    inset = inset,
                                    onClick = { openCategory("新碟", section.provider) },
                                )
                                if (section.entries.isNotEmpty()) {
                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = inset),
                                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    ) {
                                        val entryKeys = stableLazyKeys(section.entries.map(CatalogEntry::searchKey))
                                        itemsIndexed(section.entries, key = { index, _ -> entryKeys[index] }) { _, rawEntry ->
                                            val entry = model.catalogCard(rawEntry)
                                            CatalogCoverCard(
                                                entry = entry,
                                                modifier = Modifier.width(CatalogCoverSize),
                                                open = openCollection,
                                                subtitle = entry.subtitle,
                                                reserveTitleSpace = true,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        is AggregateHomeSection.ArtistShelf -> {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                AggregateSectionHeader(
                                    provider = section.provider,
                                    title = stringResource(R.string.nav_artist_recs),
                                    inset = inset,
                                    onClick = { openCategory("热门歌手", section.provider) },
                                )
                                if (section.entries.isNotEmpty()) {
                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = inset),
                                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    ) {
                                        val entryKeys = stableLazyKeys(section.entries.map(CatalogEntry::searchKey))
                                        itemsIndexed(section.entries, key = { index, _ -> entryKeys[index] }) { _, entry ->
                                            CatalogCoverCard(
                                                entry = entry,
                                                modifier = Modifier.width(96.dp),
                                                open = openCollection,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. Aggregate Charts
                if (charts.isNotEmpty() || model.aggregateExplore.chartsLoading) {
                    item(key = "aggregate-home-charts") {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            CatalogSectionHeader(stringResource(R.string.nav_charts), Modifier.padding(horizontal = inset)) {
                                openPage(PhonePage.Charts, null)
                            }
                            if (charts.isNotEmpty()) {
                                LazyRow(
                                    contentPadding = PaddingValues(horizontal = inset),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    val chartKeys = stableLazyKeys(charts.take(16).map(CatalogEntry::searchKey))
                                    itemsIndexed(charts.take(16), key = { index, _ -> chartKeys[index] }) { _, entry ->
                                        Box(Modifier.width(CatalogCoverSize)) {
                                            CatalogCoverCard(entry, Modifier.fillMaxWidth(), openCollection, reserveTitleSpace = true)
                                            if (browsingProviders.size > 1) {
                                                CoverPlatformMarks(
                                                    providers = listOf(entry.provider),
                                                    modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            } else {
                                FeedStatus(true, false, "") {}
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AggregateSectionHeader(
    provider: MusicProvider,
    title: String,
    inset: Dp,
    onClick: (() -> Unit)?,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = inset)
            .let { if (onClick != null) it.clickable(null, pressIndication(PressFeedback.Header), role = Role.Button, onClick = onClick) else it },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            PlatformMarks[provider],
            contentDescription = provider.label,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            title,
            Modifier.weight(1f).semantics { heading() },
            fontSize = 22.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailing?.invoke()
        if (onClick != null) {
            Chevron()
        }
    }
}

@Composable
internal fun AggregateFeaturedCard(
    slot: AggregateFeaturedSlot,
    artwork: FeaturedArtworkLoader,
    model: CodaModel,
    onOpenDaily: () -> Unit,
    onCollection: (CatalogEntry) -> Unit,
) {
    when (slot) {
        is AggregateFeaturedSlot.Pending -> FeaturedCardSkeleton()
        is AggregateFeaturedSlot.Daily -> {
            if (slot.loading) {
                FeaturedCardSkeleton()
                return
            }
            val artists = remember(slot.tracks) { aggregateFeatureArtists(slot.tracks) }
            FeaturedCard(
                provider = slot.provider,
                headline = slot.title,
                caption = "专属推荐",
                detail = artists,
                cover = slot.artwork,
                artwork = artwork,
                onClick = onOpenDaily,
                onPlay = { model.play(slot.tracks, 0) },
            )
        }
        is AggregateFeaturedSlot.ContinuousRadio -> FeaturedCard(
            provider = slot.provider,
            headline = if (slot.defaultScene) "${slot.provider.shortLabel}推荐" else slot.title,
            caption = slot.subtitle,
            detail = "根据你的口味，一首接一首",
            cover = slot.artwork,
            artwork = artwork,
            onClick = { playFeaturedRadio(model, slot) },
            onPlay = { playFeaturedRadio(model, slot) },
        )
        is AggregateFeaturedSlot.Heartbeat -> FeaturedCard(
            provider = slot.provider,
            headline = "心动模式",
            caption = "连续推荐",
            detail = "从红心歌曲继续播放",
            cover = slot.artwork,
            artwork = artwork,
            onClick = { model.startHomeHeartbeat(slot.provider) },
            onPlay = { model.startHomeHeartbeat(slot.provider) },
        )
        is AggregateFeaturedSlot.Cover -> {
            val detail = when {
                slot.caption == "专属雷达" -> slot.entry.subtitle.safeDisplayText() ?: "为你推荐的专属雷达"
                else -> slot.entry.subtitle.safeDisplayText() ?: slot.entry.creatorName.safeDisplayText() ?: slot.provider.label
            }
            FeaturedCard(
                provider = slot.provider,
                headline = slot.entry.title,
                caption = slot.caption,
                detail = detail,
                cover = slot.entry.artwork,
                artwork = artwork,
                onClick = { onCollection(slot.entry) },
                onPlay = { model.playFeaturedCollection(slot.entry) },
            )
        }
    }
}

private fun playFeaturedRadio(model: CodaModel, slot: AggregateFeaturedSlot.ContinuousRadio) {
    when {
        slot.defaultScene -> model.startListeningFeed(ListeningFeed.Scene(ListeningScene.default), slot.provider)
        else -> model.startRadio(slot.provider, guess = slot.qqGuess)
    }
}
