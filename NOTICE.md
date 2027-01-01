# Coda Android 版权与第三方声明

Copyright © 2026 FeoEarth 及 Coda Android 贡献者。Android 版按 [GNU Affero General Public License v3.0 或更高版本](LICENSE) 分发。各文件的 SPDX 标识、第三方许可和原作者的版权声明继续适用。软件按现状提供，无适销性或特定用途适用性保证。

## 来源与修改

- Android 版是 [Wow-CaiCai/Coda](https://github.com/Wow-CaiCai/Coda) 的非官方移植，保留 Wow-CaiCai 及贡献者的版权。最初基于 [v0.1.4](https://github.com/Wow-CaiCai/Coda/tree/6bcc56c13a02091a90ef7bd1dc4d9104855700cd)，后续参照 [v0.1.7](https://github.com/Wow-CaiCai/Coda/tree/1e8deb626ff2b2d270bd967a2a9e1c8f674b8c4c) 的播放、歌词、交互和插件设计。上游的 [missuo/Kumone](https://github.com/missuo/kumone) 保留 [LGPL v3 声明](ThirdPartyNotices/Kumone-LGPL-3.0.txt)及 [Beans-Music 的 MIT 声明](ThirdPartyNotices/Beans-Music.md)。
- 2026 年，FeoEarth 及贡献者使用 Kotlin、Jetpack Compose、Media3 与 JNI 实现 Android 界面、音频播放、平台插件隔离、系统媒体服务和车载适配。2026 年 12 月的修改包括录音匹配、歌单分页、登录验证、快捷方式、按签名和构建号检查更新、平板与折叠屏布局以及跨平台歌词匹配的权限管理。跨平台匹配参照 [Coda Windows 0.1.3](https://github.com/FeoEarth/CodaWindows)（FeoEarth 及贡献者，AGPL-3.0-or-later）。
- 歌词同步、声部、逐字时间及 AutoMix 算法含 youshen2 和 [MeloX 贡献者的改编代码](ThirdPartyNotices/MeloX.md)，相关文件保留 [GPL-3.0-only](ThirdPartyNotices/MeloX-LICENSE)。GPLv3 与 AGPLv3 第 13 条允许组合，两部分各自的条款继续适用。
- KRC 歌词解码经 Coda 改编自 WXRIW 及贡献者的 [Lyricify Lyrics Helper](ThirdPartyNotices/Lyricify-Lyrics-Helper.md)（[Apache-2.0](ThirdPartyNotices/Lyricify-Lyrics-Helper-LICENSE)）。LRCX 时间还原参考 [Bodian](ThirdPartyNotices/Bodian.md)。汽水音频处理沿用 [libresoda 与 music-lib 的声明](ThirdPartyNotices/libresoda-NOTICE.md)和 [AGPL 许可](ThirdPartyNotices/libresoda-AGPL-3.0.txt)，详见[来源与变更](ThirdPartyNotices/Qishui-API.md)。

## 随 APK 分发的组件、模型与素材

| 内容 | 作者、来源与许可 |
| --- | --- |
| JavaScript 运行时与 JNI | Fabrice Bellard、Charlie Gordon 的 [QuickJS](ThirdPartyNotices/QuickJS.md)（[MIT](app/src/main/resources/META-INF/Coda/QuickJS-LICENSE.txt)）与 HarlonWang 及贡献者的 [quickjs-wrapper](third_party/quickjs-wrapper/LICENSE)（Apache-2.0）。Android 版调整了 JNI、脚本加载和宿主桥接。 |
| 节拍模型 | Mojtaba Heydari 的 [BeatNet 通用模型 1](ThirdPartyNotices/BeatNet.md)（[CC BY 4.0](ThirdPartyNotices/BeatNet-LICENSE)）。沿用 MeloX 的 FP16 转换，在 Android 上重排张量并使用 C++ 推理，保留权重数值。 |
| 词典与字体 | BYVoid 及贡献者的 [OpenCC 1.1.9 词典](ThirdPartyNotices/OpenCC.md)（Apache-2.0）。听歌报告使用 Nunito Project Authors 的 [Nunito Black 数字子集](app/src/main/res/font/report_digits.ttf)（[OFL-1.1](app/src/main/assets/licenses/Nunito-OFL.txt)）。 |
| 界面素材 | 应用图标和平台图形沿用 Coda 的设计。部分图标来自 [Lucide](ThirdPartyNotices/Lucide.md)（[ISC](app/src/main/resources/META-INF/Coda/Lucide-LICENSE.txt)）。听歌模式图标来自 [Coda 与 SodaM](ThirdPartyNotices/Qishui-API.md)，保留 [SodaM 声明](ThirdPartyNotices/SodaM-NOTICE.md)及素材原有权利。 |
| Android 与网络依赖 | Kotlin、AndroidX、Compose、Media3、[Haze](ThirdPartyNotices/Haze.md)、[Backdrop](ThirdPartyNotices/Backdrop.md)、Coil、OkHttp、Okio、[ZXing](ThirdPartyNotices/ZXing-NOTICE) 和 [HttpCore](ThirdPartyNotices/HttpCore-NOTICE) 等采用 [Apache-2.0](ThirdPartyNotices/HttpCore-LICENSE)。OkHttp 的 [Public Suffix List 数据](ThirdPartyNotices/PublicSuffixList-NOTICE)采用 [MPL-2.0](ThirdPartyNotices/MPL-2.0.txt)，[原始数据](https://publicsuffix.org/list/public_suffix_list.dat)公开提供。插件验签使用 [Bouncy Castle](ThirdPartyNotices/BouncyCastle-LICENSE)。 |
| 旧版 Android 兼容 | [desugar_jdk_libs](https://github.com/google/desugar_jdk_libs)、[android-retrofuture](https://github.com/retrostreams/android-retrofuture) 和 [android-retrostreams](https://github.com/retrostreams/android-retrostreams) 采用 [GPL-2.0 加 Classpath 例外](ThirdPartyNotices/OpenJDK-GPL-2.0-Classpath.txt)。后两者中标注的 JSR-166 代码采用 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/)。 |

## 独立模块与联网内容

[iCloud Drive 模块](icloud/README.md)独立下载，接口代码改编自 Nick Craig-Wood 及贡献者的 rclone（[MIT](icloud/LICENSE)）。应用内保留 [rclone](app/src/main/assets/licenses/rclone-MIT.txt) 与 [Go 运行时](app/src/main/assets/licenses/Go-BSD.txt)声明。用户自行安装的插件和音源脚本、联网获取的 [AMLL TTML 歌词数据](ThirdPartyNotices/AMLL-TTML-DB.md)各自适用相应条款。软件许可不授予音乐、歌词、封面或商标的额外权利。

## 源码、许可与再分发

每个正式 APK 在[同一发布页](https://github.com/FeoEarth/CodaAndroid/releases)提供对应的完整源码 ZIP、构建脚本和校验和。请按版本与构建号选择源码。APK 的 `assets/legal/` 包含本声明、主许可证和[第三方声明目录](ThirdPartyNotices/README.md)，补充许可位于 `assets/licenses/` 与 [META-INF/Coda](app/src/main/resources/META-INF/Coda)。再分发时请保留适用的版权、来源、许可及变更声明，并依相应条款提供所分发版本的完整对应源码。
