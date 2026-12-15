// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Wow-CaiCai/Coda 575e364, Features/Pages/DisclaimerView.swift.
package org.feoearth.coda

internal object Disclaimer {
    // Increase when the terms change in substance so existing users see the revised text.
    const val VERSION = 5
    const val ACCEPTED_VERSION_KEY = "disclaimer.acceptedVersion"

    data class Clause(val title: String, val body: String)

    const val TITLE = "免责声明"
    const val SUMMARY = "使用 Coda 前请阅读以下条款，点按“同意并继续”即表示接受。"

    val clauses = listOf(
        Clause("软件性质", "Coda 是开源的第三方音乐播放器，本身不提供音乐内容。"),
        Clause("插件与音源",
            "请只使用可信的第三方插件和音源脚本。它们会联网，插件还可能使用你的账号信息，由此导致的账号受限等风险由你承担。" +
                "经你单独授权，第三方签名服务可能收到账号 Cookie。HTTP 明文请求可能被监听或篡改。"),
        Clause("版权与用途", "内容版权归原权利人所有，仅供个人学习交流。请勿传播或商用，请支持正版。"),
        Clause("隐私",
            "开发者不会自动收集你的数据。第三方服务会按你使用的功能处理必要数据。登录凭证在本机加密保存。" +
                "账号同步默认关闭，单独确认开启后，音乐平台登录凭证会以明文写入所选文件夹。\n" +
                "Coda 通过非官方接口接入 iCloud Drive。首次使用时，经你确认后按需下载原生模块，签名验证通过后才会加载。"),
        Clause("免责", "本软件按“现状”提供。在法律允许的范围内，开发者不对使用造成的损失负责。本项目以 AGPL v3.0 发布。"),
        Clause("其他", "如有侵权，请通过 GitHub Issues 联系开发者。条款更新后需重新确认。"),
    )
}
