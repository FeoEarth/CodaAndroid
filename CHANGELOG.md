# Coda Android 更新日志

[正式版](https://github.com/FeoEarth/CodaAndroid/releases/latest) · [全部发行版](https://github.com/FeoEarth/CodaAndroid/releases) · [安装与校验](README.md#安装与升级)

以下按版本列出公开发行的应用。日期采用 UTC。版本标题链接到对应的 APK、源码和校验文件。应用内更新只提示构建号更高的正式版，Beta 需手动下载安装。

## [0.1.8 Beta 5](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.5) · 构建 22 · 2027-01-01

### 修复 LX 听歌记录

- 修复 [#8](https://github.com/FeoEarth/CodaAndroid/issues/8)。用 LX 自定义音源播放网易云歌曲时，开启「上报听歌记录」后，宿主会把播放开始、结束和进度按原曲 ID 交给网易云插件。匹配到其他平台的音频时也沿用原曲 ID。
- 原平台或上报权限已关闭、账号已失效、播放资源未通过校验时不发送新记录。试听、本地、离线和时长不匹配的音频继续排除。详见[隐私说明](PRIVACY.md)。

### 电视与手机互联

- 支持 Android TV 和 Google TV。可用方向键浏览音乐库、操作队列和切换全屏歌词。在「设置 → 电视显示与遥控 → 播放时退出」选择每次询问、回到桌面继续播放或停止播放并退出。
- 手机 Coda 配对后，可遥控电视、输入文字，在手机和电视之间接续播放。同步账号、安装插件和调整权限需在电视端确认。
- [浏览器遥控](DEVICE-INTEGRATION.md#用手机浏览器控制电视)支持触控板、触控指针和空中指针。请在可信局域网内配对。电视模式默认开启局域网互联，可在电视设置中关闭。

### 兼容性与性能

- 最低系统要求从 Android 8.0 降至 Android 6.0，适配旧系统的播放、桌面歌词、快捷方式和小组件。独立网页登录需要 Android 7.0 及以上系统和具备隔离能力的 WebView。
- LX 音源优先响应播放请求。只在实际使用离线文件后更新最近播放时间，减少索引写入。收藏和最近播放列表改为单独保存，升级后可继续读取原有数据。

## [0.1.8 Beta 4](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.4) · 构建 21 · 2026-12-25

- 更新 OkHttp、Bouncy Castle 和 Apache HttpCore5。音源直连与歌词请求统一拦截受影响的 eMudhra 中间证书。
- 为内置 QuickJS 补入七项安全与稳定性修复。应用更新检查和发行校验增加四段版本号支持。

## [0.1.8 Beta 3](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.3) · 构建 20 · 2026-12-25

- 修复自动播放资源失效后无法重新选源的问题，重试时遵循当前的音源模式（[#5](https://github.com/FeoEarth/CodaAndroid/issues/5)）。
- 歌名使用不同文字时，可用主唱和专辑补充搜索，并核对时长、版本及录音标识（[#3](https://github.com/FeoEarth/CodaAndroid/pull/3)）。

## [0.1.8 Beta 2](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.2) · 构建 19 · 2026-12-23

- 改善播放缓冲提示、歌词控件和横屏操作。桌面新增黑胶唱片小组件，听歌报告刷新时保留所选时段。
- 修复透明代理环境下插件下载可能被误拦截的问题（[#2](https://github.com/FeoEarth/CodaAndroid/issues/2)）。

## [0.1.8 Beta 1](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.8-beta.1) · 构建 17 · 2026-12-22

- 新增可拖动、锁定和逐字高亮的[桌面歌词](DEVICE-INTEGRATION.md#桌面歌词)。
- 横屏播放器支持拖动定位。调整平板、折叠屏与分屏布局，改善歌单和收藏操作。

## [0.1.7 正式版](https://github.com/FeoEarth/CodaAndroid/releases/tag/v0.1.7) · 构建 15 · 2026-12-25

- 安全维护更新，包含网络依赖更新、TLS 证书拦截与 QuickJS 修复。版本名仍为 0.1.7，可在「设置 → 关于」核对构建号。
- 构建 15 替代构建 14，最低系统要求仍为 Android 8.0。[构建 14 源码](https://github.com/FeoEarth/CodaAndroid/tree/2c471e24bbce916a4dc9d60aa2fe1a6564856287)保留供旧版核对。
