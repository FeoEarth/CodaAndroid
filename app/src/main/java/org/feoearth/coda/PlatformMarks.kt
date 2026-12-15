// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter

/** A packaged image or drawing is authoritative. A letter is only a fallback for an unbranded source. */
internal object PlatformMarks {
    @Composable
    operator fun get(provider: MusicProvider?): Painter {
        if (provider == null || provider.sourceId == "local" || provider.sourceId == "unknown")
            return rememberVectorPainter(PlayerIcons.Note)
        val style = LocalPlatformStyles.current[provider.sourceId]
        return painter(provider, style, style?.shortName ?: provider.label)
    }

    /** Settings can show disabled sources and several installations declaring the same source id. */
    @Composable
    fun forSource(record: PluginRecord, source: PluginDeclaration): Painter {
        val style = rememberSourceStyle(record, source)
        val provider = remember(source.id) { MusicProvider.of(source.id) }
        return painter(provider, style, style.shortName)
    }

    @Composable
    private fun painter(provider: MusicProvider, style: PlatformStyle?, label: String): Painter {
        val image = style?.asset?.let { PlatformMarkImages.rememberImage(it) }
        if (image != null) return remember(image) { image.painter() }
        val vector = remember(provider, style, label) {
            resolve(provider, style?.glyph, label, style?.preset)
        }
        return rememberVectorPainter(vector)
    }

    internal fun resolve(provider: MusicProvider, glyph: String?, shortName: String, preset: PlatformPreset? = null): ImageVector {
        val brand = preset ?: PlatformPresets.resolve(provider.sourceId, names = listOf(shortName))
        return PlatformGlyph.parse(glyph, allowLetter = brand == null) ?: brand?.vector ?: PlatformGlyph.initial(shortName)
    }
}
