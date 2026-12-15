// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Build
import android.os.Process
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

internal object ICloudElf {
    private val machines = mapOf("armeabi-v7a" to 40, "arm64-v8a" to 183, "x86" to 3, "x86_64" to 62)
    private val exports = listOf("exchange", "interfaceVersion").map {
        "Java_org_feoearth_coda_ICloudNative_$it\u0000".toByteArray()
    }

    fun processAbi(): String? {
        val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        // A later ABI may be supported only through a native bridge.
        return abis.firstOrNull()?.takeIf { it in machines }
    }

    private fun ensure(valid: Boolean) {
        if (!valid) throw IOException("Invalid iCloud native library")
    }

    /** Structural checks on the authenticated file before passing it to the platform linker. */
    fun verify(file: File, abi: String) {
        file.inputStream().channel.use { channel ->
            val size = channel.size()
            ensure(size in 64..Int.MAX_VALUE.toLong())
            channel.map(FileChannel.MapMode.READ_ONLY, 0, size).order(ByteOrder.LITTLE_ENDIAN).validate(abi)
        }
    }

    private fun ByteBuffer.validate(abi: String) {
        val wide = abi == "arm64-v8a" || abi == "x86_64"
        fun field(narrow: Int, large: Int) = if (wide) large else narrow
        fun short(at: Int) = getShort(at).toInt() and 0xffff
        fun word(at: Int) = if (wide) getLong(at) else getInt(at).toLong() and 0xffffffffL
        fun offset(start: Long, size: Long): Int {
            ensure(size >= 0 && start in 0..limit() - size)
            return start.toInt()
        }

        ensure(getInt(0) == 0x464c457f && get(4).toInt() == field(1, 2))
        ensure(short(5) == 0x0101 && getInt(20) == 1) // Little-endian, current ELF version
        ensure(short(16) == 3 && short(18) == machines[abi]) // ET_DYN
        ensure(short(field(40, 52)) == field(52, 64))

        val phSize = field(32, 56)
        val phCount = short(field(44, 56))
        ensure(short(field(42, 54)) == phSize)
        val programs = offset(word(field(28, 32)), phSize.toLong() * phCount)
        val code = mutableListOf<LongRange>()
        val addressLimit = if (wide) Long.MAX_VALUE else 1L shl 32
        var dynamic = false
        repeat(phCount) {
            val p = programs + it * phSize
            val start = word(p + field(4, 8))
            val size = word(p + field(16, 32))
            offset(start, size)
            when (getInt(p)) {
                1 -> { // PT_LOAD
                    val address = word(p + field(8, 16))
                    val memory = word(p + field(20, 40))
                    val align = word(p + field(28, 48))
                    ensure(memory >= size && address in 0..addressLimit - memory)
                    ensure(align >= 16384 && (align and (align - 1)) == 0L && address % align == start % align)
                    if (getInt(p + field(24, 4)) and 1 != 0) code += address until address + size
                }
                2 -> dynamic = size > 0 // PT_DYNAMIC
                3 -> throw IOException("Unexpected ELF interpreter")
            }
        }
        ensure(dynamic && code.isNotEmpty())

        // Follow SHT_DYNSYM.sh_link to its own string table. Raw string matches also find imports.
        val shSize = field(40, 64)
        val shCount = short(field(48, 60))
        ensure(short(field(46, 58)) == shSize)
        val sections = offset(word(field(32, 40)), shSize.toLong() * shCount)
        fun section(index: Int) = sections + index * shSize
        fun length(s: Int) = word(s + field(20, 32))
        fun data(s: Int) = offset(word(s + field(16, 24)), length(s))
        val symbols = (0 until shCount).firstOrNull { getInt(section(it) + 4) == 11 }?.let(::section)
            ?: throw IOException("Missing dynamic symbols")
        val link = getInt(symbols + field(24, 40))
        ensure(link in 1 until shCount)
        val strings = section(link)
        ensure(getInt(strings + 4) == 3)
        val names = data(strings)
        val table = data(symbols)
        val stride = field(16, 24)
        ensure(word(symbols + field(36, 56)) == stride.toLong() && length(symbols) % stride == 0L)
        val missing = exports.toMutableList()
        repeat(length(symbols).toInt() / stride) {
            val entry = table + it * stride
            if (get(entry + field(12, 4)).toInt() != 0x12 || // GLOBAL FUNC
                get(entry + field(13, 5)).toInt() and 3 != 0 ||
                short(entry + field(14, 6)) !in 1 until shCount
            ) return@repeat
            val name = getInt(entry)
            val address = word(entry + field(4, 8))
            if (code.none { address in it }) return@repeat
            missing.removeAll { symbol ->
                name >= 0 && name.toLong() + symbol.size <= length(strings) &&
                    symbol.indices.all { get(names + name + it) == symbol[it] }
            }
        }
        ensure(missing.isEmpty())
    }
}
