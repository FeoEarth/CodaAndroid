// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ICloudModuleDownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val asset = ICloudAsset("arm64-v8a", "module.gz", 6L, 8L, "", "")
    private val partial by lazy { folder.newFile().apply { writeText("abc") } }

    private fun calls(handle: (Request) -> Response) = OkHttpClient.Builder()
        .addInterceptor { handle(it.request()) }.build()

    private fun Request.reply(code: Int, bytes: String = "", vararg headers: Pair<String, String>) =
        Response.Builder().request(this).protocol(Protocol.HTTP_2).code(code).message("test")
            .body(bytes.toResponseBody()).header("Content-Length", bytes.length.toString())
            .apply { headers.forEach { (name, value) -> header(name, value) } }.build()

    @Test fun resumesOnlyExactRangeAcrossSignedRedirect() = runBlocking {
        val progress = mutableListOf<Long>()
        val requests = mutableListOf<Request>()
        val client = calls { request ->
            requests += request
            if (requests.size == 1) request.reply(302, "", "Location" to
                "https://release-assets.githubusercontent.com/files/download?token=private")
            else request.reply(206, "def", "Content-Range" to "bytes 3-5/6")
        }
        ICloudModuleDownload.fetch(asset, partial, client) { progress += it }
        assertEquals("https://github.com/FeoEarth/CodaAndroid/releases/download/${ICloudRelease.TAG}/module.gz",
            requests.first().url.toString())
        assertEquals(2, requests.size)
        requests.forEach {
            assertEquals("bytes=3-", it.header("Range"))
            assertEquals("identity", it.header("Accept-Encoding"))
        }
        assertEquals("abcdef", partial.readText())
        assertEquals(3L, progress.first())
        assertEquals(6L, progress.last())
        ICloudModuleDownload.fetch(asset, partial, calls { error("already complete") }) {}
    }

    @Test fun rejectsUnsafeRedirectsBeforeContactingDestination() {
        for (destination in listOf(
            "http://release-assets.githubusercontent.com/file",
            "https://release-assets.githubusercontent.com.evil.example/file",
            "https://objects.githubusercontent.com:8080/file",
            "https://user:password@objects.githubusercontent.com/file",
            "https://github.com/another/repository", "/other", "https://127.0.0.1/file",
        )) {
            var count = 0
            val client = calls { count++; it.reply(302, "", "Location" to destination) }
            val error = assertThrows(IOException::class.java) {
                runBlocking { ICloudModuleDownload.fetch(asset, partial, client) {} }
            }
            assertFalse(error.toString().contains(destination))
            assertEquals(1, count)
        }
    }

    @Test fun invalidResponsesLeavePartialIntact() {
        val valid = "Content-Range" to "bytes 3-5/6"
        val responses = listOf<Request.() -> Response>(
            { reply(206, "def") },
            { reply(206, "def", "Content-Range" to "bytes 2-4/6") },
            { reply(206, "def", "Content-Range" to "bytes 3-5/7") },
            { reply(206, "def", valid, "Content-Encoding" to "gzip") },
            { reply(206, "def", valid, "Transfer-Encoding" to "chunked") },
            { reply(206, "def", valid, "Content-Length" to "4") },
            { reply(200, "abcdef", valid) },
            { reply(200, "abcdefg") },
            { reply(404, "abcdef") },
        )
        for (response in responses) {
            val client = calls(response)
            assertThrows(IOException::class.java) {
                runBlocking { ICloudModuleDownload.fetch(asset, partial, client) {} }
            }
            assertEquals("abc", partial.readText())
        }
    }

    @Test fun fullResponseReplacesPartialEvenIfServerIgnoresRange() = runBlocking {
        ICloudModuleDownload.fetch(asset, partial, calls { it.reply(200, "123456") }) {}
        assertEquals("123456", partial.readText())
    }

    @Test fun unsatisfiableRangeRetriesWithoutRange() = runBlocking {
        val ranges = mutableListOf<String?>()
        val client = calls {
            ranges += it.header("Range")
            if (ranges.size == 1) it.reply(416) else it.reply(200, "123456")
        }
        ICloudModuleDownload.fetch(asset, partial, client) {}
        assertEquals(listOf("bytes=3-", null), ranges)
        assertEquals("123456", partial.readText())
    }

    @Test fun networkFailureRetriesFromPinnedOrigin() = runBlocking {
        var count = 0
        val client = calls {
            if (++count == 1) throw IOException("failure with private URI")
            it.reply(206, "def", "Content-Range" to "bytes 3-5/6")
        }
        ICloudModuleDownload.fetch(asset, partial, client) {}
        assertEquals(2, count)
        assertEquals("abcdef", partial.readText())
    }

    @Test fun truncatedBodyResumesAtBytesActuallyWritten() = runBlocking {
        partial.writeText("")
        val ranges = mutableListOf<String?>()
        val client = calls {
            ranges += it.header("Range")
            if (ranges.size == 1) {
                it.reply(200, "abcdef").newBuilder()
                    .body(Buffer().writeUtf8("ab").asResponseBody(contentLength = 6L)).build()
            } else it.reply(206, "cdef", "Content-Range" to "bytes 2-5/6")
        }
        ICloudModuleDownload.fetch(asset, partial, client) {}
        assertEquals(listOf(null, "bytes=2-"), ranges)
        assertEquals("abcdef", partial.readText())
    }

    @Test fun cancellationInterruptsBlockedCallAndPreservesPartial() = runBlocking {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val client = calls {
            entered.countDown()
            cancelled.await(5, TimeUnit.SECONDS)
            throw IOException("cancelled")
        }
        val factory = Call.Factory { request ->
            val delegate = client.newCall(request)
            object : Call by delegate {
                override fun cancel() {
                    delegate.cancel()
                    cancelled.countDown()
                }
            }
        }
        val job = launch(Dispatchers.IO) { ICloudModuleDownload.fetch(asset, partial, factory) {} }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        job.cancel()
        assertTrue(cancelled.await(1, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals("abc", partial.readText())
    }
}
