// SPDX-License-Identifier: AGPL-3.0-or-later
// SwiftUI Path descriptions from Coda's PluginSDK and PlatformMark.swift (575e364).
package org.feoearth.coda

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Typeface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.toPath
import androidx.compose.ui.unit.dp
import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

/** Only drawings are cached. Platform ownership, fallback and tint are resolved by the caller. */
internal object PlatformGlyph {
    private const val MaxCommands = 512
    private const val MaxContours = 64
    private const val MaxCharacterLength = 16
    private val ink = SolidColor(Color.Black)
    val ring = PathParser().parsePathString("M12,2.4A9.6,9.6 0 1 1 12,21.6A9.6,9.6 0 1 1 12,2.4Z").toNodes()
    private val parsed = object : LinkedHashMap<String, ImageVector?>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageVector?>) = size > 64
    }

    fun parse(raw: String?, allowLetter: Boolean = true): ImageVector? {
        if (raw == null || raw.length > MAX_PLATFORM_GLYPH_LENGTH) return null
        val glyph = raw.trim().ifEmpty { return null }
        // A Swift path always contains whitespace. Do not build or cache a letter when a
        // preset already exists, even if another platform previously cached this letter.
        if (!allowLetter && glyph.none(Char::isWhitespace)) return null
        return synchronized(parsed) {
            // Cache rejected paths as well, especially for repeated rows.
            if (glyph in parsed) return parsed[glyph]
            val icon = if (glyph.length <= MaxCharacterLength && firstCharacter(glyph) == glyph) {
                letter(glyph)
            } else {
                swiftPath(glyph)?.let { vector(it, false) }
            }
            parsed[glyph] = icon
            icon
        }
    }

    fun initial(name: String): ImageVector =
        parse(firstCharacter(name.trimStart())) ?: parse("?") ?: vector(emptyList(), true)

    private fun firstCharacter(text: String): String? {
        if (text.isEmpty()) return null
        if (text.length == 1 || (text.first().code < 128 && text[1].code < 128)) return text.take(1)
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text.take(MaxCharacterLength + 1))
        val end = iterator.next()
        return if (end in 1..MaxCharacterLength) text.substring(0, end) else null
    }

    private fun vector(nodes: List<PathNode>, circled: Boolean) =
        ImageVector.Builder(if (circled) "Letter" else "Glyph", 24.dp, 24.dp, 24f, 24f).apply {
            if (nodes.isNotEmpty()) addPath(nodes, fill = ink)
            if (circled) addPath(ring, stroke = ink, strokeLineWidth = 1.8f)
        }.build()

    @Suppress("DEPRECATION") // Path.computeBounds(RectF, Boolean) is available from API 1.
    private fun letter(glyph: String): ImageVector? {
        val text = Normalizer.normalize(glyph, Normalizer.Form.NFC)
        if (Character.getType(text.codePointAt(0)) == Character.SURROGATE.toInt() || text.any(Char::isISOControl)) return null
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        }
        if (!paint.hasGlyph(text)) return null
        val path = Path()
        paint.getTextPath(text, 0, text.length, 0f, 0f, path)
        if (path.isEmpty) return null
        val bounds = RectF()
        path.computeBounds(bounds, true)
        if (bounds.isEmpty) return null
        val scale = minOf(1f, 12f / maxOf(bounds.width(), bounds.height()))
        // API 26 provides the outline including holes. Equal distances denote a new contour.
        val points = if (android.os.Build.VERSION.SDK_INT >= 26) path.approximate(.025f)
            else sampleContours(path) ?: return null
        if (points.size !in 9..6144) return null
        val nodes = ArrayList<PathNode>(points.size / 3)
        for (i in points.indices step 3) {
            val x = 12f + (points[i + 1] - bounds.centerX()) * scale
            val y = 12f + (points[i + 2] - bounds.centerY()) * scale
            if (i == 0 || points[i] == points[i - 3]) {
                if (i > 0) nodes += PathNode.Close
                nodes += PathNode.MoveTo(x, y)
            } else nodes += PathNode.LineTo(x, y)
        }
        nodes += PathNode.Close
        return vector(nodes, true)
    }

    // Match Path.approximate's repeated distance at each contour boundary, including holes.
    private fun sampleContours(path: Path): FloatArray? {
        val measure = android.graphics.PathMeasure(path, true)
        val point = FloatArray(2)
        val points = FloatArray(6144)
        var index = 0
        var distance = 0f
        do {
            val length = measure.length
            if (length <= 0f) continue
            val steps = kotlin.math.ceil(length / .15f).toInt()
            if (steps >= (points.size - index) / 3) return null
            for (step in 0..steps) {
                val offset = length * (step.toFloat() / steps)
                if (!measure.getPosTan(offset, point, null)) return null
                points[index++] = distance + offset
                points[index++] = point[0]
                points[index++] = point[1]
            }
            distance += length
        } while (measure.nextContour())
        return points.copyOf(index)
    }

    private val whitespace = Regex("\\s+")
    private val number = Regex("""[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?""")

    // Absolute coordinates precede each command. Never feed untrusted text into an SVG parser.
    private fun swiftPath(glyph: String): List<PathNode>? {
        val points = FloatArray(6)
        val nodes = ArrayList<PathNode>()
        var count = 0
        var contours = 0
        for (token in glyph.splitToSequence(whitespace)) {
            if (nodes.size >= MaxCommands || token.length > 24) return null
            if (number.matches(token)) {
                val value = token.toFloatOrNull() ?: return null
                if (count == points.size || !value.isFinite() || value !in -96f..96f) return null
                points[count++] = value
                continue
            }
            if (token != "m" && (nodes.isEmpty() || nodes.last() == PathNode.Close)) return null
            nodes += when {
                token == "m" && count == 2 && ++contours <= MaxContours -> PathNode.MoveTo(points[0], points[1])
                token == "l" && count == 2 -> PathNode.LineTo(points[0], points[1])
                token == "q" && count == 4 -> PathNode.QuadTo(points[0], points[1], points[2], points[3])
                token == "c" && count == 6 -> PathNode.CurveTo(points[0], points[1], points[2], points[3], points[4], points[5])
                token == "h" && count == 0 && nodes.last() !is PathNode.MoveTo -> PathNode.Close
                else -> return null
            }
            count = 0
        }
        if (count != 0 || nodes.lastOrNull() is PathNode.MoveTo) return null
        // Reject empty, off-grid and zero-area drawings after applying the actual non-zero fill.
        val path = nodes.toPath().asAndroidPath()
        path.transform(Matrix().apply { setScale(4f, 4f) })
        return nodes.takeIf { Region().setPath(path, Region(0, 0, 96, 96)) }
    }
}
