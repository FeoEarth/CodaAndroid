// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun LyricsSettings(model: CodaModel) {
    val tv = LocalTvEnvironment.current.active
    val report = rememberCodaToast()
    val safUnavailable = if (tv) stringResource(R.string.tv_saf_unavailable) else "无法打开文件夹选择器"
    val pickLyricFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        model.lyricFiles.authorize(uri, report)
    }
    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        if (!tv) DesktopLyricSettings()
        SettingsSection {
            SettingsToggle("显示歌词翻译", model.showTranslation, model::changeLyricTranslation)
            SettingsDivider()
            SettingsToggle("显示罗马音", model.showRomanization, model::changeLyricRomanization)
            SettingsDivider()
            SettingsToggle("联网匹配本地歌曲歌词", model.lyricsStore.localNetwork, model.lyricsStore::changeLocalNetwork)
            SettingsDivider()
            SettingsLine("同名歌词目录", if (model.lyricsStore.folder == null) "选择文件夹" else "已授权",
                kind = SettingsRowKind.Page, action = {
                    runWithRecoverableUiFailure(safUnavailable, { pickLyricFolder.launch(null) }, report)
                })
        }
    }
}
