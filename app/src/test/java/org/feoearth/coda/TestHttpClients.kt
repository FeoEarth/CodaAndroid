package org.feoearth.coda

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress

/** Test-only transport for local HTTP fixtures. Never use from app production code. */
internal fun loopbackTestHttpClient(): OkHttpClient {
    val loopback = InetAddress.getByName("127.0.0.1")
    return OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
        .followRedirects(false)
        .addInterceptor { chain ->
            check(chain.request().url.host == "fixture.test")
            chain.proceed(chain.request())
        }
        .connectionSpecs(listOf(okhttp3.ConnectionSpec.CLEARTEXT))
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (hostname == "fixture.test") listOf(loopback) else throw java.net.UnknownHostException()
        })
        .build()
}
