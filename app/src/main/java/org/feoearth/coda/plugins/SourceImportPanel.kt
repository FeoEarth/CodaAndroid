// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource

/** Share content detection and approval without observing plugin accounts or diagnostics on LX. */
@Composable
internal fun SourceImportPanel(
    intake: PluginIntake, title: String, available: Boolean, openIndexes: (() -> Unit)? = null,
): Boolean {
    val tv = LocalTvEnvironment.current.active
    var link by remember { mutableStateOf<String?>(null) }
    var showQrImport by remember { mutableStateOf(false) }
    val safUnavailable = if (tv) stringResource(R.string.tv_saf_unavailable) else "无法打开文件选择器"
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) intake.fromFiles(uris)
    }
    SettingsSection(title, footer = "支持 Coda 插件包、插件源 JSON 和 LX 脚本。按文件内容识别，每次最多 16 个文件。仅导入你信任的内容。") {
        if (tv) {
            SettingsLine(
                title = stringResource(R.string.tv_lan_import_action),
                subtitle = stringResource(R.string.tv_lan_import_subtitle),
                icon = SettingsIcons.Devices,
                enabled = available,
                accent = true,
                kind = SettingsRowKind.Page,
            ) { showQrImport = true }
            SettingsDivider(withIcon = true)
        }
        SettingsLine(if (openIndexes == null) "从文件导入" else "从文件安装…", icon = SettingsIcons.FileAdd, enabled = available, accent = true) {
            runWithRecoverableUiFailure(safUnavailable, { picker.launch(arrayOf("*/*")) }) { intake.report = it }
        }
        SettingsDivider(withIcon = true)
        SettingsLine(if (openIndexes == null) "从链接导入" else "从网址安装…", icon = SettingsIcons.LinkAdd, enabled = available, accent = true) { link = "" }
        if (openIndexes != null) {
            SettingsDivider(withIcon = true)
            SettingsLine("插件源", intake.indexes.size.takeIf { it > 0 }?.toString(), SettingsIcons.Indexes,
                enabled = available, kind = SettingsRowKind.Page, action = openIndexes)
        }
    }

    if (link != null) LiquidGlassAlertDialog(
        onDismissRequest = { link = null }, title = "从链接导入", scrollContent = true,
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { link = null },
            LiquidDialogAction("读取", enabled = link.orEmpty().trim().startsWith("https://", true)) {
                val address = link.orEmpty().trim()
                link = null
                intake.fromUrl(address)
            },
        ),
    ) {
        LiquidDialogTextField(
            value = link.orEmpty(),
            onValueChange = { link = it.take(4096) },
            label = "公网 HTTPS 地址",
            placeholder = "https://…",
            httpsOnlyQr = true,
        )
        PluginNote(stringResource(R.string.simple_lx_link_note))
    }
    if (showQrImport) {
        TvQrCompanionDialog(
            mode = TvLanCompanionMode.Import,
            onDismiss = { showQrImport = false },
            onFiles = { files -> intake.fromLocalFiles(files) },
            onImportUrl = { url -> intake.fromUrl(url) },
        )
    }
    return link != null || showQrImport || intake.progress != null || intake.report != null
}

@Composable
internal fun PluginOperationStatus(intake: PluginIntake) {
    if (intake.batch != null || intake.catalog != null) return
    val review = intake.sourceReview
    if (review != null) {
        LxNetworkReview(review.source, review.grant, working = false) { review.result.complete(it) }
        return
    }
    val message = intake.report
    val progress = intake.progress
    if (progress != null) {
        val stop = if (intake.checking) listOf(LiquidDialogAction(
            if (intake.committing) "完成当前项后停止" else "取消剩余任务",
            enabled = !intake.stopping, onClick = intake::stopBatch)) else emptyList()
        LiquidGlassAlertDialog(onDismissRequest = {}, title = progress, actions = stop,
            dismissOnClickOutside = false, dismissOnBackPress = false, scrollContent = true) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator()
                if (intake.stopping) PluginNote("正在停止…")
            }
        }
    } else if (message != null) LiquidGlassAlertDialog(
        onDismissRequest = { intake.report = null }, title = "操作结果", message = message, scrollContent = true,
        actions = listOf(LiquidDialogAction("完成") { intake.report = null }),
    )
}
