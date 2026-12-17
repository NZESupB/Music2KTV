# Music2KTV 代理文档索引

## 架构文档
`architecture.md` - 模块划分、依赖版本约束、各子系统设计（数据源/播放与缓冲测速/歌词/固定演唱布局/局域网），修改任何代码前必读
`ui-design.md` - 视觉规范、焦点与遥控器交互、手机触屏（`LocalIsTouch`）约定、各页面布局与设计稿位置，修改界面时必读

## 当前任务文档
`workflow/261208-buffer-update-review-fixes.md` - R1–R5、U1–U3 修复；真实播放器与 APK 安装证据、手机长说明验收交接
`workflow/261204-playback-cache-source-edit.md` - WebDAV 吞吐、可编辑数据源、主页常驻播放器、正常播放/暂停回填与 500MB 磁盘缓存管理；第八轮 F1–F9 维护所有权修复（职责归属表、锁顺序、逐项实现与门禁证据）
`workflow/261201-pr-review-followups.md` - v0.1.0 首次提交前 PR 评审的遗留问题（手机端明文凭据等）与待定方案

## 已归档任务
`workflow/done/261216-list-picker.md` - 电视顶栏与单列点歌、手机扫码和排位语义、请求代次与事务防重复、100 首分批查询；原生手机仍使用侧栏与网格。
`workflow/done/261214-tv-transitions.md` - v0.5.1（versionCode=9）点歌页保留组合、退场停止放置、分类按需订阅。含切页基准、焦点与触控回归及 A55 真机验收边界。
`workflow/done/261106-music2ktv-mvp.md` - MVP Phase 0–8 本地实施与验收记录、关键修复及实体硬件验证边界
`workflow/done/261201-icon-touch-abi.md` - 霓虹玻璃图标与 TV banner、手机横屏全量触控（`LocalIsTouch` / 指针点击 / IME 搜索 / 进度条 seek）、armv8/armv7 ABI 拆分与 CI 校验；含实测结论与未验收边界，v0.2.0 已发布
`workflow/done/261202-phone-ui-playback-polish.md` - 全设备移除首页、触屏返回按钮、点歌多列自适应网格、演唱 `SIDE_COVER` 布局（旋转封面/氛围背景/跳动音符/字号适配）、设置即时自动保存反馈与手机点歌前台自动启动；含触屏右上二维码歌词避让修复、手机横屏/TV 实测与门禁验收记录，已随 v0.2.0 发布
`workflow/done/261203-phone-landscape-singing.md` - 原生手机横屏演唱体验（v0.3.0 / versionCode=4，待合入发布）：手机沉浸式全屏、WebDAV/SMB 实际播放字节单调时钟缓冲测速与展示、固定 40/60 封面歌词氛围布局、全端移除用户模板功能并非破坏迁移 Room v2→v3，含手机 API35 升级/限速/全屏与 TV API34 D-pad 实测记录
`workflow/done/261211-vocal-cut-critique.md` - 消人声现状与调研评判标准：原 `VocalCutDsp` 原理/链路位置、相位梳状抵消实测（人声相对伴奏仅降约 4 dB）、「基本无感觉」六条根因、DSP/AI 两条路线的 KPI 门槛与打分口径、样例音频获取方式；改消人声相关代码必读
`workflow/done/261211-vocal-cut-research-ml.md` - AI 人声分离路线调研：Spleeter/UVR/Demucs/Open-Unmix 代码与权重许可结论、sherpa-onnx（Android AAR 无 Kotlin 源分离封装）、MUSDB18 50 段掩膜分解实测、RTF 与「提前分离写分轨缓存」集成改动面；评估或集成 AI 消人声时必读
`workflow/done/261211-vocal-cut-compare.md` - 消人声方案对比与推荐：DSP（STFT 软掩码、两级 HPSS）与 AI（Spleeter/UVR）在 MUSDB18 50 段同口径对比、加权打分、推荐 Spleeter 提前分离、待用户拍板项、分阶段实施计划与验收标准
`workflow/done/261211-vocal-cut-integration.md` - Spleeter 实装记录：`:vocal` 隔离推理进程、分块互补交叠与精确曲尾、分轨缓存定向回收、Android 7 解压脱糖、静态库许可、API 34 模拟器与 TV 实测数据；已随 v0.5.0 发布，实体 TV 盒子性能与真人试听仍未验收

