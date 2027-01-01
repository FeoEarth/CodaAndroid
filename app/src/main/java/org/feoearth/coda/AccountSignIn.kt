// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun AccountSignInDialog(model: CodaModel, provider: MusicProvider, addOnly: Boolean = false, dismiss: () -> Unit) {
    var closed by remember(provider) { mutableStateOf(false) }
    if (closed) return
    var selected by rememberSaveable(provider) { mutableStateOf(provider) }
    val saving by remember(model, selected) { derivedStateOf { model.signInSaving(selected) } }
    val close = {
        if (!saving && !closed) {
            closed = true
            model.cancelAccountSignIn(selected, adding = addOnly)
            dismiss()
        }
    }
    val context = LocalContext.current
    TrackCodaOverlayVisibility()
    CodaThemedDialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false,
        dismissOnBackPress = !saving, dismissOnClickOutside = false)) {
        // Keep one window while the content resizes. Only the glass panel changes bounds.
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Spacer(
                Modifier
                    .matchParentSize()
                    .focusProperties { canFocus = false }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() }, indication = null,
                        enabled = !saving, onClickLabel = stringResource(R.string.login_close), onClick = close,
                    ),
            )
            CompatibleGlassSurface(Modifier.windowInsetsPadding(WindowInsets.codaSystemArea)
                .padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 480.dp).fillMaxWidth(),
                shape = ContinuousGlassShape(24.dp), role = GlassRole.LoginPanel, blocksTouches = true,
                materialModifier = Modifier.graphicsLayer()) {
                AccountSignInContent(model, selected, onCancel = close, addOnly = addOnly,
                    onProvider = { selected = it }, onSuccess = {
                        closed = true
                        android.widget.Toast.makeText(context, R.string.login_success, android.widget.Toast.LENGTH_SHORT).show()
                        dismiss()
                    })
            }
        }
    }
}

