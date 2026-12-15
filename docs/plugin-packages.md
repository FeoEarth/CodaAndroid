# Coda v1 插件包核验记录

当前插件源回归可将 `CODA_ARCHIVE_CATALOG` 指向含六个原包的插件源快照 `index.json`，并在相邻的 `plugins/` 中放置原包。运行 `PluginLifecycleTest.sixPublishedPackagesSurviveCatalogReviewAndCommitOnce` 核对暂存、确认、提交、加密记录与清理。读取使用本地文件替代网络，激活使用测试引擎。手机设置弹窗切换和全选由 `PluginCatalogFlowTest` 独立验证。

2026-12-12 在 JVM 上离线核验。原版实现和 SDK 取自 [Wow-CaiCai/Coda 0.1.6](https://github.com/Wow-CaiCai/Coda/tree/575e3643f752dd57f2a50dbded71237a168fd890)，插件包取自 [GJY1026/coda-plugins](https://github.com/GJY1026/coda-plugins/tree/45e6acd2a25d8a9ab4391cf61b1f797aa49a1665)。未修改原包、入口脚本或清单。应用不内置这些插件。

## 样本及校验结果

[插件源](https://cdn.jsdelivr.net/gh/GJY1026/coda-plugins@main/index.json) 快照与上述插件仓库的 `index.json` 逐字节相同，SHA-256 为 `ee3143edc1d932eb63376564a7a2e0a15ffb1ee35c0694d2c5184da1780796f7`。这是一条可变的 `@main` 地址，后续下载可能出现其他版本。

五个 ZIP 均为 1.0.1，文件名为 `plugins/<id>.codaplugin`。逐包核对索引 SHA-256、清单 id、版本、声明的唯一 source id、解包内容摘要及落盘后重读结果，全部一致。包中均只有 `plugin.json` 和 `index.js`，均未签名。索引校验只能说明包与索引一致，不能证明作者身份。

| id | 字节 | ZIP SHA-256，与索引相同 | Coda 内容摘要 |
| --- | ---: | --- | --- |
| bodian | 16319 | `c5ba9a4b911787ff7f23580d38a3cff51cf19cf7e0b630693daf70ba693c09a5` | `cebc7423cfbd1274d53ee79add8bef47106690d17280e1f1faebc18505d6b6ec` |
| kugou | 39604 | `ff39ffc650b35c17e0e6766400c9fce9214fbb259858c451b18c7eb32ca51822` | `4bf54fb47cf5b2c764a834a0b829e62202be90b1434d8f625b6849e9fe467cd2` |
| netease | 27460 | `700fd87f2ff41e6d8da15f347b0a1a0ceba5f0d239408c885d9359fbb6875239` | `864ea8786056de8c67ec91a20b7ad5299ec7fd3554000db8ebdbc80a92fbc134` |
| qishui | 24814 | `40622c223eac7d8052372fb497368a5ea3bcfcf3e427059e713d51bce01b7a47` | `4649201cbf15e9acc7a4b94f610f787a92291bdd9fe6b6fb988651de0ad21953` |
| qq | 40265 | `dc5e1d5d6355ebf5bfb071c96b6577f1d60f0dc5c375f74195919b4f8fd06be3` | `e3727ac5801b446d05e3de1656ed7287156e16acc08c8ba4492a02f56dd4cacb` |

SDK 的 `PluginSDK/sample` 是目录。测试将原有四个文件直接打成内存 ZIP，得到 `sample-previews` 1.0.0，内容摘要 `f133069b860fffe4a275d2f9f1530dadc0203b317e632fb6a9ee1c3496e6905a`。该样本没有发布包哈希。

按原版 `Scripts/coda-plugin.swift` 计算内容摘要时，排除隐藏文件、隐藏目录和根目录的 `coda.sig.json`。每行依次连接相对路径、NUL、文件 SHA-256 的小写十六进制字符串，按行排序后以 LF 连接，末尾不追加换行，对 UTF-8 结果再取 SHA-256。测试预期值通过 Python `hashlib` 独立计算。签名用例另用 JDK Ed25519 生成临时密钥，对内容摘要的 UTF-8 十六进制字符串签名，再交给 Android 侧使用的 Bouncy Castle 轻量验证接口校验。覆盖换钥、去签、内容篡改和无效签名拒绝。未在 API 26 真机上执行。

## 清单声明

全部样本使用 `coda: 1`、`host: >=0.1.0`、入口 `index.js`。下表反映静态声明。主机是否允许联网、账号是否登录以及脚本实际注册和使用哪些功能，仍取决于授权和运行时行为。

| id | permissions | hosts | secrets 槽 | legacy.keychain |
| --- | --- | --- | --- | --- |
| bodian | net, storage, secrets | `bd-api.kuwo.cn`, `mlyric.kuwo.cn` | 无 | `bodian.device.v1` |
| kugou | net, storage, secrets, files.pick | `*.kugou.com`, `*.kgimg.com`, `*.kugou.net` | session, device | `beans.kugou.auth.v2` |
| netease | net, storage, secrets, files.pick | `*.music.163.com`, `*.127.net`, `*.netease.com`, `*.music.126.net` | session | 无 |
| qishui | net, storage, secrets | `api.qishui.com`, `beta-luna.douyin.com`, `vod-luna.douyin.com`, `103.236.75.83` | 无 | `qishui.session.v1` |
| qq | net, storage, secrets, ui.web | `*.qq.com`, `*.gtimg.cn`, `api.tencentmusic.com`, `*.qlogo.cn` | session, device | `beans.qqmusic.cookie.v1`, `beans.qqmusic.nickname.v1` |
| sample-previews | net, storage | `itunes.apple.com`, `rss.applemarketingtools.com` | 无 | 无 |

六个样本都在 `requires` 中声明了 `search@1`、`songs@1`、`playback.audio@1`、`lyrics@1`、`catalog@1`、`coda.charts@1`。SDK 示例仅声明这六项。五个发布包还都声明了 `auth@1`、`library@1`、`recommendations@1`、`explore@1`、`mutations@1`、`coda.home@1`、`coda.comments@1`。除 qq 外的四个发布包声明了 `reports@1`。kugou、netease、qq 另声明了 `coda.browse@1`、`coda.cloud@1`、`coda.stats@1`。

## 离线复核

准备同一根目录，`Coda/` 和 `packages/` 分别放上述两个固定提交的只读检出，根目录 `index.json` 放上述快照。运行下列命令，另行遵循仓库的开发签名要求。

```sh
CODA_PLUGIN_FIXTURES=/absolute/path/to/fixtures ./gradlew :app:testDebugUnitTest --tests org.feoearth.coda.PluginPackageTest
```

未设置环境变量时只跳过外部样本测试，内建的格式、版本、签名、路径、大小、订阅及回退用例仍运行。外部样本测试以快照字节替换下载流，经过实际的索引解析、归档校验、暂存、提交和重读流程，不请求音乐平台、签名服务或用户账号。包级测试不覆盖 UI、真实网络、登录或播放。

测试环境为 JDK 21、Kotlin 2.2.21 和 JUnit 4.13.2。`PluginPackageTest` 的 12 项用例全部通过。与 `PluginTransferTest`、`RecordingMatchTest`、`TransferEngineTest` 合计 36 项通过。迁移测试检查来源身份、账号与插件版本隔离、能力筛选、匹配与写入结果处理，未执行真实歌单写入。

## Android 端边界

- ZIP 原始上限 32 MiB，解压上限 64 MiB，最多 8192 项。限制实际读取的字节数，检查中央目录、本地文件头、路径冲突、符号链接和 CRC。隐藏文件不落盘，入口也不能引用隐藏路径。
- 清单和网络索引各限 1 MiB。单个索引最多 2048 项，可保存 64 个订阅，索引缓存合计上限 8 MiB。本地索引以名称和内容指纹区分，更新时重新导入。
- 同一个插件 id 在不同源中可分别存在。按用户选择的源和 id 下载，校验值不符时只刷新该网络源并重试一次。刷新后缺少该项或其 SHA-256 时终止，不跳到其他来源。
- 有签名文件但验证失败时拒绝安装。首次成功的签名固定作者公钥，更新时拒绝更换公钥或移除签名。应用按内容摘要保留版本，注册表提交和回退由安装流程控制。
