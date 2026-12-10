# 缓冲与更新独立审查退回修复

## 范围与验收

本轮修复 R1–R5、U1–U3，并补 T1–T4 所需验证证据。保持原已批准方案、单 writer 与维护协议、现有 SDK/AGP 版本。当前步骤明确要求最终在现有分支提交，禁止 push/PR/Release。

## 已确认方案

- R1：活动身份锁与提交通知锁互不嵌套，通知代次避免锁外检查漏唤醒。
- R2：仅在上游 open/read 边界识别 Seek 引发的预期取消；真实服务端/缓存写入与尾片提交错误不能吞掉。排空整轮后重选需求。
- R3：Call 绑定至 body 关闭；操作身份保护状态，旧 owner 真正退出并清理后才允许重试。
- R4：engine 单调时钟总预算，为 API/Web 直连预留时间，每节点正文和重定向共享窗口。
- R5：下载只到 ReadyToInstall，显式安装或当前权限返回意图才能启动系统界面。
- UI：固定 Material 缩放为 1，绘制层接管门控；退场分支/返回键受 active 门控；更新说明提供遥控器入口。
- T1：移除全局测试源码忽略，保留回归测试。

## 验证状态

交付状态文档：art_01M9B0NP9BJ1Z0249Z6BW9D17M（核心修复）与 art_01M9AJ17S35YCM69N4K5HXB1T9 v2（界面动效与完整门禁复测）。

- 完整 Gradle 门禁已通过（`JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug`）：修复了 `PlaybackCacheConcurrencyTest` 在 Android `android.jar` 编译期缺少 `ManagementFactory` 符号问题（改用 `ThreadMXBean`/`ThreadInfo`/`LockInfo` 公开接口反射），全仓 12 个测试类共 **90/90 项全部通过**（`:engine:test` 31/31，`:data:testDebugUnitTest` 59/59，含 15 项 `UpdatePipelineTest` 网络端口用例、31 项真实 `ApkVerifierTest`、11 项 `SongPrefetcher` 并发/Seek 用例及 2 项真实 `PlaybackCache` 锁序用例）；`ktlintCheck`、`lint` 与双 ABI Debug APK 构建均全绿。
- TV（`emulator-5556`，1920×1080@320dpi）与手机横屏（`emulator-5558`，2400×1080）实测：已核验 U1（关闭「界面与背景动画」后零过渡直切且保留静态 1.06× 焦点缩放与键盘 `KeyCap` 正常层叠）、U2（点歌歌手子浏览 `Crossfade` + 单次返回键回退分类无幽灵焦点）、全站对齐与 Toast 避让、队列置顶焦点搬迁、KTV 三类浮层与单次返回键收起、手机横屏沉浸式全屏，`logcat` 零异常；`aapt2` 核验 Debug APK 已正确声明 `REQUEST_INSTALL_PACKAGES` 与 `com.music2ktv.fileprovider`。
- 上述 31 项 `ApkVerifierTest` 直接执行生产判断，但包与证书来自 PackageManager shadow；真实包的解析和系统安装另由下述设备记录验证。

## 第三轮设备复核与接棒

- 核心证据见 Kettu 文档 `art_01M9CAKTE6SMGAPNG7CW3NZBHA`。代码提交 `03a7acc`，对照 `36febb1`，无 push/Release。本轮只补证；未修改生产代码，沿用上一节的完整门禁。
- A 已完成：同一台 Android TV API 34 模拟器、同一首 `Alone.flac`，新旧各三轮播放磁盘冷缓存。中位有效载荷吞吐 409.9 → 1,053.9 KiB/s、音频时钟首次推进 3.863 → 2.260 s、整曲落盘 52.050 → 20.244 s。并发 Seek、暂停回填、切歌及维护复测完毕；末态无残留 writer / cache / KeyGates。修复版首次应用载荷回调至首片提交 82 / 145 / 147 ms；历史网络 TTFB + 203 ms 仍高于 200 ms，二者不同口径。
- B 已完成：同签名隔离 APK 在设备下载并经系统 PackageManager 校验，后台进入 KTV 后保持播放；拒绝未知来源权限不启动安装器，允许返回只启动一次，取消后普通返回没有重复启动，第二次明确点击才覆盖安装 code 6 → 7。错误包名、签名和截断文件都未进入安装器。
- C 交接 UI 步骤：TV 的 160 dp 长说明已验证焦点、上下滚动、底部退出至按钮和关闭后焦点恢复。手机横屏仍需在真实触屏路径滑到最后一项并检查关闭行为；可用同一隔离更新宿主（路径和摘要见证据文档），完成后删除该临时宿主。实体低端 TV GPU 帧率未测。待 C 与独立复核结束后归档本文。
- 凭据与隔离：两个播放器测试包均删除自己的测试数据源；测速目录、脚本、凭据资产与本机含凭据 APK 已清理。设备回执确认只剩正式包 `com.music2ktv`，三隔离包均已卸载。

## 第四轮：HTTP 分段与忽略 Range 的降级

- 第三轮独立复核已确认 A/B/C 设备证据。手机与 TV 长说明分别滚至 2801/2801、2112/2112，关闭后交互恢复。核心证据见 `art_01M9CAKTE6SMGAPNG7CW3NZBHA`，界面证据见 `art_01M9AJ17S35YCM69N4K5HXB1T9` v3。
- 约束：当前连续空洞由已提交 span 界定。主流向 HTTP 传首段排他终点，辅助流与单流按各自分段/空洞终点发 GET。确认 206 才可开启辅助流。首响应是 200 且未放行辅助流时，主流另取剩余空洞的写锁，在锁保护下复用同一正文。关闭数据源、提交尾片后才释放写锁；Seek 和取消仍使用既有排空协议。
- `SongPrefetcherParallelTest` 对真实 MockWebServer 请求和 OkHttp 正文字节计数。8 MiB 返回 206 时恰好 3 个不重叠 GET；已缓存岛两侧仅请求空洞；6 MiB 返回 200 时仅 1 GET、消费 6 MiB。三个用例均比对完整磁盘缓存内容，均在修复前失败、修复后通过。
- 指定 `Alone.flac`（21,847,615 B），用紧邻修复前版本与本版的生产回填链在宿主机上交替测三轮。每轮均为 4 个 206。HTTP 请求范围长度之和 55,933,180 → 21,847,615 B；两版均实际消费一个文件的字节，六份缓存 SHA-256 一致。本轮中位 508.2 → 531.9 KiB/s；该对照与上轮 TV 播放 E2E 的绝对速率分开记录。
- 指定 JDK 17 完整 Gradle 门禁通过：12 类 92/92（engine 31、data 61），无失败、错误或跳过，app/data lint 无 Error，双 ABI Debug APK 已构建。测速用私有目录已清理。本轮仅待工作流独立复核。
