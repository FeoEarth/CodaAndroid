// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class NativeExitSummaryTest {
    private class Message : ByteArrayOutputStream() {
        private fun number(value: Long) {
            var rest = value
            while (rest ushr 7 != 0L) {
                write(rest.toInt() or 128)
                rest = rest ushr 7
            }
            write(rest.toInt())
        }
        fun scalar(id: Int, value: Long) { number(id * 8L); number(value) }
        fun bytes(id: Int, data: ByteArray) { number(id * 8L + 2); number(data.size.toLong()); write(data) }
        fun message(id: Int, make: Message.() -> Unit) = bytes(id, Message().apply(make).toByteArray())
        fun text(id: Int, text: String) = bytes(id, text.encodeToByteArray())
    }

    private fun trace(tid: Long = 59) = Message().apply {
        text(2, "device-private")
        scalar(5, 42)
        scalar(6, tid)
        text(9, "cmdline-private")
        message(10) { scalar(1, 11); scalar(3, -6); scalar(9, 0x123456789abcL) }
        text(14, "private-abort")
        for (id in listOf(42L, 59L)) message(16) {
            scalar(1, id)
            message(2) {
                scalar(1, id)
                text(2, if (id == 42L) "secret" else "RenderThread")
                message(4) {
                    scalar(1, 0x1abc)
                    scalar(2, 0x123456789abcL)
                    text(4, "private-symbol")
                    text(6, if (id == 59L) "/system/lib64/libhwui.so" else "/private/libart.so")
                }
                message(4) { text(6, "/private/credentials.so") }
            }
        }
        bytes(18, ByteArray(65_536))
    }.toByteArray()

    @Test fun selectsFaultingThreadAndEmitsOnlyKnownLibrariesAndRelativeOffsets() {
        val line = NativeExitSummary.read(42, 11) { trace().inputStream() }
        assertEquals("tombstone=Parsed signal=11 siCode=-6 threadKind=Render native=libhwui+1abc native=Unknown", line)
        assertEquals(line, LogEntry.safeMetadata(line))
        val main = NativeExitSummary.read(42, 11) { trace(42).inputStream() }
        assertTrue(main.endsWith("threadKind=Main native=libart+1abc native=Unknown"))
        assertEquals("", LogEntry.safeMetadata("native=private+123"))
        assertEquals("", LogEntry.safeMetadata("native=libart+123456789abc"))
        assertEquals("", LogEntry.safeMetadata("threadKind=private"))
    }

    @Test fun absentDamagedMismatchedOrOversizeTracesNeverObscureTheExit() {
        assertEquals("tombstone=Unavailable", NativeExitSummary.read(42, 11) { null })
        assertEquals("tombstone=Invalid", NativeExitSummary.read(42, 11) { throw IOException("private") })
        assertEquals("tombstone=Invalid", NativeExitSummary.read(42, 6) { trace().inputStream() })
        assertEquals("tombstone=Invalid", NativeExitSummary.read(99, 11) { trace().inputStream() })
        for (bad in listOf(trace().copyOf(200), byteArrayOf(82, -1, -1, -1, 127), ByteArray(26) { -1 })) {
            assertEquals("tombstone=Invalid", NativeExitSummary.read(42, 11) { bad.inputStream() })
        }
    }

    @Test fun processRolesArePackageScoped() {
        for ((name, role) in mapOf("pkg" to "Main", "pkg:plugins" to "Plugins", "pkg:lx" to "Lx",
            "pkg:other" to "Other", "private:plugins" to "Other")) {
            assertEquals(role, NativeExitSummary.process("pkg", name))
            assertEquals("status=11 process=$role", LogEntry.safeMetadata("status=11 process=$role"))
        }
    }

    @Test fun upgradingMayOnlySupplementAnExactStatusOnlyRecord() {
        fun entry(detail: String) = LogEntry(1234, LogModule.CRASH, LogLevel.ERROR, "exit.native", 5L,
            "f".repeat(32), "a".repeat(16), null, detail)
        val prior = entry("status=11")
        assertTrue(prior.legacyNative(1234, 11, false))
        assertFalse(prior.legacyNative(1234, 11, true))
        assertFalse(prior.legacyNative(1234, 6, false))
        assertFalse(prior.legacyNative(1235, 11, false))
        assertFalse(entry("status=11 process=Main").legacyNative(1234, 11, false))
    }
}