@Composable
internal fun AccountSignInContent(
    model: CodaModel, provider: MusicProvider, onCancel: () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true, addOnly: Boolean = false,
    onProvider: ((MusicProvider) -> Unit)? = null, onSuccess: (() -> Unit)? = null,
) {
    val completed = model.signIns.revision(provider)
    // A restored dialog can outlive the previous process's completion counter.
    val baseline = rememberSaveable(provider) { completed }
    val revision = remember(provider) { baseline.coerceAtMost(completed) }
    if (revision != completed) {
        LaunchedEffect(provider, revision) { onSuccess?.invoke() }
        return
    }
    val saving by remember(model, provider) { derivedStateOf { model.signInSaving(provider) } }
    val adjustable = enabled && !saving
    val tv = LocalTvEnvironment.current.active
    val focus = LocalFocusManager.current
    BoxWithConstraints(modifier, propagateMinConstraints = true) {
        val compact = maxHeight < 310.dp
        val frameSize = if (tv) (maxHeight * .45f).coerceIn(200.dp, 252.dp) else (maxHeight * .4f).coerceIn(160.dp, 208.dp)
        val viewport = rememberScrollState()
        val resize = if (LocalReducedMotion.current) Modifier else Modifier.animateContentSize()
        Column(Modifier.widthIn(max = if (tv) 540.dp else 480.dp).fillMaxWidth().padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            val title = stringResource(if (addOnly) R.string.login_add_account else R.string.login_onboarding)
            if (!compact) AccountLoginHeader(title, adjustable, onCancel)
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).then(resize)
                .loginViewport().verticalScroll(viewport).padding(bottom = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally) loginBody@{
                if (compact) AccountLoginHeader(title, adjustable, onCancel)
                val installed by PluginHub.installed.collectAsStateWithLifecycle()
                val record = installed.firstOrNull { it.owns(provider.sourceId) }
                if (onProvider != null) {
                    val providers = model.musicAccounts.directory.order.filter {
                        MusicPlatformCapabilities.supports(it, PlatformCapability.Login)
                    }
                    if (providers.isNotEmpty()) {
                        LoginChoices(providers.map { it.shortLabel }, providers.indexOf(provider), adjustable, providers) {
                            if (!tv) focus.clearFocus()
                            model.cancelAccountSignIn(provider, adding = addOnly)
                            onProvider(providers[it])
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                }
                val script = provider.scriptPlatform()
                val methods = pluginLoginMethods { script?.has("auth@1", it) == true }
                if (record != null && script != null && methods.isNotEmpty()) {
                    // Saving can replace the registration before the dialog is dismissed.
                    // Never turn that change into a fresh, implicitly selected QR login.
                    val initial = rememberSaveable(provider) { script.revision }
                    if (initial != script.revision) {
                        if (saving) SignInNote(stringResource(R.string.login_saving))
                        else LaunchedEffect(provider, initial) {
                            if (revision == model.signIns.revision(provider)) onCancel()
                        }
                        return@loginBody
                    }
                    val defaultMethod = if (tv && PluginLoginMethod.QR in methods) PluginLoginMethod.QR else methods.first()
                    var method by rememberSaveable(provider, methods) { mutableStateOf(defaultMethod) }
                    val active = method.takeIf { it in methods } ?: defaultMethod
                    LaunchedEffect(provider, active) { viewport.scrollTo(0) }
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (methods.size > 1) {
                            LoginChoices(methods.map { loginMethodLabel(it) }, methods.indexOf(active), adjustable) {
                                if (!tv) focus.clearFocus()
                                model.cancelAccountSignIn(provider, adding = addOnly)
                                method = methods[it]
                            }
                            Spacer(Modifier.height(10.dp))
                        }
                        key(provider, active, script.revision) {
                            LoginTransition {
                                val blocked = loginRestriction(record, active)
                                if (blocked != null) {
                                    SignInNote(blocked)
                                    LoginRecovery(provider, SettingsPage.PluginPermissions, onCancel)
                                } else if (active == PluginLoginMethod.QR) {
                                    QrLoginOptions(model, script, revision, enabled, addOnly, adjustable, frameSize, onCancel)
                                } else if (enabled) {
                                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                                        if (tv && active == PluginLoginMethod.Web) {
                                            SignInNote(stringResource(R.string.tv_web_login_hint))
                                            Spacer(Modifier.height(8.dp))
                                        }
                                        PluginSignInForm(script, active, adjustable, onCancel,
                                            model.signIns, revision) {
                                            model.completePluginLogin(provider, it, addOnly)
                                        }
                                    }
                                }
                            }
                        }
                        if (tv) {
                            Spacer(Modifier.height(10.dp))
                            SignInNote("也可在手机 Coda 遥控页或浏览器 TV 管理页直接扫码、短信登录或一键同步账号。")
                        }
                    }
                } else {
                    SignInNote("请先启用支持登录的平台插件")
                    LoginRecovery(provider, SettingsPage.Plugins, onCancel)
                }
            }
        }
    }
}

// Keep the panel's natural height during keyboard animation. Only the scrollable
// viewport above the IME shrinks, so focused fields can still be brought into view.
@Composable
private fun Modifier.loginViewport(): Modifier {
    val ime = WindowInsets.ime
    val bars = WindowInsets.navigationBars
    var naturalHeight by remember { mutableIntStateOf(0) }
    return layout { measurable, constraints ->
        val editing = ime.getBottom(this) > bars.getBottom(this)
        val height = if (editing) naturalHeight.coerceAtMost(constraints.maxHeight) else 0
        val child = measurable.measure(if (height > 0) constraints.copy(minHeight = height, maxHeight = height) else constraints)
        if (!editing) naturalHeight = child.height
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    }.avoidImeOverlap()
}

