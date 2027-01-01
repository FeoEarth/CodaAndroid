// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * A disconnect after a write is ambiguous. Reuse the operation id so the TV can
 * replay its cached result. Only an explicit first rejection permits rollback.
 */
internal class CodaHandoff(private val client: CodaConnectClient) {
    suspend fun commit(tv: SavedTvEndpoint, request: ConnectHandoffCommitRequest): ConnectCommandResult? =
        confirm(tv, request.opId) { client.commitHandoff(tv, request) }

    suspend fun pause(tv: SavedTvEndpoint, snapshot: ConnectPlaybackSnapshot, id: String): ConnectCommandResult? {
        val body = JSONObject().put("opId", id).put("action", "pause")
            .put("expectedSlotId", snapshot.currentSlotId).put("expectedPlaying", snapshot.playing)
        return confirm(tv, id) { client.sendCommand(tv, body) }?.takeIf {
            !it.ok || (it.state?.currentSlotId == snapshot.currentSlotId && it.state?.playing == false)
        }
    }

    suspend fun resume(tv: SavedTvEndpoint, snapshot: ConnectPlaybackSnapshot, pauseId: String, id: String) {
        if (!snapshot.playing) return
        val body = JSONObject().put("opId", id).put("action", "play")
            .put("expectedSlotId", snapshot.currentSlotId).put("expectedPlaying", false).put("expectedOpId", pauseId)
        confirm(tv, id) { client.sendCommand(tv, body) }
    }

    private suspend fun confirm(
        tv: SavedTvEndpoint, id: String, send: suspend () -> ConnectCommandResult,
    ): ConnectCommandResult? {
        repeat(2) { attempt ->
            val result = try {
                send()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (result != null && (if (result.ok) result.state != null else attempt == 0)) return result
            val current = try {
                client.fetchState(tv)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (current?.lastOpId == id) return ConnectCommandResult(ok = true, state = current)
        }
        return null
    }
}
