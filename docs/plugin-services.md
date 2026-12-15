# Android 插件签名与交互登录

## 使用步骤

1. 先核对插件来源与声明。首页或搜索因签名服务失败时可点「服务配置」，也可从「设置 → 插件 → 对应插件」进入。插件原请求地址只用于匹配路由。
2. 优先显示已保存的地址。首次使用时可选智能优选、清单建议或手动填写的公网 HTTPS 地址。在同一页核对目标、令牌、匿名请求和当前账号授权，保存后生效。签名服务可看到账号请求中包含的会话 Cookie，只应授权可信服务。
3. 选择已核验的迁移服务时，可留空使用插件随附的服务令牌。若服务另行要求自定义令牌，可填写裸令牌或带一个 Bearer 前缀的值。若服务返回 401，先区分未提供令牌与令牌未被接受，再向该服务提供方核对。没有公开可用令牌的保证。检查 TLS 连接只验证连接和证书。
4. 在设置首页选择账号和登录方式。入口取决于当前插件注册的 `auth@1` 成员。短信仅在点击发送时请求，支持系统自动填充，不读取收件箱。网页会话需要网页权限，插件交换令牌还需网络权限。可编程交互登录需要单独授权，首次安装时可以直接选择。

## 登录窗口与会话

`auth@1.sendSmsCode`、`smsLogin` 和 `webLogin` 的调用上限为十分钟，包含网页交互等待时间。其他能力保持原预算。发短信可返回空值或 `{ resendSeconds }`，未提供间隔时等待 60 秒。发送、验证及提交使用同一临时会话。关闭登录或切换方式时，宿主调用插件实际提供的 `cancelLogin` 并收回临时权限。

`openWebSession` 仅限用户主动发起的登录。宿主检查 HTTPS 入口和完成条件，根据浏览器能力选择下列方式。切换方式、取消或超时会结束本次会话。登录结果还需插件验证并保存账号。

| 条件 | 处理方式 |
| --- | --- |
| OAuth 使用 HTTP 回环回调 | 先监听指定的本机回环地址和端口，再启动 Custom Tabs 或系统浏览器。监听仅限本次登录，不需要放开插件的 HTTP 或内网权限。 |
| OAuth 使用支持的应用回调或 HTTPS 回调 | 优先使用 Auth Tab。若系统能将回调交还本应用，也可使用 Custom Tabs 或系统浏览器。浏览器使用自己的会话，宿主不读取其 Cookie。 |
| 需指定 User-Agent、提供或获取 Cookie、手动验证，或外部浏览器无法交回结果 | 用户确认后使用带独立配置文件的 HTTPS WebView。设备内核缺少所需隔离能力时无法使用此方式。 |

OAuth 授权码流程应提供唯一的 `redirect_uri` 和非空 `state`，并在 `finish.urlPrefix` 声明对应回调，例如 `http://127.0.0.1:5588/login?`。宿主精确核对本次会话的协议、主机、端口、路径和 `state`。只接收一次包含 `code` 或 `error` 的有效回调，原样交给插件。重复参数、令牌字段及过期回调不能完成授权。端口占用、授权取消或会话丢失后需重新发起登录。

外部回调使用插件原有的重定向地址。应用注册了 `coda://oauth`，路径仍须与当前授权请求完全一致。其他自定义 Scheme 需要浏览器支持 Auth Tab。HTTPS 回调需要站点通过浏览器的应用归属验证，或由 Android 将已验证的 App Link 分派给当前应用。本构建没有声明接管第三方网站的域名。验证失败时，用户可以确认改用隔离登录页。

回环监听最多等待 270 秒。浏览器显示已收到结果后，可关闭标签页返回 Coda。页面收到回调只表示授权结果已送达，账号仍需完成令牌交换和资料校验。Coda 不保存浏览器的完整授权地址或 PKCE 验证值，进程被系统清理后需要重新发起登录。

插件完成授权码交换后可能继续请求账号资料。若后续带 Bearer 凭据的请求或宿主补查资料时遇到临时网络故障，登录弹窗可显示「继续验证」。只有可安全重试的读取和确认尚未发出的 POST 能进入此状态。用户可在原登录调用的时限内继续，单次等待上限两分钟，最多继续三次。重试仍核对当前账号、插件及网络授权，不会重交授权码。待验证状态仅在当前登录会话内存中保留。关闭窗口、切换平台或方式、超时、插件停用及进程退出都会结束会话。资料确认后，宿主通过原有加密存储保存账号，后续由插件恢复会话。

