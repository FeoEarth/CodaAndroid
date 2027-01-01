// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda's SongCommentsColumn.swift.
package org.feoearth.coda

import android.os.Build
import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

private val CommentTitle = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
private val CommentBody = TextStyle(fontSize = 17.sp, lineHeight = 22.sp)
private val CommentSecondary = TextStyle(fontSize = 15.sp, lineHeight = 20.sp)
private val CommentCaption = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
private val ReplyButton = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)

@Composable
internal fun SongCommentsColumn(model: CodaModel, track: Track?, active: Boolean) {
    if (track?.playbackProvider == null) {
        CenterMessage { Text("本地歌曲没有平台评论") }
        return
    }
    val store = model.commentsStore(track)
    val providers = store.providers
    if (providers.isEmpty()) {
        CenterMessage { Text("当前来源未提供评论") }
        return
    }
    val platformScroll = rememberScrollState()
    val provider = store.provider
    var login by remember(provider, active) { mutableStateOf(false) }
    if (login && active) AccountSignInDialog(model, provider) { login = false }
    key(store) {
        val access = remember(store, store.session.accountId, store.needsLogin, provider) {
            CommentAccess(
                loggedIn = store.session.accountId != null,
                supportsLogin = MusicPlatformCapabilities.supports(provider, PlatformCapability.Login),
                requiresLogin = store.needsLogin,
            )
        }
        SongCommentsContent(store, providers, platformScroll, access, { login = true }, active)
    }
}

internal data class CommentAccess(val loggedIn: Boolean, val supportsLogin: Boolean, val requiresLogin: Boolean) {
    val loginRequired get() = requiresLogin && !loggedIn
    val canParticipate get() = loggedIn || supportsLogin
}

internal enum class CommentPlatformState(val opacity: Float, val description: String) {
    Selected(1f, "已选中"), Missing(.2f, "暂无此歌曲"), Available(.5f, "");

    fun enabled(active: Boolean, submitting: Boolean) = active && !submitting && this != Missing

    companion object {
        fun of(selected: Boolean, missing: Boolean) = when {
            selected -> Selected
            missing -> Missing
            else -> Available
        }
    }
}

