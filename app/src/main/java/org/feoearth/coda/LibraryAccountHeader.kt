package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.IconButton
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.abs

internal fun libraryAvatarDepth(index: Int, current: Int, count: Int): Int = Math.floorMod(index - current, count)
internal fun libraryAvatarAlpha(depth: Int): Float = when (depth) { 0 -> 1f; 1, 2 -> .75f - depth * .15f; else -> 0f }

/** Original library header: 100 pt avatar, 14 pt stack step, 48 pt shortcuts, 16 pt column gap, 8 pt minimum shortcut gap. */
private const val LibraryAvatarSide = 100f
private const val LibraryAvatarStep = 14f
private const val LibraryShortcutSide = 48f
private const val LibraryColumnGap = 16f
private const val LibraryShortcutMinGap = 8f
internal const val LibraryShortcutCount = 4

internal data class LibraryAccountHeaderMetrics(
    val avatar: Float,
    val step: Float,
    val columnGap: Float,
    val shortcut: Float,
    val shortcutGap: Float,
)

internal data class LibraryShortcutRowPixels(val side: Int, val gap: Int)

/**
 * Shares the row between the avatar stack and four square shortcuts.
 * Both scale by the same ratio once the original sizes no longer fit, and the
 * shortcut gaps absorb leftover width instead of stretching the circles.
 * Gaps shrink only after the circles have already reached zero.
 */
internal fun libraryAccountHeaderMetrics(available: Float, behind: Int): LibraryAccountHeaderMetrics {
    val safeBehind = behind.coerceIn(0, 2)
    val width = available.coerceAtLeast(0f)
    val stepRatio = LibraryAvatarStep / LibraryAvatarSide
    val shortcutRatio = LibraryShortcutSide / LibraryAvatarSide
    val stackFactor = 1f + stepRatio * safeBehind
    val idealContent = LibraryAvatarSide * stackFactor + LibraryShortcutSide * LibraryShortcutCount
    val idealGaps = LibraryColumnGap + LibraryShortcutMinGap * (LibraryShortcutCount - 1)
    if (width >= idealContent + idealGaps) {
        val shortcutRoom = width - LibraryAvatarSide * stackFactor - LibraryColumnGap
        val shortcutGap = (shortcutRoom - LibraryShortcutSide * LibraryShortcutCount) / (LibraryShortcutCount - 1)
        return LibraryAccountHeaderMetrics(
            LibraryAvatarSide, LibraryAvatarStep, LibraryColumnGap, LibraryShortcutSide, shortcutGap,
        )
    }
    val room = (width - idealGaps).coerceAtLeast(0f)
    if (room > 0f) {
        val avatar = (room / (stackFactor + LibraryShortcutCount * shortcutRatio)).coerceIn(0f, LibraryAvatarSide)
        val shortcut = (avatar * shortcutRatio).coerceIn(0f, LibraryShortcutSide)
        val used = avatar * stackFactor + LibraryColumnGap + shortcut * LibraryShortcutCount
        val shortcutGap = ((width - used) / (LibraryShortcutCount - 1)).coerceAtLeast(0f)
        return LibraryAccountHeaderMetrics(avatar, avatar * stepRatio, LibraryColumnGap, shortcut, shortcutGap)
    }
    val gap = width / LibraryShortcutCount
    return LibraryAccountHeaderMetrics(0f, 0f, gap, 0f, gap)
}

/** Integer pixels so four equal circles and their gaps cannot round past the row. */
internal fun libraryShortcutRowPixels(
    width: Int, maxSide: Int, count: Int = LibraryShortcutCount, minGap: Int = 0,
): LibraryShortcutRowPixels {
    if (count <= 0 || width <= 0 || maxSide <= 0) return LibraryShortcutRowPixels(0, 0)
    val gapFloor = minGap.coerceAtLeast(0)
    val minGaps = gapFloor * (count - 1)
    val withGaps = if (count == 1) width else (width - minGaps) / count
    val side = (if (withGaps >= 1) withGaps else width / count).coerceIn(0, maxSide)
    val leftover = (width - side * count).coerceAtLeast(0)
    val gap = if (count > 1) leftover / (count - 1) else 0
    return LibraryShortcutRowPixels(side, gap)
}

