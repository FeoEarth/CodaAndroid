# 第三方组件与许可

[返回项目首页](../README.md) · [版权与许可总览](../NOTICE.md) · [Android 构建依赖](../app/build.gradle.kts) · [原生构建配置](../app/src/main/cpp/CMakeLists.txt)

本页按用途列出主要依赖、改编代码和数据来源。具体版本以相应标签下的构建配置和随附声明为准。各项目保留各自的版权与许可。

## 派生来源

Android 版移植自 [Wow-CaiCai/Coda](https://github.com/Wow-CaiCai/Coda)，采用 [AGPL-3.0-or-later](../LICENSE)。插件接口参照 [Coda v1 SDK](PluginHost.md)。各文件的改编来源见源码头部与下列说明。

## Android 应用依赖

| 组件 | 用途 | 许可 |
| --- | --- | --- |
| [Kotlin](https://github.com/JetBrains/kotlin) | 语言和标准库 | Apache-2.0 |
| [AndroidX](https://github.com/androidx/androidx) | Activity、Lifecycle、Window、Car App、ProfileInstaller、WorkManager、DocumentFile、WebKit、Browser | Apache-2.0 |
| [Jetpack Compose](https://developer.android.com/compose) | 界面、Material 3 和图标 | Apache-2.0 |
| [Media3](https://github.com/androidx/media) | ExoPlayer、媒体会话、OkHttp 数据源 | Apache-2.0 |
| [Haze](Haze.md) 和 [Backdrop](Backdrop.md) | 背景模糊和玻璃效果 | Apache-2.0 |
| [Coil](https://github.com/coil-kt/coil) | 图片加载与缓存 | Apache-2.0 |
| [OkHttp 与 OkHttp TLS](https://github.com/square/okhttp) | 网络请求与电视 HTTPS 证书 | Apache-2.0 |
| [desugar_jdk_libs](https://github.com/google/desugar_jdk_libs)、[android-retrofuture](https://github.com/retrostreams/android-retrofuture) 与 [android-retrostreams](https://github.com/retrostreams/android-retrostreams) | 旧版 Android 的 Java API 兼容 | [GPL-2.0 加 Classpath 例外](OpenJDK-GPL-2.0-Classpath.txt)，部分 JSR-166 代码采用 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) |
| [Apache HttpCore 5](HttpCore-NOTICE) | 已授权音源连接的 HTTP 报文处理 | [Apache-2.0](HttpCore-LICENSE) |
| [ZXing](https://github.com/zxing/zxing) | 二维码 | Apache-2.0，[NOTICE](ZXing-NOTICE) |
| [Public Suffix List](PublicSuffixList-NOTICE) | OkHttp 域名后缀数据 | [MPL-2.0](MPL-2.0.txt) |
| [Nunito](https://github.com/googlefonts/nunito) | 听歌报告数字字体子集 | [OFL-1.1](../app/src/main/assets/licenses/Nunito-OFL.txt) |
| [Bouncy Castle](PluginHost.md) | 插件签名验证 | [Bouncy Castle License](BouncyCastle-LICENSE) |

## 集成或改编的代码、模型与素材

| 项目 | 用途 | 许可 |
| --- | --- | --- |
| [QuickJS](QuickJS.md) 和 [quickjs-wrapper](../third_party/quickjs-wrapper/LICENSE) | 插件与 LX 脚本的 JavaScript 运行时和 JNI 接口 | MIT、Apache-2.0 |
| [BeatNet](BeatNet.md) | AutoMix 节拍与重拍模型，作者 Mojtaba Heydari | [CC BY 4.0](BeatNet-LICENSE) |
| [MeloX](MeloX.md) | 歌词同步、逐字高亮与 AutoMix 相关实现 | [GPL-3.0-only](MeloX-LICENSE) |
| [Lyricify Lyrics Helper](Lyricify-Lyrics-Helper.md) | [KRC 歌词解码](../app/src/main/java/org/feoearth/coda/KugouLyrics.kt) | [Apache-2.0](Lyricify-Lyrics-Helper-LICENSE) |
| [bodian-music-api / folia-major](Bodian.md) | [LRCX 逐字时间还原](../app/src/main/java/org/feoearth/coda/TimedLyricFormats.kt)的上游参考 | AGPL-3.0 |
| [libresoda / music-lib](Qishui-API.md) | [汽水音频解码](../app/src/main/java/org/feoearth/coda/QishuiAudio.kt) | [AGPL-3.0-or-later](libresoda-AGPL-3.0.txt) |
| [OpenCC](OpenCC.md) | 歌词搜索和录音匹配使用的繁简转换词典 | Apache-2.0 |
| [Lucide](Lucide.md) | 部分界面图标 | ISC |
| [AndroidX MediaRouter](AndroidXMediaRouter.md) | 系统音频输出切换的实现参考 | Apache-2.0 |

部分组件的许可原文也随应用资源分发，见 [META-INF/Coda](../app/src/main/resources/META-INF/Coda)。

## 按需获取的模块与数据

- [iCloud Drive 模块](../icloud/README.md) 经用户确认后独立下载。相关接口代码改编自 rclone，见 [MIT 许可](../icloud/LICENSE)。
- [AMLL TTML 歌词库](AMLL-TTML-DB.md) 的索引和匹配歌词在使用时联网获取，数据集采用 CC0-1.0。
- 音乐平台插件和 LX 音源脚本由用户自行选择和安装。请核对各自的发布者、授权要求和许可。参见[插件说明](../docs/plugin-android.md)与[脚本隔离说明](../quickjs/README.md)。

## 测试依赖

[JUnit 4](https://github.com/junit-team/junit4)（EPL-1.0）、[Robolectric](https://github.com/robolectric/robolectric)（MIT）、AndroidX Media、[AndroidX Test Runner](https://github.com/android/android-test) 和 android-json 用于测试。具体配置见 [Gradle 测试依赖](../app/build.gradle.kts)。

## 协议参考

[SodaM](../docs/plugin-services.md) 用于核对第三方签名服务的请求格式与授权范围。平台登录、曲库和播放请求由用户安装的插件提供。旧版平台接口的说明文件仅供追溯来源，未列入当前组件表。
