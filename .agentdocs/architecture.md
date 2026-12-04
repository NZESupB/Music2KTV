# 架构与技术约束

## 模块
| 模块 | 类型 | 职责 |
|---|---|---|
| `:engine` | Kotlin/JVM | 玻璃背景模糊与颗粒（`image.ImageFilters`）、标签解析（`tags`）、歌词解析/匹配/染色进度（`lyrics`）、消人声与频谱 DSP（`dsp`）、拼音（`text`）、KTV 布局度量（`ktv`）、随机读抽象与缓冲测速（`io`） |
| `:data` | Android library，api 依赖 engine | Local/USB、WebDAV、SMB；Room/进程内增量扫描；Media3 播放/频谱/缓冲测速、歌词仓库、局域网 HTTP/前台服务、录音返听与存储监听 |
| `:app` | Android application | Compose for TV / 触屏横屏 UI、沉浸式全屏管理、导航、手写 AppContainer DI |

包名根：`com.music2ktv`；engine 为 `com.music2ktv.engine.*`。

## 构建与版本
- Gradle 8.14（wrapper）、AGP 8.13.2、Kotlin 2.3.20、KSP 2.3.13、JDK 17。
- minSdk 24 / targetSdk 35 / compileSdk 36；ABI 仅 `armeabi-v7a`、`arm64-v8a`。
- 版本集中在 `gradle/libs.versions.toml`。androidx 版本被 compileSdk 36 + AGP 8.13 限制（见 index 记忆）。
- 质量门禁：先单独执行 `./gradlew ktlintFormat`，再执行 `./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug`；交付 Release 另执行 `assembleRelease` 并验证压缩后运行。

## engine 关键 API
- `io.RandomAccessSource`：`length` + `read(position, buf, off, len)`；`CachedSource` 按 64KB 块缓存，远程源的零散小读会合并。
- `tags.TagReader.read(source, fileName)`：按魔数识别 FLAC（含前置 ID3）/MP3；ID3v2.2–2.4（synchsafe、v2.3 整体反同步、v2.4 帧级反同步/数据长度指示）、USLT、SYLT（毫秒时间戳）、APIC 仅记偏移；FLAC STREAMINFO/VORBIS_COMMENT/PICTURE。legacy 编码按「ASCII → 严格 UTF-8 → GB18030」识别。MP3 时长：TLEN → Xing/Info/VBRI → CBR 估算。缺失标题/歌手回退文件名 `歌手 - 歌名`。
- `TagReader.readCover(source, CoverRef)`：按需读取封面。
- 健壮性约定：解析器对截断/恶意文件不抛异常、只返回部分结果；所有长度字段先校验非负且不超过剩余字节；文本帧上限 4MiB、整标签反同步上限 32MiB；`CachedSource.readUpTo` 按实际读到的数据增长，不按声明长度预分配。新增解析逻辑须在 `RobustnessTest` 补用例。
- `lyrics.LrcParser.parse(text)`：标准 LRC（多时间戳、`[offset:]` 正值提前、1–3 位小数）、增强 LRC `<mm:ss.xx>` 逐字、网易云 YRC；无时间戳 → `synced=false`。`fromTimedSegments` 处理 SYLT（片段以换行开头为逐字模式，否则一片段一行）。行结束时间 = 下一行开始，最长 `MAX_LINE_MS`。
- `Lyrics.indexAt(pos)` 二分查当前行；`withTranslation()` 按时间（±1s）合并翻译。
- `KaraokeProgress.sungChars(line, pos)`：逐字精确；无逐字时按行时长线性估算。UI 用它乘字符宽度做 clipRect 染色。
- `lyrics.LyricMatcher`：NFKC + 去括号/feat/版本尾缀；标题 0.5、歌手 0.3、时长 0.2（≤3s 满分，≥15s 0 分），缺失维度按比例重分配；时长差 >20s 减半；版本标记（Live/伴奏…）不一致 ×0.9；拼音比对兼容繁简。阈值 0.6，`rank()` 用于「换一个歌词」。
- `dsp.VocalCutDsp`：`L/R -= BP150–6000Hz((L+R)/2) × mix`，30ms 线性淡入淡出；关闭且 mix=0 时逐位直通；单声道直通。`processPcm16` 供 PCM16 链路。
- `dsp.SpectrumAnalyzer`：汉宁窗 FFT，60–16kHz 对数 32 段，dB 归一化 0..1，快升慢降。
- `ktv.KtvLayout`（`LyricFont`（`SANS` / `SERIF` / `MONOSPACE`）、`SpectrumLevels`（全局/暂停关闭动画即全频段归零）、`LyricDisplayBudget` / `BoundedLyricLine` / `BoundedPlainLyrics` / `BoundedSyncedWindow`（有界歌词展示窗口：`2,000` 字符/行、`1,000` 字词段/行、`500` 字符翻译/行、`2,000` 同步行、`200` 行/`12,000` 字/`600` 页纯文本上限，保留 Unicode 代理对与字素簇边界且不修改领域层原始文本，超限时显式触发 `TRUNCATION_NOTICE` 琥珀提示）、`PlainLyricPagingState`（按 `(songId, selectedCandidate, lyrics)` 管理纯文本当前页与页数并在同页数候选切换时归零）、`LyricPage` / `LyricPagePlanner`（支持首行带译文收紧首页行数，并通过 `paginateWithHeights` 同时按视觉行数与真实垂直像素高度上限分页，高字形提前分页不溢出；同步句继续按卡拉 OK 进度定位可见子页）、`LyricLayoutMetrics`（字号 `24..72sp` 步长 `4sp`、默认 `36sp`，`resolvePlainPageBudget` / `resolvePlainPageMaxLines` 复用 `plan` 算定纯文本外层 `PlainPageBudget`：单槽在 `preferredFloor` 容不下 2 行时优先尝试 1 行保住大字号与译文，再按必要缩字，`canCurrentFitCompletely` 阻止多行子集裁切当前纯文本；纯文本全部翻页由外层 `LyricColumn` 拥有，`KaraokeLine` 对 `!synced` 明确保证单页绘制、绝不落入 `LyricPagePlanner` 不可达内部页，在零宽/高下报告 `0` 页并在恢复后重算，`verticalInsets` 计入安全区与实测 HUD 高度））+ `io.BufferingSpeedTracker` / `RemoteReadObserver`（单调时钟 2s 滑窗统计近期字节下载速率，含 50ms 聚桶、250ms 最小样本窗、500ms TTFB 保护、2s 停滞超时、`onTimedBytesRead` + `setBlockingReadInFlight` 整块耗时还原与在途慢块容限（最高 30s），以及可读 `KB/s` / `MB/s` 格式化）。
- `layout.GridLayout`：按扣除网格水平内边距后的可用宽度与最小列宽计算点歌网格列数。
- `image.AmbientPalette`：从降采样封面像素提取深色氛围渐变（顶/底/点缀亮色），保证亮色歌词高对比度。

