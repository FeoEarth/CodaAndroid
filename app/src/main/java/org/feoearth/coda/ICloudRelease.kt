// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.IOException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

internal data class ICloudAsset(
    val abi: String, val file: String, val compressedSize: Long, val size: Long,
    val compressedSha256: String, val sha256: String,
)

internal class ModuleIntegrityFailure : IOException("iCloud module integrity check failed")

internal fun verifyModule(condition: Boolean) {
    if (!condition) throw ModuleIntegrityFailure()
}

/** The app pins one immutable, signed release. No remote configuration can change the module. */
internal object ICloudRelease {
    const val VERSION = "1.0.0"
    const val TAG = "icloud-drive-v$VERSION"
    const val JNI = 1
    const val MIN_API = 28
    // v1.0.0 is an existing signed pin; renaming its download host must not change its signed identity.
    private val manifestRepository = if (VERSION == "1.0.0") "FeoEarth/CodaAndroid_Release"
        else "FeoEarth/CodaAndroid"
    private val abis = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
    private val digest = Regex("[0-9a-f]{64}")

    fun current(context: Context): ICloudAsset {
        if (Build.VERSION.SDK_INT < MIN_API) iCloudFailure("unsupported")
        val abi = ICloudElf.processAbi() ?: iCloudFailure("unsupported")
        fun bytes(name: String) = context.assets.open("icloud/$name").use { it.readBytes() }
        return authenticate(bytes("manifest.json"), bytes("manifest.sig"), bytes("signing.pem"),
            abi, Build.VERSION.SDK_INT)
    }

    internal fun authenticate(
        data: ByteArray, signature: ByteArray, pem: ByteArray, abi: String, api: Int,
    ): ICloudAsset = try {
        verifyModule(api >= MIN_API && abi in abis && signature.size == 384 && data.size in 1..16384)
        val der = Base64.getMimeDecoder().decode(pem.decodeToString()
            .substringAfter("-----BEGIN PUBLIC KEY-----").substringBefore("-----END PUBLIC KEY-----"))
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
        verifyModule(Signature.getInstance("SHA256withRSA").run {
            initVerify(key)
            update(data)
            verify(signature)
        })
        val json = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
        verifyModule(json.getInt("schema") == 1 && json.getString("module") == "icloud-drive" &&
            json.getString("version") == VERSION && json.getString("tag") == TAG &&
            json.getString("repository") == manifestRepository &&
            json.getInt("minApi") == MIN_API && json.getInt("hostInterface") == JNI &&
            json.getString("compression") == "gzip")
        val list = json.getJSONArray("assets")
        verifyModule(list.length() == abis.size)
        val assets = (0 until list.length()).associate { index ->
            val item = list.getJSONObject(index)
            val arch = item.getString("abi")
            val asset = ICloudAsset(arch, item.getString("file"), item.getLong("compressedSize"),
                item.getLong("size"), item.getString("compressedSha256"), item.getString("sha256"))
            verifyModule(arch in abis && asset.file == "coda-icloud-$VERSION-$arch.so.gz" &&
                asset.size in 64..12_000_000 && asset.compressedSize in 1..4_000_000 &&
                asset.sha256.matches(digest) && asset.compressedSha256.matches(digest))
            arch to asset
        }
        verifyModule(assets.keys == abis)
        assets.getValue(abi)
    } catch (_: Exception) {
        throw ModuleIntegrityFailure()
    }
}
