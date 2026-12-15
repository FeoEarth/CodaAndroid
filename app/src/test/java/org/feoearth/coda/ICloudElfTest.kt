// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ICloudElfTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun verifyBuiltLibrariesWhenAvailable() {
        val dir = System.getenv("CODA_ICLOUD_NATIVE_DIR") ?: return
        val abis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        for (abi in abis) {
            val file = File(dir, "$abi/libcodaicloud.so")
            ICloudElf.verify(file, abi)
            for (other in abis - abi) assertThrows(IOException::class.java) { ICloudElf.verify(file, other) }
        }
    }

    // Minimal ELF64 metadata for repeatable tests without the external Go build.
    private fun library(edit: ByteBuffer.() -> Unit = {}): File {
        val bytes = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0, 0x464c457f).put(4, 2).putShort(5, 0x0101)
            putShort(16, 3).putShort(18, 183).putInt(20, 1)
            putLong(32, 64).putLong(40, 192)
            putShort(52, 64).putShort(54, 56).putShort(56, 2).putShort(58, 64).putShort(60, 4)
            // PT_LOAD and PT_DYNAMIC
            putInt(64, 1).putInt(68, 5).putLong(96, 640).putLong(104, 640).putLong(112, 16384)
            putInt(120, 2).putLong(128, 176).putLong(152, 16).putLong(160, 16)
            // SHT_DYNSYM and its linked SHT_STRTAB
            putInt(260, 11).putLong(280, 448).putLong(288, 72).putInt(296, 2).putLong(312, 24)
            putInt(324, 3).putLong(344, 520).putLong(352, 112)
            putInt(388, 1).putLong(408, 632).putLong(416, 8)
            position(521)
            listOf("exchange", "interfaceVersion").forEachIndexed { index, method ->
                val entry = 472 + index * 24
                putInt(entry, position() - 520).put(entry + 4, 0x12).putShort(entry + 6, 3)
                putLong(entry + 8, 632L + index * 4)
                put("Java_org_feoearth_coda_ICloudNative_$method\u0000".toByteArray())
            }
            edit()
        }.array()
        return temp.newFile().apply { writeBytes(bytes) }
    }

    private fun reject(edit: ByteBuffer.() -> Unit) {
        val file = library(edit)
        assertThrows(IOException::class.java) { ICloudElf.verify(file, "arm64-v8a") }
    }

    @Test fun checksHeaderAndAbi() {
        val file = library()
        ICloudElf.verify(file, "arm64-v8a")
        for (abi in listOf("x86_64", "armeabi-v7a", "unsupported")) {
            assertThrows(IOException::class.java) { ICloudElf.verify(file, abi) }
        }
        reject { put(0, 0) }
        reject { put(4, 1) }
        reject { put(5, 2) }
        reject { putShort(16, 2) }
        file.writeBytes(file.readBytes().copyOf(48))
        assertThrows(IOException::class.java) { ICloudElf.verify(file, "arm64-v8a") }
    }

    @Test fun rejectsInvalidSegmentsAndOffsets() {
        reject { putLong(112, 4096) }
        reject { putLong(112, 24576) }
        reject { putLong(80, 4096) }
        reject { putLong(96, 641) }
        reject { putLong(104, 639) }
        reject { putInt(68, 4) }
        reject { putInt(120, 0) }
        reject { putLong(32, Long.MAX_VALUE) }
        reject { putLong(40, -1) }
        reject { putLong(352, Long.MAX_VALUE) }
        reject { putInt(296, Int.MAX_VALUE) }
    }

    @Test fun requiresBothDefinedVisibleJniFunctions() {
        reject { putInt(472, 0) }
        reject { putInt(496, 1) }
        reject { putShort(478, 0) }
        reject { put(501, 2) }
        reject { put(476, 0x11) }
        reject { putLong(504, 640) }
        reject { putInt(496, Int.MAX_VALUE) }
    }
}