@Composable
private fun CommentPlatformBar(
    store: SongCommentsStore, providers: List<MusicProvider>, scroll: ScrollState, active: Boolean, onSelect: (MusicProvider) -> Unit,
) {
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll, enabled = active)
        .selectableGroup().testTag("commentPlatformBar").semantics { contentDescription = "评论平台" },
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        providers.forEach { provider ->
            key(provider) {
                val selected = provider == store.provider
                val state = CommentPlatformState.of(selected, store.isMissing(provider))
                val label = provider.label
                Box(Modifier.size(36.dp).clip(CircleShape)
                    .background(Color.White.copy(alpha = if (selected) .18f else 0f))
                    .tvControlOutline(CircleShape).selectable(selected, state.enabled(active, store.isSubmitting), role = Role.Tab) { onSelect(provider) }
                    .semantics {
                        contentDescription = label
                        if (state.description.isNotEmpty()) stateDescription = state.description
                    }, contentAlignment = Alignment.Center) {
                    Icon(PlatformMarks[provider], null, Modifier.size(18.dp).alpha(state.opacity), tint = Color.White)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SongCommentsContent(
    store: SongCommentsStore, providers: List<MusicProvider>, platformScroll: ScrollState,
    access: CommentAccess, onLogin: () -> Unit, active: Boolean,
) {
    val showComposer = store.supportsPost && access.canParticipate && !store.isUnavailable
    val density = LocalDensity.current
    val focus = LocalFocusManager.current
    val tv = LocalTvEnvironment.current.active
    val keyboard = LocalSoftwareKeyboardController.current
    val editor = remember { FocusRequester() }
    val postToast = rememberCodaToast()
    val list = rememberLazyListState()
    var editorFocused by remember { mutableStateOf(false) }
    var replyFocusPending by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SongComment?>(null) }
    var lastSent by remember { mutableIntStateOf(store.sent) }
    val ime = WindowInsets.ime
    val imeStart = WindowInsets.imeAnimationSource
    val navigation = WindowInsets.navigationBars
    val dockedKeyboard by remember(ime, imeStart, navigation, density) {
        derivedStateOf {
            maxOf(ime.getBottom(density), imeStart.getBottom(density)) > navigation.getBottom(density)
        }
    }
    val draggingKeyboard = active && editorFocused && dockedKeyboard && Build.VERSION.SDK_INT >= 30
    val overlayOpen = codaOverlayIsOpen()

    BackHandler(active && editorFocused && dockedKeyboard) {
        keyboard?.hide()
        if (!tv) focus.clearFocus()
    }
    LaunchedEffect(store, active) {
        if (active) store.open()
        else {
            if (editorFocused) {
                focus.clearFocus()
                keyboard?.hide()
            }
            replyFocusPending = false
            deleting = null
        }
    }
    LaunchedEffect(store, list, active) {
        if (!active) return@LaunchedEffect
        snapshotFlow { store.hasPendingRefresh && !list.isScrollInProgress && !list.canScrollBackward }
            .collect { ready -> if (ready && store.applyRefresh()) list.requestScrollToItem(0) }
    }
    LaunchedEffect(replyFocusPending, overlayOpen, active) {
        if (replyFocusPending && active && !overlayOpen) {
            editor.requestFocus()
            keyboard?.show()
            replyFocusPending = false
        }
    }
    LaunchedEffect(store.sent, active) {
        if (store.sent != lastSent) {
            lastSent = store.sent
            if (active) {
                if (!tv) focus.clearFocus()
                keyboard?.hide()
                list.requestScrollToItem(0)
                postToast("评论已发送")
            }
        }
    }
    if (Build.VERSION.SDK_INT < 30) LaunchedEffect(list, active, editorFocused, dockedKeyboard) {
        if (active && editorFocused && dockedKeyboard) list.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) keyboard?.hide()
        }
    }

    val reply: (SongComment) -> Unit = { comment ->
        if (!store.canWrite) onLogin()
        else if (!store.isSubmitting) {
            store.reply(comment)
            replyFocusPending = true
        }
    }
    if (active) {
        val pendingDeletion = deleting
        if (pendingDeletion != null) {
            LiquidGlassAlertDialog(
                onDismissRequest = { deleting = null },
                title = "删除这条评论？",
                actions = listOf(
                    LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { deleting = null },
                    LiquidDialogAction("删除评论", LiquidDialogActionRole.Destructive) {
                        deleting = null
                        store.delete(pendingDeletion)
                    },
                ),
            )
        } else store.actionError?.let { message ->
            LiquidGlassAlertDialog(
                onDismissRequest = store::dismissActionError,
                title = "评论操作失败",
                message = message,
                actions = listOf(
                    LiquidDialogAction("好", LiquidDialogActionRole.Primary, onClick = store::dismissActionError),
                ),
            )
        }
    }

    Box(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().avoidImeOverlap(active && showComposer, 12.dp)) {
            val compactComposer = dockedKeyboard && maxHeight < 240.dp
            val showHeader = !dockedKeyboard || maxHeight >= 180.dp
            // Size the composer first. The header and list share the space above it.
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f).fillMaxWidth().clipToBounds(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (showHeader) {
                        CommentsHeader(store, active = active && !access.loginRequired) { option ->
                            if (store.select(option)) list.requestScrollToItem(0)
                        }
                    }
                    if (providers.size > 1) {
                        CommentPlatformBar(store, providers, platformScroll, active) { target ->
                            if (store.select(target) && editorFocused) {
                                if (!tv) focus.clearFocus()
                                keyboard?.hide()
                            }
                        }
                    }
                    CommentsList(store, list, Modifier.weight(1f).fillMaxWidth(), access, active,
                        refreshEnabled = !dockedKeyboard && !store.isUnavailable && !access.loginRequired,
                        draggingKeyboard = draggingKeyboard, onLogin, reply) { deleting = it }
                }
                if (showComposer) CommentComposer(store, editor, { editorFocused = it }, compactComposer, active, onLogin)
            }
        }
    }
}

@Composable
private fun CommentsHeader(store: SongCommentsStore, active: Boolean, onSort: (SongCommentSort) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val titleWidth = with(LocalDensity.current) { (22.sp * 4).toDp() }
        val sortWidth = (maxWidth - titleWidth - 16.dp).coerceIn(0.dp, 164.dp)
        if (sortWidth < 88.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("歌曲评论", style = CommentTitle, color = Color.White)
                CommentOrder(store, Modifier.widthIn(max = 164.dp).fillMaxWidth(), active, onSort)
            }
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("歌曲评论", Modifier.weight(1f), style = CommentTitle, color = Color.White,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            CommentOrder(store, Modifier.width(sortWidth), active, onSort)
        }
    }
}

