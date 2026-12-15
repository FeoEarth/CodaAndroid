// SPDX-License-Identifier: AGPL-3.0-or-later
// Recording identity and score weights adapted from Coda's LyricsMatching.swift and LyricsTitle.swift.
package org.feoearth.coda

import java.util.Locale
import kotlin.math.abs

internal class LyricTitle private constructor(raw: String, @Suppress("UNUSED_PARAMETER") parsed: Boolean) {
    constructor(raw: String) : this(raw, true)

    val searchTitle: String
    val base: String
    val versions: Set<String>
    val variantDetails: Map<String, Set<String>>
    val annotations: List<String>

    init {
        val outside = StringBuilder(raw.length)
        var inside: StringBuilder? = null
        var segments: MutableList<String>? = null
        var depth = 0
        for (i in 0 until raw.length) {
            val char = raw[i]
            when {
                isOpenBracket(char) -> {
                    if (depth++ > 0) (inside ?: StringBuilder().also { inside = it }).append(char)
                }
                isCloseBracket(char) && depth > 0 -> {
                    if (--depth == 0) {
                        val buf = inside
                        if (buf != null) {
                            (segments ?: mutableListOf<String>().also { segments = it }) += buf.toString()
                            buf.clear()
                        }
                    } else inside?.append(char)
                }
                depth > 0 -> (inside ?: StringBuilder().also { inside = it }).append(char)
                else -> outside.append(char)
            }
        }
        if (inside != null && inside!!.isNotEmpty()) outside.append(inside)
        var title = outside.toString().trim()
        val suffix = suffixStart.find(title)
        if (suffix != null) {
            (segments ?: mutableListOf<String>().also { segments = it }) += title.substring(suffix.range.last + 1)
            title = title.substring(0, suffix.range.first).trim()
        }
        searchTitle = title.ifBlank { raw.trim() }
        base = LyricTextIdentity.key(searchTitle)
        if (segments.isNullOrEmpty()) {
            versions = emptySet()
            variantDetails = emptyMap()
            annotations = emptyList()
        } else {
            val tags = mutableSetOf<String>()
            val names = mutableListOf<String>()
            val details = mutableMapOf<String, MutableSet<String>>()
            for (part in segments!!) {
                val normalized = LyricTextIdentity.simplified(part).lowercase(Locale.ROOT)
                var singleTag: String? = null
                var foundCount = 0
                for ((tagName, regex) in versionPatternEntries) {
                    if (regex.containsMatchIn(normalized)) {
                        tags += tagName
                        if (foundCount == 0) singleTag = tagName
                        foundCount++
                    }
                }
                if (foundCount == 0 && !nonName.containsMatchIn(normalized)) {
                    val k = LyricTextIdentity.key(part)
                    if (k.isNotEmpty()) names += k
                }
                if (foundCount == 1 && singleTag != null) {
                    val modifier = when (singleTag) {
                        "live" -> liveYear.find(normalized)?.value.orEmpty()
                        "remix", "dj" -> LyricTextIdentity.key(versionPatterns.getValue(singleTag)
                            .replace(normalized, "").replace(genericVersionLabel, ""))
                        "speed" -> speed.find(normalized)?.groupValues?.get(1).orEmpty()
                        else -> ""
                    }
                    if (modifier.isNotEmpty()) details.getOrPut(singleTag, ::mutableSetOf).add(modifier)
                }
            }
            versions = tags
            variantDetails = details
            annotations = names
        }
    }

    fun names(aliases: List<String> = emptyList()): Set<String> {
        if (annotations.isEmpty() && aliases.isEmpty()) {
            return if (base.isEmpty()) emptySet() else setOf(base)
        }
        return buildSet {
            if (base.isNotEmpty()) add(base)
            for (a in annotations) if (a.isNotEmpty()) add(a)
            for (alias in aliases) {
                val b = of(alias).base
                if (b.isNotEmpty()) add(b)
            }
        }
    }

