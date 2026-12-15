// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.InputStream

/** Android 12+ AOSP tombstone.proto. No abort messages, registers, absolute addresses or raw names. */
internal object NativeExitSummary {
    private val modules = setOf(
        "libhwui", "libskia", "libgui", "libui", "libEGL", "libGLESv2", "libvulkan", "libGLES_mali",
        "libGLESv2_adreno", "libEGL_adreno", "libGLESv2_angle", "libGLESv2_mtk", "vulkan.adreno", "vulkan.mali",
        "libandroid", "libandroid_runtime", "libandroidx.graphics.path", "libart", "libc", "libc++", "libc++_shared",
        "libstagefright", "libstagefright_foundation", "libmediandk", "libmedia", "libcodec2", "libaudioclient",
        "libwebviewchromium", "libmonochrome", "libquickjs-android-wrapper", "libcoda-beatnet", "libcodaicloud",
    )
    private val token = Regex("process=(Main|Plugins|Lx|Other)|tombstone=(Parsed|Unavailable|Invalid|Unsupported)" +
        "|signal=[0-9]{1,2}|siCode=-?[0-9]{1,10}|threadKind=(Main|Render|Hwui|Codec|Binder|Other)|native=Unknown")
    private val offset = Regex("[a-f0-9]{1,8}")

    fun accepts(word: String) = token.matches(word) || (word.startsWith("native=") &&
        word.substringAfter('=').substringBefore('+') in modules && offset.matches(word.substringAfter('+', "")))

    fun process(app: String, name: String?) = when (name) {
        app -> "Main"
        "$app:plugins" -> "Plugins"
        "$app:lx" -> "Lx"
        else -> "Other"
    }

    fun read(pid: Int, status: Int, stream: () -> InputStream?): String = try {
        stream()?.buffered()?.use { Proto(it).summary(pid, status) } ?: "tombstone=Unavailable"
    } catch (_: Exception) {
        "tombstone=Invalid"
    }

    // Bound both the bytes traversed and field count. Skip unknown length-delimited payloads
    // directly on the system stream. Descent is restricted to the fixed schema below.
    private class Proto(val input: InputStream) {
        private var pos = 0
        private var remaining = 250_000
        private val limit = 8 * 1024 * 1024

        fun summary(pid: Int, status: Int): String {
            var owner = 0
            var tid = 0
            var signal = 0
            var code = 0
            val threads = mutableMapOf<Int, String>()
            fields(limit, root = true) { tag, end ->
                when (tag) {
                    40 -> owner = number().toInt()
                    48 -> tid = number().toInt()
                    82 -> fields(end) { key, _ ->
                        when (key) {
                            8 -> signal = number().toInt()
                            24 -> code = number().toInt()
                        }
                    }
                    130 -> {
                        var id = 0
                        var trace: String? = null
                        fields(end) { key, stop ->
                            when (key) {
                                8 -> id = number().toInt()
                                18 -> if (tid == 0 || id == 0 || tid == id) trace = thread(stop)
                            }
                        }
                        require(threads.size < 512)
                        trace?.let { threads[id] = it }
                    }
                }
            }
            require(owner == pid && pid > 0 && tid > 0 && signal in 1..64 && (status == 0 || status == signal))
            val trace = threads[tid] ?: "Other"
            val kind = if (tid == pid) trace.replaceFirst(trace.substringBefore(' '), "Main") else trace
            return "tombstone=Parsed signal=$signal siCode=$code threadKind=$kind"
        }

        private fun thread(end: Int): String {
            var kind = "Other"
            val frames = ArrayList<String>()
            fields(end) { key, stop ->
                when (key) {
                    18 -> kind = name(stop).let {
                        when {
                            it == "RenderThread" -> "Render"
                            it.startsWith("hwui") -> "Hwui"
                            it.startsWith("Codec") || it.startsWith("MediaCodec") || it.startsWith("ACodec") -> "Codec"
                            it.startsWith("binder:") || it.startsWith("Binder:") -> "Binder"
                            else -> "Other"
                        }
                    }
                    34 -> if (frames.size < 10) {
                        var pc = 0L
                        var module = ""
                        fields(stop) { tag, boundary ->
                            when (tag) {
                                8 -> pc = number()
                                50 -> module = name(boundary).substringAfterLast('/').substringAfterLast('!').removeSuffix(".so")
                            }
                        }
                        frames += if (module in modules && pc in 0..0xffffffffL) "$module+" + pc.toString(16) else "Unknown"
                    }
                }
            }
            return kind + frames.joinToString("") { " native=$it" }
        }

        private fun name(end: Int): String {
            val size = end - pos
            if (size !in 1..512) return ""
            return ByteArray(size) { byte().toByte() }.decodeToString()
        }

        private fun fields(end: Int, root: Boolean = false, visit: (Int, Int) -> Unit) {
            while (pos < end) {
                require(--remaining >= 0)
                val first = input.read()
                if (root && first < 0) return
                require(first >= 0)
                pos++
                val tag = number(first)
                require(tag in 8..0xffffffffL)
                val wire = tag.toInt() and 7
                if (wire == 0) {
                    val start = pos
                    visit(tag.toInt(), end)
                    if (pos == start) number()
                } else {
                    val length = when (wire) {
                        1 -> 8L
                        2 -> number()
                        5 -> 4L
                        else -> error("wire")
                    }
                    require(length in 0L..(end - pos).toLong())
                    val stop = pos + length.toInt()
                    if (wire == 2) visit(tag.toInt(), stop)
                    require(pos <= stop)
                    while (pos < stop) {
                        val count = input.skip((stop - pos).toLong())
                        if (count > 0) pos += count.toInt() else byte()
                    }
                }
            }
            require(pos == end && (!root || input.read() < 0))
        }

        private fun byte(): Int {
            require(pos++ < limit)
            return input.read().also { require(it >= 0) }
        }

        private fun number(first: Int = byte()): Long {
            var part = first
            var value = 0L
            for (shift in 0..63 step 7) {
                require(shift < 63 || part <= 1)
                value = value or ((part and 127).toLong() shl shift)
                if (part < 128) return value
                part = byte()
            }
            error("varint")
        }
    }
}