internal data class PhoneAccountLayout(val avatar: Float, val step: Float, val separate: Boolean)

/** Keep four equal touch targets. When there isn't enough room, move the row
 * below the name rather than compressing the text and the controls together. */
internal fun phoneAccountLayout(width: Float, behind: Int, fontScale: Float): PhoneAccountLayout {
    val factor = 1f + behind.coerceIn(0, 2) * LibraryAvatarStep / LibraryAvatarSide
    val shortcuts = LibraryShortcutCount * LibraryShortcutSide + (LibraryShortcutCount - 1) * LibraryShortcutMinGap
    val room = width - LibraryColumnGap - maxOf(shortcuts, 150f * fontScale)
    val separate = room < 72f * factor
    val side = (if (separate) width * .32f / factor else room / factor).coerceIn(0f, LibraryAvatarSide)
    return PhoneAccountLayout(side, side * LibraryAvatarStep / LibraryAvatarSide, separate)
}

@Composable
internal fun LocalLibraryHeader(
    directory: PlatformDirectory,
    openSources: () -> Unit,
    onSettings: (SettingsPage) -> Unit,
    onManageAccounts: () -> Unit,
    onDownloads: () -> Unit,
    onRecents: () -> Unit,
    more: @Composable (Dp) -> Unit,
) {
    PageTitle(PhoneTab.Library.title) {
        IconButton(openSources) { Icon(Icons.Default.Add, stringResource(R.string.nav_import_sources), tint = MaterialTheme.colorScheme.primary) }
        SettingsGear(onSettings)
    }
    val notice = if (RuntimeSafety.mode.extensions) {
        val installed by PluginHub.installed.collectAsStateWithLifecycle()
        platformNotice(PlatformArea.Library, installed, directory, guests = false)
    } else null
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        val density = LocalDensity.current
        val scale = density.fontScale
        val downloads = stringResource(R.string.nav_downloads)
        val labelStyle = androidx.compose.material3.LocalTextStyle.current.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium)
        val measurer = androidx.compose.ui.text.rememberTextMeasurer()
        val labelWidth = with(density) { measurer.measure(downloads, style = labelStyle, maxLines = 1).size.width.toDp() }
        val side = maxOf(48.dp, 52.dp * scale, labelWidth + 4.dp)
        val separate = notice != null && localActionsNeedRow(maxWidth.value, scale,
            stringResource(notice.action).length, side.value)
        val width = if (separate || notice == null) maxWidth / 3 else minOf(side, maxWidth / 3)
        val platform: @Composable () -> Unit = {
            if (notice != null) {
                Row(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) {
                    if (notice.target == SettingsPage.Overview) onManageAccounts() else onSettings(notice.target)
                }, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(notice.action), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
                        Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Column {
            if (separate) platform()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (separate || notice == null) Arrangement.SpaceEvenly else Arrangement.spacedBy(4.dp)) {
                if (!separate && notice != null) Box(Modifier.weight(1f)) { platform() }
                LocalLibraryShortcut(PlayerIcons.Clock, stringResource(R.string.nav_recents), width, onRecents)
                LocalLibraryShortcut(CodaNavigationIcons.Download, downloads, width, onDownloads)
                more(width)
            }
        }
    }
}

internal fun localActionsNeedRow(
    width: Float, fontScale: Float, platformLength: Int, shortcutWidth: Float = maxOf(48f, 52f * fontScale),
): Boolean = width < shortcutWidth * 3 + 14f * fontScale * platformLength + 36f

