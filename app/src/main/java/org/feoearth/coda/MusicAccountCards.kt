// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun MusicAccountCards(
    model: CodaModel, reorder: Boolean = false, inset: androidx.compose.ui.unit.Dp = 16.dp,
    login: (MusicProvider) -> Unit, remove: (SavedMusicAccount) -> Unit,
) {
    val accounts = model.musicAccounts
    var revoke by remember(accounts.saved) { mutableStateOf<SavedMusicAccount?>(null) }
    revoke?.let { account ->
        LiquidGlassAlertDialog(
            onDismissRequest = { revoke = null },
            title = "撤销平台登录？",
            message = "将请求${account.provider.label}撤销「${account.nickname}」的登录授权。再次使用该账号需要重新登录。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { revoke = null },
                LiquidDialogAction("撤销登录", LiquidDialogActionRole.Destructive, enabled = !accounts.busy) {
                    revoke = null
                    accounts.revoke(account)
                },
            ),
        )
    }
    val animate = LocalGlassMetricsVisible.current && (accounts.enabledAccounts.isNotEmpty() ||
        accounts.directory.order.any(accounts.directory::guestEnabled))
    val clock = rememberAccountCardFlow(animate)
    val recordsByProvider = remember(accounts.saved) { accounts.saved.groupBy { it.provider } }
    PriorityColumn(accounts.directory.order, reorder && !accounts.busy, accounts::move,
        Modifier.padding(horizontal = inset), gap = 10.dp) { _, provider ->
        val records = recordsByProvider[provider].orEmpty()
        val entries: List<SavedMusicAccount?> = records.ifEmpty { listOf(null) }
        for (account in entries) key(provider, account?.id) {
            val enabled = account?.let(accounts.directory::enabled) ?: accounts.directory.guestEnabled(provider)
            val menu = rememberCodaMenuState()
            val toggle = {
                if (account == null) accounts.guest(provider)
                else model.switchMusicAccount(provider, account.id, toggle = true)
            }
            val tv = LocalTvEnvironment.current.active
            val interaction = remember { MutableInteractionSource() }
            val down by interaction.collectIsPressedAsState()
            val focused by interaction.collectIsFocusedAsState()
            val reduced = LocalReducedMotion.current
            val press by animateFloatAsState(
                targetValue = when {
                    down && !reduced -> .98f
                    tv && focused && !reduced -> 1.025f
                    else -> 1f
                },
                animationSpec = if (reduced) snap() else spring(.78f, 480f),
                label = "Account card press",
            )
            Box {
                val shape = ContinuousArtworkShape(16.dp)
                val focusRing = if (tv && focused) {
                    Modifier.border(2.4.dp, Color.White.copy(alpha = .95f), shape)
                } else {
                    Modifier.border(0.5.dp, Color.White.copy(alpha = .12f), shape)
                }
                val menuKey = if (tv && !accounts.busy && !reorder) {
                    Modifier.onPreviewKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown && ev.key.nativeKeyCode == android.view.KeyEvent.KEYCODE_MENU) {
                            menu.open()
                            true
                        } else false
                    }
                } else Modifier
                Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).graphicsLayer {
                    scaleX = press
                    scaleY = press
                    alpha = if (down && !reorder) .85f else 1f
                }.clip(shape)
                    .accountCardBackground(provider, enabled, clock)
                    .then(focusRing)
                    .then(menuKey)
                    .combinedClickable(interactionSource = interaction, indication = null, enabled = !accounts.busy && !reorder,
                        role = Role.Switch, onClick = toggle, onLongClick = { menu.open() })
                    .semantics { stateDescription = if (enabled) "已启用" else "已关闭" }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (account == null) {
                        Box(Modifier.size(40.dp).background(Color.White.copy(alpha = .15f), CircleShape),
                            contentAlignment = Alignment.Center) {
                            Canvas(Modifier.matchParentSize()) {
                                val stroke = 1.5.dp.toPx()
                                drawCircle(Color.White.copy(alpha = .6f), radius = size.minDimension / 2f - stroke / 2f,
                                    style = Stroke(stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))))
                            }
                            Icon(Icons.Default.Person, null, Modifier.size(20.dp), Color.White.copy(alpha = .85f))
                        }
                    } else AccountAvatar(account, Modifier.size(40.dp).border(1.5.dp, Color.White.copy(alpha = .9f), CircleShape))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(PlatformMarks[provider], null, Modifier.size(16.dp), tint = Color.White)
                            Text(provider.label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        AccountCardDetail(accounts, account)
                    }
                    if (reorder) {
                        Icon(Icons.Default.Menu, "拖动调整${provider.label}显示顺序", Modifier.size(22.dp), tint = Color.White)
                    } else {
                        Box(Modifier.size(22.dp)
                            .background(if (enabled) Color.White else Color.Black.copy(alpha = .2f), CircleShape),
                            contentAlignment = Alignment.Center) {
                            Icon(if (enabled) Icons.Default.Check else CodaNavigationIcons.Minus, null,
                                Modifier.size(12.dp), if (enabled) CodaRed else Color.White)
                        }
                    }
                }
                CodaMenu(menu, provider.label) {
                    if (!reorder) CodaMenuItem(if (enabled) "关闭" else "启用") { menu.dismiss(); toggle() }
                    if (!reorder && account == null && MusicPlatformCapabilities.supports(provider, PlatformCapability.Login)) CodaMenuItem("登录${provider.label}") { menu.dismiss(); login(provider) }
                    val index = accounts.directory.order.indexOf(provider)
                    if (index > 0) CodaMenuItem("上移平台") { menu.dismiss(); accounts.move(provider, -1) }
                    if (index < accounts.directory.order.lastIndex) CodaMenuItem("下移平台") { menu.dismiss(); accounts.move(provider, 1) }
                    if (!reorder && account != null && PluginHub.canRevoke(provider, account.id))
                        CodaMenuItem("撤销平台登录", destructive = true) { menu.dismiss(); revoke = account }
                    if (!reorder && account != null) CodaMenuItem("移除账号") { menu.dismiss(); remove(account) }
                }
            }
        }
    }
}

