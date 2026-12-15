package org.feoearth.coda

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val androidRepository = "https://github.com/FeoEarth/CodaAndroid"

internal data class AndroidRelease(val tag: String) {
    val url: String get() = "$androidRepository/releases/tag/$tag"
}

internal sealed interface UpdateCheck {
    data object Idle : UpdateCheck
    data object Checking : UpdateCheck
    data object UpToDate : UpdateCheck
    data object Failed : UpdateCheck
    data class Available(val release: AndroidRelease) : UpdateCheck
}

private data class ReleaseVersion(val major: Int, val minor: Int, val patch: Int, val beta: Int?) : Comparable<ReleaseVersion> {
    override fun compareTo(other: ReleaseVersion): Int =
        compareValuesBy(this, other, ReleaseVersion::major, ReleaseVersion::minor, ReleaseVersion::patch, { it.beta == null }, ReleaseVersion::beta)

    companion object {
        private val pattern = Regex("""v?(\d+)\.(\d+)\.(\d+)(?:-beta\.(\d+))?""")

        fun parse(tag: String): ReleaseVersion? {
            val match = pattern.matchEntire(tag) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val beta = match.groups[4]?.let { it.value.toIntOrNull() ?: return null }
            return ReleaseVersion(major, minor, patch, beta)
        }
    }
}

internal object AndroidReleases {
    private val client by lazy { SharedHttp.base.newBuilder().callTimeout(12, TimeUnit.SECONDS).followRedirects(false).build() }

    fun check(currentVersion: String): AndroidRelease? {
        val request = Request.Builder().url("https://api.github.com/repos/FeoEarth/CodaAndroid/releases?per_page=20")
            .header("Accept", "application/vnd.github+json")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("GitHub releases returned ${response.code}")
            val body = response.body ?: throw IOException("GitHub releases returned no data")
            newerRelease(body.string(), currentVersion)
        }
    }

    fun newerRelease(feed: String, currentVersion: String): AndroidRelease? {
        val current = ReleaseVersion.parse(currentVersion) ?: throw IOException("Invalid installed version")
        val releases = JSONArray(feed)
        var newest = current
        var result: AndroidRelease? = null
        for (index in 0 until releases.length()) {
            val release = releases.optJSONObject(index) ?: continue
            if (release.optBoolean("draft")) continue
            val tag = release.optString("tag_name")
            val version = ReleaseVersion.parse(tag) ?: continue
            if (version <= newest) continue
            val assets = release.optJSONArray("assets") ?: continue
            val hasApk = (0 until assets.length()).any { asset ->
                assets.optJSONObject(asset)?.optString("name")?.endsWith(".apk", ignoreCase = true) == true
            }
            if (hasApk) {
                newest = version
                result = AndroidRelease(tag)
            }
        }
        return result
    }
}
