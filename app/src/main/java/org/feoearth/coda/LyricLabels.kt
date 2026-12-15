// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** One grammar for provider text, timed notes, annotations and previously decoded documents.
 * Only the short label is folded. The text to be sung is never normalized or re-punctuated. */
internal object LyricLabels {
    enum class Kind { Credit, Section, Interlude, Backing, Group, Part, Name }
    data class Label(val kind: Kind, val name: String = "", val body: String = "",
                     val bracketed: Boolean = false, val id: String = LyricTextIdentity.key(name))
    private val credit = Label(Kind.Credit)
    private val production = setOf(
        "词", "曲", "词曲", "作词", "作曲", "填词", "编曲", "编配", "谱曲", "改编", "原词", "原曲", "中文词", "歌词",
        "作者", "编写", "文案", "出版", "出版人", "工程", "设计", "助理", "演唱", "原唱", "歌手", "主唱", "演唱者", "原唱者", "词作者", "曲作者", "录音制作", "音乐制作发行", "演奏", "配唱", "制作", "制作人", "音乐制作", "音乐制作人", "制作团队",
        "音乐总监", "音乐执行总监", "执行音乐总监", "音乐副总监", "音乐指导", "艺术总监", "音乐统筹", "音乐编辑",
        "制作总监", "音乐监制", "制作统筹", "执行制作", "执行制作人", "制作助理", "制作公司", "制作发行",
        "人声编辑", "人声编辑师", "人声录音棚", "人声录音室", "音频工程师", "音频制作", "修音师", "人声处理", "人声制作", "人声制作人", "人声录制", "人声录音", "人声录音师", "人声修音",
        "配唱制作人", "配唱制作", "配唱指导", "和声编写", "和声编配", "和声设计", "和声编排", "和声演唱", "和声录制",
        "合声编写", "合声编配", "和音", "录制", "录音", "录音师", "录音棚", "录音室", "录音助理", "音频编辑",
        "录音工程师", "混音工程师", "混音", "混音师", "混音室", "混音棚", "混音助理", "缩混", "缩混师",
        "混录", "母带", "母带师", "母带制作", "母带工程", "母带录音室", "母带处理", "母带工程师", "母带后期", "后期", "修音", "音响总监", "音频总监",
        "吉他", "木吉他", "电吉他", "贝斯", "贝司", "键盘", "钢琴", "鼓", "鼓手", "鼓组", "打击乐", "弦乐",
        "弦乐编写", "弦乐编曲", "弦乐录音", "弦乐团", "乐队", "乐队总监", "管乐", "指挥", "小提琴", "大提琴",
        "监制", "总监制", "统筹", "策划", "企划", "总策划", "出品", "出品人", "出品公司", "发行", "发行公司",
        "宣传", "推广", "经纪", "经纪公司", "封面", "封面设计", "版权", "版权方", "版权代理", "版权提供", "厂牌",
        "歌曲名", "歌名", "专辑", "专辑名", "歌曲", "艺人", "歌词制作", "歌词编辑", "歌词提供", "字幕", "翻译",
        "op", "sp", "isrc", "lyric", "songwriter", "vocalengineer", "drum", "string", "lyrics", "lyricist", "words", "music", "composed", "composer", "composition", "written",
        "writer", "arranged", "arrangement", "arranger", "produced", "producer", "production", "executiveproducer",
        "musicdirector", "musicaldirector", "musicproducer", "vocaldirector", "vocalproducer", "vocalproduction",
        "vocalediting", "vocaledit", "vocaleditor", "vocaltuning", "vocalrecording", "vocalrecordingengineer",
        "backingvocalarrangement", "recording", "recorded", "recordingengineer", "recordingstudio", "engineer",
        "mixing", "mixed", "mix", "mixengineer", "mixingengineer", "mastering", "mastered", "masteringengineer",
        "productioncoordination", "programming", "percussion", "stringsarranged", "conducted", "engineered", "vocalsrecorded",
        "guitar", "guitars", "bass", "piano", "drums", "keyboard", "keyboards", "strings", "producercredits",
        "vocals", "singer", "performed", "artist", "album", "title", "label", "publisher", "published", "copyright",
    )
    private val metadata = setOf("ti", "ar", "al", "au", "by", "re", "ve", "length", "offset", "language", "id", "relyric", "lyricby", "producer", "toolby",
        "kana", "total", "tool", "encoding", "hash", "sign", "ttime", "lyricist")
    private val headerSeparator = Regex("""\s*[-–—－|｜]\s*""")
    private val shortTags = setOf("ar", "ti", "al", "by", "offset")
    private val backing = setOf("背景", "背景音", "背景人声", "背景和声", "和声", "合声", "伴唱", "bg", "bgv",
        "backing", "backingvocal", "backingvocals", "backgroundvocals")
    private val groups = setOf("合", "合唱", "众", "全员", "全体", "二人", "俩", "all", "both", "together", "ensemble", "group")
    private val parts = Regex("""(?:[甲乙丙丁戊己庚辛壬癸]|[男女](?:生|声|方|唱)?|male|female|man|woman|boy|girl|singer|vocal|[a-z])\d{0,2}""")
    private val section = Regex("""(?:intro|outro|verse|chorus|prechorus|postchorus|refrain|bridge|hook|rap|主歌|副歌|桥段|过渡|尾声|前奏|尾奏|独白|念白|说唱)[0-9一二三四五六ab]{0,3}""")
    private val breaks = setOf("间奏", "纯音乐间奏", "interlude", "instrumental", "instrumentalbreak", "musicalinterlude")
    private val notice = Regex(
        """^(?:[©℗]|\([cp]\)\s*\d{4}|copyright(?:\s|[:：©℗]|$)|all rights reserved\b|(?:本作品|本歌曲|本曲|本音乐|本录音|此歌曲|本首歌曲)?(?:版权归|版权所有|著作权(?:归|人)|未经(?:许可|授权|著作权|版权|权利人|允许)|禁止(?:翻唱|转载|传播))|词曲版权归|(?:本歌曲|本作品|本录音|此歌曲)由.{1,60}(?:独家|授权|出品|发行|提供))""",
        RegexOption.IGNORE_CASE,
    )
    private val job = Regex(
        """^(?:音乐总监|人声编辑|录音师|录音工程师|混音师|母带工程师|music(?:al)? director|vocal edit(?:or|ing)|recording engineer)(?:\s+|[-—]\s*)\S""",
        RegexOption.IGNORE_CASE,
    )
    private val attribution = Regex("""^([a-zA-Z &/.-]{2,52}?)\s+(?:by|at)\s+\S""", RegexOption.IGNORE_CASE)
    private val separate = Regex("""[/／&＋+、|｜·]|\s+and\s+""", RegexOption.IGNORE_CASE)
    private val bilingual = Regex("""(?<=[\u3400-\u9fff])(?=[a-z])|(?<=[a-z])(?=[\u3400-\u9fff])""")
    private val bracket = Regex("""^(?:【([^】]{1,72})】|\[([^\]]{1,72})]|（([^）]{1,48})）|\(([^)]{1,48})\))""")
    private val nameForm = Regex("""[\p{L}\p{N}][\p{L}\p{N} .'’·_-]{0,23}""")
    private val dialogue = setOf("我", "你", "他", "她", "我们", "他们", "问", "答", "时间", "答案", "旁白",
        "me", "you", "he", "she", "i", "time", "answer", "question", "note", "example")

