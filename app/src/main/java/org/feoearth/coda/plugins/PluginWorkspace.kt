// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext

/** The same settings session is rendered in the phone sheet or the tablet pane. */
internal val LocalPluginAction = staticCompositionLocalOf<((String?, SettingsPage) -> Unit)?> { null }

internal class PluginWorkspace(
    val intake: PluginIntake,
    private val navigation: MutableState<SettingsPage>,
    private val plugin: MutableState<String?>,
    private val returnFromPermissions: MutableState<SettingsPage?>,
) {
    val id get() = plugin.value
    val overlay get() = when {
        intake.catalog != null -> SettingsPage.PluginCatalog
        intake.batch != null -> SettingsPage.PluginReview
        else -> null
    }

    fun open(id: String, page: SettingsPage = SettingsPage.PluginDetail) {
        returnFromPermissions.value = navigation.value.takeIf { page == SettingsPage.PluginPermissions &&
            (it == SettingsPage.NetworkPermissions ||
            it in setOf(SettingsPage.PluginService, SettingsPage.PluginDiagnostics) && plugin.value == id) }
        plugin.value = id
        navigation.value = page
    }

    fun back(page: SettingsPage): SettingsPage =
        if (page == SettingsPage.PluginPermissions) returnFromPermissions.value ?: page.backPage else page.backPage

    fun dismissReview() {
        val batch = intake.batch
        if (batch != null && batch.current != null && batch.items.size > 1) batch.editing = -1
        else intake.stopBatch()
    }

    fun key(page: SettingsPage) = when {
        page == SettingsPage.PluginReview -> "${page.name}:${intake.batch?.id}"
        page == SettingsPage.PluginCatalog -> "${page.name}:${intake.catalog?.id}"
        page.pluginDetail -> "${page.name}:$id"
        else -> page.name
    }
}

@Composable
internal fun rememberPluginWorkspace(model: CodaModel, navigation: MutableState<SettingsPage>): PluginWorkspace {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val plugin = rememberSaveable { mutableStateOf<String?>(null) }
    val returnPage = rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    val workspace = remember(model, navigation) {
        val intake = PluginIntake(scope, context.contentResolver, context.resources) { model.customSources }
        PluginWorkspace(intake, navigation, plugin, returnPage)
    }
    LoadImportSources(workspace, navigation)
    return workspace
}

@Composable
private fun LoadImportSources(workspace: PluginWorkspace, navigation: MutableState<SettingsPage>) {
    val context = LocalContext.current.applicationContext
    val page = navigation.value
    val indexes = page.pluginDetail || page == SettingsPage.NetworkPermissions || page == SettingsPage.Plugins || page == SettingsPage.PluginIndexes
    val load = (indexes || page == SettingsPage.Sources) && RuntimeSafety.mode.extensions
    LaunchedEffect(workspace, load, indexes) {
        if (load) workspace.intake.initialize(context, indexes)
    }
}
