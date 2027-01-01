# 为 Coda Android 贡献代码

欢迎提交修复、改进文档或反馈问题。开始前可以先[搜索已有讨论](https://github.com/FeoEarth/CodaAndroid/issues)，确认是否有人正在处理同一问题。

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

首次编译需要下载 Gradle 和依赖。应用 ID 默认为 `org.feoearth.coda`，与发布页 APK 的 `app.coda.android` 不同。两者可以并存，音乐库、账号和设置各自独立。调试应用时请确认打开了正确的图标。

### 检查与测试

```bash
./gradlew :app:lintDebug :app:testDebugUnitTest :app:testOptimizedUnitTest
```

普通测试覆盖 Android 7 及以上。检查 Android 6 兼容性时，请单独运行支持 API 23 的 Robolectric 版本。核对 LX 上报时可只运行下面的第二条命令。

```bash
./gradlew -Pcoda.testMarshmallow=true :app:testDebugUnitTest --tests '*LegacyPlatformTest'
./gradlew :app:testDebugUnitTest --tests '*PluginLifecycleTest.lxPlayback*'
```

网页登录测试使用 Node.js 内置测试框架。电视遥控测试另需 Playwright 与 Chromium。设置 `CHROMIUM_PATH` 可指定本机浏览器。

```bash
node --test tools/test-login-page.cjs
node --test tools/test-tv-companion.cjs
```

### 优化构建

`./gradlew :app:assembleOptimized` 启用代码和资源压缩，使用独立签名。请在本机的 `~/.gradle/gradle.properties` 设置 `coda.optimized.storeFile`、`coda.optimized.storePassword`、`coda.optimized.keyAlias` 和证书指纹 `coda.optimized.sha256`。密钥密码与密钥库密码不同时另设 `coda.optimized.keyPassword`。请勿把凭证提交到仓库。

### 发行包与对应源码

从目标版本的 Git 标签或发行页所附 `-source.zip` 的解压目录运行 `./gradlew :app:assembleRelease`。该任务对代码和资源进行压缩，在 `app/build/outputs/apk/release/` 生成 `app.coda.android` 的未签名通用 APK。源码包构建没有 Git 元数据，关于页会省略提交号。需要自行安装时，使用自己的密钥和 Android SDK 的 `apksigner` 签名，或按上文构建可与正式版共存的 Debug 或 Optimized 版本。请保管好自己的密钥，证书不同的 APK 无法覆盖安装。

正式版和 Beta 版由发布者使用同一证书离线签名。只有包名和证书均匹配时，应用才会访问本项目的公开发行列表。版本标签使用 `v<版本名>`，安装包使用 `Coda-Android-v<版本名>-<构建号>.apk`。正式更新只比较构建号，忽略草稿、预发行版和独立模块。应用不会自动获取或安装新 APK。

CI 工作流在拉取请求或手动触发时执行编译、Lint、自动化测试与未签名构建。发行步骤如下。

1. 从干净的发行提交构建通用 APK。签名后核对包名、版本名、构建号与证书，使用 `git archive --format=zip` 导出同一提交的完整源码，目录前缀为安装包文件名去掉 `.apk` 后加 `/`。
2. 创建指向该提交完整 SHA 的发行草稿。正式版使用 `vX.Y.Z` 或 `vX.Y.Z.P`，测试版使用 `vX.Y.Z-beta.N` 或 `vX.Y.Z.P-beta.N`（N 从 1 开始）并勾选预发行。附上 APK、同名的 `-source.zip` 和 `SHA256SUMS`。校验文件按 APK、源码包的顺序用 `sha256sum` 生成。
3. 将同一提交的轻量标签 `v<版本名>` 推送到仓库。Release 工作流会核对标签与预发行标记、构建信息、签名、校验和、版权声明及源码内容，全部通过后才发布草稿。只有正式版会更新最新版本链接。可用 `tools/verify-release.sh <标签> <附件目录>` 在本地执行相同的校验。

调试构建与验证源码均无需发布者的签名密钥。

## 代码与文档

| 关注点 | 入口 |
| --- | --- |
| 应用与界面 | [Kotlin 源码](app/src/main/java/org/feoearth/coda) · [资源与翻译](app/src/main/res) |
| 测试 | [单元测试与 Robolectric](app/src/test/java/org/feoearth/coda) · [设备测试](app/src/androidTest) |
| 插件 | [平台注册](docs/platform-host.md) · [包格式和校验](docs/plugin-packages.md) · [运行时](docs/plugin-runtime.md) · [权限和网络](docs/plugin-network.md) |
| 原生模块 | [QuickJS](quickjs/README.md) · [iCloud Drive](icloud/README.md) · [AutoMix](AUTOMIX.md) |

## 提交变更

1. 从最新的 `main` 创建工作分支，尽量让一次提交解决一个问题。
2. 修复缺陷时，说明如何复现，能用自动化测试覆盖的行为请补上回归测试。涉及界面时，检查窄屏、深色模式和中英文文案。
3. 在拉取请求中写明实际运行的检查、结果和未覆盖的场景。插件、录音样本或网络配置缺失时，部分测试可能会跳过。插件测试的准备方法见[样本说明](docs/plugin-packages.md)。
4. 提交前用 `git diff --cached` 检查文件。不要包含签名材料、账号数据、授权链接、私人音乐文件或未经清理的日志。引入第三方代码或素材时，请保留许可证和来源说明。

[返回首页](README.md) · [日志与诊断](DIAGNOSTICS.md) · [隐私说明](PRIVACY.md)