@Composable
private fun CommentOrder(store: SongCommentsStore, modifier: Modifier, active: Boolean, onSort: (SongCommentSort) -> Unit) {
    val enabled = active && !store.isSubmitting && !store.isUnavailable
    BoxWithConstraints(modifier.height(32.dp).clip(RoundedCornerShape(8.dp))
        .background(Color.White.copy(alpha = .12f)).padding(2.dp)
        .selectableGroup().semantics { contentDescription = "评论排序" }) {
        val half = maxWidth / 2
        val offset by animateDpAsState(if (store.sort == SongCommentSort.Hot) 0.dp else half,
            tween(160), label = "Comment sort")
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(offset.roundToPx(), 0) }.width(half).fillMaxHeight()
            .background(Color.White.copy(alpha = .22f), RoundedCornerShape(6.dp)))
        Row(Modifier.fillMaxSize()) {
            SongCommentSort.entries.forEach { option ->
                val selected = store.sort == option
                Box(Modifier.weight(1f).fillMaxHeight().tvControlOutline().selectable(selected, enabled, role = Role.Tab) {
                    onSort(option)
                }, contentAlignment = Alignment.Center) {
                    Text(option.title, maxLines = 1, style = CommentCaption.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
                        color = Color.White.copy(alpha = if (!enabled) .50f else if (selected) 1f else .78f))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CommentsList(
    store: SongCommentsStore, list: LazyListState, modifier: Modifier, access: CommentAccess, active: Boolean,
    refreshEnabled: Boolean, draggingKeyboard: Boolean,
    onLogin: () -> Unit, onReply: (SongComment) -> Unit, onDelete: (SongComment) -> Unit,
) {
    val canReply = store.supportsPost && access.canParticipate
    val canLike = store.supportsLike && access.canParticipate
    val refresh = rememberPullToRefreshState()
    val locale = androidx.core.os.ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: java.util.Locale.getDefault()
    val dateFormat = remember(locale) { DateFormat.getDateInstance(DateFormat.MEDIUM, locale) }
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    Box(modifier.pullToRefresh(isRefreshing = store.isRefreshing, state = refresh, enabled = active && refreshEnabled,
        onRefresh = { store.reload(pull = true) })) {
        val keyboardScroll = if (draggingKeyboard) Modifier.imeNestedScroll() else Modifier
        LazyColumn(Modifier.fillMaxSize().then(keyboardScroll).tvListNavigation(list), state = list, userScrollEnabled = active, overscrollEffect = null,
            contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            if (store.comments.isEmpty()) item(key = "comments-status") {
                Column(Modifier.fillMaxWidth().heightIn(min = 140.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
                    val error = store.errorMessage
                    when {
                        store.isLoading -> CommentProgress()
                        error != null -> {
                            val message = if (access.loginRequired && !access.supportsLogin)
                                "查看评论需要账号，当前来源未提供登录方式" else error
                            Text(message, style = CommentBody, textAlign = TextAlign.Center, color = Color.White.copy(alpha = .65f))
                            if (!store.isUnavailable) {
                                Box(Modifier.clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = .1f))) {
                                    CommentAction("重新加载", active, onClick = { store.reload() })
                                }
                                if (access.loginRequired && access.supportsLogin) {
                                    CommentAction("登录${store.provider.label}", active, onClick = onLogin)
                                }
                            }
                        }
                        else -> Text("还没有评论，来说说你的感受吧", style = CommentBody, color = Color.White.copy(alpha = .60f),
                            textAlign = TextAlign.Center)
                    }
                }
            }
            store.refreshError?.let { error ->
                item(key = "comments-refresh-error") {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(error, style = CommentCaption, color = Color.White.copy(alpha = .60f), textAlign = TextAlign.Center)
                        CommentAction("重新刷新", active, onClick = { store.reload(pull = true) })
                    }
                }
            }
            items(store.comments, key = { "comment:${it.id}" }, contentType = { "comment" }) { comment ->
                val busy = comment.id in store.busyCommentIDs
                val like = { if (store.canWrite) store.toggleLike(comment) else onLogin() }
                CommentRow(comment, dateFormat, numbers, active, store.canDelete(comment), busy,
                    canLike = canLike, canReply = canReply, submitting = store.isSubmitting,
                    onLike = like, onReply = { onReply(comment) }, onDelete = { onDelete(comment) })
            }
            if (store.hasMore) item(key = "comments-next-page") {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val error = store.loadMoreError
                    if (error != null) Text(error, style = CommentCaption, color = Color.White.copy(alpha = .60f),
                        textAlign = TextAlign.Center)
                    if (store.isLoadingMore) {
                        Box(Modifier.fillMaxWidth().heightIn(min = 44.dp), contentAlignment = Alignment.Center) { CommentProgress() }
                    } else CommentAction(if (error == null) "加载更多" else "重试", active && !store.isLoading,
                        Modifier.fillMaxWidth(), onClick = store::loadMore)
                }
            }
        }
        PullToRefreshDefaults.Indicator(state = refresh, isRefreshing = store.isRefreshing,
            modifier = Modifier.align(Alignment.TopCenter), color = Color.White, containerColor = Color(0xFF29292D))
    }
}

