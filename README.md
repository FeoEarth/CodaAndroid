<p align="center">
  <img src="app/src/main/res/drawable-nodpi/coda_icon.png" width="96" height="96" alt="Coda 应用图标">
</p>

<h1 align="center">Coda for Android</h1>

<p align="center">
  <a href="https://github.com/Wow-CaiCai/Coda">Coda</a> 的非官方 Android 移植版<br>
  在同一个音乐库中播放本地音乐、管理跨平台歌单和查看逐字歌词。
</p>

<p align="center">
  <strong><a href="https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.7/Coda-Android-v0.1.7-15.apk">下载 0.1.7 正式版 APK（构建 15）</a></strong>
  · <a href="https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.5/Coda-Android-v0.1.8-beta.5-22.apk">试用 0.1.8 Beta 5（构建 22）</a>
  · <a href="https://github.com/FeoEarth/CodaAndroid/releases">全部版本</a>
  · <a href="CHANGELOG.md">更新日志</a>
  · <a href="PRIVACY.md">隐私说明</a>
  · <a href="NOTICE.md">版权与许可</a>
  · <a href="https://github.com/FeoEarth/CodaAndroid/issues/new/choose">反馈问题</a>
</p>

## 安装与升级

| 版本 | 系统要求 | 适用场景 |
| --- | --- | --- |
| [0.1.7 正式版](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.7) · 构建 15 | Android 8.0 及以上 | 日常使用，首次安装推荐 |
| [0.1.8 Beta 5](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.5) · 构建 22 | Android 6.0 及以上 | 需要 LX 听歌记录、电视遥控或 Android 6–7 支持 |

两版均提供通用 APK，包含 arm64-v8a、armeabi-v7a、x86 和 x86_64。下载后打开 APK，按系统提示安装。播放本地音乐无需账号或插件。

