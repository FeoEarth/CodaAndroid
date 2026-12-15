// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class QmcCipherTest {
    @Test fun derivedShortKeyMatchesReferenceBytesAtWrapBoundary() {
        // Synthetic TEA fixture for bytes 1..128, without any online account material.
        val cipher = QmcCipher.fromEkey("AQIDBAUGBwg0ENpQsPOCXXtClrT99x6WsvXiRhZl3sXPyX2/pfo0jeffUQfYgB2f" +
            "zN34TDAARDSSy5I8jRoCQC5XwR2eNSd0CzmaNy35lECZYGHtHX6dxvQ8bw1Rabf9" +
            "ikXtRmXN4ReQuAmvqHzv+LMPs1fL9zfM+YKB7L/pMzd8LLdtteoKAuZp+G/5Fzfq")
        assertEquals("bf86c0c7ff49c10cbf10", Hex.lower(ByteArray(10).also { cipher.apply(it, 0) }))
        assertEquals("c7c08686c0c7ff49c10c", Hex.lower(ByteArray(10).also { cipher.apply(it, 32765) }))
        assertThrows(IllegalArgumentException::class.java) { QmcCipher.fromEkey("c2hvcnQ=") }
    }

    @Test fun mapAndRc4SeeksMatchWholeRecording() {
        for (length in listOf(128, 512)) {
            val cipher = QmcCipher(ByteArray(length) { (it * 17 + 7).toByte() })
            val plain = ByteArray(40_000) { (it * 31).toByte() }
            val all = plain.clone().also { cipher.apply(it, 0) }
            for (offset in listOf(1, 127, 128, 5119, 5120, 5121, 32767)) {
                val tail = all.copyOfRange(offset, all.size)
                cipher.apply(tail, offset.toLong())
                assertArrayEquals(plain.copyOfRange(offset, plain.size), tail)
            }
        }
    }

    @Test fun qTagSeparatesPayloadWithoutAssumingFullFile() {
        val text = "ZWtleQ==,12345,2".toByteArray()
        val tail = ByteBuffer.allocate(text.size + 8).put(text).putInt(text.size).put("QTag".toByteArray()).array()
        assertEquals("ZWtleQ==" to 1000L - tail.size, QmcCipher.embedded(tail, 1000L))
        assertNull(QmcCipher.embedded(tail, 4L))
        assertNull(QmcCipher.embedded(ByteArray(8) + "STag".toByteArray(), 1000L))
    }
}