@Composable
private fun CommentRow(
    comment: SongComment, dateFormat: DateFormat, numbers: NumberFormat, interactive: Boolean, own: Boolean, busy: Boolean,
    canLike: Boolean, canReply: Boolean, submitting: Boolean, onLike: () -> Unit, onReply: () -> Unit, onDelete: () -> Unit,
) {

    val tv = LocalTvEnvironment.current.active
    var rowFocused by remember { mutableStateOf(false) }
    val hasMenu = interactive && (canReply || own)
    val showingMenu = rememberCodaMenuState(hasMenu)
    val openMenu = if (hasMenu) Modifier.pointerInput(comment.id, showingMenu) {
        detectTapGestures(onLongPress = { showingMenu.open() })
    }.semantics {
        onLongClick(label = "评论操作") {
            showingMenu.open()
            true
        }
    } else Modifier
    val tvRowMod = if (tv) {
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .then(if (rowFocused) Modifier.border(1.5.dp, Color.White.copy(alpha = 0.65f), RoundedCornerShape(12.dp)) else Modifier)
            .onFocusChanged { rowFocused = it.isFocused }
            .onPreviewKeyEvent { event ->
                if (hasMenu && event.type == KeyEventType.KeyDown &&
                    event.key.nativeKeyCode == AndroidKeyEvent.KEYCODE_MENU &&
                    event.nativeKeyEvent.repeatCount == 0
                ) {
                    showingMenu.open()
                    true
                } else false
            }
            .focusable(interactive)
            .padding(horizontal = 8.dp, vertical = 6.dp)
    } else Modifier
    Box(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().then(tvRowMod).then(openMenu), verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CommentAvatar(comment.user.avatarUrl)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(comment.user.nickname, style = CommentSecondary.copy(fontWeight = FontWeight.SemiBold),
                            color = Color.White.copy(alpha = .70f))
                        comment.time?.let { time ->
                            val date = remember(time, dateFormat) { dateFormat.format(Date(time)) }
                            Text(date, style = CommentCaption, color = Color.White.copy(alpha = .40f))
                        }
                    }
                    val count = remember(comment.likedCount, numbers) { numbers.format(comment.likedCount) }
                    val alpha = if (busy) .35f else if (comment.liked) 1f else .50f
                    val tint = Color.White.copy(alpha = alpha)
                    val action = if (comment.liked) "取消点赞" else "点赞评论"
                    Row(Modifier.sizeIn(minWidth = 44.dp, minHeight = 34.dp).clip(RoundedCornerShape(8.dp))
                        .tvControlOutline().clickable(enabled = interactive && canLike && !busy, role = Role.Button, onClickLabel = action, onClick = onLike),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                        Text(count, style = CommentCaption, color = tint)
                        Icon(if (comment.liked) PlayerIcons.CommentLiked else PlayerIcons.CommentLike, null, Modifier.size(14.dp), tint = tint)
                    }
                }
                SelectionContainer {
                    Text(comment.content, style = CommentBody, color = Color.White.copy(alpha = .90f))
                }
                for (quote in comment.beReplied) {
                    val author = quote.user?.nickname?.takeIf(String::isNotBlank)?.let { "@$it：" }.orEmpty()
                    Text(author + (quote.content ?: "原评论已删除"), Modifier.fillMaxWidth()
                        .background(Color.White.copy(alpha = .06f), RoundedCornerShape(8.dp)).padding(12.dp),
                        style = CommentSecondary, color = Color.White.copy(alpha = .55f))
                }
                if (canReply) Box(Modifier.tvControlOutline().clickable(enabled = interactive && !submitting, role = Role.Button, onClick = onReply)) {
                    Text("回复", style = ReplyButton, color = Color.White.copy(alpha = .50f))
                }
            }
        }
        if (hasMenu) CodaMenu(showingMenu, "评论操作", anchorVisible = hasMenu,
            alignment = Alignment.Start, preferAbove = true, width = 192.dp) {
            if (canReply) CodaMenuItem("回复", PlayerIcons.Comments, enabled = !submitting) {
                showingMenu.dismiss()
                onReply()
            }
            if (own) CodaMenuItem("删除评论", Icons.Default.Delete, enabled = !busy, destructive = true) {
                showingMenu.dismiss()
                onDelete()
            }
        }
    }
}

