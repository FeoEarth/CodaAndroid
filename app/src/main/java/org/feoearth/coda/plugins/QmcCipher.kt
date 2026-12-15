// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda 0.1.6 Core/Decryption/QMCDecryptor.swift.
package org.feoearth.coda

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** Immutable range cipher shared by the probe, playback seeks and resumable transfers. */
internal class QmcCipher(private val key: ByteArray) {
    private val n = key.size
    private val box = IntArray(if (n > 300) n else 0) { it and 255 }
    private val hash: Long

    init {
        require(n in 1..16384)
        var j = 0
        for (i in box.indices) {
            j = (j + box[i] + (key[i].toInt() and 255)) % n
            val t = box[i]
            box[i] = box[j]
            box[j] = t
        }
        var h = 1L
        for (b in key) {
            if (b.toInt() == 0) continue
            val next = (h * (b.toInt() and 255)) and 0xffffffffL
            if (next <= h) break
            h = next
        }
        hash = h
    }

    private fun segmentKey(id: Long): Int {
        val seed = key[(id % n).toInt()].toInt() and 255
        return if (seed == 0) 0 else ((hash.toDouble() / ((id + 1) * seed) * 100).toLong() % n).toInt()
    }

    fun apply(bytes: ByteArray, offset: Long, count: Int = bytes.size) {
        require(offset in 0..(Long.MAX_VALUE - count) && count in 0..bytes.size)
        if (box.isEmpty()) {
            for (i in 0 until count) {
                val at = offset + i
                val position = (if (at > 32767) at % 32767 else at).toInt()
                val index = (position * position + 71214) % n
                val value = key[index].toInt() and 255
                val rotation = (index + 4) and 7
                val mask = (value shl rotation) or (value ushr rotation)
                bytes[i] = (bytes[i].toInt() xor mask).toByte()
            }
            return
        }
        var i = 0
        while (i < count && offset + i < 128) {
            bytes[i] = (bytes[i].toInt() xor key[segmentKey(offset + i)].toInt()).toByte()
            i++
        }
        val work = IntArray(n)
        while (i < count) {
            val at = offset + i
            val within = (at % 5120).toInt()
            val length = minOf(count - i, 5120 - within)
            val skip = within + segmentKey(at / 5120)
            box.copyInto(work)
            var j = 0
            var k = 0
            for (p in -skip until length) {
                j = (j + 1) % n
                k = (k + work[j]) % n
                val t = work[j]
                work[j] = work[k]
                work[k] = t
                if (p >= 0) {
                    val mask = work[(work[j] + work[k]) % n]
                    bytes[i + p] = (bytes[i + p].toInt() xor mask).toByte()
                }
            }
            i += length
        }
    }

    companion object {
        private val prefix = "QQMusic EncV2,Key:".toByteArray()
        private val simple = byteArrayOf(0x69, 0x56, 0x46, 0x38, 0x2b, 0x20, 0x15, 0x0b)

        fun fromEkey(ekey: String): QmcCipher {
            require(ekey.length in 1..16384)
            val decoder = Base64.getMimeDecoder()
            var raw = decoder.decode(ekey)
            if (raw.size >= prefix.size && raw.copyOf(prefix.size).contentEquals(prefix)) {
                val inner = tea(raw.copyOfRange(prefix.size, raw.size), "386ZJY!@#*\$%^&)(".toByteArray())
                raw = decoder.decode(tea(inner, "**#!(#\$%&^a1cZ,T".toByteArray()))
            }
            require(raw.size >= 24)
            val mix = ByteArray(16) { if (it % 2 == 0) simple[it / 2] else raw[it / 2] }
            return QmcCipher(raw.copyOf(8) + tea(raw.copyOfRange(8, raw.size), mix))
        }

        /** Tencent TEA mode. Each block is chained with both the previous input and previous output. */
        private fun tea(raw: ByteArray, mix: ByteArray): ByteArray {
            require(raw.size >= 16 && raw.size % 8 == 0)
            val input = ByteBuffer.wrap(raw)
            val out = ByteBuffer.allocate(raw.size)
            val keys = ByteBuffer.wrap(mix)
            val k = IntArray(4) { keys.int }
            val delta = 0x9e3779b9.toInt()
            var previous = 0L
            var state = 0L
            while (input.hasRemaining()) {
                val current = input.long
                val block = current xor state
                var a = (block ushr 32).toInt()
                var b = block.toInt()
                var sum = 0xe3779b90.toInt()
                repeat(16) {
                    b -= ((a shl 4) + k[2]) xor (a + sum) xor ((a ushr 5) + k[3])
                    a -= ((b shl 4) + k[0]) xor (b + sum) xor ((b ushr 5) + k[1])
                    sum -= delta
                }
                state = (a.toLong() shl 32) or (b.toLong() and 0xffffffffL)
                out.putLong(state xor previous)
                previous = current
            }
            val start = 3 + (out[0].toInt() and 7)
            require(start <= raw.size - 7)
            return out.array().copyOfRange(start, raw.size - 7)
        }

        fun embedded(tail: ByteArray, total: Long): Pair<String, Long>? {
            if (tail.size < 8 || total < tail.size) return null
            val buf = ByteBuffer.wrap(tail)
            val qTag = when (buf.getInt(tail.size - 4)) {
                0x51546167 -> true
                0x53546167 -> return null
                else -> false
            }
            val end = tail.size - if (qTag) 8 else 4
            if (!qTag) buf.order(ByteOrder.LITTLE_ENDIAN)
            val size = buf.getInt(end)
            if (size !in 1..end || !qTag && size >= 1024) return null
            val ekey = String(tail, end - size, size, Charsets.UTF_8).substringBefore(',').trim { it <= ' ' }
            return if (ekey.isBlank()) null else ekey to total - (tail.size - end) - size
        }
    }
}
