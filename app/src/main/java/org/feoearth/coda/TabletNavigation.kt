// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 0.1.5 SidebarView.swift & AccountSwitcherCard.swift,
// with enhanced Pad top identity bar using stacked multi-account avatars.
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.graphics.drawable.toBitmap
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints

private val SidebarRowInset = 16.dp
private val SidebarRowPadding = 12.dp
private val SidebarRowShape = RoundedCornerShape(10.dp)

@Composable
internal fun TabletNavigation(
    model: CodaModel,
    route: PhoneDestination,
    settingsSelected: Boolean,
    onDestination: (PhoneDestination, String) -> Unit,
    onSettings: (SettingsPage) -> Unit,
    onDeleted: (CatalogEntry) -> Unit,
    modifier: Modifier,
) {
    val providers = model.musicAccounts.providers
    val playlistsByProvider = providers.associateWith { model.profilePlaylists(it) }
    val library = remember(providers, playlistsByProvider) {
        tabletSidebarAggregateLibrary(providers, playlistsByProvider)
    }
    val selected = if (settingsSelected) null else route.sidebarRoot?.key ?: sidebarTabKey(route.tab)
    var creatingProvider by rememberSaveable { mutableStateOf<MusicProvider?>(null) }
    var deleting by remember { mutableStateOf<CatalogEntry?>(null) }

    creatingProvider?.let { target ->
        CreateCloudPlaylistDialog(model, target) { creatingProvider = null }
    }
    deleting?.takeIf(model::canEditPlaylist)?.let { entry ->
        DeleteCloudPlaylistDialog(model, entry, onDeleted) { deleting = null }
    }

    FloatingGlassSurface(modifier, shape = ContinuousGlassShape(26.dp), role = GlassRole.Sidebar, sampleSurface = true) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = SidebarRowInset, top = 8.dp)
                    .heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PadIdentityBar(model = model, onSettings = onSettings, modifier = Modifier.weight(1f))
                SidebarSettingsButton(settingsSelected, onSettings)
            }
            val scroll = rememberLazyListState()
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds().selectableGroup()) {
                SidebarSelection(scroll, selected, Modifier.matchParentSize())
                LazyColumn(
                    state = scroll,
                    contentPadding = PaddingValues(start = SidebarRowInset, end = SidebarRowInset, top = 4.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    sidebarHeader("music", R.string.nav_music, first = true)
                    PhoneTab.entries.forEach { tab ->
                        val key = sidebarTabKey(tab)
                        item(key = key) {
                            SidebarRow(
                                title = tab.title,
                                active = selected == key,
                                open = { onDestination(PhoneDestination(tab), key) },
                                icon = { SidebarIcon(tab.icon) },
                            )
                        }
                    }
                    if (library.shortcuts.isNotEmpty()) {
                        sidebarHeader("library", R.string.nav_mine)
                        library.shortcuts.forEach { page ->
                            val key = sidebarPageKey(page)
                            item(key = key) {
                                val title = when (page) {
                                    PhonePage.History, PhonePage.OnlineHistory -> stringResource(R.string.nav_recents)
                                    PhonePage.LikedSongs -> stringResource(R.string.nav_liked)
                                    PhonePage.Downloads -> stringResource(R.string.nav_my_downloads)
                                    PhonePage.Collections -> stringResource(R.string.nav_all_saved)
                                    PhonePage.Cloud -> stringResource(R.string.nav_cloud_title)
                                    else -> page.title
                                }
                                SidebarRow(
                                    title = title,
                                    active = selected == key,
                                    open = {
                                        onDestination(PhoneDestination(PhoneTab.Library, page = page), key)
                                    },
                                    icon = { SidebarLibraryIcon(page) },
                                )
                            }
                        }
                    }
                    for (section in library.platformSections) {
                        if (section.playlists.isEmpty() && !section.canCreate) continue
                        sidebarPlatformHeader(
                            provider = section.provider,
                            canCreate = section.canCreate,
                            creatingDisabled = model.cloudLibraryUpdating,
                            onCreate = { creatingProvider = section.provider },
                        )
                        sidebarPlaylists(
                            entries = section.playlists,
                            model = model,
                            selected = selected,
                            onDestination = onDestination,
                            onDelete = { deleting = it },
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.sidebarHeader(
    key: String,
    @androidx.annotation.StringRes title: Int,
    first: Boolean = false,
    trailing: @Composable () -> Unit = {},
) {
    item(key = "sidebar-header:$key") {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(
                    start = SidebarRowPadding,
                    end = SidebarRowPadding,
                    top = if (first) 0.dp else 22.dp,
                    bottom = 6.dp,
                )
                .heightIn(min = 28.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(title),
                Modifier.weight(1f).semantics { heading() },
                fontSize = 20.sp,
                lineHeight = 26.sp,
                fontWeight = FontWeight.Bold,
            )
            trailing()
        }
    }
}

private fun LazyListScope.sidebarPlatformHeader(
    provider: MusicProvider,
    canCreate: Boolean,
    creatingDisabled: Boolean,
    onCreate: () -> Unit,
) {
    item(key = "sidebar-platform:${provider.name}") {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = SidebarRowPadding, end = 4.dp, top = 22.dp, bottom = 6.dp)
                .heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                PlatformMarks[provider],
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                provider.label,
                Modifier.weight(1f).semantics { heading() },
                fontSize = 20.sp,
                lineHeight = 26.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (canCreate) {
                IconButton(
                    onClick = onCreate,
                    enabled = !creatingDisabled,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Default.Add,
                        contentDescription = "在${provider.label}新建歌单",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun LazyListScope.sidebarPlaylists(
    entries: List<CatalogEntry>,
    model: CodaModel,
    selected: String?,
    onDestination: (PhoneDestination, String) -> Unit,
    onDelete: (CatalogEntry) -> Unit,
) {
    items(entries, key = ::sidebarPlaylistKey) { entry ->
        val key = sidebarPlaylistKey(entry)
        val menu = rememberCodaMenuState()
        val canDelete = model.canEditPlaylist(entry)
        val canUnsubscribe = model.canSubscribePlaylist(entry) && model.isPlaylistSubscribed(entry)
        Box(Modifier.codaPlacement(this)) {
            SidebarRow(
                title = entry.title,
                active = selected == key,
                open = { onDestination(PhoneDestination(PhoneTab.Library, collection = entry), key) },
                onLongClick = { menu.open() },
                icon = { Artwork(entry.displayTrack(), Modifier.size(24.dp), 6.dp, 64) },
            )
            CodaMenu(menu, "歌单操作", width = 208.dp) {
                CodaMenuItem(stringResource(R.string.media_play), icon = PlayerIcons.Play) {
                    menu.dismiss()
                    model.playSidebarPlaylist(entry)
                }
                if (canDelete || canUnsubscribe) CodaMenuDivider()
                if (canDelete) {
                    CodaMenuItem(
                        "删除歌单",
                        icon = Icons.Default.Delete,
                        destructive = true,
                        enabled = !model.cloudLibraryUpdating,
                    ) {
                        menu.dismiss()
                        onDelete(entry)
                    }
                } else if (canUnsubscribe) {
                    CodaMenuItem("取消收藏", icon = PlayerIcons.Star, enabled = !model.cloudLibraryUpdating) {
                        menu.dismiss()
                        if (model.isPlaylistSubscribed(entry)) model.togglePlaylistSubscription(entry)
                    }
                }
            }
        }
    }
}

@Composable
private fun SidebarRow(
    title: String,
    active: Boolean,
    open: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    icon: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    val overlay = when {
        pressed -> .08f
        hovered && !active -> .05f
        else -> 0f
    }
    val reduced = LocalReducedMotion.current
    val scale by animateFloatAsState(
        if (pressed && !reduced) .97f else 1f,
        if (reduced) snap() else CodaMotion.press,
        label = "Sidebar row press",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(SidebarRowShape)
            .background(colors.onSurface.copy(alpha = overlay))
            .semantics { selected = active }
            .combinedClickable(
                interactionSource = interactions,
                indication = null,
                role = Role.Button,
                onClick = open,
                onLongClick = onLongClick,
                onLongClickLabel = if (onLongClick != null) "歌单操作" else null,
            )
            .heightIn(min = 44.dp)
            .padding(horizontal = SidebarRowPadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(SidebarRowPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) { icon() }
        Text(title, fontSize = 16.sp, lineHeight = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Both placement and the animation read the same target. A new composition
 * cannot place the old translation on the new row before its effect starts. */
internal class SidebarIndicator(val key: String?, offset: Float = 0f) {
    val translation = Animatable(offset)

    fun top(list: LazyListState): Int? {
        val info = list.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.key == key } ?: return null
        return item.offset - info.viewportStartOffset + translation.value.roundToInt()
    }

    fun retarget(next: String?, oldTop: Int?, nextTop: Int?, reduced: Boolean): SidebarIndicator {
        val start = if (key != null && next != null && oldTop != null && nextTop != null && !reduced)
            oldTop + translation.value - nextTop else 0f
        return SidebarIndicator(next, start)
    }
}

@Composable
internal fun rememberSidebarIndicator(list: LazyListState, selection: String?): SidebarIndicator {
    var indicator by remember(list) { mutableStateOf(SidebarIndicator(selection)) }
    val reduced = LocalReducedMotion.current
    LaunchedEffect(list, selection, reduced) {
        val items = list.layoutInfo.visibleItemsInfo
        fun top(key: String?) = items.firstOrNull { it.key == key }?.offset
        val move = indicator.retarget(selection, top(indicator.key), top(selection), reduced)
        indicator = move
        if (move.translation.value != 0f) move.translation.animateTo(0f, spring(dampingRatio = .86f, stiffness = 420f))
    }
    return indicator
}

@Composable
private fun SidebarSelection(list: LazyListState, selection: String?, modifier: Modifier) {
    val current = rememberSidebarIndicator(list, selection)
    val height by remember(list, current.key) {
        derivedStateOf { list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == current.key }?.size }
    }
    val itemHeight = height ?: return
    CompatibleGlassSurface(modifier.layout { measurable, constraints ->
        val inset = SidebarRowInset.roundToPx()
        val pill = measurable.measure(Constraints.fixed((constraints.maxWidth - 2 * inset).coerceAtLeast(1), itemHeight))
        layout(constraints.maxWidth, constraints.maxHeight) {
            current.top(list)?.let { pill.place(inset, it) }
        }
    }, SidebarRowShape, GlassRole.Selection, scene = inlineGlassScene, dragging = { current.translation.isRunning })
}

@Composable
private fun SidebarIcon(icon: ImageVector) {
    Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
}

@Composable
private fun SidebarLibraryIcon(page: PhonePage) {
    val icon = when (page) {
        PhonePage.LikedSongs -> PlayerIcons.StarFilled
        PhonePage.Downloads -> PlayerIcons.Downloads
        PhonePage.OnlineHistory, PhonePage.History -> PlayerIcons.Clock
        PhonePage.Collections -> PlayerIcons.Star
        PhonePage.Cloud -> PlayerIcons.Cloud
        else -> PlayerIcons.Folder
    }
    SidebarIcon(icon)
}

@Composable
private fun SidebarSettingsButton(active: Boolean, open: (SettingsPage) -> Unit) {
    var turns by rememberSaveable { mutableIntStateOf(0) }
    val reduced = LocalReducedMotion.current
    val rotation by animateFloatAsState(turns * 180f, if (reduced) snap() else CodaMotion.settle, label = "Sidebar settings icon")
    SettingsGear(
        open = { destination ->
            if (!reduced) turns++
            open(destination)
        },
        modifier = Modifier.size(44.dp, 56.dp).semantics { selected = active },
        icon = Modifier.size(17.dp).graphicsLayer { rotationZ = rotation },
        tint = MaterialTheme.colorScheme.primary,
    )
}

/**
 * Enhanced Pad top identity bar:
 * - Uses stacked multi-account avatars (tapping or swiping horizontally cycles displayed identity only,
 *   without changing aggregate scope, platform priority, or default request context).
 * - Displays current avatar's platform mark, platform name, nickname, and enabled platform count.
 * - Tapping text area or disclosure chevron opens the aggregate account switcher popover.
 * - Falls back to Coda Logo when no enabled signed-in accounts exist.
 */
@Composable
private fun PadIdentityBar(
    model: CodaModel,
    onSettings: (SettingsPage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val accounts = model.musicAccounts
    val enabledAccounts = accounts.enabledAccounts
    val browsingCount = accounts.browsingProviders.size
    var displayedProvider by rememberSaveable { mutableStateOf<MusicProvider?>(null) }
    val current = resolvePadDisplayedAccount(enabledAccounts, displayedProvider)
    val currentIndex = current?.let { c -> enabledAccounts.indexOfFirst { it.provider == c.provider }.coerceAtLeast(0) } ?: 0

    var expanded by remember { mutableStateOf(false) }
    val editing = rememberPlatformReorder(accounts.directory, visible = expanded)
    val reordering = editing?.value == true
    var addingProvider by remember { mutableStateOf<MusicProvider?>(null) }
    var removingAccount by remember { mutableStateOf<SavedMusicAccount?>(null) }

    val colors = MaterialTheme.colorScheme
    val reduced = LocalReducedMotion.current
    val avatarAnim = if (reduced) snap() else spring<Float>(.82f, 273f)
    val chevron by animateFloatAsState(if (expanded) 90f else 0f,
        if (reduced) snap() else spring(dampingRatio = .85f), label = "Pad identity chevron")
    val advance by rememberUpdatedState<(Int) -> Unit>({ delta ->
        displayedProvider = cyclePadDisplayedAccount(enabledAccounts, displayedProvider, delta)
    })

    LaunchedEffect(expanded, accounts.saved.accountKeys()) {
        if (expanded) accounts.refreshStatuses(accounts.saved)
    }

    Box(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (current == null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(SidebarRowShape)
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.nav_choose_account)) { expanded = true }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    PadCodaLogo(Modifier.size(38.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Coda",
                                fontSize = 15.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp).graphicsLayer { rotationZ = chevron },
                                tint = colors.primary,
                            )
                        }
                        Text(
                            padEnabledPlatformSummary(0, browsingCount),
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                val side = 38.dp
                val step = 8.dp
                val backCount = (enabledAccounts.size - 1).coerceIn(0, 2)
                val borderTone = colors.surfaceContainerHigh
                Box(
                    Modifier
                        .width(side + step * backCount)
                        .height(side)
                        .clickable(enabled = enabledAccounts.size > 1, onClickLabel = "切换展示身份") { advance(1) }
                        .pointerInput(enabledAccounts.size) {
                            if (enabledAccounts.size > 1) {
                                var distance = 0f
                                detectHorizontalDragGestures(
                                    onDragStart = { distance = 0f },
                                    onDragEnd = {
                                        if (abs(distance) >= 12.dp.toPx()) advance(if (distance < 0f) 1 else -1)
                                    },
                                ) { change, delta ->
                                    change.consume()
                                    distance += delta
                                }
                            }
                        }
                        .semantics {
                            contentDescription = "${current.nickname}，${current.provider.label}"
                            if (enabledAccounts.size > 1) {
                                customActions = listOf(
                                    CustomAccessibilityAction("下一个展示账号") { advance(1); true },
                                    CustomAccessibilityAction("上一个展示账号") { advance(-1); true },
                                )
                            }
                        },
                ) {
                    for ((offset, item) in enabledAccounts.withIndex()) key(item.provider, item.id) {
                        val depth = libraryAvatarDepth(offset, currentIndex, enabledAccounts.size)
                        val scale by animateFloatAsState(1f - depth.coerceAtMost(2) * .12f, avatarAnim, label = "Pad avatar scale")
                        val x by animateFloatAsState(step.value * depth.coerceAtMost(2), avatarAnim, label = "Pad avatar x")
                        val alpha by animateFloatAsState(libraryAvatarAlpha(depth), avatarAnim, label = "Pad avatar alpha")
                        AccountAvatar(item,
                            Modifier
                                .size(side)
                                .zIndex((enabledAccounts.size - depth).toFloat())
                                .graphicsLayer {
                                    translationX = x.dp.toPx()
                                    transformOrigin = TransformOrigin(1f, .5f)
                                    scaleX = scale
                                    scaleY = scale
                                    this.alpha = alpha
                                }
                                .then(if (depth == 0) Modifier else Modifier.border(2.dp, borderTone, CircleShape)),
                        )
                    }
                }
                Column(
                    Modifier
                        .weight(1f)
                        .clip(SidebarRowShape)
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.nav_choose_account)) { expanded = true }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            PlatformMarks[current.provider],
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = colors.onSurfaceVariant,
                        )
                        Text(
                            current.provider.label,
                            Modifier.weight(1f, fill = false),
                            fontSize = 13.sp,
                            lineHeight = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp).graphicsLayer { rotationZ = chevron },
                            tint = colors.primary,
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Crossfade(
                            targetState = current.nickname,
                            animationSpec = if (reduced) snap() else spring(.82f, 273f),
                            modifier = Modifier.weight(1f, fill = false),
                            label = "Pad identity nickname",
                        ) { nick ->
                            Text(
                                nick,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            "· ${padEnabledPlatformSummary(enabledAccounts.size, browsingCount)}",
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = colors.onSurfaceVariant.copy(alpha = .82f),
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        CodaMenu(expanded, { expanded = false }, stringResource(R.string.nav_accounts), alignment = Alignment.Start, width = 336.dp) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.nav_accounts), Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                PlatformReorderButton(editing)
            }
            AccountScrollColumn(360.dp, 8.dp) {
                MusicAccountCards(
                    model = model,
                    reorder = reordering,
                    login = { provider ->
                        expanded = false
                        addingProvider = provider
                    },
                    remove = { account ->
                        expanded = false
                        removingAccount = account
                    },
                )
            }
            CodaMenuDivider()
            val target = accounts.directory.loginTarget(accounts.saved)
            if (target != null) {
                CodaMenuItem(stringResource(R.string.nav_add_account), icon = PlayerIcons.AddAccount, enabled = !accounts.busy) {
                    expanded = false
                    addingProvider = target
                }
            }
            if (RuntimeSafety.mode.extensions) {
                CodaMenuItem(stringResource(R.string.nav_add_plugin), icon = SettingsIcons.FileAdd) {
                    expanded = false
                    onSettings(SettingsPage.Plugins)
                }
            }
            CodaMenuItem(stringResource(R.string.nav_account_settings), icon = Icons.Outlined.Settings) {
                expanded = false
                onSettings(SettingsPage.Overview)
            }
        }
    }

    addingProvider?.let { provider ->
        AccountSignInDialog(model, provider, addOnly = true) {
            model.cancelAccountSignIn(provider, adding = true)
            addingProvider = null
        }
    }
    removingAccount?.let { item ->
        RemoveMusicAccountPrompt(item, dismiss = { removingAccount = null }) {
            model.removeSavedMusicAccount(item)
            removingAccount = null
        }
    }
}

@Composable
private fun PadCodaLogo(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val logo = remember(context) {
        runCatching {
            context.packageManager.getApplicationIcon(context.packageName).toBitmap(128, 128).asImageBitmap()
        }.getOrNull()
    }
    val shape = ContinuousArtworkShape(10.dp)
    if (logo != null) {
        Image(
            bitmap = logo,
            contentDescription = "Coda",
            modifier = modifier.clip(shape),
        )
    } else {
        Box(
            modifier.clip(shape).background(CodaRed),
            contentAlignment = Alignment.Center,
        ) {
            Text("C", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        }
    }
}