## 子系统设计
- 数据源：`SourceFs` 统一提供 `list / openRandomAccess`；`list` 不得静默丢弃被拒绝访问的子项，须以 `FsEntry.accessible = false` 返回，扫描器把该位置计入 `failedDirs` 并保留其本身及其下歌曲（WebDAV 207 中子项 response 状态非 200 或没有成功的 propstat 即按此处理）；生产调用通过 `SourceRepository.openFs(config)`（实例方法）创建并负责关闭。WebDAV 使用 OkHttp 5.3.2（受 compileSdk 36 限制），逐级 Depth:1 PROPFIND、Range 随机读、Basic/Digest；SMB 用 smbj 0.15.0，显式仅启用 NTLM（用户名/密码/可选域），连接断开时重连一次。本地/U 盘由应用专属目录反推卷根路径，不依赖 SAF，跳过卷根 Android/；凭据用 Keystore AES-GCM。
- 本地权限：Android 7–10 请求 READ_EXTERNAL_STORAGE，11+ 请求 MANAGE_EXTERNAL_STORAGE。`StorageVolumes.hasAccess` 由 UI 与文件系统入口共用；未授权时不提供存储卷，重新扫描前若权限已撤销则明确失败并保留曲库。应用定位为侧载 TV 应用；网络安全配置允许用户配置的 HTTP WebDAV。
- 曲库与队列：Room 2.8.5 + KSP，schema 在 `data/schemas/`。按路径/大小/修改时间增量读取标签；子目录或单文件失败时保留已有歌曲，根目录失败终止。`Library.search` 统一文字/拼音首字母搜索，支持歌手、数据源和直接父目录筛选；歌手/目录组从数据库生成，TV 每页 100 首。队列追加/置顶使用 DAO 事务。应用启动直达点歌页（已移除首页与 dead recent 查询）；设置更改即刻写入 `SharedPreferences` 并给出保存提示。
- 扫描调度：`ScanManager` 在进程内运行，每个数据源至多一个任务，StateFlow 提供进度，结束状态写回数据源。替代原计划的 ScanWorker，当前不保证进程退出后继续扫描；需周期性后台扫描时再引入 WorkManager。
- 播放：Media3 1.9.0 + Jellyfin FFmpeg 1.9.0+1（GPLv3）；单个主线程 ExoPlayer，`PlaybackService` 注册 MediaSession，在 onStartCommand 立即进入前台，防止快速暂停触发前台服务超时。`SourceDataSource` 用 `ktv://song/{id}?load=<token>` 解析源并随机读，且仅为实际播放的 `WebDavFs.readBody`（含 8 KiB 有界丢弃循环统计 `Range` 忽略 200 与早起点 206 的前置消费字节） / `SmbFs.SmbSource.read`（按实测整块耗时与在途状态上报 `RemoteReadObserver`）传入媒体令牌/调用 epoch 隔离的观测器（排除 `LocalFs`、`CachedSource` 内存命中、`list`/封面/内嵌歌词读取及跨曲/seek/暂停后的过期在途回调）；`PlaybackBufferingMonitor` 在禁测期（`!meteringAllowed`）调用 `beginReadCall()` 直接返回 `INVALID_EPOCH`，且在 `syncState` 启停切换时推进 `readEpoch`，防止暂停期内发起并在恢复后返回的读请求污染恢复速率窗口；按约 400ms 节拍发布速率至 `PlaybackState.bufferingBytesPerSec`，在无样本、停滞、seek、换歌、错误、就绪、暂停或队列移除时重置/隐藏。`KaraokeAudioProcessor` 同时处理消人声与频谱。Room 是队列真源：start 读取最新 Room 快照，结束/next 删除当前项并推进，当前项移除时清空 MediaItem，重排不打断当前歌曲。
- 歌词与数据库：完整 `LyricDocument`（逐字/翻译/候选）与偏移以 Room 缓存，24h 指纹缓存；逐曲偏移 ±30s，正值提前。为避免超大内嵌或在线歌词突破 Android SQLite 2 MB `CursorWindow`，`LyricsRepository` 在编码 JSON 超过 `MAX_CACHE_JSON_BYTES`（`512 KiB` UTF-8）时向 `lyrics_cache` 写入有界元信息占位行（`fingerprint = ""`、`documents = ""`、`updatedAt = 0L`，保留 `offsetMs` 与 `selected`；内存仍保留未改动原文），确保 `offsetBy` 与内存期 `nextCandidate` 可持久化且下次必重读原文（不误当 `"[]"` 负缓存；但因巨大候选列表未持久化，`refresh`/重载/重启无法跨重建恢复 `selected > 0`）；`offsetBy` 在同一把 `lock` 内同步追加按曲 `pendingOffsets` 并更新 `_state.offsetMs`，同时投递按 `songId` 串行且短小 `NonCancellable`（仅包覆 DB SQL 事务）的持久化写链，即使 `refresh` / 切歌 / `stop` 取消正在进行的解析任务仍归属原 `songId` 落盘（无行先建失效占位行，按步夹紧 `±30s`）；缓存命中与解析收尾均以事务内最新 `dao.getOffset` 为准而不依赖旧 `cached.offsetMs` 快照；`resolve` 遇未知异常退出 `loading` 并按 `generation` 隔离，真实 DB 失败恢复未落盘增量并显式报错；`OnlineLyrics` 拒绝歌曲/艺人数组中的非对象元素并抛出 `IllegalArgumentException`（归类为「在线歌词响应格式已变化」）；临时来源失败仅获降级纯文本或空列表时，若有同指纹且来源仍启用的已缓存同步歌词则保留同步候选并附错误提示，否则维持失效占位并保留 `offsetMs`（不把降级结果固化为 24h 指纹缓存）；读取 `dao.get` 遇 `SQLiteBlobTooBigException` 时以 `dao.clearDocuments` 原地原子清空正文并置失效标记，配合按曲互斥锁保留 `offsetMs` 并重解析。`LyricsRepository` 链为内嵌 SYLT/同步 USLT → 启用并排序的网易云(yrc/lrc/tlyric)/QQ/LRCLIB → 内嵌纯文本。Room v2 非破坏迁移新增 `lyrics_cache`/`template`；Room v3 通过 `MIGRATION_2_3`（`DROP TABLE IF EXISTS template`）非破坏移除模板表，保留曲库、队列、歌词与非模板偏好（`Preferences` 移除 `templateId`，新增并校验 `lyricFontSizeSp`、`lyricFont`、`showTranslation`）。
- 演唱布局与图片：已移除 `TemplateRepository` 与自定义模板编辑；`KtvScene` 固定为横屏 40/60 演唱布局（左侧约 40% 大圆封面或稳定黑胶占位、封面色生成全屏氛围渐变背景、底部随 `levels` 跳动音符；右侧上方左对齐歌名/歌手并避让 `TopEnd` 二维码，下方左对齐较小当前歌词与渐淡上下文及有界换行翻译）；`SpectrumLevels` 在动画关闭/暂停时归零频谱，逐帧位置与旋转角仅在绘制/Layer 阶段读取；描边复用 Paragraph 画笔，未唱/已唱两层必须显式指定 `drawStyle = Fill`，避免继承 `Stroke` 形成空心字。`ArtworkRepository` 按需读取封面（8MiB 上限）并复用降采样封面提取氛围色，`ArtworkState` 仅在切歌时更新封面与氛围色，避免逐帧解码。
- 局域网：`LanController`/`LanService` 支持在设置/手机点歌页开关「自动启动」（`SettingsState.lanAutoStart`，默认关闭以减少 P1 明文凭据暴露面与非预期前台通知）；开启开关时若服务尚未运行会立即尝试拉起，之后在 `MainActivity.onResume()` 回到前台且服务尚未运行时自动启动（服务已在运行时保持当前会话与配对不重置；关闭自动启动仅停止后续自动启动，不停止当前正在运行的会话，需另按「关闭手机点歌」）。端口 8765–8775，Wi-Fi/以太网 IPv4；`LanHttpServer` 基于 NanoHTTPD，`RepositoryLanActions` 接同一 Library/Player/Lyrics/Source 仓库，`/api/state` 输出 `bufferingBytesPerSec` 并移除 `templateId`，模板路由 `/api/templates` 与 `/api/control/template` 已移除并返回 404。Token 仅驻留内存不持久化（每次新建服务实例重置为随机 32 字节），常量时间校验，重置即失效；手机用 fragment 接收后转 sessionStorage 和 Bearer header。6 并发、128KiB JSON、同源检查、30s 动作超时、CSP/no-store；服务维持 `START_NOT_STICKY`，进程被系统杀掉后不自动拉起，需下次打开 Activity 回到前台后按偏好启动；`LanController` 与 `LanService.onCreate` 捕获已知平台 FGS/权限/端口拒绝并清理状态、保留脱敏诊断原因，`MainViewModel` 同步/异步向触发页与全局提示「偏好已保存但服务启动失败」或冷启动失败原因。
- 麦克风：HDMI/ARC 不回传音箱话筒信号。`MicrophoneMonitor` 用 AudioRecord/AudioTrack 采集系统输入，实验返听默认关闭且不持久化；前台页面间保留，Activity.onStop/切换输入/断开停止。48kHz 或蓝牙 SCO 16kHz，10ms 块，API26+ 请求低延迟输出；增益/轻混响用 engine.MonitorDsp，不引入 Oboe/C++，实际延迟待硬件测量。
- 存储：`StorageMonitor` 监听挂载/移除并刷新卷列表，授权的已有源挂载后重扫；移除取消扫描/报告播放离线，保留曲库与队列。
- R8：保留 SMB 上 `@Handler` 事件方法、注解及 `ReflectiveHandlerInvocation(SubscriptionContext)` 构造函数，见 app/proguard-rules.pro；后者为注解默认类型的反射入口，缺少时 Debug 正常但 Release 扫描崩溃。仅对可选桌面 JGSS/EL 使用窄范围 dontwarn；不能删除规则后只验证 Debug。
- 第三方许可：FFmpeg 扩展 GPLv3；pinyin4j 2.5.1 POM 标 BSD，但源码头声明 GPL-2.0-or-later。归属及证据见根目录 THIRD_PARTY_NOTICES.md；自有代码发行许可尚由项目所有者确定。
