// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val project = "FeoEarth/CodaAndroid"
internal const val androidRepository = "https://github.com/$project"

internal data class AndroidRelease(val tag: String, val versionCode: Int) {
    val url: String get() = "$androidRepository/releases/tag/$tag"
    val label: String get() = "$tag ($versionCode)"
}

internal sealed interface UpdateCheck {
    data object Disabled : UpdateCheck
    data object Idle : UpdateCheck
    data object Checking : UpdateCheck
    data object UpToDate : UpdateCheck
    data object Failed : UpdateCheck
    data class Available(val release: AndroidRelease) : UpdateCheck
}

internal object AndroidReleases {
    const val packageId = "app.coda.android"
    private const val signingSha256 = "f510132ab79ec245388e28f0011970db3eb89ea1cc2681efb524483b15833049"
    private const val maxBytes = 2L * 1024 * 1024
    private val stableTag = Regex("""v[0-9]+\.[0-9]+\.[0-9]+(?:\.[0-9]+)?""")
    private val apk = Regex("""Coda-Android-(v[0-9]+\.[0-9]+\.[0-9]+(?:\.[0-9]+)?)-([1-9][0-9]{0,9})\.apk""")
    private val client by lazy {
        SharedHttp.base.newBuilder().callTimeout(12, TimeUnit.SECONDS).followRedirects(false).build()
    }

    @Suppress("DEPRECATION")
    private fun currentSigner(context: Context): String? {
        val manager = context.packageManager
        val signers = if (Build.VERSION.SDK_INT >= 28) {
            manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners
        } else {
            manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
        }
        return signers?.singleOrNull()?.let { Hashing.sha256Hex(it.toByteArray()) }
    }

    fun check(context: Context): UpdateCheck {
        if (context.packageName != packageId || BuildConfig.DEBUG) return UpdateCheck.Disabled
        return check(context.packageName, currentSigner(context), BuildConfig.VERSION_CODE) { fetch(client) }
    }

    internal fun check(packageName: String, signer: String?, installed: Int, fetchFeed: () -> String): UpdateCheck {
        if (packageName != packageId || signer != signingSha256) return UpdateCheck.Disabled
        if (installed <= 0) return UpdateCheck.Failed
        return try {
            val latest = latestRelease(fetchFeed())
            if (latest.versionCode > installed) UpdateCheck.Available(latest) else UpdateCheck.UpToDate
        } catch (_: IOException) {
            UpdateCheck.Failed
        } catch (_: JSONException) {
            UpdateCheck.Failed
        }
    }

    internal fun fetch(client: OkHttpClient): String {
        val request = Request.Builder().url("https://api.github.com/repos/$project/releases?per_page=30")
            .header("Accept", "application/vnd.github+json")
            .build()
        return client.newCall(request).execute().use { response ->
            if (response.code != 200) throw IOException("GitHub releases returned ${response.code}")
            val body = response.body ?: throw IOException("Missing release data")
            if (body.contentLength() > maxBytes || body.source().request(maxBytes + 1)) {
                throw IOException("Release data too large")
            }
            body.string()
        }
    }

    // Only the tag and the matching universal APK name participate in discovery.
    // A release body, a download URL or a release marked "latest" is not a version authority.
    private fun latestRelease(feed: String): AndroidRelease {
        val releases = JSONArray(feed)
        var latest: AndroidRelease? = null
        for (index in 0 until releases.length()) {
            val release = releases.getJSONObject(index)
            if (release.opt("draft") == true || release.opt("prerelease") == true) continue
            val tag = release.getString("tag_name")
            if (!stableTag.matches(tag)) continue
            if (release.opt("draft") != false || release.opt("prerelease") != false) {
                throw IOException("Missing release flags")
            }
            val assets = release.getJSONArray("assets")
            var candidate: AndroidRelease? = null
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val name = asset.getString("name")
                if (!name.startsWith("Coda-Android-") || !name.endsWith(".apk")) continue
                val match = apk.matchEntire(name) ?: throw IOException("Invalid APK name")
                val code = match.groupValues[2].toIntOrNull() ?: throw IOException("Invalid version code")
                if (match.groupValues[1] != tag || candidate != null || asset.opt("state") != "uploaded" ||
                    (asset.opt("size") as? Number)?.toLong()?.let { it > 0 } != true) {
                    throw IOException("Invalid release asset")
                }
                candidate = AndroidRelease(tag, code)
            }
            if (candidate != null && candidate.versionCode > (latest?.versionCode ?: 0)) latest = candidate
        }
        return latest ?: throw IOException("No eligible application release")
    }
}
