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

### 优化构建

`./gradlew :app:assembleOptimized` 启用代码和资源压缩，使用独立签名。请在本机的 `~/.gradle/gradle.properties` 设置 `coda.optimized.storeFile`、`coda.optimized.storePassword`、`coda.optimized.keyAlias` 和证书指纹 `coda.optimized.sha256`。密钥密码与密钥库密码不同时另设 `coda.optimized.keyPassword`。请勿把凭证提交到仓库。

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
