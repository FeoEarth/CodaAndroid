// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import androidx.car.app.connection.CarConnection
import androidx.lifecycle.Observer
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** A host can veto phone automation without receiving media privileges. Browser identity,
 * session commands and quality remain subject to the host's own authorization. */
internal fun interface VehicleHost {
    fun connected(): Flow<Boolean>
}

internal class AndroidAutoHost(private val app: Context) : VehicleHost {
    override fun connected(): Flow<Boolean> {
        val projection = callbackFlow {
            val type = CarConnection(app).type
            val observer = Observer<Int> { trySend(it != CarConnection.CONNECTION_TYPE_NOT_CONNECTED) }
            type.observeForever(observer)
            awaitClose { type.removeObserver(observer) }
        }
        return combine(AndroidAutoSettings.connected, projection) { browser, projected ->
            browser || projected
        }.distinctUntilChanged()
    }
}
