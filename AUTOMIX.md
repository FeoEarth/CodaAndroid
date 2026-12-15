# AutoMix V2

本次以 [Coda v0.1.6](https://github.com/Wow-CaiCai/Coda/tree/575e3643f752dd57f2a50dbded71237a168fd890) 的产品行为和中文界面为准，直接对照 [MeloX 桌面端 AutoMix 8dc11423](https://github.com/youshen2/MeloX/tree/8dc1142308582a4e26e11598bd0d26e6418365a9/MeloXDesktop/Core/Playback/AutoMix)。模型来自 [BeatNet](ThirdPartyNotices/BeatNet.md)。算法作者、许可和移植范围见 [MeloX 声明](ThirdPartyNotices/MeloX.md)。

## 使用

在「设置 → AutoMix」查看状态并进入设置。总开关默认关闭。开始重叠后，播放页音质位置显示「混音中」、进度条和百分比，辅助功能同时读出目标歌曲。中点切换当前歌曲，过渡结束后恢复音质入口。随机播放和手动排序沿用原有队列。旧的自动排序开关、队列重排和过渡模板已移除。

| 设置 | 默认 | 选项与范围 |
| --- | --- | --- |
| 混音方式 | 智能混音 | 智能混音、固定交叉淡化 |
| 过渡长度 | 8 小节 | 4、8、16 |
| 提前结束 | 4 小节 | 播放到结尾、提前 2、4、8 小节 |
| 速度匹配 | 开 | 打开时可调 1%–8%，步长 0.5%，默认 5% |
| 跳过安静的开头、分析在线歌曲 | 开 | 两项独立 |
| 最低分析置信度 | 42% | 20%–80%，步长 2% |
| 分析失败时 | 固定交叉淡化 | 固定、短交叉淡化 3 秒、普通切歌 |
| 交叉淡化时长 | 8 秒 | 固定模式下可调 3–20 秒，步长 1 秒 |
| 淡化曲线 | 等功率 | 等功率、平滑、线性 |
| 提前准备 | 90 秒 | 30–180 秒，步长 10 秒。智能分析至少提前 60 秒开始准备 |

「恢复默认设置」重置混音参数，保持总开关和独立响度均衡。原有整数变速上限迁移到半个百分点单位。曾显式关闭自动过渡的用户不会因升级自动开始混音。响度均衡在「设置 → 播放与音质」独立开关，默认关闭。它从主播放器实际消费的 PCM 取样并计算 K 加权响度与峰值，既不调用模型也不创建待机播放器。完整安全模式暂停上述扩展。

## 从队列到两台播放器

1. `AutoMixEngine` 以 Media3 的实际下一项为准，按队列槽位和资源 ID 区分重复项、换源和重试。单曲循环、无下一项、同曲、手动变速、试听、电台、切源、空间音频或多声道等会受保护。队列改变、跳转、切换设备、错误和服务销毁会撤销失效的准备。
2. `MixLoadGate` 在解析前让主播放器对该队列项的推测性加载等待。待机播放器通过 `PlaybackResourceResolver.resolveStandby` 主动解析冷资源，沿用同一解析调度、授权上下文、请求头、下载租约及流缓存。缓存中已有写入者时等待其提交。范围读取校验资源归属与授权。待机失败时让原播放器继续加载。交接时在恢复完整队列之前预留再下一项，避免短歌连续播放发生抢占。
3. 固定模式以待机播放器就绪和两首歌的时长为条件。它不要求命中缓存、完成下载或产生分析结果。第三方路由不另做 AutoMix 推测查询。官方路由的智能模式复用已有预取预算、网络条件和缓存。遇到主动跳转、过期地址、服务器重试和格式探测时，实际 HTTP 请求数可能高于每首一次。来源解析次数、媒体打开次数与计费次数须分开核对。
4. `MixDecoder` 使用 Android MediaExtractor 和 MediaCodec。文件、授权下载、分轨和流式缓存共用分析入口。缓存分析只读已绑定、已锁定的连续区段，无独立 HTTP 下载器。完整输入按 32 秒分窗到曲尾，尾窗补零，按实际覆盖时间合并。上一首必须有完整数据，待播曲只有前缀时只使用已解码的完整窗口，最多 96 秒，标为局部结果，不作为整曲结果缓存。分析超时、格式无法读取、置信度不足、低内存设备、节电或过热时走设置中的回退。整曲解码有一小时保护上限，达到上限的结果不作为整曲结果使用。
5. `BeatNetResampler` 只转换分析副本。22.05 kHz 单声道、1411 点窗、441 点步长、2048 点 FFT、136 个对数频带和正差分组成每窗 1600 × 272 输入。原生实现卷积、池化、投影、双层 LSTM 和三类 softmax。时间解码沿用 MeloX 的归一化自相关、倍半拍修正、相位、邻帧细化、重拍选择及置信度。整曲保留两列模型激活、六列分析信号、特征统计与节拍网格。按资源和修订缓存完整结果，按估算字节限制到 4 MiB。解码串行，取消检查位于解码循环和模型窗口之间。
6. `AutoMixPlanner` 和 `AutoMixScorer` 对齐半速、原速和双速候选，应用速度上限，联合搜索出入点。评分包含时间、乐句、边界、走势、双方静段、重叠与变速代价。重叠按 17 个点采样，考虑能量延续、低频冲突、中频拥挤、频谱及响度。只预计算会重复使用的候选特征。
7. `MixTransition` 用两台 ExoPlayer 实际播放位置反解速度积分，取较慢一方并保持单调。曲线、三段均衡包络和变速沿用原版。Android 在 120、1500、7000 Hz 使用 1.4 倍频程参数均衡，按实测峰值留余量并做立体声联动限峰。保持输入 PCM 的 8/16/24/32 位整数或浮点精度。系统混合两路 AudioTrack，未对设备延迟做采样级校准。
8. 首次观测到进度达到 50% 时交接同一待机播放器，恢复播放顺序、循环方式、会话、历史、车载监听和频谱。中点前取消保留原轨，中点后取消保留新轨。暂停时两轨停下，长暂停释放备用轨。若准备时已错过切入点，仍有足够时长就从实际位置启动，否则使用剩余时间内能完成的回退。过渡结束恢复增益、均衡和速度。

在「AutoMix 调试」查看准备耗时、分析成功和缓存命中、BPM、置信度、分段、非零特征、计划、触发、完成及回退原因。详细日志可按 `automix.` 筛选。计划、触发以同一对连续队列项去重。触发要求两边播放位置推进，完成要求完成交接及结束过渡。待机网络打开数统计到交接时，不能用它推断第三方平台账单。

## 复现权重、数值与性能对照

把以下三个只读检出目录分别放在工作目录外，设置对应环境变量。脚本会核验引入的内容。不要提交上游检出目录、样本录音或虚拟环境。

| 变量 | 仓库 | 提交 |
| --- | --- | --- |
| `CODA` | Wow-CaiCai/Coda，v0.1.6 | `575e3643f752dd57f2a50dbded71237a168fd890` |
| `MELOX` | youshen2/MeloX | `8dc1142308582a4e26e11598bd0d26e6418365a9` |
| `BEATNET` | mjhydri/BeatNet | `81cedd4beeb7235262db80969a0c9ce9a48a0ed4` |

基础打包仅需 Python 3.10+。附加对照使用 CPU 版 PyTorch 2.8、NumPy、FFmpeg、GCC 和 Swift 6.2。以下命令从 Android 仓库根目录执行。

```sh
export PYTHONDONTWRITEBYTECODE=1
export CODA_MIX_RECORDINGS="$(mktemp -d)"
tools/automix/recordings.sh "$CODA_MIX_RECORDINGS"
PT="$BEATNET/src/BeatNet/models/model_1_weights.pt"
python3 tools/automix/convert.py "$CODA" "$MELOX" --verify-pytorch "$PT" --out "$CODA_MIX_RECORDINGS/model.fp16"
cmp app/src/main/assets/beatnet.fp16 "$CODA_MIX_RECORDINGS/model.fp16"
python3 tools/automix/oracle.py "$CODA" "$MELOX"
OPENBLAS_NUM_THREADS=1 python3 tools/automix/compare.py "$CODA" "$MELOX" "$PT" \
    "$CODA_MIX_RECORDINGS/Kevin_MacLeod_-_Vibe_Ace.hq.ogg"
```

- Coda 的 `.mlmodelc` 与 MeloX 的 `.mlpackage` 中的 `weight.bin` 均为 `46b5bbc5d3a327384859d550b4d50a42606a68f11d12916e03564ccc9555c35a`。转换同时读取 MIL 内联偏置，核验 MeloX 导出脚本。对 PyTorch 原权重做门顺序转换、偏置合并和半精度舍入后，12 个张量逐字节一致。Android 资产 802,250 字节，SHA-256 为 `07925e7cb66cb1bf852ee7458c43e0ee3c51b5d04b42598006ed57530f95e07c`。
- `oracle.py` 校验两个提交以及七份规划、评分和包络代码的对应关系，直接编译 MeloX 的 Swift 源文件、时间解码器和 Coda 配置类型。输出作为 `AutoMixEquivalenceTest` 的固定期望值，覆盖四组联合搜索、倍半速、速度门限、曲线、低频交换、时间积分反解和三组节拍网格。分段合并、固定模式和各类回退另有断言。
- 在 Linux x86_64 上，对 Kevin MacLeod 的 *Vibe Ace* 前 32 秒使用同一份单声道 22.05 kHz 浮点输入。272 列特征与 NumPy 的最大绝对误差为 8.20 × 10⁻⁷，六列分析信号均低于 1.2 × 10⁻⁵。两列激活与用打包参数运行 MeloX PyTorch 类的最大绝对误差为 1.76 × 10⁻⁶，与原始 FP32 权重的差为 0.00160。尚未对照真机 Core ML 半精度计算和 AVAssetReader 的采样转换。
- GCC `-O3` 单线程热身后五次取中位数。关闭自动向量化时特征与推理为 36.70、209.59 ms，开启后为 24.40、75.99 ms。相同参数的 CPU PyTorch 推理为 28.11 ms。Android 选择 NDK 专用实现，保留全部网络层、FP16 存储和 FP32 累加，避免为固定网络引入通用运行库。支持 API 26 起的 armeabi-v7a、arm64-v8a、x86、x86_64。Release 去符号后对应库大小依次为 211,544、348,632、324,188 和 338,288 字节。四种 ABI 原生库的 ELF LOAD 段对齐实测均为 0x4000，动态依赖为系统 libc、libm 和 libdl。未验证安装包内的 ZIP 对齐和 16 KB 实机运行。
- 同一主机的 `AutoMixPerformanceBenchmark` 对约 30 秒双轨 PCM 做三段 EQ、增益和限峰。44.1 kHz PCM16、96 kHz PCM24、192 kHz float 的线程 CPU 时间中位数为 86.4、279.5、424.0 ms。计数器本身报告 120 字节，热身后信号处理循环未观测到额外堆分配。该测量不含网络、解码、设备输出、Compose 或整机耗电。

## 自动化复测

使用 JDK 21、项目指定的 Android SDK 与 NDK、CMake 3.22.1、主机 C++ 编译器。常规测试不访问音乐平台。录音测试需要上面的 `CODA_MIX_RECORDINGS`，未设置时自动跳过。脚本从 librosa 样本库下载两份录音，核验 SHA-256，再生成每首 48 秒的 WAV 和一个节奏变体。仓库不分发音频。

```sh
./gradlew :app:compileDebugAndroidTestKotlin :app:lintDebug :app:externalNativeBuildDebug :app:externalNativeBuildRelease
./gradlew :app:testDebugUnitTest :app:testOptimizedUnitTest
./gradlew :app:testDebugUnitTest --rerun --tests '*AutoMix*' --tests '*PlaybackResourceResolverOfflineE2ETest*'
OPENBLAS_NUM_THREADS=1 python3 tools/automix/oracle.py "$CODA" "$MELOX" --recordings "$CODA_MIX_RECORDINGS" \
    --http-report app/build/test-results/testDebugUnitTest/TEST-org.feoearth.coda.AutoMixHttpTest.xml
./gradlew :app:testDebugUnitTest --rerun --tests '*AutoMixPerformanceBenchmark' -Dcoda.runBenchmarks=true
```

| 测试 | 需要实际观测的行为 |
| --- | --- |
| `AutoMixHttpTest` | 回环 HTTP 经 OkHttpDataSource、解析器、Media3 缓存和两台 ExoPlayer。独立记录源解析和 HTTP Range。两轨写入非零 PCM、两边音量在交接时处于中间值、至少 20 个进度读数、第一次跨越中点交接、旧播放器释放、接管后继续推进 |
| `AutoMixStreamingTest` | 冷缓存、完整缓存、禁用缓存、95 秒待播曲只用完整前窗、三首连续、待机失败时主轨继续、中点前后暂停及跳转。检验顺序、音量、速度、资源锁和关闭状态 |
| `AutoMixPlaybackTest` | 本地 WAV，经 PlaybackService、MediaController 和真实 Media3 播放器。验证槽位、队列长度、接管点、普通切歌、错过窗口和低置信度回退 |
| `PlaybackResourceResolverOfflineE2ETest`、`AutoMixPrefetchTest` | 用授权夹具计数第三方解析、已下载跨平台匹配、缓存复用和受限前缀预取。无真实付费调用 |
| `AutoMixPcmTest`、`AutoMixTest` | PCM 精度、响度、削峰、分轨边界、120 Hz 输出衰减、分析重采样时序和抗混叠 |
| `AutoMixSettingsTest` | API 26 和 35 的 Compose 设置菜单、条件选项、恢复默认和独立音量开关 |
| 系统回归 | `CarSessionTest`、`CarLibraryTest`、`SystemMediaIntegrationTest`、蓝牙歌词、服务生命周期和安全模式等现有测试 |

Robolectric 下 Android 的 AudioTrack、系统时钟、分析用 MediaExtractor 等由测试替身提供。播放侧使用 Media3 的 WAV 解析器，分析侧接收同一录音 PCM。虚拟时钟中的重叠时间仅用于发现没有双轨、没有推进、提前停止等问题。它无法证明扬声器声学混音、硬件编解码、手机与车机路径的听感。

## 录音结果和待实机验收项

本次在 API 35 Robolectric 回环服务上，*Vibe Ace* 与 Lena Orsa 的 *Happy Music / Pistachio Ice Cream Ragtime* 各取前 48 秒。每种情况各启动一个冷缓存服务，每首录音分别一次源解析、一次从零开始的 GET。两个音频流都写出过非零 PCM，并观察到重叠、一次交接、旧播放器释放和新轨继续播放。服务器夹具不模拟真实 CDN 的鉴权、限速、断流和计费。

| 条件 | 结果 |
| --- | --- |
| 固定、在线分析关闭 | 0 次模型分析，40 秒开始，8 秒淡化 |
| 智能，默认 42% | 约 37% 与 43% 的置信度，按提前 4 小节的规则回退到 32 秒开始的 8 秒淡化 |
| 智能，36%、4 小节、播放到结尾 | 约 130.4 和 142.9 BPM，择取 40.64 秒和 6.66 秒两个位置，长度约 7.04 秒。超出速度调整限制，两轨保持 1× |
| 同配置，第二首经 FFmpeg `atempo=0.95` | 约 130.4 和 136.4 BPM，计划速率约 1.045× 和 0.957×。断言过渡中一轨加速、一轨减速，新轨最后回到 1× |

`oracle.py --recordings` 使用另一份离线重采样实现，将录音经过相同的原生特征与推理内核，再让指定提交的 Swift 源码完成时间解码、整曲合并和规划。四条完成日志的模式、出点、入点、时长和两轨速率与 Swift 在诊断精度下全部一致（时间 0.01 秒、速率 0.001）。脚本还校验 Coda 与 MeloX 从备用轨加载后开始的交接控制代码一致。此对照不包含设备发声时刻。

进度由播放器报告的位置驱动，测试时钟可能跳过若干百分比。中点检查针对首次观测到的跨越，不能从这些结果得出硬件上准确到毫秒的交接误差。主动 seek、断流或错误恢复允许额外媒体请求。首字节前失败用例明确要求正常播放重试一次，复用同一次来源解析。

### 设备测试

仅在独立、已完成引导、无历史和播放队列的测试安装上执行。将脚本生成的 `1111.wav`、`2222.wav` 放在应用专属外部文件目录的 `automix/` 下。停止其他媒体播放，保持合适的音量并确保系统有正常可用的输出。为 `AutoMixDeviceTest` 传入 instrumentation 参数 `codaAutoMix=fixed` 或 `codaAutoMix=smart`。该测试通过实际 PlaybackService 和 MediaController 推进两首录音，在混音时轮询系统的活动媒体输出数，并在结束后检查回落到一路。系统计数不能识别其他应用，需结合输出录音和日志排除干扰。

当前没有连接 Android 设备。下列项目必须保留为待验收项。

- API 26、现代 4 KB 和 16 KB 页设备，实测本地、授权下载、在线、第三方和长曲。冷缓存、完整缓存、关闭缓存、弱网及过期链接分别记录查询、范围请求、计费记录和接管后是否重播。
- 在扬声器、耳机和蓝牙 A2DP 上录制输出，检查首尾、双轨相位、低频交换、削峰、卡顿、爆音和速度恢复。切换输出设备、音频焦点、来电、锁屏、后台播放与暂停恢复时排查孤立音轨。
- 用 Android Auto 真车或 DHU 和蓝牙媒体按键在中点前后操作暂停、跳转、下一首、随机、重排和单曲循环。核对队列槽位、媒体会话、歌词、封面、历史和通知是否只切换一次。
- 比较关闭、固定、智能和仅响度均衡时的首声延迟、解码器占用、内存峰值、温升、耗电、网络字节及实际声学重叠。检查安全模式能否正常播放并避免额外分析。
