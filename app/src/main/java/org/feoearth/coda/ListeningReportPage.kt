// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch

// Nunito Black, tabular digits only. See assets/licenses/Nunito-OFL.txt.
internal val reportDigits = FontFamily(Font(R.font.report_digits, FontWeight.Black))

private data class ReportShare(val report: ListeningReport, val artwork: ReportArtwork)

@Composable
internal fun ListeningReportPage(model: CodaModel, bottom: Dp, back: () -> Unit) {
    val journal = CodaApplication.instance.listening
    val visible = LocalPhoneTabVisible.current
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    val active = visible && resumed && !LocalPlayerCoversHome.current
    val revision by journal.revision.collectAsStateWhile(active)
    var period by rememberSaveable { mutableStateOf(ReportPeriod.Month) }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    var device by rememberSaveable { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val range = remember(period, offset, revision, active, retry) { period.range(offset) }
    val generation = journal.generation
    val display = rememberListeningReport(range, device, revision, generation, active, retry,
        onDevice = { device = it }) { journal.read(range, device = device) }
    val report = display.report
    val coverUrl = report?.songs?.firstOrNull()?.item?.artwork
    val artwork = rememberReportArtwork(coverUrl)
    var share by remember(generation) { mutableStateOf<ReportShare?>(null) }
    val presentShare: (() -> Unit)? = if (display.current && report != null && !report.isEmpty) {
        { share = ReportShare(report, artwork.forSharing(coverUrl)) }
    } else null
    val toast = rememberCodaToast()
    val clearFailed = stringResource(R.string.lr_clear_failed)
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (visible && confirm) LiquidGlassAlertDialog({ confirm = false }, stringResource(R.string.lr_clear_title),
        stringResource(R.string.lr_clear_detail), listOf(
            LiquidDialogAction(stringResource(android.R.string.cancel), LiquidDialogActionRole.Cancel) { confirm = false },
            LiquidDialogAction(stringResource(R.string.lr_clear), LiquidDialogActionRole.Destructive) {
                confirm = false
                scope.launch {
                    runRequest { journal.clear() }.onSuccess { offset = 0; device = null }.onFailure { toast(clearFailed) }
                }
            }))
    if (visible) share?.let { ListeningReportShareCard(it.report, it.report.range.label, it.artwork) { share = null } }
    Column(Modifier.widthIn(max = 820.dp).fillMaxSize()) {
        CatalogBackBar(stringResource(R.string.lr_library), back = back)
        val list = rememberLazyListState()
        LazyColumn(Modifier.tvListNavigation(list), state = list, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = bottom + 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            item("period") {
                ReportHeader(range, offset, display, visible, presentShare, { retry++ }, { confirm = true },
                    { period = it; offset = 0 }, { offset = it }, { device = it })
            }
            if (report?.writeFailed == true) item("storage") { MutedText(stringResource(R.string.lr_storage)) }
            if (report == null) item("loading") {
                Box(Modifier.fillMaxWidth().heightIn(min = 320.dp), contentAlignment = Alignment.Center) {
                    FeedStatus(display.showProgress, display.failed, "") { retry++ }
                }
            } else if (report.isEmpty) item("empty") {
                Column(Modifier.fillMaxWidth().heightIn(min = 320.dp), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(PlayerIcons.PlayRanking, null, Modifier.size(42.dp))
                    Text(stringResource(R.string.lr_empty), Modifier.padding(vertical = 12.dp), fontWeight = FontWeight.Bold)
                    MutedText(stringResource(R.string.lr_empty_detail))
                }
            } else {
                item("hero") { ReportHero(report, artwork, presentShare) }
                item("trend") { ListeningTrendCard(report) }
                item("hours") { ListeningHoursCard(report) }
                item("songs") { TopSongs(report, model) }
                if (report.artists.isNotEmpty()) item("artists") { TopArtists(report, model) }
                if (report.providers.size > 1) item("platforms") { PlatformShares(report) }
                item("privacy") {
                    Text(stringResource(R.string.lr_privacy), Modifier.fillMaxWidth().padding(top = 8.dp),
                        fontSize = 12.sp, lineHeight = 17.sp, textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ReportHeader(range: ReportRange, offset: Int, display: ReportPresentation, visible: Boolean,
    share: (() -> Unit)?, retry: () -> Unit, clear: () -> Unit, select: (ReportPeriod) -> Unit,
    step: (Int) -> Unit, choose: (String?) -> Unit) {
    val report = display.report
    val menu = rememberCodaMenuState()
    val more = stringResource(R.string.lr_more)
    Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.lr_title), Modifier.semantics { heading() }, fontSize = 34.sp,
                    lineHeight = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1).sp)
                val peer = report?.peers?.firstOrNull { it.id == report.device }
                val subtitle = when {
                    peer != null -> peer.name
                    report?.includesOtherDevices == true -> stringResource(R.string.lr_devices, report.peers.size + 1)
                    else -> stringResource(R.string.lr_device)
                }
                val canRetry = display.failed && display.current
                Text(if (canRetry) stringResource(R.string.nav_failed_retry) else subtitle,
                    if (canRetry) Modifier.tvControlOutline().clickable(role = Role.Button, onClick = retry) else Modifier,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    color = if (canRetry) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 15.sp)
            }
            if (display.showProgress && report != null) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(19.dp), strokeWidth = 2.dp)
                }
            } else ReportGlassButton(PlayerIcons.Share, stringResource(R.string.lr_share), share != null) { share?.invoke() }
            Box {
                ReportGlassButton(PlayerIcons.More, more, true) { menu.open() }
                CodaMenu(menu, more, anchorVisible = visible) {
                    if (report != null && report.peers.isNotEmpty()) {
                        CodaMenuItem(stringResource(R.string.lr_all_devices), selected = report.device == null) {
                            menu.dismiss()
                            choose(null)
                        }
                        CodaMenuItem(stringResource(R.string.lr_this_device), selected = report.device == ReportDevice.LOCAL) {
                            menu.dismiss()
                            choose(ReportDevice.LOCAL)
                        }
                        val counts = remember(report.peers) { report.peers.groupingBy { it.name }.eachCount() }
                        for (peer in report.peers) {
                            val detail = listOfNotNull(
                                peer.kind.takeUnless { it == "other" }?.let { if (it == "mac") "Mac" else it },
                                peer.id.take(8).takeIf { counts[peer.name] != 1 },
                            ).joinToString(" · ")
                            CodaMenuItem(peer.name, selected = report.device == peer.id, subtitle = detail) {
                                menu.dismiss()
                                choose(peer.id)
                            }
                        }
                        CodaMenuDivider()
                    }
                    CodaMenuItem(stringResource(R.string.lr_clear_history), Icons.Default.Delete,
                        enabled = report?.hasHistory == true,
                        destructive = true) { menu.dismiss(); clear() }
                }
            }
        }
        CodaSegmentedControl(ReportPeriod.entries.map { it.title }, range.period.ordinal,
            stringResource(R.string.lr_period), Modifier.widthIn(max = 420.dp)) { select(ReportPeriod.entries[it]) }
        if (range.period != ReportPeriod.All) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PeriodStep(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.lr_previous),
                        display.current && report?.earlier == true) { step(offset + 1) }
                    Crossfade(range.label, Modifier.weight(1f, fill = false),
                        animationSpec = CodaMotion.fade(), label = "Report period") {
                        Text(it, Modifier.widthIn(min = 120.dp), fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
                    }
                    PeriodStep(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.lr_next),
                        offset > 0) { step((offset - 1).coerceAtLeast(0)) }
                }
                if (offset > 0) Text(stringResource(R.string.lr_now),
                    Modifier.clip(CircleShape).tvControlOutline(CircleShape).clickable(role = Role.Button) { step(0) }.padding(vertical = 6.dp),
                    fontSize = 15.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun ReportGlassButton(icon: ImageVector, label: String, enabled: Boolean, click: () -> Unit) {
    CompatibleGlassSurface(Modifier.size(40.dp).alpha(if (enabled) 1f else .4f)
        .clip(CircleShape).tvControlOutline(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = click),
        scene = inlineGlassScene, interactive = enabled) {
        Icon(icon, label, Modifier.align(Alignment.Center).size(21.dp))
    }
}

@Composable
private fun PeriodStep(icon: ImageVector, label: String, enabled: Boolean, click: () -> Unit) {
    Icon(icon, label, Modifier.size(32.dp).alpha(if (enabled) 1f else .35f).clip(CircleShape)
        .background(MaterialTheme.colorScheme.onSurface.copy(.07f))
        .tvControlOutline().clickable(enabled = enabled, role = Role.Button, onClick = click).padding(5.dp))
}

@Composable
private fun ReportHero(report: ListeningReport, artwork: ReportArtwork, share: (() -> Unit)?) {
    val shape = RoundedCornerShape(28.dp)
    val white = Color.White
    val shadow = artwork.palette.primary.copy(alpha = .35f)
    Box(Modifier.fillMaxWidth().shadow(18.dp, shape, spotColor = shadow, ambientColor = shadow).clip(shape)) {
        // Fade in over an opaque previous cover. Two simultaneous alpha fades would
        // expose the page underneath and briefly wash out the white labels.
        val fade = CodaMotion.fade<Float>()
        AnimatedContent(artwork, Modifier.matchParentSize(), transitionSpec = {
            (fadeIn(fade) togetherWith ExitTransition.KeepUntilTransitionsFinished).using(null)
        }, label = "Report cover") {
            Canvas(Modifier.fillMaxSize()) {
                drawContext.canvas.nativeCanvas.drawReportGradient(size.width, size.height, it.palette, it.cover)
            }
        }
        CompositionLocalProvider(LocalContentColor provides white) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(report.range.label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = white.copy(.75f))
                        Text(stringResource(R.string.lr_total), fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            color = white.copy(.9f))
                    }
                    if (report.listenerType.isNotEmpty()) Row(Modifier.background(white.copy(.18f), CircleShape)
                        .heightIn(min = 26.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(ReportIcons.Sparkles, null, Modifier.size(14.dp))
                        Text(report.listenerType, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ReportNumber(report.totalMs.reportMinutes, Modifier.weight(1f, fill = false).alignByBaseline(), large = true)
                    Text(stringResource(R.string.lr_minutes), Modifier.alignByBaseline(), fontSize = 20.sp,
                        color = white.copy(.85f), fontWeight = FontWeight.SemiBold)
                }
                report.dailyMinutes?.let {
                    Text(stringResource(R.string.lr_average, report.totalMs.reportDuration(), it),
                        color = white.copy(.8f), fontSize = 15.sp, lineHeight = 20.sp)
                }
                Row(Modifier.fillMaxWidth().background(white.copy(.12f), RoundedCornerShape(16.dp)).padding(vertical = 12.dp)) {
                    ReportStat(report.plays, stringResource(R.string.lr_plays))
                    ReportStat(report.songs.size, stringResource(R.string.lr_songs))
                    ReportStat(report.artists.size, stringResource(R.string.lr_artists))
                    ReportStat(report.activeDays, stringResource(R.string.lr_days))
                }
                if (report.longestStreak > 1) Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(ReportIcons.Flame, null, Modifier.size(16.dp))
                    Text(stringResource(R.string.lr_streak, report.longestStreak), fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold, color = white.copy(.9f))
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(CircleShape).background(white)
                    .tvControlOutline().clickable(enabled = share != null, role = Role.Button) { share?.invoke() }, verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                    Icon(PlayerIcons.Share, null, Modifier.size(18.dp), tint = artwork.palette.secondary)
                    Text(stringResource(R.string.lr_generate), color = artwork.palette.secondary, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun RowScope.ReportStat(count: Int, title: String) {
    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ReportNumber(count.toLong(), Modifier)
        Text(title, fontSize = 12.sp, lineHeight = 16.sp, color = Color.White.copy(.75f))
    }
}

@Composable
private fun ReportNumber(number: Long, modifier: Modifier, large: Boolean = false) {
    val reduced = LocalReducedMotion.current
    val value = if (reduced || number > Int.MAX_VALUE) number.toString() else {
        val animated by animateIntAsState(number.toInt(), tween(260), label = "Listening count")
        animated.toString()
    }
    BasicText(value, modifier, maxLines = 1,
        style = TextStyle(color = Color.White, fontFamily = reportDigits, fontFeatureSettings = "tnum",
            fontWeight = if (large) FontWeight.Black else FontWeight.Bold),
        autoSize = if (large) TextAutoSize.StepBased(36.sp, 64.sp, 2.sp) else TextAutoSize.StepBased(14.sp, 20.sp))
}

@Composable
internal fun ReportCard(title: String, padding: Dp = 16.dp, action: @Composable () -> Unit = {},
    body: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).semantics { heading() }, fontSize = 22.sp,
                lineHeight = 28.sp, fontWeight = FontWeight.SemiBold)
            action()
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(.05f)).padding(padding),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = body)
    }
}
