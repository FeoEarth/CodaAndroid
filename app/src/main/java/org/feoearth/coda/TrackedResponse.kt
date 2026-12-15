// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.ForwardingSource
import okio.buffer

/** Keep cancellation attached during connect and throughout consumption, even for an
 * application interceptor whose response does not own an OkHttp network exchange. */
internal inline fun trackResponse(crossinline detach: () -> Unit, execute: () -> Response): Response {
    try {
        val response = execute()
        val body = response.body ?: return response.also { detach() }
        val source = object : ForwardingSource(body.source()) {
            override fun close() {
                try { super.close() } finally { detach() }
            }
        }
        return response.newBuilder().body(source.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
    } catch (error: Throwable) {
        detach()
        throw error
    }
}