- **试用 Beta**　Beta 5 与正式版使用相同的包名和签名，可直接覆盖安装构建 21 及更早的同签名版本。请先备份数据。Android 通常不允许直接降级，卸载会清除应用数据。
- **旧系统登录**　Android 6.0 或缺少隔离功能的 WebView 无法打开插件的独立登录页。可选用插件支持的扫码等其他登录方式。
- **获取更新**　在「设置 → 关于」中检查更新或关闭启动检查。应用只提示构建号更高的正式版。如需后续 Beta，请手动查看[预发行版本](https://github.com/FeoEarth/CodaAndroid/releases)。

<details>
<summary>核对安装包、源码和校验和</summary>

包名为 `app.coda.android`。请选择与 APK 同一行的源码包与校验文件。

| 版本 | 构建号 | 对应源码 | 校验文件 |
| --- | --- | --- | --- |
| [0.1.7 正式版](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.7) | 15 | [源码 ZIP](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.7/Coda-Android-v0.1.7-15-source.zip) | [SHA256SUMS](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.7/SHA256SUMS) |
| [0.1.8 Beta 1](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.1) | 17 | [源码 ZIP](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.1/Coda-Android-v0.1.8-beta.1-17-source.zip) | [SHA256SUMS](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.1/SHA256SUMS) |
| [0.1.8 Beta 2](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.2) | 19 | [源码 ZIP](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.2/Coda-Android-v0.1.8-beta.2-19-source.zip) | [SHA256SUMS](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.2/SHA256SUMS) |
| [0.1.8 Beta 3](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.3) | 20 | [源码 ZIP](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.3/Coda-Android-v0.1.8-beta.3-20-source.zip) | [SHA256SUMS](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.3/SHA256SUMS) |
| [0.1.8 Beta 4](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.4) | 21 | [源码 ZIP](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.4/Coda-Android-v0.1.8-beta.4-21-source.zip) | [SHA256SUMS](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.4/SHA256SUMS) |
| [0.1.8 Beta 5](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.5) | 22 | [源码 ZIP](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.5/Coda-Android-v0.1.8-beta.5-22-source.zip) | [SHA256SUMS](https://github.com/FeoEarth/CodaAndroid/releases/download/v0.1.8-beta.5/SHA256SUMS) |

将三个文件保存到同一目录。在 Linux 运行 `sha256sum -c SHA256SUMS`，在 macOS 运行 `shasum -a 256 -c SHA256SUMS`。在 Windows PowerShell 运行 `Get-FileHash -Path *.apk, *-source.zip -Algorithm SHA256`，将输出与校验文件比对。只下载 APK 时，可单独比对发布说明中的 SHA-256。校验不符时请勿安装。

</details>

## 0.1.8 Beta 5 的变化

- **LX 听歌记录**　用 LX 播放网易云歌曲时，Coda 会在获得授权后按网易云原曲 ID 上报。跨平台匹配到的音频也按原曲归属处理。详见 [#8](https://github.com/FeoEarth/CodaAndroid/issues/8)。
- **Android TV 与 Google TV**　可用遥控器浏览曲库、点歌和查看全屏歌词。手机 Coda 支持接续播放，手机浏览器可用作触控板或指针。
- **播放与存储**　多个请求等待同一 LX 音源时优先处理播放请求。减少离线索引、收藏和最近播放的重复写入。

[完整更新日志与历史版本](CHANGELOG.md)

## 快速上手

**只听本地音乐**　打开「音乐库 → 导入」，选择音频文件或文件夹并授予读取权限。扫描完成后，可按歌曲、专辑、歌手或文件夹浏览，无需安装插件或登录账号。详见[本地音乐](LOCAL_MUSIC.md)。

**连接在线平台**　APK 不附带平台插件。请只安装来自可信发布者的插件。

1. 打开「设置 → 插件」，选择插件文件，或粘贴插件包或订阅目录的 HTTPS 链接。
2. 从订阅目录选中所需插件，点「读取并审核」。核对发布者、服务地址和权限后，安装并启用插件。选择「仅保存插件源」只会订阅目录。
3. 如需访问个人歌单，在「添加平台账号」中选择对应平台，按提示登录。启用平台后，本地音乐和播放队列仍会保留。

如果使用 LX 音源脚本，请在「自定义源管理」中导入，并单独设置[联网权限](docs/plugin-network.md)。

**在电视上播放（Beta 5）**　手机和电视均安装 Beta 5 APK。Android TV 和 Google TV 会自动进入电视界面。若未识别，可在「设置 → 通用 → 界面模式」选择「TV 模式」。

1. 让手机和电视接入同一可信局域网，在电视上打开「连接手机与浏览器」。
2. 在手机 Coda 中进入「设置 → 设备与连接 → 电视互联与遥控」，选择电视并输入六位配对码。选择「在电视上继续播放」即可切换设备。也可直接用[手机浏览器扫码遥控](DEVICE-INTEGRATION.md#用手机浏览器控制电视)。
3. 在电视上确认插件安装、权限变更或账号同步。电视模式默认开启局域网互联，可在「设置 → 电视显示与遥控」关闭互联或移除已配对的设备。

## 功能一览

| 场景 | 可以做什么 |
| --- | --- |
| [整理曲库](LOCAL_MUSIC.md) | 识别 CUE 分轨，导入导出 M3U/M3U8 歌单，编辑标签和封面，管理离线下载与缓存。 |
| 最近播放 | 本机保留最近播放的 500 首不同歌曲，也可以切换到支持播放记录的已登录平台。 |
| 音乐云盘 | 合并搜索已登录平台的云盘，按平台分组播放。上传和删除取决于插件提供的能力。 |
| [选择音源](docs/plugin-android.md) | 跨平台匹配同一录音，比较可用音质，为 Wi-Fi 和移动网络分别设置播放音质。 |
| [查看歌词](docs/lyrics-fusion.md) | 显示逐字歌词、对唱、和声、翻译和罗马音，切换歌词来源或调整时间轴。离开应用后可使用[桌面歌词](DEVICE-INTEGRATION.md#桌面歌词)。 |
| [连续播放](AUTOMIX.md) | 用 BeatNet 智能对拍或固定交叉淡化衔接歌曲，也可单独开启响度均衡。 |
| [管理歌单](docs/library-and-transfers.md) | 收藏到本地或平台歌单，预览跨平台匹配结果，迁移歌单并同步新增曲目。 |
| [跨设备接续](docs/cross-device.md) | 通过共享文件夹或 iCloud Drive 接续播放，按设备查看听歌报告。 |
| [车载与系统控制](DEVICE-INTEGRATION.md) | 通过锁屏、通知栏和桌面小组件控制播放，为指定蓝牙车辆设置自动播放和断开暂停。 |

在「设置 → 通用」调整 Liquid Glass、深色模式和动态封面。播放器支持 Cover Flow、悬浮迷你播放器及横屏布局，也适配平板和折叠屏。

旧版 Android 使用兼容的玻璃效果。AutoMix 和 Android Auto 仍为实验性功能。蓝牙歌词默认关闭，显示效果取决于接收设备。Android 9 及以上设备首次启用 iCloud Drive 时，可确认下载[独立签名的原生模块](icloud/README.md)。

## 常见问题

### 为什么只有本地音乐？

未启用平台插件时，音乐库只显示本地内容。请在「设置 → 插件」确认目标插件已启用。如果搜索或推荐提示签名授权失败，请查看[签名与交互登录](docs/plugin-services.md)。授权第三方签名服务访问当前账号后，该服务可能收到会话 Cookie。

### 如何切换音源和音质？

点按播放器的音质按钮可手动选择来源。在「设置 → 播放与音质」中可调整默认策略。

- **自动** 根据已授予的权限和期望音质选择来源。跨平台匹配还需开启相应设置。
- **官方** 使用当前平台插件提供的资源。此名称不代表平台认证。
- **自定义** 使用 LX 脚本或支持外部歌曲的音源插件。

### 用 LX 播放后，怎样查看平台听歌记录？

请使用 Beta 5 或更高版本。登录原曲所属的平台，在该插件的权限中开启「上报听歌记录」。例如，播放网易云歌单里的歌曲时，应给网易云插件授权。试听、本地文件、离线播放和时长不匹配的音频均不会上报。

如平台记录未更新，可在插件的「运行诊断」查看 `reports@1.reportPlayback`。调用成功表示插件收到了播放事件，平台是否计入记录仍取决于插件和平台规则。详见[隐私说明](PRIVACY.md)。

### 遇到闪退或播放异常怎么办？

长按设置齿轮打开[日志与诊断](DIAGNOSTICS.md)。遇到画面异常，可选择「图形安全模式」后重启。若怀疑与插件、音源或 AutoMix 有关，可改用「完整安全模式」排查。

[提交问题](https://github.com/FeoEarth/CodaAndroid/issues/new/choose)时，请附上应用版本、设备型号、Android 版本、复现步骤和实际表现。分享日志或截图前，请移除账号、Cookie、令牌和私人链接。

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

项目使用 Kotlin、Jetpack Compose 和 Media3。本地调试需要 JDK 21 和 Android SDK，运行 `./gradlew :app:assembleDebug` 即可构建调试包。调试包与发行版使用不同包名，数据各自独立。

[配置开发环境与运行测试](CONTRIBUTING.md) · [插件接入](docs/plugin-android.md) · [提交改进建议](https://github.com/FeoEarth/CodaAndroid/issues/new/choose)

## 免责声明

以下为应用内第 5 版条款摘要，完整内容以所安装版本显示为准。

1. **软件性质**　Coda 是开源的第三方音乐播放器，本身不提供音乐内容。Android 版与各音乐平台及原版 Coda 的发行方没有隶属或授权合作关系。
2. **插件与音源**　请只使用可信的插件和音源脚本，并自行承担账号受限等风险。第三方签名服务经你单独授权后可能收到账号 Cookie。HTTP 明文请求可能被监听或篡改。
3. **版权与用途**　歌曲、歌词、封面等内容的版权归原权利人所有，仅供个人学习交流。请遵守当地法律法规和相关平台的服务条款，支持正版。请勿绕过付费限制，也不要传播相关内容或将其用于商业用途。
4. **隐私**　开发者不会自动收集你的数据。第三方服务按功能需要处理相关数据。账号同步默认关闭，单独确认开启后会将音乐平台登录凭证以明文写入所选文件夹。iCloud Drive 通过非官方接口接入，原生模块经你确认后按需下载，签名验证通过后才会加载。
5. **免责**　本软件按“现状”提供。第三方服务可能变更或停止。在法律允许的范围内，开发者不对使用造成的损失负责。项目以 [GNU AGPL v3.0](LICENSE) 发布。
6. **其他**　如有侵权，请通过 [GitHub Issues](https://github.com/FeoEarth/CodaAndroid/issues) 联系维护者。条款更新后需重新确认。

在应用设置中点按「查看完整免责声明」可重读条款。各功能的数据处理、授权范围和撤销方式见[隐私说明](PRIVACY.md)。

## 贡献者与致谢

Coda for Android 是原版 [Coda](https://github.com/Wow-CaiCai/Coda) 的非官方移植版。原版署名与社区贡献见[贡献者与致谢](CONTRIBUTORS.md)。

## 第三方组件

| 项目 | 在 Android 版中的用途 | 使用方式 |
| --- | --- | --- |
| [Media3](https://github.com/androidx/media) | 播放与系统媒体控制 | 应用依赖 |
| [MeloX](ThirdPartyNotices/MeloX.md) | 逐字歌词与 AutoMix | 代码改编 |
| [BeatNet](ThirdPartyNotices/BeatNet.md) | 节拍与重拍分析 | 内置模型 |
| [OpenCC](ThirdPartyNotices/OpenCC.md) | 歌词搜索与录音匹配 | 内置词典 |
| [QuickJS](ThirdPartyNotices/QuickJS.md) | 运行插件和 LX 脚本 | 内置运行时 |
| [AMLL TTML DB](ThirdPartyNotices/AMLL-TTML-DB.md) | 匹配逐字歌词 | 联网获取 |
| [rclone](icloud/README.md) | iCloud Drive 接入 | 按需下载，代码改编 |

感谢各项目的作者和贡献者。完整来源与修改说明见[版权与第三方声明](NOTICE.md)及[组件许可清单](ThirdPartyNotices/README.md)。

## License

[AGPL-3.0-or-later](LICENSE)

上游代码、图标及第三方组件保留各自的版权与许可证声明。具体适用范围见各版本源码的 SPDX 标识及 [ThirdPartyNotices](ThirdPartyNotices)。上游许可与致谢见原项目的 [LICENSE](https://github.com/Wow-CaiCai/Coda/blob/6bcc56c13a02091a90ef7bd1dc4d9104855700cd/LICENSE) 和 [README](https://github.com/Wow-CaiCai/Coda/blob/6bcc56c13a02091a90ef7bd1dc4d9104855700cd/README.md)。

[各版本的发行页](https://github.com/FeoEarth/CodaAndroid/releases)附有对应的完整源码包，包含构建脚本、许可原文和改编说明。分发修改版本或 APK 时，请遵守适用许可证的源码提供要求。软件按现状提供，不附带保证。

软件的开源许可不包含音乐、歌词、封面及音乐平台的内容版权或商标授权。