    companion object {
        private val cache = FastLruCache<String, LyricTitle>(1024)

        fun of(raw: String): LyricTitle {
            if (raw.length <= 200) {
                return cache.getOrPut(raw) { LyricTitle(raw, true) }
            }
            return LyricTitle(raw, true)
        }

        private fun isOpenBracket(c: Char): Boolean =
            c == '(' || c == '[' || c == '（' || c == '【' || c == '〔'

        private fun isCloseBracket(c: Char): Boolean =
            c == ')' || c == ']' || c == '）' || c == '】' || c == '〕'

        private val suffixStart = Regex("""\s+[-–—－]\s+|\s+(?:feat\.?|ft\.?|featuring)\s+""", RegexOption.IGNORE_CASE)
        private val liveYear = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""")
        private val speed = Regex("""(\d+(?:\.\d+)?)\s*[x×]""")
        private val genericVersionLabel = Regex("""\b(?:ver|version|official)\b|版本|版""")
        private val nonName = Regex("""电影|电视剧|主题曲|插曲|片头曲|片尾曲|より|feat\.?|^from\s""")
        private val versionPatterns = mapOf(
            "live" to """\blive\b|现场|演唱会|音乐会|ライブ""",
            "inst" to """伴奏|\binst\b|instrumental|karaoke|off\s*vocal|オフボーカル|纯音乐版|消音""",
            "remix" to """remix|\brmx\b|\bmix\b""",
            "dj" to """\bdj\b|dj版|慢摇""",
            "acoustic" to """acoustic|不插电|unplugged""",
            "piano" to """钢琴|piano""",
            "guitar" to """吉他|guitar""",
            "orchestra" to """交响|orchestra|symphon""",
            "female" to """女声|女生版|\bfemale\b""",
            "male" to """男声|男生版|\bmale\b""",
            "duet" to """合唱版|对唱版|duet""",
            "demo" to """\bdemo\b|小样""",
            "cover" to """\bcover\b|翻唱|翻自""",
            "faster" to """加速|sped\s*up|nightcore""",
            "slower" to """降速|减速|慢速|slowed""",
            "speed" to """倍速|\d(\.\d+)?\s*x\b""",
            "extended" to """extended|加长""",
            "edit" to """radio\s*edit|\bedit\b|剪辑版""",
            "short" to """tv\s*size|tv版|short\s*ver|片段""",
            "lang:yue" to """粤语""",
            "lang:zh" to """国语|普通话""",
            "lang:ja" to """日语版|日文版|japanese\s*ver""",
            "lang:en" to """英文版|英语版|english\s*ver""",
            "lang:ko" to """韩语版|韩文版|korean\s*ver""",
        ).mapValues { Regex(it.value) }
        private val versionPatternEntries = versionPatterns.entries.toList()
    }
}

internal enum class LyricConfidence { Manual, Metadata, Recording, Direct }

internal data class LyricMatch(
    val score: Double,
    val confidence: LyricConfidence,
    val durationDifference: Long? = null,
) {
    // Keep the full match score for discovery and diagnostics. Only the
    // bounded residual is used when ranking admissible transcripts.
    val rankBonus get() = (score / 104.0).coerceIn(0.0, 1.0)
}

internal object LyricMatching {
    private val separator = Regex("""[/、,，;&＆]""")
    private val artistListSeparator = Regex("""\s+/\s+|[、，;；]""")
    private val liveAlbum = Regex("""演唱会|现场版|演唱會|現場版|ライブ|\blive(?:\s+(?:at|in|from|19\d\d|20\d\d)\b|[)）\]]|$)""", RegexOption.IGNORE_CASE)

    // Match an inline bilingual credit without treating an arbitrary bracketed
    // version, band role or featured singer as the same artist.
    fun artistForms(name: String): List<String> {
        val key = LyricTextIdentity.artist(name)
        if ('(' !in name && '（' !in name) return listOf(key)
        val title = LyricTitle.of(name)
        val alias = title.annotations.singleOrNull() ?: return listOf(key)
        fun cjk(text: String) = text.any { it in '\u3400'..'\u9fff' || it in '\u3040'..'\u30ff' || it in '\uac00'..'\ud7af' }
        if (cjk(title.base) == cjk(alias) || title.versions.isNotEmpty()) return listOf(key)
        return listOf(key, LyricTextIdentity.artist(title.searchTitle), LyricTextIdentity.artist(alias))
    }

    fun artists(track: Track): List<TrackArtist> = track.artists.ifEmpty {
        artistListSeparator.split(track.artist).map(String::trim).filter { it.isNotEmpty() && it != "本地文件" &&
            it != "未知歌手" && !it.equals("unknown artist", true) }.map(::TrackArtist)
    }

    fun keywords(track: Track): List<String> {
        val artist = artists(track).firstOrNull()
        val title = LyricTitle.of(track.title)
        val names = listOfNotNull(artist?.name, artist?.name?.let(LyricTextIdentity::chineseArtist), artist?.aliases?.firstOrNull())
            .filter(String::isNotBlank).distinct()
        return (listOf(listOfNotNull(track.title, names.firstOrNull()).joinToString(" ")) +
            names.map { "${title.searchTitle} $it" } +
            track.aliases.take(2).map { listOfNotNull(LyricTitle.of(it).searchTitle, names.firstOrNull()).joinToString(" ") } +
            title.searchTitle).filter(String::isNotBlank).map { it.take(220) }.distinct().take(6)
    }

    fun titleMatches(track: Track, hit: Track): Boolean =
        titleMatchesParsed(LyricTitle.of(track.title), track.aliases, LyricTitle.of(hit.title), hit.aliases)

    private fun titleMatchesParsed(
        own: LyricTitle, ownAliases: List<String>, found: LyricTitle, foundAliases: List<String>,
    ): Boolean {
        if (own.base.isEmpty() || found.base.isEmpty()) return false
        if (own.versions != found.versions && !(own.versions == setOf("live") && found.versions.isEmpty())) return false
        if (own.variantDetails.any { (version, names) ->
                found.variantDetails[version]?.none { it in names } == true
            }) return false
        if (own.base == found.base) return true
        val foundNames = found.names(foundAliases)
        return own.names(ownAliases).any { it in foundNames }
    }

    private val remaster = Regex("""(?:19|20)\d{2}\s*(?:年)?(?:re-?master(?:ed)?|重制|重錄|重录)|(?:re-?master(?:ed)?|重制|重录|重錄)\s*(?:19|20)?\d{0,2}""", RegexOption.IGNORE_CASE)
    private val venue = Regex("""[（(【\[]([^）)】\]]{1,80})[）)】\]]""")
    private val liveWords = Regex("""live|现场|演唱会|音乐会|ライブ|版本?|ver\.?""", RegexOption.IGNORE_CASE)

    /** Search can show uncertain alternatives. Automatic timing needs an unambiguous edition. */
    fun automatic(
        track: Track, hit: Track, aliases: Map<Long, List<String>> = emptyMap(), instrumental: Boolean? = null,
    ): LyricMatch? {
        val match = match(track, hit, aliases, instrumental) ?: return null
        val original = LyricTitle.of(track.title)
        val other = LyricTitle.of(hit.title)
        if (original.versions != other.versions) return null
        if ("live" !in original.versions && track.album.isNotBlank() && hit.album.isNotBlank() &&
            liveAlbum.containsMatchIn(track.album) != liveAlbum.containsMatchIn(hit.album) &&
            (validIsrc(track.isrc) == null || validIsrc(track.isrc) != validIsrc(hit.isrc))) return null
        if (track.title != hit.title) {
            fun master(title: String) = remaster.find(title)?.value?.filter(Char::isDigit)
            if (master(track.title) != master(hit.title)) return null
            if ("live" in original.versions) {
                fun detail(title: String) = venue.findAll(LyricTextIdentity.simplified(title)).map { it.groupValues[1] }
                    .firstOrNull(liveWords::containsMatchIn)?.let { LyricTextIdentity.key(liveWords.replace(it, "")) }
                if (detail(track.title) != detail(hit.title)) return null
            }
        }
        val delta = match.durationDifference
        if ("live" in original.versions && delta != null && delta > 1_000) return null
        // Lead-in and trailing silence can differ across releases. A wider
        // metadata match must still pass the vocal clock check before fusion.
        if (delta != null && delta > 3_000 && match.confidence == LyricConfidence.Metadata &&
            (original.base != other.base || instrumental == true)) return null
        return match
    }

    fun match(
        track: Track, hit: Track, aliases: Map<Long, List<String>> = emptyMap(), instrumental: Boolean? = null,
    ): LyricMatch? {
        // Fast numeric duration & ISRC rejection before string/title/artist allocations
        val duration = if (track.duration > 0 && hit.duration > 0) abs(track.duration - hit.duration) else null
        val expectedIsrc = validIsrc(track.isrc)
        val hitIsrc = validIsrc(hit.isrc)
        if (expectedIsrc != null && hitIsrc != null && expectedIsrc != hitIsrc) return null

        val sameRecording = expectedIsrc != null && expectedIsrc == hitIsrc
        val tolerance = if (sameRecording) (track.duration / 12).coerceIn(5_000, 20_000)
            else (track.duration / 25).coerceIn(3_000, 12_000)
        if (duration != null && duration > tolerance) return null
        val own = LyricTitle.of(track.title)
        val found = LyricTitle.of(hit.title)
        if (!titleMatchesParsed(own, track.aliases, found, hit.aliases)) return null
        val sameBase = own.base == found.base
        val missingLiveTag = own.versions != found.versions
        if (missingLiveTag && (duration == null || duration > 2_000)) return null
        val expected = artists(track).mapNotNull { person ->
            val extra = aliases[person.id]
            val set = buildSet {
                artistForms(person.name).filterTo(this, String::isNotEmpty)
                for (a in person.aliases) artistForms(a).filterTo(this, String::isNotEmpty)
                if (extra != null) for (a in extra) artistForms(a).filterTo(this, String::isNotEmpty)
            }
            set.takeIf(Set<String>::isNotEmpty)
        }
        // Count performers, not aliases. A bilingual credit is one singer.
        val reported = mutableSetOf<String>()
        var extras = 0
        for (person in artists(hit)) {
            val variants = (listOf(person.name) + person.aliases).flatMap(::artistForms)
            val known = variants.filter { key -> expected.any { key in it } }
            if (known.isNotEmpty()) reported += known
            else for (part in separator.split(person.name)) {
                val key = LyricTextIdentity.artist(part)
                if (key.isNotEmpty() && reported.add(key) && expected.none { key in it }) extras++
            }
        }
        val matched = BooleanArray(expected.size) { idx -> expected[idx].any(reported::contains) }
        val trackAlbum = LyricTitle.of(track.album).base
        val hitAlbum = LyricTitle.of(hit.album).base
        val bothAlbums = trackAlbum.isNotEmpty() && hitAlbum.isNotEmpty()
        val sameAlbum = bothAlbums && trackAlbum == hitAlbum
        var score = 40.0 + when {
            LyricTextIdentity.key(track.title) == LyricTextIdentity.key(hit.title) -> 4
            sameBase -> 0
            else -> -4
        }
        if (duration != null) score += (18 - duration / 500.0).coerceAtLeast(0.0)
        if (bothAlbums) score += if (sameAlbum) 12 else -6
        if (missingLiveTag) score -= 6
        if (sameRecording) return LyricMatch(maxOf(102.0, score + 36), LyricConfidence.Recording, duration)

        if (matched.isEmpty() || !matched[0]) {
            // As upstream, accept an alternate credited instrumental only
            // when its base title and duration corroborate the recording.
            if (sameBase && duration != null && duration <= 2_000 && instrumental != false &&
                (expected.isNotEmpty() || sameAlbum)) {
                return LyricMatch(score - 15, LyricConfidence.Metadata, duration)
            }
            return null
        }
        if (duration == null && !sameAlbum && !sameBase) return null
        var agreement = 0
        for (m in matched) if (m) agreement++
        if (expected.size > 1 && agreement == 1 && extras > 0 && !sameAlbum) return null
        score += 30.0 * agreement / expected.size - minOf(8, extras * 4)
        if (duration != null && duration > 3_000 && !sameAlbum && (agreement != expected.size || extras > 0)) return null
        val reliable = !missingLiveTag && duration != null &&
            duration <= (if (sameAlbum && sameBase) (track.duration / 40).coerceIn(3_000, 7_000) else 3_000L) &&
            (sameAlbum || (sameBase && agreement == expected.size && extras == 0))
        return LyricMatch(minOf(score, 104.0), if (reliable) LyricConfidence.Recording else LyricConfidence.Metadata, duration)
    }

    internal fun validIsrc(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        var clean: StringBuilder? = null
        val len = raw.length
        for (i in 0 until len) {
            val ch = raw[i]
            when {
                ch in 'A'..'Z' || ch in '0'..'9' -> clean?.append(ch)
                ch in 'a'..'z' -> {
                    val out = clean ?: StringBuilder(len).also { it.append(raw, 0, i); clean = it }
                    out.append((ch.code - 32).toChar())
                }
                else -> {
                    if (clean == null) clean = StringBuilder(len).apply { append(raw, 0, i) }
                }
            }
        }
        val normalized = clean?.toString() ?: raw
        if (normalized.length != 12) return null
        for (i in 0..1) if (normalized[i] !in 'A'..'Z') return null
        for (i in 2..4) if (normalized[i] !in 'A'..'Z' && normalized[i] !in '0'..'9') return null
        for (i in 5..11) if (normalized[i] !in '0'..'9') return null
        return normalized
    }
}
