# 日志与诊断

进入「设置 → 日志与诊断」，也可以长按设置齿轮。手机上的齿轮位于音乐库右上角，平板上的齿轮位于侧栏。长按可跳过设置列表，直接打开日志与诊断。此时返回会关闭快捷入口，原有日志和记录模式保持不变。

排查播放问题时，可以先打开详细诊断，重现一次问题，再从异常或性能记录打开相关链路。选中单条事件即可查看其时间、模块、级别、Trace ID、Span ID 和父 Span ID。详细诊断默认在 15 分钟后恢复之前的模式。系统休眠或应用重启后仍按原截止时间判断。

| 模式 | 行为 |
| --- | --- |
| 关闭 | 不接收新事件，停止性能计数和故障观察，不向隔离服务发送诊断标识。舍弃尚未写入的缓冲。可继续查询、复制、导出或清除已保存记录。 |
| 仅异常 | 只保留 ERROR 事件，包含可获取的崩溃和异常退出信息。 |
| 标准（默认） | 增加关键操作、警告和采样的性能数据。 |
| 详细诊断 | 增加调试事件和更密集的采样。可调整定时恢复或选择不自动恢复。 |

实时列表可以暂停。历史、异常、链路与性能页面支持筛选和搜索，导出时可选择 TXT、JSONL 或包含 `coda.jsonl` 的 ZIP。默认保留 7 天，日志磁盘预算 20 MiB，内存缓冲预算 1 MiB。调低容量可能淘汰旧记录。关闭后的文件保留在本机，查询仍遵守保留期限。清除记录会使正在读取的旧快照和旧链路失效。手动复制及导出的副本按[隐私说明](PRIVACY.md)处理。

## 定位插件或登录故障

打开「设置 → 插件 → 对应插件 → 运行诊断 → 查看插件日志」。也可以从全局日志选择「插件」模块，输入插件 ID、调用成员或错误码。选中事件，进入完整链路，可查看其他模块的关联记录。导出单条链路前请确认是否愿意分享这些记录。

排查网页登录时，查看 `web.page` 中的 AuthTab、CustomTab、SystemBrowser 或 NativeView，确认本次使用的登录方式。CallbackUnavailable 表示回调不可用，使用本机回环时可检查端口是否占用。StateRejected 表示回调与当前会话不符，OAuthDenied 表示平台返回授权错误。会话丢失或超时后请重新发起登录。浏览器内的每次资源请求不会出现在宿主日志中。收到回调后还需核对凭据确认和账号保存结果。

回调后若提示资料域名解析失败，请先保留登录窗口，在网络恢复后选择「继续验证」。网络记录中的 `DNS 重试 System`、`ActiveNetwork`、`FakeIpBinding` 分别表示首次系统解析、当前网络复核、绑定前复核触发了重试。`DnsLookup` 只说明解析失败，仅凭耗时不能判定命中负缓存。系统明确报告域名不存在、没有可用记录、解析超时或解析期间切网时，会分别记录 `DnsNotFound`、`DnsNoAddress`、`DnsTimeout` 或 `DnsChanged`。

排查插件传输时，可对照 DNS、路由、CONNECT、TLS 和等待响应各阶段。错误详情包括可识别的底层异常及原因类别。连接复用和一次性恢复另有标记。只有握手异常类型时，无法据此判断证书、代理或服务端哪一方造成故障。

握手记录中的「配置」表示客户端提供的 HTTP 协议，「使用」表示建连后选择的协议。HandshakeClosed 与 EOF 只能说明握手期间连接关闭，无法单独确定是哪一端关闭。签名阶段使用 `signer-config`、`signer-account`、`signer-permission`、`signer-token-required`、`signer-token-rejected`、`signer-protocol` 和 `signer-unavailable` 区分配置、授权、认证、协议和服务端问题。扫码阶段 Waiting 表示等待扫码，Scanned 表示已扫码待确认，Pending 表示脚本未提供可识别状态。

插件源选择「读取并审核」后按顺序检查 Read、Review 的 prepare、shown、confirm，再查看各包 Install 或 Update 的最终结果。仅保存目录不会触发安装审核。日志不记录导入链接、账号、令牌或请求正文。

排查短信登录时，先在「日志与诊断」开启限时详细记录，再尝试一次登录。按时间检查以下事件。

