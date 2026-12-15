// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.text.Normalizer

/** Keep provider readings first. Without a dictionary, only transcribe unambiguous kana. */
internal object LyricRomanization {
    private val katakana = Regex("[ァ-ヶ]")

    private fun containsKana(text: String): Boolean {
        for (i in text.indices) {
            val c = text[i]
            if (c in '\u3041'..'\u3096' || c in '\u30A1'..'\u30FA' || c in '\uFF66'..'\uFF9F') return true
        }
        return false
    }
    private val basic = mapOf(
        'あ' to "a", 'い' to "i", 'う' to "u", 'え' to "e", 'お' to "o",
        'か' to "ka", 'き' to "ki", 'く' to "ku", 'け' to "ke", 'こ' to "ko",
        'さ' to "sa", 'し' to "shi", 'す' to "su", 'せ' to "se", 'そ' to "so",
        'た' to "ta", 'ち' to "chi", 'つ' to "tsu", 'て' to "te", 'と' to "to",
        'な' to "na", 'に' to "ni", 'ぬ' to "nu", 'ね' to "ne", 'の' to "no",
        'は' to "ha", 'ひ' to "hi", 'ふ' to "fu", 'へ' to "he", 'ほ' to "ho",
        'ま' to "ma", 'み' to "mi", 'む' to "mu", 'め' to "me", 'も' to "mo",
        'や' to "ya", 'ゆ' to "yu", 'よ' to "yo",
        'ら' to "ra", 'り' to "ri", 'る' to "ru", 'れ' to "re", 'ろ' to "ro",
        'わ' to "wa", 'ゐ' to "wi", 'ゑ' to "we", 'を' to "o", 'ん' to "n",
        'が' to "ga", 'ぎ' to "gi", 'ぐ' to "gu", 'げ' to "ge", 'ご' to "go",
        'ざ' to "za", 'じ' to "ji", 'ず' to "zu", 'ぜ' to "ze", 'ぞ' to "zo",
        'だ' to "da", 'ぢ' to "ji", 'づ' to "zu", 'で' to "de", 'ど' to "do",
        'ば' to "ba", 'び' to "bi", 'ぶ' to "bu", 'べ' to "be", 'ぼ' to "bo",
        'ぱ' to "pa", 'ぴ' to "pi", 'ぷ' to "pu", 'ぺ' to "pe", 'ぽ' to "po",
        'ぁ' to "a", 'ぃ' to "i", 'ぅ' to "u", 'ぇ' to "e", 'ぉ' to "o", 'ゔ' to "vu",
    )
    private val contracted = buildMap {
        val prefixes = mapOf('き' to "ky", 'し' to "sh", 'ち' to "ch", 'に' to "ny", 'ひ' to "hy",
            'み' to "my", 'り' to "ry", 'ぎ' to "gy", 'じ' to "j", 'び' to "by", 'ぴ' to "py")
        for ((kana, latin) in prefixes) for ((small, vowel) in mapOf('ゃ' to 'a', 'ゅ' to 'u', 'ょ' to 'o')) {
            put("$kana$small", "$latin$vowel")
        }
        putAll(mapOf("ふぁ" to "fa", "ふぃ" to "fi", "ふぇ" to "fe", "ふぉ" to "fo",
            "てぃ" to "ti", "でぃ" to "di", "しぇ" to "she", "じぇ" to "je", "ちぇ" to "che",
            "うぃ" to "wi", "うぇ" to "we", "うぉ" to "wo", "とぅ" to "tu", "どぅ" to "du"))
    }

    fun isJapanese(lines: List<String>): Boolean {
        var nonblank = 0
        var kana = 0
        for (line in lines) {
            if (line.isBlank()) continue
            nonblank++
            if (containsKana(line)) {
                kana++
                if (kana >= 3) return true
            }
        }
        return kana > 0 && kana * 5 >= nonblank
    }

    fun kana(text: String): String? = kana(text, null)

    /** Optional UTF-16 offsets in the normalized kana input, populated during the same
     * transcription so a note boundary cannot break a contraction or reset a long vowel. */
    fun kana(text: String, offsets: IntArray?): String? {
        if (!containsKana(text) ||
            text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }) return null
        val input = katakana.replace(Normalizer.normalize(text, Normalizer.Form.NFKC)) {
            (it.value.single().code - 0x60).toChar().toString()
        }
        if (offsets != null && offsets.size != input.length + 1) return null
        val result = StringBuilder()
        var cursor = 0
        var doubled = false
        while (cursor < input.length) {
            val unit = input[cursor]
            val pair = input.substring(cursor, (cursor + 2).coerceAtMost(input.length))
            val combined = contracted[pair]
            val term = combined ?: basic[unit]
            when {
                term != null -> {
                    if (doubled) {
                        result.append(if (term.startsWith("ch")) 't' else term.first())
                        offsets?.set(cursor, result.length)
                    }
                    result.append(term)
                    if (combined != null) offsets?.set(cursor + 1, result.length - 1)
                    if (unit == 'ん' && input.getOrNull(cursor + 1)?.let { it in "あいうえおやゆよ" } == true) result.append('\'')
                    doubled = false
                }
                unit == 'っ' -> doubled = true
                unit == 'ー' -> result.lastOrNull()?.takeIf { it in "aiueo" }?.let(result::append)
                unit in 'ぁ'..'ゖ' -> return null
                else -> {
                    result.append(unit)
                    doubled = false
                }
            }
            cursor += if (combined == null) 1 else 2
            offsets?.set(cursor, result.length)
        }
        return result.toString().takeIf { it.isNotBlank() && it != text }
    }
}

