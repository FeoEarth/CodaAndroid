# Coda for Android

[Coda](https://github.com/Wow-CaiCai/Coda) 的非官方 Android 移植版。你可以直接播放本地音乐，也可以通过插件接入在线音乐平台，在同一个音乐库中管理歌曲、歌单和播放队列。

**Android 8.0+** · **源码版本 0.1.7** · Kotlin / Jetpack Compose / Media3 · [AGPL-3.0](LICENSE)

[下载 APK](https://github.com/FeoEarth/CodaAndroid/releases/latest) · [更新记录](https://github.com/FeoEarth/CodaAndroid/releases) · [问题反馈](https://github.com/FeoEarth/CodaAndroid/issues) · [隐私说明](PRIVACY.md)

[快速上手](#快速上手) · [功能一览](#功能一览) · [常见问题](#常见问题) · [从源码构建](#从源码构建)

## 下载

从 [Releases](https://github.com/FeoEarth/CodaAndroid/releases) 下载 APK 安装。

- 最低系统版本：Android 8.0（API 26）
- 推荐系统版本：Android 13.0（API 33）及以上
- 支持架构：arm64-v8a、armeabi-v7a、x86、x86_64

功能说明以 main 分支为准，已发布版本请参阅对应的更新记录。各音乐平台的功能、音质及下载能力取决于平台、账号权限和实际服务状态。

旧版 Android 使用兼容的玻璃效果。Liquid Glass 和动态背景均可在设置中调整或关闭。AutoMix 和 Android Auto 仍为实验性功能，部分场景尚待真机验证。蓝牙歌词默认关闭，实际显示效果取决于接收设备。

## 快速上手

**只听本地音乐**　打开「音乐库 → 导入」，选择音频文件或文件夹并授予读取权限。扫描完成后，可按歌曲、专辑、歌手或文件夹浏览，无需安装插件或登录账号。详见[本地音乐](LOCAL_MUSIC.md)。

**连接在线平台**　APK 不附带平台插件。请只安装来自可信发布者的插件。

1. 打开「设置 → 插件」，选择插件文件，或粘贴插件包或订阅目录的 HTTPS 链接。
2. 从订阅目录选中所需插件，点「读取并审核」。核对发布者、服务地址和权限后，安装并启用插件。选择「仅保存插件源」只会订阅目录。
3. 如需访问个人歌单，在「添加平台账号」中选择对应平台，按提示登录。启用平台后，本地音乐和播放队列仍会保留。

如果使用 LX 音源脚本，请在「自定义源管理」中导入，并单独设置[联网权限](docs/plugin-network.md)。

## 功能一览

| 场景 | 可以做什么 |
| --- | --- |
| [整理曲库](LOCAL_MUSIC.md) | 识别 CUE 分轨，导入导出 M3U/M3U8 歌单，编辑标签和封面，管理离线下载与缓存。 |
| 最近播放 | 本机保留最近播放的 500 首不同歌曲，也可以切换到支持播放记录的已登录平台。 |
| 音乐云盘 | 合并搜索已登录平台的云盘，按平台分组播放。上传和删除取决于插件提供的能力。 |
| [选择音源](docs/plugin-android.md) | 跨平台匹配同一录音，比较可用音质，为 Wi-Fi 和移动网络分别设置播放音质。 |
| [查看歌词](docs/lyrics-fusion.md) | 显示逐字歌词、对唱、和声、翻译和罗马音，切换歌词来源或调整时间轴。 |
| [连续播放](AUTOMIX.md) | 用 BeatNet 智能对拍或固定交叉淡化衔接歌曲，也可单独开启响度均衡。 |
| [管理歌单](docs/library-and-transfers.md) | 收藏到本地或平台歌单，预览跨平台匹配结果，迁移歌单并同步新增曲目。 |
| [跨设备接续](docs/cross-device.md) | 通过共享文件夹或 iCloud Drive 接续播放，按设备查看听歌报告。 |
| [车载与系统控制](DEVICE-INTEGRATION.md) | 通过锁屏、通知栏和桌面小组件控制播放，为指定蓝牙车辆设置自动播放和断开暂停。 |

在「设置 → 通用」调整 Liquid Glass、深色模式和动态封面。播放器支持 Cover Flow、悬浮迷你播放器及横屏布局，也适配平板和折叠屏。

## 常见问题

### 为什么只有本地音乐？

未启用平台插件时，音乐库只显示本地内容。请在「设置 → 插件」确认目标插件已启用。如果搜索或推荐提示签名授权失败，请查看[签名与交互登录](docs/plugin-services.md)。授权第三方签名服务访问当前账号后，该服务可能收到会话 Cookie。

### 如何切换音源和音质？

点按播放器的音质按钮可手动选择来源。在「设置 → 播放与音质」中可调整默认策略。

- **自动** 根据已授予的权限和期望音质选择来源。跨平台匹配还需开启相应设置。
- **官方** 使用当前平台插件提供的资源。此名称不代表平台认证。
- **自定义** 使用 LX 脚本或支持外部歌曲的音源插件。

### 遇到闪退或播放异常怎么办？

长按设置齿轮打开[日志与诊断](DIAGNOSTICS.md)。遇到画面异常，可选择「图形安全模式」后重启。若怀疑与插件、音源或 AutoMix 有关，可改用「完整安全模式」排查。

[提交问题](https://github.com/FeoEarth/CodaAndroid/issues)时，请附上应用版本、设备型号、Android 版本、复现步骤和实际表现。分享日志或截图前，请移除账号、Cookie、令牌和私人链接。

## 进阶使用

<details>
<summary>插件升级、账号迁移与登录验证</summary>

收藏、历史、歌单、队列和下载继续沿用原来的来源 ID。账号管理只显示已安装插件自己保存的账号。升级应用会保留插件账号。仅在早期内置客户端登录过的用户，请在可信插件内重新登录。停用保留插件数据，卸载清除该插件的登录和授权，保留音乐库引用和已下载文件。

在「添加平台账号」中横向选择平台。选择扫码后直接显示二维码，若有多种扫码渠道，可在二维码上方切换。选择短信后直接输入手机号并获取验证码。网页登录优先打开浏览器，需要读取指定 Cookie 或完成网页验证时会询问是否使用独立登录页。请核对服务域名，授权完成后返回 Coda 查看账号是否保存。若出现「继续验证」，请保留弹窗，网络恢复后点击该按钮。

可以通过剪贴板在支持 `coda-login` v1 的客户端间迁移登录数据。这些内容包含有效凭证，请勿分享。未启用对应插件时可先安装并核对插件，再重试导入。

</details>

<details>
<summary>歌单迁移与增量同步</summary>

在「设置 → 歌单迁移与同步」选择两个已登录并启用的账号。可用的来源和目标取决于插件提供的歌单读取、搜索和写入能力以及账号授权。涉及外部签名服务时请核对匿名搜索与当前账号的相关授权。

选择歌单、新建私密副本或指定已有歌单，预览曲目匹配后确认迁移。仅唯一且高置信度的录音默认选中，也可手动指定版本或跳过。迁移会分批写入并核实结果，不自动合并同名歌单，不重复添加歌曲，不删除、覆盖或重排目标已有曲目；新建副本适用于需要完整保留来源顺序的情况。

离开页面、限流或授权变化时任务会暂停，可重新选择同一对账号继续或同步新增曲目。每轮自动匹配最多发起 200 次搜索，达到上限后可再次预览。写入结果未知时，请先核对目标歌单及缺失曲目，再重试未确认的操作。

</details>

<details>
<summary>网络、下载与动态封面</summary>

「设置 → 网络」默认使用「自动」，按插件或音源的授权处理 HTTP。选「严格」可暂停明文访问。在[网络权限](docs/plugin-network.md)管理各来源的授权，在「网络诊断」查看连接、失败原因或导出脱敏记录。代理、DNS、Fake-IP 和逐地址规则在「高级设置」。

在「存储与下载」选择跟随播放音质、指定音质或总是最高，并管理可导出音频的保存位置。

在「通用」可选开启「动态封面」和「摇一摇切换横竖屏」。前者只在手机竖屏全屏封面页向 Apple Music 查询匹配的专辑。暂停时画面停留，切到歌词时隐藏。没有可靠结果时继续显示原封面。可在「存储空间」清理封面缓存。两项默认关闭。

</details>

## 从源码构建

安装 JDK 21 和 Android SDK，并在 SDK Manager 中安装以下组件。项目自带 Gradle 8.13 Wrapper，构建 APK 无需安装 Go。

| 组件 | 版本 |
| --- | --- |
| Android SDK Platform | 36 |
| Android SDK Build Tools | 35.0.0 |
| NDK | 27.2.12479018 |
| CMake | 3.22.1 |

### 本地调试

配置好 Android SDK 路径后，在终端执行以下命令。Windows 用户可将 `./gradlew` 换成 `.\gradlew.bat`。

```bash
git clone https://github.com/FeoEarth/CodaAndroid.git
cd CodaAndroid
./gradlew :app:assembleDebug
```

Debug APK 位于 `app/build/outputs/apk/debug/`，使用 Android 本机调试签名。签名不同的安装包无法直接覆盖安装。

### 检查与测试

```bash
./gradlew :app:lintDebug :app:testDebugUnitTest :app:testOptimizedUnitTest
```

### 优化构建

`./gradlew :app:assembleOptimized` 启用代码和资源压缩，使用独立签名。请在本机的 `~/.gradle/gradle.properties` 设置 `coda.optimized.storeFile`、`coda.optimized.storePassword`、`coda.optimized.keyAlias` 和证书指纹 `coda.optimized.sha256`。密钥密码与密钥库密码不同时另设 `coda.optimized.keyPassword`。请勿把凭证提交到仓库。

Android 9 及以上设备首次启用 iCloud Drive 时，可确认下载[独立签名的原生模块](icloud/README.md)。应用会在加载前验证签名。

## 免责声明

1. **软件性质**　Coda 是开源的第三方音乐播放器，本身不提供音乐内容。Android 版与各音乐平台及原版 Coda 的发行方没有隶属或授权合作关系。
2. **插件与音源**　请只使用可信的插件和音源脚本，并自行承担账号受限等风险。第三方签名服务经你单独授权后可能收到账号 Cookie。HTTP 明文请求可能被监听或篡改。
3. **版权与用途**　歌曲、歌词、封面等内容的版权归原权利人所有，仅供个人学习交流。请遵守适用法律和平台条款，支持正版。请勿绕过付费限制，也不要传播相关内容或将其用于商业用途。
4. **隐私**　开发者不会自动收集你的数据。第三方服务按功能需要处理相关数据。账号同步默认关闭，单独确认开启后会将音乐平台登录凭证以明文写入所选文件夹。iCloud Drive 通过非官方接口接入，原生模块经你确认后按需下载，签名验证通过后才会加载。
5. **免责**　本软件按“现状”提供。第三方服务可能变更或停止。在法律允许的范围内，开发者不对使用造成的损失负责。项目以 [GNU AGPL v3.0](LICENSE) 发布。
6. **其他**　如有侵权，请通过 [GitHub Issues](https://github.com/FeoEarth/CodaAndroid/issues) 联系维护者。条款更新后需重新确认。

在应用设置中点按「查看完整免责声明」可重读第 5 版条款。各功能的数据处理、授权范围和撤销方式见[隐私说明](PRIVACY.md)。

## 致谢

感谢 [Wow-CaiCai](https://github.com/Wow-CaiCai) 及 [Coda](https://github.com/Wow-CaiCai/Coda) 的所有贡献者。Android 版最初基于 [Coda v0.1.4](https://github.com/Wow-CaiCai/Coda/tree/6bcc56c13a02091a90ef7bd1dc4d9104855700cd) 移植，由 [FeoEarth](https://github.com/FeoEarth) 自 2026 年起开发和维护，与原项目的官方发行版无关。

## 第三方组件

### Android 依赖

| 项目 | 许可证 |
| --- | --- |
| [Kotlin](https://github.com/JetBrains/kotlin) | Apache-2.0 |
| [AndroidX](https://github.com/androidx/androidx)（Activity、Lifecycle、WorkManager、DocumentFile） | Apache-2.0 |
| [Jetpack Compose / Material 3](https://github.com/androidx/androidx) | Apache-2.0 |
| [Media3 / ExoPlayer](https://github.com/androidx/media) | Apache-2.0 |
| [Haze](https://github.com/chrisbanes/haze) | Apache-2.0 |
| [AndroidLiquidGlass（Backdrop）](https://github.com/Kyant0/AndroidLiquidGlass) | Apache-2.0 |
| [Coil](https://github.com/coil-kt/coil) | Apache-2.0 |
| [OkHttp](https://github.com/square/okhttp) | Apache-2.0 |
| [Apache HttpCore 5](https://hc.apache.org/httpcomponents-core-5.3.x/) | Apache-2.0 |
| [ZXing](https://github.com/zxing/zxing) | Apache-2.0 |
| [QuickJS 2026-06-04](ThirdPartyNotices/QuickJS.md) | MIT |
| [quickjs-wrapper 2.4.0（Coda 修改版）](ThirdPartyNotices/QuickJS.md) | Apache-2.0 |

[LX 脚本隔离与验证说明](quickjs/README.md)记录了运行时预算、故障恢复和回归测试。测试使用 [Robolectric 4.18.1](https://github.com/robolectric/robolectric)（MIT）和 [AndroidX Test Runner 1.7.0](https://github.com/android/android-test)（Apache-2.0），两者均只用于测试。

### 上游代码与协议参考

下列致谢也保留历史版本使用过的协议参考。当前 APK 的平台能力由用户自行安装的插件提供。

以下项目由原版 Coda 或 Android 移植引用、改编或用于协议参考，并非全部作为独立库打包进 APK。

| 项目 | 许可证 |
| --- | --- |
| [Beans-Music](https://github.com/XIaodou0416/Beans-Music) | MIT |
| [Lyricify Lyrics Helper](https://github.com/WXRIW/Lyricify-Lyrics-Helper) | Apache-2.0 |
| [bodian-music-api](https://github.com/Mintcolour/bodian-music-api) / [folia-major](https://github.com/chthollyphile/folia-major) | AGPL-3.0 |
| [bowen_music](https://github.com/ldm0715/bowen_music) | GPL-3.0 |
| [qishui-api](https://github.com/guowenye/qishui-api) | MIT |
| [libresoda](https://github.com/sodahub-org/libresoda) / [SodaM](https://github.com/sodahub-org/sodam)（协议及代码参考） | AGPL-3.0-or-later |

以下组件和参考项目的详细许可见对应版本源码。

| 项目 | 许可证 |
| --- | --- |
| [AMLL TTML 逐字歌词库](ThirdPartyNotices/AMLL-TTML-DB.md) | CC0-1.0 |
| [MeloX](https://github.com/youshen2/MeloX)（歌词同步和 [AutoMix](ThirdPartyNotices/MeloX.md)） | GPL-3.0-only |
| [BeatNet](ThirdPartyNotices/BeatNet.md)（Mojtaba Heydari，节拍与重拍模型） | CC BY 4.0 |
| [Lucide](https://github.com/lucide-icons/lucide)（所用图标） | ISC |
| [NeteaseCloudMusicApiEnhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced) | MIT |
| [QQMusicApi](https://github.com/jsososo/QQMusicApi) / [simple-music](https://github.com/Yyyangshenghao/simple-music) | GPL-3.0 |
| [qq-music-api](https://github.com/yakult-green-tea/qq-music-api) / [qmweb-sign](https://github.com/jixunmoe/qmweb-sign) | MIT |

感谢以上项目的作者及贡献者。版权声明、参考版本及许可原文见 [ThirdPartyNotices](ThirdPartyNotices) 和各项目的许可证文件。本表仅列出主要组件及已记录的参考项目，不是完整的传递依赖清单。

## License

[AGPL-3.0-or-later](LICENSE)

上游代码、图标及第三方组件保留各自的版权与许可证声明。具体适用范围见各版本源码的 SPDX 标识及 [ThirdPartyNotices](ThirdPartyNotices)。上游许可与致谢见原项目的 [LICENSE](https://github.com/Wow-CaiCai/Coda/blob/6bcc56c13a02091a90ef7bd1dc4d9104855700cd/LICENSE) 和 [README](https://github.com/Wow-CaiCai/Coda/blob/6bcc56c13a02091a90ef7bd1dc4d9104855700cd/README.md)。

分发修改版本或 APK 时，请遵守适用许可证的源码提供要求。软件按现状提供，不附带保证。

软件的开源许可不包含音乐、歌词、封面及音乐平台的内容版权或商标授权。

### 地区服务限制（Regional Restrictions）

本项目不向以下国家及地区提供：

中国大陆、香港、澳门、台湾、美国、加拿大、英国、欧盟成员国、瑞士、日本、韩国、新加坡、澳大利亚及新西兰。

其他国家及地区的服务可用性亦须遵循当地法律法规。

用户不得利用本项目规避版权保护措施、访问未经授权的音乐内容或从事任何侵犯知识产权的活动。