| 所处环节 | 排查依据 |
| --- | --- |
| 发送、提交 | auth@1.sendSmsCode 与 auth@1.smsLogin 使用同一个临时会话。进程重建后需要重新获取验证码。 |
| 请求与脚本 | 查看 Dispatch、Transfer、QuickJS 和能力调用结果。脚本耗时包含等待异步操作的时间。网络记录只说明传输结果。 |
| 平台拒绝 | Submit 同时出现 HTTP 200、业务码 -460 或 -462、原因 Challenge 时，平台拒绝了登录。可选用插件支持的网页登录或扫码登录。 |
| 会话及资料 | NoSession 表示拒绝时未收到会话 Cookie，MissingCredentials 表示缺少有效凭据。Profile 表示账号资料未确认。已有明确用户标识时，Confirm 直接使用插件的确认结果。 |
| 本地账号 | Save 单独记录凭据保存结果。若出现 SaveFailed，先检查设备存储，可在当前表单重试保存。Restore、Renew、Validate 分别对应会话恢复、续期和验证。 |

JSONL 的 plugin 对象提供经过校验的插件 ID、版本、阶段、成员、结果、可识别的错误类别及短数字业务码。未识别的长数字和自由文本不进入日志。traceId 关联操作，spanId 与 parentId 表示调用关系。宿主根据调用编号在应用进程关联隔离脚本与异步请求。插件无法传入链路标识。仅异常模式保留最终失败，正常取消和候选来源失败不会按最终故障记录。限流、采样及保留期限可能使部分关联事件缺失。

## 采集边界

