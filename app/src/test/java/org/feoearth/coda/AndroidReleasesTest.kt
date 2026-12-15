package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AndroidReleasesTest {
    @Test
    fun comparesVersionsNumericallyAndIncludesPublishedPrereleasesWithApks() {
        val feed = """
            [
              {"tag_name":"v0.1.9","assets":[{"name":"Coda.apk"}]},
              {"tag_name":"v0.1.10","prerelease":true,"assets":[{"name":"Coda.apk"}]},
              {"tag_name":"v0.2.0","assets":[{"name":"Coda.ipa"}]},
              {"tag_name":"v1.0.0","draft":true,"assets":[{"name":"Coda.apk"}]}
            ]
        """.trimIndent()

        assertEquals(AndroidRelease("v0.1.10"), AndroidReleases.newerRelease(feed, "0.1.9"))
    }

    @Test fun betaBuildsCanUpgradeToTheNextBetaAndStableRelease() {
        val beta = """[{"tag_name":"v0.1.7-beta.10","assets":[{"name":"Coda.apk"}]}]"""
        val release = """[{"tag_name":"0.1.7","assets":[{"name":"Coda.apk"}]}]"""
        assertEquals(AndroidRelease("v0.1.7-beta.10"), AndroidReleases.newerRelease(beta, "0.1.7-beta.2"))
        assertEquals(AndroidRelease("0.1.7"), AndroidReleases.newerRelease(release, "0.1.7-beta.10"))
        assertNull(AndroidReleases.newerRelease(beta, "0.1.7"))
    }

    @Test
    fun ignoresTheInstalledVersionAndOlderReleases() {
        val feed = """
            [
              {"tag_name":"v0.1.0","assets":[{"name":"Coda.apk"}]},
              {"tag_name":"v0.1.1","assets":[{"name":"Coda.apk"}]}
            ]
        """.trimIndent()

        assertNull(AndroidReleases.newerRelease(feed, "0.1.1"))
    }
}
