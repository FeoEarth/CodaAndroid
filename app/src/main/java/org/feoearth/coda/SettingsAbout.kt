// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val upstreamWebsite = "https://wow-caicai.github.io/Coda/"

@Composable
internal fun AboutSettings(model: CodaModel, openLicenses: () -> Unit) {
    var disclaimer by rememberSaveable { mutableStateOf(false) }
    if (disclaimer) DisclaimerDialog { disclaimer = false }
    SettingsSection(footer = "Coda 以 GNU AGPL v3.0 开源。音乐内容与数据来自所选音乐平台，版权归原权利人所有。") {
        Column(Modifier.fillMaxWidth().tvReadableBlock().padding(horizontal = 16.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Image(painterResource(R.drawable.coda_icon), null, Modifier.size(72.dp).clip(RoundedCornerShape(16.dp)))
            Text("Coda", Modifier.padding(top = 2.dp), fontSize = 22.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold)
            Text("多平台音乐客户端", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, lineHeight = 20.sp)
        }
        SettingsDivider()
        SettingsLine("版本", BuildConfig.VERSION_NAME, icon = SettingsIcons.Version)
        SettingsDivider(withIcon = true)
        SettingsLine("构建号", BuildConfig.VERSION_CODE.toString(), icon = SettingsIcons.Build)
        SettingsDivider(withIcon = true)
        if (BuildConfig.COMMIT.isNotBlank() && BuildConfig.COMMIT != "unknown") {
            if (BuildConfig.APPLICATION_ID == AndroidReleases.packageId) {
                SettingsLink("提交", "$androidRepository/commit/${BuildConfig.COMMIT}", SettingsIcons.Commit, BuildConfig.COMMIT)
            } else {
                SettingsLine("提交", BuildConfig.COMMIT, icon = SettingsIcons.Commit)
            }
            SettingsDivider(withIcon = true)
        }
        SettingsLine("开发者", "FeoEarth", icon = SettingsIcons.Person)
        SettingsDivider(withIcon = true)
        if (model.appUpdates.state != UpdateCheck.Disabled) {
            UpdateSettings(model.appUpdates)
            SettingsDivider(withIcon = true)
        }
        SettingsLink("原项目官网", upstreamWebsite, SettingsIcons.Web)
        SettingsDivider(withIcon = true)
        SettingsLink("GitHub 仓库", androidRepository, SettingsIcons.Code, "CodaAndroid")
        SettingsDivider(withIcon = true)
        SettingsLink("问题反馈", "$androidRepository/issues", PlayerIcons.Comments)
        SettingsDivider(withIcon = true)
        SettingsLink("版本发布", "$androidRepository/releases", SettingsIcons.Box)
        SettingsDivider(withIcon = true)
        SettingsLine("开源许可与致谢", icon = SettingsIcons.Document, kind = SettingsRowKind.Page, action = openLicenses)
        SettingsDivider(withIcon = true)
        SettingsLine("查看完整免责声明", icon = PlayerIcons.Disclaimer, action = { disclaimer = true })
    }
}

@Composable
private fun UpdateSettings(updates: AppUpdates) {
    val update = updates.state
    SettingsToggle("启动时自动检查更新", updates.automatic, updates::setAutomaticChecks, icon = PlayerIcons.Clock,
        subtitle = if (RuntimeSafety.mode.extensions) null else PAUSED_SETTING)
    SettingsDivider(withIcon = true)
    val status = when (update) {
        UpdateCheck.Disabled -> return
        UpdateCheck.Idle -> null
        UpdateCheck.Checking -> "正在检查…"
        UpdateCheck.UpToDate -> "已是最新版本"
        UpdateCheck.Failed -> "检查失败"
        is UpdateCheck.Available -> "发现新版本"
    }
    SettingsLine("检查更新", status, icon = SettingsIcons.Refresh, enabled = update != UpdateCheck.Checking,
        action = { updates.check() })
    if (update is UpdateCheck.Available) {
        SettingsDivider(withIcon = true)
        SettingsLink("查看新版本", update.release.url, SettingsIcons.Box, update.release.label)
    }
}

@Composable
internal fun SettingsLicenses() {
    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        SettingsSection("许可证") {
            SettingsLink("Coda", "$androidRepository/blob/HEAD/LICENSE", SettingsIcons.Document, "GNU AGPL v3.0")
            SettingsDivider(withIcon = true)
            if (BuildConfig.APPLICATION_ID == AndroidReleases.packageId) {
                SettingsLink("此版本源码", "$androidRepository/tree/v${BuildConfig.VERSION_NAME}", SettingsIcons.Code)
                SettingsDivider(withIcon = true)
            }
            SettingsLink("版权与第三方声明", "$androidRepository/blob/HEAD/NOTICE.md", SettingsIcons.Document)
        }
        SettingsSection("致谢") {
            SettingsLink("Coda 原项目", "https://github.com/Wow-CaiCai/Coda", SettingsIcons.Code)
            SettingsDivider(withIcon = true)
            SettingsLink("MeloX · youshen2", "$androidRepository/blob/HEAD/ThirdPartyNotices/MeloX.md",
                SettingsIcons.Code, "GPL-3.0-only")
            SettingsDivider(withIcon = true)
            SettingsLink("AMLL TTML DB", "$androidRepository/blob/HEAD/ThirdPartyNotices/AMLL-TTML-DB.md",
                SettingsIcons.Code, "CC0-1.0")
            SettingsDivider(withIcon = true)
            SettingsLink("BeatNet · Mojtaba Heydari", "$androidRepository/blob/HEAD/ThirdPartyNotices/BeatNet.md",
                SettingsIcons.Code, "CC BY 4.0")
            SettingsDivider(withIcon = true)
            SettingsLink("Haze", "$androidRepository/blob/HEAD/ThirdPartyNotices/Haze.md", SettingsIcons.Code)
            SettingsDivider(withIcon = true)
            SettingsLink("AndroidLiquidGlass (Backdrop)", "https://github.com/Kyant0/AndroidLiquidGlass/tree/1.0.1", SettingsIcons.Code)
            SettingsDivider(withIcon = true)
            SettingsLink("OpenCC", "https://github.com/BYVoid/OpenCC/tree/ver.1.1.9", SettingsIcons.Code)
            SettingsDivider(withIcon = true)
            SettingsLink("Lucide", "$androidRepository/blob/HEAD/ThirdPartyNotices/Lucide.md", SettingsIcons.Code)
        }
    }
}

@Composable
private fun SettingsLink(title: String, url: String, icon: ImageVector, detail: String? = null) {
    val notify = rememberCodaToast()
    val uriHandler = LocalUriHandler.current
    val caps = rememberTvSettingsCapabilities()
    var showQr by rememberSaveable(url) { mutableStateOf(false) }
    SettingsLine(title, detail, icon, kind = SettingsRowKind.Link, action = {
        if (caps.tvActive && !caps.canOpenBrowser) {
            CodaLogger.event(LogModule.TV, "tv.browser.unavailable")
            showQr = true
        } else {
            try {
                uriHandler.openUri(url)
            } catch (_: Exception) {
                if (caps.tvActive) {
                    CodaLogger.event(LogModule.TV, "tv.browser.unavailable")
                    showQr = true
                } else {
                    notify("无法打开链接")
                }
            }
        }
    })
    if (showQr) {
        TvExternalLinkQrDialog(title = title, url = url) { showQr = false }
    }
}
