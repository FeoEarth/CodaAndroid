// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda v0.1.5 SearchIdentity.swift.
package org.feoearth.coda

import java.util.Locale
import kotlin.math.abs

internal class SearchIdentity private constructor(
    private val kind: CatalogKind,
    private val title: String,
    private val editions: Set<String>,
    private val credits: List<Set<String>>,
    private val album: String = "",
    private val duration: Long = 0,
    private val size: Int = 0,
    private val isrc: String? = null,
) {
    val buckets: Set<String> get() = if (kind == CatalogKind.Artists) credits.first() else setOf(title)

    fun matches(other: SearchIdentity): Boolean = matches(other, recording = false)

    private fun matches(other: SearchIdentity, recording: Boolean): Boolean {
        if (kind != other.kind || title != other.title || editions != other.editions) return false
        if (kind == CatalogKind.Artists) return credits.first().any(other.credits.first()::contains)
        if (credits.none { it.any(other.credits.first()::contains) } ||
            other.credits.none { it.any(credits.first()::contains) }) return false
        return if (kind == CatalogKind.Songs) {
            val tolerance = if ("live" in editions) 1000 else 3000
            val sameCode = isrc != null && isrc == other.isrc
            if (isrc != null && other.isrc != null && !sameCode) return false
            (album.isNotEmpty() && album == other.album || recording && sameCode) &&
                duration > 0 && other.duration > 0 && abs(duration - other.duration) <= tolerance
        } else {
            val small = minOf(size, other.size)
            val large = maxOf(size, other.size)
            small <= 0 || if (large - small <= 2) small > 1 || large == 1 else small >= large * .7
        }
    }

    companion object {
        private val decorated = Regex("""\p{So}|[\p{IsHan}][.。·,，'~_\-]+\s*$""")
        private val creditSeparator = Regex("""\s*/\s*|[、,，;&＆]""")
        private val edition = Regex("""(版|本|ver|version|mix|remaster(ed)?|deluxe|edition)$|^(part|pt|vol|disc)?\d+$|^第.+[集章部季辑期]""")
        private val plain = setOf("原版", "正式版", "完整版", "专辑版", "albumversion", "originalversion")

        fun song(track: Track): SearchIdentity? = song(track, recording = false)

        fun sameRecording(left: Track, right: Track): Boolean {
            val first = song(left, recording = true) ?: return false
            val second = song(right, recording = true) ?: return false
            return first.matches(second, recording = true)
        }

        private fun song(track: Track, recording: Boolean): SearchIdentity? {
            val album = base(track.album)
            val code = LyricMatching.validIsrc(track.isrc)
            if (album.isEmpty() && (!recording || code == null)) return null
            val artists = LyricMatching.artists(track).flatMap { credit(it.name, it.aliases) }
            return make(CatalogKind.Songs, track.title, artists, album, track.duration, isrc = code)
        }

        fun collection(entry: CatalogEntry): SearchIdentity? = when (entry.kind) {
            CatalogKind.Artists -> spellings(entry.title).takeIf { it.isNotEmpty() && !decorated.containsMatchIn(entry.title) }
                ?.let { SearchIdentity(entry.kind, "", emptySet(), listOf(it)) }
            CatalogKind.Albums -> make(entry.kind, entry.title, credit(entry.subtitle), size = entry.trackCount)
            else -> null
        }

        private fun base(text: String) = if (text.isEmpty()) "" else LyricTitle.of(text).base.ifEmpty { LyricTextIdentity.key(text) }

        private fun make(kind: CatalogKind, raw: String, credits: List<Set<String>>,
            album: String = "", duration: Long = 0, size: Int = 0, isrc: String? = null): SearchIdentity? {
            if (credits.isEmpty()) return null
            val title = LyricTitle.of(raw)
            val name = title.base.ifEmpty { LyricTextIdentity.key(raw) }
            if (name.isEmpty()) return null
            val editions = if (title.versions.isEmpty() && title.annotations.isEmpty() && title.variantDetails.isEmpty()) {
                emptySet()
            } else {
                title.versions + title.annotations.filter { edition.containsMatchIn(it) && it !in plain } +
                    title.variantDetails.flatMap { (tag, names) -> names.map { "$tag:$it" } }
            }
            return SearchIdentity(kind, name, editions, credits, album, duration, size, isrc)
        }

        private fun credit(name: String, aliases: List<String> = emptyList()): List<Set<String>> {
            val parts = creditSeparator.split(name).map(String::trim).filter(String::isNotEmpty)
            return (if (parts.size > 1) parts + name else parts).mapIndexed { index, part ->
                spellings(part) + if (index == 0) aliases.flatMap(::spellings) else emptyList()
            }.filter(Set<String>::isNotEmpty)
        }

        private fun spellings(name: String): Set<String> {
            if (name.isEmpty()) return emptySet()
            if (decorated.containsMatchIn(name)) return setOf(name.trim().lowercase(Locale.ROOT))
            var hasBracket = false
            for (i in 0 until name.length) {
                val c = name[i]
                if (c == '(' || c == '（' || c == '[' || c == '【') {
                    hasBracket = true
                    break
                }
            }
            if (!hasBracket) {
                val single = LyricTextIdentity.artist(name)
                return if (single.isEmpty()) emptySet() else setOf(single)
            }
            val outside = StringBuilder(name.length)
            val inside = StringBuilder()
            var depth = 0
            for (i in 0 until name.length) {
                val char = name[i]
                when {
                    char == '(' || char == '（' || char == '[' || char == '【' -> { depth++; inside.append(' ') }
                    char == ')' || char == '）' || char == ']' || char == '】' -> depth = (depth - 1).coerceAtLeast(0)
                    depth > 0 -> inside.append(char)
                    else -> outside.append(char)
                }
            }
            return buildSet {
                LyricTextIdentity.artist(name).takeIf(String::isNotEmpty)?.let(::add)
                LyricTextIdentity.artist(outside.toString()).takeIf(String::isNotEmpty)?.let(::add)
                LyricTextIdentity.artist(inside.toString()).takeIf(String::isNotEmpty)?.let(::add)
            }
        }
    }
}
