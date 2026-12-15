// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.io.InputStream
import java.net.URI
import java.util.concurrent.CancellationException

class PluginPackageDownloadTest {
    @Test fun boundedStreamChecksDeclaredAndActualLengthsEvenWithoutAHash() {
        fun read(length: Long, bytes: Int, limit: Int = 10) =
            PackageInput(ByteArray(bytes).inputStream(), null, length, limit).readBytes()

        assertEquals(4, read(-1, 4).size)
        assertEquals(10, read(10, 10).size)
        for ((length, count) in listOf(5L to 4, 3L to 4, -1L to 0)) {
            assertEquals("package-length", assertThrows(PackageReadFailure::class.java) { read(length, count) }.code)
        }
        assertEquals("package-size", assertThrows(PackageReadFailure::class.java) { read(-1, 11) }.code)
        assertEquals("package-size", assertThrows(PackageReadFailure::class.java) { read(11, 1) }.code)
    }

    @Test fun cancellationDuringReadWinsOverTruncation() {
        val transfer = PackageTransfer()
        val input = object : InputStream() {
            override fun read(): Int {
                transfer.cancel()
                throw EOFException()
            }
        }
        assertThrows(CancellationException::class.java) { PackageInput(input, transfer).read() }
    }

    @Test fun onlyFreshPublicCdnRequestsWithoutQueryReceiveACacheKey() {
        val original = "https://cdn.jsdelivr.net/gh/user/project@main/plugins/demo.codaplugin"
        assertEquals(original, pluginRequest(URI(original), false).url.toString())
        val fresh = pluginRequest(URI(original), true)
        assertTrue(fresh.url.toString().startsWith("$original?coda="))
        assertEquals("identity", fresh.header("Accept-Encoding"))
        assertTrue(fresh.cacheControl.noCache)
        for (url in listOf("$original?signature=abc", original.replace("cdn.jsdelivr.net", "example.org"))) {
            assertEquals(url, pluginRequest(URI(url), true).url.toString())
        }
    }
}
