// SPDX-License-Identifier: AGPL-3.0-or-later
// Geometry, palettes and cloud transforms from QishuiScenesModule and ListeningModeCard in Coda v0.1.5.
package org.feoearth.coda

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas as BitmapCanvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.LruCache
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class ListeningMood(val palette: List<Int>, val turn: Int) {
    companion object {
        private val moods = listOf(
            listOf(0x18A83A, 0x9AD03A, 0x0B5A2C, 0x22B3A0) to "default chill lying_flat",
            listOf(0x00B596, 0x7FE8C8, 0x045E5C, 0x2FB9DE) to "fresh calm heal clean_up",
            listOf(0x0A8BFF, 0x5FD6FF, 0x00409E, 0x1FC9C0) to "beach travel bath fish",
            listOf(0x2B6BFF, 0x85B8FF, 0x0B2A94, 0x6A63FF) to "commute car_mode english",
            listOf(0x3B3FD8, 0x8F7BFF, 0x140F5E, 0x6A35D0) to "night_time bedtime slow_motion",
            listOf(0x12799C, 0x55C2D6, 0x07324F, 0x2A5FB8) to "focus library non_vocal",
            listOf(0x3A5FC0, 0x8FA3E8, 0x14204F, 0x6A4FB0) to "emo breakup rain",
            listOf(0x8A2BFF, 0xFF4FD8, 0x2A0A7A, 0x2296FF) to "electronic game dj douyin_roam",
            listOf(0xC81F9E, 0xFF7AB8, 0x4A0A6B, 0x7A2BE0) to "ktv drunk rnb",
            listOf(0xFF3F7F, 0xFF9EB8, 0xA0104F, 0xFF6F61) to "familiar love_song sweet_girl kpop jpop",
            listOf(0xFF3B1F, 0xFF9A3D, 0x9A0A14, 0xF0386B) to "sport rock rap",
            listOf(0xFF8A00, 0xFFCB3A, 0xB83A00, 0xFF5F3A) to "happy get_up lucky child",
            listOf(0xC8662B, 0xF2B26A, 0x66280F, 0xB8452F) to "folk country nostalgic classic",
            listOf(0xD6283A, 0xF2A65A, 0x6E0F1E, 0xC8502B) to "chinese_style cantonese",
        )
        private val byMode = moods.mapIndexed { index, (_, names) -> names.split(' ').associateWith { index } }
            .fold(emptyMap<String, Int>(), Map<String, Int>::plus)

        fun of(mode: String): ListeningMood {
            val name = mode.removePrefix("scene_mode_")
            val hash = name.encodeToByteArray().fold(0) { value, byte -> (value * 31 + (byte.toInt() and 255)) and 0xffff }
            return ListeningMood(moods[byMode[name] ?: hash % moods.size].first, hash % 8 * 45)
        }
    }
}

private object ListeningModeArtwork {
    data class Artwork(val backdrop: Bitmap, val icon: Bitmap?)
    private val cache = LruCache<String, Artwork>(64)
    private val safeMode = Regex("[a-z0-9_]{1,64}")

    @Synchronized
    fun load(context: Context, mode: String): Artwork = cache[mode] ?: Artwork(render(ListeningMood.of(mode)), icon(context, mode))
        .also { cache.put(mode, it) }

    private fun icon(context: Context, mode: String): Bitmap? {
        val safe = mode.takeIf(safeMode::matches) ?: "default"
        return listOf(safe, "scene_mode_${safe.removePrefix("scene_mode_")}", "default").distinct().firstNotNullOfOrNull { key ->
            runCatching { context.assets.open("qishui-modes/$key.png").use { BitmapFactory.decodeStream(it) } }.getOrNull()
        }
    }

