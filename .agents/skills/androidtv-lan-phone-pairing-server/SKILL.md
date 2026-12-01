---
name: androidtv-lan-phone-pairing-server
description: 在 Android TV 应用内嵌 HTTP 服务做手机扫码配对与局域网点歌控制时使用。
tags: ["androidtv", "nanohttpd", "lan", "配对", "安全", "自习"]
---

# Android TV 局域网配对服务（内嵌 HTTP + 手机网页）

本技能规定“电视进程内起一个 HTTP 服务，手机扫码后用浏览器控制点歌/播放/数据源”这件事的协议层与安全边界：认证只在协议层做一次、错误码与中文文案固定映射、端口与前台服务生命周期显式处理。
它**不做**公网暴露/端口映射（明确要求“请勿将端口映射到公网”）、**不做**长连接推送（手机端是 2 秒轮询 `/api/state`），也**不负责**播放引擎与曲库语义本身。

## 何时使用 (When to Use)

触发场景：

- “手机扫码控制电视点歌 / 电视显示配对二维码”
- “内嵌 NanoHTTPD / 起个本地 HTTP 服务给手机用”
- “Android 14 上 `startForeground` 报前台服务类型缺失”
- “手机页面能不能配置 WebDAV / SMB 数据源”
- “配对 token 该放 URL 参数还是请求头”

不要用：

- 需要 Media3/Chromecast 之类的标准投屏协议（本技能是自己写的私协议）；
- 需要在手机端离线缓存曲库（只做在线查询与下发）；
- 需要进程被杀后仍可访问（服务随进程结束，`START_NOT_STICKY`）；
- 需要跨公网访问与证书/TLS 终结。

## 工作流程 (Procedure)

1. **协议层与 Android 解耦**：`data` 模块放纯 JVM 可测的协议层，Android 侧只注入依赖。
   - `data/build.gradle.kts` 加 `implementation(libs.nanohttpd)`；二维码渲染在 `app` 模块加 `implementation(libs.zxing.core)`。
   - `fun interface LanActions { suspend fun execute(method: String, path: String, query: Map<String, String>, body: JsonObject): JsonElement }`
   - `class LanHttpServer(port: Int, @Volatile private var token: String, private val actions: LanActions, private val asset: (String) -> ByteArray?) : NanoHTTPD(port)`

2. **Token 只在请求头，绝不进 query**：手机页从二维码 URL 的 **fragment** 取配对信息，再以 `Authorization: Bearer <token>` 访问。
   - 比较用定长常量时间：先 `supplied.length != token.length` 直接 401，再 `MessageDigest.isEqual(supplied.toByteArray(), token.toByteArray())`。
   - 生成：`ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }`（64 位十六进制）。
   - 失配文案固定为“配对已失效，请重新扫描电视二维码”（HTTP 401）。

3. **交叉站请求与静态资源白名单**：
   - `GET` 且 `session.uri in ASSETS`（`"/" -> index.html`、`"/app.js"`、`"/style.css"`）走静态资源，MIME 按扩展名判（`.js` → `application/javascript`，`.css` → `text/css`，其余 `text/html`）。
   - 非 `/api/` 前缀一律 404；`origin != null && origin != "http://${session.headers["host"]}"` → 403“不允许跨站请求”。

4. **请求体边界写死数字**：
   - `content-length` 必须在 `0..128L * 1024`，超限 → 413“请求不能超过 128KB”；
   - 出现 `transfer-encoding` → 400“不支持分块请求”；
   - 按 `length` 手动读满缓冲区，`n <= 0` 抛“请求正文不完整”；
   - 正文必须是 JSON 对象（`as? JsonObject`），否则 400。

5. **并发与超时**：`private val slots = Semaphore(6)`，`tryAcquire` 失败直接 503“请求过多，请稍后重试”，`finally { slots.release() }`；业务调用包在 `runBlocking { withTimeout(30_000) { actions.execute(...) } }`，超时映射 408“操作超时，请检查电视状态”。

6. **异常→状态码固定映射，不回显内部信息**：
   | 异常 | 状态码 | 文案 |
   | --- | --- | --- |
   | `LanApiException(status, msg)` | 自带 status | 自带 msg |
   | `TimeoutCancellationException` | 408 | 操作超时，请检查电视状态 |
   | `IllegalArgumentException` | 400 | 请求参数无效，请检查填写内容 |
   | `IOException` | 500 | 连接或读取失败，请检查数据源与电视网络 |
   | 其它 `Exception` | 500 | 操作失败，请在电视端检查状态 |

   400 一律用固定文案，不要把 `e.message` 透传出去（会泄漏文件路径与内部字段名）。

7. **安全响应头每条响应都加**：`Cache-Control: no-store`、`Referrer-Policy: no-referrer`、`X-Content-Type-Options: nosniff`、`Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'`。

8. **端口必须回退，不要假设 8765**：`for (port in 8765..8775)`，每个候选 `candidate.start(10_000, true)`，`IOException` 就 `candidate.stop()` 试下一个；全失败 → 状态填“8765–8775 端口均不可用，请停止占用端口的应用后重试”并 `context.stopService(...)`。成功后用 `requireNotNull(opened).listeningPort` 记录**实际**端口。

