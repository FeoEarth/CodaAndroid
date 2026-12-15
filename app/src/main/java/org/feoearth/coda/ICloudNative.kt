// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Build
import androidx.annotation.Keep
import org.json.JSONObject
import java.io.IOException

internal class ICloudException(val kind: String, message: String) : IOException(message)

internal fun iCloudFailure(kind: String): Nothing {
    val message = when (kind) {
        "two_factor" -> "请输入受信任设备上的验证码"
        "auth" -> "Apple 账户验证失败，请检查登录信息或验证码"
        "expired" -> "iCloud 登录已失效，请断开后重新登录"
        "adp" -> "请在 Apple 受信任设备上批准 iCloud 网页访问后重试"
        "conflict" -> "iCloud 文件已变更，请重试"
        "network" -> "无法连接 iCloud，请检查网络后重试"
        "missing" -> "iCloud 文件或文件夹不存在"
        "limits" -> "已达到 iCloud 服务限制，请稍后重试"
        "unsupported" -> "此设备不支持 iCloud 连接"
        "storage" -> "无法安全保存 iCloud 登录，请检查设备存储空间和锁屏设置"
        "changed" -> "iCloud 连接已变更，请重新选择文件夹"
        "connected" -> "请先断开当前 iCloud 连接"
        "module_missing" -> "请在跨设备接续中下载 iCloud Drive 模块"
        "module_invalid" -> "iCloud Drive 模块校验失败，请重新下载"
        "module_restart" -> "请重启 Coda 以完成模块变更"
        "module_load" -> "无法加载 iCloud Drive 模块，请检查系统兼容性或重新下载"
        "server" -> "iCloud 服务暂时无法使用，请稍后重试"
        else -> iCloudFailure("server")
    }
    throw ICloudException(kind, message)
}

@Keep
internal object ICloudNative {
    private external fun exchange(data: ByteArray): ByteArray
    external fun interfaceVersion(): Int

    /** No native module is touched on older Android versions, including on logout. */
    fun call(context: Context, request: JSONObject): JSONObject {
        if (Build.VERSION.SDK_INT < 28) iCloudFailure("unsupported")
        if (!ICloudModule.ready && request.opt("op") == "logout") return JSONObject().put("ok", true)
        ICloudModule.load(context)
        val response = try {
            val input = request.toString().toByteArray(Charsets.UTF_8)
            val output = try { exchange(input) } finally { input.fill(0) }
            try {
                JSONObject(String(output, Charsets.UTF_8))
            } finally {
                output.fill(0)
            }
        } catch (_: LinkageError) {
            iCloudFailure("unsupported")
        } catch (_: IOException) {
            iCloudFailure("network")
        } catch (_: Exception) {
            // Parser and loader exception messages may contain untrusted values.
            iCloudFailure("server")
        }
        if (response.opt("ok") != true) iCloudFailure(response.optString("error"))
        return response
    }
}
