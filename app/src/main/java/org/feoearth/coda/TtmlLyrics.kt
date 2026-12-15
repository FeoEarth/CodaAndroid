// SPDX-License-Identifier: GPL-3.0-only
// AMLL / Apple Music conventions from Coda's TTMLLyricParser.swift and MeloX.
// See ThirdPartyNotices/MeloX.md.
package org.feoearth.coda

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import kotlin.math.roundToLong

internal object TtmlLyrics {
    private val rootTag = Regex("""<(?:[\w.-]+:)?tt(?:\s|>)""")
    private val clock = Regex("""(?:(?:(\d+):)?(\d+):)?(\d+(?:\.\d+)?|\.\d+)(ms|s)?""")
    private val secondary = setOf("x-translation", "x-roman", "x-bg")

    fun matches(source: String): Boolean = source.firstOrNull { !it.isWhitespace() && it != '\uFEFF' } == '<' &&
        rootTag.containsMatchIn(source)

    private fun time(raw: String?): Long? {
        val (hours, minutes, value, unit) = clock.matchEntire(raw?.trim() ?: return null)?.destructured ?: return null
        val seconds = value.toDoubleOrNull() ?: return null
        val ms = if (unit == "ms") {
            if (minutes.isNotEmpty()) return null
            seconds
        } else {
            if (minutes.isNotEmpty() && (seconds >= 60 || unit.isNotEmpty())) return null
            val m = minutes.ifEmpty { "0" }.toDoubleOrNull() ?: return null
            val h = hours.ifEmpty { "0" }.toDoubleOrNull() ?: return null
            if (hours.isNotEmpty() && m >= 60) return null
            ((h * 60 + m) * 60 + seconds) * 1000
        }
        return ms.takeIf { it in 0.0..86_400_000.0 }?.roundToLong()
    }

    private class Element(val tag: String, val attrs: Map<String, String>) {
        val content = mutableListOf<Any>() // interleaved text buffers and child elements
        val role = attrs["role"]?.split(' ')?.firstOrNull { it in secondary }
        val begin = time(attrs["begin"])
        val end = time(attrs["end"]) ?: begin?.let { start -> time(attrs["dur"])?.plus(start) }
        fun children() = content.asSequence().filterIsInstance<Element>()

        // Do not search through a different vocal or annotation track.
        fun select(predicate: (Element) -> Boolean): List<Element> = buildList {
            fun visit(parent: Element) {
                for (child in parent.children()) {
                    if (predicate(child)) add(child) else if (child.role == null) visit(child)
                }
            }
            visit(this@Element)
        }
    }