@Composable
private fun CommentAvatar(url: String?) {
    Box(Modifier.size(34.dp).clip(CircleShape).background(Color.White.copy(alpha = .09f)), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.Person, null, Modifier.size(20.dp), tint = Color.White.copy(alpha = .32f))
        if (url != null) AsyncImage(remember(url) { commentAvatarThumbnail(url) }, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun CommentComposer(
    store: SongCommentsStore, editor: FocusRequester, onFocus: (Boolean) -> Unit, compact: Boolean, active: Boolean, onLogin: () -> Unit,
) {
    if (!store.canWrite) {
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = .10f)).tvControlOutline().clickable(enabled = active, role = Role.Button, onClick = onLogin),
            contentAlignment = Alignment.Center) {
            Text("登录后参与评论", style = CommentBody.copy(fontWeight = FontWeight.Medium), color = Color.White)
        }
        return
    }
    val bridge = LocalTvRemoteInputBridge.current
    var editorFocused by remember { mutableStateOf(false) }
    val composerTargetId = remember(store) { "comment-composer:${System.identityHashCode(store)}" }
    val replyLabel = store.replyingTo?.let { "回复 @${it.user.nickname}" } ?: "发表歌曲评论"
    LaunchedEffect(editorFocused, active, store.draft, replyLabel, bridge) {
        if (bridge != null) {
            if (editorFocused && active) {
                bridge.focus(
                    TvInputTarget(
                        id = composerTargetId,
                        label = replyLabel,
                        value = store.draft,
                        submitLabel = if (store.replyingTo == null) "发送评论" else "发送回复",
                        isSecret = false,
                        onValue = store::edit,
                        onSubmit = {
                            store.edit(it)
                            if (it.isNotBlank() && !store.isSubmitting) store.send()
                        },
                    ),
                )
            } else {
                bridge.blur(composerTargetId)
            }
            CodaApplication.currentOrNull()?.tvConnect?.notifyInputFocusChanged()
        }
    }
    DisposableEffect(bridge, composerTargetId) {
        onDispose {
            bridge?.blur(composerTargetId)
            CodaApplication.currentOrNull()?.tvConnect?.notifyInputFocusChanged()
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp)) {
        store.replyingTo?.let { reply ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("回复 @${reply.user.nickname}", Modifier.weight(1f), style = CommentCaption,
                    color = Color.White.copy(alpha = .65f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Box(Modifier.size(if (compact) 24.dp else 32.dp).clip(CircleShape)
                    .tvControlOutline(CircleShape).clickable(enabled = active && !store.isSubmitting, role = Role.Button, onClick = store::cancelReply),
                    contentAlignment = Alignment.Center) {
                    Icon(PlayerIcons.CancelReply, "取消回复", Modifier.size(16.dp), tint = Color.White.copy(alpha = .60f))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val padding = if (compact) 8.dp else 12.dp
            BasicTextField(value = store.draft, onValueChange = store::edit,
                modifier = Modifier.weight(1f).background(Color.White.copy(alpha = .09f), RoundedCornerShape(12.dp))
                    .focusRequester(editor).tvControlOutline().tvFieldNavigation(compact || '\n' !in store.draft).onFocusChanged {
                        editorFocused = it.isFocused
                        onFocus(it.isFocused)
                    },
                enabled = active, readOnly = store.isSubmitting, minLines = 1, maxLines = if (compact) 1 else 4,
                textStyle = CommentBody.copy(color = Color.White.copy(alpha = .90f)), cursorBrush = SolidColor(Color.White),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                decorationBox = { field ->
                    Box(Modifier.fillMaxWidth().padding(padding)) {
                        if (store.draft.isEmpty()) Text("写下你的感受…", color = Color.White.copy(alpha = .40f),
                            style = CommentBody, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        field()
                    }
                })
            val enabled = active && !store.isSubmitting && store.draft.isNotBlank()
            Box(Modifier.size(42.dp).clip(CircleShape).background(Color.White.copy(alpha = .15f))
                .tvControlOutline(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = store::send), contentAlignment = Alignment.Center) {
                if (store.isSubmitting) CommentProgress()
                else Icon(PlayerIcons.SendComment, if (store.replyingTo == null) "发送评论" else "发送回复", Modifier.size(17.dp),
                    tint = Color.White.copy(alpha = if (enabled) 1f else .40f))
            }
        }
    }
}

@Composable
private fun CommentProgress() {
    CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
}

@Composable
private fun CommentAction(text: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(8.dp))
        .tvControlOutline().clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center) {
        Text(text, style = CommentBody, color = Color.White.copy(alpha = if (enabled) 1f else .50f))
    }
}