- [CodaLogger](app/src/main/java/org/feoearth/coda/CodaLogger.kt)由应用进程持有，后台读取模式之前保持关闭。音源适配器复用同一组脱敏事件，播放数据沿用原有的 [PlaybackPerformance](app/src/main/java/org/feoearth/coda/PlaybackPerformance.kt)。平台播放历史使用原有业务通道，独立于记录模式。
- 事件只接收代码定义的名称、模块、数字、随机标识和受限的故障位置。LX 音源只显示摘要。插件记录使用受限的结构化字段和授权清单中的主机名。网页登录引用的额外公网地址最多记录可注册域名，省略子域、路径和查询参数。禁止把动态文本、凭证、HTTP 内容、脚本源码、设备标识和歌曲元数据当作事件名称、数字或详情。诊断没有 Logcat 副本和上传通道。
- 线程池提交、异步回调和协程继承调用链。播放服务利用已有资源标识关联 Media3 的回调，资源标识不会写入日志。QuickJS 的每轮调用通过独立 AIDL 方法传递经校验的随机标识，隔离线程仅在该轮执行时绑定它。主进程依据该轮独立的回复 Binder 记录端到端耗时，包含排队和传输。工作进程没有日志文件权限，也不向脚本、HTTP 服务或控制器暴露标识。关闭时保留常规业务 IPC。
- [有界队列](app/src/main/java/org/feoearth/coda/LogQueue.kt)按事件频度采样，为错误预留空间。写入器在 IO 调度器上串行执行，约每 500 毫秒按每批最多 32 条写入，单个分段上限 128 KiB。限流、模式切换、系统强制停止或存储不足时，链路可能缺少部分事件。详见[存储实现](app/src/main/java/org/feoearth/coda/LogStorage.kt)。
- [进程诊断](app/src/main/java/org/feoearth/coda/ProcessDiagnostics.kt)用预映射的 4 KiB 标记尽力保存未捕获的 Java 异常或 OOM，然后转交原异常处理器。标记在下次启动时读取。前台主线程停顿超过约 5 秒标为疑似卡顿。Android 11 起还会读取系统保留的 ANR、Native 崩溃、低内存终止和进程退出原因。系统可能未保留原因。旧版本无法可靠归因所有退出。不会安装 Native 信号钩子或收集完整系统跟踪文件。
- Android 12 及以上若系统仍提供本应用的 Native 退出记录，会在本机限量解析 [AOSP tombstone](https://android.googlesource.com/platform/system/core/+/refs/heads/main/debuggerd/proto/tombstone.proto)。只保留进程角色、信号和代码、故障线程类别及最多十帧已知库名与库内相对偏移。未知库显示 Unknown。不会保存线程原名、绝对地址、路径、寄存器、内存内容或转储文件。系统未保留、格式不匹配或超出读取上限时仍保留退出原因。升级后只为最近 1 MiB 日志中仍存在、时间和状态符合的旧记录尝试一次补查。`native.supplement` 是原事件的补充，不计作新崩溃。
- `process=Main` 代表应用进程，`Plugins` 和 `Lx` 代表隔离进程。依赖进程退出可能跟在主进程崩溃之后。`glass.active.*`、`shader.ready` 和 `motion.decoder.*` 用于判断当时哪些图形功能正在运行，单靠时间接近无法判定崩溃原因。
- 若 `HandshakeClosed` 伴随 VPN、系统代理或 Fake-IP 路由，可检查分流与拦截规则。兼容协商仍使用原网络和证书校验。HTTP 401 代表已收到服务响应，签名服务会分别提示未发送令牌和令牌未获接受。

## 如何解读播放诊断

- 记录开启时，导出的 TXT 首行和 JSONL 首条提供版本名、版本号、构建提交、构建类型、Android 版本、API 级别及处理器架构。ZIP 内为同格式 JSONL。环境信息单独计数，关闭记录后导出历史不会重新采集设备信息。
- `queue.restore` 只记录恢复时长。`player.request` 对应播放请求，数值表示此前预缓冲的毫秒数。未开始实际播放的恢复位置不会计为卡顿。首帧耗时从有效播放请求计至 Media3 报告的音频位置开始前进，连续切歌时从曲目切换计起。无输出证据时不填首帧时间。详见[播放事件](app/src/main/java/org/feoearth/coda/PlaybackDiagnostics.kt)和[语音排查](DEVICE-INTEGRATION.md)。
- `race.selected` 表示选出音源，`race.cancelled` 统计结束竞速时仍未返回的候选。取消、超时、无可用资源和异常分别记录。单个候选无资源不代表最终播放失败。酷狗等平台出现的 TrackUnavailable 需结合候选结果和最终播放状态排查。可按同一 Trace ID 核对插件取流、切源和最终的播放结果。
- HTTP 206 在标准模式使用 10 秒窗口，详细诊断使用 1 秒窗口。保留首条请求样本及其链路，`http.206.aggregate` 记录其余请求数和累计耗时，汇总可能跨越多个播放请求。清除日志或切换模式会使当前窗口失效。

- AutoMix 的计划、触发、交接、回退原因、分析命中、准备时间和网络请求可在详细诊断中筛选 `automix.`。计数口径与复测步骤见 [AutoMix 播放链路](AUTOMIX.md)。

## 复测

在有开发签名的环境中，使用项目的 Gradle Wrapper 运行以下任务。

```sh
bash gradlew :app:testDebugUnitTest :app:testOptimizedUnitTest :app:lintDebug :app:compileDebugAndroidTestKotlin :app:assembleDebug
bash gradlew :app:testDebugUnitTest --tests '*LoggerPerformanceBenchmark' -Dcoda.runBenchmarks=true -Dcoda.benchOut=/tmp/coda-logger.txt
```

[Linux 主机基准](app/src/test/java/org/feoearth/coda/LoggerPerformanceBenchmark.kt)在独立 JVM 中运行生产代码，包含统计、事件、链路和 JSONL 实际落盘。每秒模拟 100 次 4 KiB 读取计数和 8 个事件，每 5 秒切换一次播放样本。两种模式各预热 3 秒，以关闭、标准、标准、关闭的顺序各测 15 秒。计算进程 CPU 时间占单核墙钟时间的百分比和每段 RSS 中位数，再比较两组均值。该基准不能证明 Android 真机目标已达到。

下面是针对专用测试设备的可选仪器测试。使用独立的测试安装，留出日志空间，先停止播放并退出详细诊断。测试会切换记录模式并在结束后恢复。真实 Binder 用例检查隔离音源在两种模式下的结果。性能用例使用 Android 进程 CPU 时间与 RSS，各模式预热 5 秒、每段测量 30 秒，并对 CPU 增量低于 1 个百分点和 RSS 增量不超过 5 MiB 做断言。

```sh
bash gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.feoearth.coda.LxIsolatedDeviceTest
bash gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.feoearth.coda.LoggerDeviceBenchmark -Pandroid.testInstrumentationRunnerArguments.codaBenchmark=true
```

还应在实际播放中对比相同音源、缓存命中率、屏幕状态和音频路由下的长时间开销，并分别验证系统退出记录和[车机及蓝牙设备](DEVICE-INTEGRATION.md)。自动化基准不包含整车、无线链路、硬件解码或实际系统异常。
