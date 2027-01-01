// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.IOException

private enum class CustomSourceDialog { Remove, Details, Diagnose, Network }

internal fun runWithRecoverableUiFailure(
    failureMessage: String,
    action: () -> Unit,
    onFailure: (String) -> Unit,
) {
    try {
        action()
    } catch (_: Exception) {
        onFailure(failureMessage)
    }
}

internal fun readPrimaryClipText(clipboard: ClipboardManager?): CharSequence? {
    return try {
        val clip = clipboard?.primaryClip ?: return null
        if (clip.itemCount == 0) null else clip.getItemAt(0).text
    } catch (error: RuntimeException) {
        throw IOException("无法读取剪贴板", error)
    }
}

@Composable
internal fun CustomSourcesSection(sources: LxSource, intake: PluginIntake) {
    val items by sources.sources.collectAsStateWithLifecycle()
    val grants by sources.access.grants.collectAsStateWithLifecycle()
    val pending by sources.access.pending.collectAsStateWithLifecycle()
    val choices by sources.access.choices.collectAsStateWithLifecycle()
    val latencies by sources.latencies.collectAsStateWithLifecycle()
    val statuses by sources.statuses.collectAsStateWithLifecycle()
    val reports by sources.importReports.collectAsStateWithLifecycle()
    val notices by sources.notices.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    val scope = rememberCoroutineScope()
    val toast = rememberCodaToast()
    var reorder by remember(items.size > 1) { mutableStateOf(false) }
    val order = remember(items) { items.map { it.id } }
    var working by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<CustomSourceDialog?>(null) }
    var selected by remember { mutableStateOf<CustomAudioSource?>(null) }
    var report by remember { mutableStateOf<String?>(null) }
    fun runAction(action: () -> String?) {
        if (working) return
        working = true
        failure = null
        scope.launch {
            try {
                runInterruptible(Dispatchers.IO, action)?.let(toast)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.localizedMessage ?: "音源操作失败"
            } finally {
                working = false
            }
        }
    }
    fun runCommand(action: () -> Unit) = runAction { action(); null }
    val available = intake.ready && !working && dialog == null && intake.progress == null
    val importing = SourceImportPanel(intake, "导入 LX 音源", available)
    Spacer(Modifier.height(24.dp))
    SettingsSection(context.getString(R.string.network_lx), footer = context.getString(R.string.network_lx_note)) {
        if (items.isEmpty()) Text(context.getString(R.string.network_lx_empty), Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        PriorityColumn(order, reorder && !working && !importing && dialog == null, sources::move,
            liftedBackground = LocalSettingsCardColor.current ?: settingsCardColor(wide = false)) { index, _ ->
            val source = items[index]
            val menu = rememberCodaMenuState()
            val latency = latencies[source.id]
            val requests = pending[source.id].orEmpty()
            val grant = grants[source.id] ?: SourceNetworkGrant()
            val status = statuses[source.id]
            val notice = notices[source.id]
            val detail = remember(source) { CustomSourceScript.detail(source.version.orEmpty(), source.author) }
            val capability = remember(source.capabilities) { CustomSourceScript.capabilitySummary(source.capabilities) }
            val state = when {
                !source.enabled -> "已停用"
                requests.isNotEmpty() -> stringResource(R.string.network_lx_waiting, requests.size)
                status == SourceStatus.HttpBlocked -> context.getString(R.string.network_lx_blocked)
                status is SourceStatus.Loading -> "正在加载…"
                status is SourceStatus.Failed -> status.reason
                grant.mode == SourceNetworkMode.Unset -> context.getString(R.string.network_lx_unset)
                latency is SourceLatency.Failed -> latency.reason
                latency is SourceLatency.Ready -> "${latency.milliseconds} ms"
                grant.mode == SourceNetworkMode.Public -> context.getString(R.string.network_lx_public)
                capability != null -> capability
                else -> "已启用"
            }
            val latencyColor = if (latency is SourceLatency.Ready && source.enabled) when {
                latency.milliseconds < 1_000 -> Color(0xFF248553)
                latency.milliseconds < 3_000 -> Color(0xFFC07F22)
                else -> MaterialTheme.colorScheme.error
            } else MaterialTheme.colorScheme.onSurfaceVariant
            Box {
                if (index > 0) SettingsDivider(withIcon = true)
                Row(Modifier.fillMaxWidth().tvControlOutline().combinedClickable(enabled = !working && !reorder,
                    onClick = { runCommand { sources.setEnabled(source.id, !source.enabled) } }, onLongClick = { menu.open() })
                    .padding(horizontal = 14.dp, vertical = 10.dp).heightIn(min = 38.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(PlayerIcons.SourceSliders, null, Modifier.size(21.dp),
                        tint = if (source.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(source.name, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(detail, state).joinToString(" · "), fontSize = 12.sp, color = latencyColor,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (capability != null && state != capability) Text(capability, fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { selected = source; dialog = CustomSourceDialog.Network }, enabled = !working && !reorder) {
                            Text(stringResource(R.string.network_permissions) + " · " + networkPermissionLabel(grant) + if (grant.allowHttp) " · HTTP" else "", fontSize = 12.sp)
                        }
                        notice?.let { update ->
                            Text(update.log, fontSize = 12.sp, color = Color(0xFFC07F22), maxLines = 3, overflow = TextOverflow.Ellipsis)
                            update.url?.let { address ->
                                TextButton(onClick = {
                                    runWithRecoverableUiFailure(
                                        failureMessage = "无法打开更新链接",
                                        action = {
                                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, address.toUri())
                                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                                        },
                                        onFailure = toast,
                                    )
                                }) { Text("查看更新", fontSize = 12.sp) }
                            }
                        }
                    }
                    if (latency is SourceLatency.Measuring) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
                    if (reorder) Icon(Icons.Default.Menu, "拖动调整优先级", Modifier.size(24.dp))
                    else IconButton(onClick = { menu.open() }, enabled = !working, modifier = Modifier.size(38.dp)) {
                        Icon(Icons.Default.MoreVert, "音源操作")
                    }
                }
                CodaMenu(menu, source.name) {
                    CodaMenuItem(if (source.enabled) "停用" else "启用", icon = PlayerIcons.SourceSliders, enabled = !working) {
                        menu.dismiss()
                        runCommand { sources.setEnabled(source.id, !source.enabled) }
                    }
                    CodaMenuItem("重新加载", icon = PlayerIcons.Downloads, enabled = !working) {
                        menu.dismiss()
                        runCommand { sources.reload(source.id) }
                    }
                    if (source.enabled) CodaMenuItem("检测延迟", icon = PlayerIcons.Clock,
                        enabled = !working && latency !is SourceLatency.Measuring) {
                        menu.dismiss()
                        runCommand { sources.measure(source.id) }
                    }
                    CodaMenuItem(context.getString(R.string.network_permissions), icon = SettingsIcons.Web, enabled = !working) {
                        menu.dismiss()
                        selected = source
                        dialog = CustomSourceDialog.Network
                    }
                    CodaMenuItem(context.getString(R.string.network_lx_details), icon = PlayerIcons.Disclaimer, enabled = !working) {
                        menu.dismiss(); selected = source; dialog = CustomSourceDialog.Details
                    }
                    if (source.importedFrom != null) CodaMenuItem("检查脚本更新", icon = PlayerIcons.Downloads, enabled = !working) {
                        menu.dismiss()
                        runAction {
                            val before = sources.access.grant(source.id).mode
                            if (!sources.update(source.id)) "已是最新脚本"
                            else if (sources.access.grant(source.id).mode == before && before != SourceNetworkMode.Unset) "已更新脚本"
                            else context.getString(R.string.network_lx_update_review)
                        }
                    }
                    if (index > 0) CodaMenuItem("上移", enabled = !working) { menu.dismiss(); sources.move(source.id, -1) }
                    if (index < items.lastIndex) CodaMenuItem("下移", enabled = !working) { menu.dismiss(); sources.move(source.id, 1) }
                    CodaMenuDivider()
                    CodaMenuItem("移除音源", destructive = true, enabled = !working) {
                        menu.dismiss(); selected = source; dialog = CustomSourceDialog.Remove
                    }
                }
            }
        }
        if (items.size > 1) {
            SettingsDivider()
            SettingsLine(if (reorder) "完成排序" else "排序", icon = PlayerIcons.SourceSliders,
                enabled = !working, action = { reorder = !reorder })
        }
    }
    Spacer(Modifier.height(24.dp))
    val logConfig by CodaLogger.config.collectAsStateWithLifecycle()
    val canDiagnose = logConfig.mode == LogMode.STANDARD || logConfig.mode == LogMode.DETAILED
    SettingsSection("LX 检测与诊断", footer = if (canDiagnose) null else "运行时诊断需在「日志与诊断」中开启标准或详细记录。") {
        SettingsLine("运行时诊断", icon = PlayerIcons.Disclaimer, enabled = !working && canDiagnose, action = {
            report = "正在诊断…"
            dialog = CustomSourceDialog.Diagnose
            runAction {
                report = try {
                    sources.diagnose()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    "诊断失败，请查看异常记录"
                }
                null
            }
        })
        SettingsDivider(withIcon = true)
        SettingsLine("检测全部音源延迟", icon = PlayerIcons.Clock,
            enabled = items.any(CustomAudioSource::enabled) && !working && latencies.values.none { it is SourceLatency.Measuring },
            action = { runAction { items.filter(CustomAudioSource::enabled).forEach { checkAudioRequest(); sources.measure(it.id) }; null } })
    }
    Spacer(Modifier.height(24.dp))
    SettingsSection("LX 剪贴板") {
        SettingsLine("从剪贴板导入", icon = SettingsIcons.Import, enabled = !working && clipboard != null, action = {
            var readFailed = false
            val value = try {
                readPrimaryClipText(clipboard)
            } catch (error: Exception) {
                readFailed = true
                failure = error.localizedMessage ?: "无法读取剪贴板"
                null
            }
            if (!readFailed) runAction {
                val before = sources.statuses.value
                val count = sources.importData(value)
                val broken = sources.sources.value.count { source ->
                    val status = sources.statuses.value[source.id]
                    status is SourceStatus.Failed && before[source.id] != status
                }
                if (broken == 0) "已导入 $count 个音源" else "已导入 $count 个音源，其中有脚本未能加载"
            }
        })
        SettingsDivider(withIcon = true)
        SettingsLine("导出音源到剪贴板", icon = SettingsIcons.Document, enabled = !working && items.isNotEmpty() && clipboard != null, action = {
            scope.launch {
                try {
                    val data = runInterruptible(Dispatchers.IO) { sources.exportData() }
                    val manager = clipboard ?: throw IOException("剪贴板不可用")
                    manager.setPrimaryClip(ClipData.newPlainText("Coda 自定义音源", data))
                    toast("已复制音源")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure = error.localizedMessage ?: "无法导出音源"
                }
            }
        })
        failure?.let { Text(it, Modifier.padding(14.dp), color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
    }
    val close = { dialog = null; selected = null }
    when (dialog) {
        CustomSourceDialog.Remove -> selected?.let { source ->
            LiquidGlassAlertDialog(
                onDismissRequest = close,
                title = "移除「${source.name}」？",
                actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = close),
                LiquidDialogAction("移除", LiquidDialogActionRole.Destructive) {
                        runCommand { sources.remove(source.id) }
                        close()
                    },
                ),
            )
        }
        CustomSourceDialog.Details -> selected?.let { source ->
            val current = items.firstOrNull { it.id == source.id } ?: source
            LiquidGlassAlertDialog(
                onDismissRequest = close,
                title = context.getString(R.string.network_lx_risk), scrollContent = true,
                actions = listOf(
                    LiquidDialogAction("完成", LiquidDialogActionRole.Primary, onClick = close),
                ),
            ) {
                Text(current.name, fontWeight = FontWeight.SemiBold)
                CustomSourceScript.detail(current.version.orEmpty(), current.author)?.let { Text(it, fontSize = 12.sp) }
                current.summary.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 13.sp) }
                CustomSourceScript.capabilitySummary(current.capabilities)?.let {
                    Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                (statuses[current.id] as? SourceStatus.Failed)?.let {
                    Text(it.reason, fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
                }
                reports[current.id]?.let {
                    Text("上次导入：$it", fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
                }
                current.importedFrom?.let { networkOrigin(it)?.originKey() }?.let {
                    Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(context.getString(R.string.network_lx_script_note), fontSize = 13.sp)
                SettingsLine(stringResource(R.string.network_permissions),
                    networkPermissionLabel(grants[current.id] ?: SourceNetworkGrant()), kind = SettingsRowKind.Page) {
                    dialog = CustomSourceDialog.Network
                }
            }
        }
        CustomSourceDialog.Network -> selected?.let { source ->
            val current = items.firstOrNull { it.id == source.id } ?: source
            SourceNetworkDialog(current, sources, close, ::runCommand, working)
        }
        CustomSourceDialog.Diagnose -> LiquidGlassAlertDialog(
            onDismissRequest = close,
            title = "运行时诊断",
            actions = listOf(
                LiquidDialogAction("关闭", LiquidDialogActionRole.Cancel, onClick = close),
                LiquidDialogAction("复制", LiquidDialogActionRole.Primary,
                    enabled = clipboard != null && report?.let { it.contains("phase=") || it.contains("实际音源") } == true) {
                    val text = report.orEmpty()
                    try {
                        val manager = clipboard ?: throw IOException("剪贴板不可用")
                        manager.setPrimaryClip(ClipData.newPlainText("Coda 运行时诊断", text))
                        toast("已复制诊断报告")
                    } catch (error: Exception) {
                        failure = error.localizedMessage ?: "无法复制诊断报告"
                    }
                },
            ),
        ) {
            Text(
                report ?: "没有诊断结果",
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
        }
        null -> {
            if (importing) return
            val choice = items.firstOrNull { it.id in choices }
            val batch = items.firstOrNull { source ->
                val mode = grants[source.id]?.mode ?: SourceNetworkMode.Unset
                source.id !in choices && mode != SourceNetworkMode.Unset && pending[source.id].orEmpty().isNotEmpty()
            }
            when {
                choice != null -> SourceNetworkDialog(choice, sources, { sources.dismissNetworkChoice(choice.id) }, ::runCommand, working)
                batch != null -> SourceAddressDialog(batch, pending[batch.id].orEmpty(), sources, ::runCommand, working)
            }
        }
    }
}

@Composable
internal fun networkPermissionLabel(grant: SourceNetworkGrant): String = when (grant.mode) {
    SourceNetworkMode.Public -> stringResource(R.string.network_lx_public)
    SourceNetworkMode.Strict -> if (grant.origins.isEmpty()) stringResource(R.string.network_lx_strict) else stringResource(R.string.network_lx_allowed, grant.origins.size)
    SourceNetworkMode.Unset -> stringResource(R.string.network_unset)
}

@Composable
internal fun SourceNetworkDialog(
    source: CustomAudioSource,
    sources: LxSource,
    dismiss: () -> Unit,
    runCommand: (action: () -> Unit) -> Unit,
    working: Boolean,
) {
    val grants by sources.access.grants.collectAsStateWithLifecycle()
    val grant = grants[source.id] ?: return
    val pending by sources.access.pending.collectAsStateWithLifecycle()
    val blocked by sources.access.blocked.collectAsStateWithLifecycle()
    if (grant.mode == SourceNetworkMode.Unset) {
        LxNetworkReview(source, grant, working) { choice ->
            if (choice != null) runCommand { choice.applyTo(sources, source.id) }
            else sources.dismissNetworkChoice(source.id)
            dismiss()
        }
        return
    }
    val options by NetworkSettings.options.collectAsStateWithLifecycle()
    val requests = (pending[source.id].orEmpty() + blocked[source.id].orEmpty()).distinct()
    var advanced by remember(source.id) { mutableStateOf(false) }
    var confirm by remember(source.id) { mutableStateOf<LxAccessChange?>(null) }
    val change = confirm
    if (change != null) {
        LiquidGlassAlertDialog(
            onDismissRequest = { confirm = null }, scrollContent = true,
            title = if (change == LxAccessChange.Http) stringResource(R.string.network_lx_confirm, source.name)
                else stringResource(R.string.network_lx_title, source.name),
            message = stringResource(if (change == LxAccessChange.Http) R.string.network_lx_confirm_note
                else R.string.network_lx_public_note),
            actions = listOf(
                LiquidDialogAction(stringResource(R.string.network_cancel), LiquidDialogActionRole.Cancel) { confirm = null },
                LiquidDialogAction(stringResource(R.string.network_allow), enabled = !working) {
                    confirm = null
                    runCommand {
                        when (change) {
                            LxAccessChange.Http -> sources.setHttpAllowed(source.id, true)
                            LxAccessChange.AllDomains -> sources.allowPublic(source.id)
                        }
                    }
                },
            ),
        )
        return
    }
    val allDomains = grant.mode == SourceNetworkMode.Public
    val compatible = options.http == HttpPolicy.Compatible && !grant.httpDenied
    val strict = options.http == HttpPolicy.Strict
    LiquidGlassAlertDialog(
        onDismissRequest = dismiss,
        title = stringResource(R.string.network_lx_title, source.name), scrollContent = true,
        actions = listOf(
            LiquidDialogAction(stringResource(R.string.network_done), enabled = !working, onClick = dismiss),
        ),
    ) {
        SettingsToggle(stringResource(R.string.simple_lx_any), allDomains, { enabled ->
            if (enabled) confirm = LxAccessChange.AllDomains else runCommand { sources.useStrict(source.id) }
        }, enabled = !working, subtitle = if (allDomains) stringResource(R.string.network_lx_public_note)
            else stringResource(R.string.network_lx_current, networkPermissionLabel(grant)))
        if (allDomains && !grant.allowHttp && !compatible && !grant.httpDenied) {
            SettingsToggle(stringResource(R.string.simple_lx_media), grant.dynamicMedia,
                { enabled -> runCommand { sources.setDynamicMedia(source.id, enabled) } },
                enabled = !working && !strict && options.audio, subtitle = stringResource(
                    if (strict || !options.audio) R.string.network_audio_blocked else R.string.simple_lx_media_detail))
        }
        SettingsToggle(stringResource(R.string.network_lx_http), grant.allowHttp || compatible, { enabled ->
            if (enabled) confirm = LxAccessChange.Http else runCommand { sources.setHttpAllowed(source.id, false) }
        }, enabled = !working && !strict, subtitle = stringResource(when {
            strict -> R.string.network_lx_strict_note
            grant.allowHttp -> R.string.simple_lx_http_active
            compatible -> R.string.network_lx_compatible_note
            grant.httpDenied -> R.string.network_lx_denied
            grant.dynamicMedia -> R.string.simple_lx_http_limited
            else -> R.string.network_lx_http_only
        }))
        if (requests.isNotEmpty()) Text(stringResource(R.string.network_pending, requests.size), fontSize = 13.sp)
        AdvancedNetworkLine(advanced) { advanced = !advanced }
        if (advanced) {
            NetworkAddressEditor(grant.addresses, pending = requests, canPlay = true, initiallyExpanded = true,
                onChange = { rule -> runCommand { sources.updateNetworkAddress(source.id, rule) } },
                onRemove = { address -> runCommand { sources.revoke(source.id, address) } })
        }
        TextButton(enabled = !working, onClick = { runCommand { sources.revokeNetwork(source.id) }; dismiss() }) {
            Text(stringResource(R.string.network_lx_revoke), fontSize = 12.sp)
        }
    }
}

private enum class LxAccessChange { Http, AllDomains }

@Composable
private fun SourceAddressDialog(
    source: CustomAudioSource,
    addresses: List<String>,
    sources: LxSource,
    runCommand: (action: () -> Unit) -> Unit,
    working: Boolean,
) {
    val grants by sources.access.grants.collectAsStateWithLifecycle()
    val grant = grants[source.id] ?: return
    LiquidGlassAlertDialog(
        onDismissRequest = { runCommand { sources.denyOrigins(source.id, addresses) } },
        title = stringResource(R.string.network_addresses), scrollContent = true,
        actions = listOf(
            LiquidDialogAction(stringResource(R.string.network_deny_all), LiquidDialogActionRole.Cancel, enabled = !working) {
                runCommand { sources.denyOrigins(source.id, addresses) }
            },
            LiquidDialogAction(stringResource(R.string.network_allow_all), LiquidDialogActionRole.Primary, enabled = !working) {
                runCommand { sources.grantOrigins(source.id, addresses) }
            },
        ),
    ) {
        Text(stringResource(R.string.network_lx_request, source.name), fontSize = 13.sp)
        Text(addresses.joinToString("\n"), fontSize = 13.sp)
        NetworkAddressEditor(grant.addresses.filterKeys { it in addresses }, pending = addresses, canPlay = true,
            onChange = { rule -> runCommand { sources.updateNetworkAddress(source.id, rule) } },
            onRemove = { address -> runCommand { sources.revoke(source.id, address) } })
    }
}