    private fun render(mood: ListeningMood): Bitmap {
        val bitmap = Bitmap.createBitmap(78, 78, Bitmap.Config.ARGB_8888)
        val canvas = BitmapCanvas(bitmap)
        canvas.scale(.75f, .75f)
        val side = 104f
        val center = side / 2f
        val colors = mood.palette.map { it or 0xff000000.toInt() }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, side, side, colors[0], colors[3], Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, side, side, paint)
        paint.shader = null
        paint.maskFilter = BlurMaskFilter(11f, BlurMaskFilter.Blur.NORMAL)
        canvas.save()
        canvas.rotate(mood.turn.toFloat(), center, center)
        fun cloud(index: Int, width: Float, height: Float, x: Float, y: Float, angle: Float) {
            val cx = center + x * side
            val cy = center + y * side
            val rx = width * center
            val ry = height * center
            paint.color = colors[index]
            canvas.save()
            canvas.rotate(angle, cx, cy)
            canvas.drawOval(cx - rx, cy - ry, cx + rx, cy + ry, paint)
            canvas.restore()
        }
        cloud(1, .75f, .4f, .28f, -.24f, 28f)
        cloud(3, .8f, .44f, .2f, .22f, -18f)
        cloud(2, .6f, .17f, -.1f, .04f, -24f)
        cloud(0, .9f, .3f, -.2f, -.26f, -30f)
        canvas.restore()
        paint.maskFilter = null
        paint.shader = RadialGradient(0f, 0f, side * .7f, mood.palette[2] or (89 shl 24), mood.palette[2], Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, side, side, paint)
        paint.shader = LinearGradient(0f, 0f, 0f, side, intArrayOf(mood.palette[2], mood.palette[2] or (179 shl 24)),
            floatArrayOf(.4f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, side, side, paint)
        return bitmap
    }
}

internal fun sceneServiceLabel(code: String?) = when (code) {
    "signer-token-required" -> R.string.home_scenes_token_missing
    "signer-token-rejected" -> R.string.home_scenes_token_rejected
    "signer-account" -> R.string.home_scenes_authorize_account
    "signer-permission" -> R.string.home_scenes_authorize_guest
    else -> R.string.signing_title
}

