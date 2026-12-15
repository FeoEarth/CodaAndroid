// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Byte accounting sits on the data sources, because a load event only says how much a load task
 * read, never where those bytes came from. These tests pin the three sources apart: a network
 * transfer, a read that was served by the cache, and a read of a local file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class PlaybackReadAccountingTest {
    private val payload = ByteArray(4_096) { (it and 0xff).toByte() }

    @Before fun resetBefore() {
        kotlinx.coroutines.runBlocking { CodaLogger.awaitReady() }
        CodaLogger.setMode(LogMode.STANDARD)
        PlaybackPerformance.reset()
    }

    @After fun resetAfter() = PlaybackPerformance.reset()

    private fun readAll(source: DataSource): Int {
        val buffer = ByteArray(512)
        var total = 0
        while (true) {
            val count = source.read(buffer, 0, buffer.size)
            if (count <= 0) break
            total += count
        }
        return total
    }

    private fun spec(uri: String) = DataSpec.Builder().setUri(Uri.parse(uri)).build()

    @Test fun switchingModesMidstreamDoesNotCountDisabledReadsOrChangeReturnedBytes() {
        val local = PlaybackReadAccounting.counted(RecordingUpstream(payload))
        val source = PlaybackReadAccounting.cached(local).createDataSource()
        CodaLogger.setMode(LogMode.OFF)
        try {
            source.open(spec("file:///music/song.mp3"))
            val bytes = ByteArray(512)
            assertEquals(512, source.read(bytes, 0, bytes.size))
            assertEquals(0L, PlaybackPerformance.snapshot().localBytes)
            CodaLogger.setMode(LogMode.STANDARD)
            assertEquals(payload.size - 512, readAll(source))
            val snapshot = PlaybackPerformance.snapshot()
            assertEquals((payload.size - 512).toLong(), snapshot.localBytes)
            assertEquals(0L, snapshot.networkBytes + snapshot.cacheBytes)
        } finally {
            source.close()
            CodaLogger.setMode(LogMode.STANDARD)
        }
    }

    @Test fun aNetworkReadIsANetworkTransfer() {
        val source = PlaybackReadAccounting.counted(RecordingUpstream(payload)).createDataSource()
        source.open(spec("https://example.test/song.mp3"))
        assertEquals(payload.size, readAll(source))
        source.close()

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(payload.size.toLong(), snapshot.networkBytes)
        assertEquals(0L, snapshot.cacheBytes)
        assertEquals(0L, snapshot.localBytes)
    }

    @Test fun aLocalReadIsNeitherCacheNorNetwork() {
        val source = PlaybackReadAccounting.counted(RecordingUpstream(payload)).createDataSource()
        source.open(spec("file:///music/song.mp3"))
        assertEquals(payload.size, readAll(source))
        source.close()

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(0L, snapshot.networkBytes)
        assertEquals(0L, snapshot.cacheBytes)
        assertEquals(payload.size.toLong(), snapshot.localBytes)
    }

    @Test fun aCacheHitIsNeverReportedAsANetworkTransfer() {
        val source = PlaybackReadAccounting.cached(RecordingUpstream(payload)).createDataSource()
        source.open(spec("https://example.test/song.mp3"))
        assertEquals(payload.size, readAll(source))
        source.close()

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals("A fully cached asset costs no network", 0L, snapshot.networkBytes)
        assertEquals(payload.size.toLong(), snapshot.cacheBytes)
    }

    @Test fun bytesThatCameFromTheNetworkAreNotAlsoCountedAsCache() {
        val network = PlaybackReadAccounting.counted(RecordingUpstream(payload))
        val source = PlaybackReadAccounting.cached(network).createDataSource()
        source.open(spec("https://example.test/song.mp3"))
        assertEquals(payload.size, readAll(source))
        source.close()

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(payload.size.toLong(), snapshot.networkBytes)
        assertEquals(0L, snapshot.cacheBytes)
    }

    @Test fun aPartiallyCachedAssetSplitsItsBytesBySource() {
        val cachedBytes = 1_500
        val network = PlaybackReadAccounting.counted(RecordingUpstream(payload))
        val source = PlaybackReadAccounting.cached(
            SplitSource(cachedBytes, payload.size, network),
        ).createDataSource()
        source.open(spec("https://example.test/song.mp3"))
        assertEquals(payload.size, readAll(source))
        source.close()

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(cachedBytes.toLong(), snapshot.cacheBytes)
        assertEquals((payload.size - cachedBytes).toLong(), snapshot.networkBytes)
        assertEquals(0L, snapshot.localBytes)
    }

    /** Serves the first [cachedBytes] from memory and everything after them from the network. */
    private class SplitSource(
        cachedBytes: Int,
        private val totalSize: Int,
        private val upstreamFactory: DataSource.Factory,
    ) : DataSource.Factory {
        private val cached = ByteArray(cachedBytes)

        override fun createDataSource(): DataSource = object : DataSource {
            private var opened: DataSpec? = null
            private var position = 0
            private var delegate: DataSource? = null

            override fun addTransferListener(transferListener: TransferListener) = Unit

            override fun open(dataSpec: DataSpec): Long {
                opened = dataSpec
                position = dataSpec.position.toInt()
                return C.LENGTH_UNSET.toLong()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val spec = opened ?: throw java.io.IOException("split source is not open")
                if (position < cached.size) {
                    val count = minOf(length, cached.size - position)
                    cached.copyInto(buffer, offset, position, position + count)
                    position += count
                    return count
                }
                if (position >= totalSize) return -1
                val source = delegate ?: upstreamFactory.createDataSource().also {
                    it.open(spec.buildUpon().setPosition(position.toLong()).build())
                    delegate = it
                }
                val count = source.read(buffer, offset, length)
                if (count > 0) position += count
                return count
            }

            override fun getUri(): Uri? = opened?.uri

            override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

            override fun close() {
                delegate?.close()
                delegate = null
                opened = null
            }
        }
    }
}
