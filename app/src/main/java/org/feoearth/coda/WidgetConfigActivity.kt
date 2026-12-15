// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.isEmpty
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WidgetConfigActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (id <= AppWidgetManager.INVALID_APPWIDGET_ID) return finish()
        enableEdgeToEdge()
        lifecycleScope.launch {
            // The configuration entry is exported for launchers. Only accept IDs actually bound to Coda.
            val initial = withContext(Dispatchers.IO) {
                val provider = widgetIds()[id] ?: return@withContext null
                val options = AppWidgetManager.getInstance(this@WidgetConfigActivity).getAppWidgetOptions(id)
                val width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
                val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
                val size = if (width > 0 && height > 0) widgetSize(width, height) else provider
                WidgetPreferences(this@WidgetConfigActivity).read(id) to size
            } ?: return@launch finish()
            setContent {
                CodaTheme {
                    ProvideGlassController {
                        WidgetEditor(initial.first, initial.second, cancel = { finish() }) { appearance ->
                            val saved = withContext(Dispatchers.IO) {
                                widgetIds().containsKey(id) && WidgetPreferences(this@WidgetConfigActivity).save(id, appearance)
                            }
                            if (saved) {
                                MusicWidgets.discover(applicationContext, configuring = true)
                                setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                                finish()
                            }
                            saved
                        }
                    }
                }
            }
        }
    }
}

/** Also available on launchers without the reconfigure affordance (including Android 8). */
@Composable
internal fun WidgetSettingsEntry() {
    val context = LocalContext.current
    val menu = rememberCodaMenuState()
    val scope = rememberCoroutineScope()
    val toast = rememberCodaToast()
    var instances by remember { mutableStateOf(emptyMap<Int, WidgetSize>()) }
    Box {
        SettingsLine("桌面小组件", kind = SettingsRowKind.Menu, subtitle = "为每个小组件选择风格和显示内容") {
            scope.launch {
                instances = withContext(Dispatchers.IO) { context.widgetIds() }
                if (instances.isEmpty()) toast("请先在桌面添加 Coda 小组件") else menu.open()
            }
        }
        CodaMenu(menu, "选择桌面小组件") {
            for ((id, size) in instances) CodaMenuItem("${stringResource(size.label)}  #$id") {
                menu.dismiss()
                context.startActivity(Intent(context, WidgetConfigActivity::class.java)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
            }
        }
    }
}

private val appearanceSaver = Saver<WidgetAppearance, String>(save = { it.encode() }, restore = { WidgetAppearance.decode(it) })

@Composable
private fun WidgetEditor(
    initial: WidgetAppearance, initialSize: WidgetSize, cancel: () -> Unit, save: suspend (WidgetAppearance) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    val toast = rememberCodaToast()
    var busy by remember { mutableStateOf(false) }
    var draft by rememberSaveable(stateSaver = appearanceSaver) { mutableStateOf(initial) }
    var size by rememberSaveable { mutableStateOf(initialSize) }
    BackHandler(enabled = busy) {}
    CodaMenuHost(Modifier.fillMaxSize().background(settingsBackground(false)).safeDrawingPadding()) {
        val split = maxWidth >= 700.dp || (maxWidth >= 550.dp && maxWidth > maxHeight)
        val scrollAll = maxHeight < 510.dp
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CodaAction(cancel, enabled = !busy) { Text("取消") }
                Text("小组件外观", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface)
                CodaAction({
                    busy = true
                    scope.launch {
                        try {
                            if (!save(draft)) toast("未能保存，请检查小组件是否仍在桌面")
                        } finally { busy = false }
                    }
                }, enabled = !busy, prominent = true) { Text("保存") }
            }
            val preview: @Composable () -> Unit = {
                WidgetPreview(draft, size)
                CodaSegmentedControl(listOf("紧凑", "标准", "大型"), size.ordinal, "预览尺寸",
                    Modifier.padding(vertical = 8.dp)) { size = WidgetSize.entries[it] }
            }
            val options: @Composable () -> Unit = {
                WidgetOptions(draft) { if (!busy) draft = it }
            }
            if (split) {
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { preview() }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { options() }
                }
            } else {
                Column(if (scrollAll) Modifier.verticalScroll(rememberScrollState()) else Modifier.weight(1f)) {
                    preview()
                    Column(if (scrollAll) Modifier else Modifier.weight(1f).verticalScroll(rememberScrollState())) { options() }
                }
            }
        }
    }
}