@Composable
private fun AccountCardDetail(accounts: MusicAccounts, account: SavedMusicAccount?) {
    val status = account?.let { accounts.statuses[it.provider to it.id] }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        if (account != null) {
            val dot = when (status?.validity) {
                AccountValidity.Valid -> Color(0xFF34C759)
                AccountValidity.Expired -> Color(0xFFFF453A)
                else -> Color(0xFFAEAEB2)
            }
            Box(Modifier.size(10.dp).background(Color.White, CircleShape).padding(2.dp).background(dot, CircleShape))
        }
        val detail = if (account == null) "未登录" else listOfNotNull(account.nickname,
            status?.membership, status?.validity?.takeIf { it == AccountValidity.Expired }?.title).joinToString(" · ")
        Text(detail, color = Color.White.copy(alpha = .95f), fontSize = 12.sp, maxLines = 2,
            overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun MusicAccountSwitcher(
    model: CodaModel,
    onSettings: (SettingsPage) -> Unit,
    dismiss: () -> Unit,
) {
    val accounts = model.musicAccounts
    val saved = accounts.saved
    LaunchedEffect(model, saved.accountKeys()) { accounts.refreshStatuses(saved) }
    var adding by remember { mutableStateOf<MusicProvider?>(null) }
    var removing by remember { mutableStateOf<SavedMusicAccount?>(null) }
    val editing = rememberPlatformReorder(accounts.directory)
    val reordering = editing?.value == true
    GlassPlaylistWindow("账号与平台", dismiss, actions = { close ->
        PlatformReorderButton(editing, done = "完成排序")
        TextButton(onClick = { onSettings(SettingsPage.Overview) }) { Text("账号设置") }
        TextButton(onClick = close) { Text("完成") }
    }) {
        AccountScrollColumn(420.dp, 10.dp) {
            MusicAccountCards(model, reorder = reordering, login = { adding = it }, remove = { removing = it })
            if (reordering) {
                Text(
                    "拖动调整平台显示顺序。同一平台的账号一起移动，排序不影响播放选源。",
                    Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            PlatformLoginAction("登录新账号", accounts.directory.loginTarget(saved), accounts.busy,
                login = { adding = it }, addPlugin = { onSettings(SettingsPage.Plugins) })
        }
    }
    adding?.let { provider ->
        AccountSignInDialog(model, provider, addOnly = true) {
            model.cancelAccountSignIn(provider, adding = true)
            adding = null
        }
    }
    removing?.let { item ->
        RemoveMusicAccountPrompt(item, dismiss = { removing = null }) {
            model.removeSavedMusicAccount(item)
            removing = null
        }
    }
}

@Composable
internal fun RemoveMusicAccountPrompt(item: SavedMusicAccount, dismiss: () -> Unit, confirm: () -> Unit) {
    LiquidGlassAlertDialog(
        onDismissRequest = dismiss,
        title = "移除${item.nickname}？",
        message = "将清除这台设备上保存的${item.provider.label}登录数据。",
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = dismiss),
            LiquidDialogAction("移除", LiquidDialogActionRole.Destructive, onClick = confirm),
        ),
    )
}
