// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class AndroidReleasesTest {
    private val signer = "f510132ab79ec245388e28f0011970db3eb89ea1cc2681efb524483b15833049"
    private fun release(tag: String = "v0.1.7", code: String = "14") =
        """{"tag_name":"$tag","draft":false,"prerelease":false,"html_url":"https://example.org/",
           "assets":[{"name":"SHA256SUMS"},{"name":"Coda-Android-$tag-$code.apk","size":1234,"state":"uploaded"}]}"""

    private fun check(feed: String, installed: Int = 12) =
        AndroidReleases.check("app.coda.android", signer, installed) { feed }

    @Test fun sameDisplayVersionAndOutOfOrderReleasesUseBuildNumber() {
        val feed = """[${release("v0.2.0", "9")},${release()},${release("v1.0.0", "13")}]"""
        val available = check(feed) as UpdateCheck.Available
        assertEquals(AndroidRelease("v0.1.7", 14), available.release)
        assertEquals("https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.7", available.release.url)
        assertEquals(UpdateCheck.UpToDate, check(feed, 14))
        assertEquals(UpdateCheck.UpToDate, check(feed, 15))
        assertEquals(UpdateCheck.Failed, check(feed, 0))
    }

    @Test fun fourSegmentPatchReleasesAreRecognizedAndPreReleasesRemainExcluded() {
        val feed = listOf(
            release("v0.1.7", "14"),
            release("v0.1.7.1", "15"),
            release("v0.1.7.1-beta.1", "20"),
            release("v0.1.7.1-dev", "21"),
            release("v0.1.7.1.2", "22"),
        ).joinToString(",", "[", "]")
        val available = check(feed, 14) as UpdateCheck.Available
        assertEquals(AndroidRelease("v0.1.7.1", 15), available.release)
        assertEquals("https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.7.1", available.release.url)
        assertEquals(UpdateCheck.UpToDate, check(feed, 15))
        assertEquals(UpdateCheck.UpToDate, check(feed, 17))
        val mismatchedApk = release("v0.1.7.1", "15").replace("Android-v0.1.7.1", "Android-v0.1.7")
        assertEquals(UpdateCheck.Failed, check("[$mismatchedApk]", 14))
    }

    @Test fun excludesOtherChannelsModulesAndUnrelatedFiles() {
        val newer = release("v0.1.8", "15")
        val feed = listOf(
            release(), newer.replace("\"draft\":false", "\"draft\":true"),
            newer.replace("\"prerelease\":false", "\"prerelease\":true"),
            release("v0.1.8-beta.1", "20"), release("v0.1.8-dev", "21"),
            release("icloud-drive-v1.0.0", "99"), release("v1.0.0/../../x", "99"),
            newer.replace("Coda-Android-", "Other-"), newer.replace(".apk", ".apk.sha256"),
        ).joinToString(",", "[", "]")
        assertEquals(UpdateCheck.UpToDate, check(feed, 14))
    }

    @Test fun otherPackagesAndSignaturesNeverMakeARequest() {
        for ((id, fingerprint) in listOf("app.example.player" to signer, "app.coda.android" to null,
            "app.coda.android" to "0".repeat(64))) {
            assertEquals(UpdateCheck.Disabled, AndroidReleases.check(id, fingerprint, 1) { error("Unexpected call") })
        }
    }

    @Test fun missingAmbiguousOrCorruptDataIsNotReportedAsCurrent() {
        val valid = release()
        for (invalid in listOf("", "[]", "{}", "not json", "[null]", "[{}]",
            "[${release(code = "0")}]", "[${release(code = "9999999999")}]",
            "[${valid.replace("14.apk", "abc.apk")}]", "[${valid.replace("uploaded", "starter")}]",
            "[${valid.replace("1234", "0")}]", "[${valid.replace("Android-v0.1.7", "Android-v0.1.8")}]",
            "[${valid.replace("false", "\"false\"")}]", "[${valid.replace("SHA256SUMS", "Coda-Android-v0.1.7-15.apk")}]",
            """[{"tag_name":"v1.0.0","draft":false,"prerelease":false,"assets":[]}]""")) {
            assertEquals(invalid, UpdateCheck.Failed, check(invalid))
        }
    }

    @Test fun networkFailuresRateLimitsAndLargeResponsesRemainRetryable() {
        assertEquals(UpdateCheck.Failed, AndroidReleases.check("app.coda.android", signer, 12) { throw IOException() })
        for (status in listOf(200, 302, 403, 429, 500)) {
            val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
                val request = chain.request()
                assertEquals("https://api.github.com/repos/FeoEarth/CodaAndroid/releases?per_page=30", request.url.toString())
                assertNull(request.header("Authorization"))
                val body = if (status == 200) " ".repeat(2 * 1024 * 1024) else ""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("test")
                    .body((body + "[${release()}]").toResponseBody()).build()
            }.build()
            assertEquals(UpdateCheck.Failed, AndroidReleases.check("app.coda.android", signer, 12) {
                AndroidReleases.fetch(client)
            })
        }
    }

    @Test fun automaticChecksExpireAtOneDayAndRecoverFromClockRollback() {
        val day = 86_400_000L
        assertTrue(AppUpdates.shouldCheck(0, 10))
        assertFalse(AppUpdates.shouldCheck(10, 10 + day - 1))
        assertTrue(AppUpdates.shouldCheck(10, 10 + day))
        assertTrue(AppUpdates.shouldCheck(10, 9))
    }
}