@Composable
internal fun LocalLibraryShortcut(icon: ImageVector, label: String, width: Dp, action: () -> Unit) {
    Column(Modifier.width(width).heightIn(min = 48.dp).clickable(role = Role.Button, onClick = action),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically)) {
        Icon(icon, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onSurface)
        Text(label, fontSize = 12.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@Composable
internal fun LibraryAccountHeader(model: CodaModel, inset: Dp, onLogin: () -> Unit, onLocal: () -> Unit,
    onCloud: () -> Unit, onRecents: () -> Unit, onDownloads: () -> Unit, wide: Boolean, more: @Composable (Dp) -> Unit) {
    val accounts = model.musicAccounts.enabledAccounts
    var shown by rememberSaveable { mutableStateOf<MusicProvider?>(null) }
    val index = accounts.indexOfFirst { it.provider == shown }.coerceAtLeast(0)
    val current = accounts.getOrNull(index)
    val platform = current?.provider ?: model.musicAccounts.directory.loginTarget(model.musicAccounts.saved)
    val placeholder = when {
        model.musicAccounts.directory.localLibraryOnly -> stringResource(R.string.nav_local_music)
        current == null && model.musicAccounts.browsingProviders.isNotEmpty() -> stringResource(R.string.nav_guest_mode)
        else -> stringResource(R.string.nav_logged_out)
    }
    val reduced = LocalReducedMotion.current
    val animation = if (reduced) snap() else if (wide) spring<Float>(.82f, 273f) else CodaMotion.settle
    val background = MaterialTheme.colorScheme.background
    val advance by rememberUpdatedState<(Int) -> Unit>({ amount ->
        if (accounts.size > 1) shown = accounts[Math.floorMod(index + amount, accounts.size)].provider
    })
    val backCount = (accounts.size - 1).coerceIn(0, 2)
    val hasCloud = model.musicAccounts.hasCloud
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = inset)) {
        val metrics = libraryAccountHeaderMetrics(maxWidth.value, backCount)
        val phone = if (wide && metrics.shortcut >= LibraryShortcutSide) null
            else phoneAccountLayout(maxWidth.value, backCount, LocalDensity.current.fontScale)
        val avatar = (phone?.avatar ?: metrics.avatar).dp
        val step = (phone?.step ?: metrics.step).dp
        val separate = phone?.separate == true
        val shortcuts: @Composable () -> Unit = {
            AccountShortcuts(hasCloud, onCloud, onRecents, onDownloads, more)
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(avatar + step * backCount).height(avatar)
                    .then(if (accounts.size > 1) Modifier.clickable(role = Role.Button, onClickLabel = "预览下一张头像") { advance(1) } else Modifier)
                    .pointerInput(accounts.size) {
                        if (accounts.size > 1) {
                            var distance = 0f
                            detectHorizontalDragGestures(onDragStart = { distance = 0f }, onDragEnd = {
                                if (abs(distance) >= 12.dp.toPx()) advance(if (distance < 0f) 1 else -1)
                            }) { change, delta -> change.consume(); distance += delta }
                        }
                    }.semantics {
                        contentDescription = current?.let { "${it.nickname}，${it.provider.label}" } ?: placeholder
                        if (accounts.size > 1) {
                            stateDescription = "头像预览，${index + 1}/${accounts.size}，不切换账号"
                            customActions = listOf(CustomAccessibilityAction("预览上一张头像") { advance(-1); true })
                        }
                    }) {
                    if (accounts.isEmpty()) AvatarPlaceholder(Modifier.size(avatar))
                    for ((offset, item) in accounts.withIndex()) {
                        val depth = libraryAvatarDepth(offset, index, accounts.size)
                        if (depth < 3) key(item.provider, item.id) {
                            val scale by animateFloatAsState(1f - depth.coerceAtMost(2) * .12f, animation, label = "Avatar scale")
                            val x by animateFloatAsState(step.value * depth.coerceAtMost(2), animation, label = "Avatar position")
                            val alpha by animateFloatAsState(libraryAvatarAlpha(depth), animation, label = "Avatar opacity")
                            AccountAvatar(item,
                                Modifier.size(avatar).zIndex((accounts.size - depth).toFloat()).graphicsLayer {
                                    translationX = x.dp.toPx()
                                    transformOrigin = TransformOrigin(1f, .5f)
                                    scaleX = scale
                                    scaleY = scale
                                    this.alpha = alpha
                                }.then(if (depth == 0) Modifier else Modifier.border(2.dp, background, CircleShape)),
                            )
                        }
                    }
                }
                Column(
                    Modifier.weight(1f).heightIn(min = avatar)
                        .padding(start = metrics.columnGap.dp),
                    verticalArrangement = if (wide) Arrangement.SpaceBetween else Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                ) {
                    if (accounts.size > 1) {
                        Row(Modifier.fillMaxWidth()
                            .semantics(mergeDescendants = true) {
                                contentDescription = accounts.joinToString("、") { it.provider.label }
                            }, horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("头像预览 ${index + 1}/${accounts.size}", fontSize = 13.sp, lineHeight = 17.sp,
                                fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                accounts.forEach { account ->
                                    Icon(PlatformMarks[account.provider], null, Modifier.size(16.dp),
                                        tint = if (account.provider == platform) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text(current?.provider?.shortLabel.orEmpty(), fontSize = 13.sp, lineHeight = 17.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            }
                        }
                    } else Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (platform != null) Icon(PlatformMarks[platform], null, Modifier.size(16.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if (current == null) placeholder else current.provider.label, Modifier.weight(1f, fill = false), fontSize = 13.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (current == null) Box(
                        Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = if (platform != null) onLogin else onLocal),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(platform?.let { stringResource(R.string.nav_sign_in_to, it.label) } ?: if (wide) stringResource(R.string.nav_library_more) else stringResource(R.string.nav_local_music),
                            color = CodaRed, fontWeight = FontWeight.Bold, fontSize = 20.sp, maxLines = 2,
                            overflow = TextOverflow.Ellipsis)
                    } else Crossfade(current, animationSpec = if (wide && !reduced) spring(.82f, 273f) else CodaMotion.fade(), label = "Library account") {
                        Text(it.nickname, fontWeight = FontWeight.Bold, fontSize = 22.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (!separate) shortcuts()
                }
            }
            if (separate) shortcuts()
        }
    }
}

// Each caption has two glyphs, a 20dp icon, 6dp spacing and 20dp horizontal padding.
internal fun fitsLibraryShortcutLabels(width: Float, fontScale: Float): Boolean =
    width >= 3 * (46f + 28f * fontScale) + LibraryShortcutSide + 3 * LibraryShortcutMinGap

@Composable
private fun AccountShortcuts(hasCloud: Boolean, onCloud: () -> Unit, onRecents: () -> Unit,
    onDownloads: () -> Unit, more: @Composable (Dp) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val labeled = fitsLibraryShortcutLabels(maxWidth.value, density.fontScale)
        val pixels = with(density) {
            libraryShortcutRowPixels(maxWidth.roundToPx(), LibraryShortcutSide.dp.roundToPx(),
                minGap = LibraryShortcutMinGap.dp.roundToPx())
        }
        val circle = LibraryShortcutSide.dp
        val gap = with(density) { pixels.gap.toDp() }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).widthIn(min = maxWidth),
            horizontalArrangement = if (labeled) Arrangement.SpaceBetween else Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically) {
            LibraryShortcut(PlayerIcons.Cloud, stringResource(R.string.nav_cloud), circle, hasCloud, if (labeled) stringResource(R.string.nav_cloud) else null, onCloud)
            LibraryShortcut(PlayerIcons.Clock, stringResource(R.string.nav_recents), circle, caption = if (labeled) stringResource(R.string.nav_recent_short) else null, action = onRecents)
            LibraryShortcut(CodaNavigationIcons.Download, stringResource(R.string.nav_downloads), circle, caption = if (labeled) stringResource(R.string.nav_downloads) else null, action = onDownloads)
            more(circle)
        }
    }
}

@Composable
private fun AvatarPlaceholder(modifier: Modifier) {
    Box(modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.Person, null, Modifier.fillMaxSize(.4f), MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun LibraryShortcut(icon: ImageVector, label: String, side: Dp, enabled: Boolean = true,
    caption: String? = null, action: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressing by interaction.collectIsPressedAsState()
    val reduced = LocalReducedMotion.current
    val scale by animateFloatAsState(if (pressing && !reduced) .95f else 1f,
        if (reduced) snap() else spring(.76f, 420f), label = "Library shortcut press")
    val bounds = if (caption == null) Modifier.size(side) else Modifier.heightIn(min = side)
    Row(bounds.graphicsLayer {
        scaleX = scale
        scaleY = scale
        alpha = if (enabled) 1f else .4f
    }.clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .06f))
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = action)
        .semantics { contentDescription = label }
        .padding(horizontal = if (caption == null) 0.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurface)
        if (caption != null) Text(caption, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}