@Composable
private fun WidgetOptions(draft: WidgetAppearance, update: (WidgetAppearance) -> Unit) {
    SettingsSection("材质") {
        SettingsChoice("风格", draft.style, WidgetStyle.entries, WidgetStyle::label) { update(draft.copy(style = it)) }
        SettingsDivider()
        val label = if (draft.style == WidgetStyle.Minimal) "文字和按钮亮度" else "背景不透明度"
        SettingsLine(label, "${draft.opacity}%")
        CodaSlider(draft.opacity, 0..100, label, "${draft.opacity}%", { update(draft.copy(opacity = it)) }, {},
            modifier = Modifier.padding(horizontal = 12.dp), increment = 5)
        if (draft.allowsDarkInk) {
            SettingsDivider()
            SettingsToggle("深色文字和图标", draft.darkInk, { update(draft.copy(darkInk = it)) }, subtitle = "适合浅色壁纸")
        }
        if (draft.style == WidgetStyle.Tinted) {
            SettingsDivider()
            SettingsToggle("模糊封面纹理", draft.texture, { update(draft.copy(texture = it)) })
        }
    }
    Spacer(Modifier.height(14.dp))
    SettingsSection("显示内容", footer = "实际布局会随桌面尺寸调整。播放按钮始终保留。") {
        WidgetContent.entries.forEachIndexed { index, option ->
            if (index != 0) SettingsDivider()
            val hint = when (option.minimum) {
                WidgetSize.Compact -> null
                WidgetSize.Standard -> "标准和大型"
                WidgetSize.Large -> "仅大型"
            }
            SettingsToggle(option.label, option in draft.content, { enabled ->
                update(draft.copy(content = if (enabled) draft.content + option else draft.content - option))
            }, subtitle = hint)
        }
    }
    Spacer(Modifier.height(24.dp))
}

private data class PreviewData(val state: WidgetPlayback, val art: Bitmap?)

@Composable
private fun WidgetPreview(appearance: WidgetAppearance, size: WidgetSize) {
    val app = LocalContext.current.applicationContext
    val sample by produceState<PreviewData?>(null, app) {
        val state = MusicWidgets.snapshot(app)
        val displayed = if (state.track != null) state else state.copy(
            track = Track("preview", "山谷回声", "Coda"), position = 65_000, duration = 180_000)
        value = PreviewData(displayed, app.systemCover(state.track?.artwork, 192))
    }
    val light = appearance.allowsDarkInk && appearance.darkInk
    val backdrop = remember(light) {
        Brush.linearGradient(if (light) listOf(Color(0xffc6e1e6), Color(0xffdbd6ef), Color(0xffffddcf))
            else listOf(Color(0xff587685), Color(0xff474060), Color(0xffa36861)))
    }
    Box(Modifier.fillMaxWidth().height(if (size == WidgetSize.Large) 206.dp else 124.dp)
        .background(backdrop, RoundedCornerShape(24.dp)).padding(8.dp), contentAlignment = Alignment.Center) {
        val data = sample ?: return@Box
        key(size) {
            val remote by produceState<RemoteViews?>(null, appearance, data) {
                value = withContext(Dispatchers.Default) {
                    widgetViews(app, size, data.state, data.art, appearance, preview = true)
                }
            }
            val area = when (size) {
                WidgetSize.Compact -> Modifier.size(136.dp, 62.dp)
                WidgetSize.Standard -> Modifier.widthIn(max = 400.dp).fillMaxWidth().height(68.dp)
                WidgetSize.Large -> Modifier.widthIn(max = 400.dp).fillMaxWidth().height(186.dp)
            }
            AndroidView(factory = { FrameLayout(it) }, modifier = area, update = { container ->
                val views = remote ?: return@AndroidView
                if (container.isEmpty()) container.addView(views.apply(container.context, container))
                else views.reapply(container.context, container.getChildAt(0))
            })
        }
    }
}
