// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.annotation.SuppressLint
import android.net.DnsResolver
import android.net.Network
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.UnknownHostException
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// Only fixed categories survive. Android exceptions can include hostnames or resolver addresses.
internal class SourceDnsFailure(val fault: TransportFault) : UnknownHostException(fault.name)

internal enum class DnsStep { System, ActiveNetwork, FakeIpBinding }

/** Retry through Android's resolver only. A normal successful lookup never uses this path.
 * Query the same default route without re-reading a cached failure in InetAddress or netd.
 * Do not use raw DNS, select an underlying network, or bypass Private DNS. */
@RequiresApi(29)
internal object AndroidDnsRetry {
    // SDK 36 declares the flags as a plain IntDef. netd tests these bits independently.
    // Bypass a stale cache entry only on the retry and keep resolver retries disabled on both calls.
    @SuppressLint("WrongConstant")
    fun lookup(network: Network?, host: String, fresh: Boolean = true): List<InetAddress> {
        val pending = CompletableFuture<List<InetAddress>>()
        val signal = CancellationSignal()
        val callback = object : DnsResolver.Callback<List<InetAddress>> {
            override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                val failure = when {
                    answer.isNotEmpty() && rcode == 0 -> null
                    rcode == 0 -> TransportFault.DnsNoAddress
                    rcode == 3 -> TransportFault.DnsNotFound
                    else -> TransportFault.DnsServer
                }
                if (failure == null) pending.complete(answer)
                else pending.completeExceptionally(SourceDnsFailure(failure))
            }
            override fun onError(error: DnsResolver.DnsException) {
                pending.completeExceptionally(SourceDnsFailure(TransportFault.DnsLookup))
            }
        }
        try {
            val flags = DnsResolver.FLAG_NO_RETRY or (if (fresh) DnsResolver.FLAG_NO_CACHE_LOOKUP else 0)
            DnsResolver.getInstance().query(network, host, flags,
                { it.run() }, signal, callback)
            return pending.get(2500, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw error.cause as? SourceDnsFailure ?: SourceDnsFailure(TransportFault.DnsLookup)
        } catch (_: TimeoutException) {
            throw SourceDnsFailure(TransportFault.DnsTimeout)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } catch (_: RuntimeException) {
            throw SourceDnsFailure(TransportFault.DnsLookup)
        } finally {
            if (!pending.isDone) signal.cancel()
        }
    }
}