    fun productionLabel(name: String): Boolean {
        val key = LyricTextIdentity.key(name)
        if (key in production) return true
        val labels = separate.split(name).flatMap { bilingual.split(LyricTextIdentity.key(it)) }
        return labels.isNotEmpty() && labels.all {
            it.removeSuffix("by").removeSuffix("at") in production
        }
    }

    fun invalidAgent(name: String): Boolean {
        val id = LyricTextIdentity.key(name)
        return id.isEmpty() || id in metadata || id in breaks || section.matches(id) ||
            section.matches(LyricTextIdentity.key(name.substringBefore(':').substringBefore('：'))) ||
            dialogueLabel(id) || productionLabel(name)
    }

    private fun dialogueLabel(id: String) = id in dialogue || id.endsWith("说") || id.endsWith("问") || id.endsWith("said")

    fun classify(raw: String): Label? {
        val text = raw.trim().trimStart('\uFEFF').trimStart()
        if (text.isEmpty()) return null
        val head = text.take(160)
        val rawBeginning = head.trimStart('【', '[', '「', ' ')
        val beginning = if (rawBeginning.isNotEmpty() && rawBeginning.first() in "本此未著版詞音人錄混")
            LyricTextIdentity.simplified(rawBeginning) else rawBeginning
        if (job.containsMatchIn(beginning) || notice.containsMatchIn(beginning) || (beginning.startsWith('（') || beginning.startsWith('(')) &&
            notice.containsMatchIn(beginning.drop(1).trimStart())) return credit
        if (head[0].isLetter() && head[0].code < 128) {
            attribution.find(head)?.let { if (productionLabel(it.groupValues[1])) return credit }
        }
        val tag = bracket.find(head)
        val colon = head.indexOfAny(charArrayOf(':', '：', '︰'))
        if (tag == null && colon !in 1..72) return null
        val label = tag?.groupValues?.drop(1)?.first { it.isNotEmpty() }?.trim()
            ?: head.take(colon).trim()
        val id = LyricTextIdentity.key(label)
        if (id.isBlank() || id.all(Char::isDigit)) return null
        val body = if (tag == null) text.drop(colon + 1).trim()
            else text.drop(tag.value.length).trimStart().removePrefix("：").removePrefix(":").trimStart()
        if (tag != null && colon in 2 until tag.value.lastIndex) {
            val inner = head.substring(1, colon)
            val key = LyricTextIdentity.key(inner)
            if (key in metadata || productionLabel(inner)) return credit
            if (section.matches(key)) return Label(Kind.Section, body = body)
        }
        if (productionLabel(label) || id in metadata && (head.startsWith('[') || id in shortTags)) return credit
        val kind = when {
            id in breaks -> if (body.isEmpty()) Kind.Interlude else Kind.Section
            section.matches(id) -> Kind.Section
            id in backing -> Kind.Backing
            id in groups -> Kind.Group
            dialogueLabel(id) -> return null
            parts.matches(id) -> Kind.Part
            else -> {
                if (head.first() in "(（" || !nameForm.matches(label) || label.contains(" - ")) return null
                Kind.Name
            }
        }
        return Label(kind, label, body, tag != null, id)
    }