独立 WebView 使用系统内核处理站点的表单、重定向和验证资源。网页加载不会为插件增加网络授权。只有获准的地址能提供登录结果，导出的 Cookie 限于 `finish.cookie` 指定的名称。仅设置 `finish.button` 时由用户确认验证步骤，按钮不能代替平台的登录校验。可编程的 `coda.ui.openPage` 继续使用下文的[页面隔离](#页面隔离)规则。

`openExternal` 用于打开外部链接，打开浏览器本身不能完成登录。真实浏览器能力、平台风控和设备内核兼容性仍需真机复验。

## 智能优选

宿主的[本地推荐表](../app/src/main/res/raw/signing_recommendations.json)将 `sodam@1` 和 `https://api.qishui.com/` 配对，推荐 `https://signer.lingchuanbio.com/sign`。匹配要求协议、主机、端口和路径一致，与插件 ID、版本、原始请求地址及清单建议地址无关。没有匹配时保留手动配置入口。

推荐表在本机提供地址建议和经过核对的服务迁移摘要。不会在后台测速、签名或自动授权。已保存的服务不会跟随推荐表变更。移除服务后可以重新看到推荐，但原授权和令牌不会恢复。签名失败时停止本次请求，不会把数据转交其他服务。

[SodaM 默认配置及迁移规则](https://github.com/sodahub-org/sodam/blob/6895b29ac7ad6c83ef66d0ffe65d69a1be5fd057/crates/sodam-core/src/config.rs#L1258-L1261)确认原明文调度地址到新 HTTPS 地址的同服务迁移。原始 1.1.1 插件提供相同的客户端凭据。选择推荐服务并授权当前账号后，通常无需手填。只允许匿名搜索不会授权听歌模式。登录、TLS 检查、服务授权和平台业务接受请求是不同阶段。

内置迁移规则以换行符连接协议、目标、原始分派地址、已批准的完整 HTTPS 接收地址，按 UTF-8 计算 SHA-256 得到 `routePin`。在相同输入后追加换行和原始 Bearer 头计算 `credentialPin`。规则只能来自应用资源，插件不能声明。两项校验均通过才按需构造该服务的请求头。宿主不附带令牌明文，不从脚本文本提取令牌。自定义令牌始终优先，被拒绝后不改用随附令牌。用户可选择恢复默认。相同授权范围收到 401 后阻止重复发送，修改凭据或地址后可再试，新进程重新核验。服务配置变化只重试受影响的首页请求。

[SodaM 兼容协议文档](https://github.com/sodahub-org/libresoda/blob/b60422e7f49b28ba9d9851e73aa92d79661d9c72/docs/SIGNER-SERVICE.md)描述了可选的 Bearer 认证。具体服务是否接受某个令牌由运营方决定。请求被拒后不自动重放签名或切换服务。

## 协议和授权

以下字段是 Android 扩展。插件作者可以在 `plugin.json` 顶层声明，例如

```json
{
  "android": {
    "services": [
      {
        "id": "catalog",
        "source": "demo",
        "protocol": "http-signature@1",
        "route": "https://api.example.org/sign",
        "target": "https://api.example.org/search"
      }
    ],
    "interactiveLogin": true
  }
}
```

`source` 必须属于本包，`route` 与 `target` 的主机必须在清单范围内。可选的 `endpoint` 是建议的公网 HTTPS 服务地址。每个包最多 16 项，服务 ID 和路由不可重复。格式、协议或声明不符会拒绝安装。服务路由只有精确匹配的 POST、`cookies: false`、`redirect: "manual"` 和 JSON 正文可以进入签名处理。禁止上传、重定向以及把同一路径附带其他查询交给普通网络层。外层只接受 Content-Type 和可选的 Authorization。外层请求头重新构造，随附令牌仅适用上述严格绑定的迁移规则。宿主按当前安装、批准摘要、来源、协议、目标、账号和授权修订检查，重建仅含必要请求头和此服务令牌的出站请求。目标主机必须已获普通网络授权。外部服务只获得该端点的独立授权，不会加入 API 主机范围。

两个协议都使用以下字段顺序，按 `JSON.stringify` 输出紧凑 UTF-8 字节。示例

```json
{"url":"https://api.example.org/search?q=music","method":"GET","body":"","headers":{},"ts_ms":1760000000000}
```

- `http-signature@1` 限定声明的 HTTPS 路径，查询键限 `q`、`cursor`、`count`，不可重复。匿名请求限 GET、空正文和空请求头。账号请求可用 GET 或 POST，唯一内层请求头为与当前插件登录字段 `cookie` 完全一致的 `Cookie`。服务响应只向插件返回可打印的 `signature` 字符串。
- `sodam@1` 的 `target` 为平台 HTTPS 根地址。允许特定搜索和账号业务路径。检查设备参数、时间戳、请求方法、请求头、当前账号规范化 Cookie、写入字段及正文摘要。响应只提取 `x-helios`、`x-medusa` 和可选的 `ms_token`、`a_bogus`。
- 已发布的无扩展单来源包使用受限兼容识别。仅扫描校验后的入口脚本，最大 2 MiB。根据 SodaM 信封、请求调用位置和唯一的字面量地址推断分派条件，不推断授权或出站地址。没有匹配或存在歧义时不代理。不允许直接向 HTTP IP 地址发请求。脚本重写、混淆或新协议可能需要显式声明或新增协议实现。
- 其他可选成员包括 `playback.audio@1.previewOnly` 和 `mutations@1.playlistInsertion = "append"`。前者限制为手动、前台、最长 30 秒试听。后者影响迁移写入顺序，写后仍须回读验证。旧 SDK 试听样例和旧列表追加方式可根据入口脚本特征识别。

同一安装来源与签名身份下，更新后保留完全匹配的服务配置。宿主核对来源 ID、服务 ID、协议、分派地址、被签名目标并固定原有接收地址。新包不会自动启用旧账号。修改同一地址的服务令牌保留已确认的授权，更换地址需重新选择范围，旧令牌不会传给新地址。旧记录中的单一账号授权只迁移给仍存在的对应账号。切换或重新登录同一已授权账号无需重复授权，其他账号仍须单独确认。删除账号、撤销网络权限、停用或转移来源后收回对应授权。

## 页面隔离

`coda.ui.openPage` 仅在用户发起的登录上下文中可用。声明 `ui.web`、`net` 和 `auth@1`，并指定 `android.interactiveLogin`。已有脚本直接引用 `coda.ui.openPage` 也会显示独立授权入口。Android WebView 必须支持独立配置文件和限定来源的 WebMessage。每个登录会话只保留一个页面。页面从隔离空文档启动，绑定到经审核的登录服务地址。`fetchHosts` 最多 16 个精确域名。`evaluate` 支持带参数的异步函数体，`runScript` 仅加载重新校验过的包内 JS。支持读取本次页面 Cookie、显示、隐藏、重建和关闭。页面资源和脚本请求经过宿主验证，浏览器直接联网、文件、内容 URI、任意导航和原生对象桥均关闭。请求桥仅支持受限的文本 GET、HEAD 和 POST，不支持任意网页应用。

`load()` 在原隔离配置中重建文档，保留该页面自己的 Cookie。渲染进程消失后返回 `page-lost`，可再次加载。等待 `close()` 完成后旧句柄返回 `cancelled`。用户关闭 `show({ title })` 展示的验证窗口时向页面派发 `coda:dismiss`，不直接结束账号登录。缺少 WebView 隔离能力时请更新系统 WebView 后重试。

`window.webkit.messageHandlers.codaFetch.postMessage` 返回状态、响应头、正文及地址，仅使用本页面 Cookie，不跟随重定向。Android 继续限制跨域目标、请求体、危险请求头和凭证导出。独立浏览器 OAuth 不使用这个桥。声明了 OAuth 或 Cookie 完成条件时，手动确认按钮不能绕开校验。

## 下载与诊断

订阅下载核对实际长度、大小上限、ZIP、SHA-256（索引提供时）、插件 ID 和版本。长度异常或摘要不一致时只重读一次。索引与文件不同步时，只有对应新包校验成功后才替换该订阅快照。失败保留现有安装，可直接重新读取。诊断区分 `package-length`、`package-hash`、`package-archive`、`package-identity` 等阶段，记录签名请求是否具备令牌、真实 HTTP 状态和脱敏业务码，不输出请求头、签名值、路径或响应正文。

## 原包复核

可将 `CODA_QISHUI_PACKAGE` 指向未经修改的汽水 1.1.0 或 1.1.1 原包，运行 `QishuiPackageTest`。测试用原包脚本和本地响应检查匿名签名、账号凭证边界、搜索、推荐、场景、歌词、取源、收藏、音乐库和登录状态。不会向服务提交真实数据，也不能验证实际签名有效性。

2026-12-13 核对 [coda-plugins](https://github.com/GJY1026/coda-plugins/tree/ad8de9e7771b109a05a9ffed26b87e06619ac439) 和 jsDelivr `@main`，两份索引逐字节一致。索引 SHA-256 为 `5d7dca6e80b47bb1b8b3e5a755fac6faef08de892b6ae3722593a9c7f72fb9d6`。所有样本均无作者签名。下表的内容摘要来自按 SDK 顺序排列的包内文件，不用于宿主准入名单。

| 包 | 版本 | ZIP SHA-256 | 内容 SHA-256 |
| --- | --- | --- | --- |
| bodian | 1.0.1 | `c5ba9a4b911787ff7f23580d38a3cff51cf19cf7e0b630693daf70ba693c09a5` | `cebc7423cfbd1274d53ee79add8bef47106690d17280e1f1faebc18505d6b6ec` |
| kugou | 1.1.0 | `207ab9bae8aa2f217a7d1083b6e6f2e7fa132a203cab3a3fb549448d683b282b` | `a1429164778f38c2c0e95d6dd324cd7e81faf92637b0b7b4b55f10c8b67b2e27` |
| netease | 1.1.0 | `5d1d3adb2084dfe86462c0d597fea4f27029e40b9d09180f5efc3ed43d8414ff` | `a6c929caf96f80eef74d85db18af66c64601c8dca123812404a666107c988c60` |
| qishui | 1.1.0 | `f8507d7a37c5aa7e1465cde1140beda655f549b8ed0b7b4045d3f4542ef7c1d3` | `4850feb63beea0488b3cf98b7443bc33313563cf5896ee4dfe45ce344019bef7` |
| qq | 1.1.0 | `a54ead24e9904ba8a87d4334378933d1267a825b1c59e8d048a0db72359503fb` | `a4b157794291abf56c26040020fcfaf99c3550ef53bf0e322558bf957c73fddc` |

| 来源 | 清单声明的 v1 能力 |
| --- | --- |
| bodian | search、songs、playback.audio、reports、lyrics、auth、library、catalog、recommendations、explore、mutations、coda.home、coda.charts、coda.comments |
| kugou | search、songs、playback.audio、reports、lyrics、auth、library、catalog、recommendations、explore、mutations、coda.home、coda.charts、coda.browse、coda.comments、coda.cloud、coda.stats |
| netease | search、songs、playback.audio、reports、lyrics、auth、library、catalog、recommendations、explore、mutations、coda.home、coda.charts、coda.browse、coda.comments、coda.cloud、coda.stats |
| qishui | search、songs、playback.audio、reports、lyrics、auth、library、catalog、recommendations、explore、mutations、coda.home、coda.charts、coda.comments |
| qq | search、songs、playback.audio、lyrics、auth、library、catalog、recommendations、explore、mutations、coda.home、coda.charts、coda.browse、coda.comments、coda.cloud、coda.stats |

`CODA_PLUGINS_DIR` 指向解包目录，`CODA_SPOTIFY_PACKAGE` 指向未经修改的插件包，`CODA_PLUGIN_SAMPLE` 指向上游 SDK sample。`OAuthCallbackTest` 通过真实回环套接字检查请求边界、超时和取消。`SpotifyPackageTest`、`OriginalPackageLoginTest` 使用 QuickJS 执行插件，以受控网页结果和接口响应检查协议。真机验收仍需核对浏览器、授权结果、账号重启恢复及实际服务的令牌刷新。五包在实际 QuickJS/JNI 下激活、恢复合成登录、退出并发起搜索。汽水原包还走宿主签名分派和 HTTP 构造，出站处以本地响应验证匿名、拒绝、已授权账号和原始正文。扫码验证使用模拟页面和合成结果。独立清单测试覆盖两个签名服务、越权路径、协议和授权失效。未向真实签名商提交数据，也未验证真实登录、平台风控、付费资源、网页组件加载或真机系统行为。
