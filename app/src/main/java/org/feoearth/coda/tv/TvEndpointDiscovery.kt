// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** NSD is a source of candidates only. Bind the fresh proof to the TV socket's actual address. */
internal suspend fun findPairedTv(
    tv: SavedTvEndpoint,
    discovered: Flow<List<DiscoveredTv>>,
    probe: suspend (DiscoveredTv, String) -> String,
): DiscoveredTv? = withTimeoutOrNull(3_000L) {
    val tried = mutableSetOf(tv.endpointKey)
    var verified: DiscoveredTv? = null
    discovered.first { entries ->
        coroutineScope {
            val checks = entries.filter { tried.add(it.endpointKey) }.take(12).map { candidate ->
                async {
                    val nonce = TvConnectCrypto.generateId("probe")
                    try {
                        val proof = withTimeoutOrNull(1_300L) { probe(candidate, nonce) } ?: return@async null
                        val expected = TvConnectCrypto.signRequest(TvConnectCrypto.decodeBase64Url(tv.secretB64),
                            "TV-ENDPOINT", "${candidate.endpointKey}/$nonce", 0)
                        candidate.takeIf { TvConnectCrypto.constantTimeEquals(expected, proof) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            verified = checks.firstNotNullOfOrNull { it.await() }
            checks.forEach { it.cancel() }
        }
        verified != null
    }
    verified
}

internal suspend fun TvLanHttp.probeEndpoint(tv: SavedTvEndpoint, candidate: DiscoveredTv, nonce: String): String {
    val (status, body) = json(candidate.host, candidate.port, "/api/info?d=${tv.deviceId}&challenge=$nonce")
    return if (status == 200) JSONObject(body).optString("proof", "") else ""
}