    fun plain(raw: String, track: Track? = null): String? {
        val rows = raw.lineSequence().take(4_000).map { it.trim().trimStart('\uFEFF') }
            .filter(String::isNotBlank).map { LyricLine(0, it) }.toList()
        val labels = scan(rows, track)
        return rows.mapIndexedNotNull { index, row ->
            val label = labels[index]
            when (label?.kind) {
                Kind.Credit, Kind.Interlude -> null
                Kind.Section -> label.body.takeIf { it.isNotEmpty() }
                else -> row.text
            }
        }.joinToString("\n").takeIf { it.isNotBlank() && !it.startsWith("{") && !it.startsWith("<") }
    }

    // LRCX and QRC can give every character of a credit its own note.
    // Require a paired identity at the head, never a title anywhere in the refrain.
    private fun header(rows: List<LyricLine>, labels: MutableList<Label?>, track: Track?) {
        val first = labels.indexOfFirst { it?.kind != Kind.Credit }
        if (first < 0 || rows[first].time > 10_000) return
        val row = rows[first]
        val text = row.text
        if (text.length > 180) return
        val adjacentCredit = labels.getOrNull(first + 1)?.kind == Kind.Credit
        if (track == null) {
            if (row.time <= 1000 && adjacentCredit && listOf(" - ", " – ", " — ").any(text::contains))
                labels[first] = credit
            return
        }
        val titles = LyricTitle.of(track.title).names(track.aliases)
        val artists = buildSet {
            fun name(raw: String) {
                addAll(LyricMatching.artistForms(raw))
                add(LyricTitle.of(raw).base)
            }
            name(track.artist)
            track.artists.forEach { person -> name(person.name); person.aliases.forEach(::name) }
        }
        fun title(value: String) = LyricTitle.of(value).base.let { it.isNotEmpty() && it in titles }
        fun artist(value: String) = LyricTitle.of(value).base.let { it.isNotEmpty() && it in artists } ||
            LyricTextIdentity.artist(value).let { it.isNotEmpty() && it in artists }
        fun pair(left: String, right: String) = title(left) && artist(right) || artist(left) && title(right)
        for (dash in headerSeparator.findAll(text)) {
            if (pair(text.take(dash.range.first), text.drop(dash.range.last + 1))) {
                labels[first] = credit
                return
            }
        }
        val next = rows.getOrNull(first + 1) ?: return
        if (row.time > 1500 || next.time - row.time > 6000 || !pair(text, next.text)) return
        val alias = rows.getOrNull(first + 2)?.takeIf { artist(it.text) &&
            it.time - next.time in 0..2000 && artist(next.text) && LyricTextIdentity.key(next.text) != LyricTextIdentity.key(it.text) }
        val following = first + if (alias != null) 3 else 2
        if (labels.getOrNull(following)?.kind == Kind.Credit || first > 0 ||
            row.syllables.isEmpty() && next.syllables.isEmpty() && row.time == next.time) {
            labels[first] = credit
            labels[first + 1] = credit
            if (alias != null) labels[first + 2] = credit
        }
    }

    /** "和声" is ambiguous. An adjacent production list is evidence, a position in
     * the first twelve lines alone isn't. Never collapse a timed overlapping voice. */
    fun scan(rows: List<LyricLine>, track: Track? = null): List<Label?> {
        val labels = rows.mapTo(ArrayList(rows.size)) { classify(it.text) }
        header(rows, labels, track)
        for (i in labels.indices) {
            val role = labels[i] ?: continue
            if (role.kind != Kind.Backing || role.bracketed || role.body.isEmpty()) continue
            val inList = listOf(i - 1, i + 1).any { j ->
                labels.getOrNull(j)?.kind == Kind.Credit && kotlin.math.abs(rows[i].time - rows[j].time) <= 4000
            }
            if (!inList || rows[i].syllables.count { it.spokenUnits > 0 } > 1) continue
            val overlap = listOf(i - 1, i + 1).any { j ->
                val other = rows.getOrNull(j) ?: return@any false
                labels[j]?.kind != Kind.Credit && (other.time == rows[i].time ||
                    other.time < rows[i].time && other.time + (other.duration ?: 0) > rows[i].time ||
                    other.time > rows[i].time && rows[i].time + (rows[i].duration ?: 0) > other.time)
            }
            if (!overlap && !role.body.any { it in "啊哦噢嗯啦哎哟喔嘿" }) labels[i] = credit
        }
        return labels
    }
}