    private class Reader : DefaultHandler() {
        val root = Element("", emptyMap())
        private val stack = mutableListOf(root)
        private var count = 0

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            throw SAXException("External entities are disabled")

        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            if (++count > 65_536 || stack.size > 64) throw SAXException("TTML too large")
            val node = Element(qName.substringAfterLast(':'), buildMap {
                for (i in 0 until attributes.length) {
                    put(attributes.getQName(i).substringAfterLast(':'), attributes.getValue(i))
                }
            })
            stack.last().content.add(node)
            stack.add(node)
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            stack.removeAt(stack.lastIndex)
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            val parts = stack.last().content
            val buffer = parts.lastOrNull() as? StringBuilder ?: StringBuilder().also { parts.add(it) }
            buffer.append(ch, start, length)
        }
    }

    private data class Track(val text: String, val notes: List<LyricSyllable>, val lang: String?) {
        val priority get() = when (val language = lang?.lowercase()?.replace('_', '-').orEmpty()) {
            "zh-cn", "zh-hans", "zh-hans-cn" -> 0
            else -> when (language.substringBefore('-')) {
                "zh" -> 1
                "en" -> 2
                else -> 3
            }
        }
    }

    private fun Element.track(language: String? = null): Track? {
        val notes = mutableListOf<LyricSyllable>()
        val text = StringBuilder()
        fun append(part: String, span: Element?) {
            if (part.isEmpty()) return
            text.append(part)
            if (notes.size > 1_024) return
            val start = span?.begin
            val duration = if (span == null || start == null) null else span.end?.minus(start)
            val origin = if (start != null && duration != null && duration > 0) LyricTimingOrigin.Original
                else LyricTimingOrigin.Unresolved
            notes.add(LyricSyllable(start ?: -1L, duration ?: 0L, part, origin, authoredOnset = start != null))
        }
        fun visit(element: Element, inherited: Element?, preserve: Boolean) {
            val span = if (element.tag == "span" && element.begin != null) element else inherited
            val verbatim = element.attrs["space"]?.let { it == "preserve" } ?: preserve
            for (part in element.content) {
                if (part is Element) {
                    if (part.role != null) continue
                    if (part.tag == "br") append("\n", null) else visit(part, span, verbatim)
                } else {
                    val literal = part.toString()
                    // Ignore XML layout indentation only. Inline spaces and explicit breaks are authored.
                    if (!verbatim && '\n' in literal && literal.isBlank()) continue
                    append(literal, span)
                }
            }
        }
        visit(this, null, false)
        val body = text.toString().trim()
        if (body.isEmpty()) return null
        val timed = notes.takeIf { it.size <= 1_024 && it.any(LyricSyllable::authoredOnset) }.orEmpty()
        return Track(body, timed, attrs["lang"] ?: language)
    }

    fun parse(source: String): LyricDocument = parse(source, null)

    fun parse(source: String, metadata: ((Map<String, List<String>>, Long?) -> Unit)?): LyricDocument {
        // Reject DTDs before SAX sees the input, including on Android SAX implementations
        // without the Apache disallow-doctype-decl feature.
        if (source.length > 4 * 1024 * 1024 || "<!DOCTYPE" in source) return LyricDocument()
        val reader = Reader()
        try {
            SAXParserFactory.newInstance().newSAXParser().parse(
                InputSource(StringReader(source.trimStart { it == '\uFEFF' || it.isWhitespace() })), reader)
        } catch (_: SAXException) {
            return LyricDocument()
        }
        val root = reader.root.children().singleOrNull()?.takeIf { it.tag == "tt" } ?: return LyricDocument()
        val agents = mutableMapOf<String, LyricAgent>()
        var people = 0
        fun agent(id: String, node: Element? = null) = agents.getOrPut(id) {
            val group = node?.attrs?.get("type").equals("group", true)
            val name = node?.select { it.tag == "name" }?.firstOrNull()?.track()?.text ?: id
            LyricAgent(id, name, group, !group && people++ > 0)
        }
        for (node in root.select { it.tag == "agent" }) node.attrs["id"]?.let { agent(it, node) }
        fun tracks(tag: String): Map<String, Track> = buildMap {
            for (container in root.select { it.tag == tag }) {
                for (node in container.select { it.tag == "text" }) {
                    val key = node.attrs["for"]?.removePrefix("#") ?: continue
                    val track = node.track(container.attrs["lang"]) ?: continue
                    if (track.priority < (get(key)?.priority ?: Int.MAX_VALUE)) put(key, track)
                }
            }
        }
        val translations = tracks("translation")
        val readings = tracks("transliteration")
        val rows = mutableListOf<LyricLine>()
        val plain = mutableListOf<String>()
        val body = root.children().firstOrNull { it.tag == "body" } ?: root
        if (metadata != null) {
            val fields = root.children().firstOrNull { it.tag == "head" }?.select { it.tag == "meta" }
                .orEmpty().take(128).mapNotNull { element ->
                    val key = element.attrs["key"] ?: return@mapNotNull null
                    val value = element.attrs["value"]?.trim()?.takeIf { it.length in 1..256 && it.none(Char::isISOControl) }
                        ?: return@mapNotNull null
                    key to value
                }.groupBy({ it.first }, { it.second })
            metadata(fields, time(body.attrs["dur"]))
        }
        for (p in body.select { it.tag == "p" }.take(4000)) {
            if (p.role == "x-translation" || p.role == "x-roman") continue
            for (node in listOf(p) + p.select { it.role == "x-bg" }) {
                val main = node.track() ?: continue
                plain.add(main.text)
                val start = node.begin ?: main.notes.filter { it.authoredOnset }.minOfOrNull { it.time } ?: p.begin ?: continue
                val end = node.end ?: main.notes.filter { it.measured }.maxOfOrNull { it.time + it.duration } ?: p.end
                val key = node.attrs["key"]
                fun annotation(role: String) = node.select { it.role == role }.mapNotNull { it.track() }.minByOrNull { it.priority }
                val translation = annotation("x-translation") ?: key?.let(translations::get)
                val reading = annotation("x-roman") ?: key?.let(readings::get)
                val singer = (node.attrs["agent"] ?: p.attrs["agent"])?.let { agent(it.removePrefix("#")) }
                rows.add(LyricLine(start, main.text, translation?.text, reading?.text, main.notes,
                    end?.minus(start)?.takeIf { it > 0 }, singer, node.role == "x-bg", reading?.notes.orEmpty()))
            }
        }
        // A paragraph without any onset still belongs to the transcript. Keep
        // that transcript alongside the timed rows without inventing a seek target.
        return LyricDocument(rows.sortedBy { it.time }, if (rows.size < plain.size) plain.joinToString("\n") else null)
    }
}
