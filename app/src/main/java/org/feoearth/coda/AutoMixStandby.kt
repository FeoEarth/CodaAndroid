// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch

/**
 * Media3 starts loading the next period as soon as the playing period is fully buffered.
 * Reserve that exact queue occurrence for the second deck. Only the speculative loader
 * waits here, before resolution and before acquiring cache locks or a source grant.
 * A seek, failure or cancellation hands it back. Releasing a player interrupts its loader.
 */
internal class MixLoadGate {
    private class Reservation(val key: String, val done: CountDownLatch = CountDownLatch(1))
    private var reserved: Reservation? = null
    private var lastOpened: String? = null

    @Synchronized fun reserve(key: String?): Boolean {
        if (reserved?.key != key) {
            reserved?.done?.countDown()
            reserved = key?.takeUnless { it == lastOpened }?.let(::Reservation)
        }
        return reserved != null
    }

    fun beforeOpen(key: String?) {
        while (true) {
            val wait = synchronized(this) {
                reserved?.takeIf { it.key == key } ?: run {
                    lastOpened = key
                    return
                }
            }
            try {
                wait.done.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("AutoMix retired period")
            }
        }
    }
}

/** Both decks use the same playback resolver, authorizations, cache and HTTP accounting.
 * After promotion the same factory immediately serves normal playlist loads. */
@UnstableApi
internal class MixDeckSource(
    private val bus: MixBus,
    private val playback: DataSource.Factory,
    private val standby: DataSource.Factory = playback,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = SelectedDataSource { request ->
        bus.loads.beforeOpen(request.key)
        (if (bus.primary) playback else standby) to request
    }.also { source ->
        source.addTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                if (isNetwork && !bus.primary) bus.networkOpens.incrementAndGet()
            }
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        })
    }
}
