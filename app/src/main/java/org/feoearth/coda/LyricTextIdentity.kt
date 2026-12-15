// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.text.Normalizer
import java.util.Locale

internal object LyricTextIdentity {
    private const val MULTI_CHAR_SENTINEL = '\uFFFF'

    private class PhraseTrieNode {
        var chars: CharArray = EmptyChars
        var children: Array<PhraseTrieNode> = EmptyNodes
        var replacement: String? = null

        fun child(ch: Char): PhraseTrieNode? {
            val a = chars
            val len = a.size
            if (len <= 6) {
                for (i in 0 until len) {
                    if (a[i] == ch) return children[i]
                }
                return null
            }
            var lo = 0
            var hi = len - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = a[mid].code - ch.code
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return children[mid]
                }
            }
            return null
        }

        fun getOrCreate(ch: Char): PhraseTrieNode {
            child(ch)?.let { return it }
            val insertAt = chars.binarySearch(ch).let { if (it >= 0) it else -it - 1 }
            val nextChars = CharArray(chars.size + 1)
            chars.copyInto(nextChars, 0, 0, insertAt)
            nextChars[insertAt] = ch
            chars.copyInto(nextChars, insertAt + 1, insertAt, chars.size)
            val created = PhraseTrieNode()
            val nextChildren = Array(children.size + 1) { idx ->
                when {
                    idx < insertAt -> children[idx]
                    idx == insertAt -> created
                    else -> children[idx - 1]
                }
            }
            chars = nextChars
            children = nextChildren
            return created
        }

        companion object {
            val EmptyChars = CharArray(0)
            val EmptyNodes = emptyArray<PhraseTrieNode>()
        }
    }

    private class Tables(
        val bmpChar: CharArray,
        val multiChar: Map<Int, String>,
        val phraseStarter: BooleanArray,
        val phraseRoot: PhraseTrieNode,
    )

    private val tables: Tables by lazy { loadTables() }
    private val keyCache = FastLruCache<String, String>(2048)
    private val sungCache = FastLruCache<String, String>(2048)
    private val artistCache = FastLruCache<String, String>(2048)

    private val shinjitaiBmp: CharArray by lazy {
        val arr = CharArray(65536)
        val pairs = charArrayOf(
            '譲', '让', '沢', '泽', '浜', '滨', '広', '广', '歩', '步', '竜', '龙', '桜', '樱',
            '恵', '惠', '斎', '斋', '斉', '齐', '辺', '边', '邉', '边', '渕', '渊', '栄', '荣',
            '亜', '亚', '円', '圆', '駅', '驿', '嶋', '岛', '嶌', '岛', '徳', '德', '瀬', '濑',
            '滝', '泷', '鉄', '铁', '塚', '冢', '剣', '剑', '薫', '薰', '黒', '黑', '涼', '凉',
            '霊', '灵', '聡', '聪', '伝', '传', '継', '继', '続', '续', '対', '对', '単', '单',
            '戦', '战', '鶴', '鹤', '亀', '龟', '髙', '高', '﨑', '崎', '実', '实', '穂', '穗',
            '県', '县', '険', '险', '検', '检', '験', '验', '楽', '乐', '気', '气', '帰', '归',
            '団', '团', '様', '样', '経', '经', '総', '总', '読', '读', '顕', '显', '芸', '艺',
        )
        var i = 0
        while (i < pairs.size) {
            arr[pairs[i].code] = pairs[i + 1]
            i += 2
        }
        arr
    }

    private fun loadTables(): Tables {
        val bmp = CharArray(65536) { it.toChar() }
        val multi = HashMap<Int, String>(128)
        javaClass.getResourceAsStream("/lyrics/TSCharacters.txt")?.bufferedReader(Charsets.UTF_8)?.use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty() || line[0] == '#') continue
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val space = line.indexOf(' ', tab + 1)
                val valueEnd = if (space > tab) space else line.length
                if (valueEnd <= tab + 1) continue
                val keyCp = line.codePointAt(0)
                val keyUnits = Character.charCount(keyCp)
                if (keyUnits == tab) {
                    if (keyCp < 0x10000 && valueEnd - (tab + 1) == 1) {
                        val targetCh = line[tab + 1]
                        if (targetCh != MULTI_CHAR_SENTINEL) {
                            bmp[keyCp] = targetCh
                        } else {
                            bmp[keyCp] = MULTI_CHAR_SENTINEL
                            multi[keyCp] = targetCh.toString()
                        }
                    } else {
                        if (keyCp < 0x10000) bmp[keyCp] = MULTI_CHAR_SENTINEL
                        multi[keyCp] = line.substring(tab + 1, valueEnd)
                    }
                }
            }
        }

        val starter = BooleanArray(65536)
        val root = PhraseTrieNode()
        javaClass.getResourceAsStream("/lyrics/TSPhrases.txt")?.bufferedReader(Charsets.UTF_8)?.use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty() || line[0] == '#') continue
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val space = line.indexOf(' ', tab + 1)
                val valueEnd = if (space > tab) space else line.length
                if (valueEnd <= tab + 1) continue
                starter[line[0].code] = true
                var node = root
                for (i in 0 until tab) {
                    node = node.getOrCreate(line[i])
                }
                node.replacement = line.substring(tab + 1, valueEnd)
            }
        }
        return Tables(bmp, multi, starter, root)
    }

    fun simplified(text: String): String {
        val len = text.length
        if (len == 0) return text
        var hasCjk = false
        for (i in 0 until len) {
            if (text[i].code >= 0x2e80) {
                hasCjk = true
                break
            }
        }
        if (!hasCjk) return text

        val t = tables
        val bmp = t.bmpChar
        val starter = t.phraseStarter
        val root = t.phraseRoot
        var sb: StringBuilder? = null
        var index = 0
        while (index < len) {
            val ch = text[index]
            if (starter[ch.code]) {
                var node = root.child(ch)
                var bestReplacement: String? = null
                var bestEnd = index
                var cursor = index + 1
                while (node != null) {
                    val rep = node.replacement
                    if (rep != null) {
                        bestReplacement = rep
                        bestEnd = cursor
                    }
                    if (cursor >= len) break
                    node = node.child(text[cursor])
                    cursor++
                }
                if (bestReplacement != null) {
                    val out = sb ?: StringBuilder(len).also { it.append(text, 0, index); sb = it }
                    out.append(bestReplacement)
                    index = bestEnd
                    continue
                }
            }

            if (Character.isHighSurrogate(ch) && index + 1 < len && Character.isLowSurrogate(text[index + 1])) {
                val cp = Character.toCodePoint(ch, text[index + 1])
                val mapped = t.multiChar[cp]
                if (mapped != null) {
                    val out = sb ?: StringBuilder(len).also { it.append(text, 0, index); sb = it }
                    out.append(mapped)
                } else {
                    sb?.append(ch)?.append(text[index + 1])
                }
                index += 2
            } else {
                val mapped = bmp[ch.code]
                if (mapped == MULTI_CHAR_SENTINEL) {
                    val rep = t.multiChar[ch.code]
                    if (rep != null) {
                        val out = sb ?: StringBuilder(len).also { it.append(text, 0, index); sb = it }
                        out.append(rep)
                    } else {
                        sb?.append(ch)
                    }
                } else if (mapped != ch) {
                    val out = sb ?: StringBuilder(len).also { it.append(text, 0, index); sb = it }
                    out.append(mapped)
                } else {
                    sb?.append(ch)
                }
                index++
            }
        }
        return sb?.toString() ?: text
    }

    fun key(text: String): String {
        if (text.isEmpty()) return ""
        if (text.length <= 160) {
            return keyCache.getOrPut(text) { computeKey(text) }
        }
        return computeKey(text)
    }

    // Search folds accents, but a note or reading belongs to a particular sung
    // spelling. Dakuten and vowel signs can change the word even within one glyph.
    fun sungKey(text: String): String {
        if (text.length <= 160) return sungCache.getOrPut(text) { computeSungKey(text) }
        return computeSungKey(text)
    }

    private fun computeSungKey(text: String): String {
        if (text.all { it.code < 128 || it in '\u3400'..'\u9fff' }) return computeKey(text)
        val folded = Normalizer.normalize(simplified(text).lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        return buildString(folded.length) {
            var i = 0
            while (i < folded.length) {
                val cp = folded.codePointAt(i)
                val type = Character.getType(cp)
                if (Character.isLetterOrDigit(cp) || type == Character.NON_SPACING_MARK.toInt() ||
                    type == Character.COMBINING_SPACING_MARK.toInt()) appendCodePoint(cp)
                i += Character.charCount(cp)
            }
        }
    }

    private fun computeKey(text: String): String {
        val simp = simplified(text)
        val len = simp.length
        // Fast single-pass path when all characters have trivial NFKD + lowercase behavior:
        // ASCII (0x00..0x7F), CJK Unified Ideographs (0x3400..0x4DBF, 0x4E00..0x9FFF), and common CJK punctuation.
        var needsNfkd = false
        for (i in 0 until len) {
            val code = simp[i].code
            val safe = code < 0x80 ||
                code in 0x3400..0x4DBF ||
                code in 0x4E00..0x9FFF ||
                isCommonCjkPunctuation(code)
            if (!safe) {
                needsNfkd = true
                break
            }
        }
        if (!needsNfkd) {
            val out = CharArray(len)
            var outLen = 0
            for (i in 0 until len) {
                val c = simp[i]
                val code = c.code
                when {
                    c in 'a'..'z' || c in '0'..'9' -> out[outLen++] = c
                    c in 'A'..'Z' -> out[outLen++] = (code + 32).toChar()
                    code >= 0x3400 && (code <= 0x4DBF || code in 0x4E00..0x9FFF) -> out[outLen++] = c
                }
            }
            return if (outLen == 0) "" else String(out, 0, outLen)
        }

        val folded = Normalizer.normalize(simp.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        return buildString(folded.length) {
            var i = 0
            while (i < folded.length) {
                val cp = folded.codePointAt(i)
                if (Character.isLetterOrDigit(cp)) appendCodePoint(cp)
                i += Character.charCount(cp)
            }
        }
    }

    private fun isCommonCjkPunctuation(code: Int): Boolean = when (code) {
        0x3001, 0x3002, 0x300A, 0x300B, 0x300C, 0x300D, 0x300E, 0x300F, 0x3010, 0x3011,
        0x2014, 0x2018, 0x2019, 0x201C, 0x201D, 0x2026, 0x00B7,
        0xFF01, 0xFF08, 0xFF09, 0xFF0C, 0xFF1A, 0xFF1B, 0xFF1F -> true
        else -> false
    }

    fun artist(name: String): String {
        if (name.isEmpty()) return ""
        if (name.length <= 160) {
            return artistCache.getOrPut(name) { computeKey(chineseArtist(name)) }
        }
        return computeKey(chineseArtist(name))
    }

    fun chineseArtist(name: String): String {
        val len = name.length
        if (len == 0) return name
        val map = shinjitaiBmp
        var sb: StringBuilder? = null
        for (i in 0 until len) {
            val ch = name[i]
            val mapped = map[ch.code]
            if (mapped != '\u0000') {
                val out = sb ?: StringBuilder(len).also { it.append(name, 0, i); sb = it }
                out.append(mapped)
            } else {
                sb?.append(ch)
            }
        }
        return simplified(sb?.toString() ?: name)
    }
}