@Composable
internal fun SceneShelf(
    provider: MusicProvider, shelf: HomeScenes, inset: Dp, pending: String?, active: String?,
    playbackIssue: SceneIssue?, showService: Boolean, playing: () -> Boolean, retry: () -> Unit, login: () -> Unit,
    playbackCode: String? = null, onScene: (ListeningScene) -> Unit,
) {
    val issue = shelf.displayIssue(playbackIssue)
    val settings = LocalPluginAction.current
    val enabled = issue == null || issue == SceneIssue.Retry
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        AggregateSectionHeader(provider, stringResource(R.string.home_scenes), inset, null, trailing = {
            when (issue) {
                SceneIssue.Service -> if (showService) {
                    val plugin = PluginHub.owner(provider.sourceId)
                    TextButton(onClick = { settings?.invoke(plugin, SettingsPage.PluginService) },
                        enabled = settings != null && plugin != null) {
                        val code = if (shelf.issue == SceneIssue.Service) shelf.failureCode else playbackCode
                        Text(stringResource(sceneServiceLabel(code)), maxLines = 1)
                    }
                    if (shelf.issue == SceneIssue.Service && shelf.mayRetry) {
                        TextButton(onClick = retry) { Text(stringResource(R.string.home_scenes_retry), maxLines = 1) }
                    }
                }
                SceneIssue.Permission -> {
                    val plugin = PluginHub.owner(provider.sourceId)
                    TextButton(onClick = { settings?.invoke(plugin, SettingsPage.PluginPermissions) },
                        enabled = settings != null && plugin != null) { Text(SettingsPage.PluginPermissions.title) }
                }
                SceneIssue.Login -> TextButton(onClick = login) { Text(stringResource(R.string.home_scenes_login)) }
                SceneIssue.Retry -> TextButton(onClick = retry, enabled = !shelf.refreshing) {
                    Text(stringResource(R.string.home_scenes_retry), maxLines = 1)
                }
                null -> {
                    if (shelf.loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else if (playbackIssue == SceneIssue.Retry)
                        Text(stringResource(R.string.home_scenes_unavailable), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        })
        ListeningScenesModule(shelf.modes, shelf.loading, pending, active, playing, inset, enabled, onScene)
    }
}

@Composable
internal fun ListeningScenesModule(
    scenes: List<ListeningScene>, fetching: Boolean, pending: String?, active: String?,
    playing: () -> Boolean, inset: Dp, enabled: Boolean = true, onScene: (ListeningScene) -> Unit,
) {
    val scale = LocalDensity.current.fontScale.coerceIn(.85f, 1.6f)
    val shown = scenes.ifEmpty { ListeningScene.preferences }
    val placeholder = fetching && scenes.isEmpty()
    val rows = sceneRowCount(shown.size)
    val columns = (shown.size + rows - 1) / rows
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = constraints.maxWidth
        val side = with(LocalDensity.current) {
            sceneSidePx(shown.size, width - 2 * inset.roundToPx(), 10.dp.roundToPx(),
                (104.dp * scale).roundToPx(), scale > 1f).toDp().coerceAtLeast(80.dp)
        }
        key(shown.firstOrNull()?.mode, rows, placeholder) {
            LazyRow(contentPadding = PaddingValues(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top) {
                val columnKeys = stableLazyKeys(List(columns) { column ->
                    shown.getOrNull(column * rows)?.mode ?: "placeholder-$column"
                })
                itemsIndexed(List(columns) { it }, key = { column, _ -> columnKeys[column] }) { _, column ->
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        repeat(rows) { row ->
                            val scene = shown.getOrNull(column * rows + row)
                            if (scene != null) {
                                val current = pending == null && scene.mode == active
                                ListeningModeCard(scene, side, scale, pending == scene.mode, current,
                                    playing = current && playing(), enabled = enabled && !placeholder, onClick = { onScene(scene) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ListeningModeCard(scene: ListeningScene, side: Dp, scale: Float, loading: Boolean, current: Boolean,
    playing: Boolean, enabled: Boolean, onClick: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val artwork by produceState<ListeningModeArtwork.Artwork?>(null, scene.mode) {
        value = withContext(Dispatchers.Default) { ListeningModeArtwork.load(context, scene.mode) }
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val motion = !LocalReducedMotion.current
    val press by animateFloatAsState(if (pressed && motion) .97f else 1f,
        if (motion) CodaMotion.press else snap(), label = "Scene press")
    val shape = ContinuousArtworkShape(18.dp)
    val fallback = remember(scene.mode) { Color(ListeningMood.of(scene.mode).palette.first() or 0xff000000.toInt()) }
    val titleStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = (14f * scale / LocalDensity.current.fontScale).sp,
        fontWeight = FontWeight.SemiBold, shadow = Shadow(Color.Black.copy(alpha = .25f), Offset(0f, 1f), 3f))
    Box(Modifier.size(side).alpha(if (enabled) 1f else .55f).graphicsLayer { scaleX = press; scaleY = press }
        .clip(shape).background(fallback).border(.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = .08f), shape)
        .semantics { selected = current }
        .clickable(interactionSource = interaction, indication = null, enabled = enabled && !loading,
            onClickLabel = stringResource(R.string.home_scenes_play), role = Role.Button, onClick = onClick)) {
        artwork?.let { card ->
            Image(card.backdrop.asImageBitmap(), null, Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
            card.icon?.let { bitmap ->
                Image(bitmap.asImageBitmap(), null, Modifier.align(Alignment.TopStart).padding(11.dp * scale).size(34.dp * scale)
                    .shadow(3.dp, CircleShape, clip = false, ambientColor = Color.Black.copy(.18f), spotColor = Color.Black.copy(.18f)),
                    colorFilter = ColorFilter.tint(Color.White), contentScale = ContentScale.Fit)
            }
        }
        Text(scene.title, Modifier.align(Alignment.BottomStart).padding(horizontal = 12.dp * scale, vertical = 11.dp * scale),
            color = Color.White, style = titleStyle, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (current) Box(Modifier.matchParentSize().padding(3.dp).border(1.5.dp, Color.White.copy(alpha = .9f), ContinuousArtworkShape(15.dp)))
        Box(Modifier.align(Alignment.TopEnd).padding(13.dp * scale)) {
            when {
                loading -> CircularProgressIndicator(Modifier.size(14.dp), color = Color.White, strokeWidth = 1.5.dp)
                current -> PlayingIndicator(playing, tint = Color.White)
            }
        }
    }
}
