// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Activity
import android.net.ConnectivityManager
import android.net.NetworkRequest
import android.os.Build

internal val Activity.inMultiWindowCompat: Boolean
    get() = Build.VERSION.SDK_INT >= 24 && isInMultiWindowMode

/** Marshmallow has no default-network callback. Watch all accessible transports and
 * let the consumer re-read the active network, just as on a default route change. */
internal fun ConnectivityManager.observeNetworkChanges(callback: ConnectivityManager.NetworkCallback) {
    if (Build.VERSION.SDK_INT >= 24) registerDefaultNetworkCallback(callback)
    else registerNetworkCallback(NetworkRequest.Builder()
        .removeCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback)
}

internal fun <T> threadLocalValue(create: () -> T): ThreadLocal<T> =
    object : ThreadLocal<T>() {
        override fun initialValue(): T = create()
    }