@Composable
internal fun LoginChoices(
    labels: List<String>, selected: Int, enabled: Boolean,
    providers: List<MusicProvider>? = null, groupLabel: String = stringResource(R.string.login_methods),
    select: (Int) -> Unit,
) {
    if (labels.isEmpty()) return
    if (providers == null && labels.size <= 3 && labels.all { it.length <= 8 } &&
        LocalDensity.current.fontScale <= 1.35f && selected in labels.indices) {
        CodaSegmentedControl(labels, selected, groupLabel, enabled = enabled, glass = false, onSelect = select)
        return
    }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = selected.coerceAtLeast(0))
    val reduced = LocalReducedMotion.current
    val colors = MaterialTheme.colorScheme
    val tv = LocalTvEnvironment.current.active
    LaunchedEffect(selected, labels) {
        if (selected >= 0 && state.layoutInfo.visibleItemsInfo.none {
                it.index == selected && it.offset >= 0 && it.offset + it.size <= state.layoutInfo.viewportEndOffset
            }) {
            if (reduced) state.scrollToItem(selected) else state.animateScrollToItem(selected)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val rowWidth = maxWidth
        val gap = 4.dp
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val available = (rowWidth - gap * (labels.size - 1)) / labels.size
        val cell = if (providers != null) maxOf(68.dp * scale, available.coerceAtMost(88.dp)).coerceAtMost(rowWidth)
            else maxOf(64.dp * scale, available)
        LazyRow(Modifier.fillMaxWidth().selectableGroup(), state = state,
            horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally)) {
            itemsIndexed(labels, key = { index, _ -> providers?.get(index)?.sourceId ?: index }) { index, label ->
                val provider = providers?.get(index)
                val active = selected == index
                val interaction = remember { MutableInteractionSource() }
                val focused by interaction.collectIsFocusedAsState()
                val ink by animateColorAsState(if (active) colors.onSurface else colors.onSurfaceVariant,
                    CodaMotion.fade(), label = "Login selection")
                val fill by animateColorAsState(colors.primary.copy(alpha = if (active) .12f else 0f),
                    CodaMotion.fade(), label = "Login tint")
                val bounds = if (provider == null) Modifier.widthIn(min = cell, max = maxOf(cell, rowWidth))
                    else Modifier.width(cell)
                val shape = ContinuousGlassShape(13.dp)
                val focusBorder = if (tv && focused) {
                    Modifier.border(2.dp, colors.primary, shape)
                } else Modifier
                Column(bounds.clip(shape).background(fill).then(focusBorder)
                    .selectable(active, interactionSource = interaction, indication = pressIndication(PressFeedback.Segment, colors.onSurface), enabled = enabled, role = Role.Tab) { if (!active) select(index) }
                    .semantics { if (provider != null) contentDescription = provider.label }
                    .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
                    if (provider != null) {
                        // Reserve brand color for the mark. Selection uses the same tint as the segmented control.
                        Icon(PlatformMarks[provider], null, Modifier.size(22.dp),
                            tint = platformTint(provider, ink, fill.compositeOver(colors.surface)))
                    }
                    Text(label, color = ink, fontSize = if (provider != null) 12.sp else 14.sp,
                        lineHeight = if (provider != null) 16.sp else 18.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
    }
}

internal fun loginRestriction(record: PluginRecord, method: PluginLoginMethod): String? = when {
    "net" in record.manifest.permissions && "net" !in record.grants.permissions -> "尚未允许插件连接网络"
    method == PluginLoginMethod.Web && "ui.web" in record.manifest.permissions &&
        "ui.web" !in record.grants.permissions -> "网页登录需要独立网页会话权限"
    else -> null
}

@Composable
internal fun LoginRecovery(provider: MusicProvider, page: SettingsPage, cancel: () -> Unit) {
    val open = LocalPluginAction.current ?: return
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    val record = installed.firstOrNull { it.owns(provider.sourceId) }
    val target = when {
        record == null -> SettingsPage.Plugins
        page == SettingsPage.PluginService && record.manifest.services.isEmpty() -> SettingsPage.PluginDiagnostics
        else -> page
    }
    TextButton(onClick = {
        cancel()
        open(record?.id?.takeIf { target.pluginDetail }, target)
    }) { Text("前往${target.title}") }
}

@Composable
private fun QrLoginOptions(
    model: CodaModel, script: ScriptPlatformAdapter, revision: Int, enabled: Boolean, addOnly: Boolean, adjustable: Boolean,
    frameSize: Dp, onCancel: () -> Unit,
) {
    val provider = script.provider
    val options = script.metadata("auth@1")?.optJSONArray("qrChannels").objects()
    var selected by rememberSaveable(provider, script.revision) { mutableIntStateOf(0) }
    val channelIndex = selected.takeIf { it in options.indices } ?: 0
    if (options.size > 1) {
        val fallback = stringResource(R.string.login_method_qr)
        LoginChoices(options.map { it.text("name") ?: fallback }, channelIndex, adjustable,
            groupLabel = stringResource(R.string.login_qr_channels)) {
            model.cancelAccountSignIn(provider, adding = addOnly)
            selected = it
        }
        Spacer(Modifier.height(12.dp))
    }
    key(channelIndex) {
        QrSignIn(model, script, revision, enabled, addOnly, frameSize, options.getOrNull(channelIndex), onCancel)
    }
}

@Composable
private fun QrSignIn(
    model: CodaModel, script: ScriptPlatformAdapter, revision: Int, enabled: Boolean, addOnly: Boolean,
    frameSize: Dp, option: org.json.JSONObject?, onCancel: () -> Unit,
) {
    val provider = script.provider
    val scanner = option?.text("name") ?: provider.label
    val colors = MaterialTheme.colorScheme
    val channel = option?.string("id")
    var refresh by remember { mutableIntStateOf(0) }
    var progress by remember(refresh) { mutableStateOf(AccountQrProgress(QrLoginPhase.Loading, "")) }
    var help by remember(refresh) { mutableStateOf<SettingsPage?>(null) }
    if (enabled) LaunchedEffect(model, provider, addOnly, channel, refresh) {
        model.signIns.run(provider, revision) {
            withContext(CodaLogger.context()) {
                val source = provider.pluginManifest()
                val started = System.nanoTime()
                pluginResult(source, PluginStage.Login, "auth@1.createQr", outcome = PluginOutcome.Started)
                try {
                    val login = ScriptAccounts(script).scan(channel, model.loginForeground) { progress = it }
                    model.completePluginLogin(provider, login, addOnly)
                    pluginResult(source, PluginStage.Login, "auth@1.createQr", started = started)
                } catch (cancelled: CancellationException) {
                    pluginResult(source, PluginStage.Login, "auth@1.createQr", cancelled, started)
                    throw cancelled
                } catch (_: LoginQrExpired) {
                    currentCoroutineContext().ensureActive()
                    pluginResult(source, PluginStage.Login, "auth@1.createQr", started = started,
                        outcome = PluginOutcome.Expired, final = false)
                    progress = progress.copy(phase = QrLoginPhase.Expired)
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    pluginResult(source, PluginStage.Login, "auth@1.createQr", error, started, final = false)
                    help = (error as? LoginIssue)?.help
                    progress = AccountQrProgress(QrLoginPhase.Failed, (error as? java.io.IOException)?.message ?: "扫码登录失败")
                }
            }
        }
    }
    val phase = if (model.signInSaving(provider)) QrLoginPhase.Saving else progress.phase
    val qrUrl = progress.url
    val qrBytes = progress.image
    val status = progress.message.takeIf(String::isNotBlank).takeUnless { phase == QrLoginPhase.Saving }
    val image = rememberLoginQr(qrUrl, qrBytes)
    val imageFailed = image?.isFailure == true
    val displayPhase = when {
        imageFailed -> QrLoginPhase.Failed
        phase == QrLoginPhase.Waiting && image == null -> QrLoginPhase.Loading
        else -> phase
    }

    LoginQrFrame(image?.getOrNull(), displayPhase,
        stringResource(R.string.login_qr_description, provider.label), frameSize)
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)
        .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        when (displayPhase) {
            QrLoginPhase.Idle, QrLoginPhase.Loading -> SignInNote(stringResource(R.string.login_qr_loading))
            QrLoginPhase.Waiting -> {
                val prompt = status?.takeIf { it.isNotBlank() } ?: option?.text("prompt")
                    ?: stringResource(R.string.login_qr_prompt, scanner)
                SignInNote(prompt)
                option?.text("singleDeviceHint")?.takeUnless { it == prompt }?.let { SignInNote(it) }
            }
            QrLoginPhase.Confirming -> SignInNote(status ?: stringResource(R.string.login_qr_confirm, scanner))
            QrLoginPhase.Saving -> SignInNote(status ?: stringResource(R.string.login_saving))
            QrLoginPhase.Expired, QrLoginPhase.Failed -> {
                val message = when {
                    displayPhase == QrLoginPhase.Expired -> stringResource(R.string.login_qr_expired)
                    imageFailed -> stringResource(R.string.login_qr_invalid)
                    else -> status ?: stringResource(R.string.login_qr_failed)
                }
                SignInNote(message, color = colors.error)
            }
        }
    }
    TextButton(onClick = { refresh++ },
        enabled = enabled && displayPhase in setOf(QrLoginPhase.Waiting, QrLoginPhase.Expired, QrLoginPhase.Failed)) {
        Text(stringResource(R.string.login_refresh_qr))
    }
    if (phase == QrLoginPhase.Failed) {
        LoginRecovery(provider, help ?: SettingsPage.PluginDiagnostics, onCancel)
    }
}

@Composable
internal fun LoginQrFrame(bitmap: ImageBitmap?, phase: QrLoginPhase, description: String, frameSize: Dp) {
    // The upstream QR frame has a 208pt surface and a centered 180pt code.
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val side = minOf(frameSize, maxWidth)
        val shape = RoundedCornerShape(14.dp)
        Box(Modifier.size(side).shadow(10.dp, shape).background(Color.White, shape), contentAlignment = Alignment.Center) {
            val confirming = phase in setOf(QrLoginPhase.Confirming, QrLoginPhase.Expired, QrLoginPhase.Saving)
            if (bitmap != null) {
                Image(bitmap, if (confirming) null else description, Modifier.size(side * (180f / 208f))
                    .then(if (confirming && !RuntimeSafety.mode.simpleGraphics) Modifier.blur(3.dp) else Modifier),
                    alpha = if (confirming) .18f else 1f, filterQuality = FilterQuality.None)
            }
            when (phase) {
                QrLoginPhase.Idle, QrLoginPhase.Loading -> CircularProgressIndicator(Modifier.size(27.dp),
                    color = CodaRed, strokeWidth = 2.5.dp)
                QrLoginPhase.Confirming -> Column(horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Check, null, Modifier.size(34.dp), tint = Color(0xFF248153))
                    Text(stringResource(R.string.login_qr_scanned), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF232325))
                }
                QrLoginPhase.Saving -> CircularProgressIndicator(Modifier.size(27.dp), color = CodaRed, strokeWidth = 2.5.dp)
                QrLoginPhase.Expired -> Icon(Icons.Default.Refresh, null, Modifier.size(32.dp), tint = CodaRed)
                QrLoginPhase.Failed -> Icon(Icons.Default.Info, null, Modifier.size(30.dp), tint = CodaRed)
                QrLoginPhase.Waiting -> Unit
            }
        }
    }
}

@Composable
private fun SignInNote(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, fontSize = 13.sp, lineHeight = 19.sp, color = color, textAlign = TextAlign.Center)
}

@Composable
internal fun rememberLoginQr(url: String?, bytes: ByteArray?): Result<ImageBitmap>? {
    if (url == null && bytes == null) return null
    return key(url, bytes) {
        val decoded by produceState<Result<ImageBitmap>?>(null) {
            value = withContext(Dispatchers.Default) {
                runCatching {
                    if (bytes != null) {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        require(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048)
                        requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)).asImageBitmap()
                    } else {
                        val matrix = QRCodeWriter().encode(requireNotNull(url), BarcodeFormat.QR_CODE, 0, 0)
                        val width = matrix.width
                        val height = matrix.height
                        val pixels = IntArray(width * height) { index ->
                            if (matrix.get(index % width, index / width)) android.graphics.Color.BLACK
                            else android.graphics.Color.WHITE
                        }
                        Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
                    }
                }
            }
        }
        decoded
    }
}
