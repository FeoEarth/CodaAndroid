// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal data class PlatformStyle(
    val shortName: String, val glyph: String?, val palette: List<Color>?,
    val preset: PlatformPreset? = null, val asset: PlatformMarkAsset? = null,
)

internal val LocalPlatformStyles = compositionLocalOf<Map<String, PlatformStyle>> { emptyMap() }

internal val MusicProvider.shortLabel: String
    @Composable get() = LocalPlatformStyles.current[sourceId]?.shortName.safeDisplayText() ?: label

// One subscription for the entire scene. A change in plugin status alone does not invalidate icons.
@Composable
internal fun rememberPlatformStyles(): Map<String, PlatformStyle> {
    val plugins by PluginHub.installed.collectAsStateWithLifecycle()
    return remember(plugins) {
        buildMap {
            for (record in plugins) for (source in record.manifest.sources) {
                if (!record.owns(source.id)) continue
                put(source.id, sourceStyle(record, source))
            }
        }
    }
}

@Composable
internal fun rememberSourceStyle(record: PluginRecord, source: PluginDeclaration): PlatformStyle =
    remember(record.id, record.digest, record.approved, source) { sourceStyle(record, source) }

internal fun sourceStyle(record: PluginRecord, source: PluginDeclaration): PlatformStyle {
    val palette = source.mark?.palette?.takeIf { it.size == 4 }?.map { hex ->
        Color(0xff000000L or hex.drop(1).toLong(16))
    }
    val preset = PlatformPresets.resolve(source.id,
        record.id.takeIf { record.manifest.sources.size == 1 },
        source.names.ifEmpty { setOfNotNull(source.name, source.shortName) })
    val asset = source.mark?.image?.takeIf { record.approved && source in record.manifest.sources }?.let {
        PlatformMarkAsset(record.id, record.digest, it, record.manifest.assets)
    }
    return PlatformStyle(source.shortName?.trim()?.ifBlank { null } ?: source.name,
        source.mark?.glyph, palette, preset, asset)
}

private val defaultPalette = listOf(Color(0xff4053aa), Color(0xff87b5ee), Color(0xff303c75), Color(0xffb9deff))

@Composable
internal fun pluginPalette(provider: MusicProvider) =
    LocalPlatformStyles.current[provider.sourceId]?.palette ?: defaultPalette

@Composable
internal fun platformTint(
    provider: MusicProvider, fallback: Color, background: Color = MaterialTheme.colorScheme.surface,
): Color {
    val style = LocalPlatformStyles.current[provider.sourceId]
    val label = style?.shortName ?: provider.label
    return remember(provider, style, label, background, fallback) {
        val brand = style?.brand ?: PlatformPresets.resolve(provider.sourceId, names = listOf(label))?.brand
        brand?.let { readablePlatformTint(it, background) } ?: fallback
    }
}

@Composable
internal fun platformTint(
    record: PluginRecord, source: PluginDeclaration, fallback: Color,
    background: Color = MaterialTheme.colorScheme.surface,
): Color {
    val brand = rememberSourceStyle(record, source).brand ?: return fallback
    return remember(brand, background) { readablePlatformTint(brand, background) }
}

private val PlatformStyle.brand get() = palette?.firstOrNull() ?: preset?.brand

// Preserve the palette when possible. Find the smallest adjustment toward black or white
// that keeps the mark at 3:1 against its actual background, including inverted surfaces.
internal fun readablePlatformTint(brand: Color, background: Color): Color {
    val surface = background.luminance() + .05f
    fun readable(color: Color): Boolean {
        val ink = color.luminance() + .05f
        return maxOf(ink, surface) >= 3f * minOf(ink, surface)
    }
    if (readable(brand)) return brand
    val target = if (surface / .05f > 1.05f / surface) Color.Black else Color.White
    var low = 0f
    var high = 1f
    repeat(7) {
        val fraction = (low + high) / 2
        if (readable(lerp(brand, target, fraction))) high = fraction else low = fraction
    }
    return lerp(brand, target, high)
}