/** Short offline fallback for common lyric vocabulary, starting with Coda's ReadingOverrides.
 * Only match a complete Kanji run, never the 私 in 私立 or 明日 in a person's name. */
internal object LyricReadings {
    private val kanji = Regex("""\p{IsHan}+""")
    private val tokens = Regex("""[^\s\p{Z}]+""")
    private val clusters = Regex("""\X""")
    private val readings = mapOf(
        "私" to "わたし", "私達" to "わたしたち", "明日" to "あした", "君" to "きみ", "日本" to "にほん",
        "隙" to "すき", "一日" to "いちにち", "一日中" to "いちにちじゅう", "気付" to "きづ",
        "一昨日" to "おととい", "十分" to "じゅうぶん", "今日" to "きょう", "昨日" to "きのう",
        "僕" to "ぼく", "僕達" to "ぼくたち", "君達" to "きみたち", "二人" to "ふたり", "一人" to "ひとり",
        "世界" to "せかい", "心" to "こころ", "空" to "そら", "夜" to "よる", "夜空" to "よぞら",
        "夢" to "ゆめ", "未来" to "みらい", "愛" to "あい", "恋" to "こい", "声" to "こえ",
        "歌" to "うた", "星" to "ほし", "涙" to "なみだ", "笑顔" to "えがお", "桜" to "さくら",
        "花" to "はな", "春" to "はる", "夏" to "なつ", "秋" to "あき", "冬" to "ふゆ",
        "風" to "かぜ", "雨" to "あめ", "雪" to "ゆき", "海" to "うみ", "光" to "ひかり",
        "言葉" to "ことば", "時間" to "じかん", "願" to "ねが", "歩" to "ある", "好" to "す",
        "会" to "あ", "見" to "み", "忘" to "わす", "届" to "とど", "思" to "おも", "今" to "いま",
    )

    fun transcribe(text: String): String? {
        if (!kanji.containsMatchIn(text)) return LyricRomanization.kana(text)
        val kana = kanji.replace(text) { readings[it.value] ?: it.value }
        return LyricRomanization.kana(kana)
    }

    /** A line reading has no independent clock. Only project unambiguous slots onto existing notes. */
    fun aligned(line: LyricLine, reading: String, generated: Boolean): List<LyricSyllable> {
        if (!line.hasPlayableWordTiming || line.isInterlude || reading.isBlank() || "//" in reading) return emptyList()
        val sung = line.syllables.filter { it.spokenUnits > 0 }
        if (sung.isEmpty() || sung.any { !it.measured } ||
            line.syllables.joinToString("") { it.text }.trim() != line.text.trim()) return emptyList()
        val cuts = if (generated) generatedCuts(line, reading, sung.size) else providedCuts(sung, reading)
        if (cuts == null) return emptyList()
        return sung.mapIndexed { i, word ->
            if (cuts[i] >= cuts[i + 1]) return emptyList()
            val text = reading.substring(cuts[i], cuts[i + 1])
            if (countSpokenUnits(text) == 0) return emptyList()
            word.copy(text = text, timing = LyricTimingOrigin.AlignedSource, authoredOnset = false)
        }
    }

    private fun providedCuts(sung: List<LyricSyllable>, reading: String): IntArray? {
        // Keep punctuation and spacing in the displayed reading. Standalone punctuation
        // belongs to the preceding slot and must not displace later pronunciations.
        val starts = tokens.findAll(reading).filter { countSpokenUnits(it.value) > 0 }.map { it.range.first }.toList()
        if (starts.size < sung.size) return null
        val cuts = IntArray(sung.size + 1)
        var token = 0
        for ((i, note) in sung.withIndex()) {
            if (token >= starts.size) return null
            if (i > 0) cuts[i] = starts[token]
            token += if (starts.size == sung.size) 1 else phoneticUnits(note.text)
        }
        if (token != starts.size) return null
        cuts[sung.size] = reading.length
        return cuts
    }

    // One spaced pinyin, Jyutping or Korean slot per pronounced grapheme. Latin
    // letters within a mixed-language note stay together as a single word.
    private fun phoneticUnits(text: String): Int {
        var count = 0
        var latin = false
        for (match in clusters.findAll(text)) {
            val cp = text.codePointAt(match.range.first)
            if (Character.isLetterOrDigit(cp)) {
                val current = Character.UnicodeScript.of(cp) == Character.UnicodeScript.LATIN
                if (!current || !latin) count++
                latin = current
            } else if (cp != 39 && cp != 0x2019) latin = false
        }
        return count
    }

    private fun generatedCuts(line: LyricLine, reading: String, count: Int): IntArray? {
        val input = StringBuilder()
        val boundaries = IntArray(count + 1)
        var index = 0
        for (note in line.syllables) {
            if (note.spokenUnits > 0) {
                if (index > 0) boundaries[index] = input.length
                index++
            }
            val kana = kanji.replace(note.text) { readings[it.value] ?: it.value }
            input.append(Normalizer.normalize(kana, Normalizer.Form.NFKC))
        }
        boundaries[count] = input.length
        val offsets = IntArray(input.length + 1)
        // Refuse ambiguous dictionary compounds and normalization across a marker.
        if (LyricRomanization.kana(input.toString(), offsets) != reading) return null
        val cuts = IntArray(count + 1) { offsets[boundaries[it]] }
        var next = 1
        for (cluster in clusters.findAll(reading)) {
            if (next == count) break
            if (cluster.range.first == cuts[next]) next++
        }
        return cuts.takeIf { next == count }
    }
}
