// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

/** Deltas use 1/10000 of the screen; scroll uses hundredths of a wheel notch. */
internal data class TvPointerEvent(
    val action: String, val dx: Int = 0, val dy: Int = 0, val smoothing: Int = 0,
)

/** One stream per authenticated socket. Bind every sample to this connection and its ordering. */
internal class TvPointerStream(private val nonce: String, private val key: ByteArray) {
    private var last = 0L
    private var allowance = 30.0
    private var previous = System.nanoTime()

    fun accept(json: JSONObject): TvPointerEvent? {
        val now = System.nanoTime()
        allowance = (allowance + (now - previous) * 90e-9).coerceAtMost(30.0)
        previous = now
        if (allowance < 1) return null
        allowance -= 1
        val seq = json.opt("seq") as? Int ?: return null
        if (seq <= last) return null
        val action = json.opt("action") as? String ?: return null
        val x = json.opt("dx") as? Int ?: return null
        val y = json.opt("dy") as? Int ?: return null
        val smooth = json.opt("smooth") as? Int ?: return null
        val bound = when (action) {
            "move" -> 5000
            "scroll" -> 800
            "center", "click", "hold", "hide" -> 0
            else -> return null
        }
        if (x !in -bound..bound || y !in -bound..bound || smooth !in 0..100) return null
        val signed = TvConnectCrypto.signRequest(key, "POINTER", "$nonce/$action/$x/$y/$smooth", seq.toLong())
        if (!TvConnectCrypto.constantTimeEquals(signed, json.optString("sig"))) return null
        last = seq.toLong()
        return TvPointerEvent(action, x, y, smooth)
    }
}