## 全局重要记忆
- AI 消人声（Spleeter 提前分离）所有权：分块/裁剪/混合等纯逻辑在 `engine.vocal`（`VocalModelBlock` 负责 1024 帧对齐补零并只按真实输出裁剪；`VocalStemWindow` 是不可变内存快照）；推理只在独立进程 `:vocal`（`VocalInferenceService`，Binder 传路径、PCM 走私有临时文件），取消靠终止该 PID 而不是等同步推理结束；`VocalSeparationWorker` 是唯一分轨 owner，`VocalStemStore` 按歌曲 key 定向回收，只有手动全清才清目录；音频线程时间轴必须是「渲染 PTS − 渲染器流偏移」（`VocalAudioSink` 转发 `setOutputStreamOffsetUs`，Media3 初始偏移 10^12 微秒，直接用 PTS 会永久播原唱），下游 AudioSink 保留原始 PTS。改动这段链路时不要绕过 `VocalAudioSink`，也不要在音频线程读盘或装箱。
- `VocalPcmDecoder.Session` 按歌曲独占解码器输入。FLAC 按绝对 PTS 定位，前向缺口留空，超过 4096 帧报错。Android 14 的 MP3 `MediaExtractor.seekTo` 在测试曲中产生了逐块变化的错位，因此 `Mp3FrameClock` 按已读压缩帧数生成时间戳，`Mp3PacketWindow` 复用最近 96 个包，每块结束释放读取句柄。`VocalDecodeWindow` 按绝对采样坐标对齐上下文和重采样。
- `engine.dsp.VocalCutDsp` 仅保留作旧基线，已退出播放链。原带通中置相减的抵消深度受相位响应影响，6 kHz 以上曾提升约 2 dB。消声效果按真值分轨和分带能量评估，口径见 `workflow/261211-vocal-cut-compare.md`。
- WebDAV 播放吞吐：`WebDavFs.RangeSource` 顺序读取必须复用同一响应，只有 seek 才重开；标签/封面/内嵌歌词读取用 `openRandomAccess(...).use { }` 读完即关。不要再退回「每次读取新发一次 Range」，也不要靠加大 `CachedSource` 块掩盖根因。
- 播放磁盘缓存统一走 `PlaybackCache`（Media3 `SimpleCache` + `CacheDataSource`），上限与 LRU 规则只在 `engine.io.DiskCachePolicy`：默认 500MB、单曲大于上限不缓存、当前播放曲目不参与自动淘汰、手动清理保留当前曲目。缓存 key 由 `engine.io.SongCacheKey` 从 `ktv://song/{id}?load=&v=<size>x<modifiedMs>` 派生，忽略加载令牌。
- 缓存写入所有权（当前实现，勿沿用旧描述）：播放器侧用**只读** `PlaybackCache.CacheReadDataSource`——命中已提交跨度就读盘并刷新 LRU 访问时间，缺数据时向 `PlaybackDemand` 登记**实际字节位置**并等待唯一 owner，结构上没有网络工厂，不再使用 `CacheDataSource`/`FLAG_BLOCK_ON_CACHE`、也不在 `prepare()` 前等 writer 就绪。`SongPrefetcher` 是唯一 writer，按"读者需求（已按已提交索引过滤）→ 补洞"选目标，一次响应只读一个连续空洞，`FLAG_ALLOW_CACHE_FRAGMENTATION` + **256KiB** 分片及时 commit。`lockWriteRange` 只在拿到 hole 时返回，取得 cached span 时**绝不** `releaseHoleSpan`。取消只经 `SourceCancellation` 中断底层网络（OkHttp `Call.cancel` / [已脱敏]B socket abort），禁止跨线程 `close` Media3 数据源。
- 维护协议（单一所有权）：`PlaybackCache.beginMaintenanceWindow/endMaintenanceWindow` 先关全局准入，再在窗口内"排空既有 writer → 隔离并等 reader 退出 → 回收 → 复核占用 → 切换数据源 → 提交偏好"，任何一步失败都不改偏好；恢复必须用 `PlaybackEngine.MediaBinding` 不可变快照（media/uri/key/size/mode/epoch）。自动 LRU 淘汰在 `SimpleCache` 回调内只**登记**候选，由 `drainPendingEvictions` 在安全点走准入协议删除，回调内不得等待。当前曲的数据源模式显式区分 Cached/Direct：直读曲不启 writer；调高上限使其可缓存时必须先退休并确认直读 reader 退出，再用同一快照重建只读缓存工厂。`clear` 在每个删除点现读 `activeKey`，不复用开始时快照。
- 缓冲/下载速率语义：`PlaybackState.downloadBytesPerSec` 在播放与暂停回填期间持续更新；`null` = 无下载会话，`0` = 有会话但当前无传输。禁止把历史峰值冒充实时速率，UI 文案统一由 `engine.io.DownloadProgress` 决定。
- 暂停/回填语义：回填在**正常播放与暂停期间都运行**（用户要求“暂停也可以缓冲”，不是“只有暂停才缓存”），恢复播放/切歌/换源/删源/淘汰/释放时取消；不承诺进程退出后继续下载。`SourceFs.openRandomAccess` 新增显式 `SourceReadIntent`：标签/封面/歌词用 `METADATA`（Range 限定 64KB 上界），播放用 `PLAYBACK`（复用长响应）。
- 数据源编辑用 `SourceRepository.update`：保留 id/createdAt，`PasswordChange.Keep/Clear/Set` 表达留空保留/显式清除/替换；仅连接身份（type/location/port/share/subPath）变化才清该源歌曲并重扫，改名称/凭据保留曲库。编辑或删除前必须 `ScanManager.cancelAndJoin`，并调用 `PlaybackEngine.sourceEdited/sourceDeleted`。
- 侧栏不再有「演唱」；全屏演唱只能由主页常驻迷你播放器（`AppShell` + `MiniPlayer`，全屏演唱页除外）进入。主页不提供显式退出按钮、点歌根层级不拦截系统返回；其他页面返回与系统返回回主页；KTV 返回浮层为「继续演唱」/「返回主页」且保持播放。
- 2026-12-04 已发布 `v0.3.0-rc1`（`versionCode=4`）；2026-12-08 发布 `v0.3.0-rc2`（`versionCode=5`、`versionName=0.3.0-rc2`），沿用 `feat/phone-landscape-singing`（PR #4）创建 GitHub 预发布 Release。后续版本须继续提升 `versionCode` 以支持覆盖安装。2026-12-08 发布 `v0.3.0` 正式版（`versionCode=6`、`versionName=0.3.0`），PR #4 squash 合并至 `main`，GitHub Release 标记为 Latest。当时 `.gitignore` 的 `**/src/test/` 规则使该分支不含测试源码；该规则现已移除，`main` 已入库 22 个单测文件与 1 个仪器测试。
- 2026-12-14 已发布 `v0.5.0`（`versionCode=8`、`versionName=0.5.0`，PR #7 squash 为 `c3c7ef8`）：首次引入 AI 消人声（Spleeter 2stems fp16 + sherpa-onnx 2.0.4 + 独立 `:vocal` 推理进程），新增 `desugar_jdk_libs_nio`、NDK 27.2.12479018、CMake 3.22.1 与按 SHA-256 下载的 sherpa AAR。产物 `Music2KTV-v0.5.0-<abi>.apk` 为 36.3 MB（ARM64）/ 27.3 MB（ARMv7），下载回验 `versionCode='8'`、`versionName='0.5.0'`、v2 签名、20 份组件声明、5 个 `.so`（含 `libmusic2ktv_vocal.so`）。该版本起 APK 体积约为 v0.4.0 的 4 倍，主要来自 ONNX Runtime 与 sherpa 原生库。
- 构建需显式 `JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home`（系统无默认 JDK）。
- compileSdk 固定 36、AGP 8.13.x：androidx 最新版（core 1.19+、activity 1.13+、compose-bom 2026.06+）要求 compileSdk 37 + AGP 9.1，升级前必须整体评估，不要单独升某个库。
- 纯逻辑（解析、匹配、DSP、KTV 布局度量、缓冲测速）一律放 `:engine`（纯 JVM，可直接 JUnit），不要放进 Android 模块。
- Room 当前版本为 v3（`MIGRATION_2_3` 非破坏删除 `template` 表）；`Preferences` 移除 `templateId` 并以 `lyricFontSizeSp`（`24..72sp`）、`lyricFont`、`showTranslation` 持久化歌词显示偏好。
- 手机沉浸式全屏由 `MainActivity`（仅 `isTouchDevice`）在 `onCreate`/`onResume`/`onWindowFocusChanged(true)` 及 `WindowInsets.ime` 收起后重施；TV `KtvScene` 的 `root.focusable` 仅在 `overlay == PlaybackOverlay.NONE` 时启用，避免嵌套焦点在浮层开启时消费首次返回键。
- 远程缓冲测速仅允许由播放链路 `SourceDataSource` 经 `PlaybackBufferingMonitor`（绑定 `mediaToken`/`openToken`/`readEpoch`）与 `RemoteReadObserver` 接入 `WebDavFs` / `SmbFs` 实际载荷（含 200/早起 206 跳过字节与 SMB 整块耗时），不得计入 `LocalFs`、`CachedSource` 内存命中或扫描/封面/内嵌歌词请求。
- 标签解析统一走 `TagReader` + `RandomAccessSource`；远程源只需实现 `RandomAccessSource`，禁止为某个来源单独写解析逻辑。
- 歌词统一解析为 `Lyrics`（`LrcParser`），候选匹配统一用 `LyricMatcher`，UI 染色进度统一用 `KaraokeProgress`。
- 拼音使用 pinyin4j（TinyPinyin 不在 Maven Central，已弃用该方案）。
- UI 统一使用玻璃组件：容器用 `GlassPanel`，可聚焦元素用 `GlassSurface`，样式只从 `GlassStyles` 预设取（`ui/glass/`）；页面根节点必须包在 `GlassBackdrop` 内，否则玻璃没有模糊背景。不要在页面里自行写半透明背景或 RenderEffect。
- Android TV 应用窗口上限为 1920×1080（框架 `maxUiWidth`），4K 电视上 UI 仍是 960×540dp；布局按此基准，不为 4K 单独适配。
- 仓库为 `github.com/NZESupB/Music2KTV`（public），CI 见 `.github/workflows/android-build.yml`，push/PR 到 `main` 以及推送 `v*` tag 时触发。
- 发布：tag 为 `v` + versionName；推送 `v*` tag 时 CI 会在签名校验通过后自动创建/更新 GitHub Release 并按 ABI 上传 `Music2KTV-<tag>-<abi>.apk`（两个 APK：`arm64-v8a`、`armeabi-v7a`；PR 构建与普通 `main` push 仅上传 Actions Artifact，不发布 Release）。
- 同版本号重发 Release（删除旧 tag/Release 后重推）必须先提升 `versionCode`，否则已安装设备无法覆盖升级；v0.1.0 重发时 `versionCode` 已由 1 升为 2。tag 若已存在需先 `gh release delete <tag> --cleanup-tag` 再重推，CI 只靠 tag 推送事件触发。
- v0.2.0（2026-12-03）已发布：PR #3 squash 合并为 `f9e04a3`，`versionCode = 3`、`versionName = "0.2.0"`；tag/Release 流水线全步骤通过，产物 `Music2KTV-v0.2.0-arm64-v8a.apk`（6.46MB）与 `Music2KTV-v0.2.0-armeabi-v7a.apk`（6.36MB）；下载回验 `versionCode='3'`、`versionName='0.2.0'`，两包 `native-code` 分别为 `arm64-v8a`、`armeabi-v7a`。本次未新增依赖，`THIRD_PARTY_NOTICES.md` / `docs/dependency-licenses.md` 的 0.1.0 解析结果仍适用。
- release 签名只在检测到 `ANDROID_KEYSTORE_PATH` 环境变量时才生效（见 `app/build.gradle.kts`）；无该变量时 release 构建为未签名但不报错，本地开发不必准备 keystore。
- 签名四要素存于 GitHub Secrets：`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。keystore 为 PKCS12 格式，其 key 密码与 store 密码在 PKCS12 下强制相同，两项 Secret 取值一致属预期行为，不是配置错误。
- 本地 keystore 位于 `~/.android-keys/music2ktv-release.jks`（仓库外）。**该文件丢失将无法对已安装应用做覆盖升级，必须异地备份**；Secrets 只可写不可读回。
- MVP 功能和本地 Phase 8 交付已完成：歌手/目录浏览、TV/手机联调、Room 迁移、三源 MP3/FLAC 播放与压缩 Release 验证通过；最终 engine 74 + data 42 + app 4 项测试。README.md 为用户指南，THIRD_PARTY_NOTICES.md 与 docs/ 为许可资料。实体 TV/API24、USB/麦克风、真实手机触控及低端 GPU 性能未验收。
- 生产文件系统统一由 `SourceRepository.openFs(config)` 实例方法创建，调用方负责关闭；本地权限判断复用 `StorageVolumes.hasAccess`，撤权时扫描必须报错并保留曲库。
- OkHttp 使用 5.3.2 以兼容当前 compileSdk；不要直接升级到要求更高 SDK 的版本。
- TV 页面在顶栏或分类按 OK 时切换，歌曲行左右直达搜索与队列；删除/置顶会移除焦点节点时，操作前先显式移动焦点。数据源文本输入按 OK 进入编辑。
- 播放栈固定 Media3 1.9.0 + Jellyfin FFmpeg 1.9.0+1，POM 版本已对齐；扩展 GPLv3 许可需随发布说明。
- 手机端资源位于 app/src/main/assets/phone/，API 统一接入共享仓库；配对 Token 仅在内存中，二维码通过 fragment 传递，重置配对立即撤销旧 Token。
- 返听使用 AudioRecord/AudioTrack，仅应用前台运行，默认关闭、不保存启用状态；DSP 轻混响在 engine.MonitorDsp，实体设备延迟尚未验证。
- Release 的 SMB 事件反射依赖 app/proguard-rules.pro 保留 @Handler 方法/注解，以及 ReflectiveHandlerInvocation(SubscriptionContext) 构造函数；缺少后者会在 Release 扫描时崩溃，不能只跑 Debug 验证。
- 歌词描边后复用 Paragraph 画笔，未唱和已唱两层绘制必须显式 drawStyle=Fill，避免继承 Stroke 出现空心字。
- 演唱页顶部的一切浮层占用（配对二维码等）都必须实测后经 `KtvScene(topEndReserveDp)` → `LyricLayoutMetrics.verticalInsets(measuredTopEndHudDp)` 计入歌词留白，与歌曲信息 HUD 取较大值、`safeTop` 只加一次；浮层不可见或非触屏传 0。
- pinyin4j 2.5.1 源码声明 GPL-2.0-or-later（POM BSD 标注冲突），内含 Sparta LGPL-2.1-or-later；FFmpeg 扩展 GPLv3。已保留原文和源码链接；自有代码发行许可尚未选择，正式发布前需确认兼容授权与完整对应源码材料。
- Release 已启用 ABI 拆分（arm64-v8a、armeabi-v7a）：无 keystore 时产出 `app-arm64-v8a-release-unsigned.apk` 与 `app-armeabi-v7a-release-unsigned.apk`，配置 keystore 后产出 `app-arm64-v8a-release.apk` 与 `app-armeabi-v7a-release.apk`；不把本地调试/测试签名描述为正式发布签名。