9. **前台服务类型与权限齐套**（Android 14 起缺一即抛异常）：
   - Manifest：`FOREGROUND_SERVICE_CONNECTED_DEVICE`、`ACCESS_NETWORK_STATE`（+ 需要的 `CHANGE_NETWORK_STATE`）；`<service android:name="com.music2ktv.data.lan.LanService" android:exported="false" android:foregroundServiceType="connectedDevice" />`。
   - `ServiceCompat.startForeground(this, 1002, notification, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)`；`onCreate` 里先建通知渠道（`IMPORTANCE_LOW`）再启动，`onStartCommand` 才 `controller.open()`，返回 `START_NOT_STICKY`。
   - `ContextCompat.startForegroundService` 抛 `IllegalStateException` → 状态填“请在电视应用前台开启手机点歌”。

10. **网络地址动态刷新**：注册 `ConnectivityManager.NetworkCallback` 的 `onAvailable` / `onLost` / `onLinkPropertiesChanged`，统一 `scope.launch { refreshAddresses() }`，只取 `Inet4Address`；地址列表变化才更新二维码（多网卡时 UI 提供“切换网络地址”，按索引轮换）。

11. **重置配对即时生效**：`resetPairing()` 生成新 token → `server?.replaceToken(token)`；`token` 字段必须 `@Volatile`（被 HTTP 线程读、主线程写）。旧页面下一次请求即 401。

12. **手机页资源放 assets 并用原生规范**：`app/src/main/assets/phone/{index.html,app.js,style.css}`；`viewport-fit=cover,interactive-widget=resizes-content`，输入框 `font-size:16px`，hover 只在 `@media(hover:hover) and (pointer:fine)`，`env(safe-area-inset-*)` 补齐安全区，`:active` 100ms `scale(.97)` 反馈。

13. **接口面见 `references/lan-api-surface.md`**：路径、方法、参数约束与本地数据源校验规则集中在那里，新增接口先改表再写代码。

## 陷阱 (Pitfalls)

- **把 token 放 query string**（`?token=...`）：会进浏览器历史、Referer 与任何中间日志。修正：二维码只带 fragment，接口只认 `Authorization` 头。
- **用 `==` 或 `equals` 比 token**：长度不同会短路、逐字节比较有时序差异。修正：先比长度，再 `MessageDigest.isEqual`。
- **只做 CSP 不做 Origin 校验**：同局域网的另一网页仍可用用户浏览器发起请求（token 在前端就可见）。两道都要有。
- **信任小写响应头名**：`session.headers["authorization"]`、`["content-length"]`、`["host"]` 都要按小写取（NanoHTTPD 的 map 是大小写敏感实现，别自己造 key）。
- **把 `e.message` 直接回给手机端**：会泄漏 `canonicalPath`、内部字段名与堆栈要点；400/500 用固定文案。
- **假设端口 8765 可用**：本次实现前就写了 8765–8775 回退，否则用户装了其它占用 8765 的应用后手机页永远打不开，且报错看不出原因。
- **前台服务类型只写在代码不写 manifest**：Android 14 直接抛 `MissingForegroundServiceTypeException` / `SecurityException`，表现为点“开启手机点歌”立刻失败。
- **`/api/state` 直接读播放器状态而不切主线程**：Media3 状态读取要在 `Dispatchers.Main.immediate` 上做，否则偶发不一致；控制类指令同理。
- **改完一处就按旧行号继续 PUT 行锚点编辑**：本轮 `PUT 94.=94` 插在已改过行号的文件上，把 `put("volumes", ...)` 写进了 `/api/control/` 分支，还留下 `it.rootPath` 与 `it.path` 两行同时存在的冲突。判据：`./gradlew` 报 `unresolved reference: rootPath`，或读回文件看到同一逻辑出现两行。修正：每次按行号编辑前先 `Read` 取当前锚点，改完立刻 `Read` 目标区间回读。
- **本地数据源路径不做 canonicalPath 校验**：手机端可以传 `../` 逃出已授权卷根。必须先 `File(body.text("path")).canonicalPath`，再 `require(volumes().any { root == it.path || root.startsWith(it.path.trimEnd('/') + "/") })`。
- **数据源密码回给列表接口**：`/api/sources` 只返回 `id/name/type/songCount/error` 与卷列表，密码只用于连接测试并走 Keystore 加密保存。

## 验证 (Verification)

三条同时成立才算完成：

1. `./gradlew ktlintCheck lint testDebugUnitTest assembleDebug` 退出码 `0`；协议层用真实 socket 的用例覆盖：无/错 token → `401`、`Origin` 不符 → `403`、body `>128KB` → `413`、带 `Transfer-Encoding` → `400`、并发超过 6 → `503`、业务超时 → `408`。
2. 电视开启服务后二维码 URL 形如 `http://<ip>:<port>/#<token>`，手机 `/api/songs?q=<关键词>` 返回 `200` 且服务端日志/URL 中不出现 token 参数；点“重置配对”后旧页面下一次请求得到 `401`。
3. `adb shell dumpsys activity services com.music2ktv` 输出里 `LanService` 为前台服务且类型是 `connectedDevice`，关闭开关后该服务条目消失、端口不再监听。
