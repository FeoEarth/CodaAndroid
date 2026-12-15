// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class LyricCreditRegressionTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    @get:Rule val folder = TemporaryFolder()

    // Synthetic reproduction of the production block reported for 杨坤《谜》.
    private val track = Track("1234", "谜", "杨坤", duration = 25_000)
    private val header = """
        [00:00.00][ti:谜]
        [00:00.01][ar:杨坤]
        [00:00.08]音乐总监：张三
        [00:00.18]人声编辑：李四
        [00:00.28]录音师：王五
        [00:00.35]和声：制作组
        [00:00.47]Vocal Editing: Studio
        [00:00.58]℗ 2026 Recordings
    """.trimIndent()

    @Test fun yangKunMiCreditsNeverBecomeVocalistsOnPhoneOrBluetooth() {
        val original = header + "\n" + """
            [00:02]我说：等等！
            [00:04]你说：再见？
            [00:06]慢慢走（别回头）
            [00:09]【间奏】
            [00:15]还有一个谜……
            [00:19]音樂總監：周六
            [00:20]录音师：工作人员
        """.trimIndent()
        val doc = Lyrics.document(TrackLyrics(original, "", "", ""), track.duration)
        val rows = lyricDisplayRows(doc.lines)
        assertEquals(listOf("我说：等等！", "你说：再见？", "慢慢走（别回头）", "还有一个谜……"),
            rows.filterNot { it.isInterlude }.map { it.text })
        assertEquals(9000L, rows.single { it.isInterlude }.time)
        assertTrue(rows.all { it.agent == null && !it.background })
        val phone = LyricPlaybackTimeline(rows)
        val device = BluetoothLyricTimeline(doc)
        fun display(ms: Long) = device.frame(track.id, ms, 1f, 0, BluetoothLyricProfile()).overlay?.first
        assertNull(display(200))
        for ((i, row) in rows.withIndex()) {
            assertEquals(i, phone.position((row.time + 100) / 1000.0).focus)
            assertEquals(if (row.isInterlude) "…" else row.text, display(row.time + 100))
        }
    }

    @Test fun creditLabelsAreAnchoredAndMetadataIsNeverSung() {
        for (text in listOf("音乐总监：甲", "人聲編輯：乙", "錄音師：丙", "【人声编辑】甲", "[人声编辑：乙]",
            "作词/作曲：甲", "制作人 Producer: Z", "Music Director: A", "Vocal editor：K",
            "Recording Engineer: J", "Recorded by A", "Lyrics & Music by X", "Mixed and Mastered by Z",
            "OP/SP: Company", "© 2021 Everyone", "(P) 2024 Label", "本作品版权归制作方所有",
            "未经著作权人许可，禁止翻唱", "[by:Editor]", "[offset:-120]", "[ti:谜]")) {
            assertTrue(text, Lyrics.isCredit(text))
        }
        for (text in listOf("我说：音乐总监", "听我演唱：这一句", "你是制作人：不是吗？", "A: Hello", "合：回来",
            "和声：啊", "（你还在吗？）", "Summer at home", "Words of music by the river")) {
            assertFalse(text, Lyrics.isCredit(text))
        }
        val plain = Lyrics.document(TrackLyrics("[ar:杨坤]\n音乐总监：甲\n【副歌】留下！", "", "", ""), allowPlain = true)
        assertEquals("留下！", plain.plain)
        assertFalse(Lyrics.document(TrackLyrics(header, "", "", ""), allowPlain = true).hasContent)
    }

    @Test fun multipleUnknownColonPrefixesAndTheirTimedCopiesAreNotDuetEvidence() {
        val lines = listOf("清晨：微风", "夜晚：灯光", "地点：远方", "时间：12:30", "还会再见。")
        val lrc = lines.mapIndexed { i, s -> "[00:0${i+1}]$s" }.joinToString("\n")
        val yrc = lines.mapIndexed { i, s -> "[${i+1}000,500](${i+1}000,500,0)$s" }.joinToString("\n")
        val parsed = Lyrics.parse(lrc, timed = yrc)
        assertEquals(lines, parsed.map { it.text })
        assertTrue(parsed.none { it.agent != null })
    }

    @Test fun rolesEndAtCreditsSectionsSilenceAndInterludesWhileBackingNotesSurvive() {
        val rows = Lyrics.parse("""
            [00:01]甲：一
            [00:02]下一句
            [00:03]人声编辑：工作人员
            [00:04]没有角色
            [00:05]乙：二
            [00:06][Verse 2: Bridge]
            [00:07]新的一段
            [00:08]合：合唱
            [00:09][Interlude]
            [00:10]又一句
            [00:11]乙：三
            [00:18]另一段
        """.trimIndent())
        assertEquals(listOf("甲", "甲", null, "乙", null, "合", null, null, "乙", null), rows.map { it.agent?.name })
        assertTrue(rows[3].agent!!.flipped)
        assertTrue(rows[5].agent!!.group)
        assertTrue(rows[6].isInterlude)
        val withBacking = Lyrics.parse("", timed = """
            [200,600](200,600,0)人声编辑：制作组
            [1000,2000](1000,900,0)主(1900,1100,0)唱
            [1500,800](1500,100,0)和声：(1600,300,0)啊(1900,400,0)哈
        """.trimIndent())
        assertEquals(listOf("主唱", "啊哈"), withBacking.map { it.text })
        assertTrue(withBacking.last().background)
        assertEquals(listOf(1600L, 1900L), withBacking.last().syllables.map { it.time })
    }

    @Test fun allFileFormatsAndSupplementaryTimingsUseTheSameClassification() {
        val lrc = "[00:00]音乐总监：甲\n[00:01]人声编辑：乙\n[00:02]录音师：丙\n[00:03]留下"
        val yrc = "[0,900](0,900,0)音乐总监：甲\n[1000,900](1000,900,0)人声编辑：乙\n" +
            "[2000,900](2000,900,0)录音师：丙\n[3000,800](3000,400,0)留(3400,400,0)下"
        val qrc = "[0,900]音乐总监：甲(0,900)\n[1000,900]人声编辑：乙(1000,900)\n" +
            "[2000,900]录音师：丙(2000,900)\n[3000,800]留(3000,400)下(3400,400)"
        val krc = "[0,900]<0,900,0>音乐总监：甲\n[1000,900]<0,900,0>人声编辑：乙\n" +
            "[2000,900]<0,900,0>录音师：丙\n[3000,800]<0,400,0>留<400,400,0>下"
        for ((extension, text) in mapOf("lrc" to lrc, "yrc" to yrc, "qrc" to qrc, "krc" to krc)) {
            val doc = LocalLyrics.decodeFile(text.toByteArray(), "谜.$extension", track.duration)
            assertEquals(extension, listOf("留下"), doc.lines.map { it.text })
            val row = doc.lines.single()
            assertNull(row.agent)
            if (extension != "lrc") assertEquals(extension, listOf(3000L, 3400L), row.syllables.map { it.time })
        }
        val doc = Lyrics.document(TrackLyrics(lrc, "[00:03]人声编辑：甲", "", "[00:03]Music Director: A",
            additionalTiming = listOf(yrc), timedTranslation = "[3000,800](3000,800,0)录音师：乙",
            timedRomanization = "[3000,800](3000,800,0)Recording Engineer: Z"))
        assertEquals("留下", doc.lines.single().text)
        assertNull(doc.lines.single().translation)
        assertNull(doc.lines.single().romanization)
    }

    private fun selection(rows: List<LyricLine>, source: LyricSource = LyricSource.Netease): LyricSelection {
        val doc = LyricDocument(rows)
        return LyricSelection(source, track, doc, LyricMatch(104.0, LyricConfidence.Direct),
            LyricQuality.evaluate(doc, track.duration))
    }

    @Test fun fusionRejectsStrayCreditRolesGapRowsAndCreditAnnotations() {
        val lines = listOf(LyricLine(1000, "第一句"), LyricLine(4000, "第二句"), LyricLine(7000, "第三句"))
        val agent = LyricAgent("人声编辑", "人声编辑", false, true)
        val supplement = selection(listOf(
            lines[0].copy(translation = "Music Director: Bob", romanization = "录音师：李四"),
            LyricLine(2000, "音乐总监：甲"),
            lines[1].copy(agent = agent),
            lines[2].copy(translation = "last line", agent = agent),
        ), LyricSource.QQ)
        val merged = LyricFusion.supplement(selection(lines), supplement, track.duration).document
        assertEquals(lines.map { it.text }, merged.lines.map { it.text })
        assertTrue(merged.lines.all { it.agent == null })
        assertNull(merged.lines.first().translation)
        assertNull(merged.lines.first().romanization)
        assertEquals("last line", merged.lines.last().translation)
    }

    @Test fun legacyProviderAndManualCachesRecoverWithoutWritingFromBluetooth() = runBlocking {
        val root = folder.newFolder()
        val cache = LyricCache(root)
        val request = LyricRequest(track, LyricChoice(LyricSource.Netease))
        val director = LyricAgent("音乐总监", "音乐总监", false, false)
        val editor = LyricAgent("人声编辑", "人声编辑", false, true)
        val notes = listOf(LyricSyllable(3000, 400, "留"), LyricSyllable(3400, 400, "下"))
        val old = selection(listOf(
            LyricLine(100, "张三", agent = director),
            LyricLine(200, "李四", agent = editor),
            LyricLine(3000, "留下", agent = editor, syllables = notes, duration = 800),
            LyricLine(5000, "下一句！", agent = editor),
        ))
        cache.write(request.cacheKey, old, 1000)
        cache.keepImport(request.recording.storageId, old.document)
        val file = root.resolve("matches-v3").listFiles()!!.single()
        val imported = root.resolve("imports").listFiles()!!.single()
        file.writeText(JSONObject(file.readText()).apply { getJSONObject("lyrics").remove("parser") }.toString())
        imported.writeText(JSONObject(imported.readText()).apply { remove("parser") }.toString())
        val bytes = file.readText()
        val manual = imported.readText()
        val readOnly = LyricCache(root, readOnly = true)
        val result = readOnly.read(request.cacheKey)!!
        assertFalse(result.fresh(2000))
        val fixed = result.selection.document
        assertEquals(listOf("留下", "下一句！"), fixed.lines.map { it.text })
        assertEquals(notes, fixed.lines.first().syllables)
        assertTrue(fixed.lines.all { it.agent == null })
        assertEquals(fixed, readOnly.imported(request.recording.storageId))
        assertEquals(fixed, LyricCodec.decodeSelection(JSONObject(bytes)).document)
        assertEquals(bytes, file.readText())
        var calls = 0
        val gateway = object : LyricGateway {
            override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
            override suspend fun search(source: LyricSource, keyword: String) = emptyList<LyricHit>()
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                calls++
                return TrackLyrics(header + "\n[00:03]重新解析！", "", "", "")
            }
        }
        fun repository(online: Boolean) = LyricRepository(gateway, cache,
            { item, _ -> LocalLyricInputs(item, emptyMap()) }, now = { 2000 }, connected = { online })
        assertEquals(fixed, repository(false).resolve(request, false) {}.selection?.document)
        assertEquals(0, calls)
        assertEquals("重新解析！", repository(true).resolve(request, false) {}.selection?.document?.lines?.single()?.text)
        assertEquals(1, calls)
        assertTrue(cache.read(request.cacheKey)!!.fresh(2001))
        assertEquals(fixed, cache.imported(request.recording.storageId))
        assertEquals(manual, imported.readText())
    }

    @Test fun preserveNamedDuetsAndNormalHyphensAfterTheMetadataBlock() {
        val duet = track.copy(artist = "林雨 / 明月")
        val original = """
            [00:00]谜 - 林雨 / 明月
            [00:00.5]音樂總監 周明
            [00:01]Recording Engineer - Sam
            [00:02]林雨：继续唱
            [00:03]明月：不回头
            [00:04]【间奏】
            [00:10]风 - 雨
        """.trimIndent()
        val rows = Lyrics.document(TrackLyrics(original, "", "", ""), duet.duration, track = duet).lines
        assertEquals(listOf("继续唱", "不回头", "… … …", "风 - 雨"), rows.map { it.text })
        assertEquals(listOf("林雨", "明月", null, null), rows.map { it.agent?.name })
        assertEquals(listOf(false, true, null, null), rows.map { it.agent?.flipped })
    }
}
