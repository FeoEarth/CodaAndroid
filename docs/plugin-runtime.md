# Coda v1 脚本运行时核验

2026-12-12 在 Linux 主机上离线测试。使用 [SDK 0.1.6](https://github.com/Wow-CaiCai/Coda/tree/575e3643f752dd57f2a50dbded71237a168fd890/PluginSDK) 原始示例和 [五个 1.0.1 插件包](plugin-packages.md) 的原始入口、清单及语言文件。测试目录由环境变量指定，APK 不含这些插件。

## 实际执行的接口

主机测试使用生产版 QuickJS、JNI、`coda-host.js`、`CodaWorker` 和 `CodaCalls`。在 JVM 中用单线程执行器投递各上下文的消息，用内存存储、测试凭据和固定 HTTP 响应替代 Android 服务及外部依赖。每个插件的注册表由实际执行 `activate` 获得。

| 插件 | 调用过的成员 | 核验范围 |
| --- | --- | --- |
| SDK sample-previews | `search@1.searchSongs`、`playback.audio@1.getAudioSource` | 搜索响应含一首测试歌曲，检查字符串 ID 和预览链接。播放地址从返回的歌曲数据中取得，累计一次模拟请求。 |
| bodian | `auth@1.restoreSession`、`auth@1.logout`、`search@1.searchSongs`、`playback.audio@1.getAudioSource` | 搜索合成歌曲后，把脚本返回的 `data.freeSign` 带入取流。请求 jymaster，脚本根据返回的 20501 档标记 sky，并生成 flac、时长、QMC 方案和测试密钥。 |
| netease | `auth@1.restoreSession`、`auth@1.logout`、`search@1.searchSongs`、`reports@1.reportPlayback` | 经过会话指纹、恢复时的后台续期请求、搜索加密和 BigInt 运算。脚本为开始和结束事件构造两份二进制 NCBL 报文，校验版本、长度和封装字段，重复结束未产生第三份。 |
| kugou | `auth@1.restoreSession`、`auth@1.logout`、`search@1.searchSongs`、`coda.cloud@1.uploadCloudFile` | 空列表触发备用搜索。提供 2 MiB 加 31 字节的文件描述，核对三段上传请求的起点和长度、完成分片及加入云盘的顺序。未读取或发送真实音频。 |
| qq | `auth@1.restoreSession`、`auth@1.logout`、`search@1.searchSongs`、`auth@1.createQr`、`auth@1.checkLogin`、`auth@1.cancelQr` | 用两次响应的 Cookie 对核对后续轮询请求，检查脚本生成的图像 Base64、扫码状态、取消后键失效且不再请求。 |
| qishui | `auth@1.restoreSession`、`auth@1.logout`、`search@1.searchSongs`、`lyrics@1.getLyrics` | 本地桩提供合成签名字段、两页含重复项的结果及歌词，检查第二次搜索复用游标并去重、逐字歌词标识为 KRC 且保留中文翻译。 |

`CodaRuntimeTest` 让五个插件同时驻留，逐个恢复合成账号，再逐个登出和搜索，检查各次搜索确实经过请求桥并返回空的 `items`。五个平台均检查了 `playback.audio@1.getAudioSource` 的函数注册。`CodaPackageRuntimeTest` 单独加载原包，执行上表中列出的进阶路径。未使用真实账号、签名服务、音频或在线搜索。这里的调用范围不表示表外成员已实测。

另外用专用测试脚本覆盖多来源、原型方法和 `this`、`handle.changed()`、未声明来源、结构化错误、定时器、同步死循环、上传进度、并行取消时保留二维码状态、带偏移的视图、超过 3 MiB 的二进制帧、Unicode、NUL、BigInt、空值、压缩、AES、DES、HMAC 和 RSA。定时器测试让 Promise 等待 200 ms，每次进入 JS 的截止时间为 100 ms。同一上下文随后执行的无限循环被中断。

## 五个插件与一个 LX 上下文的测量

环境为 Linux 6.18.64 x86-64，Intel Xeon Platinum 8573C，容器可见 5 个逻辑 CPU，CPU 调度配额相当于 4 核，内存上限 16 GiB。Temurin 21.0.13.1+2，JVM 堆上限 512 MiB。使用仓库的 `quickjs/host` CMake 目标，GCC 14.2，QuickJS 2026-06-04。测量期间同一环境内另有编译任务，结果包含主机调度抖动。

`CodaRuntimeTest.residentContextsBenchmark` 先加载一个 LX 合成脚本，再依次激活五个插件。保持所有上下文存活，各预热 20 次，然后每个上下文连续测量 100 次。插件以游客身份调用 `searchSongs("音乐", 5, 0)`，使用上表空结果。LX 通过 `LxWorker` 和 `lx-host.js` 调用 `musicUrl` 并验证固定地址。一次只发起一个顶层调用。两类调用的工作量不同。

| 上下文 | 启动单次 ms | P50 ms | P95 ms | 100 次进程 CPU ms | QuickJS 堆字节 |
| --- | ---: | ---: | ---: | ---: | ---: |
| bodian | 91.787 | 0.923 | 7.346 | 140 | 403218 |
| netease | 67.566 | 2.386 | 12.014 | 420 | 535777 |
| kugou | 52.166 | 4.060 | 23.450 | 450 | 838623 |
| qq | 76.792 | 1.613 | 10.977 | 220 | 759349 |
| qishui | 85.716 | 3.447 | 21.484 | 280 | 505069 |
| LX | 未计时 | 0.036 | 0.145 | 10 | 140513 |

上表记录首轮结果。加入额外样本测试后重新运行，六个堆快照值逐项一致，按上表顺序第二轮 P95 分别为 5.198、8.355、7.602、3.440、3.281、0.758 ms，反映共享主机上计时结果存在波动。长任务与短请求分池后再跑同组用例，15 项通过，堆快照仍一致，P95 依次为 13.606、25.907、30.068、18.653、10.345、0.111 ms。测量不含并发真实上传。

启动时间包含主机测试上下文构造、读文件和激活，每项只有一次样本。调用耗时用单调时钟测量，按微秒截断后取排序第 50 项和第 95 项。进程 CPU 时间取自 JVM 管理接口，包含宿主线程和 JIT 等开销。QuickJS 堆使用量由每组结束时的 `JS_ComputeMemoryUsage` 读取，六次快照之和为 3,182,549 字节。此值不含 JVM 对象、线程栈、IPC 和临时缓冲区，也不能代表内存峰值。未运行模拟器或真机，无法从这组数据推算 Binder、真实网络、设备内存、功耗或播放延迟。

## 资源和取消边界

- Android 的 `:plugins`、`:lx` 分别是未导出的隔离服务。插件各有自己的 QuickJS runtime、线程、计时器和回调身份。插件进程最多保留 16 个上下文，每个 QuickJS 堆上限 96 MiB，按 CPU 数量允许 2 到 4 个 JS 执行轮次并行。上限是保护阈值，实测用量见上表。
- 单次进入脚本的截止时间为 5 秒，7 秒仍未退出时由看门狗终止隔离进程。进程死亡会影响同一插件进程内的其他上下文。旧调用失败后由后续请求重建，宿主不会重放失败的写操作。
- 等待异步网络、文件或界面交互会释放执行许可。每个上下文最多保留 512 个计时器、128 个待答调用和 32 个异步宿主任务。短请求池最多 16 个线程，队列长度 48。上传、文件描述和交互提示另用最多 8 个线程，队列长度 16。普通调用默认 20 秒，取流默认 30 秒并按声明最多放宽到 60 秒，云盘上传为 30 分钟。
- 调用取消按调用编号清除待答 Promise、计时器和宿主请求。更新、停用和账号切换会关闭旧会话，拒绝迟到的回调。大帧使用有界管道，单帧上限 24 MiB。SDK 字节视图按实际偏移和字节长度转换。
- `coda.version` 在当前构建采用兼容版本 0.1.8，`device.appVersion` 为 Android 构建版本。按 SDK 类型声明及 QQ 插件读取方式，`cookies.get` 返回 Cookie 对象或 null。

## 复测

设置 `CODA_PLUGIN_SAMPLE` 指向原版 `PluginSDK/sample`，`CODA_PLUGINS_DIR` 指向含五个解包子目录的父目录。设置 `CODA_RUNTIME_BENCH=1` 启用测量，运行 `./gradlew :app:testDebugUnitTest --tests org.feoearth.coda.CodaRuntimeTest --tests org.feoearth.coda.CodaPackageRuntimeTest --rerun-tasks`。无样本目录时外部样本用例跳过，未启用测量时跳过性能用例。本次主机记录通过直接编译上述运行时文件和 JUnit 用例取得，未经过的原生歌词解码与诊断探针使用占位依赖，运行时以 `coda.quickjs.library` 指定本地共享库。
